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

/**
 * 基础网络连接状态拦截模块 (Connectivity Hooker)
 * 
 * 上下文:
 * 部分应用会检查当前的网络连接类型 (是走流量还是走 Wi-Fi)，来辅助判断定位环境。
 * 
 * 作用:
 * 拦截 ConnectivityManager，动态修改网络能力 (NetworkCapabilities)。
 * 例如将 TRANSPORT_WIFI 注入，使得某些应用 (如 DevCheck) 认为当前是在 Wi-Fi 环境中，
 * 以便配合其他的 Wi-Fi 伪造或屏蔽逻辑。
 */

internal fun LocationHooker.hookConnectivityLayer(
    classLoader: ClassLoader,
    isCoreSystemProcess: Boolean = false
) {
    val buildFakeNetworkInfo = fun(): Any? {
        try {
            val networkInfoClass =
                XposedHelpers.findClass("android.net.NetworkInfo", classLoader)
            val fakeNetworkInfo = XposedHelpers.newInstance(networkInfoClass, 1, 0, "WIFI", "")
            XposedHelpers.callMethod(fakeNetworkInfo, "setIsAvailable", true)
            try {
                val stateEnum =
                    XposedHelpers.findClass("android.net.NetworkInfo\$State", classLoader)
                XposedHelpers.setObjectField(
                    fakeNetworkInfo,
                    "mState",
                    stateEnum.getField("CONNECTED").get(null)
                )
            } catch (e: Throwable) { /* 忽略 */
            }
            try {
                val detailedStateEnum = XposedHelpers.findClass(
                    "android.net.NetworkInfo\$DetailedState",
                    classLoader
                )
                XposedHelpers.setObjectField(
                    fakeNetworkInfo,
                    "mDetailedState",
                    detailedStateEnum.getField("CONNECTED").get(null)
                )
            } catch (e: Throwable) { /* 忽略 */
            }
            return fakeNetworkInfo
        } catch (e: Throwable) {
            return null
        }
    }

    // 1. 强制让系统以为连着 Wi-Fi
    try {
        XposedHelpers.hookMethod(
            "android.net.ConnectivityManager",
            classLoader,
            "getActiveNetworkInfo"
        ) { chain, method ->
            val result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig() ?: return@hookMethod result
            if (!config.optBoolean("active", false)) return@hookMethod result
            if (config.optBoolean("mock_wifi", true)) {
                val wifiObj = config.optJSONObject("wifi_json")
                val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
                val hasWifiData = isConnected && wifiObj!!.optJSONObject("connectedWifi") != null
                if (hasWifiData) {
                    val currentInfo = result
                    // B42-F1：先读 chain.proceed 返回对象的 getType()——连接态改写此前无类型
                    // 门控，会把任意类型的 NetworkInfo 就地改写成 TYPE_WIFI，破坏类型语义。
                    // 与下方断开分支（type==1 门控）保持一致：仅当确为 TYPE_WIFI 才改写，
                    // 其它类型（TYPE_MOBILE/TYPE_ETHERNET 等）原样透传
                    val currentType = if (currentInfo != null) {
                        try {
                            XposedHelpers.callMethod(currentInfo, "getType") as Int
                        } catch (e: Throwable) {
                            -1
                        }
                    } else {
                        -1
                    }
                    if (currentInfo != null && currentType == 1) {
                        try {
                            XposedHelpers.callMethod(currentInfo, "setIsAvailable", true)
                            val stateEnum = XposedHelpers.findClass(
                                "android.net.NetworkInfo\$State",
                                classLoader
                            )
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mState",
                                stateEnum.getField("CONNECTED").get(null)
                            )
                            val detailedStateEnum = XposedHelpers.findClass(
                                "android.net.NetworkInfo\$DetailedState",
                                classLoader
                            )
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mDetailedState",
                                detailedStateEnum.getField("CONNECTED").get(null)
                            )
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mNetworkType",
                                1
                            ) // WIFI 类型 (TYPE_WIFI)
                            XposedHelpers.setObjectField(currentInfo, "mTypeName", "WIFI")
                        } catch (e: Throwable) {
                        }
                    } else if (currentInfo == null) {
                        // getActiveNetworkInfo 无请求类型参数，语义即“当前活动网络”；
                        // B42-F1 的按请求类型伪造约束只针对 getNetworkInfo(int)
                        if (isCoreSystemProcess) return@hookMethod result
                        val fakeInfo = buildFakeNetworkInfo()
                        if (fakeInfo != null) {
                            return@hookMethod fakeInfo
                        }
                    }
                } else {
                    // 如果用户要求模拟 Wi-Fi，但实际上数据库里没有 Wi-Fi 数据
                    // 我们需要向系统返回 Wi-Fi 断开的状态
                    val currentInfo = result
                    if (currentInfo != null) {
                        try {
                            val type = XposedHelpers.callMethod(currentInfo, "getType") as Int
                            if (type == 1) { // WIFI 类型 (TYPE_WIFI)
                                val stateEnum = XposedHelpers.findClass(
                                    "android.net.NetworkInfo\$State",
                                    classLoader
                                )
                                XposedHelpers.setObjectField(
                                    currentInfo,
                                    "mState",
                                    stateEnum.getField("DISCONNECTED").get(null)
                                )
                                // B42-F2：mState 与 mDetailedState 在 AOSP NetworkInfo 中相互
                                // 独立（isConnected() 读 mState，getDetailedState() 直接返回
                                // mDetailedState）。只写 mState 时，设备实际连着 Wi-Fi 的真实
                                // 返回对象 mDetailedState 仍是 CONNECTED，会出现
                                // isConnected()==false 而 getDetailedState()==CONNECTED 的
                                // 自相矛盾状态——与连接态分支成对写两字段的既有风格保持一致
                                val detailedStateEnum = XposedHelpers.findClass(
                                    "android.net.NetworkInfo\$DetailedState",
                                    classLoader
                                )
                                XposedHelpers.setObjectField(
                                    currentInfo,
                                    "mDetailedState",
                                    detailedStateEnum.getField("DISCONNECTED").get(null)
                                )
                                XposedHelpers.callMethod(currentInfo, "setIsAvailable", false)
                                return@hookMethod currentInfo
                            }
                        } catch (e: Throwable) {
                        }
                    }
                }
            }
            return@hookMethod result
        }
    } catch (e: Throwable) {
    }

    try {
        XposedHelpers.hookMethod(
            "android.net.ConnectivityManager",
            classLoader,
            "getNetworkInfo",
            Int::class.javaPrimitiveType!!
        ) { chain, method ->
            val result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig() ?: return@hookMethod result
            if (!config.optBoolean("active", false)) return@hookMethod result
            if (config.optBoolean("mock_wifi", true)) {
                val wifiObj = config.optJSONObject("wifi_json")
                val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
                val hasWifiData = isConnected && wifiObj!!.optJSONObject("connectedWifi") != null
                if (hasWifiData) {
                    // B42-F1：读取请求类型参数（此前从未读取）。
                    // ConnectivityManager.TYPE_WIFI == 1
                    val requestedType = (chain.args.getOrNull(0) as? Int) ?: -1
                    val currentInfo = result
                    // 先读返回对象的 getType()，仅当其为 TYPE_WIFI 且与请求类型一致时才改写
                    // 为 Wi-Fi 连接态；返回对象类型与请求类型不符、或非 Wi-Fi 一律透传不改写，
                    // 保持 getType()==请求类型 不变量
                    val currentType = if (currentInfo != null) {
                        try {
                            XposedHelpers.callMethod(currentInfo, "getType") as Int
                        } catch (e: Throwable) {
                            -1
                        }
                    } else {
                        -1
                    }
                    if (currentInfo != null && currentType == 1 && requestedType == 1) {
                        try {
                            XposedHelpers.callMethod(currentInfo, "setIsAvailable", true)
                            val stateEnum = XposedHelpers.findClass(
                                "android.net.NetworkInfo\$State",
                                classLoader
                            )
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mState",
                                stateEnum.getField("CONNECTED").get(null)
                            )
                            val detailedStateEnum = XposedHelpers.findClass(
                                "android.net.NetworkInfo\$DetailedState",
                                classLoader
                            )
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mDetailedState",
                                detailedStateEnum.getField("CONNECTED").get(null)
                            )
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mNetworkType",
                                1
                            ) // WIFI 类型 (TYPE_WIFI)
                            XposedHelpers.setObjectField(currentInfo, "mTypeName", "WIFI")
                        } catch (e: Throwable) {
                        }
                    } else if (currentInfo == null) {
                        // 仅当请求的就是 TYPE_WIFI 时才伪造连接态 Wi-Fi 信息；
                        // 其它请求类型（TYPE_MOBILE/TYPE_ETHERNET 等）一律返回原 result
                        //（含 null），不得伪造非请求类型的 WIFI 信息
                        if (requestedType == 1) {
                            if (isCoreSystemProcess) return@hookMethod result
                            val fakeInfo = buildFakeNetworkInfo()
                            if (fakeInfo != null) {
                                return@hookMethod fakeInfo
                            }
                        }
                    }
                } else {
                    // 如果用户要求模拟 Wi-Fi，但实际上数据库里没有 Wi-Fi 数据
                    // 我们需要向系统返回 Wi-Fi 断开的状态
                    val currentInfo = result
                    if (currentInfo != null) {
                        try {
                            val type = XposedHelpers.callMethod(currentInfo, "getType") as Int
                            if (type == 1) { // WIFI 类型 (TYPE_WIFI)
                                val stateEnum = XposedHelpers.findClass(
                                    "android.net.NetworkInfo\$State",
                                    classLoader
                                )
                                XposedHelpers.setObjectField(
                                    currentInfo,
                                    "mState",
                                    stateEnum.getField("DISCONNECTED").get(null)
                                )
                                // B42-F2：mState 与 mDetailedState 在 AOSP NetworkInfo 中相互
                                // 独立（isConnected() 读 mState，getDetailedState() 直接返回
                                // mDetailedState）。只写 mState 时，设备实际连着 Wi-Fi 的真实
                                // 返回对象 mDetailedState 仍是 CONNECTED，会出现
                                // isConnected()==false 而 getDetailedState()==CONNECTED 的
                                // 自相矛盾状态——与连接态分支成对写两字段的既有风格保持一致
                                val detailedStateEnum = XposedHelpers.findClass(
                                    "android.net.NetworkInfo\$DetailedState",
                                    classLoader
                                )
                                XposedHelpers.setObjectField(
                                    currentInfo,
                                    "mDetailedState",
                                    detailedStateEnum.getField("DISCONNECTED").get(null)
                                )
                                XposedHelpers.callMethod(currentInfo, "setIsAvailable", false)
                                return@hookMethod currentInfo
                            }
                        } catch (e: Throwable) {
                        }
                    }
                }
            }
            return@hookMethod result
        }
    } catch (e: Throwable) {
    }

    // 2. NetworkCapabilities 包含 WifiInfo
    try {
        XposedHelpers.hookMethod(
            "android.net.ConnectivityManager", classLoader,
            "getNetworkCapabilities",
            "android.net.Network"
        ) { chain, method ->
            val result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig() ?: return@hookMethod result
            if (!config.optBoolean("active", false)) return@hookMethod result
            if (!config.optBoolean("mock_wifi", true)) return@hookMethod result

            val nc = result ?: return@hookMethod result
            try {
                val wifiObj = config.optJSONObject("wifi_json")
                val isConnected = wifiObj?.optBoolean("isConnected", false) ?: false
                val firstWifi =
                    if (isConnected) wifiObj!!.optJSONObject("connectedWifi") else null
                if (firstWifi != null) {
                    val currentInfo = try {
                        XposedHelpers.getObjectField(nc, "mTransportInfo")
                    } catch (e: Throwable) {
                        null
                    }
                    val ssidVal = firstWifi.optString("ssid", "")
                    val finalSsid =
                        if (ssidVal.isEmpty() || ssidVal == "<unknown ssid>") "HOME_WIFI" else ssidVal
                    val bssidVal = firstWifi.optString("bssid", "02:00:00:00:00:00")
                    // B42-F7：频率必须先过 isValidSpoofWifiFrequency 校验才允许写入。导入 JSON
                    // 缺 frequency 字段会落库 0 并经 locationToJson/putEnvironment 原样进入
                    // 配置，若不校验，显式 0 会覆盖这里的 2412 缺省并直写 getFrequency() 可
                    // 观测。校验不通过（0/负数/越界/非本仓库认可频段）时置 -1 哨兵，三处
                    // mFrequency 写点统一经 writeFrequency 跳过写入，保持 WifiInfo 原值或
                    // 构造默认值，绝不写入非法频段值
                    val freqVal = firstWifi.optInt("frequency", 2412).let { f ->
                        if (isValidSpoofWifiFrequency(f)) f else -1
                    }
                    val macAddressVal = firstWifi.optString("macAddress", bssidVal)
                    val linkSpeedVal = firstWifi.optInt("linkSpeed", 65)
                    // B42-F8：wifiStandard 来源校验——同一库内不同来源记录的该字段值域混杂
                    //（导入缺字段落库显式 0=WIFI_STANDARD_UNKNOWN，与连接态自相矛盾；采集/
                    // 手动来源硬编码 4/6）。仅当 key 存在且值落在合法 WIFI_STANDARD_* 常量域
                    //（UNKNOWN=0, A=1, B=2, G=3, N=4, AC=5, AX=6, AD=7, BE=8）才采用；显式 0
                    // 与越界值置 -1 哨兵跳过写入，三处 mWifiStandard 写点统一经
                    // writeWifiStandard。key 缺失（无代际数据的裸配置）回退固定 6，保留既有
                    // 伪造行为、避免在其余身份字段全伪造时泄露真机 Wi-Fi 代际。
                    // 不做按 (bssid 前缀, frequency) 派生代际——OUI 不决定 802.11 代际，
                    // 同频段频率无法区分 11N/11AC/11AX，技术上不可靠（交叉评审结论）
                    val standardVal = if (firstWifi.has("wifiStandard")) {
                        val v = firstWifi.optInt("wifiStandard", 6)
                        if (v in 1..8) v else -1
                    } else {
                        6
                    }

                    // B42-F7/F8：三个写点（既有 WifiInfo 对象、WifiInfo.Builder 产物、
                    // 反射回退构造对象）统一走同一入口，由哨兵值决定是否写入
                    fun writeFrequency(target: Any) {
                        if (freqVal != -1) {
                            try {
                                XposedHelpers.setIntField(target, "mFrequency", freqVal)
                            } catch (e: Throwable) {
                            }
                        }
                    }

                    fun writeWifiStandard(target: Any) {
                        if (standardVal != -1) {
                            try {
                                XposedHelpers.setIntField(target, "mWifiStandard", standardVal)
                            } catch (e: Throwable) {
                            }
                        }
                    }

                    if (currentInfo != null && currentInfo.javaClass.name.contains("WifiInfo")) {
                        try {
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mSSID",
                                "\"$finalSsid\""
                            )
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
                                val wifiSsid = createMethod.invoke(null, finalSsid)
                                XposedHelpers.setObjectField(
                                    currentInfo,
                                    "mWifiSsid",
                                    wifiSsid
                                )
                            }
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setObjectField(currentInfo, "mBSSID", bssidVal)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setObjectField(
                                currentInfo,
                                "mMacAddress",
                                macAddressVal
                            )
                        } catch (e: Throwable) {
                        }
                        try {
                            writeFrequency(currentInfo)
                        } catch (e: Throwable) {
                        }
                        try {
                            XposedHelpers.setIntField(
                                currentInfo,
                                "mLinkSpeed",
                                linkSpeedVal
                            )
                        } catch (e: Throwable) {
                        }
                        try {
                            writeWifiStandard(currentInfo)
                        } catch (e: Throwable) {
                        }
                    } else {
                        if (isCoreSystemProcess) return@hookMethod result // 绝不要在 system_server 进程中创建伪造的 WifiInfo

                        val fakeWifiInfo: Any
                        var builtWithBuilder = false
                        var builtInfo: Any? = null
                        try {
                            val builderClass = XposedHelpers.findClass(
                                "android.net.wifi.WifiInfo\$Builder",
                                classLoader
                            )
                            val builder = XposedHelpers.newInstance(builderClass)
                            XposedHelpers.callMethod(builder, "setBssid", bssidVal)
                            try {
                                XposedHelpers.callMethod(
                                    builder,
                                    "setMacAddress",
                                    macAddressVal
                                )
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.callMethod(
                                    builder,
                                    "setSsid",
                                    finalSsid.toByteArray(Charsets.UTF_8)
                                )
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.callMethod(builder, "setNetworkId", 1)
                            } catch (e: Throwable) {
                            }
                            builtInfo = XposedHelpers.callMethod(builder, "build")

                            builtInfo?.let { info ->
                                try {
                                    writeFrequency(info)
                                } catch (e: Throwable) {
                                }
                                try {
                                    XposedHelpers.setIntField(
                                        info,
                                        "mLinkSpeed",
                                        linkSpeedVal
                                    )
                                } catch (e: Throwable) {
                                }
                                try {
                                    XposedHelpers.setObjectField(
                                        info,
                                        "mMacAddress",
                                        macAddressVal
                                    )
                                } catch (e: Throwable) {
                                }
                                try {
                                    writeWifiStandard(info)
                                } catch (e: Throwable) {
                                }
                            }

                            builtWithBuilder = true
                        } catch (e: Throwable) {
                        }

                        if (builtWithBuilder && builtInfo != null) {
                            fakeWifiInfo = builtInfo
                        } else {
                            val wifiInfoClass = XposedHelpers.findClass(
                                "android.net.wifi.WifiInfo",
                                classLoader
                            )
                            fakeWifiInfo = XposedHelpers.newInstance(wifiInfoClass)
                            try {
                                XposedHelpers.callMethod(fakeWifiInfo, "setBSSID", bssidVal)
                            } catch (e: Throwable) {
                                try {
                                    XposedHelpers.setObjectField(
                                        fakeWifiInfo,
                                        "mBSSID",
                                        bssidVal
                                    )
                                } catch (e2: Throwable) {
                                }
                                try {
                                    XposedHelpers.setObjectField(
                                        fakeWifiInfo,
                                        "mBssid",
                                        bssidVal
                                    )
                                } catch (e2: Throwable) {
                                }
                            }
                            try {
                                XposedHelpers.callMethod(
                                    fakeWifiInfo,
                                    "setMacAddress",
                                    macAddressVal
                                )
                            } catch (e: Throwable) {
                                try {
                                    XposedHelpers.setObjectField(
                                        fakeWifiInfo,
                                        "mMacAddress",
                                        macAddressVal
                                    )
                                } catch (e2: Throwable) {
                                }
                            }
                            try {
                                val wifiSsidClass = XposedHelpers.findClass(
                                    "android.net.wifi.WifiSsid",
                                    classLoader
                                )
                                val createMethod = XposedHelpers.findMethodExact(
                                    wifiSsidClass,
                                    "createFromAsciiEncoded",
                                    String::class.java
                                )
                                val wifiSsid = createMethod.invoke(null, finalSsid)
                                XposedHelpers.setObjectField(
                                    fakeWifiInfo,
                                    "mWifiSsid",
                                    wifiSsid
                                )
                            } catch (e: Throwable) {
                                try {
                                    XposedHelpers.setObjectField(
                                        fakeWifiInfo,
                                        "mSSID",
                                        "\"$finalSsid\""
                                    )
                                } catch (e2: Throwable) {
                                }
                            }
                            try {
                                XposedHelpers.setIntField(fakeWifiInfo, "mNetworkId", 1)
                            } catch (e: Throwable) {
                            }
                            try {
                                writeFrequency(fakeWifiInfo)
                            } catch (e: Throwable) {
                            }
                            try {
                                XposedHelpers.setIntField(
                                    fakeWifiInfo,
                                    "mLinkSpeed",
                                    linkSpeedVal
                                )
                            } catch (e: Throwable) {
                            }
                            try {
                                writeWifiStandard(fakeWifiInfo)
                            } catch (e: Throwable) {
                            }
                        }
                        XposedHelpers.setObjectField(nc, "mTransportInfo", fakeWifiInfo)
                    }

                    // 将 TRANSPORT_WIFI (1) 注入 NetworkCapabilities 中，以便 DevCheck 将其识别为 Wi-Fi
                    try {
                        val field = nc.javaClass.getDeclaredField("mTransportTypes")
                        field.isAccessible = true
                        val currentTypes = field.getLong(nc)
                        field.setLong(nc, currentTypes or (1L shl 1))
                    } catch (e: Throwable) {
                        try {
                            XposedHelpers.callMethod(nc, "addTransportType", 1)
                        } catch (e2: Throwable) {
                        }
                    }
                } else {
                    // 库中无 Wi-Fi 数据，移除 TransportInfo 以伪造非 Wi-Fi 环境
                    try {
                        XposedHelpers.setObjectField(nc, "mTransportInfo", null)
                    } catch (e: Throwable) {
                    }
                    XposedBridge.log("[LocationSpoofer] fakeWifiInfo: No wifi data, removed TransportInfo")
                }
            } catch (e: Throwable) {
                XposedBridge.log("[LocationSpoofer] fakeWifiInfo error: " + e.message)
            }
            return@hookMethod result
        }
    } catch (e: Throwable) { /* 忽略 */
    }

    // 3. NetworkInterface.getNetworkInterfaces()
    try {
        XposedHelpers.hookMethod(
            "java.net.NetworkInterface", classLoader, "getNetworkInterfaces"
        ) { chain, method ->
            val result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig() ?: return@hookMethod result
            if (!config.optBoolean("active", false)) return@hookMethod result
            // 过滤 wlan/p2p 接口属于 Wi-Fi 伪造行为：mock_wifi=false 时必须透传真实接口列表，
            // 否则目标 App 与第三方 SDK 枚举本地 IP 全部失败会误判"无网络"
            // （真机复现：运动校园点开始模拟后提示无法连接网络，而设备实际有网）
            if (!config.optBoolean("mock_wifi", true)) return@hookMethod result
            val enumResult = result as? java.util.Enumeration<*> ?: return@hookMethod result
            val filtered = java.util.Collections.list(enumResult).filter { iface ->
                val name = try {
                    (iface as java.net.NetworkInterface).name
                } catch (e: Throwable) {
                    ""
                }
                !name.startsWith("wlan") && !name.startsWith("p2p") && !name.startsWith(
                    "swlan"
                )
            }
            return@hookMethod java.util.Collections.enumeration(filtered)
        }
    } catch (e: Throwable) { /* 忽略 */
    }

    XposedBridge.log("[LocationSpoofer] Connectivity layer hooks installed")
}

