package com.vincenthzr.locationspoofer.utils

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B28-F1：fetchCellData 输入域校验与 BBOX 生成规格化。
 * 近极纬度（如 90）曾会 clamp 出倒置/零面积的 BBOX，服务端 400 被 lastFailure 误报成
 * SERVER_ERROR 并浪费每日配额；跨经线的环框同理。修复后倒置/塌缩框直接丢弃。
 */
class OpenCellIdClientTest {

    private val client = OpenCellIdClient()

    private fun List<OpenCellIdClient.BBox>.assertAllWellOrdered() {
        assertTrue("搜索框不应为空", isNotEmpty())
        forEach { box ->
            assertTrue("latMin < latMax：$box", box.latMin < box.latMax)
            assertTrue("lonMin < lonMax：$box", box.lonMin < box.lonMax)
            assertTrue(box.latMin >= -90.0 && box.latMax <= 90.0)
            assertTrue(box.lonMin >= -180.0 && box.lonMax <= 180.0)
        }
    }

    @Test
    fun `plain location yields the full 26-box search pattern`() {
        val boxes = client.buildSearchBoxes(31.2304, 121.4737)
        assertEquals(26, boxes.size)
        boxes.assertAllWellOrdered()
    }

    @Test
    fun `near-pole location produces no inverted or zero-area boxes`() {
        // 修复前：lat=90 时 10/26 个环框倒置；修复后倒置/塌缩框直接丢弃
        val boxes = client.buildSearchBoxes(90.0, 0.0)
        boxes.assertAllWellOrdered()
        // 极点正上方的中央框与朝极方向的环框被丢弃，不留下 clamp 后 latMin==latMax==90 的框
        assertTrue(boxes.none { it.latMin == 90.0 && it.latMax == 90.0 })
    }

    @Test
    fun `legal near-pole latitude keeps the full coverage`() {
        // 合法近极输入（不触及钳制边界）不再受影响，搜索框一个不少
        val boxes = client.buildSearchBoxes(89.9, 0.0)
        assertEquals(26, boxes.size)
        boxes.assertAllWellOrdered()
    }

    @Test
    fun `boxes that would cross the antimeridian are dropped`() {
        val boxes = client.buildSearchBoxes(0.0, 179.995)
        boxes.assertAllWellOrdered()
        // 跨经线的框被丢弃，但经线另一侧的有效框保留
        assertTrue(boxes.size < 26)
    }

    @Test
    fun `longitude wraps into the normalized range`() {
        assertEquals(175.0, client.normalizeLongitude(-185.0), 1e-9)
        assertEquals(-170.0, client.normalizeLongitude(190.0), 1e-9)
        assertEquals(-180.0, client.normalizeLongitude(180.0), 1e-9)
        assertEquals(-180.0, client.normalizeLongitude(-180.0), 1e-9)
        assertEquals(0.0, client.normalizeLongitude(0.0), 1e-9)
        assertEquals(179.99, client.normalizeLongitude(179.99), 1e-9)
    }

    @Test
    fun `non-finite input is rejected without a network call`() = runBlocking {
        assertEquals(OnlineLookup.NoData, client.fetchCellData(Double.NaN, 0.0, "token"))
        assertEquals(OnlineLookup.NoData, client.fetchCellData(0.0, Double.POSITIVE_INFINITY, "token"))
    }

    @Test
    fun `blank token is rejected before any lookup`() = runBlocking {
        assertEquals(OnlineLookup.Unauthorized, client.fetchCellData(31.0, 121.0, "  "))
    }
}
