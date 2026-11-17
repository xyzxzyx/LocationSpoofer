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
 *   每次复检 active + 白名单；门控失败也登记 promotionFailed（KEEPALIVE_START 拉起的
 *   实例 5 秒义务必须由 onStartCommand 分流清理，否则 RemoteServiceException 崩掉目标）。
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

    /** 提升失败的实例：仅对"我们启动的"实例 stopSelf */
    private val promotionFailed =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Any, Boolean>())

    /** 提升失败的"我们启动的"实例：onCreate 里立即 stopSelf 兑现 5 秒义务，
     *  不等 onStartCommand（真机实锤：等 onStartCommand 分流的窗口里义务已超时，
     *  RemoteServiceException 直接崩掉目标 App） */
    private val selfStartPromotionFailed =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Any, Boolean>())

    /** 已成功提升的实例 -> 候选类名（teardown 撤回用；弱引用不阻止 GC） */
    private val promotedInstances = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, String>()
    )

    /** 实例 -> 是否由我们的 startService 启动（onStartCommand 里确认，teardown 分级） */
    private val ourStarts = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, Boolean>()
    )

    @Volatile private var promotionHooksInstalled = false
    @Volatile private var promotedCount = 0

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
     * 在目标 App 进程内安装候选服务的 onCreate/onStartCommand 提升 hook（路径 A）。
     * 由 configWorker 在确认目标身份后调用（installIfTarget），失败可重试。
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
                    promoteCreatedService(chain.thisObject, pkg, cls)
                    return@hookAllMethods result
                }
                XposedHelpers.hookAllMethods(svcClass, "onStartCommand") { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    handleServiceStartCommand(chain.thisObject, pkg, cls, chain.args.firstOrNull() as? android.content.Intent)
                    return@hookAllMethods result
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

    /** 服务创建后的提升动作：叠加静默前台态；失败分流（见 handleServiceStartCommand） */
    private fun promoteCreatedService(serviceObj: Any?, pkg: String, clsName: String) {
        val service = serviceObj as? android.app.Service ?: return
        // 门控失败也登记：若是路径 B（我们 startService 的）实例，5 秒义务存在，
        // 立即 stopSelf 兑现义务（不等 onStartCommand——超时窗口只有 5 秒，曾实测
        // 在分流前就 RemoteServiceException 崩掉目标）；目标自身的实例没有义务，只清标记
        if (!keepAliveApplicable(pkg)) {
            promotionFailed.add(service)
            if (ourStarts.remove(service) == true) {
                runCatching { service.stopSelf() }
                XposedBridge.log("[KeepAlive] gate off on our-started $clsName; stopped immediately to clear FGS obligation")
            }
            return
        }
        try {
            val app = currentApplication() ?: return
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
            promotionFailed.remove(service)
            selfStartPromotionFailed.remove(service)
            promotedInstances[service] = clsName
            promotedCount++
            XposedBridge.log("[KeepAlive] FGS promoted on $clsName for $pkg")
        } catch (t: Throwable) {
            promotionFailed.add(service)
            XposedBridge.log("[KeepAlive] startForeground failed on $clsName: ${t.javaClass.simpleName}: ${t.message?.take(120)}")
            // 兜底：凡是"我们 startForegroundService 拉起的"实例，提升失败立即停掉自己，
            // 兑现 5 秒义务——否则系统在超时后用 RemoteServiceException 崩掉目标 App
            if (ourStarts.remove(service) == true) {
                selfStartPromotionFailed.add(service)
                runCatching { service.stopSelf() }
                XposedBridge.log("[KeepAlive] promotion failed on our-started $clsName; stopped immediately to clear FGS obligation")
            }
        }
    }

    private fun handleServiceStartCommand(serviceObj: Any?, pkg: String, clsName: String, intent: android.content.Intent?) {
        val service = serviceObj as? android.app.Service ?: return
        val ours = intent?.action == ACTION_KEEPALIVE_START
        ourStarts[service] = ours
        if (ours) {
            if (promotionFailed.remove(service)) {
                runCatching { service.stopSelf() }
                XposedBridge.log("[KeepAlive] promotion failed on our-started $clsName; stopped to clear FGS obligation")
            }
        } else {
            promotionFailed.remove(service)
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
        val ok = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(intent)
            } else {
                app.startService(intent)
            }
        }.isSuccess
        selfStartsInFlight = false
        if (!ok) {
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
        promotedCount = 0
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
            promotionFailed.remove(service)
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
