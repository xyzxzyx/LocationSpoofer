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

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemClassLocator
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers
import org.json.JSONObject
import java.lang.reflect.Array as ReflectArray
import java.util.Random

/**
 * system_server 级 Wi-Fi 服务（WifiServiceImpl）拦截与伪造模块
 *
 * 核心原理：
 * 全设备所有应用调用 WifiManager.getScanResults() 与 WifiManager.getConnectionInfo()
 * 都会通过 IWifiManager 远程 IPC 调用至 system_server 中的 WifiServiceImpl。
 *
 * 在 Android 12+ / HyperOS 中，WifiServiceImpl 被移动至 /apex/com.android.wifi/javalib/service-wifi.jar。
 * 本模块通过 ServiceManager.getService("wifi")、addService 拦截以及 APEX 动态类加载等多重机制
 * 确保稳定捕获 WifiServiceImpl 并完成挂载。
 */

@Volatile
internal var isWifiServiceHooked = false

private fun logWifi(msg: String) {
    XposedBridge.log(msg)
}

private fun findWifiServiceClass(classLoader: ClassLoader): Class<*>? =
    // Android 12+ 的 WifiServiceImpl 在 wifi APEX 里，默认 ClassLoader 找不到，靠后面几层兜底（见 SystemClassLocator）
    SystemClassLocator.locate(
        SystemComponent.WIFI_SERVICE, classLoader,
        threadKeywords = listOf("Wifi", "Scan", "wlan"),
        serviceNames = listOf("wifi", "wifiscanner"),
        deepScan = true
    )

internal fun LocationHooker.tryHookPendingSystemServices(classLoader: ClassLoader) {
    if (!isWifiServiceHooked) {
        try {
            val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
            val wifiBinder = smClass?.let { XposedHelpers.callStaticMethod(it, "getService", "wifi") }
            if (wifiBinder != null && !wifiBinder.javaClass.name.contains("BinderProxy")) {
                val realClass = wifiBinder.javaClass
                val realCl = realClass.classLoader ?: classLoader
                logWifi("[SysWifi] Discovered REAL WifiServiceImpl via service poll: ${realClass.name}")
                HookStatus.classFound(SystemComponent.WIFI_SERVICE, realClass, "ServiceManager.getService")
                installWifiHooks(realClass, realCl)
                isWifiServiceHooked = true
            }
        } catch (_: Throwable) {}
    }
    if (!isConnectivityServiceHooked) {
        try {
            val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
            val connBinder = smClass?.let { XposedHelpers.callStaticMethod(it, "getService", "connectivity") }
            if (connBinder != null && !connBinder.javaClass.name.contains("BinderProxy")) {
                val realClass = connBinder.javaClass
                val realCl = realClass.classLoader ?: classLoader
                logWifi("[SysWifi] Discovered REAL ConnectivityService via service poll: ${realClass.name}")
                HookStatus.classFound(SystemComponent.CONNECTIVITY_SERVICE, realClass, "ServiceManager.getService")
                installConnectivityHooks(realClass, realCl)
                isConnectivityServiceHooked = true
            }
        } catch (_: Throwable) {}
    }
}

/** 服务注册入口（publishBinderService / addService）只需要拦截一次；后台轮询会反复调用 hookSystemWifiService */
@Volatile
private var wifiRegistrationHooksInstalled = false