/**
 * B42-F7：伪造 Wi-Fi 频率合法性校验。合法集合与本仓库唯一的频率→信道换算定义对齐
 * （core-data MacVendorHelper.frequencyToChannel，其单测明确断言 2473、5826、5950、
 * 7120 等频点返回 0）：
 * - 2.4GHz：2412..2472（信道 1..13）与 2484（信道 14）；2473..2483 无对应信道，非法；
 * - 5GHz：5170..5825（信道 34..165）；
 * - 6GHz：5955..7115 且 (freq-5950)%5==0（信道 1..233，Wi-Fi 6E/7 编号）。
 * 不采用 [2412,2497]/[5160,5985]/[5955,7115] 区间：其中 2473-2483、5160-5169、
 * 5826-5954、非 5 的倍数 6GHz 频点与 frequencyToChannel 换算冲突（例如 5958MHz、
 * 6001MHz 换算得信道 0；6000MHz 反而是合法信道 10——(6000-5950)%5==0），
 * 且 5160-5985 与 5955-7115 在 5955-5985 重叠，疑为笔误。
 * 校验不通过（含导入 JSON 缺字段落库产生的显式 0/负数/越界值）返回 false，
 * 调用方跳过 mFrequency 写入，保持 WifiInfo 原值或构造默认值。
 */
internal fun isValidSpoofWifiFrequency(freq: Int): Boolean {
    return freq == 2484 ||
        freq in 2412..2472 ||
        freq in 5170..5825 ||
        (freq in 5955..7115 && (freq - 5950) % 5 == 0)
}