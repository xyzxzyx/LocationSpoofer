package com.vincenthzr.locationspoofer.xposed.utils

import android.content.SharedPreferences
import com.vincenthzr.locationspoofer.utils.FrameworkConfigChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** All framework access and JSON decoding happen outside the hooked call path. */
internal class FrameworkConfigReceiver(
    private val getPreferences: () -> SharedPreferences,
    private val readFile: (String) -> String,
    private val onConfig: (FrameworkConfigSnapshot) -> Unit,
    private val onError: (Exception) -> Unit
) : AutoCloseable {
    private val executor = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "LocationSpoofer-ConfigReceiver").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var preferences: SharedPreferences? = null
    private var lastSnapshot: String? = null
    private var lastErrorAt = 0L
    // Keep a strong reference: SharedPreferences implementations may store weak listeners.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == FrameworkConfigChannel.SNAPSHOT_KEY) {
            // 任务体也要包 runCatching（B46-F1）：runCatching 若只包 executor.execute(...)，
            // 挡不住任务体 refresh() 在 executor 线程里抛出的 Error
            if (!closed) runCatching { executor.execute { runCatching { refresh() } } }
        }
    }

    fun start() {
        // Module lifecycle initialization precedes hook installation. Hook reads remain memory-only.
        refresh()
        // Retry early-boot failures and reconcile the latest snapshot if a notification was missed.
        // 定时任务与 execute 任务都包 runCatching（B46-F1）：Error（OOM 等）逃出
        // ScheduledExecutorService 会静默取消周期任务——配置轮询从此停摆
        executor.scheduleWithFixedDelay({ runCatching { refresh() } }, 1, 1, TimeUnit.SECONDS)
    }

    /** readFile 的大小上限：畸形/超大 blob 不再拖爆进程内存（B46-F1） */
    private val maxReadBytes = 16L * 1024 * 1024

    @Synchronized
    internal fun refresh() {
        if (closed) return
        try {
            val prefs = preferences ?: getPreferences().also {
                it.registerOnSharedPreferenceChangeListener(listener)
                preferences = it
            }
            val text = prefs.getString(FrameworkConfigChannel.SNAPSHOT_KEY, null) ?: return
            if (text == lastSnapshot) return
            val snapshot = try {
                FrameworkConfigSnapshot.decode(text, readFileCapped)
            } catch (error: Throwable) {
                // decode 抛 Error（OOM）也要兜住：不给 Error 逃逸取消轮询或杀宿主进程
                throw Exception("snapshot decode failed: ${error.javaClass.simpleName}: ${error.message}", error)
            }
            if (closed) return
            onConfig(snapshot)
            lastSnapshot = text
        } catch (error: Throwable) {
            // 捕 Throwable（B46-F1）：Error 也不能逃出 executor 取消周期任务
            // Leave the last valid memory snapshot intact; a failed blob read is retried next tick.
            preferences?.let { runCatching { it.unregisterOnSharedPreferenceChangeListener(listener) } }
            preferences = null
            val now = System.currentTimeMillis()
            if (now - lastErrorAt >= 60_000) {
                lastErrorAt = now
                runCatching { onError(Exception(error.message ?: error.javaClass.simpleName, error)) }
            }
        }
    }

    /** 带大小上限的 readFile 包装：超过 16MB 直接抛 Exception（调用方按失败重试） */
    private val readFileCapped: (String) -> String = { name ->
        val text = readFile(name)
        if (text.toByteArray(Charsets.UTF_8).size > maxReadBytes) {
            throw Exception("config file '$name' exceeds ${maxReadBytes / 1024 / 1024}MB limit")
        }
        text
    }

    @Synchronized
    override fun close() {
        closed = true
        executor.shutdownNow()
        preferences?.let { runCatching { it.unregisterOnSharedPreferenceChangeListener(listener) } }
        preferences = null
    }
}
