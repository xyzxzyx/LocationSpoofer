package com.vincenthzr.locationspoofer.utils

import org.json.JSONObject

/**
 * 注入/推送节奏配置（降频方案 A：周期可配置）。
 *
 * 背景：system_server 心跳 400ms + App 侧 MotionWorker 1000ms 是在 OU 游走调校时期定下的，
 * 两条通道每秒 2.5 次/1 次的注入与推送在长会话下是主要的空转开销；`LocationJitter.drift()`
 * 是纯绝对时间函数（stateless，跨进程同 salt 同刻偏移一致），坐标轨迹是连续曲线，
 * 投放只是采样——拉大采样间隔不会放大表观噪声速度，反而更接近 1Hz 真机 GPS 形态。
 *
 * 两个键都走 config 下发，缺省值等于现行行为（400/1000），旧配置无感。
 * 越界值不做 clamp 而是回落缺省：让"配置写错"与"显式选挡"可区分（日志可排查）。
 */
object InjectCadence {

    /** system_server 侧注入周期（GNSS + network/fused 双源），缺省 400ms = 现行行为 */
    const val DEFAULT_HEARTBEAT_INTERVAL_MS = 400L

    /** App 侧 MotionWorker 推送周期，缺省 1000ms = 现行行为 */
    const val DEFAULT_MOTION_TICK_MS = 1_000L

    const val MIN_HEARTBEAT_INTERVAL_MS = 400L
    const val MAX_HEARTBEAT_INTERVAL_MS = 2_000L
    const val MIN_MOTION_TICK_MS = 500L
    const val MAX_MOTION_TICK_MS = 3_000L

    /** 静止判定速度阈值（m/s），与 SensorStepHooker 的静止口径一致（speed<=0.01 停止步频推进） */
    const val STATIONARY_SPEED_THRESHOLD = 0.01

    /** 静止后进入低速注入档的连续 tick 数 */
    const val STATIONARY_TICKS_TO_THROTTLE = 5

    /** 静止档注入间隔：静止时坐标冻结在抖动曲线上缓慢游走，1.5s 注入足够维持"最后已知位置"与 GNSS 帧新鲜度 */
    const val STATIONARY_HEARTBEAT_INTERVAL_MS = 1_500L

    /**
     * 到期判定的抖动容差（毫秒）：system_server 里 Timer 触拍有 ±20~50ms 漂移，严格 >= 比较在
     * "配置周期 == 触拍周期"（缺省 400/400）时会把提前到达的拍判为未到期而跳过，实测丢 ~16% 注入帧
     * （违反缺省=旧行为契约）。容差取 100ms：< 触拍周期（不会在 400ms 节拍下产生双重注入），
     * 且对 800/1500 等大周期档的注入间隔影响不超过一个触拍。
     */
    const val DUE_JITTER_TOLERANCE_MS = 100L

    /**
     * 从 config JSON 读取 system 侧注入周期（毫秒）。缺省/越界一律回落缺省 400（旧行为）。
     */
    fun heartbeatIntervalMs(config: JSONObject?): Long {
        if (config == null || !config.has("heartbeat_interval_ms")) return DEFAULT_HEARTBEAT_INTERVAL_MS
        val v = config.optLong("heartbeat_interval_ms", DEFAULT_HEARTBEAT_INTERVAL_MS)
        return if (v in MIN_HEARTBEAT_INTERVAL_MS..MAX_HEARTBEAT_INTERVAL_MS) v else DEFAULT_HEARTBEAT_INTERVAL_MS
    }

    /**
     * 从 config JSON 读取 App 侧推送周期（毫秒）。缺省/越界一律回落缺省 1000（旧行为）。
     */
    fun motionTickMs(config: JSONObject?): Long {
        if (config == null || !config.has("motion_tick_ms")) return DEFAULT_MOTION_TICK_MS
        val v = config.optLong("motion_tick_ms", DEFAULT_MOTION_TICK_MS)
        return if (v in MIN_MOTION_TICK_MS..MAX_MOTION_TICK_MS) v else DEFAULT_MOTION_TICK_MS
    }

    /**
     * 静止降频状态机（方案 B）：system 心跳保持 400ms 固定触拍（不重建 Timer，避免配置切换竞态），
     * 注入分支由本状态机决定是否执行。
     *
     * 语义：
     * - 每个心跳触拍调用 [onTick]（speed 来自 getCurrentSpoofedMotion，缺 config/取不到 motion 时按静止处理，
     *   与 SensorStepHooker "取不到即停推进"的口径一致）；
     * - 连续 [STATIONARY_TICKS_TO_THROTTLE] 次静止后进入低速档，注入间隔放宽到
     *   [STATIONARY_HEARTBEAT_INTERVAL_MS]；任一 tick 速度超阈值立即回运动档（下个 tick 即注入）；
     * - 纯内存状态、线程单用（仅心跳 TimerTask 线程调用），无需加锁。
     */
    class StationaryThrottle {
        private var stationaryStreak = 0
        /** null = 尚未注入过：首个触拍必注入（冷启动立即有定位帧，不等第一个周期） */
        private var lastInjectAt: Long? = null

        /**
         * 心跳触拍回调。返回 true 表示本触拍应执行注入。
         * @param nowMs SystemClock.elapsedRealtime() 或等价单调时钟
         */
        fun onTick(speed: Float?, nowMs: Long, configIntervalMs: Long): Boolean {
            val isStationary = speed == null || speed <= STATIONARY_SPEED_THRESHOLD
            stationaryStreak = if (isStationary) stationaryStreak + 1 else 0
            // streak 达到阈值的那一拍即切低速档（第 N 个连续静止触拍起放宽间隔）；
            // 切档沿用的判定基准仍是距上次实际注入的间隔，不额外注入一帧
            val interval = if (stationaryStreak >= STATIONARY_TICKS_TO_THROTTLE) {
                STATIONARY_HEARTBEAT_INTERVAL_MS
            } else {
                configIntervalMs
            }
            val last = lastInjectAt
            val due = last == null || nowMs - last >= interval - DUE_JITTER_TOLERANCE_MS
            if (due) lastInjectAt = nowMs
            return due
        }
    }
}
