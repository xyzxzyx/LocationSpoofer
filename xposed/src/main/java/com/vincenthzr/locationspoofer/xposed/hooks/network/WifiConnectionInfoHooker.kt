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
import kotlin.math.*
import io.github.libxposed.api.*
import org.json.JSONObject

// =============================================================================
// 统一共享取值：WifiInfo getter 钩子与 WifiManager.getConnectionInfo() 的
// 就地回填/两条 fake 构造路径共用同一套计算、默认值与空值归一化，消除
// "getter 派发 vs getConnectionInfo 就地回填"双轨口径分裂，保证同一 WifiInfo
// 对象上所有 getter 与字段/toString/parcel 序列化口径一致。
// =============================================================================

/** 匿名/未指定 MAC 统一口径（与 ConnectivityHooker/SystemWifiServiceHooker 家族一致） */
private const val WIFI_SPOOF_MAC_NONE = "02:00:00:00:00:00"

/** SSID 空值归一化统一口径：空/"<unknown ssid>" → HOME_WIFI（与家族一致，本文件原先离群） */
private const val WIFI_SPOOF_SSID_DEFAULT = "HOME_WIFI"

/** 连接态统一默认值族（与 ConnectivityHooker.kt:265-270、SystemWifiServiceHooker.kt:462-468 一致） */
private const val WIFI_SPOOF_RSSI_CONNECTED = -65
private const val WIFI_SPOOF_LINK_SPEED_CONNECTED = 65
private const val WIFI_SPOOF_FREQUENCY_CONNECTED = 2412
private const val WIFI_SPOOF_NETWORK_ID_CONNECTED = 1
private const val WIFI_SPOOF_WIFI_STANDARD_CONNECTED = 6

/** 断开态 AOSP WifiInfo 语义默认值 */
private const val WIFI_SPOOF_RSSI_DISCONNECTED = -127
private const val WIFI_SPOOF_INVALID = -1

/** 192.168.1.100 小端序；与 WifiStateHooker 的 DhcpInfo.ipAddress(0x6401A8C0) 同常量，
 *  保持 192.168.1.0/24 网段自洽 */
private const val WIFI_SPOOF_IP_ADDRESS = 0x6401A8C0

/**
 * 统一取值结果：getter 钩子与 getConnectionInfo 就地回填都从这里取数。
 */
internal class WifiSpoofValues(
    /** wifi_json 是否声明连接态（isConnected 且 connectedWifi 非空） */
    val connected: Boolean,
    /** getSSID() 返回形态：连接态为带引号 SSID，断开态为 "<unknown ssid>" */
    val ssid: String,
    /** 不含引号的纯 SSID：写 mWifiSsid（createFromAsciiEncoded）与 Builder.setSsid(byte[]) 用 */
    val ssidPlain: String,
    val bssid: String,
    val macAddress: String,
    val rssi: Int,
    val linkSpeed: Int,
    val frequency: Int,
    val networkId: Int,
    val wifiStandard: Int,
    val ipAddress: Int
)

/**
 * 从 wifi_json 计算统一伪造值（单一共享取值函数）。
 * - 连接态（isConnected 且 connectedWifi 非空）：优先 connectedWifi 各字段，缺失/空走
 *   统一默认值与空值归一化（ssid 空/"<unknown ssid>" → HOME_WIFI；bssid/macAddress
 *   缺失或空 → 02:00:00:00:00:00）；
 * - 断开态：AOSP WifiInfo 断开语义（RSSI -127 / 速率频段 networkId -1 / IP 0 / SSID unknown）。
 */
