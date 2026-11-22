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
import java.lang.ref.WeakReference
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
//
// 缓存按 Location 对象身份挂（B39-F11）：键必须是 IdentityWeakKey——android.location.Location
// 重写了 equals，两个字段相同的不同实例会在 equals 键下撞槽（先例：TargetProcessKeepAlive.kt /
// TelephonyCallbackDelivery.kt / SystemLocationServiceHooker.kt 均用 Collections.synchronizedMap
// + WeakHashMap）。旧实现是「全局单槽 + 200ms TTL」：两个不同坐标系键（BD-09/GCJ-02/WGS-84）
// 的对象交替读取会互相顶掉唯一槽位，毫秒级即落到不同 tick 帧（3m/s 路线下差 0.3-1.0m）；
// TTL 过期后同一对象重读又重新抽样，与"真实 Location 字段不可变"矛盾。按对象缓存后，
// 同一 Location 无论与其他对象交替读取、或间隔超过 TTL 重读，都始终返回同一次抽样。
//
// 采样是绝对时间确定性函数（getJitteredLocation / getJitteredAccuracy，见 CoordinateConverter.kt），
// miss 时重算与当时 tick 帧同值；投递侧 tick 缓存（TICK_SAMPLE_TTL_MS=300）保留不动：
// 每次投递都是新 Location 实例（LocationCopies.fakeSlot 拷贝构造 / freshFakeLocation），
// 新对象缓存未命中即取新帧推进，只有旧对象重读被钉住。

/** 按对象身份的弱引用键：Location 重写了 equals/hashCode，必须用 identityHashCode + === 比对 */
private class IdentityWeakKey(ref: Any) : WeakReference<Any>(ref) {
    private val hash: Int = System.identityHashCode(ref)
    override fun hashCode(): Int = hash
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        val o = other as? IdentityWeakKey ?: return false
        if (o.hash != hash) return false
        val mine = get() ?: return false
        val theirs = o.get() ?: return false
        return mine === theirs
    }
}

/** 一个 Location 对象的完整帧样本：lat/lng（按坐标系键）+ accuracy + speed/bearing + altitude（同对象同条目，B39-F11） */
private class ObjectFrame {
    val motionBySys = HashMap<String, SpoofedMotion>()
    var accuracy: Float = 0f
    var accuracySet: Boolean = false
    var altitude: Double = 0.0
    var altitudeConfig: JSONObject? = null
}

// 弱引用缓存本身；清扫节流与迭代共用 map 监视器（Collections.synchronizedMap 的迭代必须手动锁 map）
private val frameSamples = java.util.Collections.synchronizedMap(java.util.WeakHashMap<IdentityWeakKey, ObjectFrame>())
private var lastSweepAt: Long = 0L

/** 该 Location 对象的帧样本（不存在则创建）；500ms 节流清扫已失效条目，防守卫早退对象长期占内存 */
private fun frameFor(thisObj: Any?, create: Boolean): ObjectFrame? {
    if (thisObj == null) return null
    val key = IdentityWeakKey(thisObj)
    val existing = frameSamples[key]
    if (existing != null || !create) return existing
    val created = ObjectFrame()
    val winner = frameSamples.putIfAbsent(key, created)
    val frame = winner ?: created
    if (winner == null) {
        val now = System.currentTimeMillis()
        synchronized(frameSamples) {
            if (now - lastSweepAt > 500) {
                lastSweepAt = now
                val it = frameSamples.entries.iterator()
                while (it.hasNext()) {
                    if (it.next().key.get() == null) it.remove()
                }
            }
        }
    }
    return frame
}

/** 该 Location 对象始终返回同一海拔（与其余帧字段同对象同条目，B39-F1/B39-F11） */
internal fun LocationHooker.cachedAltitudeFor(thisObj: Any?, config: JSONObject): Double {
    val frame = frameFor(thisObj, create = true) ?: return RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
    synchronized(frame) {
        val cfgId = frame.altitudeConfig
        if (cfgId !== config) {
            // 纯确定性（B39-F1）：realisticAltitude 本身只依赖 (config, now)——地形由坐标决定、漂移用
            // 固定种子，与投递侧/NMEA（同一函数、同一 effectiveSessionNow 时间基）完全同值。
            // getter 侧不叠加任何微起伏：此前 ±0.5m sin 起伏只存在于 getter 路径，与投递侧注入的
            // 海拔、NMEA GGA 海拔各差 ±0.5m，目标 App 用它做高度一致性校验即露馅
            frame.altitude = RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
            frame.altitudeConfig = config
        }
        return frame.altitude
    }
}

/**
 * 该 Location 对象无论与其他对象交替读取、或间隔超过 TTL 重读，都返回同一次抽样。
 * motion 为 null（未激活等）时不缓存，保持旧"重读重抽样"的失败模式（失败态不该被钉住）。
 */
internal fun LocationHooker.cachedMotionFor(thisObj: Any?, defaultSystem: String): SpoofedMotion? {
    val motion = getCurrentSpoofedMotion(defaultSystem)
    if (motion == null) return null
    val frame = frameFor(thisObj, create = true) ?: return motion
    synchronized(frame) {
        frame.motionBySys.getOrPut(defaultSystem) { motion }
        return frame.motionBySys[defaultSystem]
    }
}

/** 该 Location 对象返回同一个精度值（与坐标帧同对象同条目，B39-F11） */
internal fun LocationHooker.cachedAccuracyFor(thisObj: Any?): Float {
    val frame = frameFor(thisObj, create = true) ?: return getJitteredAccuracy()
    synchronized(frame) {
        if (!frame.accuracySet) {
            frame.accuracy = getJitteredAccuracy()
            frame.accuracySet = true
        }
        return frame.accuracy
    }
}

/**
 * getSpeed / getBearing 用的共享帧（B39-F11 配套）：速度与航向和坐标系无关，
 * 优先复用该对象已抽样的坐标帧（任一坐标系键，speed/bearing 取同一 rawMotion），与 lat/lng 同帧；
 * 对象还没有任何帧才按 WGS-84 抽一帧并挂上（新对象每心跳仍取新帧推进，见 tick 缓存注释）。
 * 此前 getSpeed/getBearing 固定以 "WGS-84" 为键，与 lat/lng 的 defaultSys 键不同 tick 槽，
 * baidu/amap 对象即使未过期也会落到不同帧。
 */
internal fun LocationHooker.cachedMotionForSpeedBearing(thisObj: Any?): SpoofedMotion? {
    val frame = frameFor(thisObj, create = true) ?: return getCurrentSpoofedMotion("WGS-84")
    synchronized(frame) {
        frame.motionBySys["WGS-84"]?.let { return it }
        val iterator = frame.motionBySys.entries.iterator()
        if (iterator.hasNext()) return iterator.next().value
        val motion = getCurrentSpoofedMotion("WGS-84") ?: return null
        frame.motionBySys["WGS-84"] = motion
        return motion
    }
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
