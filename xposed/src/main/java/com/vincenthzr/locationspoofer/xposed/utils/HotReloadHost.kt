package com.vincenthzr.locationspoofer.xposed.utils

/** Only a host loader and bootstrap-owned values cross module generations. */
internal data class HotReloadHost(val packageName: String, val classLoader: ClassLoader) {
    fun save(): Array<Any> = arrayOf(packageName, classLoader)

    companion object {
        fun restore(value: Any?): HotReloadHost? {
            val values = value as? Array<*> ?: return null
            val name = values.getOrNull(0) as? String ?: return null
            val loader = values.getOrNull(1) as? ClassLoader ?: return null
            return if (name.isBlank()) null else HotReloadHost(name, loader)
        }
    }
}

/** Resolve first, so an unavailable host never silently removes the working hooks. */
internal fun reinstallAfterHotReload(
    state: Any?,
    resolveHost: () -> HotReloadHost?,
    swap: (HotReloadHost) -> Unit,
    removeOldHooks: () -> Unit,
    install: (HotReloadHost) -> Unit
) {
    val host = HotReloadHost.restore(state) ?: resolveHost()
        ?: error("Cannot resolve the host for module hot reload")
    // B46-F1：先 swap——新一代拦截器经 HookHandle.replaceHook 原子替换到仍在注册的旧 handle
    // 上（近原子交接，拦截链不间断，窗口期真实定位/GNSS/NMEA 仍被值守）；unhook 只是旧 handle
    // 的幂等簿记；install 只做状态恢复与非钩子初始化。顺序错误（先摘后换）会打开真实数据透传窗口。
    swap(host)
    removeOldHooks()
    install(host)
}
