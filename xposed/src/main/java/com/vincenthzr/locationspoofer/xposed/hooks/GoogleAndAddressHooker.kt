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
import com.vincenthzr.locationspoofer.APP_PACKAGE_NAME
import com.vincenthzr.locationspoofer.utils.RouteEngine

/**
 * 在地图 SDK 的 Location 对象中注入地址/城市/省份等通用模拟值。
 * 当 WiFi/基站被模拟时，地图 SDK 的云端逆地理编码通常会失败，导致这些字段为空。
 * 返回 null 会导致目标 App (如钉钉、微信) 报“获取位置失败”。
 */
internal fun LocationHooker.hookAddressFields(clazz: Class<*>, classLoader: ClassLoader) {
    val stringMethods = arrayOf(
        "getCity",
        "getProvince",
        "getDistrict",
        "getAddress",
        "getAddrStr",
        "getCountry",
        "getNation",
        "getStreet",
        "getStreetNum",
        "getStreetNumber",
        "getStreetNo",
        "getCityCode",
        "getAdCode",
        "getPoiName",
        "getAoiName",
        "getTown",
        "getVillage",
        "getLocationDescribe"
    )
    for (methodName in stringMethods) {
        try {
            XposedHelpers.hookAllMethods(clazz, methodName) { chain, method ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (method !is Method) return@hookAllMethods result
                if (method.returnType != String::class.java) return@hookAllMethods result

                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val res = result as? String
                    if (res.isNullOrEmpty() || res.contains("Unknown", ignoreCase = true)) {
                        result = when (method.name) {
                            "getCity" -> cachedCity
                            "getProvince" -> cachedProvince
                            "getDistrict" -> cachedDistrict
                            "getAddress", "getAddrStr" -> cachedAddress
                            "getCountry", "getNation" -> cachedCountry
                            "getStreet" -> cachedStreet
                            "getStreetNum", "getStreetNumber", "getStreetNo" -> cachedStreetNum
                            "getCityCode" -> ""
                            "getAdCode" -> ""
                            "getPoiName" -> cachedPoiName
                            "getAoiName" -> cachedPoiName
                            "getTown" -> ""
                            "getVillage" -> ""
                            "getLocationDescribe" -> "在${cachedPoiName}附近"
                            else -> ""
                        }
                    }
                }
                return@hookAllMethods result
            }
        } catch (e: Throwable) { /* ignore */
        }
    }
}

/**
 * Google Play 服务定位 (FusedLocationProviderClient) 专项拦截。
 *
 * 上下文:
 * 除了国内几家地图 SDK，很多 App（包括 WebView 里跑的 H5 定位）实际用的是 Google Play 服务的
 * `FusedLocationProviderClient`，而不是原生 `LocationManager`。这条路径之前完全没有被 Hook 到。
 *
 * GMS ≥ 21 上 `FusedLocationProviderClient` 是纯抽象接口、`OnSuccessListener` 也是纯抽象接口，
 * `hookAllMethods` 只挂具体方法（XposedHelpers.hookAllMethods 跳过 abstract），直接挂类本身
 * 永远挂上 0 个方法。所以这里改成"入口捕获 + 按实例的具体类挂方法"（与 capturedLocationListeners
 * 的原生路径一致）：
 * 1. 优先 Hook `FusedLocationProviderClient.requestLocationUpdates`；类是接口挂不上时退到
 *    `LocationServices.getFusedLocationProviderClient` 工厂入口，捕获运行时客户端实例，再 Hook
 *    其具体类的 `requestLocationUpdates`——捕获 `LocationCallback` 并改写 `LocationResult`
 *    里包着的 `List<Location>`（用 LocationCopies 生成"按接收方"的伪造副本，不就地改写，
 *    同一个 result 对象还会交给其他订阅者/存进 last-known 缓存）。
 * 2. Hook `removeLocationUpdates`，注销时移出捕获列表。
 * 3. `getLastLocation()`/`getCurrentLocation()` 返回异步 `Task<Location>`：Task 的
 *    `addOnSuccessListener` 在抽象基类上全是 abstract（挂 0），改为 Hook 运行时实现类
 *    （zzw，混淆名漂移时依次尝试 zzd）的 `addOnSuccessListener` 入口捕获 `OnSuccessListener`
 *    实例（OnSuccessListener 是纯抽象接口，hook 它的 onSuccess 挂 0 个方法），再 Hook
 *    监听器具体类的 `onSuccess`，只在结果是 `Location` 时用
 *    applyFakeLocationFields 字段集改写按接收方的副本。
 * 挂载计数都会记进 HookStatus；关键入口挂 0 个方法时打失败日志而不是谎报成功。
 */
