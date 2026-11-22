package com.vincenthzr.locationspoofer.xposed.utils

import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * B46-F1（热重载透传间隙）：基于 handle 的近原子钩子交接。
 *
 * 旧流程（reinstallAfterHotReload 的"摘旧→装新"）：super.onHotReloaded 同步摘除全部旧 handle
 * 后，install 才重放全部注册点，间隙数十至数百毫秒内框架原生派发的真实定位/星历/NMEA 无人
 * 改写，违背定位/GNSS 通道"绝不透传真实"不变量。
 *
 * 新流程：swap 阶段先以"只登记不落地"模式重放新一代全部注册路径（[beginCollect]→注册→
 * [swapAll]），再把收集到的新一代拦截器经 XposedInterface.HookHandle.replaceHook（api 102.0.0，
 * javap 验证存在；javadoc：原子替换、保留 executable/priority/exception mode/id、替换后旧 handle
 * 失效、链快照不影响进行中调用）替换到仍在注册的旧 handle 上——替换前旧拦截器继续值守，替换
 * 后新拦截器立即接管，拦截链一刻不间断；随后 removeOldHooks() 只是旧 handle 的 unhook 簿记
 * （已替换的 handle 幂等 no-op），install() 只做状态恢复与非钩子初始化，全程无数据透传窗口。
 *
 * 明确否决的两条原始建议（任务 B46-F1）：
 * ① retiringGeneration 抑制框架下发——摘钩后已无拦截器可咨询该标志，机制不成立；
 * ② 先装新钩再摘旧钩——在带基本类型参数的方法上叠加拦截链会抛 IllegalArgumentException
 *   （LocationHooker.environmentHooksInstalled 注释自述隐患）。replaceHook 是"替换"不是"叠加"，
 *   不产生两层拦截链，天然规避该隐患；窗口外注册若遇活跃桥一律并入成员而非再挂一层框架钩子。
 *
 * 本对象由每代 classloader 各自加载一次，全部状态随代次生灭，不跨代残留。
 */
@PublishedApi
internal object HookSwap {

    /** 一次收集登记：可执行体 + 该注册点的新一代拦截器成员表 */
    internal class DeferredHook(val executable: Executable) {
        /** true 表示该可执行体的框架钩子已是 [DelegatingHooker]（replaceHook 成功或直接激活） */
        val bridged = AtomicBoolean(false)
        @Volatile internal var liveHandle: XposedInterface.HookHandle? = null
        private val members = ArrayList<BridgeMember>()

        /** 收集窗口内的登记（此时桥尚未激活，无需条件判断） */
        @Synchronized fun addMember(hooker: XposedInterface.Hooker): BridgeMember =
            BridgeMember(hooker).also { members.add(it) }

        /** 窗口外注册并入活跃桥；桥未激活返回 null（调用方走直接注册路径） */
        @Synchronized fun addMemberIfBridged(hooker: XposedInterface.Hooker): BridgeMember? {
            if (!bridged.get()) return null
            return BridgeMember(hooker).also { members.add(it) }
        }

        /** 摘除成员；返回"桥已摘空且由本调用负责拆除"——调用方据此释放框架钩子并移出注册表 */
        @Synchronized fun removeMemberAndResetBridged(member: BridgeMember): Boolean {
            members.remove(member)
            return members.isEmpty() && bridged.compareAndSet(true, false)
        }

        @Synchronized fun snapshotMembers(): List<BridgeMember> = ArrayList(members)
    }

    internal class BridgeMember(val hooker: XposedInterface.Hooker)

