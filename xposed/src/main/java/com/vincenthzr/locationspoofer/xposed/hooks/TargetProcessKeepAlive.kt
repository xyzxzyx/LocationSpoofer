package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers

/**
 * 目标 App 进程级保活（两段式）：
 *
 * 背景（真机 2026-11-16 22:21 窗口）：ColorOS 对切后台 ~1 秒的"无前台组件"进程按
 * Cached(nirvana)[(cch-empty)] 秒杀——运动校园主进程被杀，定位监听器 binder 全部死亡，
 * 系统心跳无对象可投（54 秒空窗）。deviceidle/appops 豁免对这条回收路径无效；
 * 持有前台服务（FGS）才是标准 Android 的"不可按 Cached 回收"状态，ColorOS 尊重它。
 *
 * 启动方 = system_server（uid 1000）：SystemLocationServiceHooker.tryTargetProcessKeepAlive
 *   对白名单目标调用 systemContext.startForegroundService（intent 带 [ACTION_KEEPALIVE_START]
 *   action）——system 调用方不受 BG-FGS 启动限制，目标进程已死时还会把它拉活（无 UI 冷启动）。
 *   每 10 秒限频重试。
 *
 * 提升方 = 目标 App 进程内（本模块已注入）：installPromotionHooks 在确认目标身份后 hook
 *   候选服务的 onCreate/onStartCommand，服务一创建就调 startForeground（幂等，通知为
 *   IMPORTANCE_MIN 静默）。
 *
 * 安全设计（审核修正 2026-11-17）：
 * - 双重门控：安装侧只有配置到达且当前包在 system_hook_packages 白名单里才装 hook
 *   （此前 config == null 时 fail-open 会把 hook 装进所有作用域 App）；提升侧每次
 *   onCreate 都复检 active + 白名单，会话结束/目标移出名单后不再提升，也消除了
 *   "teardown 停掉 → 目标重启服务 → 又被提升 → 又被停"的循环。
 * - manifest 类型校验：API 29+ 只 hook manifest 声明了 foregroundServiceType 的候选
 *   服务（无类型服务调 startForeground 会抛异常并连带把目标 App 崩掉）；API 26~28
 *   无此要求，不检查。
 * - FGS 义务只在"保活拉起"的实例上存在：onStartCommand 按 [ACTION_KEEPALIVE_START]
 *   区分来源，提升失败时只有保活拉起的实例才 stopSelf（取消 5 秒义务，避免
 *   RemoteServiceException 崩掉目标 App）；目标自身启动的服务失败时只记日志——
 *   此前无条件 stopSelf 会把目标 App 自己的业务服务（如 APSService）一并停掉。
 * - teardown 分级撤回：保活拉起的实例 stopService 整个停掉；目标自身启动的实例只
 *   stopForeground 摘掉我们加的前台态，不停目标自己的服务。
 * - 候选服务需声明 foregroundServiceType：与 pickService 同判据。
 */
internal object TargetProcessKeepAlive {

    // 中性渠道标识：反检测场景下通知渠道 ID 是目标 App 可枚举的稳定指纹
    // （App 能读自己的渠道列表并上报），不能带项目特征字符串
    private const val CHANNEL_ID = "core_bg"
    private const val NOTIFICATION_ID = 0x5B00F

    /** system_server 拉活专用 action：App 侧据此区分"保活拉起"与"目标自身启动"的服务实例 */
    const val ACTION_KEEPALIVE_START = "com.vincenthzr.locationspoofer.KEEPALIVE_START"

    /** 候选服务："." 开头 = 相对目标包名；完整类名 = SDK 内置服务 */
    private val CANDIDATE_SERVICES = arrayOf(
        "com.amap.api.location.APSService",              // 高德定位服务（校园 App 在用）
        ".service.RunLocationService",                   // 校园 App 自己的跑步记录服务
        ".service.DaemonService",                        // 校园 App 的保活守护
        ".service.PluginRunService",
        "com.luck.picture.lib.service.ForegroundService" // 图库 SDK 的 FGS（兜底）
    )

