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
import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.utils.RouteEngine
import com.vincenthzr.locationspoofer.xposed.hooks.*
import java.lang.reflect.*
import kotlin.math.*
import io.github.libxposed.api.*
import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME

/**
 * 高德地图定位 SDK 深度拦截模块 (AMap Location SDK Hooker)
 *
 * 核心逻辑:
 * 1. AMapLocation 继承自 android.location.Location，其默认设计即为 GCJ-02 坐标系。
 * 2. 构造函数拦截：初始化即填充 GCJ-02 坐标与有效状态，防止初始 (0.0, 0.0) 泄露。
 * 3. 方法级拦截：getLatitude/getLongitude 强制返回 getCurrentSpoofedMotion("GCJ-02")。
 * 4. 回调拦截：对 AMapLocationClient.setLocationListener 注册的 AMapLocationListener 实例的
 *    onLocationChanged(AMapLocation) 进行拦截并注入最新 GCJ-02 坐标。
 * 5. 反作弊拦截：AMapLocationQualityReport 报告清零与 setMockEnable(true) 欺骗。
 */
internal fun LocationHooker.hookAMapSDK(classLoader: ClassLoader) {
    val amapLocClass = "com.amap.api.location.AMapLocation"
    val amapLocClazz = XposedHelpers.findClassIfExists(amapLocClass, classLoader)
    // AMapLocationClient 实例 → 上一次注册的监听器：同一 client 重复注册时移除旧实例防泄漏（B37-F2）
    val previousListenerByClient = java.util.concurrent.ConcurrentHashMap<Any, Any>()

    if (amapLocClazz != null && hookedCallbackClasses.putIfAbsent(amapLocClazz, true) == null) {
        try {
            // 1. 构造函数级拦截：确保任何实例创建时即具备 GCJ-02 经纬度
            try {
                XposedHelpers.hookAllConstructors(amapLocClazz) { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    // 自排除（B32-X2/B39-F12）：本应用自身构造的 AMapLocation 保持真实值
                    if (currentPackageName.substringBefore(":") == APP_PACKAGE_NAME) return@hookAllConstructors result
                    val amapLoc = chain.thisObject
                    if (amapLoc != null) {
                        val config = readConfig()
                        if (config != null && config.optBoolean("active", false)) {
                            val motion = getCurrentSpoofedMotion("GCJ-02")
                            if (motion != null) {
                                try { XposedHelpers.callMethod(amapLoc, "setLatitude", motion.lat) } catch (_: Throwable) {}
                                try { XposedHelpers.callMethod(amapLoc, "setLongitude", motion.lng) } catch (_: Throwable) {}
                                try { XposedHelpers.setDoubleField(amapLoc, "mLatitude", motion.lat) } catch (_: Throwable) {}
                                try { XposedHelpers.setDoubleField(amapLoc, "mLongitude", motion.lng) } catch (_: Throwable) {}
                                try { XposedHelpers.callMethod(amapLoc, "setLocationType", 1) } catch (_: Throwable) {}
                                try { XposedHelpers.callMethod(amapLoc, "setGpsAccuracyStatus", 1) } catch (_: Throwable) {}
                                try { XposedHelpers.callMethod(amapLoc, "setSatellites", config.optInt("satellite_count", 20).coerceIn(4, 32)) } catch (_: Throwable) {}
                            }
                        }
                    }
                    return@hookAllConstructors result
                }
            } catch (_: Throwable) {}

            // 2. Getter 方法级拦截
            XposedHelpers.hookAllMethods(amapLocClazz, "getLatitude") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPackageName.substringBefore(":") == APP_PACKAGE_NAME) return@hookAllMethods result
                val motion = getCurrentSpoofedMotion("GCJ-02")
                if (motion != null) {
                    result = motion.lat
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getLongitude") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPackageName.substringBefore(":") == APP_PACKAGE_NAME) return@hookAllMethods result
                val motion = getCurrentSpoofedMotion("GCJ-02")
                if (motion != null) {
                    result = motion.lng
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getAccuracy") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPackageName.substringBefore(":") == APP_PACKAGE_NAME) return@hookAllMethods result
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = getJitteredAccuracy()
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getSpeed") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPackageName.substringBefore(":") == APP_PACKAGE_NAME) return@hookAllMethods result
                val motion = getCurrentSpoofedMotion("GCJ-02")
                if (motion != null) {
                    result = motion.speed
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getBearing") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPackageName.substringBefore(":") == APP_PACKAGE_NAME) return@hookAllMethods result
                val motion = getCurrentSpoofedMotion("GCJ-02")
                if (motion != null) {
                    result = motion.bearing
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getSatellites") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = config.optInt("satellite_count", 20).coerceIn(4, 32)
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getGpsAccuracyStatus") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = 1
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getLocationType") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = 1 // 1: GPS 定位结果
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getAltitude") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getTime") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = System.currentTimeMillis()
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getErrorCode") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = 0 // 0: 定位成功
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "isMock") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = false
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "isFixLastLocation") { chain, _ ->
                var result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = false
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(amapLocClazz, "getMockData") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    return@hookAllMethods null
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            hookAddressFields(amapLocClazz, classLoader)
            XposedBridge.log("[LocationSpoofer] AMapLocation hooks installed on ${amapLocClazz.name}")
        } catch (e: Throwable) {
            XposedBridge.log("[LocationSpoofer] AMapLocation hook failed: $e")
        }
    }

    // 3. Hook AMapLocationClient 注册回调与质量报告
    val clientClazz = XposedHelpers.findClassIfExists(
        "com.amap.api.location.AMapLocationClient", classLoader
    )
    if (clientClazz != null) {
        try {
            XposedHelpers.hookAllMethods(clientClazz, "setLocationListener") { chain, _ ->
                val listener = chain.args.getOrNull(0)
                if (listener != null) {
                    try {
                        val listenerClazz = listener.javaClass
                        if (hookedCallbackClasses.putIfAbsent(listenerClazz, true) == null) {
                            try {
                                XposedHelpers.hookAllMethods(listenerClazz, "onLocationChanged") { innerChain, _ ->
                                    // 自排除（B32-X2/B39-F12）：本应用自身的 AMap 回调保持真实值
                                    if (currentPackageName.substringBefore(":") == APP_PACKAGE_NAME) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                                    val config = readConfig() ?: return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                                    if (!config.optBoolean("active", false) || innerChain.args.isEmpty()) return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                                    val amapLoc = innerChain.args[0] ?: return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                                    val motion = getCurrentSpoofedMotion("GCJ-02") ?: return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                                    try { XposedHelpers.callMethod(amapLoc, "setLatitude", motion.lat) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setLongitude", motion.lng) } catch (_: Throwable) {}
                                    try { XposedHelpers.setDoubleField(amapLoc, "mLatitude", motion.lat) } catch (_: Throwable) {}
                                    try { XposedHelpers.setDoubleField(amapLoc, "mLongitude", motion.lng) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setAccuracy", getJitteredAccuracy()) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setSpeed", motion.speed) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setBearing", motion.bearing) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setAltitude", RouteEngine.realisticAltitude(config, effectiveSessionNow(config))) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setTime", System.currentTimeMillis()) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setSatellites", config.optInt("satellite_count", 20).coerceIn(4, 32)) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setGpsAccuracyStatus", 1) } catch (_: Throwable) {}
                                    try { XposedHelpers.callMethod(amapLoc, "setLocationType", 1) } catch (_: Throwable) {}
                                    return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                                }
                            } catch (_: Throwable) {}
                        }
                        if (LocationHooker.hasTypeByName(listener.javaClass, "com.amap.api.location.AMapLocationListener")) {
                            // 同一 client 重复 setLocationListener（SDK stop→start 复用同一监听器除外）：
                            // 先移除该 client 之前捕获的旧实例再登记新实例，防止 capturedAMapListeners
                            // 无限增长（B37-F2 监听器泄漏）。按 client 实例映射记录上一次的监听器。
                            val client = chain.thisObject
                            val previous = previousListenerByClient[client]
                            if (previous != null && previous !== listener) {
                                capturedAMapListeners.remove(previous)
                            }
                            previousListenerByClient[client] = listener
                            capturedAMapListeners.addIfAbsent(listener)
                        }
                    } catch (_: Throwable) {}
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            // AMapLocationClient.onDestroy：注销时清理该 client 的捕获监听器（B37-F2）
            XposedHelpers.hookAllMethods(clientClazz, "onDestroy") { chain, _ ->
                val client = chain.thisObject
                previousListenerByClient.remove(client)?.let { capturedAMapListeners.remove(it) }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            XposedHelpers.hookAllMethods(clientClazz, "unRegisterLocationListener") { chain, _ ->
                val listener = chain.args.getOrNull(0)
                if (listener != null) {
                    capturedAMapListeners.remove(listener)
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            XposedHelpers.hookAllMethods(clientClazz, "getLastKnownLocation") { chain, _ ->
                val result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val motion = getCurrentSpoofedMotion("GCJ-02")
                    if (motion != null) {
                        val amapLoc = result ?: try {
                            val locCls = XposedHelpers.findClass("com.amap.api.location.AMapLocation", classLoader)
                            locCls.getConstructor(String::class.java).newInstance("gps")
                        } catch (_: Throwable) { null }
                        if (amapLoc != null) {
                            try { XposedHelpers.callMethod(amapLoc, "setLatitude", motion.lat) } catch (_: Throwable) {}
                            try { XposedHelpers.callMethod(amapLoc, "setLongitude", motion.lng) } catch (_: Throwable) {}
                            try { XposedHelpers.setDoubleField(amapLoc, "mLatitude", motion.lat) } catch (_: Throwable) {}
                            try { XposedHelpers.setDoubleField(amapLoc, "mLongitude", motion.lng) } catch (_: Throwable) {}
                            try { XposedHelpers.callMethod(amapLoc, "setLocationType", 1) } catch (_: Throwable) {}
                            try { XposedHelpers.callMethod(amapLoc, "setGpsAccuracyStatus", 1) } catch (_: Throwable) {}
                            try { XposedHelpers.callMethod(amapLoc, "setSatellites", config.optInt("satellite_count", 20).coerceIn(4, 32)) } catch (_: Throwable) {}
                            try { XposedHelpers.callMethod(amapLoc, "setRadius", getJitteredAccuracy()) } catch (_: Throwable) {}
                            return@hookAllMethods amapLoc
                        }
                    }
                }
                return@hookAllMethods result
            }

            XposedHelpers.hookAllMethods(clientClazz, "setMockEnable") { chain, _ ->
                val config = readConfig()
                // libxposed API 102 的 Chain.getArgs() 是不可变 List，
                // 必须复制成数组改写后经 proceed(Object[]) 传回，直接 args[0] = x 会抛
                // UnsupportedOperationException 并吞掉原调用
                val outArgs = chain.args.toTypedArray()
                if (config != null && config.optBoolean("active", false) && outArgs.isNotEmpty()) {
                    outArgs[0] = true
                }
                return@hookAllMethods chain.proceed(outArgs)
            }
        } catch (_: Throwable) {}
    }

    // 4. AMapLocationQualityReport 质量报告清零
    val reportClazz = XposedHelpers.findClassIfExists(
        "com.amap.api.location.AMapLocationQualityReport", classLoader
    )
    if (reportClazz != null) {
        try {
            XposedHelpers.hookAllMethods(reportClazz, "isWifiAble") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) true else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookAllMethods(reportClazz, "isInstalledHighDangerMockApp") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) false else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookAllMethods(reportClazz, "getGPSSatellites") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) config.optInt("satellite_count", 20).coerceIn(4, 32) else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookAllMethods(reportClazz, "getGPSStatus") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) 0 else chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }
}
