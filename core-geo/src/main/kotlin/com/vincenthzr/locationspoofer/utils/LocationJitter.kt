package com.vincenthzr.locationspoofer.utils

import org.json.JSONObject
import kotlin.math.sqrt

/**
 * 确定性定位抖动。
 *
 * 旧实现是"每进程一份、无固定种子的 OU 随机游走"：system_server、每个被 Hook 的 App 进程、
 * NMEA 通道各自持有独立随机流，同一时刻抽到不同的偏移——不同 App 同一秒看到的位置相差米级，
 * 同一 Location 对象的 lat/lng 来自两次独立抽样，且派发频率越高坐标跳动越快（真机实测同一
 * 10ms 内 8 次派发坐标摆幅 5~8cm）。这违反了 MotionRealism 自己写下的跨进程一致性原则。
 *
 * 新实现：偏移与精度是**绝对时间**的确定性函数，用解析正弦叠加（[MotionRealism.SmoothNoise]，
 * 无 Random 状态、无逐帧累加）：
 * - 同一会话盐 + 同一绝对时刻 ⇒ 任何进程、任何通道算出完全相同的偏移（跨进程、跨通道一致）。
 *   会话盐由 App 进程在会话启动时合成（会话起始 start_timestamp xor SecureRandom 随机数）并随
 *   配置的 session_salt 字段下发，随会话/用户变化——消除旧实现"所有用户共享同一组硬编码种子"
 *   的跨用户零熵指纹（B32-F3）；
 * - 慢漂移（40~200s，2.0m 峰值）：录制轨迹线在规划路线两侧 ±2m 内可见摆动（真实 GPS 轨迹形态）；
 * - 中频游走（8~22s，0.9m 峰值）：位置标记以数秒节奏游移 ~1m——"抖动感"的主要来源。
 *   2026-11-17 排查：旧版只有慢漂移 + 0.4m 微抖，诊断测试实测合成矢量 RMS 仅 0.52m
 *   （正弦叠加大部分时间停在 RMS 附近，峰值幅值 ≠ 实际观感），地图 2.5~5 m/px 缩放下
 *   不足半像素，用户反馈"抖动不明显"。中频分量把矢量 RMS 提到 ≈0.9m；
 * - 高频不规律抖动（1.8~4s，0.4m 峰值）：配合 400ms（2.5Hz）投递节奏，位置标记每秒有
 *   2~3 次 ~0.3~0.9m 的肉眼可见、不规律的小范围跳动（真实 GPS 逐个 fix 之间的噪声形态）；
 * - **构造保证「偏移不出精度圈」**：合成矢量半径被 [MAX_RADIUS_M]（3.0m）硬上限封顶
 *   （超界按原方向等比缩回，位置连续、跨进程确定性不受影响），精度读数是半径的单调函数
 *   clamp(|drift|×[ACCURACY_DRIFT_FACTOR] + [ACCURACY_BASE], 1.5, 3.5)——对任意时刻 t
 *   都有 accuracy(t) ≥ |drift(t)|（见 [accuracy] 注释里的分段证明）。2026-11-20 排查：
 *   旧版精度与偏移各自独立采样，SmoothNoise 值域 [-1,1] 使单轴最坏可达 3.01m/轴、
 *   合成矢量 ≈4.3m，约 6% 的时刻偏移落在自报精度圈外，构成"偏移大但精度满格"的
 *   自相矛盾信号；改为耦合后该矛盾在数学上不可能出现。
 * - enable_jitter=false 时偏移恒为 0、精度恒为 2.2，且不消耗任何随机状态。
 *
 * 状态less：本类不持有可变状态，天然线程安全。Hook 层（CoordinateConverter）与免 Root
 * 模式（MockLocationPusher）共用。
 */
class LocationJitter(sessionSalt: Long = 0L) {

