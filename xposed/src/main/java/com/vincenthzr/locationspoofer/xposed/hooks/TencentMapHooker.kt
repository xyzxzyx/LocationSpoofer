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

/**
 * 腾讯地图定位 SDK (TencentLocation) 专项拦截
 */
internal fun LocationHooker.hookTencentSDK(classLoader: ClassLoader) {
    // 腾讯SDK已知的实现类名(按优先级排列)
    val implCandidates = listOf(
        "com.tencent.map.geolocation.internal.TencentLocationImpl",
        "com.tencent.map.geolocation.TencentLocationImpl",
        "com.tencent.tencentmap.mapsdk.map.model.TencentLocationImpl"
    )

    // 降级路径的实例来源：TencentLocationManager.requestLocationUpdates 捕获点。
    // 提前查找——阶段2 需要先判断有没有这个实例来源，再决定是否武装降级路径。
    val tencentManagerClass = XposedHelpers.findClassIfExists(
        "com.tencent.map.geolocation.TencentLocationManager", classLoader
    )

    // 阶段1: 尝试直接Hook已知实现类
    var hooked = false
    for (implClass in implCandidates) {
        val clazz = XposedHelpers.findClassIfExists(implClass, classLoader) ?: continue
        val alreadyHooked = hookedCallbackClasses.putIfAbsent(clazz, true) != null
        val count = if (alreadyHooked) 1 else hookTencentLocationClass(clazz, classLoader)
        if (count > 0) {
            hooked = true
            XposedBridge.log(
                "[LocationSpoofer] TencentLocation impl found: $implClass " +
                    if (alreadyHooked) "(already hooked)" else "($count methods hooked)"
            )
            break
        }
        // 类在但一个方法都没挂上（被混淆/改名）：不假装成功，继续试后续候选与降级路径
        XposedBridge.log("[LocationSpoofer] TencentLocation impl $implClass found but 0 methods hooked, trying next")
    }

    // 阶段2: 已知实现类名均不存在时的降级路径。
    // TencentLocation / TencentLocationListener 都是接口，接口方法全为 abstract，而
    // XposedHelpers.hookAllMethods 遍历 declaredMethods 并显式跳过 abstract（见
    // XposedHelpers.kt 的 hookAllMethods），在接口上 hook 恒挂 0 个钩子。原实现在这里
    // 对 listener 接口 hookAllMethods("onLocationChanged") 后无条件打印 installed，
    // 伪造静默失效。降级路径改为：依赖下方 TencentLocationManager.requestLocationUpdates
    // 捕获点拿到的运行期实例，对 listener / TencentLocation 的具体实现类挂钩
    // （hookTencentListenerClass / hookTencentLocationClass）；没有实例来源就如实报失败。
    if (!hooked) {
        val interfaceClazz = XposedHelpers.findClassIfExists(
            "com.tencent.map.geolocation.TencentLocation", classLoader
        )
        if (interfaceClazz != null && interfaceClazz.isInterface) {
            if (tencentManagerClass != null) {
                hooked = true
                XposedBridge.log(
                    "[LocationSpoofer] TencentLocation degraded mode armed: interface-only SDK, " +
                        "hooks deferred to TencentLocationManager.requestLocationUpdates capture"
                )
            } else {
                XposedBridge.log(
                    "[LocationSpoofer] TencentLocation fallback unavailable: interface-only SDK " +
                        "and no TencentLocationManager instance source, not hooked"
                )
            }
        } else if (interfaceClazz != null) {
            // 具体类（非接口）的 TencentLocation：只有真挂上方法才算 hooked
            val alreadyHooked = hookedCallbackClasses.putIfAbsent(interfaceClazz, true) != null
            val count = if (alreadyHooked) 1 else hookTencentLocationClass(interfaceClazz, classLoader)
            if (count > 0) {
                hooked = true
                XposedBridge.log("[LocationSpoofer] TencentLocation concrete class hooked on ${interfaceClazz.name} ($count methods)")
            } else {
                XposedBridge.log("[LocationSpoofer] TencentLocation hook failed: no concrete methods on ${interfaceClazz.name}")
            }
        }
    }

    if (!hooked) {
        XposedBridge.log("[LocationSpoofer] TencentLocation SDK not found, skipped")
    }

    // 捕获 Listener 实例：既供主动推送（capturedTencentListeners），也是降级路径唯一的
    // 实例来源——捕获到实例后对其运行期具体实现类补挂钩。
    if (tencentManagerClass != null && hookedCallbackClasses.putIfAbsent(tencentManagerClass, true) == null) {
        try {
            XposedHelpers.hookAllMethods(
                tencentManagerClass,
                "requestLocationUpdates"
            ) { chain, method ->
                // 监听器通常是第二个参数，但我们会查找任何实现了监听器接口的参数
                for (arg in chain.args) {
                    if (arg != null) {
                        try {
                            if (LocationHooker.hasTypeByName(
                                    arg.javaClass,
                                    "com.tencent.map.geolocation.TencentLocationListener"
                                )
                            ) {
                                capturedTencentListeners.addIfAbsent(arg)
                                // 降级路径核心：listener 接口上 hookAllMethods 恒挂 0（方法全
                                // abstract），必须在运行期具体实现类上挂 onLocationChanged
                                try {
                                    hookTencentListenerClass(arg.javaClass, classLoader)
                                } catch (_: Throwable) {
                                }
                            }
                        } catch (e: Throwable) {
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (e: Throwable) {
        }
    }
}

/**
 * 对TencentLocation的具体实现类进行方法Hook
 *
 * @return 实际挂上的方法数（核心 getter + provider/accuracy/isMockGps，不含地址字段）；
 *         0 表示该类上没有可挂的具体方法——调用方据此判断是否真的挂钩成功，不得假装成功
 */
internal fun LocationHooker.hookTencentLocationClass(clazz: Class<*>, classLoader: ClassLoader): Int {
    var handleCount = 0
    try {
        // hookAllMethods: 不管方法签名如何变化,只要方法名匹配就Hook
        handleCount += XposedHelpers.hookAllMethods(clazz, "getLatitude") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val motion = getCurrentSpoofedMotion("GCJ-02")
            if (motion != null) {
                result = motion.lat
            }
            return@hookAllMethods result
        }.size
        handleCount += XposedHelpers.hookAllMethods(clazz, "getLongitude") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val motion = getCurrentSpoofedMotion("GCJ-02")
            if (motion != null) {
                result = motion.lng
            }
            return@hookAllMethods result
        }.size
        handleCount += XposedHelpers.hookAllMethods(clazz, "getSpeed") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                val motion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))
                result = motion.speed
            }
            return@hookAllMethods result
        }.size
        handleCount += XposedHelpers.hookAllMethods(clazz, "getBearing") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                val motion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))
                result = motion.bearing
            }
            return@hookAllMethods result
        }.size
        handleCount += XposedHelpers.hookAllMethods(clazz, "getTime") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = System.currentTimeMillis()
            }
            return@hookAllMethods result
        }.size
    } catch (e: Throwable) {
        XposedBridge.log("[LocationSpoofer] TencentLocation class hook failed: $e")
        return handleCount
    }

    // 动态保留网络定位提供者标识，避免室内强行返回GPS引发风控检测
    try {
        handleCount += XposedHelpers.hookAllMethods(clazz, "getProvider") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                val originalProvider = result as? String ?: "gps"
                // 腾讯地图SDK的定位提供者通常也是"gps"或者"network"
                if (originalProvider == "network" || originalProvider.contains(
                        "wifi",
                        ignoreCase = true
                    )
                ) {
                    result = originalProvider
                } else {
                    result = "gps" // 默认强制修改为GPS定位
                }
            }
            return@hookAllMethods result
        }.size
    } catch (e: Throwable) { /* 忽略 */
    }

    try {
        handleCount += XposedHelpers.hookAllMethods(clazz, "getAccuracy") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = getJitteredAccuracy()
            }
            return@hookAllMethods result
        }.size
    } catch (e: Throwable) { /* 忽略 */
    }

    try {
        handleCount += XposedHelpers.hookAllMethods(clazz, "isMockGps") { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = 0
            }
            return@hookAllMethods result
        }.size
    } catch (e: Throwable) { /* 忽略 */
    }

    // 注入模拟的地址字符串，防止目标 App 抛出定位失败等空指针异常
    hookAddressFields(clazz, classLoader)

    // 按实际钩子数输出：0 钩子时如实报失败，不再无条件打印 installed
    if (handleCount > 0) {
        XposedBridge.log("[LocationSpoofer] TencentLocation hooks installed on ${clazz.name} ($handleCount methods)")
    } else {
        XposedBridge.log("[LocationSpoofer] TencentLocation hook failed: no concrete methods matched on ${clazz.name}")
    }
    return handleCount
}

