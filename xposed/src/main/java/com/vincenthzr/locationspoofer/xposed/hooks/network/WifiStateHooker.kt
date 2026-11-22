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

package com.vincenthzr.locationspoofer.xposed.hooks.network

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.xposed.hooks.*
import org.json.JSONObject
import java.lang.reflect.Array as ReflectArray
import kotlin.math.*
import io.github.libxposed.api.*

/**
 * Wi-Fi 开关状态 / 已配置网络 / DHCP / NetworkInfo / WifiScanner 相关伪造。
 */
internal fun LocationHooker.hookWifiState(
    classLoader: ClassLoader,
    isCoreSystemProcess: Boolean = false
) {

    // getWifiState()
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.WifiManager", classLoader, "getWifiState"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            val mockWifi = config.optBoolean("mock_wifi", true)
            if (mockWifi) {
                return@hookMethod 3 // 3 代表 Wi-Fi 已开启状态 (WIFI_STATE_ENABLED)
            }
            return@hookMethod chain.proceed(chain.args.toTypedArray())
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }

    // isWifiEnabled()
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.WifiManager", classLoader, "isWifiEnabled"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            val mockWifi = config.optBoolean("mock_wifi", true)
            // 与 getWifiState()（mock_wifi=true 时无条件报 WIFI_STATE_ENABLED）保持一致：
            // isWifiEnabled 在 mock 模式下恒 true。旧逻辑按 hasWifiData 返回 false 会与
            // "状态码=ENABLED + 扫描结果里有假热点"自相矛盾——Wi-Fi 开关关闭却扫得到热点
            // 物理上不可能，属于反检测特征；"已开启但未连接"才是真实设备常见状态。
            if (mockWifi) {
                return@hookMethod true
            }
            return@hookMethod chain.proceed(chain.args.toTypedArray())
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }

    // getConfiguredNetworks()
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.WifiManager", classLoader, "getConfiguredNetworks"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            // 只属于 Wi-Fi 伪造行为：mock_wifi=false 时透传真实网络列表，
            // 否则目标 App 眼里"无任何已配置网络"会直接判无网
            if (!config.optBoolean("mock_wifi", true)) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            // B43-F2：mock 模式下不再恒返回空列表——同族 hook
            //（WifiScanResultHooker/WifiConnectionInfoHooker/ConnectivityHooker）伪造出
            // isConnected=true + 假扫描列表 + CONNECTED/TYPE_WIFI 的已连接环境，"零配置 +
            // 已连接"自相矛盾是可检测的反检测特征。按 connectedWifi 合成至少一条与伪造
            // 连接一致（SSID/security/networkId）的 WifiConfiguration；合成失败或
            // wifi_json 无有效连接数据时透传真实已配置网络列表
            try {
                val wifiObj = config.optJSONObject("wifi_json")
                val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
                val connectedWifi =
                    if (isConnected) wifiObj!!.optJSONObject("connectedWifi") else null
                if (connectedWifi != null) {
                    val ssidVal = connectedWifi.optString("ssid", "")
                    val finalSsid =
                        if (ssidVal.isEmpty() || ssidVal == "<unknown ssid>") {
                            val bssidVal = connectedWifi.optString("bssid", "")
                            "WIFI_${bssidVal.takeLast(5).replace(":", "")}"
                        } else {
                            ssidVal
                        }
                    val cfgClass = XposedHelpers.findClass(
                        "android.net.wifi.WifiConfiguration",
                        classLoader
                    )
                    val cfg = XposedHelpers.newInstance(cfgClass)
                    XposedHelpers.setObjectField(cfg, "SSID", "\"$finalSsid\"")
                    // security 取扫描同款 capabilities（WifiScanResultHooker 的 fallback
                    // 同口径）：含 EAP 用 EAP，含 SAE/WPA 用 WPA2 变体，开放网络用
                    // " enhanced-open"（AOSP securityParamsToString 对 NONE 的写法）；
                    // 写失败保持 WifiConfiguration 默认 NONE
                    val caps = connectedWifi.optString("capabilities", "[WPA2-PSK-CCMP][ESS]")
                    val security = when {
                        caps.contains("EAP") && !caps.contains("PSK") && !caps.contains("SAE") -> "EAP"
                        caps.contains("SAE") -> "SAE"
                        caps.contains("WPA2") || caps.contains("WPA") || caps.contains("RSN") -> "WPA2"
                        else -> " enhanced-open"
                    }
                    try {
                        XposedHelpers.setObjectField(cfg, "securityParams", security)
                    } catch (e: Throwable) {
                    }
                    val networkId = connectedWifi.optInt("networkId", 1)
                    try {
                        XposedHelpers.setIntField(cfg, "networkId", networkId)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setIntField(cfg, "status", 0) // Status.CURRENT
                    } catch (e: Throwable) {
                    }
                    return@hookMethod java.util.ArrayList(listOf(cfg))
                }
            } catch (e: Throwable) {
                // 合成失败兜底透传，不留"零配置"特征
                XposedBridge.log("[LocationSpoofer] getConfiguredNetworks mock 合成失败: $e")
            }
            return@hookMethod chain.proceed(chain.args.toTypedArray())
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }

    // getDhcpInfo()
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.WifiManager", classLoader, "getDhcpInfo"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            // mock_wifi=false 时透传真实 DHCP（真实网关/DNS 被换成 192.168.1.x 会让按网关
            // 寻址的 SDK 请求全部失败）
            if (!config.optBoolean("mock_wifi", true)) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            try {
                val dhcpClass =
                    XposedHelpers.findClass("android.net.DhcpInfo", classLoader)
                val dhcp = XposedHelpers.newInstance(dhcpClass)
                XposedHelpers.setIntField(dhcp, "ipAddress", 0x6401A8C0.toInt())
                XposedHelpers.setIntField(
                    dhcp,
                    "gateway",
                    0x0101A8C0
                )     // 192.168.1.1
                XposedHelpers.setIntField(
                    dhcp,
                    "netmask",
                    0x00FFFFFF
                )     // 255.255.255.0
                XposedHelpers.setIntField(
                    dhcp,
                    "dns1",
                    0x0101A8C0
                )        // 192.168.1.1
                XposedHelpers.setIntField(dhcp, "dns2", 0x08080808)        // 8.8.8.8
                XposedHelpers.setIntField(dhcp, "serverAddress", 0x0101A8C0)
                return@hookMethod dhcp
            } catch (e: Throwable) { /* 忽略 */
            }
            return@hookMethod chain.proceed(chain.args.toTypedArray())
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }

    // 4. NetworkInfo.getExtraInfo()
    try {
        XposedHelpers.hookMethod(
            "android.net.NetworkInfo", classLoader, "getExtraInfo"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            // mock_wifi=false 时透传真实 extra info；返回 null 会让按 SSID 判网的 SDK 误判断网
            if (!config.optBoolean("mock_wifi", true)) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            val mockWifi = config.optBoolean("mock_wifi", true)
            // B43-F3：getExtraInfo 对进程内所有 NetworkInfo 实例统一生效，而
            // getAllNetworkInfo()/getNetworkInfo(Network) 两个重载全模块未 hook——经其拿到
            // 的真实 TYPE_MOBILE 实例会被无条件改写（有 connectedWifi 时蜂窝真实 APN 被换成
            // 假 SSID，否则 extraInfo 被置 null），按 extraInfo 判网/取 APN 的 SDK 得到与
            // 真实网络类型不一致的状态。伪造值只允许作用于 TYPE_WIFI 实例：
            // 优先调公开方法 getType()，失败再读 mNetworkType 字段（AOSP oreo 与
            // LineageOS 20/22 均为 private int mNetworkType；本模块 ConnectivityHooker.kt
            // 的 mNetworkType 写点同名字段）。类型读取失败一律 chain.proceed 兜底透传
            val thisObject = chain.thisObject ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            val networkType = try {
                XposedHelpers.callMethod(thisObject, "getType") as? Int
                    ?: XposedHelpers.getIntField(thisObject, "mNetworkType")
            } catch (e: Throwable) {
                try {
                    XposedHelpers.getIntField(thisObject, "mNetworkType")
                } catch (e2: Throwable) {
                    -1
                }
            }
            // ConnectivityManager.TYPE_WIFI == 1；-1 表示类型未知，不伪造
            if (networkType != 1) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            val wifiObj = if (mockWifi) config.optJSONObject("wifi_json") else null
            val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
            val connectedWifi =
                if (isConnected) wifiObj!!.optJSONObject("connectedWifi") else null
            if (connectedWifi != null) {
                return@hookMethod "\"${connectedWifi.optString("ssid", "HOME_WIFI")}\""
            } else {
                return@hookMethod null
            }
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }

    // 5. ScanResult.getInformationElements() 防御性 Hook (防止任何第三方或系统统计触发 NPE)
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.ScanResult",
            classLoader,
            "getInformationElements"
        ) { chain, _ ->
            val result = try {
                chain.proceed(chain.args.toTypedArray())
            } catch (e: Throwable) {
                null
            }
            return@hookMethod result ?: java.util.Collections.emptyList<Any>()
        }
    } catch (e: Throwable) {
    }

    // 6. WifiScanner Hook (仅针对普通 App 进程，系统核心进程不拦截避免干扰底层驱动状态机与 DCS)
    if (!isCoreSystemProcess) {
        try {
            val wifiScannerClass =
                XposedHelpers.findClassIfExists("android.net.wifi.WifiScanner", classLoader)
            if (wifiScannerClass != null) {
                // startScan(ScanSettings, ScanListener) 和重载
                XposedHelpers.hookAllMethods(wifiScannerClass, "startScan") { chain, method ->
                    val config =
                        readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    if (!config.optBoolean(
                            "active",
                            false
                        )
                    ) return@hookAllMethods chain.proceed(chain.args.toTypedArray())

                    // B43-F4：不取 lastOrNull 当 listener——startScan 存在尾参为 WorkSource
                    // 的公开重载 startScan(ScanSettings, ScanListener, WorkSource)（AOSP
                    // API26-31 均有），尾参不是 ScanListener 时对它回调 onResults 必抛
                    // NoSuchMethodException，被 catch 吞掉后 return null 会抑制真实扫描且真实
                    // listener 收不到任何回调、调用方只能等超时；尾参为 null 时同样误抑制。
                    // 改为遍历实参、按运行期反射加载的 WifiScanner$ScanListener 接口选取
                    // 实现了该接口的实参（WifiScanner 是 @SystemApi，公共 android.jar 不含
                    // 该类，编译期不可直接引用）；找不到 listener 或接口加载失败时透传真实扫描
                    val scanListenerInterface = try {
                        XposedHelpers.findClass(
                            "android.net.wifi.WifiScanner\$ScanListener",
                            classLoader
                        )
                    } catch (e: Throwable) {
                        null
                    }
                    if (scanListenerInterface == null) {
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                    val listener = chain.args.firstOrNull { arg ->
                        arg != null && scanListenerInterface.isInstance(arg)
                    } ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    val mockWifi = config.optBoolean("mock_wifi", true)
                    val wifiObj = if (mockWifi) config.optJSONObject("wifi_json") else null
                    if (mockWifi) {
                        // delivered 持有伪造成功的 ScanData[]；保持 null 即伪造失败，
                        // 统一落到 catch 后的 chain.proceed 透传真实扫描（B43-F4）
                        var delivered: Any? = null
                        try {
                            val scanResultClass = XposedHelpers.findClass(
                                "android.net.wifi.ScanResult",
                                classLoader
                            )
                            val baseTimestamp = android.os.SystemClock.elapsedRealtimeNanos()
                            val fakeList = java.util.ArrayList<Any>()

                            fun addFakeScanResult(wifi: org.json.JSONObject) {
                                val fakeScanResult = XposedHelpers.newInstance(scanResultClass)
                                val ssidVal = wifi.optString("ssid", "")
                                val bssidVal = wifi.optString("bssid", "")
                                val finalSsid =
                                    if (ssidVal.isEmpty() || ssidVal == "<unknown ssid>") {
                                        "WIFI_${bssidVal.takeLast(5).replace(":", "")}"
                                    } else {
                                        ssidVal
                                    }
                                XposedHelpers.setObjectField(fakeScanResult, "SSID", finalSsid)
                                XposedHelpers.setObjectField(fakeScanResult, "BSSID", bssidVal)
                                val level = wifi.optInt("level", -65)
                                XposedHelpers.setIntField(fakeScanResult, "level", level)
                                XposedHelpers.setIntField(
                                    fakeScanResult,
                                    "frequency",
                                    wifi.optInt("frequency", 2412)
                                )
                                XposedHelpers.setObjectField(
                                    fakeScanResult,
                                    "capabilities",
                                    wifi.optString("capabilities", "[WPA2-PSK-CCMP][ESS]")
                                )
                                // wifiSsid + IE/RCI 兼容字段统一走 initScanResultCompatFields
                                //（B41-F3/B43-X1 四条伪造路径同口径）：ColorOS / OxygenOS /
                                // HyperOS 统计组件读 null 数组抛 NPE 可致 system_server 崩溃
                                // 进安全模式，wifiSsid 供 API 29+ SDK getWifiSsid() 读 bytes；
                                // 写入失败静默降级
                                initScanResultCompatFields(fakeScanResult, finalSsid, classLoader)
                                try {
                                    val offsetNanos = (rng.nextInt(200_000) * 1000L)
                                    XposedHelpers.setLongField(
                                        fakeScanResult,
                                        "timestamp",
                                        (baseTimestamp - offsetNanos) / 1000
                                    )
                                } catch (e: Throwable) {
                                }
                                fakeList.add(fakeScanResult)
                            }

                        if (wifiObj != null) {
                            val isConnected = wifiObj.optBoolean("isConnected", false)
                            val connectedWifi =
                                if (isConnected) wifiObj.optJSONObject("connectedWifi") else null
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

                        if (fakeList.isEmpty()) {
                            // 无 wifi_json 兜底热点：进程级共享 rng + 按坐标派生随机盐（B43-F1），
                            // BSSID 首字节强制本地管理位 (b0 and 0xFE) or 0x02——随机全局组播/OUI
                            // 形态本身就是可检测特征（与 WifiScanResultHooker 同口径）
                            val lat = config.optDouble("lat", 0.0)
                            val lng = config.optDouble("lng", 0.0)
                            val seed = ((lat * 100000).toLong() xor (lng * 100000).toLong()) xor rng.nextLong()
                            val random = java.util.Random(seed)
                            for (i in 0 until 5) {
                                val fakeWifi = org.json.JSONObject()
                                fakeWifi.put("ssid", "WIFI_${random.nextInt(9000) + 1000}")
                                val b0 = (random.nextInt(256) and 0xFE) or 0x02
                                val bssid = String.format(
                                    "%02x:%02x:%02x:%02x:%02x:%02x",
                                    b0, random.nextInt(256), random.nextInt(256),
                                    random.nextInt(256), random.nextInt(256), random.nextInt(256)
                                )
                                fakeWifi.put("bssid", bssid)
                                fakeWifi.put("level", -40 - random.nextInt(50))
                                fakeWifi.put(
                                    "frequency",
                                    if (random.nextBoolean()) 2412 else 5180
                                )
                                fakeWifi.put("capabilities", "[WPA2-PSK-CCMP][ESS]")
                                addFakeScanResult(fakeWifi)
                            }
                        }

                        if (fakeList.isNotEmpty()) {
                            val scanResultArray = ReflectArray.newInstance(
                                scanResultClass,
                                fakeList.size
                            )
                            for (i in 0 until fakeList.size) {
                                ReflectArray.set(scanResultArray, i, fakeList[i])
                            }

                            // 构造 ScanData 对象（包含 ScanResult 数组）
                            val scanDataClass = XposedHelpers.findClass(
                                "android.net.wifi.WifiScanner\$ScanData",
                                classLoader
                            )
                            val fakeScanData = XposedHelpers.newInstance(
                                scanDataClass,
                                0,
                                0,
                                scanResultArray
                            )
                            val fakeScanDataArray =
                                ReflectArray.newInstance(scanDataClass, 1)
                            ReflectArray.set(fakeScanDataArray, 0, fakeScanData)

                            // 交付假数据数组；回调统一挪到构造全部成功之后进行（B43-F4），
                            // 构造中途抛异常时不会再对 listener 产生半截回调
                            delivered = fakeScanDataArray
                        } else {
                            val scanDataClass = XposedHelpers.findClass(
                                "android.net.wifi.WifiScanner\$ScanData",
                                classLoader
                            )
                            val emptyScanData = XposedHelpers.newInstance(
                                scanDataClass,
                                0,
                                0,
                                ReflectArray.newInstance(scanResultClass, 0)
                            )
                            val fakeScanDataArray =
                                ReflectArray.newInstance(scanDataClass, 1)
                            ReflectArray.set(fakeScanDataArray, 0, emptyScanData)
                            delivered = fakeScanDataArray
                        }
                    } catch (e: Throwable) {
                        // B43-F4：伪造路径上的任何反射异常（findClass/newInstance/setField）
                        // 都不再走"吞掉+抑制+断回调"路径——delivered 保持 null，落到下方
                        // chain.proceed 透传真实扫描，让原 listener 正常收到真实结果
                        XposedBridge.log("[LocationSpoofer] WifiScanner 伪造失败: $e")
                    }
                    val deliveredArray = delivered
                    if (deliveredArray != null) {
                        try {
                            // 伪造成功：主动回调 listener 把假数据塞回去
                            XposedHelpers.callMethod(
                                listener,
                                "onResults",
                                deliveredArray
                            )
                        } catch (e: Throwable) {
                            // 回调本身失败（签名差异等）同样透传真实扫描兜底，
                            // 不让调用方既收不到伪造结果也收不到真实结果
                            XposedBridge.log("[LocationSpoofer] WifiScanner onResults 回调失败: $e")
                            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                        }
                        return@hookAllMethods null
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                } else {
                    // mock_wifi=false：透传真实扫描结果，不注入空结果
                    // （空结果会让按周边 Wi-Fi 列表判网的 SDK / 校园网认证逻辑误判无网）
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
            }
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }
}

    XposedBridge.log("[LocationSpoofer] Wi-Fi environment hooks installed")
}
