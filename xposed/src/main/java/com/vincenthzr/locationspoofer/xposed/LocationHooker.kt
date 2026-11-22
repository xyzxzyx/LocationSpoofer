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

package com.vincenthzr.locationspoofer.xposed

import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.utils.RouteEngine
import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.xposed.hooks.*
import com.vincenthzr.locationspoofer.xposed.hooks.network.*
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.VendorRegistry
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemProcess
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import org.json.JSONObject
import java.io.File
import android.os.ParcelFileDescriptor
import com.vincenthzr.locationspoofer.utils.FrameworkConfigChannel
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.lang.reflect.*
import java.util.concurrent.CopyOnWriteArrayList
import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME

class LocationHooker : XposedModule() {
    init {
        XposedHelpers.module = this
    }

    internal val nmeaTimers = ConcurrentHashMap<Any, java.util.Timer>()
    /** addNmeaListener 时记录 original → proxy；removeNmeaListener 据此还原才能真正注销（B39-F1） */
    internal val nmeaProxyByOriginal = ConcurrentHashMap<Any, Any>()
    internal val bleScanTimers = ConcurrentHashMap<Any, java.util.Timer>()
    internal val hookedCallbackClasses = ConcurrentHashMap<Class<*>, Boolean>()

    // 标记本进程内是否已经安装过一次环境级 Hook（WiFi/基站/连接层/蓝牙/位置/反检测等）。
    // 这些 Hook 针对的是 ConnectivityManager/TelephonyManager/WifiManager/Location 等系统共享类，
    // 同一个类在整个进程里只有一份，不需要也不能按 classloader 重复 Hook——
    // WebView/MultiDex 等场景会让 handleLoadPackage 在同一进程内被多次调用（不同的"包名"），
    // 如果重复安装，会在同一个方法上叠加两层拦截链，libxposed 在处理带基本类型参数的方法
    // (如 ConnectivityManager.getNetworkInfo(int)) 时，叠加后的拦截链会抛出
    // IllegalArgumentException: argument N has type int, got java.lang.Integer，导致目标 App 崩溃。
    @Volatile
    internal var environmentHooksInstalled = false

    @Volatile
    internal var systemHooksInstalled = false

    @Volatile
    internal var isSystemServerProcess = false

    @Volatile
    internal var isPhoneProcessInstance = false

    @Volatile
    internal var isBluetoothProcessInstance = false

    // 用于跟踪活动的 Android LocationListener，实现动态主动欺骗
    // 使用 CopyOnWriteArrayList 和强引用，防止 GC 移除监听器
    internal val capturedLocationListeners = CopyOnWriteArrayList<Any>()
    internal val capturedAMapListeners = CopyOnWriteArrayList<Any>()
    internal val capturedBaiduListeners = CopyOnWriteArrayList<Any>()
    /** 目标 App 最近一次为定位 SDK 配置的坐标类型（BaiduMapHooker 从 LocationClientOption /
     *  LocationClient.setCoorType 捕获；null=未捕获。主动推送分支据此决定 BD-09LL 角度 /
     *  BD-09MC 墨卡托量纲，不再硬编码 bd09ll，B41-F2） */
    @Volatile internal var capturedBaiduCoorType: String? = null
    internal val capturedTencentListeners = CopyOnWriteArrayList<Any>()
    internal val capturedFusedLocationCallbacks = CopyOnWriteArrayList<Any>()

    @Volatile
    internal var currentPackageName: String = ""

    @Volatile
    internal var currentClassLoader: ClassLoader? = null

    @Volatile
    internal var lastSpoofedLat = 0.0

    @Volatile
    internal var lastSpoofedLng = 0.0

    @Volatile
    internal var cachedProvince = ""

    @Volatile
    internal var cachedCity = ""

    @Volatile
    internal var cachedDistrict = ""

    @Volatile
    internal var cachedStreet = ""

    @Volatile
    internal var cachedStreetNum = ""

    @Volatile
    internal var cachedAddress = ""

    @Volatile
    internal var cachedCountry = ""

    @Volatile
    internal var cachedPoiName = ""

    @Volatile
    internal var lastGeocodedLat = -999.0

