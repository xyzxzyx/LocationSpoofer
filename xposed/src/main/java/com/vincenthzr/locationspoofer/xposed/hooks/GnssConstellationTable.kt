package com.vincenthzr.locationspoofer.xposed.hooks

/**
 * 模拟星座的唯一数据源（Single Source of Truth）。
 *
 * GnssStatus（GnssFastMockEngine）、NMEA GSA/GSV（NmeaRewrite，system_server 心跳与 App 进程
 * 透传改写共用）必须引用这里，否则卫星状态、GSA 的 PRN 列表、GSV 的可见数会各自一套口径，
 * 目标 App 交叉比对即可发现矛盾。
 *
 * 纯 Kotlin、无 Android 依赖（Build.VERSION 判断留在调用方），可在 JVM 单测中直接验证。
 */
internal object GnssConstellationTable {

    const val GPS = 1
    const val GLONASS = 3
    const val BDS = 5
    const val GALILEO = 6

    const val MAX_SATELLITES = 32

    /**
     * 预置可信多星座模板：GPS / 北斗 / GLONASS / Galileo 四星座轮转，各 8 颗。
     * 轮转布局保证 satellite_count 取 4~32 任意值时都同时含 GPS 与北斗——
     * 运动类 App 与高德 SDK 的"GPS 信号"判断普遍只统计 GPS 星座，
     * 若模板前段全是单一星座，小 count 时 App 会看到 0 颗 GPS 卫星而判"无 GPS 信号"
     * （旧模板 BDS 优先 + 默认 satellite_count=10 的真机表现）。
     */
    val CONSTELLATION_TYPES = intArrayOf(
        1, 5, 3, 6, 1, 5, 3, 6, 1, 5, 3, 6, 1, 5, 3, 6,
        1, 5, 3, 6, 1, 5, 3, 6, 1, 5, 3, 6, 1, 5, 3, 6
    )

    val SVID_LIST = intArrayOf(
        // 与上方轮转一一对应：每个星座各自 SVID 1~8
        1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4,
        5, 5, 5, 5, 6, 6, 6, 6, 7, 7, 7, 7, 8, 8, 8, 8
    )

    // 预置基准仰角 (度)
    val BASE_ELEVATIONS = floatArrayOf(
        78f, 65f, 54f, 42f, 38f, 72f, 58f, 49f, 33f, 61f, 45f, 29f,
        82f, 69f, 51f, 44f, 36f, 75f, 63f, 47f, 31f, 59f, 41f, 25f,
        55f, 43f, 35f, 28f,
        60f, 48f, 39f, 22f
    )

    // 预置基准方位角 (度)
    val BASE_AZIMUTHS = floatArrayOf(
        12f, 45f, 78f, 112f, 145f, 178f, 212f, 245f, 278f, 312f, 335f, 25f,
        35f, 68f, 95f, 132f, 165f, 198f, 232f, 265f, 298f, 325f, 15f, 52f,
        85f, 175f, 265f, 345f,
        45f, 135f, 225f, 315f
    )

    // 预置平滑微扰动表 (循环索引，避免 Math.random() 开销)
    val JITTER_TABLE = floatArrayOf(
        -0.8f, 0.5f, 1.2f, -0.3f, 0.9f, -1.1f, 0.4f, -0.6f,
        1.1f, -0.9f, 0.7f, -0.4f, 1.3f, -1.2f, 0.3f, -0.2f
    )

    /** 单颗卫星的一行模拟数据：GnssStatus 数组与 NMEA GSA/GSV 句共用的中间表示 */
    data class SvRow(
        val index: Int,
        val svid: Int,
        val constellation: Int,
        val elevation: Float,
        val azimuth: Float,
        val cn0: Float,
        val usedInFix: Boolean
    )

    /** NMEA 报文里 GLONASS 卫星编号约定为 svid + 64（65~96） */
    fun nmeaPrn(svid: Int, constellation: Int): Int =
        if (constellation == GLONASS) svid + 64 else svid

    /** NMEA talker 前缀：GPGSV / GBGSV / GLGSV / GAGSV（出站用标准 GB，B39-F8；入站 BD 兼容） */
    fun talker(constellation: Int): String = when (constellation) {
        GLONASS -> "GL"
        BDS -> "GB"
        GALILEO -> "GA"
        else -> "GP"
    }

    fun talkerConstellation(talker: String): Int? = when (talker.uppercase()) {
        "GP" -> GPS
        "GL" -> GLONASS
        // 出站 BD 亦接受 GB（B38-F3/B39-F8）：标准 NMEA 里北斗 talker 是 GB，
        // BD 是历史扩展；保留入站 BD 兼容
        "GB", "BD" -> BDS
        "GA" -> GALILEO
        else -> null
    }

    /**
     * 取模拟星座表前 [count] 颗（BDS 优先），逐颗按时间步进计算仰角 / 方位角 / 载噪比。
     * 同一 timeStepSec 下结果确定，各进程、各数据通道对同一时刻得到同一批卫星。
     */
    fun svRows(count: Int, timeStepSec: Long, enableJitter: Boolean): List<SvRow> {
        val n = count.coerceIn(4, CONSTELLATION_TYPES.size)
        return (0 until n).map { i ->
            val type = CONSTELLATION_TYPES[i]
            val svid = SVID_LIST[i]
            val baseElev = BASE_ELEVATIONS[i]
            val baseAz = BASE_AZIMUTHS[i]

            // 仰角微扰改连续函数（B38-F2/B38-F4 合并）：base ± sin(timeStep·ω + i·φ)·幅度。
            // 原 (driftStep % 10 - 5) 是 -9°/s 的锯齿跳变，接收方的卫星仰角平滑性校验
            // （相邻两次 GSV 仰角差过大）会把这种跳变标为异常
            val phase = timeStepSec * 0.05f + i * 0.7f
            val elevation = (baseElev + kotlin.math.sin(phase) * 4f).coerceIn(16f, 88f)
            val azimuth = (baseAz + timeStepSec * 0.1f + i * 0.3f) % 360f

            val jitter = if (enableJitter) JITTER_TABLE[((timeStepSec + i).toInt() and 15)] else 0f
            // 真实满格强信号典型值: 34~43 dB-Hz
            val cn0 = (34f + (elevation / 90f) * 8f + jitter).coerceIn(30f, 43.5f)
            SvRow(i, svid, type, elevation, azimuth, cn0, elevation > 18f)
        }
    }
}
