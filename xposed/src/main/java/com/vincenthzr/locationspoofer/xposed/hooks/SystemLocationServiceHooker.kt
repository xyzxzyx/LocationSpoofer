@file:Suppress(
    "UNUSED_PARAMETER",
    "UNUSED_VARIABLE",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "DEPRECATION",
    "NAME_SHADOWING",
    "FunctionName",
    "PrivatePropertyName",
    "SpellCheckingInspection",
    "RedundantUnitReturnType",
    "RemoveRedundantQualifierName",
    "OPT_IN_USAGE",
    "unused",
    "UnusedImport"
)

package com.vincenthzr.locationspoofer.xposed.hooks

import android.location.LocationManager
import android.os.IBinder
import android.os.IInterface
import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemClassLocator
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.VendorRegistry
import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.utils.SpoofedMotion
import com.vincenthzr.locationspoofer.utils.RouteEngine
import io.github.libxposed.api.*
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Timer
import java.util.TimerTask
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 系统级定位服务拦截与主动派发引擎
 *
 * 核心原理：
 * 全设备所有 App 的原生定位请求（LocationManager / FusedLocation）最终均通过 Binder IPC
 * 汇聚至 system_server 的 LocationManagerService。
 *
 * 本模块直接拦截 LocationManagerService，并在每次 IPC 入口处根据调用方 UID 与包名进行规则判定：
 * 1. 命中用户在 LocationSpoofer 中指定的应用白名单，或开启了【全局模拟模式】时，向该应用派发伪造的
 *    Location 对象、GNSS 20+ 卫星星座以及 NMEA-0183 报文流；
 * 2. 严禁污染 LocationSpoofer 自身与系统核心组件（SystemUI、电话、紧急呼叫）；
 * 3. 内置主动心跳推送定时器：当物理 GPS 芯片在室内无锁定时，主动向目标应用的 ILocationListener
 *    周期性推送平滑的伪造坐标序列，彻底杜绝目标应用无限期等待真实 GPS 回调的问题；
 * 4. 监听者通过 IBinder.linkToDeath 实现自动垃圾回收，客户端进程退出即刻清理，保证系统服务零内存泄露。
 */

private fun logLoc(msg: String) {
    XposedBridge.log(msg)
}

// 存储被标记为目标应用的 ILocationListener / ILocationCallback 实例
private val spoofedListenerInstances: MutableSet<Any> =
    Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

// 存储当前处于活跃状态的目标应用 ILocationListener 代理对象及其 Binder 映射（强引用避免 GC 导致失联）
private data class ListenerRegistrationInfo(
    val listener: Any,
    val packageName: String,
    val provider: String = android.location.LocationManager.GPS_PROVIDER,
    val registeredTime: Long = System.currentTimeMillis(),
    /** 注册方 UID，-1 表示不知道；投递时据此重新判断它还是不是目标 */
    val uid: Int = -1,
    /** 注册方 PID，-1 表示不知道；用于 cgroup 冻结检测（冻结目标降频保活） */
    val pid: Int = -1
)

private val activeListenerBinders = ConcurrentHashMap<IBinder, ListenerRegistrationInfo>()

// 存储当前活跃的目标应用 IGnssStatusListener 映射
private data class GnssStatusRegistrationInfo(
    val listener: Any,
    val packageName: String,
    val registeredTime: Long = System.currentTimeMillis(),
    val uid: Int = -1,
    /** 注册方 PID，用于 cgroup 冻结检测（冻结目标降频保活） */
    val pid: Int = -1
)
private val activeGnssStatusBinders = ConcurrentHashMap<IBinder, GnssStatusRegistrationInfo>()

// 存储当前活跃的目标应用 IGnssNmeaListener 映射
private data class GnssNmeaRegistrationInfo(
    val listener: Any,
    val packageName: String,
    val registeredTime: Long = System.currentTimeMillis(),
    val uid: Int = -1,
    /** 注册方 PID，用于 cgroup 冻结检测（冻结目标降频保活） */
    val pid: Int = -1
)
private val activeGnssNmeaBinders = ConcurrentHashMap<IBinder, GnssNmeaRegistrationInfo>()

// 存储当前活跃的目标应用 ILocationCallback (单次定位) 映射
private data class CallbackRegistrationInfo(
    val callback: Any,
    val packageName: String,
    val registeredTime: Long = System.currentTimeMillis(),
    val uid: Int = -1
)
private val activeCallbackBinders = ConcurrentHashMap<IBinder, CallbackRegistrationInfo>()

// 存储当前活跃的目标应用 PendingIntent 映射
private val activePendingIntents = ConcurrentHashMap<android.app.PendingIntent, String>()

@Volatile
private var isHeartbeatTimerStarted = false

/**
 * 静止降频状态机（InjectCadence.StationaryThrottle）：心跳保持 400ms 固定触拍（Timer period 不可变，
 * 不重建 Timer），注入分支据此决定本触拍是否执行。仅心跳 TimerTask 线程访问，无需加锁。
 * 热重载随各代 classloader 重新实例化，状态自然归位。
 */
private val heartbeatInjectThrottle = com.vincenthzr.locationspoofer.utils.InjectCadence.StationaryThrottle()

/** Flatten module-defined registrations into bootstrap arrays before handing them to new code. */
internal fun saveSystemLocationReloadState(): Array<Any> = arrayOf(
    activeListenerBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.listener, info.packageName, info.provider, info.registeredTime, info.uid, info.pid)
    },
    activeGnssStatusBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.listener, info.packageName, info.registeredTime, info.uid, info.pid)
    },
    activeGnssNmeaBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.listener, info.packageName, info.registeredTime, info.uid, info.pid)
    },
    activeCallbackBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.callback, info.packageName, info.registeredTime, info.uid)
    },
    activePendingIntents.mapTo(java.util.ArrayList()) { (pendingIntent, packageName) ->
        arrayOf<Any>(pendingIntent, packageName)
    }
)

internal fun clearSystemLocationReloadState() {
    isHeartbeatTimerStarted = false
    activeListenerBinders.clear()
    activeGnssStatusBinders.clear()
    activeGnssNmeaBinders.clear()
    activeCallbackBinders.clear()
    activePendingIntents.clear()
    spoofedListenerInstances.clear()
}

internal fun LocationHooker.restoreSystemLocationReloadState(value: Any?) {
    val state = value as? Array<*> ?: return
    fun rows(index: Int): List<Array<*>> = (state.getOrNull(index) as? List<*>)?.filterIsInstance<Array<*>>() ?: emptyList()
    rows(0).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        val listener = row[1]!!
        activeListenerBinders[binder] = ListenerRegistrationInfo(
            listener, row[2] as String, row[3] as String, row[4] as Long,
            row.getOrNull(5) as? Int ?: -1, row.getOrNull(6) as? Int ?: -1
        )
        spoofedListenerInstances.add(listener)
        ensureCallbackHooked(listener, "onLocationChanged")
        runCatching { ModuleBinderDeaths.watch(binder) { activeListenerBinders.remove(binder) } }
    }
    rows(1).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        activeGnssStatusBinders[binder] = GnssStatusRegistrationInfo(
            row[1]!!, row[2] as String, row[3] as Long,
            row.getOrNull(4) as? Int ?: -1, row.getOrNull(5) as? Int ?: -1
        )
        runCatching { ModuleBinderDeaths.watch(binder) { activeGnssStatusBinders.remove(binder) } }
    }
    rows(2).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        activeGnssNmeaBinders[binder] = GnssNmeaRegistrationInfo(
            row[1]!!, row[2] as String, row[3] as Long,
            row.getOrNull(4) as? Int ?: -1, row.getOrNull(5) as? Int ?: -1
        )
        runCatching { ModuleBinderDeaths.watch(binder) { activeGnssNmeaBinders.remove(binder) } }
    }
    rows(3).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        val callback = row[1]!!
        activeCallbackBinders[binder] = CallbackRegistrationInfo(callback, row[2] as String, row[3] as Long, row.getOrNull(4) as? Int ?: -1)
        spoofedListenerInstances.add(callback)
        ensureCallbackHooked(callback, "onLocation")
        runCatching { ModuleBinderDeaths.watch(binder) { activeCallbackBinders.remove(binder) } }
    }
    rows(4).forEach { row -> activePendingIntents[row[0] as android.app.PendingIntent] = row[1] as String }
}

/** 注册时只拿到占位包名（没有显式包名）的记录 */
private val PLACEHOLDER_PACKAGES = setOf("unknown", "target", "caller")

/**
 * 抓到的注册在每次投递时都按当前设置重新判断：用户把 App 移出名单、在"所有应用 / 指定应用"间切换后立即生效，
 * 不用等它重新注册。
 */
private fun isStillTarget(packageName: String, uid: Int, config: JSONObject): Boolean =
    SystemHookUtils.isTargetCaller(
        null,
        packageName.takeUnless { it in PLACEHOLDER_PACKAGES },
        config,
        uid.takeIf { it > 1000 }
    )

/** 包名可用于按 App 选坐标系时返回它，占位包名返回 null */
private fun recipientPackage(packageName: String?): String? = packageName?.takeUnless { it in PLACEHOLDER_PACKAGES }

// =========================================================================
// GMS 双源矛盾（OEM 机型）。
//
// 背景：AOSP 基线机型已把 com.google.android.gms 移出基线豁免名单（AospVendor
// removedBaseExemptPackages，GMS 就是原生机的定位融合引擎，照常喂模拟数据）；
// ColorOS/HyperOS/OneUI/OriginOS/MagicOS/Flyme 等有自家定位融合服务的机型**未**移除豁免。
// 这些机型上 GMS 拿到的是真实 Wi-Fi/基站的 network/fused 定位，同时又作为普通订阅者
// 收到系统派发的伪造 GPS 帧：同一时刻两个坐标源互相打架，GMS 融合引擎往往判伪造
// GPS"移动过快"而回退真实位置（双源矛盾）。
//
// 处理：GMS 的豁免保留（不进目标名单，避免污染它的非定位功能），但把"喂模拟数据"的
// 路径对 GMS 单独放行：
// 1. injectGmsNetworkFusedFix——向 network/fused provider 注入带 INJECTED_FIX_EXTRA 与
//    fusionProvider 标记的伪造帧（injectGnssFixIntoSystem 的姊妹路径），让 GMS 的融合
//    输入与伪造 GPS 同源；
// 2. 各改写点（getLastLocation / getCurrentLocation / acceptLocationChange /
//    deliverOnLocationChanged）对 GMS 订阅者同样改写成一帧伪造副本，堵住缓存读取与
//    network/fused 直供的真实坐标；
// 3. onReportLocation 记住 network/fused 的 provider manager 供注入使用。
// GMS 的监听注册也照常捕获（仅登记，心跳侧 isStillTarget=false 不会误推），
// 否则 acceptLocationChange / Transport 侧拿不到它的 uid/包名无法识别。
// =========================================================================

private const val GMS_PACKAGE = "com.google.android.gms"

/** GMS 进程的 UID（system_server 里查一次缓存；查不到返回 -1，之后所有 GMS 判定按 false 处理） */
@Volatile
private var cachedGmsUid: Int = -1

private fun gmsCallerUid(): Int {
    if (cachedGmsUid > 0) return cachedGmsUid
    val uid = runCatching {
        SystemHookUtils.getSystemContext()?.packageManager?.getPackageUid(GMS_PACKAGE, 0)
    }.getOrNull() ?: -1
    if (uid > 0) cachedGmsUid = uid
    return uid
}

/**
 * 当前机型是否处于"GMS 豁免未移除 + 厂商自有融合服务"的双源矛盾场景：
 * OEM 家族（非 AOSP 基线）且 GMS 仍在豁免名单里。纯机型条件，与模拟是否开启无关。
 */
private fun gmsDualSourceVendor(): Boolean {
    if (!SystemHookUtils.EXEMPT_PACKAGES.contains(GMS_PACKAGE)) return false
    return try {
        VendorRegistry.active.family != RomFamily.AOSP
    } catch (_: Throwable) {
        false
    }
}

/** gmsDualSourceVendor + 模拟已开启 */
private fun gmsDualSourceActive(config: JSONObject?): Boolean =
    config != null && config.optBoolean("active", false) && gmsDualSourceVendor()

/**
 * IPC 入口用的 GMS 来电识别：显式包名、CallerIdentity / 请求对象里的 UID（含
 * clearCallingIdentity 前抓到的 overrideUid）与 Binder.getCallingUid() 任一命中即算。
 */
private fun isGmsCallerArgs(pkg: String?, overrideUid: Int?, args: List<Any?>): Boolean {
    if (pkg == GMS_PACKAGE) return true
    val gmsUid = gmsCallerUid()
    if (gmsUid <= 0) return false
    val uid = overrideUid ?: android.os.Binder.getCallingUid()
    if (uid == gmsUid) return true
    for (arg in args) {
        if (arg == null) continue
        if (arg is android.app.PendingIntent &&
            runCatching { arg.creatorPackage == GMS_PACKAGE }.getOrDefault(false)
        ) return true
        val className = arg.javaClass.simpleName
        if (className.contains("Identity") || className.contains("Request") ||
            className.contains("Registration") || className == "AttributionSource"
        ) {
            try {
                if ((XposedHelpers.callMethod(arg, "getUid") as? Int) == gmsUid) return true
            } catch (_: Throwable) {}
            try {
                if (XposedHelpers.getIntField(arg, "mUid") == gmsUid) return true
            } catch (_: Throwable) {}
        }
    }
    return false
}

/** 从注册 identity 解出的（包名, uid）是否属于 GMS——acceptLocationChange / Transport 侧使用 */
private fun isGmsSubscriber(pkg: String?, uid: Int?): Boolean {
    if (pkg == GMS_PACKAGE) return true
    if (uid == null) return false
    val gmsUid = gmsCallerUid()
    return gmsUid > 0 && uid == gmsUid
}

/** Transport 侧的 GMS 订阅者判定：登记信息（uid/包名）、回退包名与 PendingIntent 创建者任一命中 */
private fun isGmsTransportSubscriber(
    listenerInfo: ListenerRegistrationInfo?,
    callbackInfo: CallbackRegistrationInfo?,
    targetPkg: String?,
    pi: android.app.PendingIntent?
): Boolean {
    if (isGmsSubscriber(listenerInfo?.packageName, listenerInfo?.uid)) return true
    if (isGmsSubscriber(callbackInfo?.packageName, callbackInfo?.uid)) return true
    if (targetPkg == GMS_PACKAGE) return true
    if (pi != null && runCatching { pi.creatorPackage == GMS_PACKAGE }.getOrDefault(false)) return true
    return false
}

/** GMS 双源路径日志：与 logWhitelistMatch 同款 5 秒节流，避免每次 IPC 都刷 */
private val gmsSoftLogTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

private fun logGmsSoft(key: String, message: String) {
    val now = System.currentTimeMillis()
    val last = gmsSoftLogTimes[key] ?: 0L
    if (now - last > 5000L) {
        gmsSoftLogTimes[key] = now
        logLoc(message)
    }
}

/**
 * 从注册参数里尽力解析调用方进程 PID（CallerIdentity / IBinder.getPid），拿不到返回 -1。
 * 用于冻结检测：冻结目标降频投递保活（见 [isProcessFrozen]）。
 */
private fun extractCallerPid(args: List<Any?>): Int {
    for (arg in args) {
        if (arg == null) continue
        val pid = runCatching { XposedHelpers.callMethod(arg, "getPid") as? Int }.getOrNull()
        if (pid != null && pid > 0) return pid
        val fieldPid = runCatching { XposedHelpers.getIntField(arg, "pid") }.getOrNull()
        if (fieldPid != null && fieldPid > 0) return fieldPid
    }
    return -1
}

// 冻结检测结果缓存：避免每帧读 /proc，目标 10 秒内复用上次结果
private data class FrozenState(val frozen: Boolean, val checkedAt: Long)

// 冻结目标降频放行记录：key = uid，value = 上次放行的秒；每 2 秒放行一帧
private val frozenGate = ConcurrentHashMap<Int, Long>()

/** 冻结目标的降频门：每 2 秒放行一帧 Location（保活节奏） */
private fun shouldDeliverFrozen(uid: Int, nowWall: Long): Boolean {
    val sec = nowWall / 1000L
    val last = frozenGate[uid] ?: Long.MIN_VALUE
    if (sec - last >= 2L) {
        frozenGate[uid] = sec
        return true
    }
    return false
}

// key: pid; 冻结判定走 cgroup v2 的 cgroup.freeze 文件，读不到（低版本/无权限）一律视为未冻结
private val frozenCache = ConcurrentHashMap<Int, FrozenState>()

