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

package com.vincenthzr.locationspoofer.xposed.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import org.json.JSONObject
import kotlin.math.*

/**
 * 坐标系转换工具类 (Coordinate Converter)
 * 
 * 上下文:
 * - WGS-84: 国际标准 GPS 坐标。
 * - GCJ-02 (火星坐标系): 中国国家测绘局制定的强制加密坐标，中国大陆的所有地图(高德、腾讯)均使用此坐标。
 * - BD-09: 百度在 GCJ-02 的基础上再次加密的坐标系。
 * 
 * 作用:
 * 提供各个坐标系之间的精确数学转换。
 */

// 实际数学实现统一收敛到 com.vincenthzr.locationspoofer.utils.CoordinateUtils（唯一 source of truth），
// 这里保留 LocationHooker 扩展函数签名只是为了不改动 Hook 层现有的调用写法。
internal fun LocationHooker.wgs84ToGcj02(wgsLat: Double, wgsLng: Double): Pair<Double, Double> {
    val r = CoordinateUtils.wgs84ToGcj02(wgsLat, wgsLng)
    return Pair(r.lat, r.lng)
}

/**
 * GCJ-02 转 WGS-84（采用高精度反向迭代逼近算法，误差小于 0.5 毫米）
 */
internal fun LocationHooker.gcj02ToWgs84(gcjLat: Double, gcjLng: Double): Pair<Double, Double> {
    val r = CoordinateUtils.gcj02ToWgs84(gcjLat, gcjLng)
    return Pair(r.lat, r.lng)
}

// GCJ-02 转 BD-09 转换(百度坐标系)
internal fun LocationHooker.gcj02ToBd09(gcjLat: Double, gcjLng: Double): Pair<Double, Double> {
    val r = CoordinateUtils.gcj02ToBd09(gcjLat, gcjLng)
    return Pair(r.lat, r.lng)
}

internal fun LocationHooker.bd09ToGcj02(bdLat: Double, bdLng: Double): Pair<Double, Double> {
    val r = CoordinateUtils.bd09ToGcj02(bdLat, bdLng)
    return Pair(r.lat, r.lng)
}

/**
 * BD09ll (经纬度) 转 BD09MC (百度墨卡托米制平面坐标)
 * 百度地图引擎在进行底层瓦片渲染与路径规划时，常使用墨卡托投影米制单位。
 *
 * 实现收敛到 CoordinateUtils.bd09llToBd09mc（百度官方 MCBAND/LLBAND 分段多项式，
 * 系数与端点行为逐字节取自真实百度地图 SDK v8.2.0，`com.baidu.mapsdkplatform.comapi.util.b`；
 * 旧"球面 Web 墨卡托"近似在纬度轴偏差可达数万米——北京实测 ~27km）。
 * 返回 Pair(mcLat/Y, mcLng/X)，与 SDK 口径一致。
 */
fun bd09llToBd09mc(bdLat: Double, bdLng: Double): Pair<Double, Double> {
    val r = CoordinateUtils.bd09llToBd09mc(bdLat, bdLng)
    return Pair(r.lat, r.lng)
}

/**
 * 根据应用包名及用户自定义算法配置，动态获取目标坐标
 *
 * @param rawGcjLat 基础 GCJ-02 纬度
 * @param rawGcjLng 基础 GCJ-02 经度
 * @param config 全局配置 JSON
 * @param defaultSystem 当未配置自定义算法时的默认坐标系（如高德/腾讯默认 GCJ-02，百度默认 BD-09）
 * @param packageName 接收位置的 App；在系统进程里投递时必须传，否则按当前进程（android / 电话）查不到用户的设置
 */
internal fun LocationHooker.getAppTargetCoordinate(
    rawGcjLat: Double,
    rawGcjLng: Double,
    config: JSONObject?,
    defaultSystem: String = "GCJ-02",
    packageName: String? = null
): Pair<Double, Double> {
    if (config == null) return when (defaultSystem) {
        "WGS-84" -> gcj02ToWgs84(rawGcjLat, rawGcjLng)
        "BD-09" -> gcj02ToBd09(rawGcjLat, rawGcjLng)
        else -> Pair(rawGcjLat, rawGcjLng)
    }
    val appSystems = config.optJSONObject("app_coordinate_systems")
    val basePkg = (packageName ?: currentPackageName).substringBefore(":")

    // 优先读取用户在“自定义坐标算法”页面针对当前包名的个性化配置
    val userConfigured = if (appSystems?.has(basePkg) == true) {
        appSystems.optString(basePkg, "AUTO")
    } else {
        "AUTO"
    }

    val targetSys = if (userConfigured == "AUTO" || userConfigured.isBlank()) {
        defaultSystem
    } else {
        userConfigured
    }

    return when (targetSys) {
        "WGS-84" -> gcj02ToWgs84(rawGcjLat, rawGcjLng)
        "BD-09" -> gcj02ToBd09(rawGcjLat, rawGcjLng)
        "GCJ-02" -> Pair(rawGcjLat, rawGcjLng)
        else -> when (defaultSystem) {
            "WGS-84" -> gcj02ToWgs84(rawGcjLat, rawGcjLng)
            "BD-09" -> gcj02ToBd09(rawGcjLat, rawGcjLng)
            else -> Pair(rawGcjLat, rawGcjLng)
        }
    }
}

