package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers

/**
 * 目标 App 进程级保活（双路径）：
 *
 * 背景（真机实锤）：ColorOS 把"无前台组件"的后台进程按 Cached(nirvana)[(cch-empty)] 秒杀
 * （后台一杀是全杀：主进程 + pushservice + 全部服务同时消失）。deviceidle/appops 豁免对
 * 这条回收路径无效；持有前台服务（FGS）才能免于 Cached 回收。
 *
 * 路径 A（预防）：App 进程内 hook 候选服务的 onCreate/onStartCommand——目标自己的业务
 *   （高德 APSService 定位、PluginRunService 跑步）启动服务时立即叠加前台态（幂等）。
 *   覆盖"进程活着且业务在跑服务"的场景。
 * 路径 B（App 侧补拉）：进程存活但无任何已提升实例（空闲态，业务没起服务）时，
 *   从进程内 startForegroundService 启动候选服务。App 在前台窗口时无限制；进程已死时
 *   此路径自然无效。
 * 路径 C（system 侧拉活兜底）：进程被杀后由 system_server（uid 1000）调
 *   systemContext.startForegroundService 拉活——uid 1000 调用方对 BG-FGS 启动检查豁免，
 *   目标进程被拉活后本模块注入的 onCreate hook 立即履行 startForeground 义务。
 *   10 秒限频重试 + 30 秒双 strike 熔断（目标不在 scope 时义务无人履行，避免崩溃循环）。
 *
 * 安全设计（2026-11-17 审查修正）：
 * - 双重门控：安装侧 fail-closed（配置未到不装 hook，防止装进所有作用域 App）；提升侧
 *   每次复检 active + 白名单。KEEPALIVE_START 拉起的实例在 onCreate 即可凭启动前登记的
 *   pending our-start 被认领（onStartCommand 兜底补提升）——5 秒义务必须先 startForeground
 *   清除再 stopSelf，否则 RemoteServiceException 崩掉目标。
 * - targetSdk ≥ 34 只选 manifest 声明 foregroundServiceType 的候选；≤ 33 无类型合法
 *   （真机验证：ColorOS 16 / API 36，targetSdk 33 无类型服务 startForeground 成功）。
 *   二参失败自动退三参（manifest 类型优先，SPECIAL_USE 兜底）。
 * - teardown 分级：我们启动的实例整个 stop；目标自身业务的实例只摘我们那层前台通知。
 * - 通知渠道/标题中性文案（反检测：App 可枚举自己的渠道列表）。
 */
internal object TargetProcessKeepAlive {

    // 中性渠道标识：反检测场景下通知渠道 ID 是目标 App 可枚举的稳定指纹
    private const val CHANNEL_ID = "core_bg"
    private const val NOTIFICATION_ID = 0x5B00F

    private const val FGS_TYPE_LOCATION = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION

    /** 候选服务："." 开头 = 相对目标包名；完整类名 = SDK 内置服务 */
    private val CANDIDATE_SERVICES = arrayOf(
        "com.amap.api.location.APSService",              // 高德定位服务（校园 App 定位用）
        ".service.RunLocationService",                   // 校园 App 的跑步记录服务
        ".service.DaemonService",                        // 校园 App 的保活守护
        ".service.PluginRunService",
        "com.luck.picture.lib.service.ForegroundService" // 图库 SDK 的 FGS（兜底）
    )

