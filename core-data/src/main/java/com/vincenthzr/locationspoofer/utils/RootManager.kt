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

        /** runCommand 的合成退出码：su 挂死超时 / 进程无法启动或执行异常（非 shell 命令自身退出码） */
        private const val EXECUTION_TIMEOUT = -101
        private const val EXECUTION_FAILED = -102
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
            runExemptionCommands(
                listOf(
                    "dumpsys deviceidle whitelist +$pkg",
                    "cmd appops set $pkg RUN_IN_BACKGROUND allow",
                    "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
                    "cmd appops set $pkg WAKE_LOCK allow",
                    "cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore",
                    "am set-standby-bucket $pkg active"
                )
            )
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
            runExemptionCommands(
                safe.flatMap { pkg ->
                    listOf(
                        "dumpsys deviceidle whitelist +$pkg",
                        "cmd appops set $pkg RUN_IN_BACKGROUND allow",
                        "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
                        "cmd appops set $pkg WAKE_LOCK allow",
                        "am set-standby-bucket $pkg active"
                    )
                }
            )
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

    /**
     * 文本协议（保持既有调用方兼容）：成功 → 命令原始输出（无输出时为空串，不再返回
     * "SUCCESS"，空输出与哨兵不混用语义，HookStatusRepository 等 JSON 解析方拿到空串时
     * parse 稳定返回 null）；失败（非零退出/超时/su 不可用）→ 哨兵 "ERROR"。
     * `!= "ERROR"` 的布尔调用方语义与旧版完全一致；结构化退出码见 runCommand。
     */
    fun executeCommand(command: String): String {
        val (exitCode, output) = runCommand(command, null)
        return if (exitCode == 0) output else "ERROR"
    }

    /**
     * 豁免批量命令逐条独立执行：每条命令独立捕获退出码与输出并记日志，任何一条失败都
     * 可见（返回 false）。不再把多条命令拼成一个脚本靠尾部 `|| true` 把整体退出码恒置 0——
     * 那会让 executeCommand(cmds) != "ERROR" 在 root 可用时恒为 true，真实豁免命令失败被吞。
     * 普通命令失败不中断（旧脚本无 set -e，后续命令照常执行，保持覆盖语义）；但命令超时
     * 说明 su 传输本身挂死，后续命令只会同样各耗满 15s，立即止损返回 false。
     */
    private fun runExemptionCommands(commands: List<String>): Boolean {
        var allOk = true
        for ((index, cmd) in commands.withIndex()) {
            val (exitCode, output) = runCommand(cmd, null)
            when {
                exitCode == EXECUTION_TIMEOUT -> {
                    android.util.Log.e(
                        TAG,
                        "Exemption command timed out, aborting remaining ${commands.size - index - 1}: $cmd"
                    )
                    return false
                }
                exitCode == 0 -> Unit
                else -> {
                    allOk = false
                    android.util.Log.e(
                        TAG,
                        "Exemption command failed (exit=$exitCode): $cmd${if (output.isEmpty()) "" else " | ${output.take(500)}"}"
                    )
                }
            }
        }
        return allOk
    }

    /**
     * 等待 su 子进程完成的硬上限：su 挂死（root 授权弹窗无人应答/su 损坏）时
     * Process.waitFor() 不可中断，调用方外层的 withTimeout/withContext 打不断
     * （协程停在阻塞调用上，取消无法投递），必须由这里限时收敛，否则状态页
     * hookLoading 等一次性刷新守卫会被永久卡死。取约 15 秒：覆盖 BootCompletedReceiver
     * 8 秒 / goAsync 广播约 10 秒窗口——接收器路径由各自的外层超时先行放弃并 finish()
     * （尽力收敛，在途 su 最多拖到 15s），这里同时给 OEM su 冷启动/授权应答留余量，
     * 不误杀尚在进行的合法命令。超时统一 destroyForcibly，调用方按失败处理，
     * 不再无限等待把调用协程挂死。
     */
    private val COMMAND_TIMEOUT_SECONDS = 15L

    /**
     * runCommand 返回 (exitCode, output)：exitCode==0 且无输出时 output 为空串（不构造
     * "SUCCESS" 文本，避免空输出与哨兵语义混用）；非零 exitCode 原样上抛给结构化调用方
     * （runExemptionCommands 按退出码判定成败并记日志），文本调用方经 executeCommand
     * 归一为 "ERROR" 哨兵。
     */
    private fun runCommand(command: String, input: String?): Pair<Int, String> {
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
                val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                if (!finished) {
                    // 超时：强杀子进程并让 reader 尽快退出（exitCode=EXECUTION_TIMEOUT，调用方按失败处理）
                    android.util.Log.e(TAG, "Root command timed out after ${COMMAND_TIMEOUT_SECONDS}s: $command")
                    process.destroyForcibly()
                    reader.join(2_000L)
                    return Pair(EXECUTION_TIMEOUT, "")
                }
                reader.join(5_000L)
                val exitCode = process.exitValue()
                if (exitCode != 0) {
                    android.util.Log.e(TAG, "Root command failed ($exitCode): ${output.take(2000)}")
                }
                Pair(exitCode, output)
            } finally {
                process.destroy()
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Root command failed", e)
            Pair(EXECUTION_FAILED, "")
        }
    }
}
