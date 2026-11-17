package com.vincenthzr.locationspoofer.xposed.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NmeaRewriteTest {

    private fun parseBody(sentence: String): List<String> =
        sentence.removePrefix("$").substringBefore("*").split(",")

    @Test
    fun `checksum matches xor algorithm`() {
        // G(0x47)^P(0x50)^G^G^A(0x41) = 0x56
        assertEquals("56", NmeaRewrite.checksum("GPGGA"))
    }

    @Test
    fun `gsa sentence has 18 fields and consistent slots`() {
        val sentence = NmeaRewrite.gsaSentence(10)
        val fields = parseBody(sentence)
        assertEquals(18, fields.size)
        assertEquals("GPGSA", fields[0])
        assertEquals("A", fields[1])
        assertEquals("3", fields[2])
        // satellite_count=10 → 前 10 个 PRN 槽非空、后 2 个为空
        for (i in 0 until 10) assertTrue("PRN slot $i should be filled", fields[3 + i].isNotEmpty())
        for (i in 10 until 12) assertEquals("", fields[3 + i])
        assertEquals(NmeaRewrite.PDOP, fields[15])
        assertEquals(NmeaRewrite.HDOP, fields[16])
        assertEquals(NmeaRewrite.VDOP, fields[17])
    }

    @Test
    fun `gsv sentences group by constellation and totals match`() {
        val sentences = NmeaRewrite.gsvSentences(20, 0L)
        // satellite_count=20 → 四星座轮转各 5 颗 → 每个星座 total=2、size=5
        val bds = sentences.filter { it.startsWith("\$BDGSV") }
        val gps = sentences.filter { it.startsWith("\$GPGSV") }
        assertEquals(2, bds.size)
        assertEquals(2, gps.size)
        for (s in bds) {
            val f = parseBody(s)
            assertEquals(2, f[1].toInt())
            assertEquals(5, f[3].toInt())
        }
        for (s in gps) {
            val f = parseBody(s)
            assertEquals(2, f[1].toInt())
            assertEquals(5, f[3].toInt())
        }
        // 每句行结构：4 行 × 4 字段（缺失行以空字段占位）
        for (s in sentences) assertEquals(20, parseBody(s).size)
    }

    @Test
    fun `rewriteGsa replaces prns and dop`() {
        val fields = mutableListOf(
            "GPGSA", "M", "1", "07", "08", "09", "10", "11", "12", "13", "14", "15", "16", "17", "18",
            "2.5", "1.6", "1.3"
        )
        assertTrue(NmeaRewrite.rewriteGsa(fields, 10))
        assertEquals("A", fields[1])
        assertEquals("3", fields[2])
        // 模板第一颗卫星是 GPS SVID 01（四星座轮转）
        assertEquals("01", fields[3])
        assertEquals(NmeaRewrite.PDOP, fields[15])
        assertEquals(NmeaRewrite.HDOP, fields[16])
        assertEquals(NmeaRewrite.VDOP, fields[17])
    }

    @Test
    fun `rewriteGsa pads short sentences`() {
        val fields = mutableListOf("GNGSA", "A", "3", "07", "08")
        assertTrue(NmeaRewrite.rewriteGsa(fields, 10))
        assertEquals(18, fields.size)
        assertEquals(NmeaRewrite.VDOP, fields[17])
    }

    @Test
    fun `rewriteGsv rewrites rows keeping structure`() {
        val fields = mutableListOf(
            "GPGSV", "3", "1", "12",
            "01", "65", "045", "41", "02", "55", "120", "38",
            "03", "45", "210", "36", "04", "38", "090", "39"
        )
        assertTrue(NmeaRewrite.rewriteGsv("GPGSV", fields, 20, 0L))
        // 四星座轮转：count=20 时 GPS 星座共 5 颗 → total=2，句 1 有 4 行
        assertEquals(2, fields[1].toInt())
        assertEquals(5, fields[3].toInt())
        assertEquals("01", fields[4])
        assertEquals(20, fields.size)
    }

    @Test
    fun `rewriteGsv drops sentences beyond mock sequence`() {
        // satellite_count=20 → GPS 星座只有 2 句；真实句序 seq=3 超出 → 丢弃
        val fields = mutableListOf("GPGSV", "3", "3", "12", "01", "65", "045", "41")
        assertFalse(NmeaRewrite.rewriteGsv("GPGSV", fields, 20, 0L))
    }

    @Test
    fun `rewriteGsv drops unknown constellation talkers`() {
        val fields = mutableListOf("GQGSV", "1", "1", "4", "01", "65", "045", "41")
        assertFalse(NmeaRewrite.rewriteGsv("GQGSV", fields, 20, 0L))
    }

    @Test
    fun `rewriteGsv handles dollar prefix and bds talker`() {
        val fields = mutableListOf("\$BDGSV", "2", "1", "6", "201", "70", "060", "42")
        assertTrue(NmeaRewrite.rewriteGsv("\$BDGSV", fields, 10, 0L))
        // 四星座轮转：count=10 → BDS 3 颗 → total=1
        assertEquals(1, fields[1].toInt())
        assertEquals(3, fields[3].toInt())
    }

    @Test
    fun `small satellite counts always include gps rows`() {
        // 回归：旧模板 BDS 优先 + satellite_count=10（UI 默认）时模拟出 10 颗全北斗，
        // 只统计 GPS 星座的 App 会看到 0 颗 GPS 而判"无 GPS 信号"。
        // 轮转布局下任意 4~32 颗都必须含 GPS 与北斗。
        for (count in 4..32) {
            val rows = GnssConstellationTable.svRows(count, 0L, false)
            assertTrue(
                "count=$count should contain GPS satellites",
                rows.any { it.constellation == GnssConstellationTable.GPS }
            )
            assertTrue(
                "count=$count should contain BDS satellites",
                rows.any { it.constellation == GnssConstellationTable.BDS }
            )
        }
        // NMEA 侧同口径：GPGSV 必须存在
        val sentences = NmeaRewrite.gsvSentences(10, 0L)
        assertTrue(sentences.any { it.startsWith("\$GPGSV") })
        assertTrue(sentences.any { it.startsWith("\$BDGSV") })
    }

    // =========================================================================
    // 系统级 NMEA 派发兜底（hookGnssNmeaDispatch）：扇出方法返回 void 无法整句丢弃，
    // GSV 超出模拟星历 / 未知句型时清空内容但保留句结构，校验和必须仍然有效
    // =========================================================================

    private fun assertChecksumValid(sentence: String) {
        val body = sentence.removePrefix("$").substringBefore("*")
        val checksum = sentence.substringAfter("*")
        assertEquals(checksum, NmeaRewrite.checksum(body))
    }

    @Test
    fun `blankGsvSentence clears rows and keeps structure for known talker`() {
        val fields = mutableListOf(
            "GPGSV", "3", "3", "12",
            "17", "23", "188", "27", "19", "15", "205", "31",
            "23", "41", "097", "39", "25", "09", "315", "35"
        )
        val blanked = NmeaRewrite.blankGsvSentence(fields, 20)
            ?: throw AssertionError("GSV sentence should be blankable")
        assertChecksumValid(blanked)
        val out = parseBody(blanked)
        // 句结构保留：talker / total / seq 原样，字段总数不变（4 行 × 4 空字段）
        assertEquals("GPGSV", out[0])
        assertEquals("3", out[1])
        assertEquals("3", out[2])
        assertEquals(fields.size, out.size)
        // 在视数换成模拟口径（count=20 → GPS 星座 5 颗），卫星行全空
        assertEquals("5", out[3])
        for (i in 4 until out.size) assertEquals("", out[i])
    }

    @Test
    fun `blankGsvSentence uses zero in-view for unknown talker`() {
        val fields = mutableListOf("GQGSV", "1", "1", "4", "01", "65", "045", "41")
        val blanked = NmeaRewrite.blankGsvSentence(fields, 20)
            ?: throw AssertionError("GSV sentence should be blankable")
        assertChecksumValid(blanked)
        val out = parseBody(blanked)
        assertEquals("GQGSV", out[0])
        assertEquals("0", out[3])
        for (i in 4 until out.size) assertEquals("", out[i])
    }

    @Test
    fun `blankGsvSentence returns null for non gsv sentences`() {
        val fields = mutableListOf("GPRMC", "123456.00", "A", "3726.0")
        assertEquals(null, NmeaRewrite.blankGsvSentence(fields, 20))
    }

    @Test
    fun `blankGenericSentence keeps type and checksum only`() {
        val fields = mutableListOf("GNGNS", "11", "3726.0", "N", "12203.0", "E", "1", "12", "0.9", "1.1", "2.0", "3")
        val blanked = NmeaRewrite.blankGenericSentence(fields)
            ?: throw AssertionError("generic sentence should be blankable")
        assertChecksumValid(blanked)
        val out = parseBody(blanked)
        assertEquals(fields.size, out.size)
        assertEquals("GNGNS", out[0])
        for (i in 1 until out.size) assertEquals("", out[i])
    }
}
