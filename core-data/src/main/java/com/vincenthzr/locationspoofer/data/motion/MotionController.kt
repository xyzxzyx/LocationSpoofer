package com.vincenthzr.locationspoofer.data.motion

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import com.vincenthzr.locationspoofer.utils.GeoMath
import com.vincenthzr.locationspoofer.utils.MotionRealism
import com.vincenthzr.locationspoofer.utils.RoutePath
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 进程级的运动控制器：当前模拟位置、路线播放 / 暂停 / 继续、摇杆移动、速度档位、路线录制都由它统一持有。
 *
 * App 界面和悬浮窗摇杆都只是它的"遥控器"，所以悬浮窗在其他 App 之上操作时，状态依然和界面一致，
 * 也不依赖界面所在的 Activity / ViewModel 是否还活着（模拟期间 SpoofingService 是前台服务，进程不会被回收）。
 *
 * 配置写入只改运动相关字段（见 [ConfigMotionSink]），不会覆盖周边数据、开关等其他来源写入的字段。
 */
class MotionController(
    private val sink: MotionSink,
    /** (随机强度, 速度浮动百分比)；会话内取开始模拟时的快照，见 SpoofingState */
    private val realismParams: () -> Pair<Int, Int>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** 测试时关闭内部节拍，由测试手动调用 [tick] 推进 */
    private val autoTick: Boolean = true
) {

    /** 控制器的副作用出口：写运动配置、保存录制的路线 */
    interface MotionSink {
        suspend fun writeManual(lat: Double, lng: Double, bearing: Float, speedMs: Double, timestamp: Long)
        suspend fun writeRoute(
            lat: Double,
            lng: Double,
            bearing: Float,
            preset: SpeedPreset,
            points: List<RoutePoint>,
            startTimestamp: Long,
            distanceOffset: Double,
            stopAtDestination: Boolean
        )

        /** 保存失败（DB 异常等）返回 false，调用方据此提示，不再让异常逃出协程崩掉悬浮窗进程 */
        suspend fun saveRoute(name: String, points: List<RoutePoint>): Boolean
    }

    enum class Mode {
        /** 未在模拟 */
        IDLE,
        /** 定点模拟，位置固定 */
        STATIC,
        /** 路线自动播放中 */
        ROUTE,
        /** 摇杆手动控制（定点模拟中推动摇杆、手动路线模式、或路线暂停后） */
        MANUAL
    }

    /** 速度档位；name 与界面的 SimMode 枚举名一致，方便双向同步 */
    data class SpeedPreset(val name: String, val speedMs: Double)

    data class State(
        val mode: Mode = Mode.IDLE,
        val lat: Double = 0.0,
        val lng: Double = 0.0,
        val bearing: Float = 0f,
        val speedMs: Double = 0.0,
        val hasRoute: Boolean = false,
        /** 路线已暂停，摇杆接管 */
        val paused: Boolean = false,
        /** 正在自动走回暂停点，到达后继续原路线 */
        val returning: Boolean = false,
        val preset: SpeedPreset = PRESETS.first(),
        val recording: Boolean = false,
        val recordedPointCount: Int = 0,
        val recordedDistanceM: Double = 0.0,
        /** 录制已结束、等待命名保存的路线 */
        val hasPendingRecording: Boolean = false
    ) {
        val active: Boolean get() = mode != Mode.IDLE
        /** 路线自动播放或走回暂停点期间，摇杆不响应 */
        val joystickEnabled: Boolean get() = active && mode != Mode.ROUTE && !returning
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var tickJob: Job? = null

    // ---- 路线会话（F2）：会话字段、写入节流统一由 [sessionLock] 守护。tick 跑在 Dispatchers.Default，
    //      写方覆盖主线程（joystick/pause/resume/setSpeedPreset 回调）、IO 线程（恢复路径 onRouteStarted）
    //      与 tick 自身（resumeRoute），成员间必须经锁建立 happens-before，否则 tick 会长期读到旧值
    private val sessionLock = Any()
    private var path: RoutePath? = null
    private var stopAtDestination = false
    private var routeStartTs = 0L
    private var routeOffset = 0.0
    private var pausePoint: LatLng? = null
    private var pauseDistance = 0.0

    // ---- 摇杆 / 走回暂停点期间的配置写入节流（同属会话状态，一并收敛进 [sessionLock]）
    private var lastWriteTs = 0L
    private var lastWrittenBearing = 0f
    private var lastWrittenSpeed = 0.0

    // ---- 合并写入序号（F1）：requestManualWrite/requestRouteWrite（均须持 [sessionLock]）经
    //      enqueueWrite 递增；enqueueWrite 只允许序号更新的写入覆盖 pendingWrite——
    //      tick 在途的移动写入不得覆盖 joystick 松手刚入队的停止写入（后写者胜按序号判定）
    private val writeSeq = AtomicLong(0L)

    // ---- 摇杆输入（tick 在 Default 线程读、主线程写，@Volatile 保证可见性）
    @Volatile private var joyBearing = 0.0
    @Volatile private var joyIntensity = 0f
    private var lastTickTs = 0L

    // ---- 录制
    // 录制采样/保存/丢弃收敛到单一执行流：tick 线程 appendRecordedPoint 与主线程
    // saveRecording/discardRecording 都要持锁，并校验仍处于同一次录制会话，防止并发读写 ArrayList
    private val recorded = ArrayList<LatLng>()
    private val recordedLock = Any()
    /** 录制会话令牌：每次 startRecording/discardRecording 递增；保存路径用它识别"仍处于同一次录制" */
    @Volatile private var recordedSessionId = 0L

    // ---- 合并写入：只保证执行"最新一次"请求的运动状态，避免积压的旧写入晚于新写入落盘
    @Volatile private var pendingWrite: Pair<suspend () -> Unit, Long>? = null
    private val writeSignal = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (ignored in writeSignal) {
                // 取-清必须与生产端（全部持 [sessionLock]）原子：否则"读到旧写入→置 null"的间隙里
                // 生产端刚覆盖进去的新写入（如松手停止写入）会被这里的 null 抹掉而丢失
                val current = synchronized(sessionLock) {
                    val c = pendingWrite ?: return@synchronized null
                    pendingWrite = null
                    c
                } ?: continue
                try {
                    current.first()
                } catch (_: Exception) {
                }
            }
        }
    }

    // ================================================================ 会话生命周期（由界面在开始 / 停止模拟时调用）

    fun onStaticStarted(lat: Double, lng: Double) {
        clearRoute()
        joyIntensity = 0f
        _state.update { it.copy(mode = Mode.STATIC, lat = lat, lng = lng, speedMs = 0.0, hasRoute = false, paused = false, returning = false) }
        ensureTicking()
    }

    /**
     * @param startPaused 手动模式：路线已加载但处于暂停状态、由摇杆控制，
     *   点"开始"时从当前位置走到路线起点再沿路线前进（暂停点即起点）
     * @param initialRouteOffset 恢复路径携带的累计距离偏移（暂停继续/进程恢复），不再硬置 0
     */
    fun onRouteStarted(
        points: List<RoutePoint>,
        preset: SpeedPreset,
        stopAtDestination: Boolean,
        startTimestamp: Long,
        startPaused: Boolean = false,
        initialRouteOffset: Double = 0.0
    ) {
        // 透传每点 waitSec（B17-F6）：红绿灯停留由 RoutePath 折算实现，App 端与 Hook 端共用同一几何
        val routePath = RoutePath(points.map { LatLng(it.lat, it.lng) }, points.map { it.waitSec })
        if (!routePath.isValid) return
        val start = routePath.points.first()
        val adoptOffset = if (initialRouteOffset.isFinite() && initialRouteOffset > 0.0) initialRouteOffset else 0.0
        synchronized(sessionLock) {
            path = routePath
            this.stopAtDestination = stopAtDestination
            routeStartTs = startTimestamp
            routeOffset = adoptOffset
            joyIntensity = 0f
            if (startPaused) {
                pausePoint = start
                pauseDistance = 0.0
            } else {
                pausePoint = null
            }
        }
        _state.update {
            it.copy(
                mode = if (startPaused) Mode.MANUAL else Mode.ROUTE,
                lat = start.lat,
                lng = start.lng,
                speedMs = 0.0,
                hasRoute = true,
                paused = startPaused,
                returning = false,
                preset = preset
            )
        }
        ensureTicking()
    }

    fun onStopped() {
        clearRoute()
        joyIntensity = 0f
        synchronized(sessionLock) { pendingWrite = null }
        if (_state.value.recording) finishRecording()
        _state.update { it.copy(mode = Mode.IDLE, speedMs = 0.0, hasRoute = false, paused = false, returning = false) }
        tickJob?.cancel()
        tickJob = null
    }

    /** 进程重启后界面状态丢失但模拟仍在进行时，按 SpoofingState 恢复成定点模拟 */
    fun syncFromSpoofingStateIfIdle() {
        if (_state.value.mode == Mode.IDLE && SpoofingState.isActive) {
            onStaticStarted(SpoofingState.latitude, SpoofingState.longitude)
        }
    }

    // ================================================================ 控制

    fun joystick(bearing: Double, intensity: Float) {
        val s = _state.value
        if (!s.joystickEnabled) return
        if (intensity > 0f && s.mode == Mode.STATIC) {
            _state.update { it.copy(mode = Mode.MANUAL) }
        }
        val wasMoving = joyIntensity > 0f
        joyBearing = bearing
        joyIntensity = intensity.coerceIn(0f, 1f)
        if (wasMoving && joyIntensity == 0f) {
            val cur = _state.value
            _state.update { it.copy(speedMs = 0.0) }
            // 松手入队停止写入；序号必须大于 tick 在途移动写入，保证不被晚到的旧移动写入覆盖（F1）
            synchronized(sessionLock) {
                requestManualWriteLocked(cur.lat, cur.lng, cur.bearing, 0.0, clock())
            }
        }
    }

    fun pause() {
        val now = clock()
        synchronized(sessionLock) {
            val routePath = path ?: return
            val s = _state.value
            if (s.mode != Mode.ROUTE) return
            // 与 tick 同口径传入速度（B17-F6）：否则停留窗口内暂停会把位置算到折算区间之外
            val traveled = traveledAtLocked(now, s.preset)
            val pos = routePath.positionAt(traveled, stopAtDestination, s.preset.speedMs)
            pauseDistance = traveled
            pausePoint = LatLng(pos.lat, pos.lng)
            joyIntensity = 0f
            _state.update { it.copy(mode = Mode.MANUAL, lat = pos.lat, lng = pos.lng, bearing = pos.bearing, speedMs = 0.0, paused = true) }
            requestManualWriteLocked(pos.lat, pos.lng, pos.bearing, 0.0, now)
        }
    }

    /** 继续原路线：离暂停点较远时先自动走回去，全程不瞬移 */
    fun resume() {
        val now = clock()
        synchronized(sessionLock) {
            val target = pausePoint ?: return
            val s = _state.value
            if (!s.paused) return
            joyIntensity = 0f
            if (GeoMath.distance(LatLng(s.lat, s.lng), target) < 1.0) {
                resumeRouteLocked(now)
            } else {
                _state.update { it.copy(returning = true) }
            }
        }
    }

    fun setSpeedPreset(preset: SpeedPreset) {
        val now = clock()
        synchronized(sessionLock) {
            val s = _state.value
            if (s.mode == Mode.ROUTE && path != null) {
                // 换速度会改变"累计距离随时间的函数"：把已走的距离固化成偏移、按新速度从当前时刻继续。
                // routeOffset/routeStartTs/preset 三步必须整体提交（F2）：并发 traveledAt 若读到
                // 新 offset 配旧 startTs（前跳）或旧 offset 配新 startTs（回跳），错误位置会经
                // pause → resumeRoute → route_distance_offset 持久化，App 与 Hook 从此一致偏航
                routeOffset = traveledAtLocked(now, s.preset)
                routeStartTs = now
                _state.update { it.copy(preset = preset) }
                requestRouteWriteLocked(now, preset)
            } else {
                _state.update { it.copy(preset = preset) }
            }
        }
    }

    fun startRecording() {
        val s = _state.value
        if (!s.active || s.recording) return
        synchronized(recordedLock) {
            recorded.clear()
            recorded += LatLng(s.lat, s.lng)
            recordedSessionId += 1
        }
        _state.update { it.copy(recording = true, recordedPointCount = 1, recordedDistanceM = 0.0, hasPendingRecording = false) }
    }

    fun stopRecording() {
        if (_state.value.recording) finishRecording()
    }

    /** 保存录制的路线到"已保存路线"；DB 写入失败返回 false（不再抛异常崩进程），成功返回 true */
    suspend fun saveRecording(name: String): Boolean {
        // 单一执行流：保存期间不再有 tick 采样写入
        val session: Pair<List<RoutePoint>, Long>? = synchronized(recordedLock) {
            // 校验"仍处于同一次录制会话"：保存前录制已被丢弃/重开就拒绝本次保存
            if (recorded.size < 2 || name.isBlank() || !_state.value.hasPendingRecording) {
                null
            } else {
                Pair(recorded.map { RoutePoint(it.lat, it.lng) }, recordedSessionId)
            }
        }
        if (session == null) return false
        val (points, sessionId) = session
        val ok = try {
            sink.saveRoute(name.trim(), points)
        } catch (e: Exception) {
            android.util.Log.e("MotionController", "saveRecording failed", e)
            false
        }
        if (ok) synchronized(recordedLock) {
            if (recordedSessionId == sessionId) {
                recorded.clear()
                _state.update { it.copy(recording = false, hasPendingRecording = false, recordedPointCount = 0, recordedDistanceM = 0.0) }
            }
        }
        return ok
    }

    fun discardRecording() {
        synchronized(recordedLock) {
            recorded.clear()
            recordedSessionId += 1
        }
        _state.update { it.copy(recording = false, hasPendingRecording = false, recordedPointCount = 0, recordedDistanceM = 0.0) }
    }

    // ================================================================ 内部

    private fun clearRoute() {
        synchronized(sessionLock) {
            path = null
            routeOffset = 0.0
            pausePoint = null
        }
        SpoofingState.routeDistanceOffset = 0.0
    }

    private fun finishRecording() {
        val s = _state.value
        synchronized(recordedLock) {
            appendRecordedPointLocked(LatLng(s.lat, s.lng), force = true)
        }
        _state.update { it.copy(recording = false, hasPendingRecording = recorded.size >= 2) }
    }

    private fun realism(start: Long): MotionRealism.Session {
        val (level, pct) = realismParams()
        return MotionRealism.session(start, level, pct)
    }

    /** 与 Xposed 端 RouteEngine 同一公式：偏移 + 从本段开始时刻起按（带浮动的）速度行进的距离（须持 [sessionLock]） */
    private fun traveledAtLocked(now: Long, preset: SpeedPreset): Double {
        val startTs = routeStartTs
        val offset = routeOffset
        val elapsed = (now - startTs).coerceAtLeast(0L) / 1000.0
        return offset + realism(startTs).distance(preset.speedMs, elapsed)
    }

    private fun ensureTicking() {
        if (!autoTick || tickJob?.isActive == true) return
        lastTickTs = clock()
        tickJob = scope.launch {
            while (isActive) {
                tick(clock())
                delay(TICK_MS)
            }
        }
    }

    internal fun tick(now: Long) {
        val dt = ((now - lastTickTs).coerceIn(0L, 1000L)) / 1000.0
        lastTickTs = now
        val s = _state.value
        when {
            s.mode == Mode.ROUTE -> {
                synchronized(sessionLock) {
                    val routePath = path ?: return
                    val elapsed = (now - routeStartTs).coerceAtLeast(0L) / 1000.0
                    // 红绿灯停留：positionAt 按 waitSec*speed 折算，waiting 时位置钉在点上、速度按 0 上报
                    val pos = routePath.positionAt(traveledAtLocked(now, s.preset), stopAtDestination, s.preset.speedMs)
                    val speed = if (pos.arrived || pos.waiting) 0.0 else realism(routeStartTs).speed(s.preset.speedMs, elapsed)
                    _state.update { it.copy(lat = pos.lat, lng = pos.lng, bearing = pos.bearing, speedMs = speed) }
                }
            }

            s.returning -> {
                synchronized(sessionLock) {
                    val target = pausePoint ?: return
                    val here = LatLng(s.lat, s.lng)
                    val remaining = GeoMath.distance(here, target)
                    val step = s.preset.speedMs * dt
                    if (remaining <= maxOf(step, 1.0)) {
                        _state.update { it.copy(lat = target.lat, lng = target.lng) }
                        resumeRouteLocked(now)
                    } else {
                        val bearing = GeoMath.bearing(here, target)
                        moveByLocked(here, bearing, step, s.preset.speedMs, now)
                    }
                }
            }

            s.mode == Mode.MANUAL -> {
                // F1 第二道防线：入队移动写入前复查 joyIntensity。摇杆松手（主线程 joystick）
                // 已把强度归零并入队停止写入时，本次在途 tick 不得再发移动写入去覆盖它。
                // 复查只放在 MANUAL 分支——returning 分支的 moveBy 与摇杆强度无关，不受影响
                if (joyIntensity > 0f) synchronized(sessionLock) {
                    val intensity = joyIntensity
                    if (intensity > 0f) {
                        val speed = s.preset.speedMs * intensity
                        moveByLocked(LatLng(s.lat, s.lng), joyBearing.toFloat(), speed * dt, speed, now)
                    }
                }
            }
        }
        if (_state.value.recording) synchronized(recordedLock) { appendRecordedPointLocked(LatLng(_state.value.lat, _state.value.lng), force = false) }
    }

    private fun moveByLocked(from: LatLng, bearing: Float, meters: Double, speed: Double, now: Long) {
        val next = GeoMath.destination(from, bearing.toDouble(), meters)
        _state.update { it.copy(lat = next.lat, lng = next.lng, bearing = bearing, speedMs = speed) }
        val bearingChanged = angleDiff(bearing, lastWrittenBearing) >= 20f
        val speedChanged = abs(speed - lastWrittenSpeed) > maxOf(0.3 * lastWrittenSpeed, 0.2)
        val interval = now - lastWriteTs
        if (interval >= WRITE_INTERVAL_MS || ((bearingChanged || speedChanged) && interval >= MIN_WRITE_INTERVAL_MS)) {
            requestManualWriteLocked(next.lat, next.lng, bearing, speed, now)
        }
    }

    private fun resumeRouteLocked(now: Long) {
        val target = pausePoint ?: return
        routeOffset = pauseDistance
        routeStartTs = now
        pausePoint = null
        _state.update { it.copy(mode = Mode.ROUTE, paused = false, returning = false, lat = target.lat, lng = target.lng) }
        requestRouteWriteLocked(now, _state.value.preset)
    }

    /** 摇杆 / 走回暂停点：非路线模式，由 Xposed 端按方向和速度在两次写入之间推算位置（须持 [sessionLock]） */
    private fun requestManualWriteLocked(lat: Double, lng: Double, bearing: Float, speed: Double, now: Long) {
        lastWriteTs = now
        lastWrittenBearing = bearing
        lastWrittenSpeed = speed
        SpoofingState.latitude = lat
        SpoofingState.longitude = lng
        SpoofingState.simMode = "JOYSTICK"
        SpoofingState.simBearing = bearing
        SpoofingState.startTimestamp = now
        SpoofingState.isRouteMode = false
        enqueueWrite { sink.writeManual(lat, lng, bearing, speed, now) }
    }

    /** 路线模式：从 routeOffset 处、按当前档位速度、自 routeStartTs 起继续（须持 [sessionLock]） */
    private fun requestRouteWriteLocked(now: Long, preset: SpeedPreset) {
        val routePath = path ?: return
        val offset = routeOffset
        val start = routeStartTs
        SpoofingState.startTimestamp = start
        SpoofingState.routeDistanceOffset = offset
        SpoofingState.isRouteMode = true
        SpoofingState.simMode = preset.name
        // 从 RoutePath 还原每点 waitSec，随配置下发（B17-F6）：此前重建 RoutePoint(lat,lng) 把
        // 暂停继续/换速时的红绿灯停留归零，Hook 端剩余停留被丢掉
        val points = routePath.points.mapIndexed { i, p -> RoutePoint(p.lat, p.lng, routePath.waitSecs[i]) }
        val stop = stopAtDestination
        enqueueWrite { sink.writeRoute(_state.value.lat, _state.value.lng, _state.value.bearing, preset, points, start, offset, stop) }
    }

    private fun enqueueWrite(block: suspend () -> Unit) {
        // F1 第一道防线：单调写入序号。只有序号更新的写入才能覆盖 pendingWrite——
        // tick 在途晚到的移动写入（旧序号）不得覆盖 joystick 松手刚入队的停止写入（新序号），
        // 否则 Hook 端按 JOYSTICK+speed>0 继续外推最多 3 秒 × 速度（RouteEngine JOYSTICK_MAX_EXTRAPOLATION_MS）
        val seq = writeSeq.incrementAndGet()
        val current = pendingWrite
        if (current == null || seq > current.second) {
            pendingWrite = block to seq
            writeSignal.trySend(Unit)
        }
    }

    /** 录制采样（须持 [recordedLock]）：离上一个点 5 米以上，或 2 米以上且转向超过 25° 时记一个点，直线段不产生冗余点 */
    private fun appendRecordedPointLocked(p: LatLng, force: Boolean) {
        val last = recorded.lastOrNull()
        if (last == null) {
            recorded += p
        } else {
            val d = GeoMath.distance(last, p)
            val turned = recorded.size >= 2 &&
                angleDiff(GeoMath.bearing(recorded[recorded.size - 2], last), GeoMath.bearing(last, p)) >= 25f
            if (!(d >= 5.0 || (d >= 2.0 && turned) || (force && d >= 0.5))) return
            recorded += p
            _state.update { it.copy(recordedDistanceM = it.recordedDistanceM + d) }
        }
        _state.update { it.copy(recordedPointCount = recorded.size) }
    }

    private fun angleDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    companion object {
        private const val TICK_MS = 100L
        private const val WRITE_INTERVAL_MS = 1000L
        private const val MIN_WRITE_INTERVAL_MS = 250L

        /** 速度档位，与界面 SimMode 的速度保持一致 */
        val PRESETS = listOf(
            SpeedPreset("WALKING", 1.4),
            SpeedPreset("RUNNING", 3.0),
            SpeedPreset("CYCLING", 5.5),
            SpeedPreset("DRIVING", 15.0)
        )
    }
}
