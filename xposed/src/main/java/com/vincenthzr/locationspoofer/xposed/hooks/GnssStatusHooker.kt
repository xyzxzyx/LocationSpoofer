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
import com.vincenthzr.locationspoofer.xposed.hooks.*
import java.lang.reflect.*
import kotlin.math.*
import io.github.libxposed.api.*

/**
 * GNSS 卫星状态与 NMEA 消息拦截模块
 */
/** GnssStatus 伪造不可用时只记一次日志，避免高频回调刷屏 */
private var gnssSpoofFailureLogged = false

internal fun LocationHooker.hookGnssStatus(classLoader: ClassLoader) {
    try {
        val locationManagerClazz =
            XposedHelpers.findClass("android.location.LocationManager", classLoader)

        // Hook 注册 GpsStatusListener
        try {
            XposedHelpers.hookAllMethods(
                locationManagerClazz,
                "addGpsStatusListener"
            ) { chain, method ->
                val listener = chain.args[0]
                if (listener != null) {
                    val clazz = listener.javaClass
                    if (hookedCallbackClasses.putIfAbsent(clazz, true) == null) {
                        try {
                            XposedHelpers.hookAllMethods(
                                clazz,
                                "onGpsStatusChanged"
                            ) { innerChain, innerMethod ->
                                return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (e: Throwable) {
            XposedBridge.log(e)
        }

        // Hook 注册 GnssStatusCallback
        try {
            XposedHelpers.hookAllMethods(
                locationManagerClazz,
                "registerGnssStatusCallback"
            ) { chain, method ->
                var callbackObj: Any? = null
                for (arg in chain.args) {
                    if (arg != null && LocationHooker.hasTypeByName(
                            arg.javaClass,
                            "android.location.GnssStatus\$Callback"
                        )
                    ) {
                        callbackObj = arg
                        break
                    }
                }
                if (callbackObj != null) {
                    val clazz = callbackObj.javaClass
                    if (hookedCallbackClasses.putIfAbsent(clazz, true) == null) {
                        try {
                            XposedHelpers.hookAllMethods(
                                clazz,
                                "onSatelliteStatusChanged"
                            ) { innerChain, innerMethod ->
                                val config = readConfig()
                                if (config != null && config.optBoolean("active", false)) {
                                    val count = config.optInt("satellite_count", 20)
                                    val enableJitter = config.optBoolean("enable_jitter", true)
                                    // API < 30 没有 Builder，只能在系统传入的对象上就地写字段；
                                    // 新 ROM（有 Builder）一律传 null，禁止改写系统共享的真实 GnssStatus
                                    val writeTarget =
                                        if (android.os.Build.VERSION.SDK_INT < 30) innerChain.args.firstOrNull() else null
                                    val spoofedStatus = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                                        classLoader = clazz.classLoader ?: classLoader,
                                        targetCount = count,
                                        enableJitter = enableJitter,
                                        fallbackOriginalObj = writeTarget
                                    )
                                    if (spoofedStatus != null) {
                                        // libxposed API 102 的 Chain.getArgs() 是不可变 List，
                                        // args[0] = x 会抛 UnsupportedOperationException 并吞掉原回调；
                                        // 必须复制成数组改写后经 proceed(Object[]) 传回
                                        val outArgs = innerChain.args.toTypedArray()
                                        outArgs[0] = spoofedStatus
                                        return@hookAllMethods innerChain.proceed(outArgs)
                                    }
                                    // 伪造不可用：抑制本次回调，让 App 保持上一帧伪造状态；
                                    // 透传真实卫星状态等于把真实位置线索原样交出去
                                    if (!gnssSpoofFailureLogged) {
                                        gnssSpoofFailureLogged = true
                                        XposedBridge.log("[GnssStatus] spoof unavailable, real status suppressed for this callback")
                                    }
                                    return@hookAllMethods null
                                }
                                return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (e: Throwable) {
            XposedBridge.log(e)
        }

        // Hook 注册 GnssMeasurementsCallback / GnssNavigationMessageCallback：
        // 原始伪距、多普勒频移、导航电文比 Location 更底层，一旦透传真实值出去，
        // 等于把真实卫星几何和真实运动状态原样暴露给 App，而我们又没有可靠办法
        // 伪造出跟模拟坐标/速度物理自洽的原始测量数据（错误的伪造比不投递更容易被识破）。
        // 所以这里不去碰注册方法本身的返回值（它在不同 API 级别有 void/boolean 两种签名，
        // 硬改返回值风险高），而是照搬上面 GnssStatusCallback 的思路：拿到回调实例后
        // 直接 Hook 它自己的 onXxxReceived，命中模拟状态时不调用 proceed，让真实数据在这里被吞掉。
        fun suppressRealCallbackWhenActive(callback: Any, vararg methodNames: String) {
            val clazz = callback.javaClass
            if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return
            for (methodName in methodNames) {
                try {
                    XposedHelpers.hookAllMethods(clazz, methodName) { innerChain, _ ->
                        val config = readConfig()
                        if (config != null && config.optBoolean("active", false)) {
                            return@hookAllMethods null
                        }
                        return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
                    }
                } catch (_: Throwable) {
                }
            }
        }

        try {
            XposedHelpers.hookAllMethods(
                locationManagerClazz,
                "registerGnssMeasurementsCallback"
            ) { chain, method ->
                val callback = chain.args.firstOrNull { arg ->
                    arg != null && LocationHooker.hasTypeByName(
                        arg.javaClass,
                        "android.location.GnssMeasurementsEvent\$Callback"
                    )
                }
                if (callback != null) {
                    suppressRealCallbackWhenActive(callback, "onGnssMeasurementsReceived", "onStatusChanged")
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (e: Throwable) {
            XposedBridge.log(e)
        }

        try {
            XposedHelpers.hookAllMethods(
                locationManagerClazz,
                "registerGnssNavigationMessageCallback"
            ) { chain, method ->
                val callback = chain.args.firstOrNull { arg ->
                    arg != null && LocationHooker.hasTypeByName(
                        arg.javaClass,
                        "android.location.GnssNavigationMessage\$Callback"
                    )
                }
                if (callback != null) {
                    suppressRealCallbackWhenActive(callback, "onGnssNavigationMessageReceived", "onStatusChanged")
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (e: Throwable) {
            XposedBridge.log(e)
        }

        // Hook LocationManager.getGpsStatus 以适配通过 LocationManager 直接拉取卫星的旧版 SDK
        try {
            XposedHelpers.hookAllMethods(
                locationManagerClazz,
                "getGpsStatus"
            ) { chain, method ->
                val result = chain.proceed(chain.args.toTypedArray())
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val count = config.optInt("satellite_count", 20)
                    val statusObj = result ?: chain.args.firstOrNull()
                    if (statusObj != null) {
                        try {
                            // enable_jitter 与 GnssStatus 通道同口径（B38-F2）
                            val satellites = GnssFastMockEngine.getOrCreateSpoofedGpsSatellites(
                                classLoader,
                                count,
                                config.optBoolean("enable_jitter", true)
                            )
                            XposedHelpers.setObjectField(statusObj, "mSatellites", satellites)
                        } catch (_: Throwable) {}
                    }
                }
                return@hookAllMethods result
            }
        } catch (_: Throwable) {
        }

        // Hook GpsStatus.getSatellites() 以适配像 DevCheck 这样的旧应用
        try {
            XposedHelpers.hookMethod(
                "android.location.GpsStatus",
                classLoader,
                "getSatellites"
            ) { chain, method ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val count = config.optInt("satellite_count", 20)
                    // enable_jitter 与 GnssStatus 通道同口径（B38-F2）
                    val enableJitter = config.optBoolean("enable_jitter", true)
                    return@hookMethod GnssFastMockEngine.getOrCreateSpoofedGpsSatellites(classLoader, count, enableJitter)
                }
                return@hookMethod chain.proceed(chain.args.toTypedArray())
            }
        } catch (e: Throwable) {
            XposedBridge.log(e)
        }

        XposedBridge.log("[LocationSpoofer] GnssStatus hooks installed (High-Performance Engine)")
    } catch (e: Throwable) {
        XposedBridge.log("[LocationSpoofer] GnssStatus hook failed: $e")
    }

    readConfig()
}

internal fun LocationHooker.createSpoofedGpsSatellites(classLoader: ClassLoader): Iterable<Any> {
    val config = readConfig()
    val count = config?.optInt("satellite_count", 20) ?: 20
    // enable_jitter 与 GnssStatus 通道同口径（B38-F2）
    val enableJitter = config?.optBoolean("enable_jitter", true) ?: true
    return GnssFastMockEngine.getOrCreateSpoofedGpsSatellites(classLoader, count, enableJitter)
}

