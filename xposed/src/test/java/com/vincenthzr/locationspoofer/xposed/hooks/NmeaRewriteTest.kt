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
    fun `gsa sentences have 18 fields and per-constellation slots`() {
        val sentences = NmeaRewrite.gsaSentences(10)
        // count=10 → 轮转前 10 颗：GPS/BDS 各 3、GLONASS/Galileo 各 2 → 4 句 GSA
        assertEquals(4, sentences.size)
        var totalPrns = 0
        for (s in sentences) {
            val f = parseBody(s)
            assertEquals(18, f.size)
            assertEquals("A", f[1])
            assertEquals("3", f[2])
            assertEquals(NmeaRewrite.PDOP, f[15])
            assertEquals(NmeaRewrite.HDOP, f[16])
            assertEquals(NmeaRewrite.VDOP, f[17])
            val prns = f.subList(3, 15).filter { it.isNotEmpty() }
            // 句内无重复 PRN（星座内 svid 各自 1~8 唯一、GLONASS 走 svid+64 编号域）
            assertEquals("duplicate PRN within $s", prns.size, prns.toSet().size)
            totalPrns += prns.size
        }
        // 全部 GSA 句 PRN 总数 == satellite_count（与 GGA 第 8 字段 / GnssStatus usedInFix 对齐）
        assertEquals(10, totalPrns)
    }

    @Test
    fun `gsa sentences group by constellation with per-sentence talker`() {
        val sentences = NmeaRewrite.gsaSentences(20)
        // 逐句 talker 正确：星座顺序 GPS → BDS → GLONASS → Galileo；出站北斗是标准 GB（非 BD）
        assertEquals(listOf("GPGSA", "GBGSA", "GLGSA", "GAGSA"), sentences.map { parseBody(it)[0] })
        // count=20 → 每星座 5 颗：每句 5 个 PRN 槽、其余空
        val gb = parseBody(sentences.first { it.startsWith("\$GBGSA") })
        assertEquals(5, gb.subList(3, 15).count { it.isNotEmpty() })
        assertEquals("", gb[8])
        // GLONASS 编号域：svid+64（65~96）
        val glPrns = parseBody(sentences.first { it.startsWith("\$GLGSA") })
            .subList(3, 15).filter { it.isNotEmpty() }.map { it.toInt() }
        assertTrue(glPrns.all { it in 65..96 })
        var totalPrns = 0
        for (s in sentences) {
            val prns = parseBody(s).subList(3, 15).filter { it.isNotEmpty() }
            assertEquals(prns.size, prns.toSet().size)
            totalPrns += prns.size
        }
        assertEquals(20, totalPrns)
    }

    @Test
    fun `rewriteGsa fills only talker constellation numbering domain`() {
        // GLONASS：槽位只含 svid+64 编号域，真实混装 PRN（07/08/09…）全部清除
        val gl = mutableListOf(
            "GLGSA", "M", "1", "07", "08", "65", "66", "67", "09", "10",
            "11", "12", "13", "14", "75", "2.5", "1.6", "1.3"
        )
        assertTrue(NmeaRewrite.rewriteGsa(gl, 20))
        assertEquals(listOf("65", "66", "67", "68", "69"), gl.subList(3, 8))
        assertTrue(gl.subList(8, 15).all { it.isEmpty() })
        // 北斗标准 talker GB 与历史扩展 BD 都映射到 BDS 编号域（1~8），真实 GNSS 混装 PRN 清除
        for (head in listOf("GBGSA", "BDGSA")) {
            val fields = mutableListOf(
                head, "A", "3", "201", "202", "12", "18", "24", "30", "36",
                "07", "08", "09", "10", "11", "2.5", "1.6", "1.3"
            )
            assertTrue(NmeaRewrite.rewriteGsa(fields, 20))
            val slots = fields.subList(3, 15).filter { it.isNotEmpty() }.map { it.toInt() }
            // count=20 → BDS 5 颗，svid 1~5
            assertEquals(listOf(1, 2, 3, 4, 5), slots)
            assertTrue(slots.all { it in 1..8 })
        }
    }

    @Test
    fun `rewriteGsa blanks unknown talker instead of failing open`() {
        // 回归 B47-X1：旧实现仅接受 GP/GN/GL/BD/GA，$QZGSA 返回 false → App 进程 fail-open
        // 路径把真实 GSA 原句带有效校验和放行。改后必须改写成功：句结构保留、卫星槽全空、
        // DOP 为模拟口径——任何 talker 输入都无真实星历残留
        val fields = mutableListOf(
            "QZGSA", "A", "3", "193", "194", "195", "01", "02", "03", "04",
            "05", "06", "07", "08", "09", "1.5", "1.2", "1.0"
        )
        assertTrue(NmeaRewrite.rewriteGsa(fields, 20))
        assertEquals(18, fields.size)
        assertEquals("A", fields[1])
        assertEquals("3", fields[2])
        for (i in 3 until 15) assertEquals("PRN slot $i must be blank", "", fields[i])
        assertEquals(NmeaRewrite.PDOP, fields[15])
        assertEquals(NmeaRewrite.HDOP, fields[16])
        assertEquals(NmeaRewrite.VDOP, fields[17])
    }

    @Test
    fun `rewriteGsa truncates trailing columns beyond standard 18 fields`() {
        // 18+2 列带尾部附加列的真实 GSA：改写后固定 18 列，真实尾列不残留（B39-F7/B47-F2）
        val fields = mutableListOf(
            "GPGSA", "A", "3", "07", "19", "28", "31", "12", "24", "25", "13", "06", "22", "02", "18",
            "2.5", "1.6", "1.3", "1", "2"
        )
        assertEquals(20, fields.size)
        assertTrue(NmeaRewrite.rewriteGsa(fields, 10))
        assertEquals(18, fields.size)
        assertEquals(NmeaRewrite.PDOP, fields[15])
        assertEquals(NmeaRewrite.HDOP, fields[16])
        assertEquals(NmeaRewrite.VDOP, fields[17])
        // count=10 → GPS 3 颗（svid 1~3），真实 PRN 全部清除
        assertEquals(listOf("01", "02", "03"), fields.subList(3, 6))
        assertTrue(fields.subList(6, 15).all { it.isEmpty() })
    }

    @Test
    fun `gsv sentences group by constellation and totals match`() {
        val sentences = NmeaRewrite.gsvSentences(20, 0L)
        // satellite_count=20 → 四星座轮转各 5 颗 → 每个星座 total=2、size=5。
        // 出站北斗 talker 是标准 GB（B39-F8）；BD 仅入站兼容
        val bds = sentences.filter { it.startsWith("\$GBGSV") }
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
    fun `rewriteGsv truncates 21 field sentence with real signal id`() {
        // 回归 B39-F7/B47-F2：21 字段含真实 signalID 的 GSV——旧实现截断到 20 后又把
        // fields[19]（第 4 行 CN0 槽）覆盖成 "1"；改后固定 20 列、CN0 槽保持模拟口径，
        // 真实尾字段（signalID=1）不存活
        val fields = mutableListOf(
            "GPGSV", "3", "1", "12",
            "01", "65", "045", "41", "02", "55", "120", "38",
            "03", "45", "210", "36", "04", "38", "090", "39", "1"
        )
        assertEquals(21, fields.size)
        assertTrue(NmeaRewrite.rewriteGsv("GPGSV", fields, 20, 0L))
        assertEquals(20, fields.size)
        // 第 4 行是模拟卫星，CN0 槽必须是模拟口径而非 '1'；真实 signalID 列已截断
        val cn0 = fields[19]
        assertTrue("CN0 slot must stay mock (got $cn0)", cn0.isNotEmpty() && cn0 != "1")
        // 与模拟表同源：第 4 行是 GPS 轮转第 4 颗（svid 4），CN0 含 enable_jitter 口径
        val expectedCn0 = "%02d".format(
            GnssConstellationTable.svRows(20, 0L, true)
                .filter { it.constellation == GnssConstellationTable.GPS }[3].cn0.toInt()
        )
        assertEquals(expectedCn0, cn0)
        // 模拟口径：4 行全满（count=20 → GPS 5 颗，句 1 有 4 行）
        for (i in 0 until 4) assertTrue(fields[4 + i * 4].isNotEmpty())
    }

    @Test
    fun `rewriteGsv truncates 24 field sentence with real extra row`() {
        // 24 字段含真实整行（PRN/仰角/方位/CN0）的超长 GSV：改写后固定 20 列，
        // 真实第 5 行（17/23/188/27）不得存活
        val fields = mutableListOf(
            "GPGSV", "3", "1", "12",
            "01", "65", "045", "41", "02", "55", "120", "38",
            "03", "45", "210", "36", "04", "38", "090", "39",
            "17", "23", "188", "27"
        )
        assertEquals(24, fields.size)
        assertTrue(NmeaRewrite.rewriteGsv("GPGSV", fields, 20, 0L))
        assertEquals(20, fields.size)
        assertTrue(fields.subList(4, 20).none { it == "17" || it == "188" || it == "27" })
        // 满行槽位全为模拟 PRN（svid 1~8 / GLONASS 65~96 域之外不出现真实混装）
        for (i in 0 until 4) assertTrue(fields[4 + i * 4].isNotEmpty())
    }

    @Test
    fun `rewriteGsv keeps mock cn0 in last slot on full four rows`() {
        // 回归：count=32 → 每星座 8 颗 → 句 1 满 4 行；旧实现 fields[19]（第 4 行 CN0）
        // 每次都被覆盖成 '1'，与 GSV/GnssStatus 的模拟 CN0 口径矛盾
        val fields = mutableListOf(
            "GPGSV", "3", "1", "12",
            "01", "65", "045", "41", "02", "55", "120", "38",
            "03", "45", "210", "36", "04", "38", "090", "39"
        )
        assertTrue(NmeaRewrite.rewriteGsv("GPGSV", fields, 32, 0L))
        assertEquals(20, fields.size)
        val mockCn0 = fields[19]
        assertTrue("last slot must keep mock CN0 (got '$mockCn0')", mockCn0.isNotEmpty() && mockCn0 != "1")
        // 第 4 行 PRN 是模拟口径 svid 4（GPS 轮转第 4 颗），CN0 与模拟表同源
        assertEquals("04", fields[16])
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
    fun `elevation steps smoothly across consecutive seconds`() {
        // 回归 B38-F2/B38-F4：旧实现 elevation=base+(driftStep%10-5) 每 10 秒回绕处
        // 单秒 -9° 跳变。逐秒步进 10 分钟（覆盖多个回绕周期），相邻秒仰角差必须 <1°
        // （现实现 ω=0.05rad/s、幅度 4°，变化率上限 0.2°/s，真实 MEO 量级）。
        val count = 20
        var prev = GnssConstellationTable.svRows(count, 0L, false).map { it.elevation }
        for (t in 1L..600L) {
            val cur = GnssConstellationTable.svRows(count, t, false).map { it.elevation }
            for (i in cur.indices) {
                val delta = kotlin.math.abs(cur[i] - prev[i])
                assertTrue("sat $i elevation jump ${delta}° at t=$t must stay <1°", delta < 1f)
                assertTrue("sat $i elevation ${cur[i]} out of [16,88] at t=$t", cur[i] in 16f..88f)
            }
            prev = cur
        }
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
        // NMEA 侧同口径：GPGSV 必须存在；出站北斗 talker 是标准 GB（B39-F8）
        val sentences = NmeaRewrite.gsvSentences(10, 0L)
        assertTrue(sentences.any { it.startsWith("\$GPGSV") })
        assertTrue(sentences.any { it.startsWith("\$GBGSV") })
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
