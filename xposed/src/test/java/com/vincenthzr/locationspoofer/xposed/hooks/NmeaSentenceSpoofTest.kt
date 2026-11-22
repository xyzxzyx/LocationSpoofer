package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.utils.SpoofedMotion
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NmeaSentenceSpoof（NmeaSpoofing 抽出的纯字符串核心）单测（B47-X2 测试缺口）：
 * - 多句缓冲按 CRLF / 裸 LF 拆句逐句改写再拼接：真实坐标句被改写、输出不含真实内容、
 *   每句校验和有效；failOpen 不可改写句原样透传；failClosed 含不可改写句整串丢弃；
 * - RMC / GGA / GLL 单句改写回归（字段与校验和）；
 * - 分钟进位边界（B39-F6 残留）：分钟格式化恰为 "60.00000" 触发进位、59.999994 不触发、
 *   进位后字段宽度与正常分支恒定一致（不再出现 11 字符 "00.00000000" 宽分钟段）。
 *
 * 期望校验和由测试内独立的 XOR 重实现计算（算法本身由 NmeaRewriteTest 的
 * "GPGGA"→"56" 用例与本文件的 checksum 用例双向钉死）。Hook 层 wiring
 * （altitudeProvider=realisticAltitude(config, effectiveSessionNow(config))、
 * log=XposedBridge.log）不含可测纯逻辑，测试传固定海拔即可镜像同一条改写路径。
 */
class NmeaSentenceSpoofTest {

    /** 测试内独立重实现的 NMEA 校验和（'$' 后 '*' 前逐字符异或） */
    private fun xorChecksum(body: String): String {
        var v = 0
        for (c in body) v = v xor c.code
        return "%02X".format(v)
    }

    private fun parseBody(sentence: String): List<String> =
        sentence.removePrefix("$").substringBefore("*").split(",")

    /** 输出句校验和有效（容忍尾随 CRLF） */
    private fun assertChecksumValid(sentence: String) {
        val body = sentence.removePrefix("$").substringBefore("*")
        val checksum = sentence.substringAfter("*").trim()
        assertEquals("checksum of [$sentence]", xorChecksum(body), checksum)
    }

    // 伪造目标帧（广州）与真实坐标（北京）：改写后真实坐标必须不可见于输出
    private val motion = SpoofedMotion(23.1291, 113.2644, 42.5f, 1.5f)
    private val config = JSONObject().put("satellite_count", 20).put("enable_jitter", true)

    /** 镜像 Hook 层 wiring：rewriteOne = rewriteSingle(one, config, targetLat, targetLng, motion, failClosed) */
    private fun rewriteOne(failClosed: Boolean): (String) -> String? = { one ->
        NmeaSentenceSpoof.rewriteSingle(
            one, config, motion.lat, motion.lng, motion, failClosed,
            altitudeProvider = { 53.2 }
        )
    }

    private val realRmc = "\$GPRMC,010203.00,A,3954.74070,N,11623.44380,E,12.5,123.4,201124,,,A*7F"
    private val realGga = "\$GPGGA,010203.00,3954.74070,N,11623.44380,E,1,12,0.9,53.2,M,0.0,M,,*6B"
    private val realGsv = "\$GPGSV,3,1,12,01,65,045,41,02,55,120,38,03,45,210,36,04,38,090,39*7C"
    private val unknownGngns = "\$GNGNS,11,3954.74070,N,11623.44380,E,1,12,0.9,1.1,2.0,3*4B"

    private val expectedRmcMain = "GPRMC,010203.00,A,2307.74600,N,11315.86400,E,2.92,42.5,201124,,,A"
    private val expectedGgaMain = "GPGGA,010203.00,2307.74600,N,11315.86400,E,1,20,0.8,53.2,M,0.0,M,,"

    /** 改写句保留原句 '$' 前缀（fields[0] 来自按 ',' 拆分，本就含 talker 前的 '$'） */
    private val expectedRmcSentence = "\$" + expectedRmcMain + "*" + xorChecksum(expectedRmcMain)
    private val expectedGgaSentence = "\$" + expectedGgaMain + "*" + xorChecksum(expectedGgaMain)

    // =========================================================================
    // 多句缓冲（B47-X2）：CRLF 与裸 LF 拆句、failOpen 透传 / failClosed 整串丢弃
    // =========================================================================

