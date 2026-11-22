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
 * Wi-Fi 环境伪造模块入口，以及 WifiManager.getScanResults() 扫描结果伪造。
 */
internal fun LocationHooker.hookWifiEnvironment(
    classLoader: ClassLoader,
    isCoreSystemProcess: Boolean = false
) {
    hookWifiScanResults(classLoader)
    hookWifiConnectionInfo(classLoader, isCoreSystemProcess)
    hookWifiState(classLoader, isCoreSystemProcess)
}

internal fun LocationHooker.hookWifiScanResults(classLoader: ClassLoader) {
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

    // Wi-Fi 扫描结果伪造 (getScanResults)
    try {
        XposedHelpers.hookMethod(
            "android.net.wifi.WifiManager", classLoader, "getScanResults"
        ) { chain, method ->
            val config = readConfig() ?: return@hookMethod chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean(
                    "active",
                    false
                )
            ) return@hookMethod chain.proceed(chain.args.toTypedArray())
            // mock_wifi=false 时透传真实周边扫描结果（返回空列表会让按周边 Wi-Fi 判网
            // 的 App / 校园网认证误判无网）
            if (!config.optBoolean("mock_wifi", true)) {
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            val fakeList = java.util.ArrayList<Any>()
            val mockWifi = config.optBoolean("mock_wifi", true)
            val wifiObj = if (mockWifi) config.optJSONObject("wifi_json") else null
            if (mockWifi) {
                try {
                    val scanResultClass =
                        XposedHelpers.findClass("android.net.wifi.ScanResult", classLoader)
                    val baseTimestamp = android.os.SystemClock.elapsedRealtimeNanos()

                    fun addFakeScanResult(wifi: org.json.JSONObject) {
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
                        XposedHelpers.setIntField(
                            fakeScanResult, "frequency",
                            wifi.optInt("frequency", 2412)
                        )
                        XposedHelpers.setObjectField(
                            fakeScanResult, "capabilities",
                            wifi.optString("capabilities", realCapabilities.random())
                        )
                        // wifiSsid + IE/RCI 兼容字段统一走 initScanResultCompatFields
                        //（B41-F3/B43-X1 四条伪造路径同口径）：ColorOS / OxygenOS / HyperOS
                        // 统计组件读 null 数组抛 NPE 可致 system_server 崩溃进安全模式，
                        // wifiSsid 供 API 29+ SDK getWifiSsid() 读 bytes；写入失败静默降级
                        initScanResultCompatFields(fakeScanResult, finalSsid, classLoader)
                        try {
                            val offsetNanos = (rng.nextInt(200_000) * 1000L)
                            XposedHelpers.setLongField(
                                fakeScanResult, "timestamp",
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
                        // 形态本身就是可检测特征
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
                            fakeWifi.put("frequency", if (random.nextBoolean()) 2412 else 5180)
                            fakeWifi.put("capabilities", "[WPA2-PSK-CCMP][ESS]")
                            addFakeScanResult(fakeWifi)
                        }
                    }
                } catch (e: Throwable) {
                    // 构造失败必须留痕（B43-F2）：静默吞掉会让 fakeList 为空走兜底路径，
                    // 排查时无任何线索
                    XposedBridge.log("[LocationSpoofer] getScanResults mock 构造失败: $e")
                }
            }
            // mock 构造失败或 fakeList 仍为空：回退 chain.proceed 透传真实结果并记日志（B43-F2/B43-F3），
            // 不再静默返回空/残缺列表清零目标 App 的 Wi-Fi 环境
            if (fakeList.isEmpty()) {
                XposedBridge.log("[LocationSpoofer] getScanResults mock produced no results; passing through real scan")
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
            return@hookMethod fakeList
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }
}
