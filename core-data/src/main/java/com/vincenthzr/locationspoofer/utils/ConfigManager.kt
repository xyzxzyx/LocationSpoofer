package com.vincenthzr.locationspoofer.utils

import android.content.Context
import android.location.Geocoder
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import com.vincenthzr.locationspoofer.utils.CoordinateUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

class ConfigManager(private val context: Context, private val rootManager: RootManager) {

    companion object {
        /** desired_config 的 route_points 上限（route_points 加固）：超限序列化前均匀抽稀 */
        private const val MAX_CONFIG_ROUTE_POINTS = 10_000
    }

    // system_hook_packages 是独立于每次模拟会话的常驻勾选项（在"系统级模拟应用"页面里配置），
    // 不随 lat/lng/active 这类瞬时状态一起在调用方逐层透传，这里每次发布时直接读取最新值即可。
    private val settingsManager = SettingsManager(context)

    // 单调递增的会话序号：saveConfig(active=false) 时递增。晚到的旧会话 saveConfig(active=true)
    // 携带旧序号，writeLocked 直接丢弃，防止覆盖用户已停止的会话（停止-启动竞态）。
    @Volatile private var sessionSeq = 0L
    /** 调用方在启动会话前领取的序号；与 stopSpoofing 的递增对齐 */
    fun acquireSessionToken(active: Boolean): Long =
        if (active) sessionSeq else ++sessionSeq

    /** 当前活跃会话的序号（不递增）；带它写入的 active=true 配置在停止后被 writeLocked 丢弃 */
    fun currentSessionToken(): Long = sessionSeq

    // ---- 逆地理缓存：组成组原子化（B27-F2/B25-X1 收尾）----
    /**
     * 逆地理编码结果的不可变快照：8 个地址字段 + 书签两点（上次成功反查的坐标）作为一个整体。
     * 单个 @Volatile 引用整体替换（成组原子发布）：读方一次读取即得内部一致的一组地址，
     * 不会出现 province 与 district 取自不同刷新点的撕裂组合——逐字段 @Volatile 只保证
     * 单字段可见性，不成组。
     */
    private data class GeocodeSnapshot(
        val province: String,
        val city: String,
        val district: String,
        val street: String,
        val streetNum: String,
        val addressText: String,
        val country: String,
        val poiName: String,
        /** 书签：上次成功逆地理编码的坐标（500 米节流基准），随地址组一起原子生效/保留 */
        val lat: Double,
        val lng: Double
    )

    @Volatile private var geocodeSnapshot =
        GeocodeSnapshot("", "", "", "", "", "", "", "", -999.0, -999.0)

    /**
     * 快照发布锁：runGeocode 的"复查目标 + 整体赋值"与 startGeocodePrefetch 的"换目标"在此互斥。
     * 旧任务没有挂起点，cancel() 中断不了它——换目标先于新任务发起并在同一把锁内完成，
     * 迟到的旧任务在锁内复查目标时要么看到新目标而放弃写入，要么在新任务发布前完成写入
     * （随后被新任务覆盖）；两种时序都不可能把整组旧字段晚于新结果写回。
     */
    private val geocodePublishLock = Any()

    // ---- 逆地理编码预取（在写锁之外进行，锁内只读缓存字段）----
    /** 单飞句柄：同时只有一个 Geocoder 调用在跑，后到请求若目标未变则直接复用在跑结果 */
    @Volatile private var geocodeTargetLat = Double.NaN
    @Volatile private var geocodeTargetLng = Double.NaN
    @Volatile private var geocodeJob: Job? = null

