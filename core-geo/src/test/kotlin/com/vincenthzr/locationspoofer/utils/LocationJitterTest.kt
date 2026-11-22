package com.vincenthzr.locationspoofer.utils

import org.json.JSONObject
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
    fun `drift radius is capped at 3 meters`() {
        // 2026-11-20：偏移不出精度圈成为构造保证的前提——合成矢量半径硬封顶 3.0m
        val jitter = LocationJitter()
        val mPerDeg = 111_000.0
        repeat(1000) {
            val (dLat, dLng) = jitter.drift(1000.0 * it)
            val r = sqrt(dLat * dLat + dLng * dLng) * mPerDeg
            assertTrue("合成矢量半径 $r m 超出封顶 3.0m", r <= 3.0 + 1e-9)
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
    fun `offset never exceeds reported accuracy circle`() {
        // 2026-11-20 构造保证：任意时刻 |drift(t)| ≤ accuracy(t)。
        // 旧实现两者独立采样，SmoothNoise 值域 [-1,1] 使单轴最坏 3.01m/轴（矢量 ≈4.3m），
        // 约 6% 时刻偏移落在自报精度圈 1.5~3.5m 外；改为耦合后逐时刻成立。
        // 采样 24h@400ms（覆盖全部慢周期）+ 会话盐变体 + 旧版实测易超界的 adversarial 时刻。
        val mPerDeg = 111_000.0
        for (salt in listOf(0L, 0x5EEDL, -123456789L)) {
            val jitter = LocationJitter(salt)
            val n = 216_000 // 24h @ 400ms
            for (i in 0 until n) {
                val t = 1_700_000_000.0 + i * 0.4
                val (dLat, dLng) = jitter.drift(t)
                val r = sqrt(dLat * dLat + dLng * dLng) * mPerDeg
                val acc = jitter.accuracy(t, true).toDouble()
                assertTrue(
                    "t=$t salt=$salt 偏移 $r m 超出自报精度 $acc m",
                    r <= acc + 1e-6
                )
            }
        }
    }

    @Test
    fun `accuracy is a monotone nondecreasing function of drift radius`() {
        // ask 指定的映射形态：clamp(|drift|×k+基值)。半径单调递增的合成序列上，
        // 精度映射必须单调不减（噪声项会破坏逐点单调，故实现不含独立精度噪声）。
        val jitter = LocationJitter()
        // 直接构造半径单调递增的时刻序列不可行（drift 由绝对时间决定），
        // 改为验证映射本身：通过公开 API 反推——radius(t) 与 accuracy(t) 的序关系
        // 在半径严格更大的时刻上必须保持。用 24h 网格找半径排序后校验精度同序（允许相等）。
        val mPerDeg = 111_000.0
        data class Sample(val r: Double, val acc: Double)
        val samples = ArrayList<Sample>(2160)
        for (i in 0 until 2160) { // 24h @ 40s
            val t = 1_700_000_000.0 + i * 40.0
            val (dLat, dLng) = jitter.drift(t)
            samples.add(Sample(sqrt(dLat * dLat + dLng * dLng) * mPerDeg, jitter.accuracy(t, true).toDouble()))
        }
        val sorted = samples.sortedBy { it.r }
        for (i in 1 until sorted.size) {
            assertTrue(
                "半径 ${sorted[i - 1].r} → 精度 ${sorted[i - 1].acc}，" +
                    "更大半径 ${sorted[i].r} → 精度 ${sorted[i].acc} 变小",
                sorted[i].acc >= sorted[i - 1].acc - 1e-9
            )
        }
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

    // ------------------------------------------------ B32-F3 会话盐：派生与跨进程一致性

    @Test
    fun `same salt produces identical waveform across instances`() {
        // 跨进程一致契约：同一会话盐 + 同一绝对时刻 ⇒ 任何实例（进程/通道）算出同一偏移。
        val a = LocationJitter(0x5A17A1L)
        val b = LocationJitter(0x5A17A1L)
        for (i in 0 until 1000) {
            val t = 1_700_000_000.0 + i * 0.4
            assertEquals("t=$t 同盐不同实例偏移不一致", a.drift(t), b.drift(t))
        }
    }

    @Test
    fun `different salts produce different waveforms at the same instant`() {
        // B32-F3 修复目标：盐=0 时所有实例共享旧硬编码种子（跨用户零熵指纹）。
        // 不同用户（不同会话盐）在同一时刻的波形必须可区分。
        val t = 1_700_000_000.0
        val zero = LocationJitter(0L)
        val s1 = LocationJitter(0x5A17A1L)
        val s2 = LocationJitter(0x5A17A2L)
        assertTrue("盐 1 波形与零盐相同", zero.drift(t) != s1.drift(t))
        assertTrue("盐 2 波形与盐 1 相同", s1.drift(t) != s2.drift(t))
        // 盐=0 仍是合法构造（旧硬编码种子），不抛异常、确定
        assertEquals(zero.drift(t), LocationJitter(0L).drift(t))
    }

    @Test
    fun `seedFor mixes salt with high and low halves`() {
        // seedFor = base xor salt xor (salt ushr 32)：32 位盐只动低半区的话，
        // 高半区种子不变会弱化熵混合；公式对高低半区都生效。
        val base = 0x5EEDA1L
        assertEquals(base, LocationJitter.seedFor(base, 0L))
        val salt32 = 0x1234_5678L
        assertEquals(base xor salt32, LocationJitter.seedFor(base, salt32))
        val salt64 = (0x9ABCDEF0L shl 32) or 0x1234_5678L
        assertEquals(base xor salt64 xor (salt64 ushr 32), LocationJitter.seedFor(base, salt64))
    }

    // ------------------------------------------------ B32-F3 会话盐：缺盐兜底语义

    @Test
    fun `session salt reads config salt verbatim`() {
        val salt = 0x1234_5678_9ABC_DEF0L
        val cfg = JSONObject().put("session_salt", salt)
        assertEquals(salt, LocationJitter.sessionSalt(cfg))
        // 有盐时 start_timestamp 不参与（App 侧已在启动时合成）
        cfg.put("start_timestamp", 1_700_000_000_000L)
        assertEquals(salt, LocationJitter.sessionSalt(cfg))
    }

    @Test
    fun `missing salt falls back to start_timestamp derivation not zero`() {
        // 缺盐配置（旧版本 App 写的）：兜底 = start_timestamp xor 固定混合盐，不退回 0L——
        // 盐=0 时 seedFor 退化为旧硬编码种子，等于未修。
        val start = 1_700_000_000_000L
        val cfg = JSONObject().put("start_timestamp", start)
        val salt = LocationJitter.sessionSalt(cfg)
        assertTrue("兜底盐不应为 0", salt != 0L)
        assertTrue("兜底盐不应等于裸 start_timestamp", salt != start)
        // 同一配置重复派生同一盐：跨进程一致（Hook 进程各自从同一配置算出同一盐）
        assertEquals(salt, LocationJitter.sessionSalt(JSONObject(cfg.toString())))
        assertEquals(salt, LocationJitter.sessionSalt(JSONObject().put("start_timestamp", start)))
        // 不同会话起始时刻派生不同盐：会话间有熵
        assertTrue(
            "不同 start_timestamp 派生出相同兜底盐",
            salt != LocationJitter.sessionSalt(JSONObject().put("start_timestamp", start + 1))
        )
        // 显式 session_salt=0（异常配置）视为缺盐，走兜底
        assertEquals(
            salt,
            LocationJitter.sessionSalt(
                JSONObject().put("session_salt", 0L).put("start_timestamp", start)
            )
        )
        // null 配置也走兜底且非零（消费端在配置到达前被调用时不崩、不退回零熵）
        assertTrue(LocationJitter.sessionSalt(null) != 0L)
    }

    @Test
    fun `fallback salt yields waveform distinct from zero-salt hardcoded seeds`() {
        // 兜底盐必须与盐=0（旧硬编码种子）的波形不同——否则兜底等于未修
        val cfg = JSONObject().put("start_timestamp", 1_700_000_000_000L)
        val fallback = LocationJitter(LocationJitter.sessionSalt(cfg))
        val zero = LocationJitter()
        for (i in 0 until 2000) {
            val t = 1_700_000_000.0 + i * 0.4
            if (fallback.drift(t) != zero.drift(t)) return
        }
        org.junit.Assert.fail("缺盐兜底波形与零盐硬编码种子在 2000 个采样点上全部相同")
    }
}
