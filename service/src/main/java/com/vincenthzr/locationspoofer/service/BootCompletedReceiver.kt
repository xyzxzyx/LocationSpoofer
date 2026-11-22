package com.vincenthzr.locationspoofer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.vincenthzr.locationspoofer.data.repository.LocationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 在设备重启 / App 更新广播中恢复保活和模拟状态，不依赖 Activity/ViewModel。
 * 最新配置由 ConfigManager 在框架连接后自动发布。
 */
class BootCompletedReceiver : BroadcastReceiver(), KoinComponent {
    private val locationRepository: LocationRepository by inject()

    companion object {
        private const val TAG = "LocationSpoofer"

        // BOOT_COMPLETED/MY_PACKAGE_REPLACED 允许从后台调用 startForegroundService()
        // 的豁免窗口较短（约 10s），必须确保 pendingResult.finish() 在该窗口内被调用。
        // 恢复流程超时上限 RECOVERY_TIMEOUT_MS：到点由主线程定时哨兵释放广播，恢复
        // 协程可在后台继续收尾（su 链路自身的进程级硬上限见 RootManager.runCommand）。
        private const val RECOVERY_TIMEOUT_MS = 8_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val appContext = context.applicationContext
                val pendingResult = goAsync()

                // finish() 防重哨兵：定时哨兵与协程 finally 竞争同一个 compareAndSet，
                // 保证 finish() 恰好执行一次（二次 finish 会抛 IllegalStateException）。
                val finishGuard = AtomicBoolean(false)
                val mainHandler = Handler(Looper.getMainLooper())

                // 定时哨兵独立于恢复协程挂在主线程：recoverAfterBoot 经 RootManager 走到
                // su 子进程的阻塞调用（Process.waitFor 等），协程取消打不断阻塞调用，
                // withTimeoutOrNull 不会返回，finally 的 finish() 只能等 su 自然结束
                //（最坏如 root 授权弹窗无人应答可达数分钟）。哨兵保证无论 su 链路是否
                // 挂死，finish() 都在 RECOVERY_TIMEOUT_MS（< 约 10s 广播窗口）内发生，
                // 广播不越过系统窗口被判定超时，PendingResult 也不泄漏。
                val timeoutSentry = Runnable {
                    if (finishGuard.compareAndSet(false, true)) {
                        android.util.Log.w(
                            TAG,
                            "BootCompletedReceiver: action=${intent.action} 恢复未在 ${RECOVERY_TIMEOUT_MS}ms 内结束，" +
                                "哨兵 finish() 释放广播，恢复协程继续后台收尾"
                        )
                        pendingResult.finish()
                    }
                }
                mainHandler.postDelayed(timeoutSentry, RECOVERY_TIMEOUT_MS)

                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val hasRoot = withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                            locationRepository.recoverAfterBoot(appContext)
                        }
                        android.util.Log.i(
                            TAG,
                            "BootCompletedReceiver: action=${intent.action}, recoverAfterBoot 结果 hasRoot=${hasRoot ?: "TIMEOUT"}"
                        )
                    } catch (e: Throwable) {
                        android.util.Log.w(TAG, "BootCompletedReceiver: 恢复流程异常", e)
                    } finally {
                        // 恢复流程先结束：抢先置位并释放广播，同时撤销尚未触发的哨兵；
                        // 若哨兵已先行触发（compareAndSet 失败），finish() 已由哨兵调用过。
                        if (finishGuard.compareAndSet(false, true)) {
                            mainHandler.removeCallbacks(timeoutSentry)
                            pendingResult.finish()
                        }
                    }
                }
            }
        }
    }
}