/** 抖动的数学模型与免 Root 模式共用，见 [com.vincenthzr.locationspoofer.utils.LocationJitter]；
 *  偏移与精度是绝对时间的确定性函数：同一会话盐 + 同一时刻所有进程 / 通道算出同一值。
 *  构造早于配置到达（B32-F3）：不能在类加载时按配置构造，改为按配置里的会话盐缓存实例——
 *  盐由 App 进程会话启动时合成（start_timestamp xor SecureRandom）随配置 session_salt 下发；
 *  同一 (盐) 复用同一实例（无状态类，缓存只为避免每次派发重建噪声流），盐变化（新会话 /
 *  旧版配置缺盐退回 start_timestamp 兜底派生）才重建。缺盐兜底见 LocationJitter.sessionSalt：
 *  从 start_timestamp 派生而非退回 0L（盐=0 时 seedFor 退化为旧硬编码种子，等于未修）。
 *  注意：消费端不现场用 config 的 start_timestamp 合成盐——摇杆模式每次 writeManual 都重写
 *  start_timestamp（ConfigMotionSink），现场合成会让波形每秒漂移（AltitudeModel 同款教训）。 */
private val jitterLock = Any()
@Volatile
private var jitterKey: Long = Long.MIN_VALUE
@Volatile
private var jitter: com.vincenthzr.locationspoofer.utils.LocationJitter? = null

/** 按配置的会话盐取 jitter 实例：同盐复用，盐变化重建（无锁快路径 + 锁内双检）。
 *  写序必须是「先 instance 后 key」：两字段均为 @Volatile，若先写 key 后写 instance，
 *  快路径读方可能观察到 (key=新盐, instance=旧盐实例) 的中间态而误用旧实例；
 *  反过来 (instance=新, key=旧) 的中间态只会让快路径 miss 进锁内双检，安全。 */
private fun jitterFor(config: JSONObject?): com.vincenthzr.locationspoofer.utils.LocationJitter {
    val salt = com.vincenthzr.locationspoofer.utils.LocationJitter.sessionSalt(config)
    jitter?.takeIf { jitterKey == salt }?.let { return it }
    synchronized(jitterLock) {
        jitter?.takeIf { jitterKey == salt }?.let { return it }
        val fresh = com.vincenthzr.locationspoofer.utils.LocationJitter(salt)
        jitter = fresh
        jitterKey = salt
        return fresh
    }
}

internal fun LocationHooker.getJitteredLocation(
    baseLat: Double,
    baseLng: Double
): Pair<Double, Double> {
    val enableJitter = lastConfig?.optBoolean("enable_jitter", true) ?: true
    if (!enableJitter) return Pair(baseLat, baseLng)
    val (dLat, dLng) = jitterFor(lastConfig).drift(System.currentTimeMillis() / 1000.0)
    return Pair(baseLat + dLat, baseLng + dLng)
}

// 精度值在真实优良室外环境(1.5m-3.5m)微弱起伏，运动与地图软件将判定为满格绿色强信号；
// enable_jitter=false 时随坐标一同关闭。确定性函数下无需 tick 缓存：同一刻各通道自然一致。
// 精度与偏移是同一确定性半径的耦合函数（LocationJitter.accuracy = clamp(|drift|×1.15+0.5, 1.5, 3.5)）：
// 「偏移不出自报精度圈」是构造保证而非经验统计——2026-11-20 前两者独立采样，
// SmoothNoise 值域 [-1,1] 使单轴最坏 3.01m/轴（矢量 ≈4.3m），约 6% 时刻偏移落在精度圈外。
internal fun LocationHooker.getJitteredAccuracy(): Float {
    val enableJitter = lastConfig?.optBoolean("enable_jitter", true) ?: true
    return jitterFor(lastConfig).accuracy(System.currentTimeMillis() / 1000.0, enableJitter)
}
