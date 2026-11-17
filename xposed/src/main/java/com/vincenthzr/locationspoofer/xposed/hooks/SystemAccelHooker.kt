package com.vincenthzr.locationspoofer.xposed.hooks

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import org.json.JSONObject

/**
 * System-level step/cadence fallback (rebuilt v3 liblocation_accel engine).
 *
 * Runs in system_server only. Installs the native hook on
 * SensorEventConnection::sendEvents, keeps a 15 Hz accelerometer+gravity
 * heartbeat so SensorService keeps flushing batches (the hook fires on every
 * flush; the first flushed connection belongs to system_server itself, uid
 * 1000, which is what the native uid-offset probe looks for), feeds the
 * device's real STEP_COUNTER catalog and the motion snapshot (cadence / gate /
 * target uids) to the engine.
 *
 * Apps do NOT need to be in the LSPosed scope: forgery happens at the
 * SensorService dispatch layer for the configured uids. When an app is also
 * hooked process-side (SensorStepHooker), that path stays authoritative and
 * this one is a no-op for it because real step events are already replaced
 * before they reach the app.
 */
object SystemAccelHooker {

    private const val TAG = "LocationSpoofer"
    private const val LIBRARY_PATH = "/system/lib64/libsensorservice.so"
    private const val BASE_STEPS = 2350.0 // SensorStepHooker.INITIAL_BOOT_STEPS

    @Volatile private var heartbeatThread: HandlerThread? = null
    @Volatile private var sensorManager: SensorManager? = null
    @Volatile private var systemContext: Context? = null
    @Volatile private var nativeInstalled = false
    @Volatile private var catalogReady = false
    @Volatile private var lastAppliedKey: String? = null
    @Volatile private var lastGate = 0.0
    @Volatile private var lastInstallAttemptAt = 0L
    @Volatile private var lastReportedLoadError: String? = null

    @Volatile private var cachedUids: List<Int> = emptyList()
    @Volatile private var cachedUidsKey: String? = null

    private val heartbeatListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {}
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** Entry point: LocationHooker.handleSystemProcess (system_server branch). */
    fun onSystemServerReady(config: JSONObject?) {
        lastInstallAttemptAt = android.os.SystemClock.elapsedRealtime()
        if (nativeInstalled) return
        try {
            if (!SystemAccelNative.ensureLoaded()) {
                // 详情必须透出：状态页此前只显示笼统的 "native load failed"，
                // 真机排查时看不到是 loadLibrary 失败还是找不到解压目录（HyperOS 4.0.5 实证）
                val detail = SystemAccelNative.loadError()
                XposedBridge.log("[SysAccel] native load failed: $detail")
                // 配置轮询会按 5 秒退避反复重试，状态页错误只记录一次，避免每秒刷一条
                if (detail != lastReportedLoadError) {
                    lastReportedLoadError = detail
                    HookStatus.error("hookSystemAccel", IllegalStateException("native load failed: $detail"))
                }
                return
            }
            val status = SystemAccelNative.install(LIBRARY_PATH)
            nativeInstalled = status == "installed"
            XposedBridge.log("[SysAccel] install status=$status")

            val ctx = systemContext()
            if (ctx != null) {
                sensorManager = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                prepareStepCatalog()
                startHeartbeat()
            }
            if (config != null) applyConfig(config)
            XposedBridge.log(
                "[SysAccel] ready: native=$nativeInstalled catalog=$catalogReady " +
                    "status=${SystemAccelNative.compatibilityStatus()}"
            )
        } catch (t: Throwable) {
            XposedBridge.log("[SysAccel] onSystemServerReady error: $t")
            HookStatus.error("hookSystemAccel", t)
        }
    }

    /**
     * 未安装成功时随配置轮询重试（幂等，5 秒退避）。首次安装在 system_server 最早期执行，
     * 此时 SensorService 还没启动、libsensorservice.so 也可能尚未加载，locate/注册都会失败；
     * system_server 不会重启，错过就只能靠这里补装。
     */
    fun ensureInstalled(config: JSONObject?) {
        if (nativeInstalled) return
        if (android.os.SystemClock.elapsedRealtime() - lastInstallAttemptAt < 5_000L) return
        onSystemServerReady(config)
    }

    /** Called from the 1 s config worker in system_server with the latest motion speed. */
    fun onMotionTick(speed: Float, config: JSONObject?) {
        if (!nativeInstalled) return
        lastGate = speed.toDouble()
        if (config != null) applyConfig(config)
    }