    // 6 个 SmoothNoise 种子按会话盐派生（B32-F3）。盐的合成在 App 进程的 ConfigManager 完成
    // （活跃会话沿用已持久化盐；非活跃/缺盐时 = 本笔 start_timestamp xor SecureRandom），
    // 随配置 session_salt 字段下发；本类只消费最终盐——不在这里现场用 config 的
    // start_timestamp 合成，因为摇杆模式每次 writeManual 都重写 start_timestamp
    // （AltitudeModel 同款教训）。
    // 保持确定性（跨进程一致：同一 salt 下同刻偏移完全相同）的同时消除跨用户零熵指纹——
    // 旧实现所有用户共享同一组硬编码种子，检测方拿到两个用户的轨迹即可比对出相同噪声形态。
    // （2026-11-20：精度改为 drift 半径的单调函数后不再需要独立的 accuracyNoise 流。）
    private val driftLat = MotionRealism.SmoothNoise(seedFor(0x5EEDA1, sessionSalt), 40.0, 180.0, 3)
    private val driftLng = MotionRealism.SmoothNoise(seedFor(0x5EEDB2, sessionSalt), 60.0, 200.0, 3)
    private val wanderLat = MotionRealism.SmoothNoise(seedFor(0x5EEF01, sessionSalt), 8.0, 22.0, 3)
    private val wanderLng = MotionRealism.SmoothNoise(seedFor(0x5EEF12, sessionSalt), 9.0, 20.0, 3)
    private val jitterLat = MotionRealism.SmoothNoise(seedFor(0x5EEDD4, sessionSalt), 1.8, 4.0, 3)
    private val jitterLng = MotionRealism.SmoothNoise(seedFor(0x5EEDE5, sessionSalt), 2.0, 4.0, 3)

    /** 当前时刻的偏移（度，lat/lng 各一轴）：慢漂移 2.0m + 中频游走 0.9m + 高频抖动 0.4m，
     *  合成矢量半径封顶 [MAX_RADIUS_M]（超界按原方向等比缩回） */
    fun drift(nowSec: Double): Pair<Double, Double> {
        val rawLat = driftLat.value(nowSec) * AMPLITUDE_DEG +
            wanderLat.value(nowSec) * WANDER_AMPLITUDE_DEG +
            jitterLat.value(nowSec) * JITTER_AMPLITUDE_DEG
        val rawLng = driftLng.value(nowSec) * AMPLITUDE_DEG +
            wanderLng.value(nowSec) * WANDER_AMPLITUDE_DEG +
            jitterLng.value(nowSec) * JITTER_AMPLITUDE_DEG
        val radiusDeg = sqrt(rawLat * rawLat + rawLng * rawLng)
        if (radiusDeg <= MAX_RADIUS_DEG) return Pair(rawLat, rawLng)
        // 按原方向等比缩回到半径上限：位置连续（radiusDeg=上限时缩放系数=1）、
        // 仍是绝对时间的纯函数（跨进程一致），且只会让相邻 tick 位移变小
        val scale = MAX_RADIUS_DEG / radiusDeg
        return Pair(rawLat * scale, rawLng * scale)
    }

    /**
     * 当前时刻的精度读数（米）：合成矢量半径的单调函数
     * clamp(|drift(t)| × [ACCURACY_DRIFT_FACTOR] + [ACCURACY_BASE], 1.5, 3.5)，
     * enable_jitter=false 时恒为 2.2。
     *
     * 构造保证 accuracy(t) ≥ |drift(t)|（米，111000 m/deg 口径）：
     * - 半径 r ≤ 1.0m：1.15r+0.5 ≤ 1.65，部分下夹到 1.5 ≥ r ✓（r>1.0 时 1.15r+0.35 > 1.5，
     *   不会下夹——下夹分支只出现在 r ≤ 1.0）；
     * - 1.0 < r ≤ 3.0：未下夹，1.15r+0.5 ≥ r 恒成立（0.15r+0.5 > 0），上界 1.15×3+0.5=3.95
     *   上夹到 3.5 ≥ r（半径封顶 3.0）✓。
     * 旧实现精度与偏移独立采样，最坏时刻偏移（≈4.3m）可超出精度圈（≤3.5m）；
     * 现在该矛盾在数学上不可能出现。
     */
    fun accuracy(nowSec: Double, enableJitter: Boolean): Float {
        if (!enableJitter) return 2.2f
        val (dLat, dLng) = drift(nowSec)
        val radiusM = sqrt(dLat * dLat + dLng * dLng) * METERS_PER_DEG
        return (radiusM * ACCURACY_DRIFT_FACTOR + ACCURACY_BASE)
            .coerceIn(ACCURACY_FLOOR, ACCURACY_CEILING)
            .toFloat()
    }