    @Test
    fun `multi sentence CRLF buffer rewrites every sentence without leaking real coords`() {
        val raw = listOf(realRmc, realGga, realGsv).joinToString("\r\n")
        val out = NmeaSentenceSpoof.rewriteBuffer(raw, rewriteOne(failClosed = false), failClosed = false)!!
        val sentences = out.split("\r\n")
        assertEquals(3, sentences.size)
        assertEquals(expectedRmcSentence, sentences[0])
        assertEquals(expectedGgaSentence, sentences[1])
        val gsv = parseBody(sentences[2])
        // GSV 换成模拟星历口径：count=20 → GPS 星座 5 颗 → total=2、seq=1 in-view=5
        assertEquals("2", gsv[1])
        assertEquals("1", gsv[2])
        assertEquals("5", gsv[3])
        assertEquals(20, gsv.size)
        // 真实坐标不再出现在任何输出句
        assertFalse(out.contains("3954.74070"))
        assertFalse(out.contains("11623.44380"))
        for (s in sentences) assertChecksumValid(s)
    }

    @Test
    fun `multi sentence bare LF buffer behaves the same as CRLF`() {
        val raw = listOf(realRmc, realGga, realGsv).joinToString("\n")
        val out = NmeaSentenceSpoof.rewriteBuffer(raw, rewriteOne(failClosed = false), failClosed = false)!!
        val sentences = out.split("\r\n")
        assertEquals(3, sentences.size)
        assertEquals(expectedRmcSentence, sentences[0])
        assertEquals(expectedGgaSentence, sentences[1])
        assertFalse(out.contains("3954.74070"))
        assertFalse(out.contains("11623.44380"))
    }

    @Test
    fun `failOpen passes unknown sentence through verbatim and rewrites the rest`() {
        val raw = listOf(realRmc, unknownGngns).joinToString("\r\n")
        val out = NmeaSentenceSpoof.rewriteBuffer(raw, rewriteOne(failClosed = false), failClosed = false)!!
        val sentences = out.split("\r\n")
        assertEquals(2, sentences.size)
        assertEquals(expectedRmcSentence, sentences[0])
        // App 进程 failOpen：不可改写句原样透传（进程级输入已被系统派发改写过）
        assertEquals(unknownGngns, sentences[1])
    }

    @Test
    fun `failClosed drops entire buffer when any sentence is unrewritable`() {
        val raw = listOf(realRmc, unknownGngns).joinToString("\r\n")
        assertNull(NmeaSentenceSpoof.rewriteBuffer(raw, rewriteOne(failClosed = true), failClosed = true))
    }

    @Test
    fun `failClosed rewrites fully rewritable buffer`() {
        val raw = listOf(realRmc, realGga, realGsv).joinToString("\r\n")
        val out = NmeaSentenceSpoof.rewriteBuffer(raw, rewriteOne(failClosed = true), failClosed = true)!!
        val sentences = out.split("\r\n")
        assertEquals(3, sentences.size)
        assertEquals(expectedRmcSentence, sentences[0])
        assertEquals(expectedGgaSentence, sentences[1])
        for (s in sentences) assertChecksumValid(s)
    }

    @Test
    fun `blank buffer returns raw unchanged`() {
        assertEquals("", NmeaSentenceSpoof.rewriteBuffer("", rewriteOne(false), false))
        assertEquals("  \r\n \n", NmeaSentenceSpoof.rewriteBuffer("  \r\n \n", rewriteOne(false), false))
    }

    // =========================================================================
    // 单句回归：RMC / GGA / GLL / GSV 丢弃、无校验和句
    // =========================================================================

    @Test
    fun `single RMC sentence regression fields and checksum`() {
        val out = NmeaSentenceSpoof.rewriteSingle(
            "$realRmc\r\n", config, motion.lat, motion.lng, motion,
            failClosed = false, altitudeProvider = { 53.2 }
        )!!
        // 独立句携带尾随 CRLF：尾部逻辑保留校验和之后的行尾
        assertTrue(out.endsWith("\r\n"))
        assertEquals(13, parseBody(out).size)
        assertEquals(
            listOf("GPRMC", "010203.00", "A", "2307.74600", "N", "11315.86400", "E", "2.92", "42.5", "201124", "", "", "A"),
            parseBody(out)
        )
        assertChecksumValid(out)
        assertFalse(out.contains("3954.74070"))
        assertFalse(out.contains("11623.44380"))
    }

    @Test
    fun `single GGA sentence regression satellite count hdop altitude`() {
        val out = NmeaSentenceSpoof.rewriteSingle(
            "$realGga\r\n", config, motion.lat, motion.lng, motion,
            failClosed = false, altitudeProvider = { 53.2 }
        )!!
        assertEquals(
            listOf("GPGGA", "010203.00", "2307.74600", "N", "11315.86400", "E", "1", "20", "0.8", "53.2", "M", "0.0", "M", "", ""),
            parseBody(out)
        )
        assertChecksumValid(out)
    }