internal fun LocationHooker.hookGoogleFusedLocation(classLoader: ClassLoader) {
    var clientHookedCount = 0
    var taskHookedCount = 0
    try {
        val clientClazz = XposedHelpers.findClassIfExists(
            "com.google.android.gms.location.FusedLocationProviderClient", classLoader
        )

        // 1) 优先直接挂 FusedLocationProviderClient 的 requestLocationUpdates
        //    （GMS ≤ 20 具体类 / 部分旧版本抽象类）：返回实际挂上的方法数，0 表示没挂上。
        if (clientClazz != null) {
            clientHookedCount += hookFusedClientClass(clientClazz)
        }

        // 2) GMS ≥ 21 FusedLocationProviderClient 是纯抽象接口、hookAllMethods 挂 0 个方法：
        //    退到工厂入口 LocationServices.getFusedLocationProviderClient(Context)（具体静态方法），
        //    捕获运行时客户端实例（com.google.android.gms.internal.location.zzaz / 各版本具体类），
        //    再 Hook 具体类的 requestLocationUpdates。几个入口至少捕获到一个客户端实例才算装上。
        var capturedClient = 0
        try {
            val servicesClazz = XposedHelpers.findClassIfExists(
                "com.google.android.gms.location.LocationServices", classLoader
            )
            if (servicesClazz != null) {
                XposedHelpers.hookAllMethods(servicesClazz, "getFusedLocationProviderClient") { chain, _ ->
                    // 只 proceed 一次；工厂抛错就原样传播（吞掉返回 null 会让 App NPE）
                    val client = chain.proceed(chain.args.toTypedArray())
                    runCatching {
                        if (client != null && client.javaClass != clientClazz &&
                            hookedCallbackClasses.putIfAbsent(client.javaClass, true) == null
                        ) {
                            capturedClient++
                            hookFusedClientClass(client.javaClass)
                        }
                    }
                    return@hookAllMethods client
                }
            }
        } catch (_: Throwable) {}
        if (capturedClient == 0 && clientHookedCount == 0) {
            try {
                val fallbackClientClazz = XposedHelpers.findClassIfExists(
                    "com.google.android.gms.internal.location.zzaz", classLoader
                )
                if (fallbackClientClazz != null) clientHookedCount += hookFusedClientClass(fallbackClientClazz)
            } catch (_: Throwable) {}
        }

        if (clientClazz != null) {
            XposedHelpers.hookAllMethods(clientClazz, "removeLocationUpdates") { chain, _ ->
                for (arg in chain.args) {
                    if (arg != null) capturedFusedLocationCallbacks.remove(arg)
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        }

        // getLastLocation()/getCurrentLocation() 返回异步 Task<Location>。
        // OnSuccessListener 是纯抽象接口，hook 它自身的 onSuccess 挂 0 个方法（hookAllMethods
        // 跳过 abstract），改为 Hook Task 实现类的 addOnSuccessListener 入口捕获监听器实例，
        // 再 Hook 监听器具体类的 onSuccess。javap 实测 play-services-tasks 18.2.0（Gradle 缓存
        // 75cd018...）：抽象基类 Task 的 3 个 addOnSuccessListener 重载全是 abstract，而
        // hookAllMethods 只遍历 declaredMethods 且跳过 abstract → 挂 Task 基类恒为 0 命中；
        // 运行时实现类是 final class zzw extends Task，3 个 public final 的 concrete 重载可挂
        // （TaskCompletionSource 内部 new zzw，getLastLocation/getCurrentLocation 经它产出 Task）；
        // zzd implements zzq 是 Continuation 包装类，并不声明 addOnSuccessListener。
        // 混淆类名各版本会漂移，不写死单一名字：依次尝试已知实现名（zzw→zzd），以 hookAllMethods
        // 实际返回的 handles 非空为准决定用哪个入口（多个都挂无害，hookedCallbackClasses 已按
        // 监听器具体类去重）。
        for (taskImplName in arrayOf("com.google.android.gms.tasks.zzw", "com.google.android.gms.tasks.zzd")) {
            try {
                val taskImplClazz = XposedHelpers.findClassIfExists(taskImplName, classLoader) ?: continue
                val handles = XposedHelpers.hookAllMethods(taskImplClazz, "addOnSuccessListener") { chain, _ ->
                    val listener = chain.args.firstOrNull { it != null && LocationHooker.hasTypeByName(it.javaClass, "com.google.android.gms.tasks.OnSuccessListener") }
                    if (listener != null && hookedCallbackClasses.putIfAbsent(listener.javaClass, true) == null) {
                        try { hookSuccessListenerClass(listener.javaClass) } catch (_: Throwable) {}
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                taskHookedCount += handles.size
            } catch (_: Throwable) {
            }
        }
        if (taskHookedCount == 0) {
            XposedBridge.log("[LocationSpoofer] Google Task.addOnSuccessListener hook failed: no concrete overloads matched (Task 类未找到或全被裁剪), getLastLocation/onSuccess 路径未拦截")
        }

        if (clientHookedCount + capturedClient > 0) {
            XposedBridge.log(
                "[LocationSpoofer] Google FusedLocationProvider hooks installed (client methods=$clientHookedCount, capturedClients=$capturedClient, taskEntry=$taskHookedCount)"
            )
        } else {
            XposedBridge.log(
                "[LocationSpoofer] Google FusedLocationProvider hooks NOT installed: requestLocationUpdates/getFusedLocationProviderClient matched 0 concrete methods on this GMS version"
            )
        }
    } catch (e: Throwable) {
        XposedBridge.log("[LocationSpoofer] Google Play Services location not found, skipped: ${e.javaClass.simpleName}: ${e.message}")
        XposedBridge.log(e)
    }
}

/**
 * Hook 一个融合定位客户端具体类（requestLocationUpdates + removeLocationUpdates），
 * 返回实际挂上的方法数（0 = 该类上没匹配到任何具体方法）。
 */
private fun LocationHooker.hookFusedClientClass(clientClazz: Class<*>): Int {
    var hookedCount = 0
    try {
        val handles = XposedHelpers.hookAllMethods(clientClazz, "requestLocationUpdates") { chain, _ ->
            for (arg in chain.args) {
                if (arg == null) continue
                if (!LocationHooker.hasTypeByName(
                        arg.javaClass,
                        "com.google.android.gms.location.LocationCallback"
                    )
                ) continue
                capturedFusedLocationCallbacks.addIfAbsent(arg)
                val callbackClazz = arg.javaClass
                if (hookedCallbackClasses.putIfAbsent(callbackClazz, true) == null) {
                    try {
                        XposedHelpers.hookAllMethods(callbackClazz, "onLocationResult") { lChain, _ ->
                            val config = readConfig()
                            if (config != null && config.optBoolean("active", false) &&
                                currentPackageName.substringBefore(":") != APP_PACKAGE_NAME
                            ) {
                                val resultArg = lChain.args.getOrNull(0)
                                if (resultArg != null) {
                                    // 不就地改写：LocationResult 会被 GMS 内部缓存并派发给
                                    // 其他订阅者，这里生成"按接收方"的伪造副本再放行
                                    // （与 SystemLocationServiceHooker.acceptLocationChange 同款）。
                                    // 只在 try 里"算副本"，proceed 放 try 外——proceed 抛错被吞后
                                    // 再走兜底 proceed 会把回调重复派发一次。
                                    var fakeArgs: Array<Any?>? = null
                                    try {
                                        val motion = getCurrentSpoofedMotion("WGS-84")
                                        if (motion != null) {
                                            fakeArgs = LocationCopies.fakeArgs(
                                                lChain.args,
                                                motion,
                                                RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                                getJitteredAccuracy()
                                            )
                                        }
                                    } catch (_: Throwable) {}
                                    return@hookAllMethods lChain.proceed(fakeArgs ?: lChain.args.toTypedArray())
                                }
                            }
                            return@hookAllMethods lChain.proceed(lChain.args.toTypedArray())
                        }
                    } catch (_: Throwable) {}
                }
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
        hookedCount += handles.size
        if (hookedCount == 0) {
            XposedBridge.log(
                "[LocationSpoofer] ${clientClazz.name}.requestLocationUpdates matched 0 concrete methods (纯抽象类/接口), try capturing runtime client instance"
            )
        }
    } catch (e: Throwable) {
        XposedBridge.log("[LocationSpoofer] hook ${clientClazz.name}.requestLocationUpdates failed: $e")
    }
    return hookedCount
}

/**
 * Hook 一个 OnSuccessListener 具体类的 onSuccess，只在结果确实是 Location 时改写。
 * 字段集与 SystemHookUtils.applyFakeLocationFields 对齐（lat/lng/accuracy/speed/bearing/
 * altitude/time/elapsedRealtimeNanos）；改写的是"按接收方"的独立副本，原 Location 对象不动
 * （同一个对象还会进 GMS 的 lastLocation 缓存、交给其他监听器）。
 */
private fun LocationHooker.hookSuccessListenerClass(listenerClazz: Class<*>) {
    try {
        XposedHelpers.hookAllMethods(listenerClazz, "onSuccess") { chain, _ ->
            val result = chain.args.getOrNull(0)
            if (LocationHooker.hasTypeByName(result?.javaClass, "android.location.Location")) {
                val config = readConfig()
                if (config != null && config.optBoolean("active", false) &&
                    currentPackageName.substringBefore(":") != APP_PACKAGE_NAME
                ) {
                    val motion = getCurrentSpoofedMotion("WGS-84")
                    if (motion != null) {
                        // 只在 try 里"算副本"，proceed 放 try 外——proceed 抛错被吞后再走
                        // 兜底 proceed 会把 onSuccess 重复派发一次
                        var fakeLoc: Any? = null
                        try {
                            val copy = LocationCopies.copyLocation(result!!)
                            SystemHookUtils.applyFakeLocationFields(
                                copy, motion,
                                RouteEngine.realisticAltitude(config, effectiveSessionNow(config)),
                                getJitteredAccuracy()
                            )
                            fakeLoc = copy
                        } catch (_: Throwable) {}
                        if (fakeLoc != null) {
                            val args = chain.args.toTypedArray()
                            args[0] = fakeLoc
                            return@hookAllMethods chain.proceed(args)
                        }
                    }
                }
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
    } catch (e: Throwable) {
        XposedBridge.log("[LocationSpoofer] hook ${listenerClazz.name}.onSuccess failed: $e")
    }
}

// Wi-Fi 环境伪造 — 覆盖 WifiInfo / WifiManager / NetworkInfo
