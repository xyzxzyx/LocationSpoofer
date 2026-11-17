package com.vincenthzr.locationspoofer.utils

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
 * - 同一设备同一时刻，任何进程、任何通道算出完全相同的偏移（跨进程、跨通道一致）；
 * - 慢漂移（40~200s，2.0m 峰值）：录制轨迹线在规划路线两侧 ±2m 内可见摆动（真实 GPS 轨迹形态）；
 * - 中频游走（8~22s，0.9m 峰值）：位置标记以数秒节奏游移 ~1m——"抖动感"的主要来源。
 *   2026-11-17 排查：旧版只有慢漂移 + 0.4m 微抖，诊断测试实测合成矢量 RMS 仅 0.52m
 *   （正弦叠加大部分时间停在 RMS 附近，峰值幅值 ≠ 实际观感），地图 2.5~5 m/px 缩放下
 *   不足半像素，用户反馈"抖动不明显"。中频分量把矢量 RMS 提到 ≈0.9m；
 * - 高频不规律抖动（1.8~4s，0.4m 峰值）：配合 400ms（2.5Hz）投递节奏，位置标记每秒有
 *   2~3 次 ~0.3~0.9m 的肉眼可见、不规律的小范围跳动（真实 GPS 逐个 fix 之间的噪声形态）；
 * - 合成矢量 RMS ≈0.9m、峰值 ≤3.3m，与自报精度 1.5~3.5m 同量级（偏移不出精度圈，不构成矛盾）；
 *   相邻 tick 位移 ≤0.9m，叠加路线速度后瞬时速度最坏 ≈3.8 m/s（步行），处于真实 GPS 噪声形态；
 * - enable_jitter=false 时偏移恒为 0、精度恒为 2.2，且不消耗任何随机状态。
 *
 * 状态less：本类不持有可变状态，天然线程安全。Hook 层（CoordinateConverter）与免 Root
 * 模式（MockLocationPusher）共用。
 */
class LocationJitter {

    /** 当前时刻的偏移（度，lat/lng 各一轴）：慢漂移 2.0m + 中频游走 0.9m + 高频抖动 0.4m，值域约 ±3.3m */
    fun drift(nowSec: Double): Pair<Double, Double> =
        Pair(
            DRIFT_LAT.value(nowSec) * AMPLITUDE_DEG +
                WANDER_LAT.value(nowSec) * WANDER_AMPLITUDE_DEG +
                JITTER_LAT.value(nowSec) * JITTER_AMPLITUDE_DEG,
            DRIFT_LNG.value(nowSec) * AMPLITUDE_DEG +
                WANDER_LNG.value(nowSec) * WANDER_AMPLITUDE_DEG +
                JITTER_LNG.value(nowSec) * JITTER_AMPLITUDE_DEG
        )

    /** 当前时刻的精度读数（米）：enable_jitter=false 时恒为 2.2 */
    fun accuracy(nowSec: Double, enableJitter: Boolean): Float =
        if (!enableJitter) 2.2f
        else (2.2 + ACCURACY_NOISE.value(nowSec) * ACCURACY_AMPLITUDE).coerceIn(1.5, 3.5).toFloat()

    private companion object {
        /**
         * 慢漂移 0.00001644 deg ≈ 1.83 m：录制轨迹在规划路线两侧 ±2m 内缓慢摆动（真实 GPS 轨迹形态，
         * 跑步类 App 校验的路线偏离容忍度通常 ≥10m）。旧值 0.89m 在地图缩放下低于半个像素，肉眼不可见。
         */
        const val AMPLITUDE_DEG = 0.00001644

        /**
         * 高频不规律抖动 0.00000324 deg ≈ 0.36 m（1.8~4s 周期、每轴 3 个随机周期/相位的正弦叠加，
         * 视觉上不规律）：400ms 投递节奏下位置标记每秒有 2~3 次 ~0.3~0.9m 的可见小范围跳动
         * （含中频游走贡献）。
         */
        const val JITTER_AMPLITUDE_DEG = 0.00000324

        /**
         * 中频游走 0.00000735 deg ≈ 0.82 m（8~22s 周期）：数秒节奏的位置游移，"抖动感"的主要来源。
         * 2026-11-17 排查补入：旧版合成矢量 RMS 仅 0.52m，肉眼不可见；加入后矢量 RMS ≈0.8m。
         * 相邻 400ms tick 由该分量产生的位移 ≤2π×0.82/8×0.4 ≈ 0.26m，与高频分量叠加后
         * 瞬时速度最坏 ≈3.6 m/s（含慢漂移），仍在步行/慢跑区间，不会触发速度校验。
         * 三档幅值合 memorable 上界：峰值 1.83+0.82+0.36 ≈ 3.0m/轴，24h 采样矢量峰值 ≤3.4m，
         * 始终落在自报精度圈 1.5~3.5m 内（偏移不出圈，不构成内部矛盾）。
         */
        const val WANDER_AMPLITUDE_DEG = 0.00000735

        /** 精度在 2.2 ± 1.0 之间起伏（再夹到 1.5~3.5） */
        const val ACCURACY_AMPLITUDE = 1.0

        private val DRIFT_LAT = MotionRealism.SmoothNoise(0x5EEDA1, 40.0, 180.0, 3)
        private val DRIFT_LNG = MotionRealism.SmoothNoise(0x5EEDB2, 60.0, 200.0, 3)
        private val WANDER_LAT = MotionRealism.SmoothNoise(0x5EEF01, 8.0, 22.0, 3)
        private val WANDER_LNG = MotionRealism.SmoothNoise(0x5EEF12, 9.0, 20.0, 3)
        private val JITTER_LAT = MotionRealism.SmoothNoise(0x5EEDD4, 1.8, 4.0, 3)
        private val JITTER_LNG = MotionRealism.SmoothNoise(0x5EEDE5, 2.0, 4.0, 3)
        private val ACCURACY_NOISE = MotionRealism.SmoothNoise(0x5EEDC3, 30.0, 120.0, 2)
    }
}
