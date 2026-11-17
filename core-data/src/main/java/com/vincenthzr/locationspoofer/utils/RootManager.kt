package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.data.model.RootSetupTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME

class RootManager {

    companion object {
        private const val TAG = "LocationSpoofer"

        /** 包名白名单字符集：进入 root shell 前强制校验（防命令注入） */
        private val SAFE_PACKAGE = Regex("^[A-Za-z0-9._]{1,255}$")

        /**
         * 包名可能经环境导入等外部输入进入配置（MainViewModelDataIO → ConfigManager →
         * 本类的豁免/强停命令），未校验直接内插进 `su -c` 会构成 root 级命令注入。
         * 不合法的包名返回 null，调用方跳过。
         */
        fun safePackage(pkg: String): String? = pkg.takeIf { SAFE_PACKAGE.matches(it) }
    }

    suspend fun checkRootAccess(): Boolean =
        withContext(Dispatchers.IO) {
            val hasRoot = executeCommand("id").contains("uid=0(root)")
            if (hasRoot) applyRootBackgroundExemptions()
            hasRoot
        }

    suspend fun applyRootBackgroundExemptions(packageName: String = APP_PACKAGE_NAME): Boolean =
        withContext(Dispatchers.IO) {
            val pkg = safePackage(packageName) ?: run {
                android.util.Log.w(TAG, "Refusing root command for invalid package name")
                return@withContext false
            }
            val cmds = """
                dumpsys deviceidle whitelist +$pkg 2>/dev/null || true
                cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true
                cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
                cmd appops set $pkg WAKE_LOCK allow 2>/dev/null || true
                cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore 2>/dev/null || true
                am set-standby-bucket $pkg active 2>/dev/null || true
            """.trimIndent()
            executeCommand(cmds) != "ERROR"
        }

    /**
     * 对系统级 Hook 的目标 App 施加后台保活豁免：开始模拟时调用，让目标（如运动校园）切后台后
     * 不被 ColorOS/MIUI 的冻结器杀掉或冻结——目标被冻结时其 binder 缓冲不消费，定位投递只能靠
     * Hook 侧降频保活（SystemLocationServiceHooker 的 cgroup 冻结检测），App 自身的传感器/网络
     * 采样也全停。这份豁免是"能保活则保活"的第一道防线，冻结降频是第二道。
     */
    suspend fun applyTargetKeepAliveExemptions(packages: List<String>): Boolean =
        withContext(Dispatchers.IO) {
            if (packages.isEmpty()) return@withContext true
            val safe = packages.mapNotNull { pkg ->
                safePackage(pkg) ?: run {
                    android.util.Log.w(TAG, "Skipping invalid package name in keep-alive exemptions")
                    null
                }
            }
            if (safe.isEmpty()) return@withContext true
            val cmds = safe.joinToString("\n") { pkg ->
                """
                    dumpsys deviceidle whitelist +$pkg 2>/dev/null || true
                    cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true
                    cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
                    cmd appops set $pkg WAKE_LOCK allow 2>/dev/null || true
                    am set-standby-bucket $pkg active 2>/dev/null || true
                """.trimIndent()
            }
            executeCommand(cmds) != "ERROR"
        }

    /** Read-only diagnostics: no SELinux patches, probe files, or root scripts are needed. */
    suspend fun testRootSetup(): RootSetupTestResult =
        withContext(Dispatchers.IO) {
            val idOutput = executeCommand("id")
            val service = XposedModuleStatus.mService
            var accessible = false
            var published = false
            var detail = "Framework disconnected"
            if (service != null) {
                try {
                    val snapshot = service.getRemotePreferences(FrameworkConfigChannel.GROUP)
                        .getString(FrameworkConfigChannel.SNAPSHOT_KEY, null)
                    accessible = true
                    published = snapshot != null
                    detail = if (published) "Configuration published; check Hook status for receiver confirmation"
                        else "Framework ready; no configuration published yet"
                } catch (error: Exception) {
                    detail = "${error.javaClass.simpleName}: ${error.message}"
                }
            }
            RootSetupTestResult(
                hasRoot = idOutput.contains("uid=0(root)"),
                idOutput = idOutput,
                frameworkConnected = service != null,
                remoteConfigAccessible = accessible,
                configPublished = published,
                frameworkDetail = detail
            )
        }

    /** Force-stops selected apps so their next launch loads the current module and configuration. */
    suspend fun forceStopApps(packages: List<String>): List<Pair<String, Boolean>> =
        withContext(Dispatchers.IO) {
            packages.map { pkg ->
                val safe = safePackage(pkg)
                if (safe == null) {
                    android.util.Log.w(TAG, "Skipping force-stop for invalid package name")
                    pkg to false
                } else {
                    pkg to (executeCommand("am force-stop $safe") != "ERROR")
                }
            }
        }

    suspend fun grantMockLocation(): Boolean = withContext(Dispatchers.IO) {
        val result =
            executeCommand("appops set $APP_PACKAGE_NAME android:mock_location allow")
        result != "ERROR"
    }

    suspend fun revokeMockLocation(): Boolean = withContext(Dispatchers.IO) {
        val result =
            executeCommand("appops set $APP_PACKAGE_NAME android:mock_location default")
        result != "ERROR"
    }

    fun executeCommand(command: String): String = runCommand(command, null)

    private fun runCommand(command: String, input: String?): String {
        return try {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            // Drain output while feeding stdin, so neither pipe can fill and deadlock.
            var output = ""
            val reader = kotlin.concurrent.thread(name = "LocationSpoofer-root-output", isDaemon = true) {
                output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    if (input != null) writer.write(input)
                }
                val exitCode = process.waitFor()
                reader.join()
                if (exitCode == 0) output.ifEmpty { "SUCCESS" }
                else {
                    android.util.Log.e(TAG, "Root command failed ($exitCode): ${output.take(2000)}")
                    "ERROR"
                }
            } finally {
                process.destroy()
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Root command failed", e)
            "ERROR"
        }
    }
}