    companion object {
        /**
         * 慢漂移 0.00001644 deg ≈ 1.83 m：录制轨迹在规划路线两侧 ±2m 内缓慢摆动（真实 GPS 轨迹形态，
         * 跑步类 App 校验的路线偏离容忍度通常 ≥10m）。旧值 0.89m 在地图缩放下低于半个像素，肉眼不可见。
         */
        private const val AMPLITUDE_DEG = 0.00001644

        /**
         * 高频不规律抖动 0.00000324 deg ≈ 0.36 m（1.8~4s 周期、每轴 3 个随机周期/相位的正弦叠加，
         * 视觉上不规律）：400ms 投递节奏下位置标记每秒有 2~3 次 ~0.3~0.9m 的可见小范围跳动
         * （含中频游走贡献）。
         */
        private const val JITTER_AMPLITUDE_DEG = 0.00000324

        /**
         * 中频游走 0.00000735 deg ≈ 0.82 m（8~22s 周期）：数秒节奏的位置游移，"抖动感"的主要来源。
         * 2026-11-17 排查补入：旧版合成矢量 RMS 仅 0.52m，肉眼不可见；加入后矢量 RMS ≈0.8m。
         * 相邻 400ms tick 由该分量产生的位移 ≤2π×0.82/8×0.4 ≈ 0.26m，与高频分量叠加后
         * 瞬时速度最坏 ≈3.6 m/s（含慢漂移），仍在步行/慢跑区间，不会触发速度校验。
         */
        private const val WANDER_AMPLITUDE_DEG = 0.00000735

        /** 偏移合成矢量的半径上限（米）：精度圈口径见 [accuracy] 的构造保证 */
        private const val MAX_RADIUS_M = 3.0

        /** 半径上限的度数口径（与测试同用 111000 m/deg 近似） */
        private const val METERS_PER_DEG = 111_000.0
        private const val MAX_RADIUS_DEG = MAX_RADIUS_M / METERS_PER_DEG

        /** 精度 = 半径 × 系数 + 基值（clamp 到 [FLOOR, CEILING]），单调保证偏移不出精度圈 */
        private const val ACCURACY_DRIFT_FACTOR = 1.15
        private const val ACCURACY_BASE = 0.5
        private const val ACCURACY_FLOOR = 1.5
        private const val ACCURACY_CEILING = 3.5

        /** 会话盐派生种子：基础种子 xor 盐，跨进程一致（同盐同种子）且随会话变化 */
        fun seedFor(base: Long, salt: Long): Long = base xor salt xor (salt ushr 32)

        /**
         * 从配置读取会话盐，缺盐时兜底派生而非退回 0L（盐=0 时 [seedFor] 退化为旧硬编码种子，
         * 等于未修）。兜底公式 = 会话起始 start_timestamp xor [FALLBACK_SALT]：
         * - start_timestamp 参与兜底合成没问题——兜底输入是**配置缺失**，缺盐的配置必是旧版本
         *   App 写的，其 start_timestamp 是"该会话开始时刻"且每会话不同，再混入固定盐
         *   拉开与"盐=0"的距离；
         * - 消费端按 [sessionSalt] 的返回值缓存实例：兜底模式下它随 start_timestamp 变化，
         *   旧版本摇杆每秒重写 start_timestamp 时实例随键重建、波形逐秒漂移——这是兜底语义的
         *   固有代价（保证会话间有熵，优先于跨进程一致）；新版 App 每会话只下发一次合成盐，
         *   运动写入不触发重缓存。
         *
         * 兜底必须有界且跨进程一致：hook 进程收到旧版 App 配置时，所有进程按同一公式从
         * 同一配置算出同一盐（不引入每进程随机——那会重新制造跨进程不一致）。
         */
        fun sessionSalt(config: JSONObject?): Long {
            if (config != null && config.has("session_salt")) {
                val salt = config.optLong("session_salt", 0L)
                // 显式 0（理论上 SecureRandom 不产 64 位全零，防御异常配置）按缺盐兜底
                if (salt != 0L) return salt
            }
            val start = config?.optLong("start_timestamp", 0L) ?: 0L
            return start xor FALLBACK_SALT
        }

        /** 缺盐兜底派生用的固定混合盐（与业务种子 0x5EED 系拉开距离，仅用于让兜底盐非零） */
        private const val FALLBACK_SALT = 0x5F0A1_7A1L
    }
}