    @Volatile
    internal var lastGeocodedLng = -999.0

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        startFrameworkConfigReceiver()
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        // 目前这里没有内容
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val pkg = param.packageName
        val classLoader = param.classLoader
        handleLoadPackage(pkg, classLoader)
    }

    // LibXposed API 101/102: 系统服务专属入口
    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        android.util.Log.e(
            "LocationSpoofer",
            "[SysHook] onSystemServerStarting invoked! system_server classLoader=${param.classLoader}"
        )
        handleLoadPackage("android", param.classLoader)
    }

    // LibXposed API 102: 热重载前要关闭的额外资源（例如基站回调派发器）
    internal val hotReloadCloseables = mutableListOf<AutoCloseable>()

    @Volatile internal var retiringGeneration = false
    private val ownedReloadTimers = java.util.Collections.synchronizedSet(mutableSetOf<java.util.Timer>())

    internal fun ownReloadTimer(timer: java.util.Timer): java.util.Timer {
        synchronized(ownedReloadTimers) {
            if (retiringGeneration) timer.cancel() else ownedReloadTimers.add(timer)
        }
        return timer
    }

    internal fun releaseReloadTimer(timer: java.util.Timer) { ownedReloadTimers.remove(timer) }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        val loader = currentClassLoader ?: return false
        if (currentPackageName.isBlank()) return false
        // A new module instance receives this bootstrap-owned state. Never pass this module or
        // module-defined registration records across the classloader boundary.
        param.setSavedInstanceState(hashMapOf<String, Any>(
            "host" to HotReloadHost(currentPackageName, loader).save(),
            "callbacks" to arrayOf(
                capturedLocationListeners.toTypedArray(), capturedAMapListeners.toTypedArray(),
                capturedBaiduListeners.toTypedArray(), capturedTencentListeners.toTypedArray(),
                capturedFusedLocationCallbacks.toTypedArray(), bleScanTimers.keys.toTypedArray()
            ),
            "system_location" to saveSystemLocationReloadState(),
            "system_ble" to saveSystemBleReloadState(),
            "sensor" to SensorStepHooker.saveReloadState()
        ))
        retiringGeneration = true
        val worker = synchronized(pollingLock) {
            val previous = configWorker
            configWorker = null
            isConfigWorkerStarted = false
            previous?.interrupt()
            previous
        }
        worker?.join(2_000)
        if (worker?.isAlive == true) {
            retiringGeneration = false
            startConfigWorker()
            return false
        }
        configReceiver?.close()
        configReceiver = null
        lastConfig = null
        synchronized(ownedReloadTimers) {
            ownedReloadTimers.forEach { it.cancel() }
            ownedReloadTimers.clear()
        }
        hotReloadCloseables.asReversed().forEach { runCatching { it.close() } }
        hotReloadCloseables.clear()
        ModuleBinderDeaths.close()
        HookStatus.close()
        nmeaTimers.values.forEach { it.cancel() }
        nmeaTimers.clear()
        // original→proxy 映射按 classloader 代次记录（B39-F1）：热重载后旧 original/proxy 实例
        // 全部失效，残留条目会让 removeNmeaListener 把新代次的参数错还原成旧 proxy，
        // 且旧 proxy 永远等不到对应的 remove 而泄漏——随 nmeaTimers 一并清空
        nmeaProxyByOriginal.clear()
        // bleScanTimers 的 cancel/clear 与 dispatcher 的 remove→cancel→put 同一把 bleTimerLock
        // （B41-F9）：持锁清空，避免与 startBleTimer/startOldLeScanTimer 交错产生漏 cancel 的孤儿定时器
        clearBleTimersForReload()
        clearSystemLocationReloadState()
        clearSystemBleReloadState()
        SensorStepHooker.clearReloadState()
        capturedLocationListeners.clear()
        capturedAMapListeners.clear()
        capturedBaiduListeners.clear()
        capturedTencentListeners.clear()
        capturedFusedLocationCallbacks.clear()
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        val state = param.savedInstanceState as? Map<*, *>
        reinstallAfterHotReload(
            state = state?.get("host"),
            // First upgrade from older versions has no saved state. Recover the already-running
            // host through its Application / system service, not module-instance fields.
            resolveHost = { resolveRunningHost(param) },
            // B46-F1：swap 先于摘钩——新一代注册路径在收集窗口内重放（此时旧钩仍在位，新注册
            // 只登记不落地），随后 HookSwap.swapAll 经 replaceHook 把新拦截器原子替换到仍在注册
            // 的旧 handle 上；全程无"无人值守"窗口。swap 之后 removeOldHooks 只是幂等簿记，
            // install 只做状态恢复与非钩子初始化（handleLoadPackage 因 environmentHooksInstalled/
            // systemHooksInstalled 守卫只做 readConfig 短路，不会叠加第二层拦截链）。
            swap = { host ->
                HookSwap.beginCollect()
                try {
                    // 在新一代实例上重放注册路径：本代实例字段（environmentHooksInstalled 等）
                    // 初始为 false，会完整走一遍注册；所有注册点经 XposedHelpers 汇入 HookSwap，
                    // 静默并桥。Swap 时旧 handle 仍全部在注册（removeOldHooks 尚未执行）。
                    handleLoadPackage(host.packageName, host.classLoader)
                } finally {
                    HookSwap.swapAll(param.oldHookHandles)
                }
            },
            removeOldHooks = { super.onHotReloaded(param) },
            install = { host ->
                currentPackageName = host.packageName
                currentClassLoader = host.classLoader
                HookStatus.markHotReload()
                startFrameworkConfigReceiver()
                handleLoadPackage(host.packageName, host.classLoader)
                val callbacks = state?.get("callbacks") as? Array<*>
                val lists = listOf(capturedLocationListeners, capturedAMapListeners,
                    capturedBaiduListeners, capturedTencentListeners, capturedFusedLocationCallbacks)
                lists.forEachIndexed { index, list ->
                    (callbacks?.getOrNull(index) as? Array<*>)?.filterNotNull()?.let { list.addAll(it) }
                }
                restoreSystemLocationReloadState(state?.get("system_location"))
                restoreSystemBleReloadState(state?.get("system_ble"))
                SensorStepHooker.restoreReloadState(state?.get("sensor"))
                (callbacks?.getOrNull(5) as? Array<*>)?.filterNotNull()?.forEach { callback ->
                    if (hasTypeByName(callback.javaClass, "android.bluetooth.BluetoothAdapter\$LeScanCallback")) {
                        startOldLeScanTimer(callback, host.classLoader)
                    } else startBleTimer(callback, host.classLoader)
                }
                android.util.Log.i("LocationSpoofer", "[HotReload] Reinstalled hooks in ${param.processName}; generation=${HookStatus.generationId}")
            }
        )
    }

    private fun resolveRunningHost(param: XposedModuleInterface.HotReloadedParam): HotReloadHost? {
        val app = runCatching {
            Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                .invoke(null) as? android.app.Application
        }.getOrNull()
        if (!param.isSystemServer && app != null) return HotReloadHost(app.packageName, app.classLoader)
        if (param.isSystemServer) {
            // Hook handles belong to the framework; their declaring classes retain the real
            // system-service loader even when an older module did not save lifecycle state.
            param.oldHookHandles.forEach { handle ->
                val clazz = handle.executable.declaringClass
                if (clazz.name.startsWith("com.android.server.")) {
                    val loader = clazz.classLoader
                    if (loader != null) return HotReloadHost("android", loader)
                }
            }
            val serviceLoader = runCatching {
                val serviceManager = Class.forName("android.os.ServiceManager")
                serviceManager.getDeclaredMethod("getService", String::class.java).invoke(null, "location")
                    ?.javaClass?.classLoader
            }.getOrNull()
            val candidates = listOfNotNull(serviceLoader, Thread.currentThread().contextClassLoader,
                ClassLoader.getSystemClassLoader(), javaClass.classLoader?.parent)
            candidates.forEach { candidate ->
                val hostLoader = runCatching { candidate.loadClass("com.android.server.SystemServer").classLoader }.getOrNull()
                if (hostLoader != null) return HotReloadHost("android", hostLoader)
            }
        }
        return null
    }

    companion object {

        internal const val VERBOSE_CELL_BUILD_LOGS = false

        fun hasTypeByName(clazz: Class<*>?, typeName: String): Boolean {
            if (clazz == null) return false
            if (clazz.name == typeName) return true
            for (iface in clazz.interfaces) {
                if (hasTypeByName(iface, typeName)) return true
            }
            return hasTypeByName(clazz.superclass, typeName)
        }
    }

    fun handleLoadPackage(pkg: String, classLoader: ClassLoader) {
        val processName = try {
            File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
        } catch (e: Exception) {
            pkg
        }
        val actualHostPkg = processName.substringBefore(":")
        if (actualHostPkg.isNotBlank() && !actualHostPkg.startsWith("android") && actualHostPkg != "system_server" && actualHostPkg != "system") {
            currentPackageName = actualHostPkg
        } else if (currentPackageName.isEmpty()) {
            currentPackageName = pkg
        }
        if (currentClassLoader == null || (pkg == currentPackageName)) {
            currentClassLoader = classLoader
        }

        startConfigWorker()
        if (handleSystemProcess(pkg, processName, classLoader)) return

        if (environmentHooksInstalled) {
            // 同一进程内 handleLoadPackage 被再次触发（例如宿主 App 内嵌的 WebView 会作为独立的
            // "包" 单独回调一次），但 ConnectivityManager/TelephonyManager/WifiManager/Location
            // 这些系统类在整个进程里只有一份，不需要重复 Hook，见上面 environmentHooksInstalled 的注释。
            readConfig()
            return
        }
        environmentHooksInstalled = true

        XposedBridge.log("[LocationSpoofer] Hooking package: $pkg")
        android.util.Log.e(
            "LocationSpoofer",
            "[INJECTED] Hooking package: $pkg process=$processName"
        )
        XposedBridge.logOpenCellId("handleLoadPackage pkg=$pkg classLoader=$classLoader")

        // 反检测: 必须在其他Hook之前安装,隐藏Xposed环境
        hookAntiDetection(classLoader)

        hookLocationAPIs(classLoader, pkg)
        hookGnssStatus(classLoader)

        // 兼容 MultiDex 与二次动态 DexClassLoader (例如百度地图 classes16.dex)
        try {
            XposedHelpers.hookMethod(
                "android.app.Application",
                classLoader,
                "attachBaseContext",
                android.content.Context::class.java
            ) { chain, method ->
                val result = chain.proceed(chain.args.toTypedArray())
                val app = chain.thisObject as? android.app.Application
                val appCl = app?.classLoader
                XposedBridge.log("[LocationSpoofer] attachBaseContext fired, appClassLoader=$appCl sameAsInitial=${appCl === classLoader}")
                if (appCl != null) {
                    hookAllMapSdks(appCl)
                }
                return@hookMethod result
            }
        } catch (_: Throwable) {}

        try {
            XposedHelpers.hookMethod(
                "android.app.Application",
                classLoader,
                "onCreate"
            ) { chain, method ->
                val result = chain.proceed(chain.args.toTypedArray())
                val app = chain.thisObject as? android.app.Application
                val appCl = app?.classLoader
                XposedBridge.log("[LocationSpoofer] Application.onCreate fired, appClassLoader=$appCl sameAsInitial=${appCl === classLoader}")
                if (appCl != null) {
                    hookAllMapSdks(appCl)
                }
                return@hookMethod result
            }
        } catch (_: Throwable) {}

        // 能走到这里说明不是系统进程（系统进程已在上面的 handleSystemProcess 中提前返回）
        hookWifiEnvironment(classLoader)
        hookCellEnvironment(classLoader)
        hookConnectivityLayer(classLoader)
        hookBluetoothLE(classLoader)
        SensorStepHooker.hookSensorStepSimulation(classLoader)

        // 目标进程保活（提升侧）：hook 候选服务的 onCreate，服务一创建即被挂上 FGS。
        // 启动侧在 system_server 心跳里（tryTargetProcessKeepAlive，uid 1000 无 BG-FGS 限制，
        // 还能拉活已死进程）。只有系统级白名单里的目标才装 hook：模块加载早于配置广播到达，
        // 此时 fail-open（config == null 也装）会把提升 hook 装进所有作用域 App——非目标的
        // 高德 APSService 一旦自行创建就会被强塞前台服务和通知。配置未到时跳过，由
        // 配置 worker 首次确认目标身份后补装（installKeepAlivePromotionHooksIfTarget）。
        val cfgForKeepAlive = readConfig()
        if (cfgForKeepAlive != null &&
            isKeepAliveTarget(cfgForKeepAlive, currentPackageName)
        ) {
            runCatching { TargetProcessKeepAlive.installPromotionHooks(classLoader, currentPackageName) }
        }

        readConfig()
    }

    /** 配置到达后补装保活提升 hook：仅当会话激活且当前包在 system_hook_packages 白名单里 */
    internal fun installKeepAlivePromotionHooksIfTarget(config: JSONObject) {
        if (!config.optBoolean("active", false)) return
        val pkg = currentPackageName.substringBefore(":")
        if (pkg == APP_PACKAGE_NAME || pkg.isBlank()) return
        if (!isKeepAliveTarget(config, pkg)) return
        val cl = currentClassLoader ?: return
        runCatching { TargetProcessKeepAlive.installPromotionHooks(cl, pkg) }
    }

    private fun isKeepAliveTarget(config: JSONObject, pkg: String): Boolean {
        val arr = config.optJSONArray("system_hook_packages") ?: return false
        return (0 until arr.length()).any { arr.optString(it) == pkg }
    }

    internal fun hookAllMapSdks(cl: ClassLoader) {
        try { hookAMapSDK(cl) } catch (_: Throwable) {}
        try { hookTencentSDK(cl) } catch (_: Throwable) {}
        try { hookBaiduSDK(cl) } catch (_: Throwable) {}
        try { hookGoogleFusedLocation(cl) } catch (_: Throwable) {}
    }

    /**
     * 系统进程的处理：在 system_server / com.android.phone / com.android.bluetooth
     * 里安装系统服务级 Hook，一次性对全设备生效。
     * @return true 表示该进程已处理完毕（或应当跳过），调用方不再继续安装 App 内 Hook。
     */
    private fun handleSystemProcess(pkg: String, processName: String, classLoader: ClassLoader): Boolean {
        // 防止注入到 SystemUI 导致崩溃或无意义占用
        if (pkg == "com.android.systemui" || processName == "com.android.systemui") {
            return true
        }

        val isSystemServer =
            (processName == "system_server") || (processName == "system")
        if (!isSystemServer && (pkg == "android" || pkg == "system")) return true
        val isPhoneProcess =
            (pkg == "com.android.phone") || (processName == "com.android.phone")
        val isBluetoothProcess =
            (pkg == "com.android.bluetooth") || (processName.startsWith("com.android.bluetooth"))

        if (isSystemServer) isSystemServerProcess = true
        if (isPhoneProcess) isPhoneProcessInstance = true
        if (isBluetoothProcess) isBluetoothProcessInstance = true

        val isCoreSystemProcess = isSystemServer || isPhoneProcess || isBluetoothProcess
        if (!isCoreSystemProcess) return false

        android.util.Log.e(
            "LocationSpoofer",
            "[SysHook] Core system process detected: pkg=$pkg, process=$processName, myUid=${android.os.Process.myUid()}"
        )
        if (systemHooksInstalled) {
            readConfig()
            return true
        }
        systemHooksInstalled = true
        XposedBridge.log("[SysHook] Deploying system framework hooks in $processName...")

        // readConfig() 可重复调用，后续调用只返回内存里已缓存的 lastConfig
        val earlyCfg = readConfig()

        // Hook 运行状态报告（App 的"系统适配 → Hook 运行状态"页读取），每个系统进程各写一份
        HookStatus.begin(
            when {
                isSystemServer -> SystemProcess.SYSTEM_SERVER
                isPhoneProcess -> SystemProcess.PHONE
                else -> SystemProcess.BLUETOOTH
            }
        )
        fun deploy(name: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                XposedBridge.log("[SysHook] $name error: $t")
                HookStatus.error(name, t)
            }
        }

        // 只读侦察：把各组件候选类的方法 / 字段列表打进日志，适配新系统时才需要，由配置里的调试开关控制。
        // 三个系统进程都要覆盖——HyperOS 4.0.5 的蓝牙扫描入口适配就缺 GattService 的方法清单（11-17 实证）
        if (earlyCfg?.optBoolean("debug_dump_system_services", false) == true) {
            val dumpProcess = when {
                isSystemServer -> SystemProcess.SYSTEM_SERVER
                isPhoneProcess -> SystemProcess.PHONE
                else -> SystemProcess.BLUETOOTH
            }
            deploy("dumpSystemServiceInternals") { dumpSystemServiceInternals(classLoader, dumpProcess) }
        }

        if (isSystemServer) {
            deploy("hookSystemLocationService") { hookSystemLocationService(classLoader) }
            // 系统级 GNSS 卫星派发重写：Oplus 卫星面板等 uid=1000 内部组件与未勾选
            // App 的星历从 GnssStatusListenerHelper/GnssManagerService 扇出点整批重写
            deploy("hookSystemGnssSvStatus") { hookGnssSvStatusDispatch(classLoader) }
            // 系统级 NMEA 派发改写（FIXES 2026-11-16 遗留项）：真实 RMC/GGA/GSV 经
            // GnssNmeaProvider 扇出原样到达未勾选 App 与 uid=1000 组件，按句改写为模拟口径
            deploy("hookSystemGnssNmea") { hookGnssNmeaDispatch(classLoader) }
            // MIUI/HyperOS 模糊定位改写（失效版本抢救移植）：真实位置经 MiuiBlurLocationManager
            // 单独发给特定 App，绕开常规改写点；只在小米系 ROM 上部署，其余机型不查找
            if (VendorRegistry.active.family == RomFamily.HYPEROS_MIUI) {
                deploy("hookMiuiBlurLocation") { hookMiuiBlurLocation(classLoader) }
            }
            deploy("hookSystemWifiService") { hookSystemWifiService(classLoader) }
            deploy("hookSystemConnectivityService") { hookSystemConnectivityService(classLoader) }
            deploy("hookSystemTelephonyRegistry") { hookSystemTelephonyRegistry(classLoader) }
            deploy("hookSystemAppOpsService") { hookSystemAppOpsService(classLoader) }
        }

        if (isPhoneProcess) {
            deploy("hookSystemTelephonyService") { hookSystemTelephonyService(classLoader) }
        }

        if (isBluetoothProcess) {
            deploy("hookSystemBluetoothService") { hookSystemBluetoothService(classLoader) }
        }

        // 打印一次命中的机型/系统适配器画像，便于排查
        VendorRegistry.logSelectionOnce()

        val cfg = readConfig()
        android.util.Log.e(
            "LocationSpoofer",
            "[SysHook] System framework hooks deployed in $processName. Config active=${cfg?.optBoolean("active")}, globalMode=${cfg?.optBoolean("system_hook_global_mode")}, targetPkgs=${cfg?.optJSONArray("system_hook_packages")?.length() ?: 0}"
        )
        return true
    }

    /**
     * 只读侦察，不装任何会改变行为的 Hook：探索"直接改 system_server 内部服务实现，
     * 一次性对全设备生效"这个方向时，第一步必须先摸清楚这台设备/这个安卓版本实际的
     * 内部类结构长什么样——LocationManagerService/WifiServiceImpl 这些类不是公开 API，
     * 字段和方法名在不同安卓版本、不同 OEM 定制 ROM 之间差异很大，且没有公开文档，
     * 瞎猜字段名直接上 Hook 是 system_server 崩溃、设备进重启循环最常见的原因。
     * 这里只用反射枚举候选类的方法名/字段名打进日志，不拦截、不修改任何返回值，
     * 单个类枚举失败也只是记一条日志，不会影响 system_server 本身的运行。
     */
    internal fun dumpSystemServiceInternals(classLoader: ClassLoader, dumpProcess: SystemProcess) {
        // 当前进程的各组件候选类名（含当前适配器给出的定制候选）；system_server 额外补两个
        // 只用于排查的 GNSS 内部类。phone/bluetooth 进程各自的组件也会转储——
        // HyperOS 的蓝牙扫描入口不在 AOSP 已知方法名里，靠这份清单适配
        val candidateClassNames = SystemComponent.entries
            .filter { it.process == dumpProcess }
            .flatMap { VendorRegistry.classCandidates(it) } +
            if (dumpProcess == SystemProcess.SYSTEM_SERVER) listOf(
                "com.android.server.location.gnss.GnssLocationProvider",
                "com.android.server.location.gnss.GnssManagerService",
            ) else emptyList()
        for (className in candidateClassNames) {
            try {
                val clazz = classLoader.loadClass(className)
                val methodNames = clazz.declaredMethods.map { it.name }.distinct().sorted()
                val fieldInfo = clazz.declaredFields.map { "${it.type.simpleName} ${it.name}" }.sorted()
                XposedBridge.log(
                    "[LocationSpoofer][SysDump] FOUND $className (superclass=${clazz.superclass?.name})\n" +
                        "  methods(${methodNames.size})=${methodNames.joinToString(",")}\n" +
                        "  fields(${fieldInfo.size})=${fieldInfo.joinToString(",")}"
                )
                // 蓝牙扫描入口适配需要签名形态（哪个方法带 IScannerCallback 参数），方法名清单不够用
                if (dumpProcess == SystemProcess.BLUETOOTH) {
                    val scanEntries = clazz.declaredMethods
                        .filter { m ->
                            m.parameterTypes.any { p ->
                                p.name == "android.bluetooth.le.IScannerCallback" || p.name.endsWith(".IScannerCallback")
                            }
                        }
                        .joinToString("\n    ") { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.name }})" }
                    if (scanEntries.isNotEmpty()) {
                        XposedBridge.log("[LocationSpoofer][SysDump] SCAN_ENTRIES of $className:\n    $scanEntries")
                    }
                }
            } catch (e: ClassNotFoundException) {
                XposedBridge.log("[LocationSpoofer][SysDump] not found: $className")
            } catch (e: Throwable) {
                XposedBridge.log("[LocationSpoofer][SysDump] error dumping $className: $e")
            }
        }
    }

    /**
     * ★ 反检测: 隐藏Xposed环境,防止反作弊SDK检测到Hook
     *
     * 设计原则:
     * 1. 只使用精确匹配,绝不使用宽泛的contains/startsWith,避免误杀正常类
     * 2. 不Hook ClassLoader.loadClass的宽泛模式(会导致App卡死)
     * 3. 不Hook BufferedReader.readLine(开销巨大)
     * 4. 不Hook File.exists/Runtime.exec(干扰正常功能)
     */
    internal var startTimestamp = System.currentTimeMillis()

    internal val rng = Random()

    /** Complete normalized snapshots are swapped atomically by the framework receiver. */
    @Volatile
    internal var lastConfig: JSONObject? = null

    @Volatile
    internal var lastOpenCellConfigLogKey: String? = null

    @Volatile
    private var configReceiver: FrameworkConfigReceiver? = null

    /** 远程配置单文件读取上限 16MB（B46-F1）：读取阶段即超限 → 抛 Exception 拒绝该快照 */
    internal val maxRemoteConfigBytes = 16 * 1024 * 1024

    @Volatile private var configWorker: Thread? = null
    @Volatile private var isConfigWorkerStarted = false
    private val pollingLock = Any()

    private fun startFrameworkConfigReceiver() {
        if (configReceiver != null) return
        configReceiver = FrameworkConfigReceiver(
            getPreferences = { getRemotePreferences(FrameworkConfigChannel.GROUP) },
            readFile = { name ->
                // 读取阶段即限流（B46-F1）：先把字节流截断在 16MB 以内再解码，
                // 超限/读失败都抛 Exception，Receiver 会按快照失败重试，而不是整段载入拖爆内存
                val bytes = ParcelFileDescriptor.AutoCloseInputStream(openRemoteFile(name)).use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        if (out.size() > maxRemoteConfigBytes) {
                            throw java.io.IOException("remote config '$name' exceeds 16MB limit")
                        }
                        if (n == 0) break
                    }
                    out.toByteArray()
                }
                String(bytes, Charsets.UTF_8)
            },
            onConfig = { snapshot ->
                val config = normalizeConfig(snapshot.config)
                lastConfig = config
                HookStatus.configLoaded(snapshot.source, snapshot.publishedAt)
                logOpenCellConfigLoaded(snapshot.source, config)
            },
            onError = { error ->
                XposedBridge.log("[Config] Framework receive failed: ${error.javaClass.simpleName}: ${error.message}")
            }
        ).also { it.start() }
    }

    internal fun logOpenCellConfigLoaded(source: String, config: JSONObject) {
        val cellArray = config.optJSONArray("cell_json")
        val cellCount = cellArray?.length() ?: 0
        val btArray = config.optJSONArray("bluetooth_json")
        val btCount = btArray?.length() ?: 0
        val active = config.optBoolean("active", false)
        val mockBt = config.optBoolean("mock_bluetooth", true)
        val lat = config.optDouble("lat", 0.0)
        val lng = config.optDouble("lng", 0.0)
        val isGlobal = config.optBoolean("system_hook_global_mode", false)
        val sysPkgs = config.optJSONArray("system_hook_packages")?.length() ?: 0
        val logKey = "$active|$mockBt|$lat|$lng|$cellCount|$btCount|$isGlobal|$sysPkgs"
        if (logKey != lastOpenCellConfigLogKey) {
            lastOpenCellConfigLogKey = logKey
            val msg = "[SysHook] 配置已加载[$source]: active=$active, globalMode=$isGlobal, 目标应用数=$sysPkgs, lat=$lat, lng=$lng, 蓝牙数=$btCount, 基站数=$cellCount"
            android.util.Log.i("LocationSpoofer", msg)
            XposedBridge.log(msg)
        }
    }

    internal fun normalizeConfig(config: JSONObject): JSONObject {
        if (!config.has("wifi_json")) config.put("wifi_json", org.json.JSONArray())
        // UI 使用高德地图(AMapSDK)，cameraPosition.target 返回的是 GCJ-02 坐标系。
        // 因此 config["lat"/"lng"] 已经是 GCJ-02，不需要再做 BD-09 → GCJ-02 转换。
        val gcj02Lat = config.optDouble("lat", 0.0)
        val gcj02Lng = config.optDouble("lng", 0.0)

        // 派生出 BD-09（百度定位 SDK 需要）
        val bd09 = gcj02ToBd09(gcj02Lat, gcj02Lng)
        config.put("bd09_lat", bd09.first)
        config.put("bd09_lng", bd09.second)

        // 派生出 WGS-84（标准 Android Location 对象的理论坐标系）
        val wgs84 = gcj02ToWgs84(gcj02Lat, gcj02Lng)
        config.put("wgs84_lat", wgs84.first)
        config.put("wgs84_lng", wgs84.second)

        // lat/lng 保持 GCJ-02 不变，作为默认坐标（高德、腾讯等直接使用）
        return config
    }

    /** The hook call path performs no framework calls, parsing, or file IO. */
    internal fun readConfig(): JSONObject? = lastConfig.also { SystemHookUtils.configSnapshot = it }

    /** Motion delivery and service discovery need a timer independently of config reception. */
    private fun startConfigWorker() {
        if (!isConfigWorkerStarted) {
            synchronized(pollingLock) {
                if (!isConfigWorkerStarted) {
                    isConfigWorkerStarted = true

                    // 后台定时器只读内存中的配置，不轮询配置文件
                    val worker = Thread {
                        val workerThread = Thread.currentThread()
                        // 挂载重试退避（FIXES 2026-11-16）：候选全失败机型上每秒重扫 getAllStackTraces /
                        // deepScan 会给 system_server 持续周期性加压、失败日志刷屏——挂载成功一轮即复位，
                        // 连续失败时重试间隔逐轮拉长（10s → 20s → … → 60s 封顶）；注册入口 hook 有幂等
                        // 护栏，退避只降低扫描与日志频率，不改变最终挂载结果
                        var serviceHookRetryDelayMs = 10_000L
                        val serviceHookMaxDelayMs = 60_000L
                        // 挂载重试独立节拍：motion tick 可配置（InjectCadence.motionTickMs，缺省 1000 = 旧行为），
                        // 不能再让挂载重试退避直接决定 sleep 时长——退避到 60s 会把推送周期也拖到 60s。
                        // 每次循环 sleep 最小 tick，重试只在"距上次尝试 ≥ 当前退避值"时执行，退避语义不变。
                        var lastServiceHookAttemptAt = 0L
                        while (configWorker === workerThread && !workerThread.isInterrupted) {
                            try {
                                val motionTick = readConfig()
                                    ?.let { com.vincenthzr.locationspoofer.utils.InjectCadence.motionTickMs(it) }
                                    ?: com.vincenthzr.locationspoofer.utils.InjectCadence.DEFAULT_MOTION_TICK_MS
                                Thread.sleep(motionTick)
                                val newConfig = readConfig()

                                // 若系统核心服务在初次加载时尚未初始化完成，在后台轮询线程中重试挂载，直至成功
                                // isXxxProcess 标记只在 handleSystemProcess 里被置位，普通应用进程里这三个条件恒为 false
                                // 重试节拍独立于 motion tick：距上次尝试 ≥ 当前退避值才再试，其余 tick 空转
                                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                                val serviceHooksAttempted = (
                                    (isSystemServerProcess && !isWifiServiceHooked) ||
                                        (isPhoneProcessInstance && !isTelephonyServiceHooked) ||
                                        (isBluetoothProcessInstance && !isBluetoothServiceHooked)
                                    ) && currentClassLoader != null
                                if (serviceHooksAttempted && nowElapsed - lastServiceHookAttemptAt >= serviceHookRetryDelayMs) {
                                    lastServiceHookAttemptAt = nowElapsed
                                    var allSucceeded = true
                                    if (isSystemServerProcess && !isWifiServiceHooked && currentClassLoader != null) {
                                        try {
                                            hookSystemWifiService(currentClassLoader!!)
                                            if (!isWifiServiceHooked) allSucceeded = false
                                        } catch (t: Throwable) {
                                            XposedBridge.log("[SysWifi] Poller hookSystemWifiService error: $t")
                                            allSucceeded = false
                                        }
                                    }
                                    if (isPhoneProcessInstance && !isTelephonyServiceHooked && currentClassLoader != null) {
                                        try {
                                            hookSystemTelephonyService(currentClassLoader!!)
                                            if (!isTelephonyServiceHooked) allSucceeded = false
                                        } catch (t: Throwable) {
                                            XposedBridge.log("[SysCell] Poller hookSystemTelephonyService error: $t")
                                            allSucceeded = false
                                        }
                                    }
                                    if (isBluetoothProcessInstance && !isBluetoothServiceHooked && currentClassLoader != null) {
                                        try {
                                            hookSystemBluetoothService(currentClassLoader!!)
                                            if (!isBluetoothServiceHooked) allSucceeded = false
                                        } catch (t: Throwable) {
                                            XposedBridge.log("[SysBle] Poller hookSystemBluetoothService error: $t")
                                            allSucceeded = false
                                        }
                                    }
                                    // 本轮有任何挂载点未成功 → 指数退避；全部成功 → 恢复 1 秒轮询
                                    //（模拟停止撤回、运动推送等每秒职责不因挂载退避而延迟）
                                    serviceHookRetryDelayMs = if (allSucceeded) {
                                        1_000L
                                    } else {
                                        (serviceHookRetryDelayMs * 2).coerceAtMost(serviceHookMaxDelayMs)
                                    }
                                } else {
                                    serviceHookRetryDelayMs = 1_000L
                                }

                                // 模拟停止后撤回目标进程的保活前台服务，不长期替目标 App 占用前台态
                                if (newConfig != null && !newConfig.optBoolean("active", false) && TargetProcessKeepAlive.hasPromotedService) {
                                    val app = runCatching {
                                        Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                                            .invoke(null) as? android.app.Application
                                    }.getOrNull()
                                    if (app != null) TargetProcessKeepAlive.teardown(app)
                                }

                                // 保活路径 B（App 侧补拉）：进程存活但空闲（业务没起任何服务）时，
                                // 从进程内补一个前台服务避免被 Cached 回收；已提升/门控不符时内部
                                // 自行跳过（15 秒退避 + 3 次失败熔断）。进程已死时这段代码根本
                                // 不会执行——那种场景由 system_server 侧拉活兜底。
                                // 只在主进程触发：包名不含":"即主进程（pushservice 等子进程不保活）
                                if (newConfig != null && newConfig.optBoolean("active", false) &&
                                    !currentPackageName.contains(":")) {
                                    val app = runCatching {
                                        Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                                            .invoke(null) as? android.app.Application
                                    }.getOrNull()
                                    if (app != null) {
                                        TargetProcessKeepAlive.ensureForegroundViaSelfStart(app, currentPackageName)
                                    }
                                }

                                if (newConfig != null && newConfig.optBoolean("active", false)) {
                                    val currentLat = newConfig.optDouble("lat", 0.0)
                                    val currentLng = newConfig.optDouble("lng", 0.0)
                                    lastSpoofedLat = currentLat
                                    lastSpoofedLng = currentLng

                                    // 直接从前端控制台下发的 JSON 配置中读取逆地理编码信息，0网络延迟，0硬编码
                                    cachedProvince = newConfig.optString("province", "")
                                    cachedCity = newConfig.optString("city", "")
                                    cachedDistrict = newConfig.optString("district", "")
                                    cachedStreet = newConfig.optString("street", "")
                                    cachedStreetNum = newConfig.optString("streetNum", "")
                                    cachedAddress = newConfig.optString("address", "")
                                    cachedCountry = newConfig.optString("country", "")
                                    cachedPoiName = newConfig.optString("poiName", "")

                                    // 会话锚定后的"有效当前时刻"：与系统侧心跳（getCurrentSpoofedMotion）
                                    // 和海拔（realisticAltitude(config, effectiveSessionNow)）同一时间基。
                                    // 此前 App 进程的 motion 用裸墙钟、海拔/系统侧用锚定时刻，路线模式
                                    // 起步阶段两通道相差发布延迟 × 速度（1~2.4m），叠加双投递即出现
                                    // 6~10 m/s 瞬时速度尖峰导致路线校验标红
                                    val timeNow = effectiveSessionNow(newConfig)
                                    val elapsedNanos = android.os.SystemClock.elapsedRealtimeNanos()
                                    val motion = RouteEngine.calculateCurrentPosition(newConfig, timeNow)
                                    lastSpoofedLat = motion.lat
                                    lastSpoofedLng = motion.lng

                                    // 配置到达后补装保活提升 hook（模块加载时配置未到而跳过的目标进程）
                                    installKeepAlivePromotionHooksIfTarget(newConfig)

                                    val basePkg = currentPackageName.substringBefore(":")
                                    if (basePkg == APP_PACKAGE_NAME) {
                                        continue
                                    }

                                    // Root+LSPosed 模式下，system_server 心跳会向本 App 注册的
                                    // LocationManager 监听器（以及地图 SDK 引擎经其内部监听器转换后的回调）
                                    // 投递同帧虚假坐标。App 进程内的 dispatchBlock 再直接推送一次是重复投递：
                                    // 两份坐标来自各自进程独立的 OU 游走（实测相差 ~1.5 米）、时间戳相差
                                    // 100~250ms，目标 App 算相邻两次回调的瞬时速度得到 6~10 m/s 尖峰，
                                    // 路线段被校验标红。被系统覆盖的分支跳过，仅保留系统不覆盖的
                                    // fused（GMS 定位回调不走 LocationManagerService）与步频注入。
                                    // 系统侧已覆盖的 App 进程跳过直接推送（双投递会产生 ~1.5m 坐标差 +
                                    // 100~250ms 时间差，目标 App 算相邻回调瞬时速度得 6~10 m/s 尖峰）。
                                    // 覆盖判定必须与 SystemHookUtils.isTargetCaller 同口径：
                                    // - 白名单模式：目标在 system_hook_packages 里；
                                    // - 全局模式：所有非豁免的 uid>=10000 调用方都被系统侧 hook 覆盖，
                                    //   豁免包系统侧不碰，仍需 App 进程内推送。
                                    val isGlobalMode = newConfig.optBoolean("system_hook_global_mode", false)
                                    val inWhitelist = newConfig.optJSONArray("system_hook_packages")?.let { arr ->
                                        (0 until arr.length()).any { arr.optString(it) == basePkg }
                                    } ?: false
                                    val isExemptPkg = SystemHookUtils.EXEMPT_PACKAGES.contains(basePkg)
                                    val sysCovered = inWhitelist || (isGlobalMode && !isExemptPkg)

                                    val cl = currentClassLoader
                                    val nCount = capturedLocationListeners.size
                                    val aCount = capturedAMapListeners.size
                                    val bCount = capturedBaiduListeners.size
                                    val tCount = capturedTencentListeners.size
                                    val fCount = capturedFusedLocationCallbacks.size

                                    // 标准 android.location.Location 按规范是 WGS-84，高德等 App 会自行转 GCJ-02；
                                    // 这里若直接给 GCJ-02 会被二次加密、偏移数百米（issue #62）
                                    val (targetLat, targetLng) = getAppTargetCoordinate(motion.lat, motion.lng, newConfig, "WGS-84")
                                    // 抖动只算一次：分两次调用时经纬度来自不同的随机步，漂移每个周期也会多走一步
                                    // 定点模式不再旁路抖动（2026-11-17）：确定性有界抖动下静止时的噪声正是真实 GPS
                                    // 形态，坐标完全冻结才是反检测特征；旧旁路是 OU 游走时代（无界漂离定点）的遗留
                                    val (pushLat, pushLng) = getJitteredLocation(targetLat, targetLng)
                                    val pushSpeed = motion.speed
                                    val pushBearing = motion.bearing
                                    val pushAccuracy = getJitteredAccuracy()
                                    val pushAltitude = RouteEngine.realisticAltitude(newConfig, effectiveSessionNow(newConfig))

                                    val mainHandler = try {
                                        android.os.Handler(android.os.Looper.getMainLooper())
                                    } catch (_: Throwable) {
                                        null
                                    }

                                    val dispatchBlock = Runnable {
                                        if (configWorker !== workerThread) return@Runnable
                                        // 1. Android Native LocationListener & Consumer
                                        if (nCount > 0 && cl != null && !sysCovered) {
                                            val listenersToNotify = capturedLocationListeners.toList()
                                            for (listener in listenersToNotify) {
                                                try {
                                                    val listenerCl = listener.javaClass.classLoader ?: cl
                                                    val locationClass = Class.forName(
                                                        "android.location.Location",
                                                        false,
                                                        listenerCl
                                                    )
                                                    val mockLoc =
                                                        locationClass.getConstructor(String::class.java)
                                                            .newInstance(android.location.LocationManager.GPS_PROVIDER)
                                                    XposedHelpers.callMethod(mockLoc, "setLatitude", pushLat)
                                                    XposedHelpers.callMethod(mockLoc, "setLongitude", pushLng)
                                                    XposedHelpers.callMethod(mockLoc, "setAccuracy", pushAccuracy)
                                                    XposedHelpers.callMethod(mockLoc, "setSpeed", pushSpeed)
                                                    XposedHelpers.callMethod(mockLoc, "setBearing", pushBearing)
                                                    XposedHelpers.callMethod(mockLoc, "setAltitude", pushAltitude)
                                                    XposedHelpers.callMethod(mockLoc, "setTime", timeNow)
                                                    XposedHelpers.callMethod(
                                                        mockLoc,
                                                        "setElapsedRealtimeNanos",
                                                        elapsedNanos
                                                    )
                                                    try {
                                                        val extras = android.os.Bundle().apply {
                                                            // 与 GnssStatus 引擎同口径（coerceIn 4~32），used_in_fix 不大于 visible
                                                            val satCount = newConfig.optInt("satellite_count", 20).coerceIn(4, 32)
                                                            putInt("satellites", satCount)
                                                            putInt("satellites_in_view", satCount)
                                                            putInt("satellites_used_in_fix", satCount)
                                                            putInt("satellites_visible", satCount)
                                                            putBoolean("mockLocation", false)
                                                        }
                                                        XposedHelpers.callMethod(mockLoc, "setExtras", extras)
                                                    } catch (_: Throwable) {}
                                                    try {
                                                        XposedHelpers.callMethod(
                                                            mockLoc,
                                                            "setIsFromMockProvider",
                                                            false
                                                        )
                                                    } catch (_: Throwable) {
                                                    }
                                                    var called = false
                                                    try {
                                                        XposedHelpers.callMethod(
                                                            listener,
                                                            "onLocationChanged",
                                                            mockLoc
                                                        )
                                                        called = true
                                                    } catch (_: Throwable) {}
                                                    if (!called) {
                                                        try {
                                                            XposedHelpers.callMethod(
                                                                listener,
                                                                "accept",
                                                                mockLoc
                                                            )
                                                            called = true
                                                        } catch (_: Throwable) {}
                                                    }
                                                    if (!called) {
                                                        try {
                                                            XposedHelpers.callMethod(
                                                                listener,
                                                                "onLocationChanged",
                                                                listOf(mockLoc)
                                                            )
                                                            called = true
                                                        } catch (_: Throwable) {}
                                                    }
                                                } catch (_: Throwable) {
                                                }
                                            }
                                        }

                                        // 1.5 Google FusedLocationProviderClient 的 LocationCallback
                                        if (fCount > 0 && cl != null) {
                                            val callbacksToNotify = capturedFusedLocationCallbacks.toList()
                                            for (callback in callbacksToNotify) {
                                                try {
                                                    val callbackCl = callback.javaClass.classLoader ?: cl
                                                    val locationClass = Class.forName(
                                                        "android.location.Location",
                                                        false,
                                                        callbackCl
                                                    )
                                                    val mockLoc =
                                                        locationClass.getConstructor(String::class.java)
                                                            .newInstance(android.location.LocationManager.GPS_PROVIDER)
                                                    XposedHelpers.callMethod(mockLoc, "setLatitude", pushLat)
                                                    XposedHelpers.callMethod(mockLoc, "setLongitude", pushLng)
                                                    XposedHelpers.callMethod(mockLoc, "setAccuracy", pushAccuracy)
                                                    XposedHelpers.callMethod(mockLoc, "setSpeed", pushSpeed)
                                                    XposedHelpers.callMethod(mockLoc, "setBearing", pushBearing)
                                                    XposedHelpers.callMethod(mockLoc, "setAltitude", pushAltitude)
                                                    XposedHelpers.callMethod(mockLoc, "setTime", timeNow)
                                                    XposedHelpers.callMethod(
                                                        mockLoc,
                                                        "setElapsedRealtimeNanos",
                                                        elapsedNanos
                                                    )
                                                    try {
                                                        XposedHelpers.callMethod(
                                                            mockLoc,
                                                            "setIsFromMockProvider",
                                                            false
                                                        )
                                                    } catch (_: Throwable) {}

                                                    val locationResultClass = Class.forName(
                                                        "com.google.android.gms.location.LocationResult",
                                                        false,
                                                        callbackCl
                                                    )
                                                    val locationsList = java.util.Collections.singletonList(mockLoc)
                                                    val result = XposedHelpers.callStaticMethod(
                                                        locationResultClass,
                                                        "create",
                                                        locationsList
                                                    )
                                                    XposedHelpers.callMethod(callback, "onLocationResult", result)
                                                } catch (_: Throwable) {
                                                }
                                            }
                                        }

                                        // 2. AMapLocationListener
                                        if (aCount > 0 && cl != null && !sysCovered) {
                                            val (aMapLat, aMapLng) = getAppTargetCoordinate(motion.lat, motion.lng, newConfig, "GCJ-02")
                                            // 一次抽样同时用于 lat/lng：此前拆成两次 getJitteredLocation 调用，
                                            // lat 与 lng 来自两次不同的抖动步进，组合从未被同时采样过
                                            // 定点模式不再旁路抖动（见上方 Native 分支说明）
                                            val (aMapPushLat, aMapPushLng) = getJitteredLocation(aMapLat, aMapLng)
                                            val listenersToNotify = capturedAMapListeners.toList()
                                            for (listener in listenersToNotify) {
                                                try {
                                                    val listenerCl = listener.javaClass.classLoader ?: cl
                                                    val amapLocationClass = Class.forName(
                                                        "com.amap.api.location.AMapLocation",
                                                        false,
                                                        listenerCl
                                                    )
                                                    val mockAMapLoc =
                                                        amapLocationClass.getConstructor(String::class.java)
                                                            .newInstance("gps")
                                                    XposedHelpers.callMethod(
                                                        mockAMapLoc,
                                                        "setLatitude",
                                                        aMapPushLat
                                                    )
                                                    XposedHelpers.callMethod(
                                                        mockAMapLoc,
                                                        "setLongitude",
                                                        aMapPushLng
                                                    )
                                                    XposedHelpers.callMethod(
                                                        mockAMapLoc,
                                                        "setAccuracy",
                                                        pushAccuracy
                                                    )
                                                    XposedHelpers.callMethod(
                                                        mockAMapLoc,
                                                        "setSpeed",
                                                        pushSpeed
                                                    )
                                                    XposedHelpers.callMethod(
                                                        mockAMapLoc,
                                                        "setBearing",
                                                        pushBearing
                                                    )
                                                    XposedHelpers.callMethod(
                                                        mockAMapLoc,
                                                        "setAltitude",
                                                        pushAltitude
                                                    )
                                                    XposedHelpers.callMethod(
                                                        mockAMapLoc,
                                                        "setTime",
                                                        timeNow
                                                    )
                                                    try {
                                                        XposedHelpers.callMethod(mockAMapLoc, "setSatellites", newConfig.optInt("satellite_count", 20).coerceIn(4, 32))
                                                        XposedHelpers.callMethod(mockAMapLoc, "setGpsAccuracyStatus", 1)
                                                        XposedHelpers.callMethod(mockAMapLoc, "setLocationType", 1)
                                                    } catch (_: Throwable) {}
                                                    try {
                                                        val extras = android.os.Bundle().apply {
                                                            // 与 GnssStatus 引擎同口径（coerceIn 4~32），used_in_fix 不大于 visible
                                                            val satCount = newConfig.optInt("satellite_count", 20).coerceIn(4, 32)
                                                            putInt("satellites", satCount)
                                                            putInt("satellites_in_view", satCount)
                                                            putInt("satellites_used_in_fix", satCount)
                                                            putInt("satellites_visible", satCount)
                                                            putBoolean("mockLocation", false)
                                                        }
                                                        XposedHelpers.callMethod(mockAMapLoc, "setExtras", extras)
                                                    } catch (_: Throwable) {}
                                                    try {
                                                        XposedHelpers.callMethod(
                                                            mockAMapLoc,
                                                            "setElapsedRealtimeNanos",
                                                            elapsedNanos
                                                        )
                                                    } catch (_: Throwable) {
                                                    }
                                                    try {
                                                        XposedHelpers.callMethod(
                                                            mockAMapLoc,
                                                            "setIsFromMockProvider",
                                                            false
                                                        )
                                                    } catch (_: Throwable) {
                                                    }
                                                    XposedHelpers.callMethod(
                                                        listener,
                                                        "onLocationChanged",
                                                        mockAMapLoc
                                                    )
                                                } catch (_: Throwable) {
                                                }
                                            }
                                        }

                                        // 3. BDLocationListener / BDAbstractLocationListener
                                        if (bCount > 0 && cl != null && !sysCovered) {
                                            val (baiduLat, baiduLng) = getAppTargetCoordinate(motion.lat, motion.lng, newConfig, "BD-09")
                                            // 一次抽样同时用于 lat/lng（见 AMap 分支的说明）
                                            val (baiduPushLat, baiduPushLng) = getJitteredLocation(baiduLat, baiduLng)
                                            // 量纲跟随目标 App 已配置的 coorType（B41-F2）：捕获到 bd09mc 的 App
                                            // （自绘地图、拿墨卡托米制坐标做像素定位）收到的是 BD-09MC 投影坐标，
                                            // 其余（含未捕获到）仍是 BD-09LL 角度——与 BaiduMapHooker 四处回调注入
                                            // 点的 resolveBaiduCoordSystem 判定口径一致，否则注入纬度 39.9 会被
                                            // 当成"北偏 39.9 米"反算回 (0,0) 几内亚湾（历史遗留 bug 根因）
                                            val (_, pushIsMercator) = resolveBaiduCoordSystem(capturedBaiduCoorType)
                                            val (baiduPushCoordLat, baiduPushCoordLng) = if (pushIsMercator) {
                                                bd09llToBd09mc(baiduPushLat, baiduPushLng)
                                            } else {
                                                baiduPushLat to baiduPushLng
                                            }
                                            val baiduPushCoorType = if (pushIsMercator) "bd09mc" else "bd09ll"
                                            val listenersToNotify = capturedBaiduListeners.toList()
                                            for (listener in listenersToNotify) {
                                                try {
                                                    val listenerCl = listener.javaClass.classLoader ?: cl
                                                    val bdLocationClass = Class.forName(
                                                        "com.baidu.location.BDLocation",
                                                        false,
                                                        listenerCl
                                                    )
                                                    val mockBDLoc =
                                                        bdLocationClass.getConstructor().newInstance()
                                                    XposedHelpers.callMethod(
                                                        mockBDLoc,
                                                        "setLatitude",
                                                        baiduPushCoordLat
                                                    )
                                                    XposedHelpers.callMethod(
                                                        mockBDLoc,
                                                        "setLongitude",
                                                        baiduPushCoordLng
                                                    )
                                                    try { XposedHelpers.setDoubleField(mockBDLoc, "mLatitude", baiduPushCoordLat) } catch (_: Throwable) {}
                                                    try { XposedHelpers.setDoubleField(mockBDLoc, "mLongitude", baiduPushCoordLng) } catch (_: Throwable) {}
                                                    try { XposedHelpers.callMethod(mockBDLoc, "setCoorType", baiduPushCoorType) } catch (_: Throwable) {}
                                                    try { XposedHelpers.setObjectField(mockBDLoc, "mCoorType", baiduPushCoorType) } catch (_: Throwable) {}
                                                    XposedHelpers.callMethod(mockBDLoc, "setRadius", pushAccuracy)
                                                    XposedHelpers.callMethod(mockBDLoc, "setSpeed", pushSpeed * 3.6f)
                                                    XposedHelpers.callMethod(mockBDLoc, "setDirection", pushBearing)
                                                    XposedHelpers.callMethod(mockBDLoc, "setLocType", 61)
                                                    // 与同一 dispatchBlock 内 AMap 分支（setSatellites/extras）及
                                                    // :923 native listener extras 的 satellite_count 口径一致（coerceIn 4~32）
                                                    XposedHelpers.callMethod(
                                                        mockBDLoc,
                                                        "setSatelliteNumber",
                                                        newConfig.optInt("satellite_count", 20).coerceIn(4, 32)
                                                    )
                                                    XposedHelpers.callMethod(mockBDLoc, "setGpsCheckStatus", 1)
                                                    try { XposedHelpers.callMethod(mockBDLoc, "setMockGps", 0) } catch (_: Throwable) {}
                                                    try { XposedHelpers.callMethod(mockBDLoc, "setTime", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())) } catch (_: Throwable) {}
                                                    XposedHelpers.callMethod(
                                                        listener,
                                                        "onReceiveLocation",
                                                        mockBDLoc
                                                    )
                                                } catch (_: Throwable) {
                                                }
                                            }
                                        }

                                        // 4. TencentLocationListener
                                        if (tCount > 0 && cl != null && !sysCovered) {
                                            try {
                                                val (tencentLat, tencentLng) = getAppTargetCoordinate(motion.lat, motion.lng, newConfig, "GCJ-02")
                                                // 一次抽样同时用于 lat/lng（见 AMap 分支的说明）
                                                val (tencentPushLat, tencentPushLng) = getJitteredLocation(tencentLat, tencentLng)
                                                val tencentLocInterface = Class.forName(
                                                    "com.tencent.map.geolocation.TencentLocation",
                                                    false,
                                                    cl
                                                )
                                                val proxyLoc = Proxy.newProxyInstance(
                                                    cl, arrayOf(tencentLocInterface)
                                                ) { _, method, _ ->
                                                    when (method.name) {
                                                        "getLatitude" -> tencentPushLat
                                                        "getLongitude" -> tencentPushLng
                                                        "getProvider" -> "gps"
                                                        "getAccuracy" -> pushAccuracy
                                                        "getSpeed" -> pushSpeed
                                                        "getBearing" -> pushBearing
                                                        "getTime" -> timeNow
                                                        else -> null
                                                    }
                                                }
                                                val listenersToNotify = capturedTencentListeners.toList()
                                                for (listener in listenersToNotify) {
                                                    try {
                                                        XposedHelpers.callMethod(
                                                            listener,
                                                            "onLocationChanged",
                                                            proxyLoc,
                                                            0,
                                                            "ok"
                                                        )
                                                    } catch (_: Throwable) {
                                                    }
                                                }
                                            } catch (_: Throwable) {
                                            }
                                        }

                                        // 5. Sensor Step Simulation
                                        if (cl != null) {
                                            SensorStepHooker.dispatchStepEvents(newConfig, cl)
                                        }
                                    }

                                    if (mainHandler != null) {
                                        mainHandler.post(dispatchBlock)
                                    } else {
                                        dispatchBlock.run()
                                    }
                                }
                            } catch (_: InterruptedException) {
                                break
                            } catch (t: Throwable) {
                                XposedBridge.log("ConfigWorker error: " + t.javaClass.simpleName + ": " + t.message)
                            }
                        }
                    }.apply {
                        isDaemon = true
                        name = "LocationSpoofer_MotionWorker"
                    }
                    configWorker = worker
                    worker.start()

                }
            }
        }
    }

}
