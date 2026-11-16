package com.vincenthzr.locationspoofer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LocationJitterTest {

    private fun driftM(drift: Pair<Double, Double>): Double {
        // 度 → 米（纬度 1e-7 deg ≈ 1.11 m）
        return abs(drift.first) * 111_000.0
    }

    @Test
    fun `drift is deterministic across instances`() {
        // 旧实现是无种子 OU 随机游走：不同进程同一时刻抽到不同偏移（跨进程不一致）。
        // 新实现必须对同一时刻返回完全相同的值，保证 system_server / App 进程 / NMEA 通道一致。
        val a = LocationJitter()
        val b = LocationJitter()
        val t = 1_700_000_000.0
        assertEquals(a.drift(t), b.drift(t))
    }

    @Test
    fun `drift is bounded within amplitude`() {
        val jitter = LocationJitter()
        repeat(1000) {
            val (dLat, dLng) = jitter.drift(1000.0 * it)
            // 慢漂移 2.0m + 高频不规律抖动 0.4m 的上界
            assertTrue("lat 偏移超界: $dLat", abs(dLat) <= 0.000022)
            assertTrue("lng 偏移超界: $dLng", abs(dLng) <= 0.000022)
        }
    }

    @Test
    fun `drift is continuous in time not jumping per frame`() {
        // 旧实现在派发频率下逐帧推进游走（真机实测 10ms 内 8 次派发摆幅 5~8cm）；
        // 新实现是平滑漂移：3ms 内的变化应远小于 0.1m
        val jitter = LocationJitter()
        val (d1lat, d1lng) = jitter.drift(1000.0)
        val (d2lat, d2lng) = jitter.drift(1000.0 + 0.003)
        assertTrue(abs(d1lat - d2lat) * 111_000.0 < 0.1)
        assertTrue(abs(d1lng - d2lng) * 111_000.0 < 0.1)
    }

    @Test
    fun `accuracy stays within 1_5 to 3_5 meters and is deterministic`() {
        val jitter = LocationJitter()
        val t = 1_700_000_000.0
        repeat(200) {
            val a = jitter.accuracy(t + it * 0.5, true)
            assertTrue("accuracy $a out of range", a in 1.5f..3.5f)
        }
        assertEquals(jitter.accuracy(t, true), jitter.accuracy(t, true))
    }

    @Test
    fun `accuracy disabled returns constant`() {
        val jitter = LocationJitter()
        repeat(100) { assertEquals(2.2f, jitter.accuracy(1_700_000_000.0 + it, false), 1e-6f) }
    }

    @Test
    fun `drift and accuracy do not share state`() {
        // 旧实现坐标与精度共用同一个随机流：关抖动期间精度调用照样推进游走。
        // 新实现两者独立：accuracy 的取值不影响 drift。
        val jitter = LocationJitter()
        val before = jitter.drift(5_000.0)
        repeat(500) { jitter.accuracy(5_000.0 + it * 0.1, true) }
        assertEquals(before, jitter.drift(5_000.0))
    }
}