    suspend fun saveConfig(
        lat: Double,
        lng: Double,
        active: Boolean,
        simMode: String = "STILL",
        simBearing: Float = 0f,
        startTimestamp: Long = System.currentTimeMillis(),
        routePoints: List<RoutePoint> = emptyList(),
        isRouteMode: Boolean = false,
        wifiJson: String = "[]",
        appCoordinateSystems: Map<String, String> = emptyMap(),
        cellJson: String = "[]",
        bluetoothJson: String = "[]",
        mockWifi: Boolean = true,
        mockCell: Boolean = true,
        mockBluetooth: Boolean = true,
        enableJitter: Boolean = true,
        altitude: Double = 0.0,
        satelliteCount: Int = 20,
        speedMs: Double = 0.0,
        stopAtDestination: Boolean = false,
        enableStepSimulation: Boolean = true,
        stepCadenceSpm: Int = 165,
        isAutoCadence: Boolean = true,
        /** 会话序号：由调用方通过 [acquireSessionToken] 领取；-1 表示无序号（不过期校验） */
        sessionToken: Long = -1L
    ): Boolean = withContext(Dispatchers.IO) {
        // 读取（逆地理缓存字段）、构建、写入整体纳入 writeMutex：并发发布各自拼出的 JSON
        // 不再基于不同时刻的缓存/状态互相覆盖（此前只有落盘与发布在锁内，构建在锁外）。
        writeMutex.withLock {
            // 会话序号门禁前置：停止方递增 sessionSeq 之后，晚到的旧会话 active=true 写入
            // 在构建 JSON 之前就丢弃，也不再为已停止的会话发起逆地理预取。
            if (sessionToken >= 0 && sessionToken != sessionSeq) return@withLock false

            // route_points 上限（route_points 加固）：超限均匀抽稀，防止无界路线把
            // desired_config 的 JSON 撑大（拖慢冷启动懒加载解析与恢复遍历）
            val routeArray = JSONArray()
            val cappedRoutePoints = if (routePoints.size > MAX_CONFIG_ROUTE_POINTS) {
                val step = routePoints.size.toDouble() / MAX_CONFIG_ROUTE_POINTS
                List(MAX_CONFIG_ROUTE_POINTS) { idx ->
                    routePoints[(idx * step).toInt().coerceIn(0, routePoints.size - 1)]
                }
            } else routePoints
            cappedRoutePoints.forEach { p ->
                val obj = JSONObject()
                obj.put("lat", p.lat)
                obj.put("lng", p.lng)
                // 红绿灯停留时长随路线下发（B24-F1/B25-F4：UI 设了 waitSec 但序列化把它丢了）
                obj.put("wait_sec", p.waitSec)
                routeArray.put(obj)
            }

            val json = JSONObject().apply {
                // 停止路径 (0,0,false) 不触发逆地理：既不预取也不等待——Geocoder 是同步系统调用，
                // 会拖慢停止链路，且把 (0,0) 换算的地址写进缓存，污染下次会话的地址字段
                if (active && !(lat == 0.0 && lng == 0.0)) {
                    // 逆地理已移出写锁（锁外异步预取）：发起后最多等一个有界窗口让本次写入带上
                    // 新地址；超时/失败时沿用缓存地址，预取成功后的下一次写入补齐
                    startGeocodePrefetch(lat, lng)
                    awaitGeocodePrefetch(lat, lng)
                }
                putPositionWithoutGeocode(this, lat, lng)
                put("active", active)
                put("sim_mode", simMode)
                put("sim_bearing", simBearing.toDouble())
                put("speed_m_s", speedMs)
                put("start_timestamp", startTimestamp)
                put("route_points", routeArray)
                put("is_route_mode", isRouteMode)
                put("stop_at_destination", stopAtDestination)
                putEnvironment(this, wifiJson, cellJson, bluetoothJson)
                put("mock_wifi", mockWifi)
                put("mock_cell", mockCell)
                put("mock_bluetooth", mockBluetooth)
                put("enable_jitter", enableJitter)
                put("altitude", altitude)
                put("satellite_count", satelliteCount)
                put("enable_step_simulation", enableStepSimulation)
                put("step_cadence_spm", stepCadenceSpm)
                put("is_auto_cadence", isAutoCadence)

                val coordSysObj = JSONObject()
                appCoordinateSystems.forEach { (pkg, sys) -> coordSysObj.put(pkg, sys) }
                put("app_coordinate_systems", coordSysObj)

                put("route_distance_offset", SpoofingState.routeDistanceOffset)
                putPersistentSettings(this)
            }
            writeLocked(json, sessionToken)
        }
    }