/**
 * 目标进程是否被系统冻结（ColorOS/MIUI 等的后台冻结器）。
 * 冻结时 App 的 binder 缓冲仍在但不消费，持续全速投递会积压帧、解冻时回放旧位置；
 * 心跳据此对冻结目标降频（Location 每 2 秒一帧、GNSS/NMEA 暂停）——缓冲里始终只有
 * 最新一两帧，解冻瞬间 App 收到的就是当前路线位置，无瞬移、无长时间空窗。
 */
private fun isProcessFrozen(pid: Int): Boolean {
    if (pid <= 0) return false
    val now = System.currentTimeMillis()
    frozenCache[pid]?.let { cached ->
        if (now - cached.checkedAt < 10_000L) return cached.frozen
    }
    val frozen = runCatching {
        val cmd = File("/proc/$pid/cmdline").readText().trim('\u0000', ' ', '\n')
        if (cmd.isEmpty()) return@runCatching false
        // cgroup v2: /sys/fs/cgroup/uid_<uid>/pid_<pid>/cgroup.freeze  == 1 表示冻结
        // 先找该 pid 的 cgroup 路径
        val cgroup = File("/proc/$pid/cgroup").readText()
        val path = cgroup.lineSequence().firstOrNull { it.startsWith("0::") }?.substringAfter("0::")
        if (path == null) return@runCatching false
        val freezeFile = File("/sys/fs/cgroup$path/cgroup.freeze")
        if (!freezeFile.exists()) return@runCatching false
        freezeFile.readText().trim() == "1"
    }.getOrDefault(false)
    frozenCache[pid] = FrozenState(frozen, now)
    return frozen
}

/** 每个 provider 最近一次真实（不是心跳注入的）定位，非目标 App 读"最后已知位置"时用它代替被注入的伪造定位 */
private val lastRealFixes = ConcurrentHashMap<String, Any>()

/**
 * 不把这次投递交给该订阅者：返回值是对象时返回 null（系统据此跳过），boolean 返回 false，
 * 其他基本类型无法表达"跳过"，只能照常执行。
 */
private fun skipDelivery(method: java.lang.reflect.Member?, proceed: () -> Any?): Any? {
    val returnType = (method as? java.lang.reflect.Method)?.returnType ?: return null
    return when {
        returnType == java.lang.Boolean.TYPE -> false
        !returnType.isPrimitive -> null
        else -> proceed()
    }
}

/** 找到目标监听者/回调对象类之后，Hook 一次，按实例身份决定要不要改写投递内容 */
private fun LocationHooker.ensureCallbackHooked(callback: Any, vararg deliveryMethodNames: String) {
    val clazz = callback.javaClass
    if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return
    for (methodName in deliveryMethodNames) {
        try {
            // 这里 Hook 的是 binder 代理类，所有 App 的监听都是同一个类：只改写抓到、且现在仍是目标的那些，
            // 而且换成伪造副本再投递——参数里的 Location 是系统交给所有订阅者的同一个对象
            XposedHelpers.hookAllMethods(clazz, methodName) { innerChain, _ ->
                val binder = (innerChain.thisObject as? IInterface)?.asBinder() ?: (innerChain.thisObject as? IBinder)
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val listenerInfo = binder?.let { activeListenerBinders[it] }
                    val callbackInfo = binder?.let { activeCallbackBinders[it] }
                    val pkg = listenerInfo?.packageName ?: callbackInfo?.packageName
                    val uid = listenerInfo?.uid ?: callbackInfo?.uid ?: -1
                    val isTarget = when {
                        pkg != null -> isStillTarget(pkg, uid, config) ||
                            // GMS 双源：豁免保留，但派发到 GMS 监听的帧同样改写（与 acceptLocationChange
                            // 同款软改写；两层的改写是幂等的——同一 tick 内按包名取到同一帧坐标）
                            (gmsDualSourceActive(config) && isGmsSubscriber(pkg, uid.takeIf { it > 0 }))
                        else -> spoofedListenerInstances.contains(innerChain.thisObject)
                    }
                    if (isTarget) {
                        val motion = getCurrentSpoofedMotion("WGS-84", recipientPackage(pkg))
                        if (motion != null) {
                            val fakeArgs = LocationCopies.fakeArgs(
                                innerChain.args,
                                motion,
                                RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                getJitteredAccuracy()
                            )
                            logLoc("[SysLoc] Rewrote location in callback $methodName for $pkg (lat=${motion.lat}, lng=${motion.lng})")
                            return@hookAllMethods innerChain.proceed(fakeArgs)
                        }
                    }
                }
                return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }
}

/** LocationManagerService 实例：任意一次被 Hook 的 IPC 调用时记下，用来查找系统 GPS provider */
@Volatile
private var locationManagerServiceInstance: Any? = null

/** 系统 GPS provider 对应的 LocationProviderManager，心跳据此主动注入伪造 GNSS 定位 */
@Volatile
private var gpsProviderManager: Any? = null

@Volatile
private var gnssInjectFailureLogged = false

private fun rememberProviderManager(manager: Any?) {
    if (manager == null || gpsProviderManager != null) return
    val name = runCatching { XposedHelpers.getObjectField(manager, "mName") as? String }.getOrNull()
    if (name == LocationManager.GPS_PROVIDER) gpsProviderManager = manager
}

@Volatile
private var gnssInjectStartLogged = false

private fun findGpsProviderManager(): Any? {
    gpsProviderManager?.let { return it }
    // 室内 GPS 一直不上报、也没有 App 新注册时，上面两个 Hook 都抓不到实例；
    // system_server 进程内 ServiceManager.getService("location") 返回的就是 LocationManagerService 本身
    val service = locationManagerServiceInstance
        ?: runCatching {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "location")
        }.getOrNull()?.also { locationManagerServiceInstance = it }
        ?: return null
    val managers = runCatching { XposedHelpers.getObjectField(service, "mProviderManagers") as? Iterable<*> }.getOrNull()
        ?: return null
    managers.forEach { rememberProviderManager(it) }
    return gpsProviderManager
}

/**
 * 全局模式下，主动向系统 GPS provider 注入一帧伪造 GNSS 定位（相当于 GPS 芯片自己上报了一次）。
 *
 * 原本只靠两条路让别的 App 跟着动：真实定位上报时被 onReportLocation 改写，或者心跳向"注册时抓到的"
 * 监听推送。室内没有 GPS、网络定位又很久才出一次，而 GMS 等常驻进程的注册早在开机时就完成，
 * 一旦没抓到，路线模拟时别的 App 的位置就几乎不动、隔很久才跳一下，GPS 信号也显示很弱。
 * 从 provider 层注入后，系统按正常流程把这一帧投递给订阅 GPS 的 App 和 GMS，路线每秒都会前进；
 * 带 [LocationCopies.INJECTED_FIX_EXTRA] 标记，非目标 App 在 acceptLocationChange 处被跳过。
 */
private fun LocationHooker.injectGnssFixIntoSystem(classLoader: ClassLoader) {
    val config = readConfig() ?: return
    if (!config.optBoolean("active", false) || !config.optBoolean("system_hook_global_mode", false)) return
    val manager = findGpsProviderManager()
    if (manager == null) {
        if (!gnssInjectFailureLogged) {
            gnssInjectFailureLogged = true
            logLoc("[SysLoc] GNSS fix injection: gps LocationProviderManager not found")
        }
        return
    }
    val motion = getCurrentSpoofedMotion("WGS-84") ?: return
    val location = SystemHookUtils.buildFakeLocation(
        classLoader,
        LocationManager.GPS_PROVIDER,
        motion,
        RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
        getJitteredAccuracy()
    ) ?: return
    // 打上标记：系统会把它投递给所有订阅 GPS 的 App、存成"最后已知位置"，非目标 App 和缓存据此把它过滤掉
    LocationCopies.markInjected(location)
    val resultClass = XposedHelpers.findClassIfExists("android.location.LocationResult", classLoader) ?: return
    val result = runCatching { XposedHelpers.callStaticMethod(resultClass, "wrap", location) }.getOrNull()
        ?: runCatching {
            val array = java.lang.reflect.Array.newInstance(location.javaClass, 1).also { java.lang.reflect.Array.set(it, 0, location) }
            XposedHelpers.callStaticMethod(resultClass, "create", array)
        }.getOrNull()
        ?: return
    try {
        XposedHelpers.callMethod(manager, "onReportLocation", result)
        if (!gnssInjectStartLogged) {
            gnssInjectStartLogged = true
            logLoc("[SysLoc] GNSS fix injection into gps provider started (${manager.javaClass.name})")
        }
    } catch (t: Throwable) {
        if (!gnssInjectFailureLogged) {
            gnssInjectFailureLogged = true
            logLoc("[SysLoc] inject GNSS fix into gps provider failed: $t")
        }
    }
}

/**
 * OEM 双源矛盾路径：向系统 network/fused provider 注入带 [LocationCopies.INJECTED_FIX_EXTRA]
 * 与 fusionProvider 标记的伪造定位（[injectGnssFixIntoSystem] 的姊妹路径）。
 *
 * 这些机型的 GMS 豁免未移除：GMS 收到的是真实 Wi-Fi/基站的 network/fused 定位，同时作为普通
 * 订阅者又拿到伪造 GPS 帧，融合引擎两源打架。把伪造帧打进 network/fused 后，GMS 的融合输入
 * 与伪造 GPS 同源——真实 network 定位不再到达 GMS（isInjected 拦截 + 各改写点对 GMS 的软改写）。
 * 非目标 App 与"最后已知位置"缓存照旧把带标记帧过滤掉，不污染其他订阅者。
 */
private fun LocationHooker.injectGmsNetworkFusedFix(classLoader: ClassLoader) {
    val config = readConfig() ?: return
    if (!gmsDualSourceActive(config)) return
    val motion = getCurrentSpoofedMotion("WGS-84") ?: return
    val altitude = RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
    val accuracy = getJitteredAccuracy()

    for (providerName in arrayOf("network", "fused")) {
        val manager = findProviderManagerByName(providerName) ?: continue
        val location = SystemHookUtils.buildFakeLocation(classLoader, providerName, motion, altitude, accuracy) ?: continue
        // 打上心跳注入标记：非目标订阅者、缓存、真实定位兜底据此把它过滤掉
        LocationCopies.markInjected(location)
        try {
            val extras = XposedHelpers.callMethod(location, "getExtras") as? android.os.Bundle
            extras?.putString("fusionProvider", providerName)
            if (extras != null) XposedHelpers.callMethod(location, "setExtras", extras)
        } catch (_: Throwable) {}
        val result = runCatching {
            val resultClass = XposedHelpers.findClass("android.location.LocationResult", classLoader)
            runCatching { XposedHelpers.callStaticMethod(resultClass, "wrap", location) }.getOrNull()
                ?: runCatching {
                    val array = java.lang.reflect.Array.newInstance(location.javaClass, 1)
                        .also { java.lang.reflect.Array.set(it, 0, location) }
                    XposedHelpers.callStaticMethod(resultClass, "create", array)
                }.getOrNull()
        }.getOrNull() ?: continue
        try {
            XposedHelpers.callMethod(manager, "onReportLocation", result)
            if (!gmsNetworkInjectLogged) {
                gmsNetworkInjectLogged = true
                logLoc("[SysLoc] GMS dual-source: injecting spoofed network/fused fixes (${manager.javaClass.name})")
            }
        } catch (t: Throwable) {
            if (!gmsNetworkInjectLogged) {
                gmsNetworkInjectLogged = true
                logLoc("[SysLoc] GMS dual-source: inject network/fused fix failed: $t")
            }
        }
    }
}

/** network/fused 的 LocationProviderManager 实例，注入用；与 gpsProviderManager 同样的记忆方式 */
@Volatile
private var networkProviderManager: Any? = null
@Volatile
private var fusedProviderManager: Any? = null

@Volatile
private var gmsNetworkInjectLogged = false

private fun findProviderManagerByName(name: String): Any? {
    val existing = when (name) {
        "network" -> networkProviderManager
        "fused" -> fusedProviderManager
        else -> null
    }
    if (existing != null) return existing
    // 与 findGpsProviderManager 同款兜底：开机早期尚无 IPC 记下实例时，从 ServiceManager 取
    val service = locationManagerServiceInstance
        ?: runCatching {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "location")
        }.getOrNull()?.also { locationManagerServiceInstance = it }
        ?: return null
    val managers = runCatching { XposedHelpers.getObjectField(service, "mProviderManagers") as? Iterable<*> }.getOrNull()
        ?: return null
    managers.forEach { manager ->
        if (manager == null) return@forEach
        rememberProviderManager(manager)
        val mName = runCatching { XposedHelpers.getObjectField(manager, "mName") as? String }.getOrNull()
        when (mName) {
            "network" -> if (networkProviderManager == null) networkProviderManager = manager
            "fused" -> if (fusedProviderManager == null) fusedProviderManager = manager
        }
    }
    return when (name) {
        "network" -> networkProviderManager
        "fused" -> fusedProviderManager
        else -> null
    }
}

/**
 * 启动 system_server 内部的主动心跳推送定时器
 * 当目标应用处于活动状态时，此定时器主动向客户端 Binder 投递平滑的伪造坐标、
 * 20+ 真实多星座卫星（GnssStatus）以及标准 NMEA-0183 报文，彻底消除 GPS 状态测试工具卫星数为 0 的问题。
 */
