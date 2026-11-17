package com.vincenthzr.locationspoofer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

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
            // 慢漂移 1.83m + 中频游走 0.82m + 高频抖动 0.36m 的上界（3.01m ≈ 0.0000271°）
            assertTrue("lat 偏移超界: $dLat", abs(dLat) <= 0.0000271)
            assertTrue("lng 偏移超界: $dLng", abs(dLng) <= 0.0000271)
        }
    }

    @Test
    fun `drift is actually visible not just present`() {
        // 2026-11-17 排查：正弦叠加大部分时间停在 RMS 附近，峰值幅值 ≠ 实际观感——
        // 旧版标称 2.4m 峰值但合成矢量 RMS 仅 0.52m，地图缩放下肉眼不可见。
        // 新版必须保证：合成矢量 RMS ≥ 0.75m（抖动感的主要来源），且峰值 ≤ 3.4m
        // （不超出自报精度圈 1.5~3.5m，偏移不出圈才不构成矛盾）。采样 24h 覆盖全部慢周期。
        val jitter = LocationJitter()
        val mPerDeg = 111_000.0
        var sumR2 = 0.0
        var maxR = 0.0
        val n = 216_000 // 24h @ 400ms
        for (i in 0 until n) {
            val (dLat, dLng) = jitter.drift(i * 0.4)
            val r = sqrt(dLat * dLat + dLng * dLng) * mPerDeg
            sumR2 += r * r
            if (r > maxR) maxR = r
        }
        val rms = sqrt(sumR2 / n)
        assertTrue("合成矢量 RMS $rms m 仍不可见（需 ≥0.75）", rms >= 0.75)
        assertTrue("合成矢量峰值 $maxR m 超出精度圈（需 ≤3.4）", maxR <= 3.4)
    }

    @Test
    fun `per tick displacement stays within speed budget`() {
        // 相邻 400ms tick 的抖动位移：最坏瞬时速度 ≤3.9 m/s，不触发速度校验
        val jitter = LocationJitter()
        var prev = jitter.drift(0.0)
        var maxStep = 0.0
        for (i in 1..90_000) { // 10h @ 400ms
            val cur = jitter.drift(i * 0.4)
            val step = sqrt(
                (cur.first - prev.first).let { it * it } +
                    (cur.second - prev.second).let { it * it }
            ) * 111_000.0
            if (step > maxStep) maxStep = step
            prev = cur
        }
        assertTrue("相邻 tick 位移 $maxStep m 超预算（需 ≤1.56m = 3.9m/s × 0.4s）", maxStep <= 1.56)
    }

    @Test
    fun `stationary sessions still get jitter`() {
        // 定点模式：RouteEngine 输出恒定坐标，抖动必须仍然生效——
        // 真实 GPS 静止时也有噪声，坐标完全冻结是反检测特征。
        // （Hook 层的 isStationary 旁路已移除，此处保证数学层在定点场景下的形态。）
        val jitter = LocationJitter()
        var distinct = 0
        var prev = jitter.drift(1_700_000_000.0)
        for (i in 1..100) {
            val cur = jitter.drift(1_700_000_000.0 + i * 0.4)
            if (cur != prev) distinct++
            prev = cur
        }
        assertTrue("定点模式下抖动样本几乎不变（$distinct/100 distinct）", distinct >= 90)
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