    private val _writeFailures = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 框架配置发布失败时发出，界面据此提示用户（core-data 没有字符串资源，不在这里直接弹提示） */
    val writeFailures: SharedFlow<Unit> = _writeFailures

    /**
     * 在上一次写入的配置基础上只改动部分字段，其余字段原样保留；常驻设置项每次都刷新为最新值。
     * 暂停、摇杆、周边环境数据、开关设置等局部更新都走这里，避免某个调用方用自己手里过时的整份状态
     * 覆盖掉别人刚写入的字段（例如悬浮窗刚把路线暂停，界面的周边数据刷新又把路线模式写回去）。
     * 还没有配置（未开始模拟）或发布失败时返回 false；未发布的最新状态会在框架重连后重试。
     */
    suspend fun patchConfig(mutate: (JSONObject) -> Unit): Boolean = withContext(Dispatchers.IO) {
        // 读取、修改、写入整体放在锁内：并发的局部更新若各自基于同一份旧配置修改，后写的会冲掉先写的改动
        writeMutex.withLock {
            val base = lastJson ?: return@withLock false
            val json = JSONObject(base.toString())
            mutate(json)
            putPersistentSettings(json)
            writeLocked(json)
        }
    }

    /**
     * 写入坐标及其派生字段（WGS-84 / BD-09 坐标、逆地理编码地址）；移动超过 500 米才重新逆地理编码。
     * 逆地理在写锁之外异步预取（单飞），不阻塞当前 JSON 构建；本笔写入带上最近一次缓存的地址，
     * 预取完成后的下一笔补齐。供 [patchConfig] 锁内的运动/摇杆路径调用（锁内不做同步 Geocoder）。
     * 需在 IO 线程调用。
     */
    fun putPosition(json: JSONObject, lat: Double, lng: Double) {
        startGeocodePrefetch(lat, lng)
        putPositionWithoutGeocode(json, lat, lng)
    }

    /** 只写坐标与派生字段，地址沿用最近一次缓存的逆地理结果（停止路径 / (0,0) 不触发 Geocoder） */
    fun putPositionWithoutGeocode(json: JSONObject, lat: Double, lng: Double) {
        // 一次读取取得内部一致的地址组快照，再逐字段落进 JSON——成组原子，无撕裂组合
        val snap = geocodeSnapshot
        json.put("province", snap.province)
        json.put("city", snap.city)
        json.put("district", snap.district)
        json.put("street", snap.street)
        json.put("streetNum", snap.streetNum)
        json.put("address", snap.addressText)
        json.put("country", snap.country)
        json.put("poiName", snap.poiName)

        val wgs = CoordinateUtils.gcj02ToWgs84(lat, lng)
        val bd = CoordinateUtils.gcj02ToBd09(lat, lng)
        json.put("wgs84_lat", wgs.lat)
        json.put("wgs84_lng", wgs.lng)
        json.put("bd09_lat", bd.lat)
        json.put("bd09_lng", bd.lng)
        json.put("lat", lat)
        json.put("lng", lng)
    }

    fun putEnvironment(json: JSONObject, wifiJson: String, cellJson: String, bluetoothJson: String) {
        val wifiObj = try {
            JSONObject(wifiJson)
        } catch (e: Exception) {
            JSONObject().apply {
                put("isConnected", false)
                put("connectedWifi", JSONObject.NULL)
                put("nearbyWifi", JSONArray())
            }
        }
        json.put("wifi_json", wifiObj)
        // 收藏/导入的 cell/bluetooth JSON 可能是恶意或畸形字符串，直接 JSONArray() 会抛 JSONException 崩进程；
        // 与 wifiJson 同款降级：解析失败回退空数组
        val cellArr = runCatching { JSONArray(cellJson) }.getOrDefault(JSONArray())
        val bluetoothArr = runCatching { JSONArray(bluetoothJson) }.getOrDefault(JSONArray())
        json.put("cell_json", cellArr)
        json.put("bluetooth_json", bluetoothArr)
    }