    @Test
    fun `single GLL sentence regression`() {
        val gll = "\$GPGLL,3954.74070,N,11623.44380,E,010203.00,A*5F"
        val out = NmeaSentenceSpoof.rewriteSingle(
            gll, config, motion.lat, motion.lng, motion,
            failClosed = false, altitudeProvider = { 53.2 }
        )!!
        assertEquals(
            listOf("GPGLL", "2307.74600", "N", "11315.86400", "E", "010203.00", "A"),
            parseBody(out)
        )
        assertChecksumValid(out)
    }

    @Test
    fun `gsv beyond mock sequence returns null and is skipped from failOpen buffer`() {
        // count=20 → GPS 星座 total=2；真实句序 seq=3 超出 → 单句返回 null（丢弃）
        assertNull(
            NmeaSentenceSpoof.rewriteSingle(
                "\$GPGSV,3,3,12,01,65,045,41*4B", config, motion.lat, motion.lng, motion,
                failClosed = false, altitudeProvider = { 53.2 }
            )
        )
        // failOpen 缓冲：GSV 被跳过，其余句照常输出
        val raw = listOf(realRmc, "\$GPGSV,3,3,12,01,65,045,41*4B").joinToString("\r\n")
        val out = NmeaSentenceSpoof.rewriteBuffer(raw, rewriteOne(false), false)!!
        val sentences = out.split("\r\n")
        assertEquals(1, sentences.size)
        assertEquals(expectedRmcSentence, sentences[0])
    }

    @Test
    fun `sentence without checksum gets one appended`() {
        val bare = "\$GPRMC,010203.00,A,3954.74070,N,11623.44380,E"
        val out = NmeaSentenceSpoof.rewriteSingle(
            bare, config, motion.lat, motion.lng, motion,
            failClosed = false, altitudeProvider = { 53.2 }
        )!!
        val expectedMain = "GPRMC,010203.00,A,2307.74600,N,11315.86400,E"
        assertEquals("\$" + expectedMain + "*" + xorChecksum(expectedMain), out)
        assertChecksumValid(out)
    }

    // =========================================================================
    // 分钟进位边界（B39-F6 残留）：进位触发条件与字段宽度恒定
    // =========================================================================

    @Test
    fun `latitude minute carry triggers at exactly 60_00000 and keeps constant width`() {
        // 39.99999992° → 分钟 59.99999952 → %08.5f 恰为 "60.00000" → 向度进位（B39-F6）
        val (carried, dir) = NmeaSentenceSpoof.latitudeField(39.99999992)
        assertEquals("4000.00000", carried)
        assertEquals("N", dir)
        // 进位后与正常分支同宽：坐标段恒 10 字符（ddmm.mmmmm），不再是 11 字符宽分钟段
        val (normal, _) = NmeaSentenceSpoof.latitudeField(39.912346)
        assertEquals("3954.74076", normal)
        assertEquals(10, carried.length)
        assertEquals(10, normal.length)
    }

    @Test
    fun `latitude minute 59_999994 does not carry`() {
        // 分钟 59.999994 → %08.5f = "59.99999" < "60.00000" → 不进位
        val (field, dir) = NmeaSentenceSpoof.latitudeField(39.0 + 59.999994 / 60.0)
        assertEquals("3959.99999", field)
        assertEquals("N", dir)
    }

    @Test
    fun `longitude minute carry triggers and keeps constant width`() {
        val (carried, dir) = NmeaSentenceSpoof.longitudeField(116.99999992)
        assertEquals("11700.00000", carried)
        assertEquals("E", dir)
        val (normal, _) = NmeaSentenceSpoof.longitudeField(113.2644)
        assertEquals("11315.86400", normal)
        // 坐标段恒 11 字符（dddmm.mmmmm），进位前后一致
        assertEquals(11, carried.length)
        assertEquals(11, normal.length)
    }

    @Test
    fun `hemisphere letters follow sign with absolute coordinate field`() {
        val (latField, latDir) = NmeaSentenceSpoof.latitudeField(-23.1291)
        assertEquals("2307.74600", latField)
        assertEquals("S", latDir)
        val (lngField, lngDir) = NmeaSentenceSpoof.longitudeField(-113.2644)
        assertEquals("11315.86400", lngField)
        assertEquals("W", lngDir)
    }

    // =========================================================================
    // 校验和
    // =========================================================================

    @Test
    fun `checksum matches xor algorithm and tolerates dollar and star suffix`() {
        // 与 NmeaRewrite.checksum 同算法（GPGGA → 56 由 NmeaRewriteTest 钉死）
        assertEquals("56", NmeaSentenceSpoof.checksum("GPGGA"))
        assertEquals("56", NmeaSentenceSpoof.checksum("\$GPGGA"))
        assertEquals("56", NmeaSentenceSpoof.checksum("GPGGA*7A"))
    }
}
