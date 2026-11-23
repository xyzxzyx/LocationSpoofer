package com.vincenthzr.locationspoofer.utils

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InjectCadenceTest {

    // ── heartbeatIntervalMs / motionTickMs：缺省回落 ──

    @Test
    fun `null config returns defaults`() {
        assertEquals(InjectCadence.DEFAULT_HEARTBEAT_INTERVAL_MS, InjectCadence.heartbeatIntervalMs(null))
        assertEquals(InjectCadence.DEFAULT_MOTION_TICK_MS, InjectCadence.motionTickMs(null))
    }

    @Test
    fun `missing keys return defaults`() {
        assertEquals(InjectCadence.DEFAULT_HEARTBEAT_INTERVAL_MS, InjectCadence.heartbeatIntervalMs(JSONObject("{}")))
        assertEquals(InjectCadence.DEFAULT_MOTION_TICK_MS, InjectCadence.motionTickMs(JSONObject("{}")))
    }

    @Test
    fun `valid in-range values are used`() {
        assertEquals(800L, InjectCadence.heartbeatIntervalMs(JSONObject("""{"heartbeat_interval_ms":800}""")))
        assertEquals(2000L, InjectCadence.motionTickMs(JSONObject("""{"motion_tick_ms":2000}""")))
    }

    @Test
    fun `out-of-range values fall back to defaults`() {
        assertEquals(
            InjectCadence.DEFAULT_HEARTBEAT_INTERVAL_MS,
            InjectCadence.heartbeatIntervalMs(JSONObject("""{"heartbeat_interval_ms":100}"""))
        )
        assertEquals(
            InjectCadence.DEFAULT_HEARTBEAT_INTERVAL_MS,
            InjectCadence.heartbeatIntervalMs(JSONObject("""{"heartbeat_interval_ms":5000}"""))
        )
        assertEquals(
            InjectCadence.DEFAULT_MOTION_TICK_MS,
            InjectCadence.motionTickMs(JSONObject("""{"motion_tick_ms":100}"""))
        )
        assertEquals(
            InjectCadence.DEFAULT_MOTION_TICK_MS,
            InjectCadence.motionTickMs(JSONObject("""{"motion_tick_ms":9999}"""))
        )
    }

    // ── StationaryThrottle：状态机 ──

    private fun ticks(
        speeds: List<Float?>,
        intervalMs: Long = InjectCadence.DEFAULT_HEARTBEAT_INTERVAL_MS,
        tickMs: Long = 400L
    ): List<Boolean> {
        val throttle = InjectCadence.StationaryThrottle()
        var now = 0L
        return speeds.map { speed ->
            val due = throttle.onTick(speed, now, intervalMs)
            now += tickMs
            due
        }
    }

    @Test
    fun `first tick always injects`() {
        // lastInjectAt=0 起点即到期，首个触拍必注入（冷启动立即有定位帧）
        assertTrue(ticks(listOf(1.5f))[0])
    }

    @Test
    fun `moving injects at config interval`() {
        // 400ms 触拍 + 400ms 配置周期：每个触拍都到期
        val results = ticks(List(10) { 1.5f })
        assertTrue(results.all { it })
    }

    @Test
    fun `stationary throttles after 5 ticks`() {
        // 400ms 触拍 + 400ms 配置周期：tick0~3（streak 1~4）逐拍注入；
        // tick4 起 streak=5 达阈值切低速档（1500ms），距上次注入 400ms 不足 → 跳过；
        // tick7 距上次注入 1600ms ≥ 1500ms → 恢复注入
        val results = ticks(List(8) { 0.005f })
        assertTrue(results.take(4).all { it })
        assertFalse(results[4])
        assertFalse(results[5])
        assertFalse(results[6])
        assertTrue(results[7])
    }

    @Test
    fun `motion resumes immediately after stationary period`() {
        // 静止 8 tick 进入低速档（tick7 注入）后，一个运动 tick 恢复：
        // streak 归零回配置周期，距上次注入 400ms ≥ 400ms → 注入
        val speeds = List(8) { 0.005f } + listOf(1.5f)
        val results = ticks(speeds)
        assertFalse(results[6])
        assertTrue(results[7])
        assertTrue(results[8])
    }

    @Test
    fun `null speed treated as stationary`() {
        val results = ticks(List(7) { null })
        assertTrue(results.take(4).all { it })
        assertFalse(results[4])
        assertFalse(results[5])
        assertFalse(results[6])
    }

    @Test
    fun `stationary throttle respects larger config interval`() {
        // 配置周期 800ms、触拍 400ms：运动时每 2 个触拍注入一次
        val throttle = InjectCadence.StationaryThrottle()
        var now = 0L
        val results = mutableListOf<Boolean>()
        repeat(6) {
            results.add(throttle.onTick(1.5f, now, 800L))
            now += 400L
        }
        assertEquals(listOf(true, false, true, false, true, false), results)
    }

    @Test
    fun `timer jitter within tolerance does not drop injects at default cadence`() {
        // 真机实测：Timer 触拍有 ±20~50ms 漂移，缺省 400/400 档严格 >= 会丢 ~16% 注入帧。
        // 触拍间隔在 350~450ms 波动时（容差 100ms），每个触拍都应注入（旧行为契约）
        val throttle = InjectCadence.StationaryThrottle()
        var now = 0L
        val jitteredTicks = longArrayOf(352, 448, 371, 409, 385, 431, 396, 367, 442, 398)
        val results = jitteredTicks.map { delta ->
            now += delta
            throttle.onTick(1.5f, now, 400L)
        }
        assertTrue(results.all { it })
    }

    @Test
    fun `tolerance does not cause double inject below tick period`() {
        // 容差不能小于触拍周期导致同一节拍窗口双重注入：
        // 配置周期 400ms、触拍 200ms（极端假设）时仍按 ~400ms 节奏注入而非每拍注入
        val throttle = InjectCadence.StationaryThrottle()
        // 播种：t=0 注入一帧
        assertTrue(throttle.onTick(1.5f, 0L, 400L))
        // 200ms 触拍：距上次 200ms < 400-100=300ms → 跳过
        assertFalse(throttle.onTick(1.5f, 200L, 400L))
    }
}