    /** 会话盐随机源（B32-F3）：仅在 writeMutex 内使用，SecureRandom 自身亦线程安全 */
    private val saltRandom = SecureRandom()

    /**
     * 生成新会话盐（B32-F3）：64 位随机、掩掉符号位保持正数（JSON 紧凑，且不与消费端
     * optLong 兜底 0L 语义混淆），非零（盐=0 时 LocationJitter.seedFor 退化为旧硬编码种子）。
     * 与 start_timestamp 的合成在 [putPersistentSettings] 完成。
     */
    private fun newSessionSalt(): Long {
        val bytes = ByteArray(8)
        saltRandom.nextBytes(bytes)
        var salt = 0L
        for (b in bytes) salt = (salt shl 8) or (b.toLong() and 0xFF)
        salt = salt and Long.MAX_VALUE
        return if (salt == 0L) 1L else salt
    }

    /** 独立于每次模拟会话的常驻设置项，调用方不逐层透传，每次发布时直接读取最新值 */
    private fun putPersistentSettings(json: JSONObject) {
        // 会话盐（B32-F3 跨用户零熵指纹修复）：活跃会话沿用已持久化的盐——暂停恢复（patchConfig）、
        // 进程重建（desired_config 磁盘懒加载恢复）后同一会话盐不变；摇杆每次 writeManual 重写
        // start_timestamp（ConfigMotionSink），若盐跟着重算，波形会每秒漂移（AltitudeModel 同款教训），
        // 故盐一经会话确定就不再随运动写入变化。非活跃/缺盐（上一笔 inactive、旧版本 App 写的
        // 配置、首笔写入）时生成新盐 = 本笔 start_timestamp xor 随机数（与 MotionRealism.Session 的
        // startTimestamp xor SALT 派生先例同构，MotionRealism.kt:96）。盐随配置 JSON 经既有通道
        // 下发到各 Hook 进程与 MockLocationPusher，消费端按 LocationJitter.sessionSalt(config)
        // 读取并派生 SmoothNoise 种子。
        // 本方法只在 writeMutex 内被 saveConfig / patchConfig 调用：读 lastJson 判定
        // "上一笔是否活跃会话"与写入序一致，无并发撕裂。
        val persistedSalt = lastJson
            ?.takeIf { it.optBoolean("active", false) }
            ?.optLong("session_salt", 0L)
            ?.takeIf { it != 0L }
        json.put(
            "session_salt",
            persistedSalt ?: (json.optLong("start_timestamp", 0L) xor newSessionSalt())
        )
        val systemHookPackagesArr = JSONArray()
        settingsManager.getSystemHookPackages().forEach { systemHookPackagesArr.put(it) }
        json.put("system_hook_packages", systemHookPackagesArr)
        json.put("system_hook_global_mode", settingsManager.isSystemHookGlobalMode)
        json.put("debug_dump_system_services", settingsManager.debugDumpSystemServices)
        // 运动真实度：Xposed 端据此给速度、步频、海拔、加速度加起伏；随机强度与速度浮动在会话内取开始时的快照
        json.put("realism_level", SpoofingState.realismLevel.takeIf { it >= 0 } ?: settingsManager.realismLevel)
        json.put("speed_fluctuation_pct", SpoofingState.speedFluctuationPct.takeIf { it >= 0 } ?: settingsManager.speedFluctuationPct)
        json.put("gait_template", if (settingsManager.useGaitTemplate) settingsManager.gaitTemplate else "")
        json.put("altitude_variation_m", settingsManager.altitudeVariationM)
        // 注入/推送节奏（InjectCadence）：缺省值等于旧行为（400/1000），旧配置无感
        json.put("heartbeat_interval_ms", settingsManager.heartbeatIntervalMs)
        json.put("motion_tick_ms", settingsManager.motionTickMs)
    }

    /** saveConfig 携带新地址的有界等待窗口；超过即沿用缓存地址发布，预取结果由下一笔写入补齐 */
    private val geocodeWaitTimeoutMs = 1_500L