    private val hookedServiceClasses =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>())

    /** 待认领的"我们启动的"实例，按组件名（pkg/cls）登记 -> 登记时间戳。ourStarts 只在
     *  onStartCommand 写入，而 5 秒义务窗口从 onCreate 就开始了——onCreate 快速止损必须
     *  在此之前就能识别"这是保活拉起的实例"。由 startForegroundService 调用方先在此登记，
     *  promoteCreatedService 消费后落到 ourStarts（供快速止损与 teardown 分级识别） */
    private val pendingOurStarts = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** pending 登记有效期：义务窗口 5 秒 + 投递余量。超期未认领 = 这次自启没能产生
     *  onCreate（如投递给了已存在的实例），过期条目不得再把目标自己创建的实例误认领成
     *  "我们的"（否则 gate-off/提升失败会 stopSelf 掉目标自己的业务服务） */
    private const val PENDING_OUR_START_TTL_MS = 10_000L

    private fun pendingKey(pkg: String, cls: String) = "$pkg/$cls"

    // ---- 跨进程义务登记约定（B41-X2 修法）----
    //
    // 路径 C 由 system_server（uid 1000）跨进程调 startForegroundService 拉活：App 进程内
    // 的 pendingOurStarts 写不进去（写端在目标进程，读端 hook 也在目标进程），而
    // Service.onCreate 无 Intent 参数、无法凭 hook 参数判 action——路径 C 拉起的【新实例】
    // 在 onCreate 阶段会既不认领也不止损，义务处理被推迟到 onStartCommand 分流，那正是
    // "等分流的窗口里义务已超时崩目标"（见 promoteCreatedService KDoc）的过晚路径。
    //
    // 约定：system 侧启动【前】在目标数据目录写义务标记文件（组件名 -> 登记时间戳，
    // TTL 与 PENDING_OUR_START_TTL_MS 一致）；本进程 promoteCreatedService 在内存
    // pendingOurStarts 未命中时读取并消费该标记完成认领。防误认领规则与内存登记一致：
    // 超过 TTL 的残留标记不认领——那次自启没能产生 onCreate（投给了已存在的实例）或目标
    // 自己随后起过同名服务，此时把目标自身业务的实例认领成"我们的"会导致 gate-off /
    // 提升失败路径 stopSelf 掉目标自己的服务。
    //
    // 文件名以组件名编码（含包名，路径 C 与 B 落同一目录约定），system_server（uid 1000）
    // 对任意 app 数据目录有 DAC 写权；目标进程读回自己目录里的文件不需要任何额外权限。
    // 任何一步失败（目录不可写/读失败）都不抛出——登记不可用只让这次保活启动回退到
    // onStartCommand 兜底链路，绝不把异常带进 system_server 心跳或目标 onCreate。
    private const val KEEPALIVE_PENDING_MARKER_PREFIX = "locationspoofer-ka-pending-"
    private const val KEEPALIVE_PENDING_MARKER_SUFFIX = ".txt"

    /** 组件名 -> 义务标记文件名（pkg/cls 中的 '/' 换成 '_'，避免被当成分隔符）。system 侧
     *  启动失败清理残留标记时也要按同一约定拼名，故为 internal */
    internal fun pendingMarkerFileName(pkg: String, cls: String): String =
        "$KEEPALIVE_PENDING_MARKER_PREFIX${(pkg + "_" + cls).replace('/', '_')}$KEEPALIVE_PENDING_MARKER_SUFFIX"

    /** system 侧登记入口：启动前写义务标记（组件名 -> 登记时间戳），失败返回 false */
    fun registerPendingOurStartMarker(dataDir: String, pkg: String, cls: String): Boolean {
        return runCatching {
            val dir = java.io.File(dataDir)
            if (!dir.isDirectory && !dir.mkdirs()) return@runCatching false
            java.io.File(dir, pendingMarkerFileName(pkg, cls)).writeText(System.currentTimeMillis().toString())
            true
        }.getOrDefault(false)
    }

    /**
     * App 进程侧消费：读取并删除义务标记，登记新鲜（TTL 内）返回 true，否则（无标记 /
     * 超期 / 读取失败）返回 false 并顺手清掉残留文件。消费即删除：一次登记只认领一个实例。
     */
    private fun consumePendingOurStartMarker(pkg: String, cls: String): Boolean {
        val dir = currentApplication()?.let { app ->
            // 只认目标自己的数据目录；xposed 数据目录既不是这里约定的登记位置，
            // 也写不进目标目录（read-only），不会造成误认领
            runCatching { android.os.Environment.getDataDirectory().absolutePath + "/data/" + app.packageName }.getOrNull()
        } ?: return false
        return runCatching {
            val file = java.io.File(dir, pendingMarkerFileName(pkg, cls))
            if (!file.exists()) return@runCatching false
            val registeredAt = file.readText().trim().toLongOrNull()
            // 先删再判：无论认不认领都清掉残留，避免过期标记影响下一次自启
            file.delete()
            registeredAt != null && System.currentTimeMillis() - registeredAt <= PENDING_OUR_START_TTL_MS
        }.getOrDefault(false)
    }

    /** 已成功提升的实例 -> 候选类名（teardown 撤回用；弱引用不阻止 GC） */
    private val promotedInstances = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, String>()
    )

    /** 实例 -> 是否由我们的 startService 启动（onStartCommand 里确认，teardown 分级） */
    private val ourStarts = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, Boolean>()
    )

    @Volatile private var promotionHooksInstalled = false

    // B41-F5：存活实例数一律从 promotedInstances 派生，不再维护独立计数器——旧 @Volatile
    // promotedCount 只增不减（实例被系统回收/GC 后虚高且永不回落），曾把
    // ensureForegroundViaSelfStart 的 promotedCount>0 门控在模拟持续期间永久短路，
    // 空闲进程的路径 B 保活因此失效。synchronizedMap 的 size 线程安全；条目随 GC 或
    // onDestroy hook（见 installPromotionHooks）消失即自动回落，重拉幂等——已活实例只会
    // 再走 onStartCommand 补提升，不会产生新的 5 秒义务。
    val promotedCount: Int get() = promotedInstances.size
    val hasPromotedService: Boolean get() = promotedCount > 0

    /** 提升侧门控：会话激活且当前包在系统级白名单里 */
    private fun keepAliveApplicable(pkg: String): Boolean {
        val config = (XposedHelpers.module as? LocationHooker)?.readConfig() ?: return false
        if (!config.optBoolean("active", false)) return false
        val arr = config.optJSONArray("system_hook_packages") ?: return false
        return (0 until arr.length()).any { arr.optString(it) == pkg }
    }

    /**
     * 选一个可提升的服务：组件存在，且（targetSdk ≥ 34 时）manifest 声明了 FGS 类型。
     * 永远不选 location 类型（FGS_TYPE_LOCATION）：location FGS 的 while-in-use 校验依赖
     * App 定位权限的前台状态，从后台拉起后 startForeground 必然被拒（真机实锤：ColorOS 16
     * 上 9 次 "startForeground failed"，5 秒义务无人履行 → RemoteServiceException 崩掉
     * 目标 App → 系统重启 ServiceRecord → 无限崩溃循环）。
     */
    fun pickService(pm: android.content.pm.PackageManager, pkg: String, @Suppress("UNUSED_PARAMETER") preferNonLocation: Boolean): android.content.ComponentName? {
        val targetSdk = runCatching {
            pm.getApplicationInfo(pkg, 0).targetSdkVersion
        }.getOrDefault(0)
        val typeRequired = targetSdk >= 34
        for (name in CANDIDATE_SERVICES) {
            val cls = if (name.startsWith(".")) pkg + name else name
            val cn = android.content.ComponentName(pkg, cls)
            val si = runCatching { pm.getServiceInfo(cn, 0) }.getOrNull() ?: continue
            val type = runCatching {
                val f = si.javaClass.getField("foregroundServiceType")
                f.getInt(si)
            }.getOrDefault(0)
            if (typeRequired && type == 0) continue
            // location 类型服务从后台提升必被拒（见 KDoc），一票否决
            if (type and FGS_TYPE_LOCATION != 0) continue
            return cn
        }
        return null
    }

    /**
     * 在目标 App 进程内安装候选服务的 onCreate/onStartCommand 提升 hook 与 onDestroy
     * 摘除 hook（路径 A）。由 configWorker 在确认目标身份后调用（installIfTarget），失败可重试。
     */
    fun installPromotionHooks(classLoader: ClassLoader, pkg: String) {
        if (promotionHooksInstalled) return
        val pm = currentApplication()?.packageManager ?: return
        val targetSdk = runCatching {
            pm.getApplicationInfo(pkg, 0).targetSdkVersion
        }.getOrDefault(0)
        val typeRequired = targetSdk >= 34
        var hookedAny = false
        for (name in CANDIDATE_SERVICES) {
            val cls = if (name.startsWith(".")) pkg + name else name
            val svcClass = runCatching { XposedHelpers.findClass(cls, classLoader) }.getOrNull() ?: continue
            if (!hookedServiceClasses.add(svcClass)) continue
            if (typeRequired) {
                val type = runCatching {
                    val si = pm.getServiceInfo(android.content.ComponentName(pkg, cls), 0)
                    si.javaClass.getField("foregroundServiceType").getInt(si)
                }.getOrDefault(0)
                if (type == 0) continue
            }
            try {
                XposedHelpers.hookAllMethods(svcClass, "onCreate") { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    promoteCreatedService(chain.thisObject, pkg, cls, stopOnFailure = true)
                    return@hookAllMethods result
                }
                XposedHelpers.hookAllMethods(svcClass, "onStartCommand") { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    handleServiceStartCommand(chain.thisObject, pkg, cls, chain.args.firstOrNull() as? android.content.Intent)
                    return@hookAllMethods result
                }
                // B41-F5：onDestroy 即时摘除登记——只靠弱引用的话，条目要等系统回收/GC 才
                // 消失，promotedCount（派生自 promotedInstances.size）虚高会让
                // ensureForegroundViaSelfStart 的"无已提升实例才自启"门控与
                // hasPromotedService 的 teardown 触发条件失真
                XposedHelpers.hookAllMethods(svcClass, "onDestroy") { chain, _ ->
                    val svc = chain.thisObject as? android.app.Service
                    if (svc != null) {
                        promotedInstances.remove(svc)
                        ourStarts.remove(svc)
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                hookedAny = true
            } catch (t: Throwable) {
                XposedBridge.log("[KeepAlive] hook onCreate/onStartCommand failed for $cls: $t")
            }
        }
        if (hookedAny) {
            promotionHooksInstalled = true
            XposedBridge.log("[KeepAlive] promotion hooks installed for $pkg")
        }
    }

    /**
     * 服务创建后的提升动作：叠加静默前台态（幂等）；失败分流（见 handleServiceStartCommand）。
     * @param stopOnFailure 提升失败时是否立即 stopSelf 兑现 5 秒义务（onCreate 调用点=true，
     *   真机实锤：等 onStartCommand 分流的窗口里义务已超时崩掉目标；onStartCommand
     *   补提升调用点=false，由调用方统一善后）
     * @return 提升是否成功
     */
    private fun promoteCreatedService(
        serviceObj: Any?,
        pkg: String,
        clsName: String,
        stopOnFailure: Boolean
    ): Boolean {
        val service = serviceObj as? android.app.Service ?: return false
        // 认领保活拉起的实例：ourStarts 只会在 onStartCommand 写入，但 5 秒义务窗口从
        // onCreate 就开始计时，快速止损（gate-off / 提升失败立即 stopSelf）必须现在
        // 就能识别"这是我们的实例"——按 startForegroundService 前登记的组件名认领，
        // 超过 TTL 的残留条目不认领（那次自启没有产生 onCreate，多半投给了已存在的实例）
        val registeredAt = pendingOurStarts.remove(pendingKey(pkg, clsName))
        if (registeredAt != null && System.currentTimeMillis() - registeredAt <= PENDING_OUR_START_TTL_MS) {
            ourStarts[service] = true
        }
        // 跨进程登记（B41-X2）：内存登记未命中时读目标数据目录里的义务标记——路径 C 由
        // system_server 跨进程拉起的新实例只有这条通道能登记。超期标记同样不认领（那次
        // 自启多半投给了已存在的实例，或目标自己随后起过同名服务），规则与内存登记一致
        if (registeredAt == null && !ourStarts.containsKey(service)) {
            if (consumePendingOurStartMarker(pkg, clsName)) {
                ourStarts[service] = true
            }
        }
        // 提升成功后立即撤退（仅 gate-off 的我们的实例）：先 startForeground 已清
        // fgRequired 义务，此刻 stopSelf 不再触发 bring-down 崩溃
        var stopAfterPromote = false
        if (!keepAliveApplicable(pkg)) {
            if (ourStarts.containsKey(service)) {
                // 门控关了但义务已由我们的 startForegroundService 置位：必须先提升清义务
                // 再 stopSelf——义务仍置位时单 stopSelf 会被 bringDownServiceLocked 用
                // SERVICE_FOREGROUND_CRASH_MSG 崩掉目标。
                // 不变量（B41）：走到 stopAfterPromote 的实例，stopSelf 只会出现在
                // startForeground 已到达 AMS 入口（清掉 fgRequired）之后（成功分支的
                // stopAfterPromote 块 / catch 分支，两处都先 startForeground 再 stopSelf）；
                // gate-off 提前 return false 的实例义务从未由我们置位，任何调用方都不得
                // 对它 stopSelf——onStartCommand 补提升调用点（stopOnFailure=false）正是
                // 靠这个标志走同一条"先清义务再停"的安全路径
                stopAfterPromote = true
            } else {
                // 目标自身的实例没有义务，门控关闭时不碰它（不提升、不停止）
                return false
            }
        }
        return try {
            val app = currentApplication() ?: return false
            val appInfo = app.packageManager.getApplicationInfo(pkg, 0)
            val notification = buildSilentNotification(app, appInfo)
            try {
                service.startForeground(NOTIFICATION_ID, notification)
            } catch (first: Throwable) {
                // 二参失败退三参：manifest 类型优先，SPECIAL_USE 兜底（targetSdk ≤ 33
                // 的服务在 API 34+ 平台的合法豁免路径）
                val si = runCatching {
                    app.packageManager.getServiceInfo(android.content.ComponentName(pkg, clsName), 0)
                }.getOrNull()
                val manifestType = runCatching {
                    si!!.javaClass.getField("foregroundServiceType").getInt(si)
                }.getOrDefault(0)
                val type = if (manifestType != 0) manifestType
                else android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    service.startForeground(NOTIFICATION_ID, notification, type)
                } else {
                    throw first
                }
            }
            promotedInstances[service] = clsName
            XposedBridge.log("[KeepAlive] FGS promoted on $clsName for $pkg")
            if (stopAfterPromote) {
                if (ourStarts.remove(service) == true) {
                    runCatching { service.stopSelf() }
                    XposedBridge.log("[KeepAlive] gate off on our-started $clsName; stopped after fulfilled FGS obligation")
                }
            }
            true
        } catch (t: Throwable) {
            XposedBridge.log("[KeepAlive] startForeground failed on $clsName: ${t.javaClass.simpleName}: ${t.message?.take(120)}")
            // 兜底：凡是"我们 startForegroundService 拉起的"实例，提升失败立即停掉自己，
            // 兑现 5 秒义务——否则系统在超时后用 RemoteServiceException 崩掉目标 App。
            // AOSP ActiveServices：startForeground 在入队通知前已清 ServiceRecord.fgRequired，
            // 而 bringDownServiceLocked 对 fgRequired 仍置位的服务会发
            // SERVICE_FOREGROUND_CRASH_MSG 崩进程——多数失败（后台启动拒绝/FGS 类型校验）
            // 发生在义务已清之后，此时 stopSelf 不触发 bring-down 崩溃；仅少数前置
            // 校验失败（权限/类型子集）义务仍在会崩，与"不停止等超时也崩"相比仍取止损
            if ((stopOnFailure || stopAfterPromote) && ourStarts.remove(service) == true) {
                runCatching { service.stopSelf() }
                XposedBridge.log("[KeepAlive] promotion failed on our-started $clsName; stopped immediately to clear FGS obligation")
            }
            false
        }
    }

    private fun handleServiceStartCommand(serviceObj: Any?, pkg: String, clsName: String, intent: android.content.Intent?) {
        val service = serviceObj as? android.app.Service ?: return
        val ours = intent?.action == ACTION_KEEPALIVE_START
        if (promotedInstances.containsKey(service)) {
            // 已成功提升的实例（如 onStartCommand 晚于 onCreate 的重复投递）：不重复提升、
            // 不拆台；按本次投递覆写 our-start 标记——路径 C（system 侧拉活，无 pending
            // 登记）靠这里把 ourStarts 补成 true；目标自己随后重启同实例（ours=false）
            // 则降级为"只摘通知层"，teardown 绝不停目标自己的业务服务。
            // 例外（B41-X2 兜底）：本次投递带 KEEPALIVE action 但该实例还没被认领成"我们的"
            // （onCreate 时跨进程 marker 链路不可用、提升却已成功）——保持 ourStarts=true，
            // 它此刻正背着一次 startForegroundService 置位的 5 秒义务投递，gate-off /
            // 失败善后必须把它当"我们的"处理，绝不能降级
            ourStarts[service] = ours || ourStarts[service] == true
            return
        }
        ourStarts[service] = ours
        if (ours) {
            // 保活拉起但 onCreate 没能成功提升（提升 hook 未装/失败/迟到）：这里补一次提升。
            // 必须先 startForeground 清掉 fgRequired（AOSP setServiceForegroundInnerLocked
            // 在入队通知时清除义务），成功后再按需 stopSelf——义务仍置位时单 stopSelf 会被
            // bringDownServiceLocked 用 SERVICE_FOREGROUND_CRASH_MSG 崩掉目标 App。
            // promoteCreatedService 的 gate-off+失败路径已在内部 stopSelf 并移除 ourStarts，
            // 用 ourStarts 还在与否避免二次 stopSelf
            val promoted = promoteCreatedService(service, pkg, clsName, stopOnFailure = false)
            if (!promoted && ourStarts.remove(service) == true) {
                runCatching { service.stopSelf() }
                XposedBridge.log("[KeepAlive] promotion failed on our-started $clsName; stopped after failed re-promote to clear FGS obligation")
            }
        }
    }

    /**
     * 路径 B（受限场景）：目标进程存活但无任何已提升实例时，从进程内用 startForegroundService
     * 启动一个候选服务，onCreate hook 提升为前台。App 在前台窗口时无 BG-FGS 限制；
     * 进程已死时此路径自然无效（代码不在了）——那种场景由 system_server 侧拉活兜底
     * （tryTargetProcessKeepAlive，uid 1000 调用方对 BG-FGS 启动检查豁免，拉活后本 hook
     * 履行 startForeground 义务）。
     *
     * 由 configWorker 每秒调用；15 秒退避 + 累计 3 次失败停手。
     */
    fun ensureForegroundViaSelfStart(app: android.app.Application, pkg: String) {
        // 只在主进程触发。调用点传入的 pkg 已被 handleLoadPackage 剥掉 ":pushservice" 后缀，
        // 不能再用 contains(":") 判定——真机实锤：pushservice 子进程也走到了这里，它拉起的
        // APSService 义务由子进程承担，而提升 hook 装在主进程，义务无人履行。
        val selfProcessName = runCatching {
            java.io.File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
        }.getOrDefault("")
        if (selfProcessName.contains(":")) return
        if (selfStartsInFlight) return
        if (promotedCount > 0) return
        if (!keepAliveApplicable(pkg)) return
        val now = System.currentTimeMillis()
        if (now - lastSelfStartAt < 15_000L) return
        val fails = selfStartFailures
        if (fails >= 3) return
        lastSelfStartAt = now

        val pm = app.packageManager
        val cn = pickService(pm, pkg, preferNonLocation = true) ?: return
        selfStartsInFlight = true
        val intent = android.content.Intent().setComponent(cn)
            .setAction(ACTION_KEEPALIVE_START)
        // 启动前先按组件名登记 pending our-start：5 秒义务窗口从 onCreate 开始，而
        // ourStarts 最早也要等 onStartCommand 才写入——不先登记，onCreate 快速止损
        // （gate-off / 提升失败立即 stopSelf）就识别不出这是保活拉起的实例
        val key = pendingKey(pkg, cn.className)
        pendingOurStarts[key] = System.currentTimeMillis()
        val ok = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(intent)
            } else {
                app.startService(intent)
            }
        }.isSuccess
        selfStartsInFlight = false
        if (!ok) {
            pendingOurStarts.remove(key)
            selfStartFailures = fails + 1
            XposedBridge.log("[KeepAlive] self-start failed ($fails/3) on ${cn.className}")
        } else {
            XposedBridge.log("[KeepAlive] self-start sent for ${cn.className}")
        }
    }

    @Volatile private var lastSelfStartAt = 0L
    @Volatile private var selfStartFailures = 0
    @Volatile private var selfStartsInFlight = false

    const val ACTION_KEEPALIVE_START = "com.vincenthzr.locationspoofer.KEEPALIVE_START"

    /** 模拟停止/目标移出名单时撤回前台状态 */
    fun teardown(app: android.app.Application) {
        val snapshot = HashMap<Any, String>(promotedInstances)
        promotedInstances.clear()
        for ((serviceObj, clsName) in snapshot) {
            val service = serviceObj as? android.app.Service ?: continue
            if (ourStarts[service] == true) {
                // 我们启动的实例：整个服务停掉
                runCatching {
                    app.stopService(android.content.Intent().setComponent(android.content.ComponentName(app.packageName, clsName)))
                }
            } else {
                // 目标自身业务的实例：只摘掉我们加的那层前台通知，不停服务
                runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= 24) {
                        service.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
                    } else {
                        @Suppress("DEPRECATION")
                        service.stopForeground(true)
                    }
                }
            }
            ourStarts.remove(service)
        }
        selfStartFailures = 0
        XposedBridge.log("[KeepAlive] FGS torn down (${snapshot.size} instances)")
    }

    private fun currentApplication(): android.app.Application? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentApplication").invoke(null) as? android.app.Application
    }.getOrNull()

    private fun buildSilentNotification(
        app: android.app.Application,
        appInfo: android.content.pm.ApplicationInfo
    ): android.app.Notification {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        val channel = android.app.NotificationChannel(
            CHANNEL_ID,
            "后台服务",
            android.app.NotificationManager.IMPORTANCE_MIN
        ).apply { setShowBadge(false) }
        nm.createNotificationChannel(channel)

        val builder = if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.app.Notification.Builder(app, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(app)
        }
        return builder
            .setSmallIcon(appInfo.icon)
            .setContentTitle("服务运行中")
            .setContentText("保持后台连接")
            .setOngoing(true)
            .setWhen(System.currentTimeMillis())
            .build()
    }
}
