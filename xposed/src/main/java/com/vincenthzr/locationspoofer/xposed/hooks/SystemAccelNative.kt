package com.vincenthzr.locationspoofer.xposed.hooks

import java.io.File

/**
 * JNI surface for the rebuilt system-level step engine (liblocation_accel.so).
 *
 * Names match the v3 SystemAccelNative contract so the JNI symbols resolve;
 * installCloud / cloud descriptors are gone — installation is purely local.
 *
 * The engine hooks SensorEventConnection::sendEvents inside libsensorservice.so
 * (located by prologue+shape pattern, anchored on the SensorEventQueue::write
 * PLT stub) and forges STEP_COUNTER events for configured uids at the
 * SensorService dispatch layer — works for every app without hooking it.
 */
object SystemAccelNative {

    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null

    init {
        ensureLoaded()
    }

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            try {
                System.loadLibrary("location_accel")
            } catch (t: Throwable) {
                try {
                    System.load(findLibPath())
                } catch (t2: Throwable) {
                    loadError = "${t.javaClass.simpleName}: ${t.message} / ${t2.javaClass.simpleName}: ${t2.message}"
                    return false
                }
            }
            loaded = true
            return true
        }
    }

    /** Fallback: scan /data/app for the installed module APK's native lib. */
    private fun findLibPath(): String {
        val base = File("/data/app")
        base.listFiles()?.forEach { dir ->
            val libDir = File(dir, "lib/arm64-v8a")
            if (libDir.isDirectory) {
                val f = File(libDir, "liblocation_accel.so")
                if (f.exists()) return f.absolutePath
            }
        }
        throw IllegalStateException("liblocation_accel.so not found")
    }

    fun loadError(): String? = loadError

    // ---- native methods (must match hooks.cpp JNI entries exactly) ----

    @JvmStatic
    external fun install(path: String?): String

    @JvmStatic
    external fun configureSensors(
        enable: Boolean,
        baseSteps: Long,
        cadence: Double,
        gate: Double,
        epochNs: Long,
        startNs: Long,
        enableWaveform: Boolean,
        uids: IntArray,
        waveform: FloatArray?,
        harmonics: DoubleArray?
    )

    @JvmStatic
    external fun configureStepSensors(pairs: IntArray): Boolean

    @JvmStatic
    external fun uids(): IntArray

    @JvmStatic
    external fun disable()

    @JvmStatic
    external fun diagnostics(): LongArray

    @JvmStatic
    external fun compatibilityStatus(): String?
}