private fun LocationHooker.startSystemLocationHeartbeat(classLoader: ClassLoader) {
    if (isHeartbeatTimerStarted) return
    synchronized(activeListenerBinders) {
        if (isHeartbeatTimerStarted) return
        isHeartbeatTimerStarted = true
    }

    val timer = ownReloadTimer(Timer("LocationSpoofer-SysHeartbeat", true))
    timer.scheduleAtFixedRate(object : TimerTask() {
        override fun run() {
            try {
                try {
                    tryHookPendingSystemServices(classLoader)
                } catch (_: Throwable) {}

                // 0/0.1 注入门控（InjectCadence）：config 周期可配（缺省 400 = 旧行为）+ 静止自适应降频。
                // 取不到 config/motion 按"应注入"处理——会话未启动时保持旧行为，不让降频逻辑影响 inactive 态。
                val injectDue = try {
                    val cfg = readConfig()
                    if (cfg == null || !cfg.optBoolean("active", false)) {
                        true
                    } else {
                        val spd = getCurrentSpoofedMotion("WGS-84")?.speed
                        val cfgInterval = com.vincenthzr.locationspoofer.utils.InjectCadence.heartbeatIntervalMs(cfg)
                        val due = heartbeatInjectThrottle.onTick(spd, android.os.SystemClock.elapsedRealtime(), cfgInterval)
                        // [INSTR-TEMP] 节奏探针累计：60 秒打印一条（配置周期/实际注入数/静止 tick 占比）
                        val probeSec = System.currentTimeMillis() / 1000L
                        if (probeSec % 60L == 0L && probeSec != cadenceProbeLastSec) {
                            cadenceProbeLastSec = probeSec
                            logLoc(
                                "[Cadence] interval=${cfgInterval}ms injects/60s=${cadenceProbeInjects} " +
                                    "stationaryTicks=${cadenceProbeStationaryTicks}/${cadenceProbeTotalTicks} " +
                                    "speed=${spd}"
                            )
                            cadenceProbeInjects = 0
                            cadenceProbeStationaryTicks = 0
                            cadenceProbeTotalTicks = 0
                        } else {
                            cadenceProbeTotalTicks++
                            if (due) cadenceProbeInjects++
                            if (spd != null && spd <= com.vincenthzr.locationspoofer.utils.InjectCadence.STATIONARY_SPEED_THRESHOLD) cadenceProbeStationaryTicks++
                        }
                        due
                    }
                } catch (_: Throwable) {
                    true
                }
                if (injectDue) {
                    // 0. 全局模式：按配置周期向系统 GPS provider 注入一帧伪造 GNSS 定位（缺省 400ms = 旧行为，
                    // 静止时经 StationaryThrottle 放宽到 1.5s），不依赖是否抓到了目标 App 的监听器
                    try {
                        injectGnssFixIntoSystem(classLoader)
                    } catch (_: Throwable) {}

                    // 0.1 OEM 双源矛盾图：向 network/fused 注入同源伪造帧，让幸免中的 GMS 融合输入与伪造 GPS 同源
                    try {
                        injectGmsNetworkFusedFix(classLoader)
                    } catch (_: Throwable) {}
                }


                // 0.5 目标进程保活（必须在"无监听器就 return"之前：目标被杀时监听器恰好全空，
                // 这正是需要拉活的时刻）。system_context 作为调用方不受 BG-FGS 启动限制。
                try {
                    val config0 = readConfig()
                    // [INSTR-TEMP] 保活触发探针：60 秒一次，确认心跳段在跑、函数被调用
                    val kaProbeSec = System.currentTimeMillis() / 1000L
                    if (kaProbeSec % 60L == 0L && kaProbeSec != lastKaProbeSec) {
                        lastKaProbeSec = kaProbeSec
                        logLoc("[KeepAlive] tick probe: config=${config0 != null} active=${config0?.optBoolean("active", false)} " +
                            "targets=${config0?.optJSONArray("system_hook_packages")?.length() ?: -1} " +
                            "disabled=${keepAliveDisabled.size} started=${keepAliveStarted.size}")
                    }
                    if (config0 != null && config0.optBoolean("active", false)) {
                        tryTargetProcessKeepAlive(config0)
                    } else {
                        // 会话停止：清空保活状态。此前清理分支写在 tryTargetProcessKeepAlive
                        // 内部、而该函数只在 active=true 时被调用——死代码，跨会话残留的
                        // keepAliveStarted 会让第二次会话不再提升，keepAliveLastPid 残留会因
                        // PID 复用把死进程误判为存活
                        keepAliveAttempts.clear()
                        keepAliveStarted.clear()
                        keepAliveLastPid.clear()
                        keepAlivePullAt.clear()
                        keepAliveStrikes.clear()
                        keepAliveDisabled.clear()
                    }
                } catch (_: Throwable) {}

                if (activeListenerBinders.isEmpty() && activeGnssStatusBinders.isEmpty() && activeGnssNmeaBinders.isEmpty()) return
                val config = readConfig() ?: return
                if (!config.optBoolean("active", false)) return

                val motion = getCurrentSpoofedMotion("WGS-84") ?: return
                val altitude = RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
                val accuracy = getJitteredAccuracy()

                // 冻结目标会把心跳单线程整体卡死：目标 App 被系统冻结后其 binder 缓冲不再消费，
                // oneway 投递虽然不阻塞，但反射调用走的是代理的 transact，在冻结/缓冲满时可能长时间挂起；
                // 真机复现（2026-11-16 21:55 窗口）：运动校园切后台后 54.7 秒内所有目标的位置投递全部停摆，
                // 直到用户切回前台、App 解冻重新注册监听器才恢复。这里把每个目标的投递交给独立的
                // 心跳线程池并限制单次投递时长，任何一个目标卡住都不再拖垮其他目标的刷新。
                val deliverPool = heartbeatDeliveryPool()
                var pending = 0
                val deliveryDone = java.util.concurrent.CountDownLatch(1)
                // 帧构造时刻：投递任务在池里排队/被冻结目标拖住时，超龄帧直接丢弃，
                // 避免解冻后 App 收到带着旧时间戳的"回放帧"造成位置瞬移
                val frameBuiltAt = android.os.SystemClock.elapsedRealtime()
                val nowWall = System.currentTimeMillis()

                // 1. 推送定位坐标给目标应用 ILocationListener
                if (activeListenerBinders.isNotEmpty()) {
                    for ((binder, info) in activeListenerBinders) {
                        if (!binder.isBinderAlive) {
                            activeListenerBinders.remove(binder)
                            continue
                        }
                        // 不再是目标（被移出名单、切换了模式）就不推，但保留记录，切回来时继续
                        if (!isStillTarget(info.packageName, info.uid, config)) continue
                        // 冻结保活：被冻结的目标降频到每 2 秒一帧——binder 缓冲里始终只有最新一两帧，
                        // 解冻瞬间 App 收到的就是当前路线位置（既不断流也不积压回放）
                        if (isProcessFrozen(info.pid) && !shouldDeliverFrozen(info.uid, nowWall)) continue
                        val appMotion = getCurrentSpoofedMotion("WGS-84", recipientPackage(info.packageName)) ?: motion
                        val fakeLoc = SystemHookUtils.buildFakeLocation(
                            classLoader,
                            info.provider,
                            appMotion,
                            altitude,
                            accuracy
                        )
                        if (fakeLoc != null) {
                            val listener = info.listener
                            pending++
                            deliverPool.execute {
                                try {
                                    if (android.os.SystemClock.elapsedRealtime() - frameBuiltAt <= 2_000L) {
                                        dispatchFakeLocationToListener(listener, fakeLoc)
                                    }
                                } catch (_: Throwable) {
                                } finally {
                                    deliveryDone.countDown()
                                }
                                if (!binder.isBinderAlive) {
                                    activeListenerBinders.remove(binder)
                                }
                            }
                        }
                    }
                }

                // 2. 推送 20+ 真实卫星星座给目标应用 IGnssStatusListener (GnssStatus / GpsStatus)
                if (activeGnssStatusBinders.isNotEmpty()) {
                    val satCount = config.optInt("satellite_count", 20).coerceIn(4, 32)
                    val enableJitter = config.optBoolean("enable_jitter", true)
                    val gnssStatus = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                        classLoader,
                        satCount,
                        enableJitter,
                        null
                    )
                    for ((binder, info) in activeGnssStatusBinders) {
                        if (!binder.isBinderAlive) {
                            activeGnssStatusBinders.remove(binder)
                            continue
                        }
                        if (!isStillTarget(info.packageName, info.uid, config)) continue
                        // 冻结目标暂停卫星流：解冻后下一次心跳立即恢复，App 无感
                        if (isProcessFrozen(info.pid)) continue
                        val callback = info.listener
                        pending++
                        deliverPool.execute {
                            try {
                                if (android.os.SystemClock.elapsedRealtime() - frameBuiltAt <= 2_000L) {
                                    dispatchGnssStatus(callback, gnssStatus, classLoader)
                                }
                            } catch (_: Throwable) {
                            } finally {
                                deliveryDone.countDown()
                            }
                            if (!binder.isBinderAlive) {
                                activeGnssStatusBinders.remove(binder)
                            }
                        }
                    }
                }

                // 3. 推送标准 NMEA-0183 报文流给目标应用 IGnssNmeaListener
                if (activeGnssNmeaBinders.isNotEmpty()) {
                    val nowMs = System.currentTimeMillis()
                    // B39-X1：NMEA 与同 tick 的 Location 投递（上文第 1 段）同源——Location
                    // 已按接收者 getCurrentSpoofedMotion("WGS-84", recipientPackage(...)) 取坐标系，
                    // NMEA 此前却在循环外用全局 motion 一把梭：app_coordinate_systems 给目标
                    // 配置了自定义坐标系（尤其 system_hook_packages 白名单内、不在 LSPosed
                    // 作用域、只能走系统侧的 App）时，同秒 Location 按自定义系、NMEA 按默认
                    // WGS-84，两通道差数百米。改为循环内逐接收者换算，句子集按包名缓存，
                    // 同 tick 同包只构造一次；注册即推路径已传 explicitPkg，这里对齐首帧口径。
                    val nmeaByPkg = HashMap<String?, List<String>>()
                    for ((binder, info) in activeGnssNmeaBinders) {
                        if (!binder.isBinderAlive) {
                            activeGnssNmeaBinders.remove(binder)
                            continue
                        }
                        if (!isStillTarget(info.packageName, info.uid, config)) continue
                        // 冻结目标暂停 NMEA 流：同上，解冻即恢复
                        if (isProcessFrozen(info.pid)) continue
                        val recipient = recipientPackage(info.packageName)
                        val nmeas = nmeaByPkg.getOrPut(recipient) {
                            // 取不到按接收者的 motion 时回退全局 motion，与第 1 段写法一致
                            val appMotion = getCurrentSpoofedMotion("WGS-84", recipient) ?: motion
                            buildMockNmeaSentences(appMotion, altitude, accuracy, config)
                        }
                        val callback = info.listener
                        pending++
                        deliverPool.execute {
                            try {
                                if (android.os.SystemClock.elapsedRealtime() - frameBuiltAt <= 2_000L) {
                                    for (line in nmeas) {
                                        dispatchNmea(callback, nowMs, line)
                                    }
                                }
                            } catch (_: Throwable) {
                            } finally {
                                deliveryDone.countDown()
                            }
                            if (!binder.isBinderAlive) {
                                activeGnssNmeaBinders.remove(binder)
                            }
                        }
                    }
                }

                    // 本轮投递的总等待上限：正常情况几毫秒就完成；某个目标被冻结卡住时最多等 150ms
                    // 就放行下一 tick，卡住的投递留在池里自生自灭，不再拖慢全局节奏。
                    if (pending > 0) {
                        deliveryDone.awaitOrTimeout(150)
                    }
            } catch (_: Throwable) {}
        }
    // 400ms（2.5Hz）：位置标记每秒刷新 2~3 次，配合 LocationJitter 的高频不规律分量呈现
    // "小范围、不规律、频次多"的真实 GPS 抖动感；相邻投递坐标差 ≈ 路线推进 1.2m ± 漂移 0.5m，
    // App 算出的瞬时速度 1.6~4.4 m/s，在合理跑步区间内不会触发校验标红。
    }, 400L, 400L)
}

/** 心跳投递线程池：每个目标的 binder 调用独立执行，冻结目标不再阻塞其他目标的投递 */
@Volatile
private var deliveryPoolRef: java.util.concurrent.ThreadPoolExecutor? = null
private val deliveryPoolLock = Any()

private fun heartbeatDeliveryPool(): java.util.concurrent.ThreadPoolExecutor {
    deliveryPoolRef?.let { return it }
    synchronized(deliveryPoolLock) {
        deliveryPoolRef?.let { return it }
        val pool = java.util.concurrent.ThreadPoolExecutor(
            2, 6, 30L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(64),
            { r -> Thread(r, "LocationSpoofer-SysDeliver").apply { isDaemon = true } },
            // 队列满（目标大面积冻结）时丢弃最旧的任务：宁可少发几帧，也不能让队列无限积压
            java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
        )
        deliveryPoolRef = pool
        return pool
    }
}

// ---- 目标进程保活（system_server 侧启动方，见 TargetProcessKeepAlive 的说明） ----

/** uid -> 上次启动尝试的墙钟；会话停止时清空 */
private val keepAliveAttempts = ConcurrentHashMap<Int, Long>()
/** uid -> 本会话已成功启动过 FGS（进程存活期间不再重复启动） */
private val keepAliveStarted = ConcurrentHashMap.newKeySet<Int>()
/** uid -> 上次已知存活 pid（用于检测"监听器全没了=进程死了"） */
private val keepAliveLastPid = ConcurrentHashMap<Int, Int>()
/** uid -> 最近一次成功拉活的墙钟（用于"拉活后很快又死"的熔断判定） */
private val keepAlivePullAt = ConcurrentHashMap<Int, Long>()
/** uid -> 拉活后 30 秒内进程再次消失的次数 */
private val keepAliveStrikes = ConcurrentHashMap<Int, Int>()
/** uid -> 熔断停用（目标两次拉活都活不过 30 秒：大概率未加入模块作用域，继续拉只会崩溃循环） */
private val keepAliveDisabled = ConcurrentHashMap.newKeySet<Int>()
/** [INSTR-TEMP] 保活探针去重：上次打印的秒 */
private var lastKaProbeSec = 0L

/** [INSTR-TEMP] 注入节奏探针（InjectCadence 排查用）：统计窗口内实际注入次数/静止档占比，60 秒打印一条 */
private var cadenceProbeLastSec = 0L
private var cadenceProbeInjects = 0
private var cadenceProbeStationaryTicks = 0
private var cadenceProbeTotalTicks = 0

private var systemContextRef: android.content.Context? = null

private fun keepAliveSystemContext(): android.content.Context? {
    systemContextRef?.let { return it }
    // 复用 SystemHookUtils.getSystemContext()：这条反射链在其它 hook（WifiService/AppOps 等）
    // 已真机验证可用。此前自写的 getDeclaredMethod("currentActivityThread") 版本在该方法
    // 非 public 的 ROM 上 invoke 抛 IllegalAccessException 被 runCatching 吞掉 → 恒 null，
    // 保活整条链路因此从未执行（12:58 探针实锤 systemContext=null）
    return SystemHookUtils.getSystemContext().also { systemContextRef = it }
}

/**
 * 模拟进行中时保证白名单目标的进程持有前台服务：
 * 1) 目标存活且尚未启动过 → system_context.startForegroundService 提升一次；
 * 2) 目标进程死了（监听器全空）→ 每 10 秒重试启动，把进程无 UI 冷启动拉活，
 *    Hook 端的 onCreate 提升 hook 会立刻把它挂上 FGS；
 * 3) 会话停止 → 清空标记（configWorker 的 teardown 负责停服务）。
 *
 * 熔断：目标 App 未加入 LSPosed 作用域时，提升 hook 不存在，startForegroundService 的
 * "5 秒内必须调 startForeground"义务无人履行，进程会被系统崩溃回收并陷入拉活循环。
 * 拉活后 30 秒内进程再次消失累计 2 次即对本会话停用该目标的保活。
 */
private fun LocationHooker.tryTargetProcessKeepAlive(config: JSONObject) {
    val ctx = keepAliveSystemContext()
    // [INSTR-TEMP] 每个静默出口都留痕：定位保活链路断点
    if (ctx == null) {
        if (lastKaProbeSec % 10L == 0L) logLoc("[KeepAlive] probe: systemContext=null, abort")
        return
    }
    val pm = ctx.packageManager
    val targets = config.optJSONArray("system_hook_packages")
    if (targets == null) {
        if (lastKaProbeSec % 10L == 0L) logLoc("[KeepAlive] probe: system_hook_packages missing, abort")
        return
    }
    val now = System.currentTimeMillis()

    for (i in 0 until targets.length()) {
        val pkg = targets.optString(i, null) ?: continue
        if (pkg == APP_PACKAGE_NAME || pkg.isBlank()) continue
        val uid = runCatching { pm.getPackageUid(pkg, 0) }.getOrNull()
        if (uid == null) {
            if (lastKaProbeSec % 10L == 0L) logLoc("[KeepAlive] probe: getPackageUid($pkg)=null, skip")
            continue
        }
        if (uid <= 1000) {
            if (lastKaProbeSec % 10L == 0L) logLoc("[KeepAlive] probe: uid($pkg)=$uid <= 1000, skip")
            continue
        }
        if (keepAliveDisabled.contains(uid)) {
            if (lastKaProbeSec % 10L == 0L) logLoc("[KeepAlive] probe: $pkg disabled(circuit-broken), skip")
            continue
        }

        // 进程存活判定：还有该包的活跃监听器，或上次已知 pid 的 /proc 条目还在
        val hasListeners = activeListenerBinders.values.any {
            it.packageName.substringBefore(":") == pkg || it.uid == uid
        }
        val lastPid = keepAliveLastPid[uid] ?: -1
        val procAlive = hasListeners ||
            (lastPid > 0 && runCatching { java.io.File("/proc/$lastPid").exists() }.getOrDefault(false))
        if (procAlive) {
            // 仅在拿到有效 pid（>0）时更新：监听器注册时 pid 提取可能失败（-1），
            // 不能把上次已知的存活 pid 覆盖丢掉——否则 /proc 存活判定退化成永远失败
            val livePid = activeListenerBinders.values.firstOrNull { it.uid == uid }?.pid ?: -1
            if (livePid > 0) keepAliveLastPid[uid] = livePid
            keepAlivePullAt.remove(uid)
            keepAliveStrikes.remove(uid)
        } else {
            // 上次拉活后仍无存活证据：只有距拉活 ≥30 秒还见不到进程才记一次 strike。
            // 冷启动拉活后 App 初始化 + 注册监听器需要几秒，此期间"无证据"是正常的——
            // 此前 0.4 秒后就记 strike，两次拉活（间隔 10 秒）内就能累计 2 次误熔断，
            // 而此时进程其实已经活着（带 FGS），熔断纯属误伤
            val pullAt = keepAlivePullAt[uid]
            if (pullAt != null && now - pullAt >= 30_000L) {
                keepAlivePullAt.remove(uid)
                val strikes = (keepAliveStrikes[uid] ?: 0) + 1
                keepAliveStrikes[uid] = strikes
                if (strikes >= 2) {
                    keepAliveDisabled.add(uid)
                    logLoc("[KeepAlive] $pkg unreachable twice within 30s windows after pull — " +
                        "likely not in LSPosed scope; keep-alive disabled for it this session")
                    continue
                }
            }
        }

        // 存活：会话内只提升一次；已死：重复拉活（必须放行——否则"拉活→死→永不重拉"，
        // strike 永远到不了熔断阈值）。两条路径共用 10 秒退避，启动失败（pickService 缺
        // 候选 / startForegroundService 被拒）不会每个 400ms 心跳节拍都重试
        if (procAlive && keepAliveStarted.contains(uid)) continue
        val last = keepAliveAttempts[uid] ?: 0L
        if (now - last < 10_000L) continue
        keepAliveAttempts[uid] = now

        val cn = TargetProcessKeepAlive.pickService(pm, pkg, preferNonLocation = true)
        if (cn == null) {
            // pickService=null：所有候选都是 location 类型 FGS（如 APSService/RunLocationService）。
            // 从后台拉起 location FGS 后 startForeground 必被 while-in-use 校验拒绝（ColorOS 16
            // 真机实锤：9 次 failed + 5 秒义务超时 → RemoteServiceException 崩掉目标 → 系统重启
            // ServiceRecord → 崩溃循环），一票否决不再自启。
            if (lastKaProbeSec % 10L == 0L) logLoc("[KeepAlive] probe: pickService($pkg)=null (no non-location candidate), skip")
            continue
        }
        val intent = android.content.Intent().setComponent(cn)
            // App 侧 TargetProcessKeepAlive 靠这个 action 区分"保活拉起"与"目标自身启动"，
            // 前者提升失败要 stopSelf 清 5 秒义务，后者绝不能替目标停服务
            .setAction(TargetProcessKeepAlive.ACTION_KEEPALIVE_START)
        // 跨进程义务登记（B41-X2）：启动【前】把"这次拉起是我们的"写进目标数据目录的
        // 义务标记文件（组件名 -> 时间戳，TTL 与 PENDING_OUR_START_TTL_MS 一致）。system_server
        // 与目标进程不共享内存（pendingOurStarts 写不进目标），而 Service.onCreate 没有
        // Intent 参数、无法凭 hook 参数判 action——不登记的话，路径 C 拉起的新实例在
        // onCreate 阶段既不认领也不止损，义务处理被推迟到 onStartCommand 分流，真机上
        // "等分流的窗口里义务已超时"的 RemoteServiceException 就发生在这条过晚路径上。
        // fail-closed：任何候选目录都写不进标记时不发起这次启动——宁可这次拉活失败
        // （10 秒后重试），也绝不让 5 秒义务带着无人认领的风险进入目标进程
        val dataDirCandidates = linkedSetOf<String>().apply {
            runCatching {
                pm.getServiceInfo(cn, 0).applicationInfo?.dataDir?.takeIf { it.isNotBlank() }
            }.getOrNull()?.let { add(it) }
            runCatching {
                add(android.os.Environment.getDataDirectory().absolutePath + "/data/" + pkg)
            }
            add("/data/user/0/$pkg")   // CE 目录标准路径（按首用户命名，兼容迁移场景）
            add("/data/user_de/0/$pkg") // device-protected 目录：CE 还没解锁时也能写/读
            add("/data/data/$pkg")     // 传统符号链接路径兜底
        }
        val registered = dataDirCandidates.any { dir ->
            TargetProcessKeepAlive.registerPendingOurStartMarker(dir, pkg, cn.className)
        }
        if (!registered) {
            logLoc("[KeepAlive] system start aborted for $pkg (${cn.className}): pending-our-start marker unwritable in all of $dataDirCandidates")
            continue
        }
        val ok = runCatching { ctx.startForegroundService(intent) }.isSuccess
        if (ok) {
            // 启动成功才标记"已提升"：此前在 pickService 之前就标记，候选缺失时
            // 本会话永远不会再尝试
            keepAliveStarted.add(uid)
            if (!procAlive) keepAlivePullAt[uid] = now
        } else {
            // startForegroundService 被拒时义务从未置位，标记不会被消费——顺手清掉，
            // 不让残留标记把 10 秒后目标自己起同名服务的新实例误认领成"我们的"
            for (dir in dataDirCandidates) {
                runCatching {
                    java.io.File(dir, TargetProcessKeepAlive.pendingMarkerFileName(pkg, cn.className)).delete()
                }
            }
            // 静默出口必须留痕：每次心跳都会走到这里的静默分支，不打印的话链路断点无迹可循
            logLoc("[KeepAlive] system start FGS for $pkg (${cn.className}): failed")
        }
        if (ok) {
            logLoc("[KeepAlive] system start FGS for $pkg (${cn.className}): ok")
        }
    }
}