internal fun resolveWifiSpoofValues(wifiObj: JSONObject?): WifiSpoofValues {
    val connectedWifi = if (wifiObj?.optBoolean("isConnected", false) == true) {
        wifiObj.optJSONObject("connectedWifi")
    } else {
        null
    }
    if (connectedWifi == null) {
        return WifiSpoofValues(
            connected = false,
            ssid = "<unknown ssid>",
            ssidPlain = "",
            bssid = WIFI_SPOOF_MAC_NONE,
            macAddress = WIFI_SPOOF_MAC_NONE,
            rssi = WIFI_SPOOF_RSSI_DISCONNECTED,
            linkSpeed = WIFI_SPOOF_INVALID,
            frequency = WIFI_SPOOF_INVALID,
            networkId = WIFI_SPOOF_INVALID,
            wifiStandard = 0,
            ipAddress = 0
        )
    }
    val rawSsid = connectedWifi.optString("ssid", "")
    val ssidPlain =
        if (rawSsid.isEmpty() || rawSsid == "<unknown ssid>") WIFI_SPOOF_SSID_DEFAULT else rawSsid
    val bssid =
        connectedWifi.optString("bssid", WIFI_SPOOF_MAC_NONE).ifEmpty { WIFI_SPOOF_MAC_NONE }
    val macAddress =
        connectedWifi.optString("macAddress", WIFI_SPOOF_MAC_NONE).ifEmpty { WIFI_SPOOF_MAC_NONE }
    return WifiSpoofValues(
        connected = true,
        ssid = "\"$ssidPlain\"",
        ssidPlain = ssidPlain,
        bssid = bssid,
        macAddress = macAddress,
        rssi = connectedWifi.optInt("level", WIFI_SPOOF_RSSI_CONNECTED),
        linkSpeed = connectedWifi.optInt("linkSpeed", WIFI_SPOOF_LINK_SPEED_CONNECTED),
        frequency = connectedWifi.optInt("frequency", WIFI_SPOOF_FREQUENCY_CONNECTED),
        networkId = connectedWifi.optInt("networkId", WIFI_SPOOF_NETWORK_ID_CONNECTED),
        wifiStandard = connectedWifi.optInt("wifiStandard", WIFI_SPOOF_WIFI_STANDARD_CONNECTED),
        ipAddress = WIFI_SPOOF_IP_ADDRESS
    )
}

/**
 * WifiInfo 相关 getter（BSSID/SSID/RSSI 等）与 WifiManager.getConnectionInfo() 伪造。
 */