    /** 距上次成功逆地理编码点 500 米内不再重复反查 */
    private val geocodeMoveThresholdM = 500f

    /**
     * 写锁外的异步逆地理预取（单飞）：
     * - 已有在跑任务且目标一致 → 直接复用；
     * - 目标已变 → 取消旧任务，为最新目标发起一次；
     * - 目标距上次成功点 500 米内 → 不发起（与原 500 米节流一致）。
     * 锁内只做这些轻量判断，Geocoder 同步调用全部发生在锁外的协程里。
     */
    private fun startGeocodePrefetch(lat: Double, lng: Double) {
        // 快照本身携带书签两点：500 米节流读的是同一份内部一致的组
        val last = geocodeSnapshot
        if (last.lat != -999.0) {
            val dist = FloatArray(1)
            android.location.Location.distanceBetween(last.lat, last.lng, lat, lng, dist)
            if (dist[0] <= geocodeMoveThresholdM) return
        }
        val existingJob = geocodeJob
        if (existingJob?.isActive == true) {
            if (geocodeTargetLat == lat && geocodeTargetLng == lng) return // 同目标，复用在跑结果
            existingJob.cancel()
        }
        // "换目标"即发布操作：与 runGeocode 的"复查目标 + 整体赋值"互斥——
        // 无挂起点的旧任务 cancel() 拦不住，靠这里先换目标让它的落地复查落空
        synchronized(geocodePublishLock) {
            geocodeTargetLat = lat
            geocodeTargetLng = lng
            geocodeJob = scope.launch { runGeocode(lat, lng) }
        }
    }

