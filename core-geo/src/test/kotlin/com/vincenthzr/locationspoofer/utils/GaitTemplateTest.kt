package com.vincenthzr.locationspoofer.utils

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GaitTemplateTest {

    /** 用内置步态波形合成一段"边走边录"的数据：固定步频、带逐步力度差异和传感器噪声，采样间隔也带抖动 */
    private fun syntheticWalk(cadenceSpm: Double, seconds: Double, speed: Double = 1.3): List<AccelSample> {
        val session = MotionRealism.Session(42L, MotionRealism.Level.MEDIUM, 0)
        val rnd = Random(7)
        val out = ArrayList<AccelSample>()
        var tNanos = 1_000_000_000L
        val end = tNanos + (seconds * 1e9).toLong()
        while (tNanos < end) {
            val steps = cadenceSpm / 60.0 * (tNanos - 1_000_000_000L) / 1e9
            val a = session.accelerometer(steps, speed, null)
            out += AccelSample(tNanos, a[0], a[1], a[2])
            tNanos += 10_000_000L + rnd.nextInt(2_000_000) // ~100Hz，间隔有抖动
        }
        return out
    }

    @Test
    fun `extracts cadence and a template from a walking recording`() {
        val result = GaitTemplate.extract(syntheticWalk(110.0, 20.0))
        assertTrue(result is GaitTemplate.Extraction.Success)
        val template = (result as GaitTemplate.Extraction.Success).template
        assertEquals(110.0, template.cadenceSpm.toDouble(), 4.0)
        assertTrue(template.strideCount >= GaitTemplate.MIN_STRIDES)
        // 模板保留重力：竖直轴一个周期的均值约等于 g
        assertEquals(9.8, template.z.average(), 0.3)
    }

    @Test
    fun `extracts running cadence too`() {
        val result = GaitTemplate.extract(syntheticWalk(170.0, 15.0, speed = 3.2))
        assertTrue(result is GaitTemplate.Extraction.Success)
        assertEquals(170.0, (result as GaitTemplate.Extraction.Success).template.cadenceSpm.toDouble(), 6.0)
    }

    @Test
    fun `rejects recordings that are too short or have no rhythm`() {
        val short = GaitTemplate.extract(syntheticWalk(110.0, 3.0))
        assertEquals(GaitTemplate.Reason.TOO_SHORT, (short as GaitTemplate.Extraction.Failure).reason)

        val rnd = Random(3)
        val still = (0 until 1500).map { AccelSample(it * 10_000_000L, 0f, 0f, 9.8f + (rnd.nextGaussian() * 0.02).toFloat()) }
        val result = GaitTemplate.extract(still)
        assertTrue(result is GaitTemplate.Extraction.Failure)
    }

    @Test
    fun `encode and decode round trip`() {
        val template = (GaitTemplate.extract(syntheticWalk(110.0, 20.0)) as GaitTemplate.Extraction.Success).template
        val decoded = GaitTemplate.decode(template.encode())
        assertNotNull(decoded)
        assertEquals(template.cadenceSpm, decoded!!.cadenceSpm)
        assertEquals(template.strideCount, decoded.strideCount)
        for (i in 0 until GaitTemplate.SAMPLES) {
            assertEquals(template.z[i], decoded.z[i], 0.001f)
        }
        assertNull(GaitTemplate.decode("garbage"))
        assertNull(GaitTemplate.decode(""))
    }

    @Test
    fun `decode rejects non-finite samples oversized input and out-of-range cadence (B31-F1)`() {
        val template = (GaitTemplate.extract(syntheticWalk(110.0, 20.0)) as GaitTemplate.Extraction.Success).template
        val valid = template.encode()

        // 只把第一条 x 轴样本替换成非法值，样本数保持 64（避免退化成样本数错误）
        fun withFirstXSample(replacement: String): String {
            val parts = valid.split(';').toMutableList()
            val x = parts[3].split(',').toMutableList()
            x[0] = replacement
            parts[3] = x.joinToString(",")
            return parts.joinToString(";")
        }

        // NaN / Infinity 会被 Float.parseFloat 接受，decode 必须拒绝
        val nanSample = withFirstXSample("NaN")
        val infSample = withFirstXSample("1e40")
        assertTrue(nanSample != valid && infSample != valid)
        assertNull(GaitTemplate.decode(nanSample))
        assertNull(GaitTemplate.decode(infSample))

        // 超长串：解析前直接限长拒绝，不给巨量 toFloat 解析付费的机会
        val giant = "v1;110;8;" + "0.0,".repeat(200_000)
        assertTrue(giant.length > GaitTemplate.MAX_ENCODED_LENGTH)
        assertNull(GaitTemplate.decode(giant))

        // cadence/strides：非数字或越界一律 null
        val axes = (0 until GaitTemplate.SAMPLES).joinToString(",") { "1.000" }
        assertNull(GaitTemplate.decode("v1;abc;8;$axes"))
        assertNull(GaitTemplate.decode("v1;19;8;$axes"))
        assertNull(GaitTemplate.decode("v1;301;8;$axes"))
        assertNull(GaitTemplate.decode("v1;110;-1;$axes"))
    }

    @Test
    fun `playback keeps the gravity mean while scaling the dynamic part`() {
        val template = (GaitTemplate.extract(syntheticWalk(110.0, 20.0)) as GaitTemplate.Extraction.Success).template
        val n = 1000
        val normal = (0 until n).map { template.sample(it.toDouble() / n, 1.0)[2] }
        val strong = (0 until n).map { template.sample(it.toDouble() / n, 1.5)[2] }
        assertEquals(normal.average(), strong.average(), 0.01)
        assertTrue(strong.max() - strong.min() > normal.max() - normal.min())
    }
}
