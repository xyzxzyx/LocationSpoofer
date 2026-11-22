package com.vincenthzr.locationspoofer.xposed.hooks.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B42-F12 回归测试：畸形 scanRecordHex 不得静默产出垃圾广播字节，
 * 必须回退 defaultIBeacon 兜底；合法 hex 的各封装格式行为保持不变。
 */
class BluetoothScanRecordBuilderTest {

    // defaultIBeacon 兜底包：Flags(02 01 06) + 1A FF 4C 00 02 15 + UUID(16) + Major/Minor/TxPower(5)，共 30 字节
    private val fallbackPrefix = byteArrayOf(
        0x02, 0x01, 0x06, 0x1A, 0xFF.toByte(), 0x4C, 0x00, 0x02, 0x15
    )

    private fun assertDefaultIBeaconFallback(bytes: ByteArray) {
        assertEquals("兜底包总长应为 30 字节（无名称 AD）", 30, bytes.size)
        for (i in fallbackPrefix.indices) {
            assertEquals("兜底包前缀第 $i 字节", fallbackPrefix[i], bytes[i])
        }
        assertEquals("兜底包末字节", 0xC5.toByte(), bytes[29])
    }

    @Test
    fun `malformed even-length hex falls back to default ibeacon`() {
        // 修复前：'NF' → 02 01 06 02 FF FF（Character.digit 静默折算垃圾字节，catch 永不触发）
        val bytes = buildScanRecordBytes("", "NF", "")
        assertDefaultIBeaconFallback(bytes)
        // 明确排除旧 bug 产出：长度 6 且第 4 字节为 0x02 的垃圾封装
        assertTrue("不得产出 6 字节垃圾包", bytes.size != 6)
    }

    @Test
    fun `non-ascii hex falls back to default ibeacon`() {
        // 修复前：'中文' → 02 01 06 02 FF EF
        val bytes = buildScanRecordBytes("", "中文", "")
        assertDefaultIBeaconFallback(bytes)
    }

    @Test
    fun `mixed garbage hex falls back to default ibeacon`() {
        // 合法前缀夹带垃圾字符：整体无效，不部分转换
        val bytes = buildScanRecordBytes("", "020106ZX", "")
        assertDefaultIBeaconFallback(bytes)
    }

    @Test
    fun `odd-length hex truncates before validation`() {
        // 奇数长度按旧行为先截断再校验：'NF5' 截断为 'NF' → 非 hex → 兜底
        val bytes = buildScanRecordBytes("", "NF5", "")
        assertDefaultIBeaconFallback(bytes)
    }

    @Test
    fun `valid full TLV payload passes through unchanged`() {
        val hex = "0201061AFF4C000215FDA50693A4E24FB1AFCFC6EB0764782500010001C5"
        val expected = byteArrayOf(
            0x02, 0x01, 0x06, 0x1A, 0xFF.toByte(), 0x4C, 0x00, 0x02, 0x15,
            0xFD.toByte(), 0xA5.toByte(), 0x06, 0x93.toByte(),
            0xA4.toByte(), 0xE2.toByte(), 0x4F, 0xB1.toByte(),
            0xAF.toByte(), 0xCF.toByte(), 0xC6.toByte(), 0xEB.toByte(),
            0x07, 0x64, 0x78, 0x25,
            0x00, 0x01, 0x00, 0x01, 0xC5.toByte()
        )
        assertEquals(expected.toList(), buildScanRecordBytes("", hex, "").toList())
    }

    @Test
    fun `valid manufacturer data still gets wrapped`() {
        // 格式 4：4C000215 开头的纯 Apple 厂商数据段 → Flags + (len,0xFF) + 原始字节
        val hex = "4C000215FDA50693A4E24FB1AFCFC6EB0764782500010001C5"
        val bytes = buildScanRecordBytes("", hex, "")
        assertEquals(3 + 2 + 25, bytes.size)
        assertEquals(0x02, bytes[0].toInt() and 0xFF)
        assertEquals(0x1A, bytes[3].toInt() and 0xFF)
        assertEquals(0xFF.toByte(), bytes[4])
        assertEquals(0x4C, bytes[5].toInt() and 0xFF)
    }

    @Test
    fun `pure uuid still gets wrapped`() {
        // 格式 6：32 位纯 UUID → Flags + 1A FF 4C 00 02 15 + UUID + Major/Minor/TxPower
        val bytes = buildScanRecordBytes("", "FDA50693A4E24FB1AFCFC6EB07647825", "")
        assertEquals(3 + 6 + 16 + 5, bytes.size)
        assertEquals(0x1A, bytes[3].toInt() and 0xFF)
        assertEquals(0x02, bytes[7].toInt() and 0xFF)
        assertEquals(0x15, bytes[8].toInt() and 0xFF)
        assertEquals(0xFD.toByte(), bytes[9])
    }

    @Test
    fun `hexStringToByteArray decodes valid hex`() {
        val bytes = hexStringToByteArray("0AF0")
        assertEquals(2, bytes.size)
        assertEquals(0x0A, bytes[0].toInt() and 0xFF)
        assertEquals(0xF0.toByte(), bytes[1])
    }
}