internal fun LocationHooker.hookWifiConnectionInfo(
    classLoader: ClassLoader,
    isCoreSystemProcess: Boolean = false
) {

    // 1. WifiInfo getter Hook
    try {
        val wifiInfoMethods = listOf(
            "getBSSID", "getMacAddress", "getSSID", "getNetworkId",
            "getRssi", "getLinkSpeed", "getFrequency", "getIpAddress",
            // API 29+/31+ 的对象/标准 getter：纳入同一共享取值口径，使同一对象上所有
            // getter（含 getWifiSsid/getWifiStandard）读到的都是共享逻辑的产物
            "getWifiSsid", "getWifiStandard"
        )
        for (method in wifiInfoMethods) {
            try {
                XposedHelpers.hookMethod(
                    "android.net.wifi.WifiInfo", classLoader, method
                ) { chain, method ->
                    val config =
                        readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
                    if (!config.optBoolean(
                            "active",
                            false
                        )
                    ) return@hookMethod chain.proceed(chain.args.toTypedArray())
                    // mock_wifi=false 时透传真实 WifiInfo 字段：
                    // 返回 02:00:00:00:00:00 / <unknown ssid> / -127 会让按 Wi-Fi 状态判网的
                    // App 直接显示"无法连接网络"（真机复现）
                    if (!config.optBoolean("mock_wifi", true)) {
                        return@hookMethod chain.proceed(chain.args.toTypedArray())
                    }
                    // 先执行原方法取真机值（不再无条件短路真实方法），再按共享 mock 状态派发：
                    // 仅当 mock 状态声明已连接（connectedWifi 存在）才派发伪造值；断开态走
                    // AOSP 断开语义默认值（IP else 0），不透传真机值——否则会出现
                    // "真实 IP/SSID 与 RSSI=-127/BSSID 全零并存"的自相矛盾对象
                    val real = chain.proceed(chain.args.toTypedArray())
                    val v = resolveWifiSpoofValues(config.optJSONObject("wifi_json"))
                    when (method.name) {
                        "getBSSID" -> v.bssid

                        "getMacAddress" -> v.macAddress

                        "getSSID" -> v.ssid

                        "getNetworkId" -> v.networkId

                        "getRssi" -> v.rssi

                        "getLinkSpeed" -> v.linkSpeed

                        "getFrequency" -> v.frequency

                        // 与 WifiStateHooker 的 DhcpInfo.ipAddress 同常量（192.168.1.0/24 自洽）；
                        // 断开态保持 AOSP 语义 else 0
                        "getIpAddress" -> v.ipAddress

                        "getWifiStandard" -> v.wifiStandard

                        "getWifiSsid" -> {
                            // API 29+：返回 WifiSsid 对象；与 getConnectionInfo 就地回填的
                            // mWifiSsid 同源（createFromAsciiEncoded(ssidPlain)）；
                            // 断开态 AOSP 语义为 null
                            if (!v.connected) null else try {
                                val wifiSsidClass = XposedHelpers.findClass(
                                    "android.net.wifi.WifiSsid", classLoader
                                )
                                XposedHelpers.findMethodExact(
                                    wifiSsidClass,
                                    "createFromAsciiEncoded",
                                    String::class.java
                                ).invoke(null, v.ssidPlain)
                            } catch (e: Throwable) {
                                null
                            }
                        }

                        else -> real
                    }
                }
            } catch (e: Throwable) { /* 部分方法在低版本可能不存在 */
            }
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }

    // 1b. WifiInfo.getSupplicantState()
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.WifiInfo", classLoader, "getSupplicantState"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            // mock_wifi=false 时透传真实状态（getSupplicantState 强制 DISCONNECTED
            // 会让 App 认为已断开 Wi-Fi）
            if (!config.optBoolean("mock_wifi", true)) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            val mockWifi = config.optBoolean("mock_wifi", true)
            val wifiObj = if (mockWifi) config.optJSONObject("wifi_json") else null
            val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
            try {
                val enumClass = XposedHelpers.findClass(
                    "android.net.wifi.SupplicantState", classLoader
                )
                val stateStr =
                    if (mockWifi && isConnected) "COMPLETED" else "DISCONNECTED"
                return@hookMethod enumClass.getField(stateStr).get(null)
            } catch (e: Throwable) { /* 忽略 */
            }
            return@hookMethod chain.proceed(chain.args.toTypedArray())
        }
    } catch (e: Throwable) { /* 忽略 */
    }

    // getConnectionInfo() — 返回伪造的 WifiInfo 对象
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.WifiManager", classLoader, "getConnectionInfo"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            // mock_wifi=false 时透传真实 WifiInfo：就地清零 BSSID/MAC/networkId/RSSI
            // 会让目标 App 的 Wi-Fi 可用性判断失败（真机复现：运动校园提示无法连接网络）
            if (!config.optBoolean("mock_wifi", true)) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            // 单一共享取值：与 WifiInfo getter 钩子同一套计算/默认值/空值归一化
            // （消除 getter 派发与就地回填的双轨口径分裂）
            val v = resolveWifiSpoofValues(config.optJSONObject("wifi_json"))

            val currentResult = chain.proceed(chain.args.toTypedArray())
            if (v.connected) {
                try {
                    if (currentResult != null) {
                        // 就地修改返回值以避免在 ColorOS 的 system_server 中发生 ClassCastException
                        try {
                            XposedHelpers.setObjectField(currentResult, "mSSID", v.ssid)
                        } catch (e: Throwable) {
                        }
                        try {
                            val wifiSsidClass = XposedHelpers.findClassIfExists(
                                "android.net.wifi.WifiSsid",
                                classLoader
                            )
                            if (wifiSsidClass != null) {
                                val createMethod = XposedHelpers.findMethodExact(
                                    wifiSsidClass,
                                    "createFromAsciiEncoded",
                                    String::class.java
                                )
                                val wifiSsid = createMethod.invoke(null, v.ssidPlain)
                                XposedHelpers.setObjectField(
                                    currentResult,
                                    "mWifiSsid",
                                    wifiSsid
                                )
                            }
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setObjectField(currentResult, "mBSSID", v.bssid)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setObjectField(currentResult, "mMacAddress", v.macAddress)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(currentResult, "mRssi", v.rssi)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(currentResult, "mFrequency", v.frequency)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(currentResult, "mLinkSpeed", v.linkSpeed)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(currentResult, "mNetworkId", v.networkId)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(currentResult, "mWifiStandard", v.wifiStandard)
                        } catch (e: Throwable) {
                        }
                        // mIpAddress 修复：此前全模块从未写入（rg 零命中），toString/parcel 序列化
                        // 走真实 mIpAddress，与 hook 后 getIpAddress() 的伪造值互相矛盾、真实 IP
                        // 可经序列化通道泄漏。序列化值必须与 getIpAddress() 一致
                        try {
                            XposedHelpers.setIntField(currentResult, "mIpAddress", v.ipAddress)
                        } catch (e: Throwable) {
                        }
                    } else {
                        if (isCoreSystemProcess) return@hookMethod currentResult

                        // Builder 路径（对标 ConnectivityHooker.kt:339-401 的成熟写法）
                        var builtWithBuilder = false
                        var builtInfo: Any? = null
                        try {
                            val builderClass = XposedHelpers.findClass(
                                "android.net.wifi.WifiInfo\$Builder",
                                classLoader
                            )
                            val builder = XposedHelpers.newInstance(builderClass)
                            // 各 builder 调用独立 try/catch：单个调用失败不中止整条 Builder 路径
                            try {
                                // WifiInfo.Builder.setSsid 只有 byte[] 签名（android-34/35/37）：
                                // 传 String 会在 invoke 期抛 IllegalArgumentException 使
                                // Builder 路径永久失效
                                XposedHelpers.callMethod(
                                    builder,
                                    "setSsid",
                                    v.ssidPlain.toByteArray(Charsets.UTF_8)
                                )
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.callMethod(builder, "setBssid", v.bssid)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.callMethod(builder, "setRssi", v.rssi)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.callMethod(builder, "setNetworkId", v.networkId)
                            } catch (e: Throwable) {
                            }
                            builtInfo = XposedHelpers.callMethod(builder, "build")
                            builtInfo?.let { info ->
                                // WifiInfo.Builder 上没有 setFrequency/setLinkSpeed：
                                // build() 成功后用 setIntField 补齐，字段集与就地路径/
                                // 反射兜底路径一致
                                try {
                                    XposedHelpers.setIntField(info, "mFrequency", v.frequency)
                                } catch (e: Throwable) {
                                }
                                try {
                                    XposedHelpers.setIntField(info, "mLinkSpeed", v.linkSpeed)
                                } catch (e: Throwable) {
                                }
                                try {
                                    XposedHelpers.setObjectField(info, "mMacAddress", v.macAddress)
                                } catch (e: Throwable) {
                                }
                                try {
                                    XposedHelpers.setIntField(info, "mWifiStandard", v.wifiStandard)
                                } catch (e: Throwable) {
                                }
                                try {
                                    XposedHelpers.setIntField(info, "mIpAddress", v.ipAddress)
                                } catch (e: Throwable) {
                                }
                            }
                            builtWithBuilder = builtInfo != null
                        } catch (e: Throwable) {
                            builtWithBuilder = false
                        }

                        val fakeWifiInfo = if (builtWithBuilder && builtInfo != null) {
                            builtInfo
                        } else {
                            val wifiInfoClass = XposedHelpers.findClass(
                                "android.net.wifi.WifiInfo",
                                classLoader
                            )
                            val info = XposedHelpers.newInstance(wifiInfoClass)
                            try {
                                XposedHelpers.setObjectField(info, "mSSID", v.ssid)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setObjectField(info, "mBSSID", v.bssid)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setObjectField(info, "mMacAddress", v.macAddress)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setIntField(info, "mRssi", v.rssi)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setIntField(info, "mFrequency", v.frequency)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setIntField(info, "mLinkSpeed", v.linkSpeed)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setIntField(info, "mNetworkId", v.networkId)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setIntField(info, "mWifiStandard", v.wifiStandard)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setIntField(info, "mIpAddress", v.ipAddress)
                            } catch (e: Throwable) {
                            }
                            info
                        }
                        return@hookMethod fakeWifiInfo
                    }
                } catch (e: Throwable) {
                }
            } else {
                // 断开态：与 getter 钩子共用同一套 AOSP 断开语义默认值（RSSI -127 /
                // 速率频段 networkId -1 / BSSID 与 MAC 02:00:00:00:00:00 / IP 0 / SSID unknown）
                if (currentResult != null) {
                    try {
                        // 断开态同时清掉 mSSID/mWifiSsid：wifi_json 是采集快照，设备真实
                        // 在连 Wi-Fi 时原对象字段残留真实 SSID，会经 toString/parcel 泄漏，
                        // 且与 getter 钩子派发的 "<unknown ssid>" 自相矛盾
                        XposedHelpers.setObjectField(currentResult, "mSSID", v.ssid)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setObjectField(currentResult, "mWifiSsid", null)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setObjectField(currentResult, "mBSSID", v.bssid)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setObjectField(currentResult, "mMacAddress", v.macAddress)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setIntField(currentResult, "mNetworkId", v.networkId)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setIntField(currentResult, "mRssi", v.rssi)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setIntField(currentResult, "mLinkSpeed", v.linkSpeed)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setIntField(currentResult, "mFrequency", v.frequency)
                    } catch (e: Throwable) {
                    }
                    try {
                        XposedHelpers.setIntField(currentResult, "mWifiStandard", v.wifiStandard)
                    } catch (e: Throwable) {
                    }
                    // 断开态序列化口径与 getIpAddress() 的 else 0 一致
                    try {
                        XposedHelpers.setIntField(currentResult, "mIpAddress", v.ipAddress)
                    } catch (e: Throwable) {
                    }
                } else {
                    if (isCoreSystemProcess) return@hookMethod currentResult
                    try {
                        val wifiInfoClass = XposedHelpers.findClass(
                            "android.net.wifi.WifiInfo",
                            classLoader
                        )
                        val fakeWifiInfo = XposedHelpers.newInstance(wifiInfoClass)
                        try {
                            XposedHelpers.setObjectField(fakeWifiInfo, "mSSID", v.ssid)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setObjectField(fakeWifiInfo, "mWifiSsid", null)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setObjectField(fakeWifiInfo, "mBSSID", v.bssid)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setObjectField(fakeWifiInfo, "mMacAddress", v.macAddress)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(fakeWifiInfo, "mNetworkId", v.networkId)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(fakeWifiInfo, "mRssi", v.rssi)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(fakeWifiInfo, "mLinkSpeed", v.linkSpeed)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(fakeWifiInfo, "mFrequency", v.frequency)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(fakeWifiInfo, "mWifiStandard", v.wifiStandard)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(fakeWifiInfo, "mIpAddress", v.ipAddress)
                        } catch (e: Throwable) {
                        }
                        return@hookMethod fakeWifiInfo
                    } catch (e: Throwable) {
                    }
                }
            }
            return@hookMethod currentResult
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }
}