    private val hookedServiceClasses =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>())

    /** 提升失败（startForeground 抛异常）的实例：onStartCommand 确认为保活拉起后 stopSelf */
    private val promotionFailed =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Any, Boolean>())

    /** 已成功提升的实例 -> 候选类名（teardown 撤回用；弱引用不阻止服务被 GC 回收） */
    private val promotedInstances = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, String>()
    )

    /** 实例 -> 是否由保活 action 拉起（onStartCommand 里确认，teardown 按此分级撤回） */
    private val ourStarts = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, Boolean>()
    )

    @Volatile private var promotionHooksInstalled = false

    /** 成功提升计数：WeakHashMap 会被 GC 清空，teardown 判据用强计数 */
    @Volatile private var promotedCount = 0

    /** 是否已在目标进程内挂上过 FGS（teardown 判据） */
    val hasPromotedService: Boolean get() = promotedCount > 0

    /** 提升侧门控：会话激活且当前包在系统级白名单里（与 system_server 启动侧同口径；全局模式
     *  有意不覆盖——保活是对单个目标施加副作用的特性，不能在全局模式下放大到所有 App） */
    private fun keepAliveApplicable(pkg: String): Boolean {
        val config = (XposedHelpers.module as? LocationHooker)?.readConfig() ?: return false
        if (!config.optBoolean("active", false)) return false
        val arr = config.optJSONArray("system_hook_packages") ?: return false
        return (0 until arr.length()).any { arr.optString(it) == pkg }
    }

    /**
     * 选一个可提升的服务：组件存在且 manifest 声明了 foregroundServiceType。
     * [preferNonLocation] = true 时优先非 location 类型——location 类型的 while-in-use
     * 校验挂在"服务所属 App 的定位权限状态"上，从后台以 location 类型拉起可能被拒；
     * 非 location 类型（dataSync/specialUse 等）没有这层限制。
     */
    fun pickService(pm: android.content.pm.PackageManager, pkg: String, preferNonLocation: Boolean): android.content.ComponentName? {
        var fallback: android.content.ComponentName? = null
        for (name in CANDIDATE_SERVICES) {
            val cls = if (name.startsWith(".")) pkg + name else name
            val cn = android.content.ComponentName(pkg, cls)
            val si = runCatching { pm.getServiceInfo(cn, 0) }.getOrNull() ?: continue
            val type = runCatching {
                val f = si.javaClass.getField("foregroundServiceType")
                f.getInt(si)
            }.getOrDefault(0)
            if (type == 0) continue
            // 必须用平台常量：ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION = 8
            // （0x1 是 dataSync——手写魔数曾把两类判定弄反）
            val isLocation = type and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0
            if (preferNonLocation && !isLocation) return cn
            if (!preferNonLocation && isLocation) return cn
            if (fallback == null) fallback = cn
        }
        return fallback
    }

    /**
     * 在目标 App 进程内安装候选服务的 onCreate/onStartCommand 提升 hook。
     * 只在配置确认当前包是保活目标后调用一次（见 LocationHooker 的安装侧门控）；
     * 之后无论服务由谁（system_server 拉活 / 目标自身业务）启动，创建即被提升为前台。
     */
    fun installPromotionHooks(classLoader: ClassLoader, pkg: String) {
        if (promotionHooksInstalled) return
        promotionHooksInstalled = true
        val pm = currentApplication()?.packageManager
        for (name in CANDIDATE_SERVICES) {
            val cls = if (name.startsWith(".")) pkg + name else name
            val svcClass = runCatching { XposedHelpers.findClass(cls, classLoader) }.getOrNull() ?: continue
            if (!hookedServiceClasses.add(svcClass)) continue
            // API 29+ 只 hook manifest 声明了 foregroundServiceType 的服务（与 pickService
            // 同判据）；无类型服务被 startForeground 会抛 IllegalArgumentException 连带崩掉
            // 目标 App。API 26~28 无类型要求，跳过检查（此时 foregroundServiceType 字段不存在）
            if (android.os.Build.VERSION.SDK_INT >= 29 && pm != null) {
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
            } catch (t: Throwable) {
                XposedBridge.log("[KeepAlive] hook onCreate/onStartCommand failed for $cls: $t")
            }
        }
    }

    /** 服务创建后的提升动作：静默通知 + startForeground；失败不 stopSelf（见类注释） */
    private fun promoteCreatedService(serviceObj: Any?, pkg: String, clsName: String) {
        val service = serviceObj as? android.app.Service ?: return
        try {
            if (!keepAliveApplicable(pkg)) return
            val app = currentApplication() ?: return
            val appInfo = app.packageManager.getApplicationInfo(pkg, 0)
            val notification = buildSilentNotification(app, appInfo)

            // id 用固定值：目标自身若已 startForeground 过，我们的调用更新的是自己的 id，
            // 不覆盖业务通知；重复调用 startForeground 本身是幂等合法的
            service.startForeground(NOTIFICATION_ID, notification)
            promotionFailed.remove(service)
            promotedInstances[service] = clsName
            promotedCount++
            XposedBridge.log("[KeepAlive] FGS promoted on $clsName for $pkg")
        } catch (t: Throwable) {
            // startForeground 失败（类型/权限拒绝等）：只在确认为保活拉起（onStartCommand 带
            // KEEPALIVE_START action）时才 stopSelf 取消义务；目标自身启动的服务没有这个
            // 义务，stopSelf 反而会停掉 App 自己的业务服务
            promotionFailed.add(service)
            XposedBridge.log("[KeepAlive] startForeground failed on $clsName: ${t.javaClass.simpleName}")
        }
    }

    /** onStartCommand 后处理：确认实例来源，保活拉起且提升失败的实例 stopSelf 清义务 */
    private fun handleServiceStartCommand(serviceObj: Any?, pkg: String, clsName: String, intent: android.content.Intent?) {
        val service = serviceObj as? android.app.Service ?: return
        val ours = intent?.action == ACTION_KEEPALIVE_START
        ourStarts[service] = ours
        if (ours && promotionFailed.remove(service)) {
            runCatching { service.stopSelf() }
            XposedBridge.log("[KeepAlive] promotion failed on keep-alive-started $clsName; stopped to clear FGS obligation")
        }
    }

    /** 模拟停止/目标移出名单时撤回前台状态，不长期替目标 App 保活 */
    fun teardown(app: android.app.Application) {
        val snapshot = HashMap<Any, String>(promotedInstances)
        promotedInstances.clear()
        promotedCount = 0
        for ((serviceObj, clsName) in snapshot) {
            val service = serviceObj as? android.app.Service ?: continue
            if (ourStarts[service] == true) {
                // 保活拉起的实例：整个服务可以停（system_server 拉活的进程此时也已死透）
                runCatching {
                    app.stopService(android.content.Intent().setComponent(android.content.ComponentName(app.packageName, clsName)))
                }
            } else {
                // 目标自身启动的实例：只摘掉我们加的前台态，不停 App 自己的业务服务
                @Suppress("DEPRECATION")
                runCatching { service.stopForeground(true) }
            }
            ourStarts.remove(service)
            promotionFailed.remove(service)
        }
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
