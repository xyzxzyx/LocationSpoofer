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
import com.vincenthzr.locationspoofer.utils.SpoofedMotion
import com.vincenthzr.locationspoofer.utils.RouteEngine
import com.vincenthzr.locationspoofer.utils.SessionStartAnchor
import com.vincenthzr.locationspoofer.xposed.hooks.*
import java.lang.reflect.*
import kotlin.math.*
import io.github.libxposed.api.*
import org.json.JSONObject

/**
 * 基础定位框架拦截模块 (Base Location Hooker)
 * 
 * 上下文:
 * Android 系统的原生定位服务由 `android.location.LocationManager` 提供，包含 GPS 卫星状态 (GnssStatus)、
 * NMEA 报文 (底层 GPS 硬件输出的数据格式) 以及基础坐标。
 * 
 * 作用:
 * 本模块是位置伪造的核心，直接 Hook Android 原生系统的底层接口，从而对所有的 App 生效。
 * 关键部分解释:
 * 1. hookLocationAPIs: 拦截 LocationManager 的 requestLocationUpdates 等方法，不仅伪造坐标，
 *    还会使用 Ornstein-Uhlenbeck 随机过程增加自然的坐标抖动，并清除 Location 对象的 `isFromMockProvider` 标志，
 *    这是绕过绝大多数检测的关键。
 * 2. hookGnssStatus / createSpoofedGpsSatellites: 伪造卫星数据。如果只伪造坐标但不伪造天上的卫星，
 *    高德/百度SDK会轻易发现异常（坐标在变但搜不到卫星）。这里动态生成了一套信噪比(SNR)和仰角逼真的卫星阵列。
 * 3. NMEA 拦截: NMEA-0183 报文是底层 GPS 芯片吐出的串口数据，高级的地图 SDK 会直接解析 NMEA 而非 Location 对象，
 *    所以我们必须在此处把伪造的经纬度按照 NMEA 格式 (GPGGA, GPRMC 等) 重新编码并注入。
 */


/**
 * 会话起始锚定（见 [SessionStartAnchor]）：消除配置发布延迟被积分进路线开头——
 * 路线模式下，Hook 端首次读到新 start_timestamp 的时刻才作为第一帧位置的起点。
 */
internal val sessionStartAnchor = SessionStartAnchor()

/** 返回应传给 RouteEngine 的"有效当前时刻" */
internal fun effectiveSessionNow(config: JSONObject): Long =
    sessionStartAnchor.adjust(
        config.optLong("start_timestamp", 0L),
        System.currentTimeMillis(),
        config.optBoolean("is_route_mode", false)
    )

// ---------------------------------------------------------------- 同帧采样缓存
//
// 同一个 Location 对象的 getLatitude / getLongitude / getAccuracy 会在同一帧被多次调用，
// 若各自现场抽样，lat 与 lng 会来自两次不同的抖动步进（OU 随机游走），返回的 (lat, lng)
// 组合从未被同时采样过——真实 Location 的字段是不可变常量，这是纯内部矛盾。
// 这里按对象 + 坐标系 + TTL 窗口缓存一次抽样：窗口内的 lat / lng / accuracy 共享同一帧。

private const val FRAME_SAMPLE_TTL_MS = 200L

private val frameLock = Any()
private var frameOwner: Any? = null
private var frameSys: String? = null
private var frameAt: Long = 0L
private var frameMotion: SpoofedMotion? = null

private val accuracyLock = Any()
private var accuracyOwner: Any? = null
private var accuracyAt: Long = 0L
private var accuracyValue: Float = 0f

/** 该 Location 对象在 TTL 内返回同一份抽样；缺省坐标系不同则各自抽样 */
internal fun LocationHooker.cachedMotionFor(thisObj: Any?, defaultSystem: String): SpoofedMotion? {
    val now = System.currentTimeMillis()
    synchronized(frameLock) {
        if (thisObj != null && frameOwner === thisObj && frameSys == defaultSystem &&
            now - frameAt < FRAME_SAMPLE_TTL_MS
        ) {
            return frameMotion
        }
    }
    val motion = getCurrentSpoofedMotion(defaultSystem)
    synchronized(frameLock) {
        frameOwner = thisObj
        frameSys = defaultSystem
        frameAt = now
        frameMotion = motion
    }
    return motion
}

/** 该 Location 对象在 TTL 内返回同一个精度值（与坐标帧配对） */
internal fun LocationHooker.cachedAccuracyFor(thisObj: Any?): Float {
    val now = System.currentTimeMillis()
    synchronized(accuracyLock) {
        if (thisObj != null && accuracyOwner === thisObj && now - accuracyAt < FRAME_SAMPLE_TTL_MS) {
            return accuracyValue
        }
    }
    val value = getJitteredAccuracy()
    synchronized(accuracyLock) {
        accuracyOwner = thisObj
        accuracyAt = now
        accuracyValue = value
    }
    return value
}

/** [packageName]：接收位置的 App，系统进程里投递时传它，按 App 应用"配置应用坐标系"里的设置 */

/**
 * 每个心跳 tick 只做一次抖动抽样：系统侧监听器循环、投递链三层重写、心跳注入共用同一帧坐标。
 * 此前每个监听器 / 每层重写都现场调用 getJitteredLocation，OU 游走被反复推进，
 * 同一时刻不同投递路径各自偏离（实测同 tick 内 lat/lng 各差 ~0.15m）。
 * 缓存按 (坐标系, 目标包) + 配置对象身份 + 窗口取帧；窗口必须小于心跳周期（400ms），
 * 否则相邻两次投递会复用同一帧、位置标记的高频抖动会被吃掉。
 */
private const val TICK_SAMPLE_TTL_MS = 300L

private val tickLock = Any()
private var tickKey: String? = null
private var tickCfg: JSONObject? = null
private var tickAt: Long = 0L
private var tickMotion: SpoofedMotion? = null

internal fun LocationHooker.getCurrentSpoofedMotion(defaultSystem: String = "GCJ-02", packageName: String? = null): SpoofedMotion? {
    val config = readConfig() ?: return null
    if (!config.optBoolean("active", false)) return null

    val now = System.currentTimeMillis()
    val key = defaultSystem + "\u0000" + (packageName ?: "")
    synchronized(tickLock) {
        if (tickKey == key && tickCfg === config && tickMotion != null && now - tickAt < TICK_SAMPLE_TTL_MS) {
            return tickMotion
        }
    }
    val rawMotion = RouteEngine.calculateCurrentPosition(config, effectiveSessionNow(config))
    val finalCoords = getAppTargetCoordinate(rawMotion.lat, rawMotion.lng, config, defaultSystem, packageName)
    val jittered = getJitteredLocation(finalCoords.first, finalCoords.second)
    val motion = SpoofedMotion(jittered.first, jittered.second, rawMotion.bearing, rawMotion.speed)
    synchronized(tickLock) {
        tickKey = key
        tickCfg = config
        tickAt = now
        tickMotion = motion
    }
    return motion
}

internal fun LocationHooker.hookLocationAPIs(classLoader: ClassLoader, currentPkg: String) {
    hookLocationGetters(classLoader, currentPkg)
    hookLocationProviders(classLoader, currentPkg)

    // 第三方地图SDK深度Hook(高德/腾讯/百度)
    hookAllMapSdks(classLoader)
}