    /**
     * 新一代派发器：占据被替换旧 handle 的链上位置，把桥上的成员拦截器洋葱式串起来，最后一个
     * 成员的 proceed 落入真实框架链（继续走后续钩子与原方法）。成员表按调用取一次快照，进行中
     * 的调用不受成员增删影响（与框架快照语义一致）。
     */
    internal class DelegatingHooker(private val deferred: DeferredHook) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val snapshot = deferred.snapshotMembers()
            if (snapshot.isEmpty()) return chain.proceed()
            // 最外层成员被框架直接调用，其 chain 已越过自己：它的 proceed 派发给下一成员
            val first = FakeChain(chain, snapshot.map { it.hooker }, 1,
                chain.executable, chain.thisObject, chain.args)
            return snapshot[0].hooker.intercept(first)
        }
    }

    /**
     * 成员间洋葱链的中间载体：index 之前的成员已执行；proceed 派发给下一成员，末位成员的
     * proceed 落入真实链。Chain 按次调用新建，不跨线程复用（框架约定）。
     */
    internal class FakeChain(
        private val realChain: XposedInterface.Chain,
        private val hookers: List<XposedInterface.Hooker>,
        private val index: Int,
        private val executable: Executable,
        private val thisObject: Any?,
        args: List<Any?>
    ) : XposedInterface.Chain {
        private val args: List<Any?> = java.util.Collections.unmodifiableList(ArrayList(args))

        override fun getExecutable(): Executable = executable
        override fun getThisObject(): Any? = thisObject
        override fun getArgs(): List<Any?> = args
        override fun getArg(index: Int): Any? = args[index]
        override fun proceed(): Any? = proceed(args.toTypedArray())
        override fun proceed(args: Array<out Any?>): Any? =
            if (index < hookers.size) {
                hookers[index].intercept(FakeChain(realChain, hookers, index + 1, executable, thisObject, args.toList()))
            } else {
                realChain.proceed(args)
            }
        // Chain.proceedWith 的 thisObject 带 @NonNull：Kotlin 侧为严格非空 Any（javadoc 亦要求
        // 静态方法不得调用 proceedWith，故该分支 thisObject 恒非空）
        override fun proceedWith(thisObject: Any): Any? = proceedWith(thisObject, args.toTypedArray())
        override fun proceedWith(thisObject: Any, args: Array<out Any?>): Any? =
            if (index < hookers.size) {
                hookers[index].intercept(FakeChain(realChain, hookers, index + 1, executable, thisObject, args.toList()))
            } else {
                realChain.proceedWith(thisObject, args)
            }
    }

    /** 注册返回的 handle：unhook 把该成员从桥上摘除；桥摘空后连框架钩子一并释放 */
    internal class HookSwapHandle(
        private val deferred: DeferredHook,
        private val member: BridgeMember
    ) : XposedInterface.HookHandle {
        override fun getExecutable(): Executable = deferred.executable
        override fun getId(): String? = null
        override fun unhook() {
            if (deferred.removeMemberAndResetBridged(member)) {
                deferred.liveHandle?.let { runCatching { it.unhook() } }
                deferred.liveHandle = null
                deferredHooks.remove(executableKey(deferred.executable), deferred)
            }
        }
        override fun replaceHook(hooker: XposedInterface.Hooker): XposedInterface.HookHandle =
            throw UnsupportedOperationException("HookSwap bridge handles do not support replaceHook")
    }

    internal class SwapResult(val bridged: Int, val activated: Int)

    internal val deferredHooks = ConcurrentHashMap<String, DeferredHook>()
    @Volatile internal var collecting = false

    /**
     * 收集窗口外的直接注册与 swapAll 激活共用的落地点。生产实现走 XposedHelpers.module；
     * 单元测试覆写为记录桩以验证编排（生产默认值不改任何行为）。
     */
    internal var directHook: (Executable, XposedInterface.Hooker) -> XposedInterface.HookHandle =
        { executable, hooker -> XposedHelpers.module.hook(executable).intercept(hooker) }

    /**
     * 可执行体的跨代匹配键。只能用 [Executable.toString]（完整签名字符串，不含 classloader
     * 信息）：旧 handle 的 Executable 属旧代 loader、收集登记属新代 loader，对象身份与
     * loader 身份跨代必然不同，唯一跨代稳定的就是签名本身。同一 swap 窗口内全部注册来自
     * 单一 host loader + boot loader（environmentHooksInstalled/systemHooksInstalled 进程级
     * 守卫），同签名跨 loader 碰撞在此流程中不存在；若未来出现，二者会并入同一桥按注册序
     * 串行执行，行为仍是"全部新拦截器都被咨询"。
     */
    internal fun executableKey(executable: Executable): String = executable.toString()

    /** 开始收集窗口：此后到 [swapAll] 之前，XposedHelpers 的全部注册只登记不落地 */
    internal fun beginCollect() { collecting = true }

    /**
     * XposedHelpers 注册的唯一入口：收集窗口内登记；窗口外若该可执行体已有活跃桥则并入成员
     * （避免在桥上叠加第二层框架钩子——带基本类型参数的方法叠加链会抛 IllegalArgumentException）；
     * 否则按原样直接注册。
     */
    @PublishedApi
    internal fun register(executable: Executable, hooker: XposedInterface.Hooker): XposedInterface.HookHandle {
        val key = executableKey(executable)
        if (collecting) {
            val deferred = deferredHooks.computeIfAbsent(key) { DeferredHook(executable) }
            return HookSwapHandle(deferred, deferred.addMember(hooker))
        }
        val deferred = deferredHooks[key] ?: return directHook(executable, hooker)
        val member = deferred.addMemberIfBridged(hooker) ?: return directHook(executable, hooker)
        return HookSwapHandle(deferred, member)
    }

    /**
     * 交接核心：把收集到的新一代拦截器经 replaceHook 原子替换到仍在注册的旧 handle 上；
     * 无旧 handle 可替换的收集登记（新钩点 / 旧代注册失败的重试点）在此直接激活——安装阶段
     * 因 environmentHooksInstalled/systemHooksInstalled 守卫不再重放注册路径，若不在此激活将
     * 静默丢失。收集窗口在 finally 中关闭，失败也不得让窗口泄漏到安装阶段。
     */
    internal fun swapAll(oldHandles: List<*>): SwapResult {
        var bridged = 0
        var activated = 0
        try {
            for (raw in oldHandles) {
                val handle = raw as? XposedInterface.HookHandle ?: continue
                val deferred = deferredHooks[executableKey(handle.executable)] ?: continue
                if (!deferred.bridged.compareAndSet(false, true)) continue
                try {
                    deferred.liveHandle = handle.replaceHook(DelegatingHooker(deferred))
                    bridged++
                } catch (t: Throwable) {
                    // 替换失败：旧钩仍在位（不得叠加激活），条目移除让后续注册走直接注册路径；
                    // 该可执行体在下一注册事件前由旧代拦截器继续值守
                    deferred.bridged.set(false)
                    deferredHooks.remove(executableKey(deferred.executable), deferred)
                    HookStatus.error("HotReload/hook-swap", t)
                }
            }
            for ((key, deferred) in deferredHooks) {
                if (!deferred.bridged.compareAndSet(false, true)) continue
                if (deferred.snapshotMembers().isEmpty()) {
                    // 全部成员已被提前 unhook：不留无拦截器的空桥
                    deferred.bridged.set(false)
                    deferredHooks.remove(key, deferred)
                    continue
                }
                try {
                    deferred.liveHandle = directHook(deferred.executable, DelegatingHooker(deferred))
                    activated++
                } catch (t: Throwable) {
                    deferred.bridged.set(false)
                    deferredHooks.remove(key, deferred)
                    HookStatus.error("HotReload/hook-swap", t)
                }
            }
        } finally {
            collecting = false
        }
        return SwapResult(bridged, activated)
    }
}