    private fun systemContext(): Context? {
        systemContext?.let { return it }
        return try {
            val at = Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null) ?: return null
            val ctx = at.javaClass.getMethod("getSystemContext").invoke(at) as? Context
            systemContext = ctx
            ctx
        } catch (t: Throwable) {
            XposedBridge.log("[SysAccel] systemContext error: $t")
            null
        }
    }

    /**
     * Flattened {handle, type} pairs of the device's real STEP_COUNTER sensors
     * (Sensor.mHandle reflection), mirroring v3 prepareSensorManager.
     */
    @SuppressLint("SoonBlockedPrivateApi")
    private fun prepareStepCatalog() {
        val sm = sensorManager ?: return
        try {
            val handleField = Sensor::class.java.getDeclaredField("mHandle")
            handleField.isAccessible = true
            val sensors = sm.getSensorList(Sensor.TYPE_STEP_COUNTER)
            val pairs = ArrayList<Int>(sensors.size * 2)
            for (s in sensors) {
                pairs.add((handleField.getInt(s)))
                pairs.add(Sensor.TYPE_STEP_COUNTER)
            }
            catalogReady = pairs.isNotEmpty() &&
                SystemAccelNative.configureStepSensors(pairs.toIntArray())
            if (!catalogReady) {
                XposedBridge.log("[SysAccel] no STEP_COUNTER sensor on this device — " +
                    "system-level step forgery unavailable (process-level hook still works)")
            }
        } catch (t: Throwable) {
            XposedBridge.log("[SysAccel] step catalog error: $t")
        }
    }

    /**
     * 15 Hz accelerometer+gravity listeners in system_server so SensorService
     * keeps producing batches for the hook to intercept (v3 heartbeat).
     */
    private fun startHeartbeat() {
        val sm = sensorManager ?: return
        if (heartbeatThread != null) return
        val thread = HandlerThread("LocationSpoofer_SensorHeartbeat")
        thread.start()
        val handler = Handler(thread.looper)
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gravity = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
        if (accel != null) {
            sm.registerListener(heartbeatListener, accel, 66667, handler)
        }
        if (gravity != null) {
            sm.registerListener(heartbeatListener, gravity, 66667, handler)
        }
        heartbeatThread = thread
    }

    /**
     * Push the motion snapshot to the native engine. Target uids mirror the
     * location hook's policy: global mode → every non-system, non-exempt app;
     * otherwise the system_hook_packages whitelist.
     */
    fun applyConfig(config: JSONObject) {
        if (!nativeInstalled) return
        try {
            val active = config.optBoolean("active", false)
            val enable = active && config.optBoolean("enable_step_simulation", true)
            val global = config.optBoolean("system_hook_global_mode", false)
            val speed = lastGate
            val cadence = if (config.optBoolean("is_auto_cadence", true)) {
                SensorStepHooker.calculateAutoCadence(speed).toDouble()
            } else {
                config.optInt("step_cadence_spm", 165).coerceIn(60, 240).toDouble()
            }
            val startMs = config.optLong("start_timestamp", System.currentTimeMillis())
            // native 引擎按 CLOCK_MONOTONIC 计时（stream.cpp: elapsed = nowNs - epoch）：
            // epoch 必须是单调时基上的"会话起点"刻度，墙钟 ns（≈1.77e18）远大于单调钟，
            // 直接传墙钟会让 elapsedSec 恒为 0、步数永远冻结在 baseSteps。这里把（锚定后的）
            // 会话已流逝时长映射到单调时基：epoch = 当前单调时刻 − 会话已流逝时长，
            // 与进程级 SensorStepHooker 的墙钟步数推进保持同速率
            val sessionElapsedMs = effectiveSessionNow(config) - startMs
            val epochNs = android.os.SystemClock.elapsedRealtimeNanos() - sessionElapsedMs * 1_000_000L
            // uid 解析在全局模式下要遍历全部已安装应用，不能每秒重算：
            // 仅当模式开关或白名单变化时重新解析
            val uidKey = "$global|" + (config.optJSONArray("system_hook_packages")
                ?.let { a -> (0 until a.length()).joinToString(",") { a.optString(it) } } ?: "")
            if (uidKey != cachedUidsKey) {
                cachedUids = resolveTargetUids(config, global)
                cachedUidsKey = uidKey
            }
            val uids = cachedUids
            val key = "$enable|$cadence|$epochNs|${uids.sorted()}|$speed"
            if (key == lastAppliedKey) return
            lastAppliedKey = key
            SystemAccelNative.configureSensors(
                enable, BASE_STEPS.toLong(), cadence, speed, epochNs, epochNs,
                true, uids.toIntArray(), null, null
            )
            XposedBridge.log(
                "[SysAccel] config: enable=$enable cadence=$cadence gate=$speed " +
                    "uids=${uids.size} startMs=$startMs"
            )
        } catch (t: Throwable) {
            XposedBridge.log("[SysAccel] applyConfig error: $t")
        }
    }

    private fun resolveTargetUids(config: JSONObject, global: Boolean): List<Int> {
        val ctx = systemContext() ?: return emptyList()
        val pm = ctx.packageManager
        val out = LinkedHashSet<Int>()
        if (global) {
            try {
                for (info in pm.getInstalledApplications(0)) {
                    if (info.packageName == APP_PACKAGE_NAME) continue
                    val isSystem = (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 ||
                        (info.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    if (!isSystem && info.uid >= 10000) out.add(info.uid)
                }
            } catch (t: Throwable) {
                XposedBridge.log("[SysAccel] global uid resolve error: $t")
            }
            return out.toList()
        }
        val arr = config.optJSONArray("system_hook_packages") ?: return emptyList()
        for (i in 0 until arr.length()) {
            val pkg = arr.optString(i, null) ?: continue
            if (pkg == APP_PACKAGE_NAME) continue
            try {
                out.add(pm.getPackageUid(pkg, 0))
            } catch (t: Throwable) {
                // package not installed — skip
            }
        }
        return out.toList()
    }
}
