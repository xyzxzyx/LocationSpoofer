@file:Suppress(
    "UNUSED_PARAMETER",
    "UNUSED_VARIABLE",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "DEPRECATION",
    "NAME_SHADOWING",
    "FunctionName",
    "PrivatePropertyName",
    "SpellCheckingInspection",
    "RedundantUnitReturnType",
    "RemoveRedundantQualifierName",
    "OPT_IN_USAGE",
    "unused",
    "UnusedImport"
)

package com.vincenthzr.locationspoofer.xposed.hooks

import android.annotation.SuppressLint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.vincenthzr.locationspoofer.utils.GaitTemplate
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.utils.RouteEngine
import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers
import org.json.JSONObject
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object SensorStepHooker {

    data class CapturedSensorListener(
        val listener: Any,
        val sensor: Sensor?,
        val handler: Handler?
    )

    val capturedListeners = CopyOnWriteArrayList<CapturedSensorListener>()
    private val hookedListenerClasses = ConcurrentHashMap<Class<*>, Boolean>()

    // 真实计步器自开机以来单调递增：换会话 / 摇杆每次写配置导致 start_timestamp 变化时，
    // 把已累计的步数接续为新的起点，而不是回到初始值
    private const val INITIAL_BOOT_STEPS = 2350.0
    @Volatile private var stepBase: Double = INITIAL_BOOT_STEPS
    @Volatile private var lastStepsFloat: Double = INITIAL_BOOT_STEPS
    @Volatile private var lastStepInitTime: Long = 0L

    @Volatile private var cachedTemplateSource: String? = null
    @Volatile private var cachedTemplate: GaitTemplate? = null
    /** 上次 detector 子事件派发时刻：按步频间隔调度逐步事件（B39-F9） */
    @Volatile private var lastDetectorDispatchAt = 0L

    // 缓存虚拟 Sensor 实例
    private var mockStepCounterSensor: Sensor? = null
    private var mockStepDetectorSensor: Sensor? = null
    private var mockAccelerometerSensor: Sensor? = null

    // 跟踪 handle 到 sensor type 的映射
    private val handleToTypeMap = ConcurrentHashMap<Int, Int>()

    /**
     * 自排除（B32-X2/B39-F12）：本应用自身（采集真实环境）读到的传感器数据保持真实。
     * 模块在自身进程里也会被注入（LSPosed 作用域包含模块自身），SensorStepHooker 是独立
     * object 而非 LocationHooker 扩展，包名与 [LocationHooker.currentPackageName] 同源——
     * 经 [XposedHelpers.module] 读取，与该文件 readConfig() 的取法一致。
     */
    private fun isSelfProcess(): Boolean =
        XposedHelpers.isModuleInitialized() &&
            (XposedHelpers.module as? LocationHooker)?.currentPackageName?.substringBefore(":") == APP_PACKAGE_NAME

    fun hookSensorStepSimulation(classLoader: ClassLoader) {
        val targetClasses = listOf(
            "android.hardware.SensorManager",
            "android.hardware.SystemSensorManager"
        )

        for (className in targetClasses) {
            val managerClass = XposedHelpers.findClassIfExists(className, classLoader) ?: continue

            // 1. Hook getDefaultSensor: 当设备无物理计步传感器时注入虚拟 Sensor
            try {
                XposedHelpers.hookAllMethods(managerClass, "getDefaultSensor") { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    val type = (chain.args.firstOrNull() as? Int) ?: return@hookAllMethods result
                    if (result == null && (type == Sensor.TYPE_STEP_COUNTER || type == Sensor.TYPE_STEP_DETECTOR)) {
                        return@hookAllMethods getOrCreateMockSensor(type, classLoader)
                    }
                    return@hookAllMethods result
                }
            } catch (_: Throwable) {}

            // 2. Hook getSensorList
            try {
                XposedHelpers.hookAllMethods(managerClass, "getSensorList") { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    val type = (chain.args.firstOrNull() as? Int) ?: return@hookAllMethods result
                    if (type == Sensor.TYPE_STEP_COUNTER || type == Sensor.TYPE_STEP_DETECTOR) {
                        if (result is List<*> && result.isEmpty()) {
                            val mock = getOrCreateMockSensor(type, classLoader)
                            if (mock != null) return@hookAllMethods listOf(mock)
                        }
                    }
                    return@hookAllMethods result
                }
            } catch (_: Throwable) {}

            // 3. Hook registerListener / registerListenerImpl
            val regMethods = listOf("registerListener", "registerListenerImpl")
            for (methodName in regMethods) {
                try {
                    XposedHelpers.hookAllMethods(managerClass, methodName) { chain, _ ->
                        val args = chain.args
                        var listener: Any? = null
                        var sensor: Sensor? = null
                        var handler: Handler? = null

                        for (arg in args) {
                            if (arg != null) {
                                if (arg is SensorEventListener || LocationHooker.hasTypeByName(arg.javaClass, "android.hardware.SensorEventListener")) {
                                    listener = arg
                                } else if (arg is Sensor) {
                                    sensor = arg
                                } else if (arg is Handler) {
                                    handler = arg
                                }
                            }
                        }

                        // 自排除（B32-X2/B39-F12）：本应用自身的监听器不捕获、不注入步数
                        if (listener != null && !isSelfProcess()) {
                            val targetSensor = sensor ?: getOrCreateMockSensor(Sensor.TYPE_STEP_COUNTER, classLoader)
                            if (targetSensor != null && (targetSensor.type == Sensor.TYPE_STEP_COUNTER || targetSensor.type == Sensor.TYPE_STEP_DETECTOR || targetSensor.type == Sensor.TYPE_ACCELEROMETER)) {
                                val entry = CapturedSensorListener(listener, targetSensor, handler)
                                if (!capturedListeners.any { it.listener === listener && it.sensor?.type == targetSensor.type }) {
                                    capturedListeners.add(entry)
                                }

                                val handle = getSensorHandle(targetSensor)
                                // 写 handleToTypeMap 前校验未占用（B39-F10）：handle 已被其它
                                // sensor 占用时不覆盖，防 dispatchSensorEvent 按 handle 串型改写真实事件
                                if (handle != null) {
                                    handleToTypeMap.putIfAbsent(handle, targetSensor.type)
                                }

                                // 动态 Hook 该 Listener 的具体实现类中的 onSensorChanged 方法
                                hookConcreteListenerClass(listener.javaClass, classLoader)
                            }
                        }

                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                } catch (_: Throwable) {}
            }

            // 4. Hook unregisterListener / unregisterListenerImpl
            val unregMethods = listOf("unregisterListener", "unregisterListenerImpl")
            for (methodName in unregMethods) {
                try {
                    XposedHelpers.hookAllMethods(managerClass, methodName) { chain, _ ->
                        val args = chain.args
                        val listener = args.firstOrNull { it != null && (it is SensorEventListener || LocationHooker.hasTypeByName(it.javaClass, "android.hardware.SensorEventListener")) }
                        if (listener != null) {
                            // 两参重载（listener, sensor）按 (listener, sensor.type) 精确移除（B39-X2）：
                            // 一刀切 removeAll 会把同一监听器在其它传感器上的注册也拆掉
                            val sensorArg = args.getOrNull(1) as? Sensor
                            if (sensorArg != null) {
                                capturedListeners.removeAll {
                                    it.listener === listener && it.sensor?.type == sensorArg.type
                                }
                            } else {
                                capturedListeners.removeAll { it.listener === listener }
                            }
                        }
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                } catch (_: Throwable) {}
            }
        }

        // 5. Hook SystemSensorManager$SensorEventQueue.dispatchSensorEvent 底层原生分发接口
        hookSensorEventQueue(classLoader)
    }

    private fun hookSensorEventQueue(classLoader: ClassLoader) {
        try {
            val eventQueueClass = XposedHelpers.findClassIfExists("android.hardware.SystemSensorManager\$SensorEventQueue", classLoader)
                ?: XposedHelpers.findClassIfExists("android.hardware.SystemSensorManager\$BaseEventQueue", classLoader)
                ?: return

            XposedHelpers.hookAllMethods(eventQueueClass, "dispatchSensorEvent") { chain, _ ->
                val config = (XposedHelpers.module as? LocationHooker)?.readConfig()
                // 自排除（B32-X2/B39-F12）：本应用自身的传感器事件保持真实
                if (!isSelfProcess() &&
                    config != null && config.optBoolean("active", false) && config.optBoolean("enable_step_simulation", true)
                ) {
                    val handle = chain.args.firstOrNull() as? Int
                    val values = chain.args.getOrNull(1) as? FloatArray

                    if (handle != null && values != null) {
                        val sensorType = handleToTypeMap[handle]
                        // 统一以锚定后的当前位置门控（B32-X1/B39-F4）：到达终点后 speed 回 0，
                        // 不再按配置 speed_m_s 永续改写计数/detector/振动
                        val motion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))

                        if (sensorType == Sensor.TYPE_STEP_COUNTER) {
                            // 到达终点后停推进但仍持续报冻结值：calculateCurrentSteps 在静止时
                            // 返回冻结的 lastStepsFloat，避免从伪造总数跳回真实硬件计数
                            values[0] = calculateCurrentSteps(config).toFloat()
                        } else if (sensorType == Sensor.TYPE_STEP_DETECTOR) {
                            if (motion.speed > 0.1) {
                                values[0] = 1.0f
                            }
                        } else if (sensorType == Sensor.TYPE_ACCELEROMETER && values.size >= 3) {
                            if (motion.speed > 0.1) {
                                applySyntheticVibration(values, config, motion.speed.toDouble())
                            }
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    internal fun saveReloadState(): Array<Any?> = arrayOf(
        capturedListeners.map { arrayOf<Any?>(it.listener, it.sensor, it.handler) }.toTypedArray(),
        stepBase, lastStepsFloat, lastStepInitTime,
        mockStepCounterSensor, mockStepDetectorSensor, mockAccelerometerSensor,
        handleToTypeMap.map { arrayOf(it.key, it.value) }.toTypedArray()
    )

    internal fun clearReloadState() { capturedListeners.clear(); hookedListenerClasses.clear() }

    internal fun restoreReloadState(value: Any?) {
        val state = value as? Array<*> ?: return
        (state.getOrNull(0) as? Array<*>)?.filterIsInstance<Array<*>>()?.forEach {
            capturedListeners.add(CapturedSensorListener(it[0]!!, it[1] as? Sensor, it[2] as? Handler))
            hookConcreteListenerClass(it[0]!!.javaClass, it[0]!!.javaClass.classLoader ?: ClassLoader.getSystemClassLoader())
        }
        stepBase = state[1] as Double
        lastStepsFloat = state[2] as Double
        lastStepInitTime = state[3] as Long
        mockStepCounterSensor = state[4] as? Sensor
        mockStepDetectorSensor = state[5] as? Sensor
        mockAccelerometerSensor = state[6] as? Sensor
        (state[7] as? Array<*>)?.filterIsInstance<Array<*>>()?.forEach {
            handleToTypeMap[it[0] as Int] = it[1] as Int
        }
    }

    /**
     * 动态 Hook 具体的 Listener 实现类（如 Keep 的 StepListener）
     */
    private fun hookConcreteListenerClass(clazz: Class<*>, classLoader: ClassLoader) {
        if (hookedListenerClasses.putIfAbsent(clazz, true) == null) {
            try {
                XposedHelpers.hookAllMethods(clazz, "onSensorChanged") { chain, _ ->
                    val event = chain.args.firstOrNull() as? SensorEvent
                    if (event != null && event.sensor != null && !isSelfProcess()) {
                        val config = (XposedHelpers.module as? LocationHooker)?.readConfig()
                        if (config != null && config.optBoolean("active", false) && config.optBoolean("enable_step_simulation", true)) {
                            // 统一以锚定后的当前位置门控（B32-X1/B39-F4）：到达终点后 speed 回 0，
                            // 去掉按配置 speed_m_s 的回退，计数/detector/振动一并停
                            val motion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))
                            val speed = motion.speed.toDouble()
                            if (event.sensor.type == Sensor.TYPE_STEP_COUNTER && event.values.isNotEmpty()) {
                                // 到达终点后停推进但仍持续报冻结值：calculateCurrentSteps 在静止时
                                // 返回冻结的 lastStepsFloat，避免从伪造总数跳回真实硬件计数
                                event.values[0] = calculateCurrentSteps(config).toFloat()
                                event.timestamp = SystemClock.elapsedRealtimeNanos()
                            } else if (event.sensor.type == Sensor.TYPE_STEP_DETECTOR && event.values.isNotEmpty()) {
                                if (speed > 0.1) {
                                    event.values[0] = 1.0f
                                    event.timestamp = SystemClock.elapsedRealtimeNanos()
                                }
                            } else if (event.sensor.type == Sensor.TYPE_ACCELEROMETER && event.values.size >= 3 && speed > 0.1) {
                                applySyntheticVibration(event.values, config, speed)
                                event.timestamp = SystemClock.elapsedRealtimeNanos()
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
            } catch (_: Throwable) {}
        }
    }

    private fun applySyntheticVibration(values: FloatArray, config: JSONObject, speed: Double) {
        val now = System.currentTimeMillis()
        // 统一以锚定后的当前位置为准（B32-X1/B39-F4）：calculateCurrentPosition(...).speed
        // ——静止（speed≈0，到达终点也回 0 速度）时不再叠加振动
        val motion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))
        if (motion.speed <= 0.01) return
        val stepsFloat = calculateCurrentStepsFloat(config, now)
        val synthetic = RouteEngine.realismSession(config).accelerometer(stepsFloat, motion.speed.toDouble(), gaitTemplate(config))
        values[0] = synthetic[0]
        values[1] = synthetic[1]
        values[2] = synthetic[2]
    }

    /** 用户录制的步态模板（配置里的编码字符串），按字符串内容缓存解码结果 */
    private fun gaitTemplate(config: JSONObject): GaitTemplate? {
        val source = config.optString("gait_template", "")
        if (source != cachedTemplateSource) {
            cachedTemplate = GaitTemplate.decode(source)
            cachedTemplateSource = source
        }
        return cachedTemplate
    }

    /**
     * 计算当前仿真总步数
     */
    fun calculateCurrentSteps(config: JSONObject, now: Long = System.currentTimeMillis()): Long =
        calculateCurrentStepsFloat(config, now).toLong()

    /** 连续的累计步数：整数部分是步数，小数部分是当前这一步的相位，供加速度波形对齐 */
    private fun calculateCurrentStepsFloat(config: JSONObject, now: Long): Double {
        val startTime = config.optLong("start_timestamp", now)
        if (lastStepInitTime != startTime) {
            lastStepInitTime = startTime
            stepBase = lastStepsFloat
        }

        // 统一以锚定后的当前位置门控（B32-X1/B39-F4）：到达终点（pos.arrived → speed=0）或静止时
        // 冻结累计步数，不再按配置 speed_m_s 永续推进
        val motion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))
        if (motion.speed <= 0.01) return lastStepsFloat

        val elapsedSec = ((now - startTime).coerceAtLeast(0L)) / 1000.0
        val isAutoCadence = config.optBoolean("is_auto_cadence", true)
        val baseCadence = if (isAutoCadence) {
            calculateAutoCadence(motion.speed.toDouble())
        } else {
            config.optInt("step_cadence_spm", 165).coerceIn(60, 240)
        }

        val steps = stepBase + RouteEngine.realismSession(config, startTime).steps(baseCadence.toDouble(), elapsedSec)
        lastStepsFloat = steps
        return steps
    }

    /**
     * 智能根据速度自动计算匹配的生理步频 (SPM, 步/分钟)
     */
    fun calculateAutoCadence(speedMs: Double): Int {
        return when {
            speedMs <= 0.8 -> 95 // 慢走
            speedMs <= 1.5 -> (100 + (speedMs - 0.8) / 0.7 * 25).toInt() // 快走 100~125 SPM
            speedMs <= 2.8 -> (135 + (speedMs - 1.5) / 1.3 * 25).toInt() // 慢跑 135~160 SPM
            speedMs <= 4.0 -> (160 + (speedMs - 2.8) / 1.2 * 20).toInt() // 匀速跑 160~180 SPM
            speedMs <= 5.5 -> (180 + (speedMs - 4.0) / 1.5 * 15).toInt() // 快跑 180~195 SPM
            else -> 200 // 冲刺 200 SPM
        }
    }

    /**
     * 由 ConfigPoller 每秒主动向监听器推送计步事件（仅在运动路线模拟中生效）
     */
    fun dispatchStepEvents(config: JSONObject, classLoader: ClassLoader) {
        // 自排除（B32-X2/B39-F12/B31-X1 残留）：与注册捕获、dispatchSensorEvent、
        // onSensorChanged 三个入口一致——模块自身进程不接收主动推送的合成步数/
        // detector/加速度事件；不依赖调用方（LocationHooker worker 循环对自进程
        // 已 continue 跳过）的纪律，未来新增调用点也不会向自进程推送
        if (isSelfProcess()) return
        if (!config.optBoolean("active", false)) return
        val enableStep = config.optBoolean("enable_step_simulation", true)
        if (!enableStep) return

        val now = System.currentTimeMillis()
        // 统一以锚定后的当前位置门控（B32-X1/B39-F4）：静止（含到达终点回 0 速度）即
        // 停步数推进、停 detector、停振动
        val motion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))
        if (motion.speed <= 0.01) return
        val speed = motion.speed.toDouble()

        val totalSteps = calculateCurrentSteps(config, now)

        val listeners = capturedListeners.toList()
        if (listeners.isEmpty()) return

        val cadence = if (config.optBoolean("is_auto_cadence", true)) {
            calculateAutoCadence(speed)
        } else {
            config.optInt("step_cadence_spm", 165).coerceIn(60, 240)
        }
        // 按 calculateAutoCadence 步频调度逐步子事件（B39-F9 复审修法）：派发方是 1 秒
        // 配置轮询线程（LocationHooker.kt 配置循环 Thread.sleep(1000)），stepIntervalMs
        // （95~200 SPM → 300~631ms）恒小于 tick 间隔——必须在本 tick 内补发
        // ceil(elapsedSinceLast / stepIntervalMs) 个 detector 子事件，使 detector 事件率
        // 与计数值按 SPM 增长的口径一致；单个 1.0 事件每秒一次的旧行为是 1Hz vs N-SPM 的比率分裂
        val stepIntervalMs = (60_000.0 / cadence).coerceIn(100.0, 1200.0)
        // >2s 间隔检测必须先于 elapsedMs/detectorCount 计算（B39-F9 洪泛残留修复）：
        // 静止/到达/摇杆停推时上面已提前 return、锚点停更，恢复运动的首个 tick 里
        // now-lastDetectorDispatchAt 是整段停顿时长——若不先重置，detectorCount 会被钳到
        // 32 并当 tick 连发 32 个 detector 子事件，而计数值同 tick 只前进约 1-3 步（start_timestamp
        // 重置后 elapsedSec≈1s），事件率与计数增量比例 ~10:1。停顿段计数值同样冻结
        // （calculateCurrentStepsFloat 在 speed<=0.01 时返回冻结值），故恢复 tick 不补发
        // 停顿期间的 detector 子事件、只重置锚点，与真实计步硬件停步不产生事件的口径一致
        val resumedAfterGap = lastDetectorDispatchAt != 0L && now - lastDetectorDispatchAt > 2_000L
        if (resumedAfterGap) lastDetectorDispatchAt = now
        val elapsedMs = (now - lastDetectorDispatchAt).coerceAtLeast(0L)
        // 每个待发步的触发时刻序列：last+interval, last+2*interval, ... ≤ now
        val detectorCount = if (lastDetectorDispatchAt == 0L) {
            1 // 首次派发：从 0 步开始记一步，避免永远不发
        } else if (resumedAfterGap) {
            0 // 恢复 tick：当 tick 钳为 0，只重置锚点，下个 tick 起按步频正常调度
        } else {
            (elapsedMs / stepIntervalMs).toInt().coerceIn(0, 32) // 32 上限防极端时钟跳变洪泛
        }
        if (detectorCount > 0) {
            lastDetectorDispatchAt += (detectorCount * stepIntervalMs).toLong()
            // 时钟大幅回拨/前跳时防累积漂移：落后超过一个 tick 就重置锚点到 now
            //（正常推进时重置后 now-lastDetectorDispatchAt < stepIntervalMs<=1200 < 2s，
            // 不会再触发；停顿恢复场景已由上面的 resumedAfterGap 前置处理）
            if (now - lastDetectorDispatchAt > 2_000L) lastDetectorDispatchAt = now
        }

        for (entry in listeners) {
            val listener = entry.listener
            val sensor = entry.sensor ?: continue
            val targetHandler = entry.handler ?: Handler(Looper.getMainLooper())

            when (sensor.type) {
                Sensor.TYPE_STEP_COUNTER -> {
                    val event = createSensorEvent(sensor, floatArrayOf(totalSteps.toFloat()))
                    if (event != null) {
                        targetHandler.post {
                            try {
                                if (listener is SensorEventListener) {
                                    listener.onSensorChanged(event)
                                } else {
                                    XposedHelpers.callMethod(listener, "onSensorChanged", event)
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
                Sensor.TYPE_STEP_DETECTOR -> {
                    // 一个 tick 内连发 detectorCount 个 1.0 子事件（B39-F9 复审修法）：
                    // 每个子事件代表一步，与计数值按 SPM 的增量对齐
                    if (speed > 0.1 && detectorCount > 0) {
                        repeat(detectorCount) { stepNo ->
                            val event = createSensorEvent(sensor, floatArrayOf(1.0f))
                            if (event != null) {
                                targetHandler.post {
                                    try {
                                        if (listener is SensorEventListener) {
                                            listener.onSensorChanged(event)
                                        } else {
                                            XposedHelpers.callMethod(listener, "onSensorChanged", event)
                                        }
                                    } catch (_: Throwable) {}
                                }
                            }
                        }
                    }
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    if (speed > 0.1) {
                        val rawValues = floatArrayOf(0f, 0f, 9.8f)
                        applySyntheticVibration(rawValues, config, speed)
                        val event = createSensorEvent(sensor, rawValues)
                        if (event != null) {
                            targetHandler.post {
                                try {
                                    if (listener is SensorEventListener) {
                                        listener.onSensorChanged(event)
                                    } else {
                                        XposedHelpers.callMethod(listener, "onSensorChanged", event)
                                    }
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                }
            }
        }
    }

    // mHandle 是 Sensor 的私有隐藏字段：targetSdk 37+ 反射会被 hidden API 限制拦截并抛异常，
    // 因此这里只做尽力而为的探测——失败返回 null，调用方已有 null 兜底（不写 handleToTypeMap）。
    @SuppressLint("SoonBlockedPrivateApi")
    private fun getSensorHandle(sensor: Sensor): Int? {
        return try {
            val handleField = Sensor::class.java.getDeclaredField("mHandle")
            handleField.isAccessible = true
            handleField.getInt(sensor)
        } catch (_: Throwable) {
            null
        }
    }

    private fun getOrCreateMockSensor(type: Int, classLoader: ClassLoader): Sensor? {
        if (type == Sensor.TYPE_STEP_COUNTER && mockStepCounterSensor != null) return mockStepCounterSensor
        if (type == Sensor.TYPE_STEP_DETECTOR && mockStepDetectorSensor != null) return mockStepDetectorSensor
        if (type == Sensor.TYPE_ACCELEROMETER && mockAccelerometerSensor != null) return mockAccelerometerSensor

        try {
            val sensorClass = Class.forName("android.hardware.Sensor", false, classLoader)
            val constructor: Constructor<*> = sensorClass.getDeclaredConstructor()
            constructor.isAccessible = true
            val sensor = constructor.newInstance() as Sensor

            setSensorField(sensor, "mType", type)
            setSensorField(sensor, "mName", when(type) {
                Sensor.TYPE_STEP_COUNTER -> "Step Counter Sensor"
                Sensor.TYPE_STEP_DETECTOR -> "Step Detector Sensor"
                else -> "Accelerometer Sensor"
            })
            setSensorField(sensor, "mVendor", "Android")
            setSensorField(sensor, "mVersion", 1)
            setSensorField(sensor, "mResolution", 1.0f)
            setSensorField(sensor, "mPower", 0.05f)

            // mHandle 唯一化（B39-F10）：默认 0 会与真实传感器 handle 冲突，
            // dispatchSensorEvent 按 handle 查 handleToTypeMap 会串型改写真实事件。
            // 从高位段取 handleToTypeMap 未占用的 handle 写入 mHandle（写前校验，冲突则 +1 探测）
            val probeHandle = getSensorHandle(sensor)
            if (probeHandle != null) {
                var candidate = MOCK_HANDLE_BASE + type
                while (handleToTypeMap.containsKey(candidate) && candidate < Int.MAX_VALUE) candidate++
                if (probeHandle != candidate) setMockHandle(sensor, candidate)
            }

            when (type) {
                Sensor.TYPE_STEP_COUNTER -> mockStepCounterSensor = sensor
                Sensor.TYPE_STEP_DETECTOR -> mockStepDetectorSensor = sensor
                Sensor.TYPE_ACCELEROMETER -> mockAccelerometerSensor = sensor
            }
            return sensor
        } catch (_: Throwable) {
            return null
        }
    }

    /** 伪造传感器句柄的高位基址：真实 handle 是小整数（0..n），高位段永不冲突 */
    private const val MOCK_HANDLE_BASE = 0x4000_0000

    /**
     * 写伪造传感器的 mHandle（B39-F10）。mHandle 是 hidden API，targeting API 37+ 反射会被
     * hidden-API 限制拦下抛异常——这里是尽力而为：失败静默跳过，handle 保持默认值时调用方
     * 本就有 null 兜底（不写 handleToTypeMap）。
     */
    @SuppressLint("SoonBlockedPrivateApi")
    private fun setMockHandle(sensor: Sensor, handle: Int) {
        try {
            val handleField = Sensor::class.java.getDeclaredField("mHandle")
            handleField.isAccessible = true
            handleField.setInt(sensor, handle)
        } catch (_: Throwable) {
        }
    }

    private fun setSensorField(sensor: Sensor, fieldName: String, value: Any) {
        try {
            val field: Field = Sensor::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            field.set(sensor, value)
        } catch (_: Throwable) {}
    }

    private fun createSensorEvent(sensor: Sensor, values: FloatArray): SensorEvent? {
        try {
            val eventConstructor = SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
            eventConstructor.isAccessible = true
            val event = eventConstructor.newInstance(values.size) as SensorEvent
            System.arraycopy(values, 0, event.values, 0, values.size)

            val sensorField = SensorEvent::class.java.getDeclaredField("sensor")
            sensorField.isAccessible = true
            sensorField.set(event, sensor)

            val timestampField = SensorEvent::class.java.getDeclaredField("timestamp")
            timestampField.isAccessible = true
            timestampField.setLong(event, SystemClock.elapsedRealtimeNanos())

            val accuracyField = SensorEvent::class.java.getDeclaredField("accuracy")
            accuracyField.isAccessible = true
            accuracyField.setInt(event, 3) // SENSOR_STATUS_ACCURACY_HIGH

            return event
        } catch (_: Throwable) {
            try {
                // Fallback 1: search any constructors
                val constructors = SensorEvent::class.java.declaredConstructors
                for (ctor in constructors) {
                    ctor.isAccessible = true
                    val paramTypes = ctor.parameterTypes
                    val args = arrayOfNulls<Any>(paramTypes.size)
                    for (i in args.indices) {
                        if (paramTypes[i] == Int::class.javaPrimitiveType) args[i] = values.size
                    }
                    val event = ctor.newInstance(*args) as SensorEvent
                    System.arraycopy(values, 0, event.values, 0, values.size)
                    try {
                        val sf = SensorEvent::class.java.getDeclaredField("sensor")
                        sf.isAccessible = true
                        sf.set(event, sensor)
                        val tf = SensorEvent::class.java.getDeclaredField("timestamp")
                        tf.isAccessible = true
                        tf.setLong(event, SystemClock.elapsedRealtimeNanos())
                        val af = SensorEvent::class.java.getDeclaredField("accuracy")
                        af.isAccessible = true
                        af.setInt(event, 3)
                    } catch (_: Throwable) {}
                    return event
                }
            } catch (_: Throwable) {}

            try {
                // Fallback 2: sun.misc.Unsafe.allocateInstance
                val unsafeClass = Class.forName("sun.misc.Unsafe")
                val theUnsafeField = unsafeClass.getDeclaredField("theUnsafe")
                theUnsafeField.isAccessible = true
                val unsafe = theUnsafeField.get(null)
                val allocateMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
                val event = allocateMethod.invoke(unsafe, SensorEvent::class.java) as SensorEvent

                val valuesField = SensorEvent::class.java.getDeclaredField("values")
                valuesField.isAccessible = true
                val arr = FloatArray(values.size)
                System.arraycopy(values, 0, arr, 0, values.size)
                valuesField.set(event, arr)

                val sf = SensorEvent::class.java.getDeclaredField("sensor")
                sf.isAccessible = true
                sf.set(event, sensor)

                val tf = SensorEvent::class.java.getDeclaredField("timestamp")
                tf.isAccessible = true
                tf.setLong(event, SystemClock.elapsedRealtimeNanos())

                val af = SensorEvent::class.java.getDeclaredField("accuracy")
                af.isAccessible = true
                af.setInt(event, 3)
                return event
            } catch (_: Throwable) {}

            return null
        }
    }
}
