package com.vincenthzr.locationspoofer.xposed.hooks

/**
 * libshadowhook.so 的 JNI_OnLoad 会向 Java 侧注册 13 个 native 方法到
 * com.bytedance.shadowhook.ShadowHook 类——该类不存在时 RegisterNatives 失败、
 * JNI_OnLoad 返回 -1，linker 把 "JNI_OnLoad failed on a previous attempt"
 * 缓存进 soinfo，之后同一进程内无论从哪个路径加载都直接失败（ColorOS 16 /
 * PLR110 真机实证，system_server 冷启动也无法清除）。
 *
 * 规避：在加载 shadowhook 之前先定义同名 Java 类（签名与 decompiled v3 的
 * com.bytedance.shadowhook.ShadowHook 对齐），RegisterNatives 即可成功。
 * 本模块只用 C API（shadowhook_init / hook_func_addr_2 / unhook），桩类的
 * native 方法仅作为注册目标存在，永远不会被 Java 侧调用。
 */
internal object ShadowHookStubs {

    @Volatile private var registered = false

    fun ensureRegistered() {
        if (registered) return
        synchronized(this) { registered = true }
        // 触发 <clinit> 并确保类可加载：loadClass 失败时让后续 System.load
        // 自然失败并把错误记入 tried 链
        try {
            Class.forName("com.bytedance.shadowhook.ShadowHook")
        } catch (_: Throwable) {
        }
    }
}
