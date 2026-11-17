package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME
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
 *
 * 加载链（HyperOS 4.0.5 真机实证：system_server 的 LSPosed 命名空间加载不了
 * extractNativeLibs=false 的 APK 内嵌 so，且 PM 解压目录名是 arm64 而不是
 * arm64-v8a——两者缺一都会让旧版兜底永远找不到文件，表现为
 * "hookSystemAccel: IllegalStateException: native load failed"）：
 * 1. [System.loadLibrary]：模块 ClassLoader 的 nativeLibraryDir（so 被解压时直接命中）；
 * 2. 模块 APK 自身路径的兄弟目录（/data/app/<随机>/pkg-<随机>/lib/arm64[/arm64-v8a]/）——
 *    APK 路径从被注入类的 ClassLoader dexPath 反射拿（Android 的 getProtectionDomain()
 *    恒返回 null，libcore 桩，不能用）；
 * 3. systemContext 的 PackageManager 查本包 nativeLibraryDir（system_server 里可查；
 *    部署早期 PM 可能未就绪，失败由 SystemAccelHooker.onMotionTick 的周期重试兜住）；
 * 4. 扫 /data/app 下各包目录的 lib/arm64 与 lib/arm64-v8a（最后的通用兜底）。
 * 各级独立 try/catch、逐级记录失败原因，聚合进 [loadError] 供 Hook 运行状态页展示。
 */
object SystemAccelNative {

    private const val LIB_NAME = "location_accel"
    private const val LIB_FILE = "liblocation_accel.so"

    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null

    init {
        ensureLoaded()
    }

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            val tried = ArrayList<String>(8)
            // 1. 模块 ClassLoader 的库路径（so 被解压 + LSPosed 把 nativeLibraryDir 挂进命名空间时命中）
            try {
                System.loadLibrary(LIB_NAME)
                loaded = true
                loadError = null
                return true
            } catch (t: Throwable) {
                tried.add("loadLibrary: ${t.javaClass.simpleName}: ${t.message}")
            }
            // 2-4. 绝对路径兜底；各级独立计算，某级失败不阻断后续级
            for (path in candidateLibPaths(tried)) {
                val f = File(path)
                if (!f.isFile) {
                    tried.add("$path: not found")
                    continue
                }
                try {
                    System.load(f.absolutePath)
                    loaded = true
                    loadError = null
                    return true
                } catch (t: Throwable) {
                    tried.add("${f.absolutePath}: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            loadError = tried.joinToString("; ")
            return false
        }
    }

    /**
     * 候选绝对路径（按命中概率排序）。注意 PM 解压目录用的是短 ABI 名（arm64/x86_64），
     * 老设备/部分 ROM 也会出现完整 ABI 名（arm64-v8a），两个都要扫。
     * 各级失败原因写入 [tried]（诊断用），绝不因单级失败提前返回。
     */
    private fun candidateLibPaths(tried: MutableList<String>): List<String> {
        val out = ArrayList<String>(8)
        val abis = arrayOf("arm64", "arm64-v8a")
        // 2. 模块 ClassLoader 的 dexPath：LSPosed 注入时模块 ClassLoader 的 dex 元素就是
        //    模块 APK 的真实安装路径。Android 的 getProtectionDomain() 恒为 null，不能用。
        try {
            val cl = SystemAccelNative::class.java.classLoader ?: throw IllegalStateException("no classloader")
            val pathList = Class.forName("dalvik.system.BaseDexClassLoader")
                .getDeclaredField("pathList").apply { isAccessible = true }.get(cl)
                ?: throw IllegalStateException("pathList null")
            val elements = pathList.javaClass.getDeclaredField("dexElements")
                .apply { isAccessible = true }.get(pathList) as? Array<Any>
                ?: throw IllegalStateException("dexElements null")
            var apkSeen = 0
            for (e in elements) {
                val p = e.javaClass.getDeclaredField("path").apply { isAccessible = true }.get(e) as? File ?: continue
                if (!p.isFile || !p.name.endsWith(".apk")) continue
                apkSeen++
                val apkDir = p.parentFile ?: continue
                for (abi in abis) out.add(File(File(apkDir, "lib/$abi"), LIB_FILE).absolutePath)
            }
            if (apkSeen == 0) tried.add("dexPath: no .apk element")
        } catch (t: Throwable) {
            tried.add("dexPath: ${t.javaClass.simpleName}: ${t.message}")
        }
        // 3. systemContext 的 PackageManager：本包 applicationInfo.nativeLibraryDir 最权威
        try {
            val at = Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null)
            if (at == null) {
                tried.add("nativeLibraryDir: ActivityThread not ready")
            } else {
                val ctx = at.javaClass.getMethod("getSystemContext").invoke(at) as? android.content.Context
                val info = ctx?.packageManager?.getApplicationInfo(APP_PACKAGE_NAME, 0)
                val dir = info?.nativeLibraryDir
                if (dir.isNullOrBlank()) {
                    tried.add("nativeLibraryDir: blank")
                } else {
                    out.add(File(dir, LIB_FILE).absolutePath)
                }
            }
        } catch (t: Throwable) {
            tried.add("nativeLibraryDir: ${t.javaClass.simpleName}: ${t.message}")
        }
        // 4. 扫 /data/app（历史兜底，目录名两个口径都试）
        try {
            val dirs = File("/data/app").listFiles()
            if (dirs == null) {
                tried.add("/data/app scan: list denied")
            } else {
                for (dir in dirs) {
                    for (abi in abis) {
                        val f = File(File(dir, "lib/$abi"), LIB_FILE)
                        if (f.isFile) out.add(f.absolutePath)
                    }
                }
            }
        } catch (t: Throwable) {
            tried.add("/data/app scan: ${t.javaClass.simpleName}: ${t.message}")
        }
        return out.distinct()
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
