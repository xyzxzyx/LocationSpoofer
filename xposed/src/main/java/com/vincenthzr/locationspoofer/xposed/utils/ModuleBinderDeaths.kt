package com.vincenthzr.locationspoofer.xposed.utils

import android.os.IBinder

/**
 * Unlink module-owned callbacks before retiring their classloader.
 * watch 按 binder 查重（已存在直接返回），unwatch 反向注销单个 binder（B46-F2/B46-F1）：
 * unregister/remove 类 hook 路径调用 unwatch，杜绝 system_server 内 DeathRecipient/binder
 * 强引用随会话次数累积。
 */
internal object ModuleBinderDeaths {
    private val recipients = LinkedHashMap<IBinder.DeathRecipient, IBinder>()
    private var closed = false

    @Synchronized
    fun watch(binder: IBinder, onDeath: () -> Unit) {
        if (closed) return
        // 已存在直接返回：同一 binder 重复 watch 不再叠加 DeathRecipient（引用泄漏）
        if (recipients.containsValue(binder)) return
        val recipient = object : IBinder.DeathRecipient {
            override fun binderDied() {
                val invoke = synchronized(this@ModuleBinderDeaths) {
                    recipients.remove(this) != null && !closed
                }
                if (invoke) onDeath()
            }
        }
        recipients[recipient] = binder
        try {
            binder.linkToDeath(recipient, 0)
        } catch (error: Throwable) {
            recipients.remove(recipient)
            throw error
        }
    }

    /** 取消对单个 binder 的死亡监听：unlinkToDeath + 移除该 binder 的全部 recipient */
    @Synchronized
    fun unwatch(binder: IBinder) {
        val toRemove = recipients.filterValues { it === binder }.keys.toList()
        for (recipient in toRemove) {
            runCatching { binder.unlinkToDeath(recipient, 0) }
            recipients.remove(recipient)
        }
    }

    @Synchronized
    fun close() {
        closed = true
        recipients.forEach { (recipient, binder) -> runCatching { binder.unlinkToDeath(recipient, 0) } }
        recipients.clear()
    }
}