internal fun LocationHooker.hookSystemWifiService(classLoader: ClassLoader) {
    logWifi("[SysWifi] hookSystemWifiService invoked, searching for WifiServiceImpl...")

    val wifiClass = findWifiServiceClass(classLoader)
    if (wifiClass != null) {
        installWifiHooks(wifiClass, wifiClass.classLoader ?: classLoader)
        isWifiServiceHooked = true
        logWifi("[SysWifi] Successfully hooked WifiServiceImpl on ${wifiClass.name}")
    }

    if (wifiRegistrationHooksInstalled) return
    wifiRegistrationHooksInstalled = true

    try {
        val systemServiceClass = XposedHelpers.findClassIfExists("com.android.server.SystemService", classLoader)
        if (systemServiceClass != null) {
            XposedHelpers.hookAllMethods(systemServiceClass, "publishBinderService") { chain, _ ->
                val name = chain.args.firstOrNull { it is String } as? String
                val service = chain.args.getOrNull(1)
                if (service != null && !service.javaClass.name.contains("BinderProxy")) {
                    if (name == "wifi" || name == "wifiscanner") {
                        val realClass = service.javaClass
                        val realCl = realClass.classLoader ?: classLoader
                        logWifi("[SysWifi] Captured $name from publishBinderService: ${realClass.name}")
                        HookStatus.classFound(
                            if (name == "wifi") SystemComponent.WIFI_SERVICE else SystemComponent.WIFI_SCANNER_SERVICE,
                            realClass, "publishBinderService"
                        )
                        installWifiHooks(realClass, realCl)
                        isWifiServiceHooked = true
                    } else if (name == "connectivity") {
                        val realClass = service.javaClass
                        val realCl = realClass.classLoader ?: classLoader
                        logWifi("[SysWifi] Captured $name from publishBinderService: ${realClass.name}")
                        HookStatus.classFound(SystemComponent.CONNECTIVITY_SERVICE, realClass, "publishBinderService")
                        installConnectivityHooks(realClass, realCl)
                        isConnectivityServiceHooked = true
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logWifi("[SysWifi] SystemService.publishBinderService hooked")
        }
    } catch (t: Throwable) {
        logWifi("[SysWifi] Hook publishBinderService failed: $t")
    }

    try {
        val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
        if (smClass != null) {
            // 直接尝试 getService("wifi")
            try {
                val service = XposedHelpers.callStaticMethod(smClass, "getService", "wifi")
                if (service != null && !service.javaClass.name.contains("BinderProxy")) {
                    HookStatus.classFound(SystemComponent.WIFI_SERVICE, service.javaClass, "ServiceManager.getService")
                    installWifiHooks(service.javaClass, service.javaClass.classLoader ?: classLoader)
                    isWifiServiceHooked = true
                    logWifi("[SysWifi] Hooked WifiServiceImpl directly from ServiceManager.getService(wifi): ${service.javaClass.name}")
                    return
                }
            } catch (_: Throwable) {}

            XposedHelpers.hookAllMethods(smClass, "addService") { chain, _ ->
                val name = chain.args.firstOrNull { it is String } as? String
                if ((name == "wifi" || name == "wifiscanner") && chain.args.size > 1) {
                    val service = chain.args[1]
                    if (service != null && !service.javaClass.name.contains("BinderProxy")) {
                        logWifi("[SysWifi] Captured $name from ServiceManager.addService: ${service.javaClass.name}")
                        HookStatus.classFound(
                            if (name == "wifi") SystemComponent.WIFI_SERVICE else SystemComponent.WIFI_SCANNER_SERVICE,
                            service.javaClass, "ServiceManager.addService"
                        )
                        installWifiHooks(service.javaClass, service.javaClass.classLoader ?: classLoader)
                        isWifiServiceHooked = true
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        }
    } catch (t: Throwable) {
        logWifi("[SysWifi] Hook ServiceManager.addService for wifi failed: $t")
    }
}

// =========================================================================
// 0. 伪造 ScanResult 兼容字段公共函数（原主路径 getScanResults 内
//    wifiSsid/informationElements/radioChainInfos 初始化内联块的提取）
//    四条伪造路径统一入口：本文件 getScanResults/getSingleScanResults 已接入，
//    兄弟路径 WifiScanResultHooker/WifiStateHooker 的伪造块复用同一实现。
// =========================================================================

/**
 * 统一初始化伪造 ScanResult 的三个兼容字段：
 *  - wifiSsid：Android 10+ (API 29+) 高德/微信等 SDK 经 getWifiSsid() 读 UTF-8 bytes
 *    而不是 SSID 字符串，须补 WifiSsid.fromBytes 对象。WifiSsid#fromBytes 标记
 *    API 33（lint NewApi）：经 XposedHelpers 字符串反射调用绕过编译期引用，
 *    API<33 设备上字段写入失败静默跳过。
 *  - informationElements / radioChainInfos：适配 ColorOS / OxygenOS / HyperOS——
 *    系统服务中的统计上报组件读 null 数组抛 NPE，必须补空数组。注意 AOSP 声明为
 *    InformationElement[]/RadioChainInfo[]，须 ReflectArray.newInstance 建数组，
 *    直接写 ArrayList 会被 Field.set 拒绝（IllegalArgumentException）。
 *
 * 返回 IE/RCI 数组是否均成功写入（wifiSsid 属兼容增强，不计入返回值）；false 时
 * 调用方应如实降级记录，不得在字段缺 null 的情况下打 "intercepted" 成功日志。
 */
internal fun initScanResultCompatFields(
    fakeScanResult: Any,
    finalSsid: String,
    classLoader: ClassLoader
): Boolean {
    // 适配 Android 10+ (API 29+): 设置 wifiSsid 对象，防止高德/微信等 SDK 读不到 SSID
    try {
        val wifiSsidClass = XposedHelpers.findClassIfExists("android.net.wifi.WifiSsid", classLoader)
        if (wifiSsidClass != null) {
            val wifiSsidObj = XposedHelpers.callStaticMethod(
                wifiSsidClass,
                "fromBytes",
                finalSsid.toByteArray(Charsets.UTF_8)
            )
            if (wifiSsidObj != null) {
                try { XposedHelpers.setObjectField(fakeScanResult, "wifiSsid", wifiSsidObj) } catch (_: Throwable) {}
            }
        }
    } catch (_: Throwable) {}

    var ieApplied = false
    // 适配 ColorOS / OxygenOS / HyperOS: 必须初始化 informationElements，
    // 否则系统服务中的统计上报组件抛出 NPE
    try {
        val ieClass = XposedHelpers.findClassIfExists("android.net.wifi.ScanResult\$InformationElement", classLoader)
        if (ieClass != null) {
            val emptyIeArray = ReflectArray.newInstance(ieClass, 0)
            XposedHelpers.setObjectField(fakeScanResult, "informationElements", emptyIeArray)
            ieApplied = true
        }
    } catch (_: Throwable) {}

    var rciApplied = false
    try {
        val rciClass = XposedHelpers.findClassIfExists("android.net.wifi.ScanResult\$RadioChainInfo", classLoader)
        if (rciClass != null) {
            val emptyRciArray = ReflectArray.newInstance(rciClass, 0)
            XposedHelpers.setObjectField(fakeScanResult, "radioChainInfos", emptyRciArray)
            rciApplied = true
        }
    } catch (_: Throwable) {}

    return ieApplied && rciApplied
}

internal fun LocationHooker.installWifiHooks(wifiServiceClass: Class<*>, classLoader: ClassLoader) {
    if (hookedCallbackClasses.putIfAbsent(wifiServiceClass, true) != null) {
        return
    }

    val realCapabilities = listOf(
        "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]",
        "[WPA2-PSK-CCMP+TKIP][RSN-PSK-CCMP+TKIP][ESS]",
        "[WPA2-PSK-CCMP][ESS][WPS]",
        "[WPA-PSK-TKIP+CCMP][WPA2-PSK-TKIP+CCMP][ESS]",
        "[RSN-PSK-CCMP][ESS]",
        "[WPA2-EAP-CCMP][RSN-EAP-CCMP][ESS]",
        "[ESS]",
        "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS][WPS]",
        "[WPA2-SAE-CCMP][RSN-SAE-CCMP][ESS]",
        "[WPA2-PSK+SAE-CCMP][RSN-PSK+SAE-CCMP][ESS]"
    )

    // =========================================================================
    // 1. getScanResults：向目标应用派发伪造周边 Wi-Fi 列表
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(wifiServiceClass, "getScanResults") { chain, executable ->
            val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean("active", false)) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
            val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
            val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)

            if (!isTarget) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            // 门控语义与 App 侧 WifiScanResultHooker 一致：mock_wifi=false = 用户没有开启 Wi-Fi 伪造
            // → 网络子系统 hook 全部透传真实数据。旧语义"返回空列表"会把目标 App 眼里的真实网络
            // 环境清零，配合 App 侧透传后系统侧仍是最后一道注入点，导致"无法连接网络"误判
            // （真机复现：运动校园 hook 后点开始模拟即提示无网络，设备实际有网），不能回退。
            val mockWifi = config.optBoolean("mock_wifi", true)
            if (!mockWifi) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val fakeList = java.util.ArrayList<Any>()
            val wifiObj = config.optJSONObject("wifi_json")

            try {
                val scanResultClass = XposedHelpers.findClass("android.net.wifi.ScanResult", classLoader)
                val baseTimestamp = android.os.SystemClock.elapsedRealtimeNanos()
                val rng = Random()

                fun addFakeScanResult(wifi: JSONObject) {
                    val fakeScanResult = XposedHelpers.newInstance(scanResultClass)
                    val ssidVal = wifi.optString("ssid", "")
                    val bssidVal = wifi.optString("bssid", "")
                    val finalSsid = if (ssidVal.isEmpty() || ssidVal == "<unknown ssid>") {
                        "WIFI_${bssidVal.takeLast(5).replace(":", "")}"
                    } else {
                        ssidVal
                    }
                    XposedHelpers.setObjectField(fakeScanResult, "SSID", finalSsid)
                    XposedHelpers.setObjectField(fakeScanResult, "BSSID", bssidVal)
                    val level = wifi.optInt("level", -65)
                    XposedHelpers.setIntField(fakeScanResult, "level", level)
                    XposedHelpers.setIntField(fakeScanResult, "frequency", wifi.optInt("frequency", 2412))
                    XposedHelpers.setObjectField(
                        fakeScanResult,
                        "capabilities",
                        wifi.optString("capabilities", realCapabilities[rng.nextInt(realCapabilities.size)])
                    )

                    // wifiSsid / informationElements / radioChainInfos 兼容字段初始化
                    // 已提取为公共函数 initScanResultCompatFields（四条伪造路径统一实现）
                    initScanResultCompatFields(fakeScanResult, finalSsid, classLoader)

                    try {
                        val offsetNanos = (rng.nextInt(200_000) * 1000L)
                        XposedHelpers.setLongField(fakeScanResult, "timestamp", (baseTimestamp - offsetNanos) / 1000)
                    } catch (_: Throwable) {}

                    fakeList.add(fakeScanResult)
                }

                // 走到这里 mockWifi 必为 true（false 已在上方透传返回）
                if (wifiObj != null) {
                    val isConnected = wifiObj.optBoolean("isConnected", false)
                    val connectedWifi = if (isConnected) wifiObj.optJSONObject("connectedWifi") else null
                    if (connectedWifi != null) {
                        addFakeScanResult(connectedWifi)
                    }

                    val nearbyArray = wifiObj.optJSONArray("nearbyWifi")
                    if (nearbyArray != null) {
                        for (i in 0 until nearbyArray.length()) {
                            val wifi = nearbyArray.getJSONObject(i)
                            addFakeScanResult(wifi)
                        }
                    }
                }

                // 若没有采集或设置 Wi-Fi 列表，按坐标 Hash + 进程随机盐生成 5 个虚拟热点兜底
                //（B43-F1：纯坐标种子零熵指纹，同一坐标跨设备/跨用户完全相同）
                if (fakeList.isEmpty()) {
                    val lat = config.optDouble("lat", 0.0)
                    val lng = config.optDouble("lng", 0.0)
                    val seed = ((lat * 100000).toLong() xor (lng * 100000).toLong()) xor rng.nextLong()
                    val random = Random(seed)
                    for (i in 0 until 5) {
                        val fakeWifi = JSONObject()
                        fakeWifi.put("ssid", "WIFI_${random.nextInt(9000) + 1000}")
                        // BSSID 首字节本地管理位（B43-F1）：(b0 and 0xFE) or 0x02
                        val b0 = (random.nextInt(256) and 0xFE) or 0x02
                        val bssid = String.format(
                            "%02x:%02x:%02x:%02x:%02x:%02x",
                            b0, random.nextInt(256), random.nextInt(256),
                            random.nextInt(256), random.nextInt(256), random.nextInt(256)
                        )
                        fakeWifi.put("bssid", bssid)
                        fakeWifi.put("level", -40 - random.nextInt(50))
                        fakeWifi.put("frequency", if (random.nextBoolean()) 2412 else 5180)
                        fakeWifi.put("capabilities", "[WPA2-PSK-CCMP][ESS]")
                        addFakeScanResult(fakeWifi)
                    }
                }

                logWifi("[SysWifi] Dispatched ${fakeList.size} fake scan results to ${explicitPkg ?: "caller"}")

                // 核心修复: Android 8~15 中 WifiServiceImpl.getScanResults 返回类型通常是 ParceledListSlice<ScanResult>
                // 在 APEX 模块中为 com.android.wifi.x.com.android.modules.utils.ParceledListSlice，必须用原方法 returnType 实例化
                val returnType = (executable as? java.lang.reflect.Method)?.returnType
                if (returnType != null && returnType.name.contains("ParceledListSlice")) {
                    try {
                        val slice = XposedHelpers.newInstance(returnType, fakeList)
                        if (returnType.isInstance(slice)) {
                            return@hookAllMethods slice
                        }
                    } catch (t: Throwable) {
                        logWifi("[SysWifi] Instantiate returnType ParceledListSlice failed: $t")
                    }
                }

                val realResult = try { chain.proceed(chain.args.toTypedArray()) } catch (_: Throwable) { null }
                if (realResult != null && realResult.javaClass.name.contains("ParceledListSlice")) {
                    try {
                        val slice = XposedHelpers.newInstance(realResult.javaClass, fakeList)
                        if (returnType == null || returnType.isInstance(slice)) {
                            return@hookAllMethods slice
                        }
                    } catch (t: Throwable) {
                        logWifi("[SysWifi] Instantiate realResult ParceledListSlice failed: $t")
                    }
                }

                val sliceClass = XposedHelpers.findClassIfExists("android.content.pm.ParceledListSlice", classLoader)
                    ?: XposedHelpers.findClassIfExists("android.content.pm.ParceledListSlice", scanResultClass.classLoader)
                if (sliceClass != null && (returnType == null || returnType.isAssignableFrom(sliceClass))) {
                    try {
                        val slice = XposedHelpers.newInstance(sliceClass, fakeList)
                        return@hookAllMethods slice
                    } catch (_: Throwable) {}
                }

                // 只有返回类型真能装下 ArrayList 才直接返回列表；"ParceledListSlice" 的名字里也有 List，
                // 上面几种构造都失败时按名字判断会把 ArrayList 交给 binder，调用方收到 ClassCastException
                if (returnType == null || returnType.isAssignableFrom(java.util.ArrayList::class.java)) {
                    return@hookAllMethods fakeList
                }
                return@hookAllMethods realResult
            } catch (e: Throwable) {
                logWifi("[SysWifi] build fake scan results failed: $e")
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        }
        logWifi("[SysWifi] WifiServiceImpl.getScanResults hooked")
    } catch (e: Throwable) {
        logWifi("[SysWifi] hook getScanResults failed: $e")
    }

    // =========================================================================
    // 2. getConnectionInfo：向目标应用派发伪造已连接 Wi-Fi 属性
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(wifiServiceClass, "getConnectionInfo") { chain, _ ->
            val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean("active", false)) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
            val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
            val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)

            if (!isTarget) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            // 门控语义与 App 侧 WifiConnectionInfoHooker 一致：mock_wifi=false 时透传真实连接信息。
            // 旧语义在此处汇报"未连接任何 Wi-Fi"（BSSID=02:00:00:00:00:00、RSSI=-127），会把目标
            // App 眼里的真实网络环境清零，触发"无法连接网络"误判（真机复现），不能回退。
            val mockWifi = config.optBoolean("mock_wifi", true)
            if (!mockWifi) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val wifiObj = config.optJSONObject("wifi_json")
            val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
            val connectedWifi = if (isConnected) wifiObj!!.optJSONObject("connectedWifi") else null

            val ssidVal: String
            val bssidVal: String
            val freqVal: Int
            val macAddressVal: String
            val linkSpeedVal: Int
            val levelVal: Int
            val networkIdVal: Int

            if (isConnected && connectedWifi != null) {
                val rawSsid = connectedWifi.optString("ssid", "")
                ssidVal = if (rawSsid.isEmpty() || rawSsid == "<unknown ssid>") "HOME_WIFI" else rawSsid
                bssidVal = connectedWifi.optString("bssid", "02:00:00:00:00:00")
                freqVal = connectedWifi.optInt("frequency", 2412)
                macAddressVal = connectedWifi.optString("macAddress", bssidVal)
                linkSpeedVal = connectedWifi.optInt("linkSpeed", 65)
                levelVal = connectedWifi.optInt("level", -65)
                networkIdVal = connectedWifi.optInt("networkId", 1)
            } else {
                // 目标应用处于连入状态但用户未配置虚拟连入热点：坚决不能将用户家里的真实 BSSID 泄露给目标应用！
                // 种子加进程级随机盐（B43-F1）：纯坐标种子在同一坐标下跨扫描/跨设备完全相同（零熵指纹）
                val lat = config.optDouble("lat", 0.0)
                val lng = config.optDouble("lng", 0.0)
                val seed = ((lat * 100000).toLong() xor (lng * 100000).toLong()) xor Random().nextLong()
                val random = Random(seed)
                bssidVal = String.format(
                    "02:%02x:%02x:%02x:%02x:%02x",
                    random.nextInt(256), random.nextInt(256),
                    random.nextInt(256), random.nextInt(256), random.nextInt(256)
                )
                ssidVal = "WIFI_${random.nextInt(9000) + 1000}"
                freqVal = if (random.nextBoolean()) 2412 else 5180
                macAddressVal = bssidVal
                linkSpeedVal = 144
                levelVal = -50 - random.nextInt(20)
                networkIdVal = 1
            }

            // 优先尝试 Android 12+ (API 30+) 的 WifiInfo.Builder 构建完全干净的隔离对象
            try {
                val builderClass = XposedHelpers.findClassIfExists("android.net.wifi.WifiInfo\$Builder", classLoader)
                if (builderClass != null) {
                    val builder = XposedHelpers.newInstance(builderClass)
                    XposedHelpers.callMethod(builder, "setSsid", ssidVal.toByteArray(Charsets.UTF_8))
                    XposedHelpers.callMethod(builder, "setBssid", bssidVal)
                    XposedHelpers.callMethod(builder, "setRssi", levelVal)
                    XposedHelpers.callMethod(builder, "setNetworkId", networkIdVal)
                    val cleanWifiInfo = XposedHelpers.callMethod(builder, "build")
                    if (cleanWifiInfo != null) {
                        try { XposedHelpers.setObjectField(cleanWifiInfo, "mMacAddress", macAddressVal) } catch (_: Throwable) {}
                        try { XposedHelpers.setIntField(cleanWifiInfo, "mLinkSpeed", linkSpeedVal) } catch (_: Throwable) {}
                        try { XposedHelpers.setIntField(cleanWifiInfo, "mFrequency", freqVal) } catch (_: Throwable) {}
                        logWifi("[SysWifi] Dispatched clean synthetic WifiInfo for ${explicitPkg ?: "caller"} (SSID=$ssidVal, BSSID=$bssidVal)")
                        return@hookAllMethods cleanWifiInfo
                    }
                }
            } catch (_: Throwable) {}

            // 降级使用原有对象就地修改
            val currentResult = chain.proceed(chain.args.toTypedArray())
            if (currentResult != null) {
                try {
                    // Android 10+ (API 29+) 核心：通过 WifiSsid.fromBytes 改写 mWifiSsid，杜绝真实 SSID 泄露！
                    try {
                        val wifiSsidClass = XposedHelpers.findClassIfExists("android.net.wifi.WifiSsid", classLoader)
                        if (wifiSsidClass != null) {
                            val wifiSsidObj = XposedHelpers.callStaticMethod(
                                wifiSsidClass,
                                "fromBytes",
                                ssidVal.toByteArray(Charsets.UTF_8)
                            )
                            if (wifiSsidObj != null) {
                                try { XposedHelpers.setObjectField(currentResult, "mWifiSsid", wifiSsidObj) } catch (_: Throwable) {}
                                try { XposedHelpers.callMethod(currentResult, "setSSID", wifiSsidObj) } catch (_: Throwable) {}
                            }
                        }
                    } catch (_: Throwable) {}

                    try { XposedHelpers.setObjectField(currentResult, "mSSID", "\"$ssidVal\"") } catch (_: Throwable) {}
                    try { XposedHelpers.setObjectField(currentResult, "mBSSID", bssidVal) } catch (_: Throwable) {}
                    try { XposedHelpers.callMethod(currentResult, "setBSSID", bssidVal) } catch (_: Throwable) {}
                    try { XposedHelpers.setObjectField(currentResult, "mMacAddress", macAddressVal) } catch (_: Throwable) {}
                    try { XposedHelpers.setIntField(currentResult, "mRssi", levelVal) } catch (_: Throwable) {}
                    try { XposedHelpers.setIntField(currentResult, "mLinkSpeed", linkSpeedVal) } catch (_: Throwable) {}
                    try { XposedHelpers.setIntField(currentResult, "mFrequency", freqVal) } catch (_: Throwable) {}
                    try { XposedHelpers.setIntField(currentResult, "mNetworkId", networkIdVal) } catch (_: Throwable) {}

                    logWifi("[SysWifi] Injected fake connection info for ${explicitPkg ?: "caller"} (SSID=$ssidVal, BSSID=$bssidVal, maskedRealBssid=true)")
                } catch (e: Throwable) {
                    logWifi("[SysWifi] modify WifiInfo in-place failed: $e")
                }
            }
            return@hookAllMethods currentResult
        }
        logWifi("[SysWifi] WifiServiceImpl.getConnectionInfo hooked")
    } catch (e: Throwable) {
        logWifi("[SysWifi] hook getConnectionInfo failed: $e")
    }

    // =========================================================================
    // 2.1 WifiScanningServiceImpl：拦截通过 WifiScanner.getSingleScanResults 获取热点的系统定位/反作弊 SDK
    // =========================================================================
    try {
        // 扫描服务与 WifiServiceImpl 在同一个 APEX 里，优先用它的 ClassLoader
        val scannerClass = SystemClassLocator.locate(
            SystemComponent.WIFI_SCANNER_SERVICE, wifiServiceClass.classLoader ?: classLoader,
            extraLoaders = listOf(classLoader)
        )
        if (scannerClass != null && hookedCallbackClasses.putIfAbsent(scannerClass, true) == null) {
            val singleScanMethods = arrayOf("getSingleScanResults")
            for (mName in singleScanMethods) {
                XposedHelpers.hookAllMethods(scannerClass, mName) { chain, _ ->
                    val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    if (!config.optBoolean("active", false)) {
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)
                    if (!isTarget) {
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                    val mockWifi = config.optBoolean("mock_wifi", true)
                    if (!mockWifi) {
                        // 与 getScanResults 一致：mock_wifi=false 时透传真实单次扫描结果，
                        // 不再返回空列表（空列表会清零目标 App 的网络环境，触发"无法连接网络"误判）
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                    val fakeList = java.util.ArrayList<Any>()
                    val scanResultClass = XposedHelpers.findClass("android.net.wifi.ScanResult", classLoader)
                    val baseTimestamp = android.os.SystemClock.elapsedRealtimeNanos()
                    val rng = Random()
                    val lat = config.optDouble("lat", 0.0)
                    val lng = config.optDouble("lng", 0.0)
                    // 种子加进程级随机盐（B43-F1，与 WifiScanResultHooker 同款）：纯坐标种子在同一
                    // 伪造坐标下跨扫描/跨设备/跨用户生成完全相同的 SSID/BSSID 序列，零熵指纹
                    val seed = ((lat * 100000).toLong() xor (lng * 100000).toLong()) xor rng.nextLong()
                    val random = Random(seed)
                    // IE 数组类每轮查找一次，用于在公共函数补的空数组里放入一个
                    // id=0、bytes=SSID 的 IE 元素（RCI 查找在公共函数内完成）
                    val ieClass = XposedHelpers.findClassIfExists("android.net.wifi.ScanResult\$InformationElement", classLoader)
                    for (i in 0 until 5) {
                        val fakeScanResult = XposedHelpers.newInstance(scanResultClass)
                        val ssidText = "WIFI_${random.nextInt(9000) + 1000}"
                        XposedHelpers.setObjectField(fakeScanResult, "SSID", ssidText)
                        // UTF-8 SSID bytes 字段（B41-F3/B43-X1）：API 33+ 的 getWifiSsid() 读 bytes
                        // 而不是 SSID 字符串。WifiSsid#fromBytes 需要 API 33（lint NewApi）：反射
                        // 调用绕过编译期引用，API<33 设备上字段写入失败静默跳过（catch Throwable）
                        try {
                            val wifiSsid = Class.forName("android.net.wifi.WifiSsid")
                                .getDeclaredMethod("fromBytes", ByteArray::class.java)
                                .invoke(null, ssidText.toByteArray(Charsets.UTF_8))
                            XposedHelpers.setObjectField(fakeScanResult, "wifiSsid", wifiSsid)
                        } catch (_: Throwable) {}
                        // BSSID 首字节强制本地管理位 (b0 and 0xFE) or 0x02（B43-F1）：随机 MAC 不再是
                        // 全局组播/厂商 OUI 形态；与主路径/WifiStateHooker 同口径
                        val b0 = (random.nextInt(256) and 0xFE) or 0x02
                        val bssid = String.format(
                            "%02x:%02x:%02x:%02x:%02x:%02x",
                            b0, random.nextInt(256), random.nextInt(256),
                            random.nextInt(256), random.nextInt(256), random.nextInt(256)
                        )
                        XposedHelpers.setObjectField(fakeScanResult, "BSSID", bssid)
                        XposedHelpers.setObjectField(fakeScanResult, "capabilities", "[WPA2-PSK-CCMP][ESS]")
                        XposedHelpers.setIntField(fakeScanResult, "level", -40 - random.nextInt(50))
                        val freq = if (random.nextBoolean()) 2412 else 5180
                        XposedHelpers.setIntField(fakeScanResult, "frequency", freq)
                        // wifiSsid + IE/RCI 补齐走公共函数 initScanResultCompatFields：
                        // IE 放一个 id=0、bytes=SSID 的元素（B41-F3/B43-X1：空列表在部分
                        // 定位 SDK 是"扫描记录损坏"信号），函数本体先建空数组，此处再补元素；
                        // 任一数组写入失败时 iesFilled/rciFilled 保持 false，如实降级记录
                        val compatFilled = initScanResultCompatFields(fakeScanResult, ssidText, classLoader)
                        var iesFilled = compatFilled
                        if (ieClass != null) {
                            try {
                                val ieArray = try {
                                    XposedHelpers.getObjectField(fakeScanResult, "informationElements")
                                } catch (_: Throwable) { null }
                                if (ieArray != null && ReflectArray.getLength(ieArray) > 0) {
                                    iesFilled = true
                                } else {
                                    val fresh = ReflectArray.newInstance(ieClass, 1)
                                    val ie = XposedHelpers.newInstance(ieClass)
                                    var ieFilled = false
                                    try { XposedHelpers.setIntField(ie, "id", 0); ieFilled = true } catch (_: Throwable) {}
                                    try { XposedHelpers.setObjectField(ie, "bytes", ssidText.toByteArray(Charsets.UTF_8)); ieFilled = true } catch (_: Throwable) {}
                                    ReflectArray.set(fresh, 0, ie)
                                    XposedHelpers.setObjectField(fakeScanResult, "informationElements", fresh)
                                    iesFilled = ieFilled
                                }
                            } catch (_: Throwable) {}
                        }
                        // radioChainInfos 空数组已由公共函数补齐；写入失败时如实降级记录（B41-F3）
                        var rciFilled = compatFilled
                        // ScanResult.timestamp 单位是微秒：baseTimestamp 是纳秒，整条换算 /1000
                        //（B41-F2/B43-X2，与主路径 getScanResults 及 WifiScanResultHooker/
                        // WifiStateHooker 兄弟路径同口径）
                        XposedHelpers.setLongField(fakeScanResult, "timestamp", (baseTimestamp - (rng.nextInt(500) * 1000L)) / 1000L)
                        fakeList.add(fakeScanResult)
                        if (!iesFilled || !rciFilled) {
                            // IE/RCI 写入失败时如实降级记录：不再在明知字段为 null 的情况下
                            // 打 "intercepted" 成功日志掩盖失效（B41-F3 复审）
                            logWifi("[SysWifi] getSingleScanResults fallback: IE filled=$iesFilled RCI filled=$rciFilled (classes null or field write rejected)")
                        }
                    }
                    logWifi("[SysWifi] WifiScanningServiceImpl.getSingleScanResults intercepted for ${explicitPkg ?: "caller"}")
                    return@hookAllMethods fakeList
                }
            }
            logWifi("[SysWifi] WifiScanningServiceImpl.getSingleScanResults hooked")
        }
    } catch (t: Throwable) {
        logWifi("[SysWifi] hook WifiScanningServiceImpl failed: $t")
    }
}

// =========================================================================
// 3. ConnectivityService：拦截现代应用通过 ConnectivityManager.getNetworkCapabilities 读取真实 Wi-Fi BSSID
// =========================================================================

@Volatile
internal var isConnectivityServiceHooked = false

private fun findConnectivityServiceClass(classLoader: ClassLoader): Class<*>? =
    // Android 12+ 的 ConnectivityService 在 tethering APEX 里
    SystemClassLocator.locate(
        SystemComponent.CONNECTIVITY_SERVICE, classLoader,
        threadKeywords = listOf("Connect", "Tether", "Net"),
        serviceNames = listOf("connectivity"),
        deepScan = true
    )

internal fun LocationHooker.hookSystemConnectivityService(classLoader: ClassLoader) {
    if (isConnectivityServiceHooked) return

    val connClass = findConnectivityServiceClass(classLoader)
    if (connClass != null) {
        installConnectivityHooks(connClass, connClass.classLoader ?: classLoader)
        isConnectivityServiceHooked = true
        logWifi("[SysWifi] Successfully hooked ConnectivityService on ${connClass.name}")
    }

    try {
        val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
        if (smClass != null) {
            XposedHelpers.hookAllMethods(smClass, "addService") { chain, _ ->
                val name = chain.args.firstOrNull { it is String } as? String
                if (name == "connectivity" && chain.args.size > 1) {
                    val service = chain.args[1]
                    if (service != null && !service.javaClass.name.contains("BinderProxy")) {
                        HookStatus.classFound(SystemComponent.CONNECTIVITY_SERVICE, service.javaClass, "ServiceManager.addService")
                        installConnectivityHooks(service.javaClass, service.javaClass.classLoader ?: classLoader)
                        isConnectivityServiceHooked = true
                        logWifi("[SysWifi] Captured $name from ServiceManager.addService: ${service.javaClass.name}")
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        }
    } catch (t: Throwable) {
        logWifi("[SysWifi] Hook ServiceManager for connectivity failed: $t")
    }
}

internal fun LocationHooker.installConnectivityHooks(connClazz: Class<*>, classLoader: ClassLoader) {
    if (hookedCallbackClasses.putIfAbsent(connClazz, true) != null) {
        return
    }
    isConnectivityServiceHooked = true

    val targetMethods = arrayOf("getNetworkCapabilities", "getDefaultNetworkCapabilitiesForUser", "getRedactedNetworkCapabilitiesForPackage")
    for (methodName in targetMethods) {
        try {
            XposedHelpers.hookAllMethods(connClazz, methodName) { chain, _ ->
                val currentResult = chain.proceed(chain.args.toTypedArray()) ?: return@hookAllMethods null
                val config = readConfig() ?: return@hookAllMethods currentResult
                if (!config.optBoolean("active", false)) return@hookAllMethods currentResult

                val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)
                if (!isTarget) return@hookAllMethods currentResult

                // 门控语义与 App 侧 ConnectivityHooker 一致：mock_wifi=false 时透传真实
                // NetworkCapabilities（含真实 WifiInfo）。旧语义无条件替换 mTransportInfo，
                // 把真实网络标识换成按坐标生成的假 SSID/BSSID，会让按 Wi-Fi 状态判网的目标
                // App 误判"无法连接网络"（真机复现），不能回退。
                if (!config.optBoolean("mock_wifi", true)) return@hookAllMethods currentResult

                try {
                    sanitizeNetworkCapabilities(currentResult, config, classLoader, explicitPkg)
                } catch (e: Throwable) {
                    logWifi("[SysWifi] sanitizeNetworkCapabilities failed: $e")
                }
                return@hookAllMethods currentResult
            }
            logWifi("[SysWifi] ConnectivityService.$methodName hooked on ${connClazz.name}")
        } catch (e: Throwable) {
            logWifi("[SysWifi] hook ConnectivityService.$methodName failed: $e")
        }
    }
}

private fun LocationHooker.sanitizeNetworkCapabilities(
    resultObj: Any,
    config: JSONObject,
    classLoader: ClassLoader,
    explicitPkg: String?
) {
    if (resultObj is Array<*>) {
        for (item in resultObj) {
            if (item != null) sanitizeSingleNetworkCapabilities(item, config, classLoader, explicitPkg)
        }
    } else {
        sanitizeSingleNetworkCapabilities(resultObj, config, classLoader, explicitPkg)
    }
}

private fun LocationHooker.sanitizeSingleNetworkCapabilities(
    nc: Any,
    config: JSONObject,
    classLoader: ClassLoader,
    explicitPkg: String?
) {
    val transportInfo = try {
        XposedHelpers.getObjectField(nc, "mTransportInfo")
    } catch (_: Throwable) {
        try { XposedHelpers.callMethod(nc, "getTransportInfo") } catch (_: Throwable) { null }
    } ?: return

    val isWifiInfo = transportInfo.javaClass.name.contains("WifiInfo") ||
            LocationHooker.hasTypeByName(transportInfo.javaClass, "android.net.wifi.WifiInfo")

    if (!isWifiInfo) return

    val wifiObj = config.optJSONObject("wifi_json")
    val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
    val connectedWifi = if (isConnected) wifiObj!!.optJSONObject("connectedWifi") else null

    val ssidVal: String
    val bssidVal: String
    val freqVal: Int
    val macAddressVal: String
    val linkSpeedVal: Int
    val levelVal: Int
    val networkIdVal: Int

    if (isConnected && connectedWifi != null) {
        val rawSsid = connectedWifi.optString("ssid", "")
        ssidVal = if (rawSsid.isEmpty() || rawSsid == "<unknown ssid>") "HOME_WIFI" else rawSsid
        bssidVal = connectedWifi.optString("bssid", "02:00:00:00:00:00")
        freqVal = connectedWifi.optInt("frequency", 2412)
        macAddressVal = connectedWifi.optString("macAddress", bssidVal)
        linkSpeedVal = connectedWifi.optInt("linkSpeed", 65)
        levelVal = connectedWifi.optInt("level", -65)
        networkIdVal = connectedWifi.optInt("networkId", 1)
    } else {
        // 种子加进程级随机盐（B43-F1）：纯坐标种子在同一坐标下跨设备/跨用户完全相同（零熵指纹）
        val lat = config.optDouble("lat", 0.0)
        val lng = config.optDouble("lng", 0.0)
        val seed = ((lat * 100000).toLong() xor (lng * 100000).toLong()) xor Random().nextLong()
        val random = Random(seed)
        bssidVal = String.format(
            "02:%02x:%02x:%02x:%02x:%02x",
            random.nextInt(256), random.nextInt(256),
            random.nextInt(256), random.nextInt(256), random.nextInt(256)
        )
        ssidVal = "WIFI_${random.nextInt(9000) + 1000}"
        freqVal = if (random.nextBoolean()) 2412 else 5180
        macAddressVal = bssidVal
        linkSpeedVal = 144
        levelVal = -50 - random.nextInt(20)
        networkIdVal = 1
    }

    var cleanWifiInfo: Any? = null
    try {
        val builderClass = XposedHelpers.findClassIfExists("android.net.wifi.WifiInfo\$Builder", classLoader)
        if (builderClass != null) {
            val builder = XposedHelpers.newInstance(builderClass)
            XposedHelpers.callMethod(builder, "setSsid", ssidVal.toByteArray(Charsets.UTF_8))
            XposedHelpers.callMethod(builder, "setBssid", bssidVal)
            XposedHelpers.callMethod(builder, "setRssi", levelVal)
            XposedHelpers.callMethod(builder, "setNetworkId", networkIdVal)
            cleanWifiInfo = XposedHelpers.callMethod(builder, "build")
            if (cleanWifiInfo != null) {
                try { XposedHelpers.setObjectField(cleanWifiInfo, "mMacAddress", macAddressVal) } catch (_: Throwable) {}
                try { XposedHelpers.setIntField(cleanWifiInfo, "mLinkSpeed", linkSpeedVal) } catch (_: Throwable) {}
                try { XposedHelpers.setIntField(cleanWifiInfo, "mFrequency", freqVal) } catch (_: Throwable) {}
            }
        }
    } catch (_: Throwable) {}

    val targetWifiInfo = if (cleanWifiInfo != null) {
        cleanWifiInfo
    } else {
        val copy = try {
            XposedHelpers.newInstance(transportInfo.javaClass, transportInfo)
        } catch (_: Throwable) {
            transportInfo
        }
        try {
            val wifiSsidClass = XposedHelpers.findClassIfExists("android.net.wifi.WifiSsid", classLoader)
            if (wifiSsidClass != null) {
                val wifiSsidObj = XposedHelpers.callStaticMethod(
                    wifiSsidClass,
                    "fromBytes",
                    ssidVal.toByteArray(Charsets.UTF_8)
                )
                if (wifiSsidObj != null) {
                    try { XposedHelpers.setObjectField(copy, "mWifiSsid", wifiSsidObj) } catch (_: Throwable) {}
                    try { XposedHelpers.callMethod(copy, "setSSID", wifiSsidObj) } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}

        try { XposedHelpers.setObjectField(copy, "mSSID", "\"$ssidVal\"") } catch (_: Throwable) {}
        try { XposedHelpers.setObjectField(copy, "mBSSID", bssidVal) } catch (_: Throwable) {}
        try { XposedHelpers.callMethod(copy, "setBSSID", bssidVal) } catch (_: Throwable) {}
        try { XposedHelpers.setObjectField(copy, "mMacAddress", macAddressVal) } catch (_: Throwable) {}
        try { XposedHelpers.setIntField(copy, "mRssi", levelVal) } catch (_: Throwable) {}
        try { XposedHelpers.setIntField(copy, "mLinkSpeed", linkSpeedVal) } catch (_: Throwable) {}
        try { XposedHelpers.setIntField(copy, "mFrequency", freqVal) } catch (_: Throwable) {}
        try { XposedHelpers.setIntField(copy, "mNetworkId", networkIdVal) } catch (_: Throwable) {}
        copy
    }

    try {
        XposedHelpers.setObjectField(nc, "mTransportInfo", targetWifiInfo)
        logWifi("[SysWifi] Sanitized ConnectivityService NetworkCapabilities.mTransportInfo for ${explicitPkg ?: "caller"} (SSID=$ssidVal, BSSID=$bssidVal)")
    } catch (e: Throwable) {
        logWifi("[SysWifi] Set mTransportInfo on NetworkCapabilities failed: $e")
    }
}