/** 语义化封装：等待本轮投递全部完成（任一完成即放行），超过 timeoutMs 直接放行下一 tick。
 *  卡住的投递任务留在池里自生自灭（受 2 秒帧龄上限约束），不取消、不堆积。 */
private fun java.util.concurrent.CountDownLatch.awaitOrTimeout(timeoutMs: Long) {
    await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
}

/** 向 IGnssStatusListener 代理对象主动反射调用 onSvStatusChanged，支持 Android 11+ (GnssStatus) 与 Android 7~10 */
private fun LocationHooker.dispatchGnssStatus(listener: Any, gnssStatus: Any?, classLoader: ClassLoader) {
    val clazz = listener.javaClass

    // 确保 GNSS 引擎启动状态已告知客户端
    try {
        clazz.methods.firstOrNull { it.name == "onGnssStarted" && it.parameterCount == 0 }?.invoke(listener)
    } catch (_: Throwable) {}
    try {
        clazz.methods.firstOrNull { it.name == "onFirstFix" && it.parameterCount == 1 }?.invoke(listener, 1000)
    } catch (_: Throwable) {}

    val svMethod = clazz.methods.firstOrNull { it.name == "onSvStatusChanged" }
    if (svMethod != null) {
        try {
            if (svMethod.parameterCount == 1) {
                // Android 11+ 标准：GnssStatus 对象 (Parcelable 跨进程分发)
                val statusObj = gnssStatus ?: run {
                    // 心跳传入的主对象构造失败时的兜底：按当前配置口径重建，而不是固定 20 颗——
                    // 否则 satellite_count 配 10 时兜底路径派发 20 颗，与 Location extras 矛盾
                    val cfg = readConfig()
                    GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                        classLoader,
                        (cfg?.optInt("satellite_count", 20) ?: 20).coerceIn(4, 32),
                        cfg?.optBoolean("enable_jitter", true) ?: true,
                        null
                    )
                }
                if (statusObj != null) {
                    svMethod.invoke(listener, statusObj)
                }
            } else if (svMethod.parameterCount == 6 || svMethod.parameterCount == 7) {
                // Android 7~10：6 个数组参数；Android 11 的旧接口多一个 basebandCn0 数组
                val cfg = readConfig()
                val sv = GnssFastMockEngine.buildLegacySvArrays(
                    (cfg?.optInt("satellite_count", 20) ?: 20).coerceIn(4, 32),
                    cfg?.optBoolean("enable_jitter", true) ?: true
                )
                if (svMethod.parameterCount == 6) {
                    svMethod.invoke(listener, sv.count, sv.svidWithFlags, sv.cn0DbHz, sv.elevations, sv.azimuths, sv.carrierFrequencies)
                } else {
                    svMethod.invoke(listener, sv.count, sv.svidWithFlags, sv.cn0DbHz, sv.elevations, sv.azimuths, sv.carrierFrequencies, sv.basebandCn0DbHz)
                }
            }
        } catch (e: Throwable) {
            logLoc("[SysLoc] dispatch onSvStatusChanged error: $e")
        }
    }
}

/** 向 IGnssNmeaListener 反射分发 NMEA 语句 */
private fun dispatchNmea(listener: Any, timestamp: Long, sentence: String) {
    val clazz = listener.javaClass
    val method = clazz.methods.firstOrNull { it.name == "onNmeaReceived" }
        ?: clazz.methods.firstOrNull { it.name == "onNmeaMessage" }
    if (method != null) {
        try {
            if (method.parameterTypes.size == 2) {
                if (method.parameterTypes[0] == Long::class.javaPrimitiveType || method.parameterTypes[0] == Long::class.java) {
                    method.invoke(listener, timestamp, sentence)
                } else {
                    method.invoke(listener, sentence, timestamp)
                }
            } else if (method.parameterTypes.size == 1 && method.parameterTypes[0] == String::class.java) {
                method.invoke(listener, sentence)
            }
        } catch (_: Throwable) {}
    }
}

/** 动态构造符合当前运动轨迹与坐标的标准 NMEA-0183 报文序列 */
private fun LocationHooker.buildMockNmeaSentences(
    motion: SpoofedMotion,
    altitude: Double,
    accuracy: Float,
    config: JSONObject
): List<String> {
    val sentences = mutableListOf<String>()
    val now = System.currentTimeMillis()
    val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
    calendar.timeInMillis = now
    val timeUtc = String.format(
        java.util.Locale.US,
        "%02d%02d%02d.00",
        calendar.get(java.util.Calendar.HOUR_OF_DAY),
        calendar.get(java.util.Calendar.MINUTE),
        calendar.get(java.util.Calendar.SECOND)
    )
    val dateUtc = String.format(
        java.util.Locale.US,
        "%02d%02d%02d",
        calendar.get(java.util.Calendar.DAY_OF_MONTH),
        calendar.get(java.util.Calendar.MONTH) + 1,
        calendar.get(java.util.Calendar.YEAR) % 100
    )

    val lat = motion.lat
    val lng = motion.lng
    val absLat = kotlin.math.abs(lat)
    val latDeg = absLat.toInt()
    val latMin = (absLat - latDeg) * 60.0
    val latStr = String.format(java.util.Locale.US, "%02d%07.4f", latDeg, latMin)
    val latHem = if (lat >= 0) "N" else "S"

    val absLng = kotlin.math.abs(lng)
    val lngDeg = absLng.toInt()
    val lngMin = (absLng - lngDeg) * 60.0
    val lngStr = String.format(java.util.Locale.US, "%03d%07.4f", lngDeg, lngMin)
    val lngHem = if (lng >= 0) "E" else "W"

    val speedKnots = (motion.speed * 1.943844).coerceAtLeast(0.0)
    val speedStr = String.format(java.util.Locale.US, "%.2f", speedKnots)
    val bearingStr = String.format(java.util.Locale.US, "%.1f", motion.bearing)
    val altStr = String.format(java.util.Locale.US, "%.1f", altitude)
    val satCount = config.optInt("satellite_count", 20).coerceIn(4, 32)

    // $GPRMC
    val rmc = "GPRMC,$timeUtc,A,$latStr,$latHem,$lngStr,$lngHem,$speedStr,$bearingStr,$dateUtc,,,A"
    sentences.add("$$rmc*${calculateNmeaChecksum(rmc)}")

    // $GPGGA
    val gga = "GPGGA,$timeUtc,$latStr,$latHem,$lngStr,$lngHem,1,$satCount,0.8,$altStr,M,0.0,M,,"
    sentences.add("$$gga*${calculateNmeaChecksum(gga)}")

    // $GPGSA/$GBGSA/$GLGSA/$GAGSA / $GPGSV / $GBGSV / $GLGSV / $GAGSV：
    // 与 GGA 的 satellite_count 同源（此前 GSA 固定列 12 颗、GSV 固定 10+6，口径互相矛盾）。
    // GSA 按星座拆句、全部句 PRN 总数 == satellite_count（B39-F2/B47-X1），与 GGA 第 8 字段、
    // GnssStatus usedInFix 对齐。enable_jitter 与 GnssStatus/GpsSatellite 通道同口径（B38-F2）
    sentences.addAll(NmeaRewrite.gsaSentences(satCount))
    sentences.addAll(NmeaRewrite.gsvSentences(satCount, now / 1000L, config.optBoolean("enable_jitter", true)))

    return sentences
}

/** 向 ILocationListener 代理对象主动反射调用 onLocationChanged */
private fun dispatchFakeLocationToListener(listener: Any, fakeLoc: Any) {
    val clazz = listener.javaClass
    val methods = clazz.methods

    // 优先尝试 onLocationChanged(Location)
    val singleLocMethod = methods.firstOrNull {
        it.name == "onLocationChanged" && it.parameterTypes.size == 1 &&
                LocationHooker.hasTypeByName(it.parameterTypes[0], "android.location.Location")
    }
    if (singleLocMethod != null) {
        singleLocMethod.invoke(listener, fakeLoc)
        return
    }

    // Android 12+ 批量位置接口: onLocationChanged(List<Location>, IRemoteCallback)
    val batchMethod = methods.firstOrNull {
        it.name == "onLocationChanged" && it.parameterTypes.isNotEmpty() &&
                List::class.java.isAssignableFrom(it.parameterTypes[0])
    }
    if (batchMethod != null) {
        val args = arrayOfNulls<Any>(batchMethod.parameterTypes.size)
        args[0] = listOf(fakeLoc)
        if (args.size > 1) {
            args[1] = createDummyRemoteCallback()
        }
        try {
            batchMethod.invoke(listener, *args)
        } catch (_: Throwable) {
            if (args.size > 1) {
                args[1] = null
                try { batchMethod.invoke(listener, *args) } catch (_: Throwable) {}
            }
        }
    }
}

private fun createDummyRemoteCallback(): Any {
    return object : android.os.Binder(), android.os.IInterface {
        override fun asBinder(): android.os.IBinder = this
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            reply?.writeNoException()
            return true
        }
    }
}

private fun createDummyCancellationSignal(): Any {
    return object : android.os.Binder(), android.os.IInterface {
        override fun asBinder(): android.os.IBinder = this
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            reply?.writeNoException()
            return true
        }
    }
}