/**
 * 对 TencentLocationListener 的运行期具体实现类挂 onLocationChanged 回调。
 *
 * 原实现（hookTencentLocationCallback）直接在 TencentLocationListener 接口上
 * hookAllMethods("onLocationChanged")：接口方法全为 abstract，XposedHelpers.hookAllMethods
 * 遍历 declaredMethods 并显式跳过 abstract，恒挂 0 个钩子却打印 installed，伪造静默失效。
 * 现改为由 TencentLocationManager.requestLocationUpdates 捕获点（hookTencentSDK 尾部）
 * 提供 listener 实例，对其 arg.javaClass 具体类挂钩（同 AMapHooker 对监听器的捕获后挂钩
 * 模式）；首次回调拿到 TencentLocation 实例时，再对其运行期具体实现类补挂读取侧 hook
 * （hookTencentLocationClass，延迟一拍）。
 *
 * @return 实际挂上的 onLocationChanged 重载数；0 表示该类没有可挂的具体方法
 */
internal fun LocationHooker.hookTencentListenerClass(listenerClass: Class<*>, classLoader: ClassLoader): Int {
    if (hookedCallbackClasses.putIfAbsent(listenerClass, true) != null) return 0
    val handles = try {
        XposedHelpers.hookAllMethods(listenerClass, "onLocationChanged") { chain, method ->
            val tencentLoc = chain.args.getOrNull(0)
            // 首次拿到 TencentLocation 运行期实例即补挂读取侧 hook（延迟一拍；不依赖会话
            // 是否已激活——回调可能先于会话激活到来，否则激活后读取侧 hook 仍缺失）。
            // 主动推送路径用的动态代理已自带伪造值，跳过。
            if (tencentLoc != null && !Proxy.isProxyClass(tencentLoc.javaClass) &&
                hookedCallbackClasses.putIfAbsent(tencentLoc.javaClass, true) == null
            ) {
                try {
                    hookTencentLocationClass(tencentLoc.javaClass, classLoader)
                } catch (_: Throwable) {
                }
            }
            if (tencentLoc == null) return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config == null || !config.optBoolean("active", false)) return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            val motion = getCurrentSpoofedMotion("GCJ-02") ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())

            // 通过反射直接写入TencentLocation实现类的经纬度字段
            try {
                XposedHelpers.callMethod(tencentLoc, "setLatitude", motion.lat)
            } catch (e: Throwable) {
                try {
                    XposedHelpers.setDoubleField(tencentLoc, "latitude", motion.lat)
                } catch (e2: Throwable) {
                    try {
                        XposedHelpers.setDoubleField(
                            tencentLoc,
                            "mLatitude",
                            motion.lat
                        )
                    } catch (e3: Throwable) {
                        try {
                            XposedHelpers.setDoubleField(
                                tencentLoc,
                                "a",
                                motion.lat
                            )
                        } catch (e4: Throwable) {
                        }
                    }
                }
            }
            try {
                XposedHelpers.callMethod(tencentLoc, "setLongitude", motion.lng)
            } catch (e: Throwable) {
                try {
                    XposedHelpers.setDoubleField(
                        tencentLoc,
                        "longitude",
                        motion.lng
                    )
                } catch (e2: Throwable) {
                    try {
                        XposedHelpers.setDoubleField(
                            tencentLoc,
                            "mLongitude",
                            motion.lng
                        )
                    } catch (e3: Throwable) {
                        try {
                            XposedHelpers.setDoubleField(
                                tencentLoc,
                                "b",
                                motion.lng
                            )
                        } catch (e4: Throwable) {
                        }
                    }
                }
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
    } catch (e: Throwable) {
        XposedBridge.log("[LocationSpoofer] TencentLocationListener hook failed on ${listenerClass.name}: $e")
        return 0
    }

    // 按实际钩子数输出：0 钩子时如实报失败，不再无条件打印 installed
    if (handles.isEmpty()) {
        XposedBridge.log("[LocationSpoofer] TencentLocationListener hook failed: no concrete onLocationChanged on ${listenerClass.name}")
    } else {
        XposedBridge.log("[LocationSpoofer] TencentLocationListener callback hook installed on ${listenerClass.name} (${handles.size} methods)")
    }
    return handles.size
}
