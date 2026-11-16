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

    private val heartbeatListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {}
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** Entry point: LocationHooker.handleSystemProcess (system_server branch). */
    fun onSystemServerReady(config: JSONObject?) {
        if (nativeInstalled) return
        try {
            if (!SystemAccelNative.ensureLoaded()) {
                XposedBridge.log("[SysAccel] native load failed: ${SystemAccelNative.loadError()}")
                HookStatus.error("hookSystemAccel", IllegalStateException("native load failed"))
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
            val epochNs = startMs * 1_000_000L
            val uids = resolveTargetUids(config, global)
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