    /** saveConfig 锁内有限等待预取落地：等到了 → 本笔配置带上新地址；没等到 → 沿用缓存地址 */
    private suspend fun awaitGeocodePrefetch(lat: Double, lng: Double) {
        // 只有为本次坐标发起的预取才需要等待：500 米内未发起、或单飞目标已被别的坐标占据时，
        // 直接沿用缓存地址发布，不为别人的预取白等一个超时窗口
        if (geocodeTargetLat != lat || geocodeTargetLng != lng) return
        val deadline = System.currentTimeMillis() + geocodeWaitTimeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (geocodeJob?.isActive != true) return
            delay(50)
        }
        // 超时：沿用缓存地址（配置其余字段仍为最新），预取完成后的下一笔写入补齐地址
    }

    /**
     * 实际 Geocoder 调用（锁外执行）。书签只在成功拿到地址后才前移：失败保留上一个成功点，
     * 下次写入同一坐标会再次触发重试，不会因失败书签就位而持续发布旧/空地址。
     * 结果落地前校验目标未变：本预取期间调用方又指向了新目标时，旧结果不再写入缓存。
     */
    private fun runGeocode(lat: Double, lng: Double) {
        try {
            val geocoder = android.location.Geocoder(context, java.util.Locale.CHINA)
            // lat/lng 是 GCJ-02，而 Geocoder 按 Android 规范接收 WGS-84；直接传 GCJ-02 会被后端再加密一次，
            // 偏出数百米、反查到错误的街道（issue #62：广州塔 → 赏湖街）
            val wgs = CoordinateUtils.gcj02ToWgs84(lat, lng)

            @Suppress("DEPRECATION")
            val addresses = geocoder.getFromLocation(wgs.lat, wgs.lng, 1)
            if (!addresses.isNullOrEmpty()) {
                val addr = addresses[0]
                // 8 个地址字段 + 书签两点收进一个不可变快照，单个 @Volatile 引用整体替换——
                // 读方要么看到完整的旧组，要么看到完整的新组，永不出现跨刷新点的撕裂组合
                val snapshot = GeocodeSnapshot(
                    province = addr.adminArea ?: "",
                    city = addr.locality ?: addr.subAdminArea ?: "",
                    district = addr.subLocality ?: "",
                    street = addr.thoroughfare ?: "",
                    streetNum = addr.subThoroughfare ?: "",
                    addressText = addr.getAddressLine(0) ?: "",
                    country = addr.countryName ?: "中国",
                    poiName = addr.featureName ?: "",
                    lat = lat,
                    lng = lng
                )
                // 写入前校验目标未变（cancelled job 的迟到来这里也拦截）；复查与赋值在同一把锁内，
                // 与换目标的发布操作互斥，迟到的旧任务不可能晚于新任务覆盖整组字段
                synchronized(geocodePublishLock) {
                    if (geocodeTargetLat != lat || geocodeTargetLng != lng) return
                    geocodeSnapshot = snapshot
                }
            }
        } catch (e: Exception) {
            // 逆地理编码失败时静默降级：书签未推进（快照未替换），下次写入同一坐标会重试
        }
    }

    private val writeMutex = Mutex()

    private val transportPrefs = context.getSharedPreferences("framework_config_state", Context.MODE_PRIVATE)
    private val publisher = FrameworkConfigPublisher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ---- 持久化 desired_config 懒加载：prefs 读取与整体 JSON 解析移出构造期主线程 ----
    // 构造函数可能发生在主线程（Koin single 首次解析），大 route_points 的 JSONObject 树解析
    // 是纯 CPU 工作。构造期只挂 null：磁盘解析由 init 的 IO 协程在 writeMutex 内完成；
    // 未完成期间的读方（currentConfig）回退到磁盘快照，不会把活跃会话误判成无配置。
    @Volatile
    private var lastJson: JSONObject? = null

    /** 磁盘懒加载快照：仅供加载完成前的读方兜底，从不回写权威值 lastJson */
    @Volatile private var diskSnapshot: JSONObject? = null

    /** 磁盘 desired_config 已解析完成（含"磁盘上本来就没有"，或写入方已接管） */
    @Volatile private var desiredLoaded = false
    @Volatile private var publicationPending = false
    private var nextCleanupAttemptAt = 0L

    private fun loadDesiredConfig(): JSONObject? =
        transportPrefs.getString("desired_config", null)?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }

    /** 最近一次写入的完整配置；免 Root 模式在 App 进程里按它推算位置 */
    fun currentConfig(): JSONObject? {
        lastJson?.let { return it }
        // 懒加载兜底：异步解析尚未完成时，首个读方自己取磁盘快照（幂等，不回写权威值）
        if (!desiredLoaded) {
            val snap = diskSnapshot ?: loadDesiredConfig().also { diskSnapshot = it }
            // 双检：读取期间发生了一笔写入（desiredLoaded 已被 writeLocked 置位）→ 以权威值为准
            lastJson?.let { return it }
            return snap
        }
        return null
    }

    init {
        // 磁盘 desired_config 的解析放在 IO 线程懒加载；放进 writeMutex 与写入方互斥，
        // 避免"先写后加载"把磁盘上的旧配置回写覆盖掉刚写入的会话
        scope.launch {
            writeMutex.withLock {
                if (!desiredLoaded) {
                    val persisted = loadDesiredConfig().also { diskSnapshot = it }
                    lastJson = persisted
                    publicationPending = persisted != null
                    desiredLoaded = true
                }
            }
        }
        // StateFlow delivers an already-connected service too, so initialization order is harmless.
        scope.launch {
            XposedModuleStatus.service.collect { service ->
                if (service != null) writeMutex.withLock {
                    publisher.onReconnect()
                    lastJson?.let { publishLocked(it, service) }
                }
            }
        }
        // 3 秒轮询仅在"磁盘配置已加载完成且有未交付配置"时持锁尝试发布：免 Root 模式没有框架
        // 可发布，配置已在 App 内消费（currentConfig / MockLocationPusher）——pending 视为已交付
        // 直接消费掉，轮询随之静止；Root 模式下 publishLocked 成功也会把 pending 复位为 false。
        scope.launch {
            while (isActive) {
                if (!desiredLoaded || !publicationPending) {
                    delay(3_000)
                    continue
                }
                writeMutex.withLock {
                    val service = XposedModuleStatus.mService
                    if (service != null) {
                        if (publicationPending) lastJson?.let {
                            publishLocked(it, service, notifyFailure = false)
                        }
                    } else if (SpoofMode.isMockMode(settingsManager)) {
                        // 免 Root（无框架服务）：App 内已按 lastJson 推算位置，无需向框架发布
                        publicationPending = false
                    }
                }
                delay(3_000)
            }
        }
    }

    /**
     * 会话序号门禁 + 落盘 + 发布（锁内调用）。
     * 序号门禁：停止方递增了 sessionSeq 之后，晚到的旧会话 active=true 写入在这里丢弃。
     * 免 Root 模式没有框架可发布，配置只在 App 内消费（currentConfig / MockLocationPusher），
     * 视为已交付：publicationPending 不置位，待交付轮询随之静止；Root 模式框架掉线时照旧
     * 排队（pending=true），由重连与轮询补发。
     */
    private fun writeLocked(json: JSONObject, sessionToken: Long = -1L): Boolean {
        if (sessionToken >= 0 && sessionToken != sessionSeq) return false
        // 先于磁盘懒加载发生的一笔写入使加载失效：加载协程随后进入锁内时会看到
        // desiredLoaded=true 而直接退出，不再用磁盘旧值覆盖刚写入的会话
        desiredLoaded = true
        // Remember the desired state even if a stop/pause happens while the service is disconnected.
        // Reconnection must never replay an older active session over a newer stop request.
        if (!transportPrefs.edit().putString("desired_config", json.toString()).commit()) {
            _writeFailures.tryEmit(Unit)
            return false
        }
        lastJson = json
        val service = XposedModuleStatus.mService
        if (service == null) {
            // 免 Root 模式没有框架可发布，配置只在 App 内消费（currentConfig / MockLocationPusher），
            // 视为已交付：不置 pending，待交付轮询随之静止
            if (SpoofMode.isMockMode(settingsManager)) return true
            // Root 模式下框架掉线：排队等待重连后重发（重连 collect 分支与待交付轮询都会重试）
            android.util.Log.w("LocationSpoofer", "Framework disconnected; latest configuration queued")
            publicationPending = true
            _writeFailures.tryEmit(Unit)
            return false
        }
        return publishLocked(json, service)
    }

    private fun publishLocked(
        json: JSONObject,
        service: io.github.libxposed.service.XposedService,
        notifyFailure: Boolean = true
    ): Boolean {
        // 强制免 Root 模式时模块仍然生效：发给 Hook 的配置一律视为未激活，避免两种方式同时模拟
        val published = if (SpoofMode.isMockMode(settingsManager)) JSONObject(json.toString()).put("active", false) else json
        return try {
            val prefs = service.getRemotePreferences(FrameworkConfigChannel.GROUP)
            publisher.publish(published.toString(), object : FrameworkConfigStore {
                override fun commit(snapshot: String): Boolean =
                    prefs.edit().putString(FrameworkConfigChannel.SNAPSHOT_KEY, snapshot).commit()

                override fun writeFile(name: String, payload: ByteArray) {
                    ParcelFileDescriptor.AutoCloseOutputStream(service.openRemoteFile(name)).use { it.write(payload) }
                }

                override fun listFiles(): List<String> = service.listRemoteFiles().toList()
                override fun deleteFile(name: String) { service.deleteRemoteFile(name) }
            })
            publicationPending = false
            // Migration runs only after the replacement channel accepted a complete snapshot.
            val now = System.currentTimeMillis()
            if (!transportPrefs.getBoolean("legacy_files_removed", false) && now >= nextCleanupAttemptAt) {
                nextCleanupAttemptAt = now + 60_000
                // Root authorization/cleanup must not delay subsequent stop or coordinate updates.
                scope.launch {
                    if (rootManager.executeCommand(SystemFileCommands.removeLegacyConfigs()) != "ERROR") {
                        transportPrefs.edit().putBoolean("legacy_files_removed", true).apply()
                    }
                }
            }
            true
        } catch (error: Exception) {
            android.util.Log.e("LocationSpoofer", "Framework config publication failed", error)
            publicationPending = true
            if (notifyFailure) _writeFailures.tryEmit(Unit)
            false
        }
    }
}
