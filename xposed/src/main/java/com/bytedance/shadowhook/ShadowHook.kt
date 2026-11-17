@file:Suppress("unused", "RedundantSemicolon")

package com.bytedance.shadowhook

/**
 * libshadowhook.so 的 JNI_OnLoad 会向本类 RegisterNatives 13 个 native 方法；
 * 缺少本类时注册失败 → JNI_OnLoad 返回 -1 → linker 缓存
 * "JNI_OnLoad failed on a previous attempt"，之后同进程任何路径加载 shadowhook
 * 都直接失败（ColorOS 16 / PLR110 真机实证）。
 *
 * 签名与 v3 逆向出的 com.bytedance.shadowhook.ShadowHook 完全对齐（13 个
 * native 方法一一对应）。本模块只用 C API（shadowhook_init /
 * shadowhook_hook_func_addr_2 / shadowhook_unhook），桩方法体都是 no-op，
 * 永远不会被 Java 侧调用——存在的唯一目的是让 RegisterNatives 成功。
 */
internal object ShadowHook {

    @JvmStatic
    external fun nativeInit(mode: Int, debuggable: Boolean): Int

    @JvmStatic
    external fun nativeGetInitErrno(): Int

    @JvmStatic
    external fun nativeGetVersion(): String

    @JvmStatic
    external fun nativeGetArch(): String

    @JvmStatic
    external fun nativeGetMode(): Int

    @JvmStatic
    external fun nativeSetDebuggable(debuggable: Boolean)

    @JvmStatic
    external fun nativeGetDebuggable(): Boolean

    @JvmStatic
    external fun nativeSetDisable(disable: Boolean)

    @JvmStatic
    external fun nativeGetDisable(): Boolean

    @JvmStatic
    external fun nativeSetRecordable(recordable: Boolean)

    @JvmStatic
    external fun nativeGetRecordable(): Boolean

    @JvmStatic
    external fun nativeGetRecords(recordItem: Int): String

    @JvmStatic
    external fun nativeToErrmsg(errno: Int): String
}