internal fun LocationHooker.hookSystemLocationService(classLoader: ClassLoader) {
    val serviceClazz = SystemClassLocator.locate(SystemComponent.LOCATION_MANAGER_SERVICE, classLoader)

    if (serviceClazz == null) {
        logLoc("[SysHook] LocationManagerService not found, skip system-level location hook")
        return
    }
    logLoc("[SysHook] hookSystemLocationService invoked on ${serviceClazz.name}")
    if (hookedCallbackClasses.putIfAbsent(serviceClazz, true) != null) {
        return
    }

    startSystemLocationHeartbeat(classLoader)

    // =========================================================================
    // 1. getLastLocation：同步返回，命中目标应用直接替换为伪造 Location。
    //    提取成局部函数：EMUI/MagicOS 的 HwLocationManagerService 覆盖点（§1b）需要
    //    在第二个类上挂同一套替换逻辑。
    // =========================================================================
    fun hookGetLastLocationOn(target: Class<*>) {
        try {
            XposedHelpers.hookAllMethods(target, "getLastLocation") { chain, _ ->
                locationManagerServiceInstance = chain.thisObject
                val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                val overrideUid = SystemHookUtils.extractCallerUid(chain.args)

                // GMS 双源软改写：豁免保留、但缓存读取换成伪造副本，消除与伪造 GPS 的同刻矛盾
                if (gmsDualSourceActive(config) && isGmsCallerArgs(explicitPkg, overrideUid, chain.args)) {
                    val gmsMotion = getCurrentSpoofedMotion("WGS-84")
                    if (gmsMotion != null) {
                        val gmsProvider = SystemHookUtils.extractProvider(chain.args)
                        val gmsLoc = SystemHookUtils.buildFakeLocation(
                            classLoader,
                            gmsProvider,
                            gmsMotion,
                            RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                            getJitteredAccuracy()
                        )
                        if (gmsLoc != null) {
                            logGmsSoft("gll:$gmsProvider", "[SysLoc] GMS dual-source: getLastLocation($gmsProvider) spoofed")
                            return@hookAllMethods gmsLoc
                        }
                    }
                }

                val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)

                if (!isTarget) {
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }

                val motion = getCurrentSpoofedMotion("WGS-84", explicitPkg)
                    ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())

                val provider = SystemHookUtils.extractProvider(chain.args)

                val fakeLoc = SystemHookUtils.buildFakeLocation(
                    classLoader,
                    provider,
                    motion,
                    RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                    getJitteredAccuracy()
                )

                if (fakeLoc != null) {
                    logLoc(
                        "[SysHook] Injected fake location for ${explicitPkg ?: "caller"} (getLastLocation): lat=${motion.lat}, lng=${motion.lng}, provider=$provider"
                    )
                    return@hookAllMethods fakeLoc
                }

                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysHook] ${target.simpleName}.getLastLocation hooked")
        } catch (e: Throwable) {
            logLoc("[SysHook] hook getLastLocation failed on ${target.name}: $e")
        }
    }
    hookGetLastLocationOn(serviceClazz)

    // =========================================================================
    // 1b. 华为 EMUI / MagicOS 的 HwLocationManagerService 附加投放点（失效版本抢救移植）：
    //     EMUI 把 getLastLocation 覆盖进 system_server 的自有子类，只 hook AOSP 基类会漏掉
    //     子类 override 的调用（anydoor 在华为 EMUI 9 / Android 9 真机上以"基类+子类双目标"
    //     hook getLastLocation 实测通过）。候选仅由 MagicOsVendor 提供，非华为机型 locate
    //     不到、静默跳过，不产生日志噪音。
    // =========================================================================
    if (VendorRegistry.active.family == RomFamily.MAGICOS_EMUI) {
        val hwOverrideClazz = SystemClassLocator.locate(SystemComponent.HW_LOCATION_MANAGER_OVERRIDE, classLoader)
        if (hwOverrideClazz != null && hwOverrideClazz != serviceClazz) {
            logLoc("[SysHook] HwLocationManagerService override found: ${hwOverrideClazz.name}")
            hookGetLastLocationOn(hwOverrideClazz)
        }
    }

    // =========================================================================
    // 2. registerLocationListener (Android 12+), requestLocationUpdates & registerLocationPendingIntent
    // =========================================================================
    val listenerRegisterMethodNames = arrayOf("registerLocationListener", "requestLocationUpdates", "registerLocationPendingIntent")
    for (methodName in listenerRegisterMethodNames) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, methodName) { chain, _ ->
                locationManagerServiceInstance = chain.thisObject
                try {
                    val config = readConfig()
                    if (config != null) {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        var isTarget = SystemHookUtils.isCaptureCandidate(chain.thisObject, explicitPkg, config, overrideUid)

                        // GMS 双源：登记其监听供改写点识别（仅登记，不推送、不判目标）
                        if (!isTarget && gmsDualSourceActive(config) &&
                            isGmsCallerArgs(explicitPkg, overrideUid, chain.args)
                        ) {
                            isTarget = true
                            logGmsSoft("reg", "[SysLoc] GMS dual-source: listener registration captured (will be rewritten per-subscriber)")
                        }

                        if (isTarget) {
                            val listener = chain.args.firstOrNull { arg ->
                                arg != null && LocationHooker.hasTypeByName(
                                    arg.javaClass,
                                    "android.location.ILocationListener"
                                )
                            }
                            val provider = SystemHookUtils.extractProvider(chain.args)
                            if (listener != null) {
                                val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                                val pkgName = explicitPkg ?: "unknown"
                                if (binder != null) {
                                    activeListenerBinders[binder] = ListenerRegistrationInfo(
                                        listener = listener,
                                        packageName = pkgName,
                                        provider = provider,
                                        uid = overrideUid ?: android.os.Binder.getCallingUid(),
                                        pid = extractCallerPid(chain.args)
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) {
                                            activeListenerBinders.remove(binder)
                                            logLoc("[SysHook] Listener died and removed for $pkgName")
                                        }
                                    } catch (_: Throwable) {}
                                }
                                spoofedListenerInstances.add(listener)
                                ensureCallbackHooked(listener, "onLocationChanged")

                                logLoc("[SysHook] Registered target location listener for ${explicitPkg ?: "caller"} (total active: ${activeListenerBinders.size})"
                                )

                                // ★ 核心修复: 注册瞬间立即主动同步派发首帧伪造位置，实现 0ms 瞬间定位，
                                // 彻底消除等待 1 秒心跳导致的定位重试与真实位置闪现
                                val motion = getCurrentSpoofedMotion("WGS-84", explicitPkg)
                                if (motion != null) {
                                    val fakeLoc = SystemHookUtils.buildFakeLocation(
                                        classLoader,
                                        provider,
                                        motion,
                                        RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                        getJitteredAccuracy()
                                    )
                                    if (fakeLoc != null) {
                                        try {
                                            dispatchFakeLocationToListener(listener, fakeLoc)
                                            logLoc("[SysHook] Proactively dispatched instant fake location to listener for ${explicitPkg ?: "caller"} (provider=$provider)"
                                            )
                                        } catch (t: Throwable) {
                                            logLoc("[SysHook] instant proactive dispatch failed: $t")
                                        }
                                    }
                                }
                            }

                            val pendingIntent = chain.args.firstOrNull { it is android.app.PendingIntent } as? android.app.PendingIntent
                            if (pendingIntent != null) {
                                val pkgName = explicitPkg ?: pendingIntent.creatorPackage ?: "unknown"
                                activePendingIntents[pendingIntent] = pkgName
                                logLoc("[SysHook] Registered target location PendingIntent for $pkgName (total active: ${activePendingIntents.size})")
                            }
                        }
                    }
                } catch (e: Throwable) {
                    logLoc("[SysHook] $methodName pre-hook error: $e")
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysHook] LocationManagerService.$methodName hooked")
        } catch (e: Throwable) {
            logLoc("[SysHook] hook $methodName failed: $e")
        }
    }

    // =========================================================================
    // 3. unregisterLocationListener (Android 12+) & removeUpdates (Android 8-11)
    // =========================================================================
    val unregisterMethodNames = arrayOf("unregisterLocationListener", "removeUpdates")
    for (methodName in unregisterMethodNames) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, methodName) { chain, _ ->
                try {
                    val listener = chain.args.firstOrNull { arg ->
                        arg != null && LocationHooker.hasTypeByName(
                            arg.javaClass,
                            "android.location.ILocationListener"
                        )
                    }
                    if (listener != null) {
                        val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                        if (binder != null) {
                            activeListenerBinders.remove(binder)
                            // B46-F1: App 主动注销时反向 unlinkToDeath，释放 DeathRecipient 强引用
                            ModuleBinderDeaths.unwatch(binder)
                        }
                        spoofedListenerInstances.remove(listener)
                    }
                    val pendingIntent = chain.args.firstOrNull { it is android.app.PendingIntent } as? android.app.PendingIntent
                    if (pendingIntent != null) {
                        activePendingIntents.remove(pendingIntent)
                    }
                } catch (_: Throwable) {}
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    // =========================================================================
    // 4. getCurrentLocation：单次定位回调拦截与主动投递
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getCurrentLocation") { chain, _ ->
            try {
                val config = readConfig()
                if (config != null) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    var isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)

                    // GMS 双源：单次定位也不放行真实 network/fused 结果，改发伪造帧
                    if (!isTarget && gmsDualSourceActive(config) &&
                        isGmsCallerArgs(explicitPkg, overrideUid, chain.args)
                    ) {
                        isTarget = true
                        logGmsSoft("gcl", "[SysLoc] GMS dual-source: getCurrentLocation spoofed (proactive fake fix)")
                    }

                    if (isTarget) {
                        val callback = chain.args.firstOrNull { arg ->
                            arg != null && LocationHooker.hasTypeByName(
                                arg.javaClass,
                                "android.location.ILocationCallback"
                            )
                        }
                        if (callback != null) {
                            val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                            val pkgName = explicitPkg ?: "caller"
                            if (binder != null) {
                                activeCallbackBinders[binder] = CallbackRegistrationInfo(
                                    callback = callback,
                                    packageName = pkgName,
                                    uid = overrideUid ?: android.os.Binder.getCallingUid()
                                )
                                try {
                                    ModuleBinderDeaths.watch(binder) {
                                        activeCallbackBinders.remove(binder)
                                        logLoc("[SysLoc] Callback binder died: $pkgName")
                                    }
                                } catch (_: Throwable) {}
                            }

                            spoofedListenerInstances.add(callback)
                            ensureCallbackHooked(callback, "onLocation")
                            logLoc("[SysLoc] Registered getCurrentLocation callback for $pkgName (active callbacks: ${activeCallbackBinders.size})"
                            )

                            // 主动推送单次定位结果，防止在室内真实 GPS 未锁定导致目标 App 持续等待超时
                            val motion = getCurrentSpoofedMotion("WGS-84", explicitPkg)
                            if (motion != null) {
                                val provider = SystemHookUtils.extractProvider(chain.args)
                                val fakeLoc = SystemHookUtils.buildFakeLocation(
                                    classLoader,
                                    provider,
                                    motion,
                                    RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                    getJitteredAccuracy()
                                )
                                if (fakeLoc != null) {
                                    val onLocationMethod = callback.javaClass.methods.firstOrNull {
                                        it.name == "onLocation" && it.parameterTypes.size == 1
                                    }
                                    if (onLocationMethod != null) {
                                        try {
                                            onLocationMethod.invoke(callback, fakeLoc)
                                            logLoc("[SysLoc] Proactively dispatched fake location to getCurrentLocation callback for $pkgName (lat=${motion.lat}, lng=${motion.lng}, provider=$provider)"
                                            )
                                            return@hookAllMethods createDummyCancellationSignal()
                                        } catch (t: Throwable) {
                                            logLoc("[SysLoc] proactive callback invoke failed: $t")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                logLoc("[SysLoc] getCurrentLocation pre-hook failed: $e")
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
        logLoc("[SysLoc] LocationManagerService.getCurrentLocation hooked")
    } catch (e: Throwable) {
        logLoc("[SysLoc] hook getCurrentLocation failed: $e")
    }


    // =========================================================================
    // 5. isProviderEnabled & isProviderEnabledForUser：对目标应用强制汇报 GPS 可用
    // =========================================================================
    val providerEnabledMethods = arrayOf("isProviderEnabled", "isProviderEnabledForUser")
    for (methodName in providerEnabledMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, methodName) { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val providerArg = SystemHookUtils.extractProvider(chain.args)
                    if (providerArg == "gps" || providerArg == "network" || providerArg == "passive" || providerArg == "fused") {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)) {
                            return@hookAllMethods true
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    // =========================================================================
    // 6. GNSS 卫星与 NMEA 拦截与注册 (registerGnssStatusCallback / registerGnssNmeaCallback)
    // =========================================================================
    val registerGnssMethods = arrayOf("registerGnssStatusCallback", "addGpsStatusListener")
    for (mName in registerGnssMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                try {
                    val config = readConfig()
                    if (config != null) {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isCaptureCandidate(chain.thisObject, explicitPkg, config, overrideUid)
                        if (isTarget) {
                            val callback = chain.args.firstOrNull { arg ->
                                arg != null && (arg is IInterface || arg is IBinder ||
                                        LocationHooker.hasTypeByName(arg.javaClass, "android.location.IGnssStatusListener") ||
                                        LocationHooker.hasTypeByName(arg.javaClass, "android.location.IGnssStatusCallback") ||
                                        LocationHooker.hasTypeByName(arg.javaClass, "android.location.IGpsStatusListener") ||
                                        arg.javaClass.name.contains("Gnss") || arg.javaClass.name.contains("Gps"))
                            }
                            if (callback != null) {
                                val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                                if (binder != null) {
                                    val pkgName = explicitPkg ?: "unknown"
                                    activeGnssStatusBinders[binder] = GnssStatusRegistrationInfo(
                                        listener = callback,
                                        packageName = pkgName,
                                        uid = overrideUid ?: android.os.Binder.getCallingUid(),
                                        pid = extractCallerPid(chain.args)
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) {
                                            activeGnssStatusBinders.remove(binder)
                                            logLoc("[SysLoc] GNSS status listener died: $pkgName")
                                        }
                                    } catch (_: Throwable) {}

                                    // 模拟进行中时立即向新注册的监听器派发一次卫星数据，避免等待心跳周期；
                                    // 没在模拟时只记下监听，等开始模拟后由心跳推送
                                    if (config.optBoolean("active", false)) {
                                        val gnssStatus = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                                            classLoader,
                                            config.optInt("satellite_count", 20).coerceIn(4, 32),
                                            config.optBoolean("enable_jitter", true),
                                            null
                                        )
                                        dispatchGnssStatus(callback, gnssStatus, classLoader)
                                    }
                                    hookGnssStatusListenerCallback(callback)

                                    logLoc("[SysLoc] Registered & dispatched target GNSS status callback for $pkgName (active: ${activeGnssStatusBinders.size})"
                                    )
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    logLoc("[SysLoc] $mName pre-hook failed: $e")
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationManagerService.$mName hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook $mName failed: $e")
        }
    }

    val unregisterGnssMethods = arrayOf("unregisterGnssStatusCallback", "removeGpsStatusListener")
    for (mName in unregisterGnssMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val callback = chain.args.firstOrNull { arg ->
                    arg != null && (arg is IInterface || arg is IBinder)
                }
                if (callback != null) {
                    val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                    if (binder != null) {
                        activeGnssStatusBinders.remove(binder)
                        // B46-F1: App 主动注销时反向 unlinkToDeath，释放 DeathRecipient 强引用
                        ModuleBinderDeaths.unwatch(binder)
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    val registerNmeaMethods = arrayOf("registerGnssNmeaCallback", "addGnssBatchingCallback", "addNmeaListener")
    for (mName in registerNmeaMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                try {
                    val config = readConfig()
                    if (config != null) {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isCaptureCandidate(chain.thisObject, explicitPkg, config, overrideUid)
                        if (isTarget) {
                            val callback = chain.args.firstOrNull { arg ->
                                arg != null && (arg is IInterface || arg is IBinder || arg.javaClass.name.contains("Nmea"))
                            }
                            if (callback != null) {
                                val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                                if (binder != null) {
                                    val pkgName = explicitPkg ?: "unknown"
                                    activeGnssNmeaBinders[binder] = GnssNmeaRegistrationInfo(
                                        listener = callback,
                                        packageName = pkgName,
                                        uid = overrideUid ?: android.os.Binder.getCallingUid(),
                                        pid = extractCallerPid(chain.args)
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) {
                                            activeGnssNmeaBinders.remove(binder)
                                            logLoc("[SysLoc] NMEA listener died: $pkgName")
                                        }
                                    } catch (_: Throwable) {}

                                    val motion = getCurrentSpoofedMotion("WGS-84", explicitPkg)
                                    if (motion != null) {
                                        val sentences = buildMockNmeaSentences(motion, RouteEngine.realisticAltitude(config, effectiveSessionNow(config)), getJitteredAccuracy(), config)
                                        val nowMs = System.currentTimeMillis()
                                        for (line in sentences) {
                                            dispatchNmea(callback, nowMs, line)
                                        }
                                    }
                                    logLoc("[SysLoc] Registered & dispatched NMEA callback for $pkgName (active: ${activeGnssNmeaBinders.size})")
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {}
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    val unregisterNmeaMethods = arrayOf("unregisterGnssNmeaCallback", "removeNmeaListener")
    for (mName in unregisterNmeaMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val callback = chain.args.firstOrNull { arg ->
                    arg != null && (arg is IInterface || arg is IBinder)
                }
                if (callback != null) {
                    val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                    if (binder != null) {
                        activeGnssNmeaBinders.remove(binder)
                        // B46-F1: App 主动注销时反向 unlinkToDeath，释放 DeathRecipient 强引用
                        ModuleBinderDeaths.unwatch(binder)
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getGnssYearOfHardware") { chain, _ ->
            val result = chain.proceed(chain.args.toTypedArray()) as? Int
            if (result == null || result < 2020) {
                return@hookAllMethods 2024
            }
            return@hookAllMethods result
        }
    } catch (_: Throwable) {}

    // 屏蔽目标应用的底层伪距与导航电文回调，防止泄露真实原始测量特征
    val suppressCallbackMethods = arrayOf("registerGnssMeasurementsCallback", "registerGnssNavigationMessageCallback")
    for (mName in suppressCallbackMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config)) {
                        val cb = chain.args.firstOrNull { arg ->
                            arg != null && arg !is String && arg !is Int
                        }
                        if (cb != null) {
                            suppressCallbackMethods(
                                cb, explicitPkg ?: "unknown", android.os.Binder.getCallingUid(),
                                "onGnssMeasurementsReceived", "onGnssNavigationMessageReceived"
                            )
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    // =========================================================================
    // 7. LocationProviderManager 底层引擎挂载 (Android 12+)
    // 直接在 providerManager 层拦截 getLastLocation 与 getCurrentLocation，
    // 全面覆盖所有原生与定制 provider ("gps", "network", "fused", "passive")
    // =========================================================================
    val providerManagerClazz = SystemClassLocator.locate(SystemComponent.LOCATION_PROVIDER_MANAGER, classLoader)
    if (providerManagerClazz != null && hookedCallbackClasses.putIfAbsent(providerManagerClazz, true) == null) {
        try {
            val getLastLocationMethods = arrayOf("getLastLocation", "getLastLocationUnsafe")
            for (mName in getLastLocationMethods) {
                XposedHelpers.hookAllMethods(providerManagerClazz, mName) { chain, _ ->
                    val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    val pkgName = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, pkgName, config, overrideUid)
                    if (!isTarget) {
                        // GMS 双源软改写：network/fused 的"最后已知位置"缓存对 GMS 也换成伪造副本
                        if (gmsDualSourceActive(config) && isGmsCallerArgs(pkgName, overrideUid, chain.args)) {
                            val gmsMotion = getCurrentSpoofedMotion("WGS-84")
                            if (gmsMotion != null) {
                                val gmsProvider = try {
                                    XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                                } catch (_: Throwable) { null } ?: "fused"
                                val gmsLoc = SystemHookUtils.buildFakeLocation(
                                    classLoader,
                                    gmsProvider,
                                    gmsMotion,
                                    RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                    getJitteredAccuracy()
                                )
                                if (gmsLoc != null) {
                                    logGmsSoft("pgll:$gmsProvider", "[SysLoc] GMS dual-source: provider getLastLocation($gmsProvider) spoofed")
                                    return@hookAllMethods gmsLoc
                                }
                            }
                        }
                        // 系统缓存的"最后已知位置"可能是心跳注入的伪造定位，非目标 App 换成最近一次真实定位
                        val real = chain.proceed(chain.args.toTypedArray())
                        if (!LocationCopies.isInjected(real)) return@hookAllMethods real
                        val provider = runCatching { XposedHelpers.getObjectField(chain.thisObject, "mName") as? String }.getOrNull()
                        return@hookAllMethods provider?.let { lastRealFixes[it] }?.let { LocationCopies.copyLocation(it) }
                    }
                    run {
                        val motion = getCurrentSpoofedMotion("WGS-84", pkgName)
                        if (motion != null) {
                            val provider = try {
                                XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                            } catch (_: Throwable) { null } ?: SystemHookUtils.extractProvider(chain.args)
                            val fakeLoc = SystemHookUtils.buildFakeLocation(
                                classLoader,
                                provider,
                                motion,
                                RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                getJitteredAccuracy()
                            )
                            if (fakeLoc != null) {
                                logLoc("[SysLoc] LocationProviderManager.$mName intercepted for $pkgName (lat=${motion.lat}, lng=${motion.lng}, provider=$provider)")
                                return@hookAllMethods fakeLoc
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
            }
            logLoc("[SysLoc] LocationProviderManager.getLastLocation hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook LocationProviderManager.getLastLocation failed: $e")
        }

        try {
            XposedHelpers.hookAllMethods(providerManagerClazz, "getCurrentLocation") { chain, _ ->
                try {
                    val config = readConfig()
                    if (config != null) {
                        val pkgName = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, pkgName, config, overrideUid)
                        if (isTarget) {
                            val callback = chain.args.firstOrNull { arg ->
                                arg != null && LocationHooker.hasTypeByName(
                                    arg.javaClass,
                                    "android.location.ILocationCallback"
                                )
                            }
                            if (callback != null) {
                                val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                                val targetPkg = pkgName ?: "caller"
                                if (binder != null) {
                                    activeCallbackBinders[binder] = CallbackRegistrationInfo(
                                        callback = callback,
                                        packageName = targetPkg,
                                        uid = overrideUid ?: android.os.Binder.getCallingUid()
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) { activeCallbackBinders.remove(binder) }
                                    } catch (_: Throwable) {}
                                }
                                spoofedListenerInstances.add(callback)
                                ensureCallbackHooked(callback, "onLocation")
                                val motion = getCurrentSpoofedMotion("WGS-84", pkgName)
                                if (motion != null) {
                                    val provider = try {
                                        XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                                    } catch (_: Throwable) { null } ?: SystemHookUtils.extractProvider(chain.args)
                                    val fakeLoc = SystemHookUtils.buildFakeLocation(
                                        classLoader,
                                        provider,
                                        motion,
                                        RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                        getJitteredAccuracy()
                                    )
                                    if (fakeLoc != null) {
                                        val onLocMethod = callback.javaClass.methods.firstOrNull {
                                            it.name == "onLocation" && it.parameterTypes.size == 1
                                        }
                                        onLocMethod?.invoke(callback, fakeLoc)
                                        logLoc("[SysLoc] LocationProviderManager.getCurrentLocation proactive dispatch for $targetPkg (lat=${motion.lat}, lng=${motion.lng}, provider=$provider)")
                                        return@hookAllMethods createDummyCancellationSignal()
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {}
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationProviderManager.getCurrentLocation hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook LocationProviderManager.getCurrentLocation failed: $e")
        }

        val registerMethodNames = arrayOf("registerLocationRequest", "registerLocationListener", "registerLocationPendingIntent")
        for (mName in registerMethodNames) {
            try {
                XposedHelpers.hookAllMethods(providerManagerClazz, mName) { chain, _ ->
                    rememberProviderManager(chain.thisObject)
                    val config = readConfig()
                    if (config != null) {
                        val pkgName = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isCaptureCandidate(chain.thisObject, pkgName, config, overrideUid)
                        if (isTarget) {
                            var listener = chain.args.firstOrNull { arg ->
                                arg != null && (LocationHooker.hasTypeByName(arg.javaClass, "android.location.ILocationListener") ||
                                        arg.javaClass.simpleName.contains("Listener"))
                            }
                            if (listener == null) {
                                for (arg in chain.args) {
                                    if (arg != null && arg.javaClass.simpleName.contains("Registration")) {
                                        try {
                                            listener = XposedHelpers.getObjectField(arg, "mListener")
                                            if (listener != null) break
                                        } catch (_: Throwable) {}
                                        try {
                                            listener = XposedHelpers.callMethod(arg, "getListener")
                                            if (listener != null) break
                                        } catch (_: Throwable) {}
                                    }
                                }
                            }
                            val providerName = try {
                                XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                            } catch (_: Throwable) { null } ?: SystemHookUtils.extractProvider(chain.args)

                            if (listener != null) {
                                val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                                if (binder != null) {
                                    activeListenerBinders[binder] = ListenerRegistrationInfo(
                                        listener = listener,
                                        packageName = pkgName ?: "target",
                                        provider = providerName,
                                        uid = overrideUid ?: android.os.Binder.getCallingUid(),
                                        pid = extractCallerPid(chain.args)
                                    )
                                    try { ModuleBinderDeaths.watch(binder) { activeListenerBinders.remove(binder) } } catch (_: Throwable) {}
                                }
                                spoofedListenerInstances.add(listener)
                                ensureCallbackHooked(listener, "onLocationChanged")

                                // 立即主动投递首帧伪造位置
                                val motion = getCurrentSpoofedMotion("WGS-84", pkgName)
                                if (motion != null) {
                                    val fakeLoc = SystemHookUtils.buildFakeLocation(
                                        classLoader,
                                        providerName,
                                        motion,
                                        RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                        getJitteredAccuracy()
                                    )
                                    if (fakeLoc != null) {
                                        try {
                                            dispatchFakeLocationToListener(listener, fakeLoc)
                                            logLoc("[SysLoc] LocationProviderManager.$mName proactive dispatch for $pkgName (lat=${motion.lat}, lng=${motion.lng}, provider=$providerName)")
                                        } catch (t: Throwable) {
                                            logLoc("[SysLoc] proactive dispatch error: $t")
                                        }
                                    }
                                }
                                logLoc("[SysLoc] LocationProviderManager.$mName captured for $pkgName (active listeners: ${activeListenerBinders.size})")
                            }

                            val pi = chain.args.firstOrNull { it is android.app.PendingIntent } as? android.app.PendingIntent
                            if (pi != null) {
                                val targetPkg = pkgName ?: pi.creatorPackage ?: "target"
                                activePendingIntents[pi] = targetPkg
                                logLoc("[SysLoc] LocationProviderManager.$mName PendingIntent captured for $targetPkg")
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                logLoc("[SysLoc] LocationProviderManager.$mName hooked")
            } catch (e: Throwable) {
                logLoc("[SysLoc] hook LocationProviderManager.$mName failed: $e")
            }
        }

        val unregisterMethods = arrayOf("unregisterLocationRequest", "unregisterLocationListener")
        for (mName in unregisterMethods) {
            try {
                XposedHelpers.hookAllMethods(providerManagerClazz, mName) { chain, _ ->
                    try {
                        for (arg in chain.args) {
                            if (arg != null) {
                                val binder = (arg as? IInterface)?.asBinder() ?: (arg as? IBinder)
                                if (binder != null) {
                                    activeListenerBinders.remove(binder)
                                    // B46-F1: App 主动注销时反向 unlinkToDeath，释放 DeathRecipient 强引用
                                    ModuleBinderDeaths.unwatch(binder)
                                }
                                spoofedListenerInstances.remove(arg)
                            }
                        }
                    } catch (_: Throwable) {}
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
            } catch (_: Throwable) {}
        }

        // Provider 上报定位（真实的，或心跳注入的）：不在这里改写——上报的对象会交给所有订阅者并存成缓存，
        // 由下面的 acceptLocationChange 按订阅者分别处理。这里只记下 provider 实例和最近一次真实定位
        try {
            XposedHelpers.hookAllMethods(providerManagerClazz, "onReportLocation") { chain, _ ->
                rememberProviderManager(chain.thisObject)
                runCatching {
                    if (!LocationCopies.containsInjected(chain.args)) {
                        val provider = XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                        val result = chain.args.firstOrNull()
                        val last = result?.let { XposedHelpers.callMethod(it, "getLastLocation") }
                        if (provider != null && last != null) lastRealFixes[provider] = LocationCopies.copyLocation(last)
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationProviderManager.onReportLocation hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook LocationProviderManager.onReportLocation failed: $e")
        }

        // 核心修复: 拦截向目标注册客户端 (Registration) 分发真实位置的关键节点 acceptLocationChange
        // 彻底解决抖音/淘宝两边跳：当 MetokNLP 或真实 GPS 产生定位推向目标 App 时，在 Registration 处直接改写为模拟坐标
        val regClasses = listOfNotNull(
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$Registration", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationRegistration", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationListenerRegistration", classLoader)
        )
        for (regClazz in regClasses) {
            if (hookedCallbackClasses.putIfAbsent(regClazz, true) != null) continue
            try {
                XposedHelpers.hookAllMethods(regClazz, "acceptLocationChange") { chain, method ->
                    val config = readConfig()
                    val injected = LocationCopies.containsInjected(chain.args)
                    if (config != null && config.optBoolean("active", false)) {
                        val identity = try {
                            XposedHelpers.getObjectField(chain.thisObject, "mIdentity")
                        } catch (_: Throwable) {
                            try { XposedHelpers.callMethod(chain.thisObject, "getIdentity") } catch (_: Throwable) { null }
                        }
                        val pkg = identity?.let {
                            try { XposedHelpers.callMethod(it, "getPackageName") as? String } catch (_: Throwable) {
                                try { XposedHelpers.getObjectField(it, "mPackageName") as? String } catch (_: Throwable) { null }
                            }
                        }
                        val uid = identity?.let {
                            try { XposedHelpers.callMethod(it, "getUid") as? Int } catch (_: Throwable) {
                                try { XposedHelpers.getIntField(it, "mUid") } catch (_: Throwable) { null }
                            }
                        }
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, pkg, config, uid)
                        // GMS 双源软改写：GMS 豁免保留，但其订阅帧（真实 network/fused）也按当前模拟改写
                        val isGmsSub = !isTarget && gmsDualSourceActive(config) && isGmsSubscriber(pkg, uid)
                        if (isGmsSub) {
                            logGmsSoft("alc", "[SysLoc] GMS dual-source: acceptLocationChange rewritten for GMS subscriber")
                        }
                        if (isTarget || isGmsSub) {
                            val motion = getCurrentSpoofedMotion("WGS-84", pkg)
                            if (motion != null) {
                                val fakeArgs = LocationCopies.fakeArgs(chain.args, motion, RouteEngine.realisticAltitude(config, effectiveSessionNow(config)), getJitteredAccuracy())
                                logLoc("[SysLoc] Registration.acceptLocationChange delivered a fake copy to $pkg (lat=${motion.lat}, lng=${motion.lng})")
                                return@hookAllMethods chain.proceed(fakeArgs)
                            }
                        }
                    }
                    // 非目标订阅者（本软件、电话 / 紧急服务、名单外的 App）不接收心跳注入的伪造定位，真实定位照常投递
                    if (injected) return@hookAllMethods skipDelivery(method) { chain.proceed(chain.args.toTypedArray()) }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                logLoc("[SysLoc] ${regClazz.name}.acceptLocationChange hooked")
            } catch (e: Throwable) {
                logLoc("[SysLoc] hook ${regClazz.name}.acceptLocationChange failed: $e")
            }
        }

        // 核心修复: 拦截向目标 Binder 派发位置的 ProviderTransport
        val transportClasses = listOfNotNull(
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationListenerTransport", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationPendingIntentTransport", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$GetCurrentLocationTransport", classLoader)
        )
        for (tClazz in transportClasses) {
            if (hookedCallbackClasses.putIfAbsent(tClazz, true) != null) continue
            try {
                XposedHelpers.hookAllMethods(tClazz, "deliverOnLocationChanged") { chain, _ ->
                    val config = readConfig()
                    var targetPkg: String? = null
                    var isTarget = false
                    if (config != null && config.optBoolean("active", false)) {
                        val listener = try { XposedHelpers.getObjectField(chain.thisObject, "mListener") } catch (_: Throwable) { null }
                        val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                        val listenerInfo = binder?.let { activeListenerBinders[it] }
                        val cb = try { XposedHelpers.getObjectField(chain.thisObject, "mCallback") } catch (_: Throwable) { null }
                        val cbBinder = (cb as? IInterface)?.asBinder() ?: (cb as? IBinder)
                        val callbackInfo = cbBinder?.let { activeCallbackBinders[it] }
                        val pi = try { XposedHelpers.getObjectField(chain.thisObject, "mPendingIntent") as? android.app.PendingIntent } catch (_: Throwable) { null }
                        val piPkg = pi?.let { activePendingIntents[it] }
                        when {
                            listenerInfo != null -> {
                                targetPkg = listenerInfo.packageName
                                isTarget = isStillTarget(listenerInfo.packageName, listenerInfo.uid, config)
                            }
                            callbackInfo != null -> {
                                targetPkg = callbackInfo.packageName
                                isTarget = isStillTarget(callbackInfo.packageName, callbackInfo.uid, config)
                            }
                            piPkg != null -> {
                                targetPkg = piPkg
                                isTarget = isStillTarget(piPkg, -1, config)
                            }
                            else -> isTarget = (listener != null && spoofedListenerInstances.contains(listener)) ||
                                (cb != null && spoofedListenerInstances.contains(cb))
                        }
                        // GMS 双源软改写：Transport 派发链对 GMS 订阅者同样替换伪造副本
                        if (!isTarget && gmsDualSourceActive(config) && isGmsTransportSubscriber(listenerInfo, callbackInfo, targetPkg, pi)) {
                            isTarget = true
                            logGmsSoft("trans", "[SysLoc] GMS dual-source: transport delivery rewritten for GMS")
                        }
                        if (isTarget) {
                            val motion = getCurrentSpoofedMotion("WGS-84", recipientPackage(targetPkg))
                            if (motion != null) {
                                val fakeArgs = LocationCopies.fakeArgs(chain.args, motion, RouteEngine.realisticAltitude(config, effectiveSessionNow(config)), getJitteredAccuracy())
                                logLoc("[SysLoc] ${tClazz.simpleName}.deliverOnLocationChanged delivered a fake copy to $targetPkg (lat=${motion.lat}, lng=${motion.lng})")
                                return@hookAllMethods chain.proceed(fakeArgs)
                            }
                        }
                    }
                    if (!isTarget && LocationCopies.containsInjected(chain.args)) {
                        // 单次定位要有回应：把注入的伪造定位换成"没有定位"；持续订阅直接跳过这一帧
                        if (tClazz.simpleName == "GetCurrentLocationTransport") {
                            val args = chain.args.map { if (LocationCopies.isInjected(it)) null else it }.toTypedArray()
                            return@hookAllMethods chain.proceed(args)
                        }
                        return@hookAllMethods null
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                logLoc("[SysLoc] ${tClazz.name}.deliverOnLocationChanged hooked")
            } catch (e: Throwable) {
                logLoc("[SysLoc] hook ${tClazz.name}.deliverOnLocationChanged failed: $e")
            }
        }
    }


    // =========================================================================
    // 8. 逆地理编码 Geocoder 拦截 (reverseGeocode / getFromLocation)
    // 防止系统 Geocoder（如小米 MetokGeocodeService / MetokNLP）返回真实住址
    // =========================================================================
    val geocodeMethods = arrayOf("reverseGeocode", "forwardGeocode", "getFromLocation")
    for (mName in geocodeMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)
                    if (isTarget) {
                        // Address 的经纬度和 Location 一样按 WGS-84
                        val motion = getCurrentSpoofedMotion("WGS-84", explicitPkg)
                        if (motion != null) {
                            try {
                                val addressClass = XposedHelpers.findClass("android.location.Address", classLoader)
                                val addressObj = XposedHelpers.newInstance(addressClass, java.util.Locale.getDefault())
                                XposedHelpers.callMethod(addressObj, "setLatitude", motion.lat)
                                XposedHelpers.callMethod(addressObj, "setLongitude", motion.lng)
                                val province = cachedProvince.ifEmpty { "北京市" }
                                val city = cachedCity.ifEmpty { "北京市" }
                                val district = cachedDistrict.ifEmpty { "东城区" }
                                val street = cachedStreet.ifEmpty { "南长街" }
                                val fullAddr = cachedAddress.ifEmpty { "$province$city$district$street" }
                                XposedHelpers.callMethod(addressObj, "setAdminArea", province)
                                XposedHelpers.callMethod(addressObj, "setLocality", city)
                                XposedHelpers.callMethod(addressObj, "setSubLocality", district)
                                XposedHelpers.callMethod(addressObj, "setThoroughfare", street)
                                XposedHelpers.callMethod(addressObj, "setAddressLine", 0, fullAddr)

                                // 1. 回调式接口 (Android 13+ IGeocodeListener)
                                val listener = chain.args.firstOrNull { arg ->
                                    arg != null && (arg is IInterface || arg is IBinder ||
                                            arg.javaClass.simpleName.contains("Listener") ||
                                            arg.javaClass.simpleName.contains("Callback"))
                                }
                                if (listener != null) {
                                    val onResultsMethod = listener.javaClass.methods.firstOrNull {
                                        it.name == "onResults" || it.name == "onGeocode" || it.name == "onLocation"
                                    }
                                    if (onResultsMethod != null) {
                                        val params = arrayOfNulls<Any>(onResultsMethod.parameterTypes.size)
                                        for (i in params.indices) {
                                            val pType = onResultsMethod.parameterTypes[i]
                                            if (List::class.java.isAssignableFrom(pType)) {
                                                params[i] = listOf(addressObj)
                                            } else if (pType == addressClass) {
                                                params[i] = addressObj
                                            }
                                        }
                                        onResultsMethod.invoke(listener, *params)
                                        logLoc("[SysLoc] Intercepted $mName (callback) for ${explicitPkg ?: "caller"}, returned: $fullAddr")
                                        return@hookAllMethods null
                                    }
                                }

                                // 2. 入参集合修改 (Android 11-12 inout List<Address>)
                                @Suppress("UNCHECKED_CAST")
                                val addrs = chain.args.firstOrNull { it is List<*> } as? MutableList<Any>
                                if (addrs != null) {
                                    addrs.clear()
                                    addrs.add(addressObj)
                                    logLoc("[SysLoc] Intercepted $mName (inout list) for ${explicitPkg ?: "caller"}, returned: $fullAddr")
                                    return@hookAllMethods null
                                }

                                logLoc("[SysLoc] Intercepted $mName for ${explicitPkg ?: "caller"}, returned: $fullAddr")
                                return@hookAllMethods listOf(addressObj)
                            } catch (e: Throwable) {
                                logLoc("[SysLoc] mock Geocoder Address failed: $e")
                            }
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationManagerService.$mName hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook $mName failed: $e")
        }
    }

    hookPendingIntentDelivery(classLoader)
}

/** 拦截 PendingIntent.send(...) 改写通过 PendingIntent 投递给目标应用的 Location 广播与服务 Intent */
private fun LocationHooker.hookPendingIntentDelivery(classLoader: ClassLoader) {
    val piClass = XposedHelpers.findClassIfExists("android.app.PendingIntent", classLoader) ?: return
    if (hookedCallbackClasses.putIfAbsent(piClass, true) != null) return

    XposedHelpers.hookAllMethods(piClass, "send") { chain, _ ->
        // 每次 PendingIntent.send 都会经过这里（整个 system_server），改写失败也必须照常发送
        try {
            rewritePendingIntentLocations(chain.thisObject, chain.args)
        } catch (t: Throwable) {
            logLoc("[SysLoc] PendingIntent location rewrite failed: $t")
        }
        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
    }
    logLoc("[SysLoc] PendingIntent.send hooked for location intent rewrite")
}

private fun LocationHooker.rewritePendingIntentLocations(thisObject: Any?, args: List<Any?>) {
    val config = readConfig()
    if (config != null && config.optBoolean("active", false)) {
        val pi = thisObject as? android.app.PendingIntent
        val trackedPkg = pi?.let { activePendingIntents[it] }
        val pkg = trackedPkg ?: pi?.creatorPackage
        // 抓到的 PendingIntent 也按当前设置重新判断；GMS 双源：其 PendingIntent 里的定位同样改写
        val isTarget = when {
            trackedPkg != null -> isStillTarget(trackedPkg, -1, config) ||
                (gmsDualSourceActive(config) && trackedPkg == GMS_PACKAGE)
            pkg != null -> SystemHookUtils.isTargetCaller(thisObject, pkg, config) ||
                (gmsDualSourceActive(config) && pkg == GMS_PACKAGE)
            else -> false
        }
        if (isTarget) {
            val motion = getCurrentSpoofedMotion("WGS-84", recipientPackage(pkg))
            if (motion != null) {
                val altitude = RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
                val accuracy = getJitteredAccuracy()
                for (arg in args) {
                    if (arg is android.content.Intent) {
                        // 按 Parcelable 取再判断类型：别的 App 也可能用 "location" 这个键放不是 Location 的东西。
                        // 放进去的是伪造副本，系统交给其他订阅者的原 Location 不动
                        for (key in arrayOf(android.location.LocationManager.KEY_LOCATION_CHANGED, "location")) {
                            @Suppress("DEPRECATION")
                            val loc = arg.getParcelableExtra<android.os.Parcelable>(key) as? android.location.Location ?: continue
                            // fail-closed：槽位被抑制（拷贝与全新构造全败）时移除该 extra 抑制本次投递，
                            // 绝不把带真实定位的 Intent 原样放行给目标（与"PendingIntent 缺 extra"的
                            // 抑制口径一致，见 LocationCopies.kt 头注释）；强转改用安全形式，
                            // 任何异常也不能逃出本循环——外层 hook 会用原 args proceed（fail-open）
                            val faked = LocationCopies.fakeArgs(listOf(loc), motion, altitude, accuracy)[0]
                            if (faked == null) {
                                arg.removeExtra(key)
                            } else {
                                arg.putExtra(key, faked as android.os.Parcelable)
                            }
                        }
                        try {
                            @Suppress("DEPRECATION")
                            val locList = arg.getParcelableArrayListExtra<android.location.Location>("locations")
                            if (!locList.isNullOrEmpty()) {
                                // putParcelableArrayListExtra 只收 java.util.ArrayList（Serializable/Parcelable），
                                // 而 fakeArgs 的 List 分支按原 List 语义重建（可能是 unmodifiableList 等
                                // 非 ArrayList 类型，B38-F10），所以这里不依赖返回的具体类型，
                                // 逐元素重建 java.util.ArrayList（元素已是伪造副本，null 槽位丢弃）
                                @Suppress("UNCHECKED_CAST")
                                val faked = LocationCopies.fakeArgs(listOf(locList), motion, altitude, accuracy)[0] as? List<android.location.Location>
                                if (!faked.isNullOrEmpty()) {
                                    arg.putParcelableArrayListExtra("locations", ArrayList(faked))
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                }
            }
        }
    }
}

/** Hook IGnssStatusListener 实例的 onSvStatusChanged 回调，注入 20+ 真实卫星矩阵 */
private fun LocationHooker.hookGnssStatusListenerCallback(listener: Any) {
    val clazz = listener.javaClass
    if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return

    try {
        // 这是所有 App 共用的回调代理类：只改写登记过、且现在仍是目标的监听，其余照常收到真实卫星
        XposedHelpers.hookAllMethods(clazz, "onSvStatusChanged") { chain, _ ->
            val config = readConfig()
            val binder = (chain.thisObject as? IInterface)?.asBinder() ?: (chain.thisObject as? IBinder)
            val info = binder?.let { activeGnssStatusBinders[it] }
            if (config != null && config.optBoolean("active", false) && info != null && isStillTarget(info.packageName, info.uid, config)) {
                val args = chain.args
                val satCount = config.optInt("satellite_count", 20).coerceIn(4, 32)
                val enableJitter = config.optBoolean("enable_jitter", true)

                if (args.size == 1) {
                    // Android 11+ 标准：GnssStatus 单参数
                    val fakeStatus = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                        clazz.classLoader ?: ClassLoader.getSystemClassLoader(),
                        satCount,
                        enableJitter,
                        args[0]
                    )
                    if (fakeStatus != null) {
                        return@hookAllMethods chain.proceed(arrayOf(fakeStatus))
                    }
                } else if (args.size >= 6) {
                    // Android 7~10：6 个数组参数 (svCount, svidWithFlags, cn0DbHz, elevations, azimuths, carrierFrequencies)；
                    // Android 11 的旧接口第 7 个是 basebandCn0，长度必须和其他数组一致
                    val sv = GnssFastMockEngine.buildLegacySvArrays(satCount, enableJitter)
                    val newArgs = args.toMutableList()
                    newArgs[0] = sv.count
                    newArgs[1] = sv.svidWithFlags
                    newArgs[2] = sv.cn0DbHz
                    newArgs[3] = sv.elevations
                    newArgs[4] = sv.azimuths
                    newArgs[5] = sv.carrierFrequencies
                    if (newArgs.size >= 7) newArgs[6] = sv.basebandCn0DbHz
                    return@hookAllMethods chain.proceed(newArgs.toTypedArray())
                }
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
    } catch (_: Throwable) {}
}

/** 吞掉真实 GNSS 测量回调 */
/** 被屏蔽原始测量 / 导航电文回调的目标监听（binder → 包名、UID） */
private val suppressedMeasurementBinders = ConcurrentHashMap<IBinder, Pair<String, Int>>()

/**
 * 吞掉目标 App 的原始 GNSS 测量与导航电文回调。Hook 的是所有 App 共用的代理类，只拦登记过、
 * 且现在仍是目标的监听；类只 Hook 一次。
 */
private fun LocationHooker.suppressCallbackMethods(callback: Any, packageName: String, uid: Int, vararg methodNames: String) {
    val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder) ?: return
    suppressedMeasurementBinders[binder] = packageName to uid
    runCatching { ModuleBinderDeaths.watch(binder) { suppressedMeasurementBinders.remove(binder) } }
    val clazz = callback.javaClass
    if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return
    for (mName in methodNames) {
        try {
            XposedHelpers.hookAllMethods(clazz, mName) { innerChain, _ ->
                val thisBinder = (innerChain.thisObject as? IInterface)?.asBinder() ?: (innerChain.thisObject as? IBinder)
                val info = thisBinder?.let { suppressedMeasurementBinders[it] }
                val config = readConfig()
                if (info != null && config != null && config.optBoolean("active", false) && isStillTarget(info.first, info.second, config)) {
                    return@hookAllMethods null
                }
                return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }
}

// =========================================================================
// 7. 系统级 GNSS 卫星派发重写（GnssStatusListenerHelper / GnssManagerService 的
//    onSvStatusChanged 扇出点）：进程级 Hook 只覆盖 scope 内 App；系统内所有
//    其他监听者 —— Oplus 卫星面板（AtomGnssStatusInfo）等 uid=1000 内部组件、
//    未勾选 App —— 的星历都从这条系统派发链出去。在这里整批重写数组，才能
//    补齐"系统面板 / 未勾选应用仍看到真实卫星"的缺口（与步频系统级兜底同因）。
// =========================================================================
private val gnssSvRewriteLogged = java.util.concurrent.atomic.AtomicBoolean(false)

internal fun LocationHooker.hookGnssSvStatusDispatch(classLoader: ClassLoader) {
    // locate() 只用于状态侦察（此前直连 findClassIfExists 导致 status 页 GNSS_STATUS_DISPATCH
    // 永远 searched=false）。实际 hook 必须遍历全部候选——locate() 命中的第一个类未必有
    // onSvStatusChanged（ColorOS 16：GnssManagerService 存在但扇出下沉在 GnssStatusProvider），
    // 不能用它收窄候选列表。
    SystemClassLocator.locate(
        SystemComponent.GNSS_STATUS_DISPATCH,
        classLoader,
        serviceNames = listOf("location", "gnss")
    )
    val candidates = VendorRegistry.classCandidates(SystemComponent.GNSS_STATUS_DISPATCH)
    var hookedMethods = 0
    for (name in candidates) {
        val clazz = XposedHelpers.findClassIfExists(name, classLoader) ?: continue
        for (m in clazz.declaredMethods) {
            if (m.name != "onSvStatusChanged") continue
            if (Modifier.isAbstract(m.modifiers) || m.isSynthetic) continue
            try {
                XposedHelpers.hookAllMethods(clazz, "onSvStatusChanged") { chain, _ ->
                    val config = readConfig()
                    if (config == null || !config.optBoolean("active", false)) {
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                    try {
                        val satCount = config.optInt("satellite_count", 20).coerceIn(4, 32)
                        val enableJitter = config.optBoolean("enable_jitter", true)
                        val sv = GnssFastMockEngine.buildLegacySvArrays(satCount, enableJitter)
                        val outArgs = chain.args.toTypedArray()
                        var floatIdx = 0
                        var intIdx = 0
                        var firstIntIdx = -1
                        val floatArrays = arrayOf(
                            sv.cn0DbHz, sv.elevations, sv.azimuths,
                            sv.carrierFrequencies, sv.basebandCn0DbHz
                        )
                        for (i in outArgs.indices) {
                            when (outArgs[i]) {
                                is IntArray -> {
                                    // 第一个 int[] 是 svidWithFlags；若有第二个 int[]
                                    //（星座类型列表），从打包值派生
                                    if (intIdx == 0) {
                                        outArgs[i] = sv.svidWithFlags
                                        firstIntIdx = i
                                    } else outArgs[i] = deriveConstellationTypes(sv.svidWithFlags)
                                    intIdx++
                                }
                                is FloatArray -> {
                                    if (floatIdx < floatArrays.size) outArgs[i] = floatArrays[floatIdx]
                                    floatIdx++
                                }
                            }
                        }
                        // legacy 七参派发形态：裸 int svCount 紧挨数组参数——同步为伪造
                        // 计数，否则监听者拿到"真实计数 + 伪造数组"的错位组合
                        if (firstIntIdx > 0 && outArgs[firstIntIdx - 1] is Int) {
                            outArgs[firstIntIdx - 1] = sv.count
                        }
                        if (!gnssSvRewriteLogged.getAndSet(true)) {
                            logLoc("[SysLoc] SvStatus dispatch rewrite active: ${clazz.simpleName}.${m.name} (${m.parameterCount} params, count=$satCount)")
                        }
                        return@hookAllMethods chain.proceed(outArgs)
                    } catch (t: Throwable) {
                        logLoc("[SysLoc] SvStatus rewrite failed: $t")
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                }
                hookedMethods++
                logLoc("[SysLoc] GnssSvStatus dispatch hooked: ${clazz.name}.${m.name} (${m.parameterCount} params)")
            } catch (t: Throwable) {
                logLoc("[SysLoc] hook onSvStatusChanged on $name failed: $t")
            }
        }
    }
    if (hookedMethods > 0) {
        logLoc("[SysLoc] hookGnssSvStatusDispatch done: hookedMethods=$hookedMethods")
    } else {
        // API 33+ ROM（ColorOS 16 / Android 16 真机验证）：GnssManagerService 存在但没有
        // onSvStatusChanged——扇出下沉到它持有的 GnssStatusProvider / GnssListenerMultiplexer
        // 实例里（services.jar 字符串证据：mGnssStatusProvider / GnssListenerMultiplexer）。
        // 从已找到的服务实例的字段里挖出这些对象，直接 hook 它们的方法。
        val dug = digAndHookSvDispatchInstances(classLoader, candidates)
        if (dug > 0) {
            logLoc("[SysLoc] hookGnssSvStatusDispatch done via instance fields: hooked=$dug")
        } else {
            logLoc("[SysLoc] hookGnssSvStatusDispatch: no onSvStatusChanged found in ${candidates.joinToString()}")
        }
    }
}

/**
 * 从候选服务类的实例字段中挖出 GNSS 状态扇出对象（GnssStatusProvider / GnssListenerMultiplexer /
 * 名字含 GnssStatus 且持有 multiplexer/listener 集合的内部对象），hook 它们的 onSvStatusChanged。
 */
private fun LocationHooker.digAndHookSvDispatchInstances(classLoader: ClassLoader, candidates: List<String>): Int {
    var hooked = 0
    val wanted = candidates.toSet()
    val instances = ArrayList<Any>()
    // 服务实例来源 1：LocalServices。GnssManagerService 的注册键不确定是候选类本身还是
    // 某个包装类，所以精确匹配候选名之外，凡类名含 gnss 的本地服务也一并挖。
    runCatching {
        val lsClass = XposedHelpers.findClassIfExists("com.android.server.LocalServices", classLoader)
        val map = lsClass?.let { XposedHelpers.getStaticObjectField(it, "sLocalServiceObjects") as? Map<*, *> }
        map?.entries?.forEach { entry ->
            val keyClass = entry.key as? Class<*>
            val svc = entry.value ?: return@forEach
            val kn = keyClass?.name ?: ""
            if (kn in wanted || kn.contains("gnss", ignoreCase = true) ||
                svc.javaClass.name in wanted || svc.javaClass.name.contains("gnss", ignoreCase = true)
            ) instances.add(svc)
        }
    }
    // 服务实例来源 2：ServiceManager 里已注册的 location/gnss 服务对象。HyperOS 4.0.5 真机
    // dump 实证 GnssManagerService superclass=Object、由 LocationManagerService 的
    // mGnssManagerService 字段持有，不在 LocalServices——dig 从这里进入也能沿字段链
    // （mGnssManagerService → mGnssStatusProvider）挖到真正的扇出对象
    runCatching {
        val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
        val cache = smClass?.let { XposedHelpers.getStaticObjectField(it, "sCache") as? Map<*, *> }
        cache?.forEach { (name, svc) ->
            if (name == "location" || name == "gnss") svc?.let { instances.add(it) }
        }
    }
    if (instances.isEmpty()) return 0

    val visited = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Any, Boolean>())
    fun dig(obj: Any?, depth: Int) {
            if (obj == null || depth > 3 || !visited.add(obj)) return
            val cl = obj.javaClass
            // 1) 对象自身有 onSvStatusChanged → hook
            try {
                val has = cl.declaredMethods.any { it.name == "onSvStatusChanged" }
                if (has && hookedCallbackClasses.putIfAbsent(cl, true) == null) {
                    XposedHelpers.hookAllMethods(cl, "onSvStatusChanged") { chain, _ ->
                        rewriteSvStatusDispatchArgs(chain, cl.simpleName)
                    }
                    // 挖出来的派发类不在候选名单里，登记到组件名下，状态页才能显示已挂载方法
                    HookStatus.linkClassToComponent(SystemComponent.GNSS_STATUS_DISPATCH, cl.name)
                    hooked++
                    logLoc("[SysLoc] SvStatus dispatch hooked (dug): ${cl.name}.onSvStatusChanged")
                }
            } catch (_: Throwable) {}
            // 2) 递归挖 GNSS 相关字段
            try {
                for (f in cl.declaredFields) {
                    val fn = f.name
                    val isGnssField = fn.contains("GnssStatus") || fn.contains("GnssListener") ||
                            fn.contains("SvStatus") || (fn.startsWith("mGnss") && !fn.contains("Native"))
                    if (!isGnssField) continue
                    f.isAccessible = true
                    val v = f.get(obj) ?: continue
                    if (v.javaClass.isPrimitive) continue
                    if (v is Collection<*>) {
                        for (e in v) dig(e, depth + 1)
                    } else if (v.javaClass.name.startsWith("com.android.server.location")) {
                        dig(v, depth + 1)
                    }
                }
            } catch (_: Throwable) {}
    }
    for (svc in instances) dig(svc, 0)
    return hooked
}

/** SvStatus 扇出参数整批重写（从 hookGnssSvStatusDispatch 的内联逻辑抽出复用） */
private fun LocationHooker.rewriteSvStatusDispatchArgs(chain: io.github.libxposed.api.XposedInterface.Chain, tag: String): Any? {
    val config = readConfig()
    if (config == null || !config.optBoolean("active", false)) {
        return chain.proceed(chain.args.toTypedArray())
    }
    return try {
        val satCount = config.optInt("satellite_count", 20).coerceIn(4, 32)
        val enableJitter = config.optBoolean("enable_jitter", true)
        val sv = GnssFastMockEngine.buildLegacySvArrays(satCount, enableJitter)
        val outArgs = chain.args.toTypedArray()
        var floatIdx = 0
        var intIdx = 0
        var firstIntIdx = -1
        val floatArrays = arrayOf(
            sv.cn0DbHz, sv.elevations, sv.azimuths,
            sv.carrierFrequencies, sv.basebandCn0DbHz
        )
        for (i in outArgs.indices) {
            when (outArgs[i]) {
                is IntArray -> {
                    if (intIdx == 0) {
                        outArgs[i] = sv.svidWithFlags
                        firstIntIdx = i
                    } else outArgs[i] = deriveConstellationTypes(sv.svidWithFlags)
                    intIdx++
                }
                is FloatArray -> {
                    if (floatIdx < floatArrays.size) outArgs[i] = floatArrays[floatIdx]
                    floatIdx++
                }
            }
        }
        if (firstIntIdx > 0 && outArgs[firstIntIdx - 1] is Int) {
            outArgs[firstIntIdx - 1] = sv.count
        }
        if (!gnssSvRewriteLogged.getAndSet(true)) {
            logLoc("[SysLoc] SvStatus dispatch rewrite active: $tag (${outArgs.size} args, count=$satCount)")
        }
        chain.proceed(outArgs)
    } catch (t: Throwable) {
        logLoc("[SysLoc] SvStatus rewrite failed: $t")
        chain.proceed(chain.args.toTypedArray())
    }
}

/** 从打包的 svidWithFlags 派生星座类型数组。打包格式见 GnssFastMockEngine.packSvidWithFlags：
 *  API 30+ 为 (svid shl 12) | (const shl 8) | flags —— 星座在 bits[11:8]，应 shr 8；
 *  legacy 为 (svid shl 8) | (const shl 4) | flags —— 星座在 bits[7:4]，应 shr 4。
 *  此前 SDK≥30 分支写成 shr 12，取到的是 svid 低位 */
private fun deriveConstellationTypes(svidWithFlags: IntArray): IntArray =
    if (android.os.Build.VERSION.SDK_INT >= 30) {
        IntArray(svidWithFlags.size) { i -> (svidWithFlags[i] shr 8) and 0xF }
    } else {
        IntArray(svidWithFlags.size) { i -> (svidWithFlags[i] shr 4) and 0xF }
    }

// =========================================================================
// 9. 系统级 NMEA 派发改写（GnssNmeaProvider / GnssListenerMultiplexer 的
//    onNmeaReceived 扇出点）：与 GNSS_STATUS_DISPATCH 同构的缺口——进程级
//    NmeaRewrite 只覆盖 scope 内 App；真实芯片输出的 NMEA（RMC/GGA 含真实坐标）
//    经系统派发链原样到达未勾选 App 与 uid=1000 内部组件。FIXES-2026-11-16
//    "卫星模拟系统级补齐"遗留项。在扇出入口按句改写为模拟口径，改写不了
//    （GSV 超出模拟星历 / 未知句型 / 内部失败）也绝不透传真实内容——扇出方法
//    返回 void 无法整句丢弃，改为清空卫星行或同类型合成句兜底。
// =========================================================================
private val gnssNmeaRewriteLogged = java.util.concurrent.atomic.AtomicBoolean(false)

internal fun LocationHooker.hookGnssNmeaDispatch(classLoader: ClassLoader) {
    // locate() 与 SvStatus 同样只用于状态侦察；实际 hook 遍历全部候选逐类挂载
    SystemClassLocator.locate(
        SystemComponent.GNSS_NMEA_DISPATCH,
        classLoader,
        serviceNames = listOf("location", "gnss")
    )
    val candidates = VendorRegistry.classCandidates(SystemComponent.GNSS_NMEA_DISPATCH)
    var hookedMethods = 0
    for (name in candidates) {
        val clazz = XposedHelpers.findClassIfExists(name, classLoader) ?: continue
        for (m in clazz.declaredMethods) {
            if (m.name != "onNmeaReceived" && m.name != "handleNmeaMessage") continue
            if (Modifier.isAbstract(m.modifiers) || m.isSynthetic) continue
            try {
                XposedHelpers.hookAllMethods(clazz, m.name) { chain, _ ->
                    rewriteNmeaDispatchChain(chain, clazz.simpleName, m.name)
                }
                hookedMethods++
                logLoc("[SysLoc] GnssNmea dispatch hooked: ${clazz.name}.${m.name} (${m.parameterCount} params)")
            } catch (t: Throwable) {
                logLoc("[SysLoc] hook ${m.name} on $name failed: $t")
            }
        }
    }
    if (hookedMethods > 0) {
        logLoc("[SysLoc] hookGnssNmeaDispatch done: hookedMethods=$hookedMethods")
    } else {
        // 候选全落空时的实例挖掘兜底（与 hookGnssSvStatusDispatch 的 else 分支同构）：
        // GNSS_NMEA_DISPATCH 候选仅 AospVendor 定义、各 OEM profile 均无定制候选，老版本/OEM
        // 把扇出挂在非候选类上时这里 hook 不到，真实 NMEA（RMC/GGA 含真实坐标）会原样发给
        // 未勾选 App——违背"改写不了也绝不透传真实内容"的设计前提
        val dug = digAndHookNmeaDispatchInstances(classLoader, candidates)
        if (dug > 0) {
            logLoc("[SysLoc] hookGnssNmeaDispatch done via instance fields: hookedMethods=$hookedMethods, dug=$dug")
        } else {
            logLoc("[SysLoc] hookGnssNmeaDispatch: no onNmeaReceived/handleNmeaMessage found in ${candidates.joinToString()}")
        }
    }
}

/**
 * NMEA 扇出 hook 体（候选类挂载与实例挖掘共用同一条重写路径）：
 * 按句改写为模拟口径，重写本身抛异常时全部 NMEA 句整句置空兜底——任何路径都不把真实
 * 报文放进系统派发链。扇出入口拿不到接收者包名上下文，rewriteSystemNmeaSentence
 * 维持默认坐标系。
 */
private fun LocationHooker.rewriteNmeaDispatchChain(
    chain: io.github.libxposed.api.XposedInterface.Chain,
    tag: String,
    methodName: String
): Any? {
    val config = readConfig()
    if (config == null || !config.optBoolean("active", false)) {
        return chain.proceed(chain.args.toTypedArray())
    }
    return try {
        val outArgs = chain.args.toTypedArray()
        var rewritten = false
        for (i in outArgs.indices) {
            val sentence = outArgs[i] as? String ?: continue
            if (!sentence.startsWith("$")) continue
            outArgs[i] = rewriteSystemNmeaSentence(sentence, config)
            rewritten = true
        }
        if (rewritten && !gnssNmeaRewriteLogged.getAndSet(true)) {
            logLoc("[SysLoc] NMEA dispatch rewrite active: $tag.$methodName (${outArgs.size} args)")
        }
        chain.proceed(outArgs)
    } catch (t: Throwable) {
        logLoc("[SysLoc] NMEA dispatch rewrite failed: $t")
        // 兜底也不能透传真实报文：全部 NMEA 句整句置空后再放行
        val blanked = chain.args.toTypedArray()
        for (i in blanked.indices) {
            val s = blanked[i] as? String ?: continue
            if (!s.startsWith("$")) continue
            blanked[i] = NmeaRewrite.blankGenericSentence(
                s.removePrefix("$").substringBefore("*").split(",")
            ) ?: ""
        }
        chain.proceed(blanked)
    }
}

/**
 * NMEA 派发候选全落空时的实例挖掘兜底（digAndHookSvDispatchInstances 的 NMEA 同构）：
 * 从 LocalServices.sLocalServiceObjects（类名含 gnss 一并挖）与 ServiceManager.sCache 的
 * location/gnss 服务实例出发，沿字段链递归（深度≤3、visited 去重）找到
 * onNmeaReceived/handleNmeaMessage 的持有者（GnssNmeaProvider / GnssListenerMultiplexer
 * 类形态）并 hook。字段过滤在 SV 的 GnssStatus/GnssListener/SvStatus/mGnss* 基础上增加
 * Nmea/Multiplexer 匹配——mGnssNmeaProvider 由既有 mGnss* 前缀规则即可命中。
 */
private fun LocationHooker.digAndHookNmeaDispatchInstances(classLoader: ClassLoader, candidates: List<String>): Int {
    var hooked = 0
    val wanted = candidates.toSet()
    val instances = ArrayList<Any>()
    // 服务实例来源 1：LocalServices（键不确定是候选类还是包装类，类名含 gnss 一并挖）
    runCatching {
        val lsClass = XposedHelpers.findClassIfExists("com.android.server.LocalServices", classLoader)
        val map = lsClass?.let { XposedHelpers.getStaticObjectField(it, "sLocalServiceObjects") as? Map<*, *> }
        map?.entries?.forEach { entry ->
            val keyClass = entry.key as? Class<*>
            val svc = entry.value ?: return@forEach
            val kn = keyClass?.name ?: ""
            if (kn in wanted || kn.contains("gnss", ignoreCase = true) ||
                svc.javaClass.name in wanted || svc.javaClass.name.contains("gnss", ignoreCase = true)
            ) instances.add(svc)
        }
    }
    // 服务实例来源 2：ServiceManager 已注册的 location/gnss 服务对象（GnssManagerService
    // 可能不在 LocalServices，而由 LocationManagerService 的 mGnssManagerService 字段持有）
    runCatching {
        val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
        val cache = smClass?.let { XposedHelpers.getStaticObjectField(it, "sCache") as? Map<*, *> }
        cache?.forEach { (name, svc) ->
            if (name == "location" || name == "gnss") svc?.let { instances.add(it) }
        }
    }
    if (instances.isEmpty()) return 0

    val visited = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Any, Boolean>())
    fun dig(obj: Any?, depth: Int) {
        if (obj == null || depth > 3 || !visited.add(obj)) return
        val cl = obj.javaClass
        // 1) 对象自身持有 NMEA 扇出方法 → hook（异常路径整句置空兜底，与候选挂载一致）
        try {
            val names = cl.declaredMethods.filter {
                (it.name == "onNmeaReceived" || it.name == "handleNmeaMessage") &&
                        !Modifier.isAbstract(it.modifiers) && !it.isSynthetic
            }.map { it.name }.distinct()
            if (names.isNotEmpty() && hookedCallbackClasses.putIfAbsent(cl, true) == null) {
                for (methodName in names) {
                    XposedHelpers.hookAllMethods(cl, methodName) { chain, _ ->
                        rewriteNmeaDispatchChain(chain, cl.simpleName, methodName)
                    }
                }
                // 挖出来的派发类不在候选名单里，登记到组件名下，状态页才能显示已挂载方法
                HookStatus.linkClassToComponent(SystemComponent.GNSS_NMEA_DISPATCH, cl.name)
                hooked++
                logLoc("[SysLoc] NMEA dispatch hooked (dug): ${cl.name}.${names.joinToString("/")}")
            }
        } catch (_: Throwable) {}
        // 2) 递归挖 GNSS/NMEA 相关字段
        try {
            for (f in cl.declaredFields) {
                val fn = f.name
                val isGnssField = fn.contains("GnssStatus") || fn.contains("GnssListener") ||
                        fn.contains("SvStatus") || fn.contains("Nmea") || fn.contains("Multiplexer") ||
                        (fn.startsWith("mGnss") && !fn.contains("Native"))
                if (!isGnssField) continue
                f.isAccessible = true
                val v = f.get(obj) ?: continue
                if (v.javaClass.isPrimitive) continue
                if (v is Collection<*>) {
                    for (e in v) dig(e, depth + 1)
                } else if (v.javaClass.name.startsWith("com.android.server.location")) {
                    dig(v, depth + 1)
                }
            }
        } catch (_: Throwable) {}
    }
    for (svc in instances) dig(svc, 0)
    return hooked
}

/**
 * 系统派发链的单句 NMEA 改写。 spoofNmeaMessage(failClosed) 覆盖 RMC/GGA/GLL/GSA/GSV；
 * 返回 null（GSV 超出模拟星历 / 未知星座 / 未识别句型如 $GNGNS / 内部失败）时依次兜底：
 * GSV 清空卫星行（保留句结构）→ 同类型合成句（与心跳 buildMockNmeaSentences 同源）→ 整句置空。
 * 任何路径都不把真实坐标 / 真实星历放进系统派发链。
 */
/**
 * [packageName]：接收者包名。拿得到接收者包名的调用点传入，改写结果与该接收者的坐标系
 * 同源（B39-X1 配套）；系统派发扇出入口没有包名上下文，维持默认即可。spoofNmeaMessage
 * 尚无 packageName 形参（NmeaSpoofing.kt 不在本批清单内，配套改动由其归属批次处理），
 * packageName 当前只影响合成句兜底路径。
 */
private fun LocationHooker.rewriteSystemNmeaSentence(
    sentence: String,
    config: JSONObject,
    packageName: String? = null
): String {
    val fields = sentence.removePrefix("$").substringBefore("*").split(",")
    val type = fields.firstOrNull() ?: ""
    val spoofed = try {
        spoofNmeaMessage(sentence, failClosed = true)
    } catch (t: Throwable) {
        logLoc("[SysLoc] system NMEA rewrite failed for $type: $t")
        null
    }
    if (spoofed != null) return spoofed
    return try {
        NmeaRewrite.blankGsvSentence(fields, config.optInt("satellite_count", 20).coerceIn(4, 32))
            ?: syntheticNmeaFallback(type, config, packageName)
            ?: NmeaRewrite.blankGenericSentence(fields)
            ?: ""
    } catch (t: Throwable) {
        logLoc("[SysLoc] system NMEA fallback failed for $type: $t")
        NmeaRewrite.blankGenericSentence(fields) ?: ""
    }
}

/** 同类型合成句兜底：从心跳的报文构造器取同句型的模拟句（RMC/GGA/GLL）。 */
private fun LocationHooker.syntheticNmeaFallback(type: String, config: JSONObject, packageName: String? = null): String? {
    val wanted = type.uppercase().takeLast(3)
    if (wanted != "RMC" && wanted != "GGA" && wanted != "GLL") return null
    val motion = getCurrentSpoofedMotion("WGS-84", packageName) ?: return null
    val sentences = buildMockNmeaSentences(
        motion,
        RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
        getJitteredAccuracy(),
        config
    )
    return sentences.firstOrNull { s ->
        s.removePrefix("$").substringBefore(",").uppercase().endsWith(wanted)
    }
}
