package com.vincenthzr.locationspoofer.xposed.utils

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * HookSwap 编排单测：收集窗口 → replaceHook 原子交接 → 派发器洋葱链 → 窗口外并桥 →
 * 成员卸钩与空桥拆除 → 替换失败回退。框架交互全部以记录桩替身（RecordingHandle /
 * RecordingChain / directHook 桩）模拟，不依赖 Xposed 运行环境。
 */
class HookSwapTest {

    /** 供 Executable 使用的真实方法宿主（bootstrap loader，executableKey 依据其签名与 loader） */
    class Probe {
        fun alpha(): Int = 1
        fun beta(): Int = 2
    }

    private class RecordingHandle(val target: Executable) : XposedInterface.HookHandle {
        var replacedWith: XposedInterface.Hooker? = null
        var unhooked = false
        var failReplace = false
        override fun getExecutable(): Executable = target
        override fun getId(): String? = null
        override fun unhook() { unhooked = true }
        override fun replaceHook(hooker: XposedInterface.Hooker): XposedInterface.HookHandle {
            if (failReplace) throw IllegalStateException("replace failed")
            replacedWith = hooker
            return this
        }
    }

    /** 模拟框架真实链：记录 proceed 调用并返回约定值 */
    private class RecordingChain(
        private val target: Executable,
        private val proceedValue: Any? = "real"
    ) : XposedInterface.Chain {
        var proceeded = false
        override fun getExecutable(): Executable = target
        override fun getThisObject(): Any? = null
        override fun getArgs(): List<Any?> = emptyList()
        override fun getArg(index: Int): Any? = null
        override fun proceed(): Any? = proceed(emptyArray())
        override fun proceed(args: Array<out Any?>): Any? { proceeded = true; return proceedValue }
        override fun proceedWith(thisObject: Any): Any? = proceedWith(thisObject, emptyArray())
        override fun proceedWith(thisObject: Any, args: Array<out Any?>): Any? { proceeded = true; return proceedValue }
    }

    private class DirectRecord(val executable: Executable, val hooker: XposedInterface.Hooker)

    private val directRecords = mutableListOf<DirectRecord>()

    private fun exec(name: String): Executable = Probe::class.java.getDeclaredMethod(name)

    private fun hooker(tag: String) = XposedInterface.Hooker { chain ->
        tag + ";" + chain.proceed(chain.args.toTypedArray())
    }

    @Before fun resetSwapState() {
        HookSwap.deferredHooks.clear()
        HookSwap.collecting = false
        directRecords.clear()
        HookSwap.directHook = { e, h ->
            DirectRecord(e, h).also { directRecords += it }
            RecordingHandle(e)
        }
    }

    @Test fun collectedRegistrationsStayDormantUntilSwapAllReplacesOldHandle() {
        val method = exec("alpha")
        val old = RecordingHandle(method)
        HookSwap.beginCollect()
        val registered = HookSwap.register(method, hooker("A"))
        // 收集窗口内不落地：框架侧无任何新钩
        assertTrue(directRecords.isEmpty())
        val result = HookSwap.swapAll(listOf(old))
        assertEquals(1, result.bridged)
        assertEquals(0, result.activated)
        // 旧 handle 被替换为派发器，且派发链"新拦截器 → 真实链"贯通
        val delegate = old.replacedWith
        assertNotNull("Old handle must be replaceHook-ed, not left dangling", delegate)
        val real = RecordingChain(method)
        assertEquals("A;real", delegate!!.intercept(real))
        assertTrue(real.proceeded)
        // 收集窗口已关闭（finally 保证）
        assertFalse(HookSwap.collecting)
        // unhook 簿记：桥上唯一成员摘除后空桥拆除，旧 handle 幂等 unhook
        registered.unhook()
        assertTrue(old.unhooked)
        assertNull(HookSwap.deferredHooks[HookSwap.executableKey(method)])
    }

    @Test fun registrationsWithoutOldHandleActivateOnSwapAll() {
        val method = exec("beta")
        HookSwap.beginCollect()
        HookSwap.register(method, hooker("B"))
        // install 阶段守卫（environmentHooksInstalled 等）不再重放注册路径——新钩点必须在
        // swapAll 激活，否则静默丢失
        val result = HookSwap.swapAll(emptyList<Any>())
        assertEquals(0, result.bridged)
        assertEquals(1, result.activated)
        val record = directRecords.single()
        val real = RecordingChain(method)
        assertEquals("B;real", record.hooker.intercept(real))
        assertTrue(real.proceeded)
    }

    @Test fun outOfWindowRegistrationJoinsLiveBridgeWithoutSecondFrameworkHook() {
        val method = exec("alpha")
        val old = RecordingHandle(method)
        HookSwap.beginCollect()
        HookSwap.register(method, hooker("A"))
        HookSwap.swapAll(listOf(old))
        // 窗口外重复注册（WebView/MultiDex 二次回调等场景）：并入活跃桥，不再挂第二层框架钩子
        HookSwap.register(method, hooker("C"))
        assertEquals("No extra framework hook may stack on a bridged executable", 0, directRecords.size)
        val real = RecordingChain(method)
        assertEquals("Onion order must be A -> C -> real", "A;C;real", old.replacedWith!!.intercept(real))
        assertTrue(real.proceeded)
    }

    @Test fun unhookRemovesOnlyItsMemberAndTeardownHappensWhenBridgeEmpties() {
        val method = exec("alpha")
        val old = RecordingHandle(method)
        HookSwap.beginCollect()
        val first = HookSwap.register(method, hooker("A"))
        HookSwap.swapAll(listOf(old))
        val second = HookSwap.register(method, hooker("C"))
        // 摘掉一个成员：桥上还有另一个，拦截链保持、框架钩不拆
        first.unhook()
        assertFalse(old.unhooked)
        val real = RecordingChain(method)
        assertEquals("C;real", old.replacedWith!!.intercept(real))
        // 摘掉最后一个成员：空桥拆除，旧 handle unhook（幂等簿记），注册表移除
        second.unhook()
        assertTrue(old.unhooked)
        assertNull(HookSwap.deferredHooks[HookSwap.executableKey(method)])
        // 拆除后的注册回到直接注册路径
        HookSwap.register(method, hooker("D"))
        assertEquals(1, directRecords.size)
    }

    @Test fun swapFailureKeepsOldInterceptorInChargeWithoutStackedActivation() {
        val method = exec("beta")
        val old = RecordingHandle(method).apply { failReplace = true }
        HookSwap.beginCollect()
        HookSwap.register(method, hooker("B"))
        val result = HookSwap.swapAll(listOf(old))
        // 替换失败：不得激活（旧钩仍在位，叠加会抛 IllegalArgumentException），条目移除
        assertEquals(0, result.bridged)
        assertEquals(0, result.activated)
        assertTrue(directRecords.isEmpty())
        assertNull("Failed swap entry must be dropped so later registrations go direct",
            HookSwap.deferredHooks[HookSwap.executableKey(method)])
        // 后续注册走直接注册路径（同时证明 collecting 已被 finally 复位）
        HookSwap.register(method, hooker("B2"))
        assertEquals(1, directRecords.size)
    }
}
