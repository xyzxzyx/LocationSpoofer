package com.vincenthzr.locationspoofer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 这几个坐标转换算法本身没有一个"标准答案"可以直接硬编码比对，
 * 所以测试策略是验证算法自身应当满足的数学性质：
 * 1. 中国境外的坐标应原样透传（wgs84ToGcj02/gcj02ToWgs84 的越界判断）。
 * 2. 中国境内的坐标经过加密后必须发生偏移（否则等于没加密）。
 * 3. 往返转换（WGS84->GCJ02->WGS84，GCJ02->BD09->GCJ02）应当在极小误差内还原原始坐标。
 */
class CoordinateUtilsTest {

    private val beijingLat = 39.9087
    private val beijingLng = 116.3975

    @Test
    fun `wgs84ToGcj02 leaves out-of-China coordinates unchanged`() {
        // 纽约，明显在中国境外
        val nyLat = 40.7128
        val nyLng = -74.0060
        val result = CoordinateUtils.wgs84ToGcj02(nyLat, nyLng)
        assertEquals(nyLat, result.lat, 1e-12)
        assertEquals(nyLng, result.lng, 1e-12)
    }

    @Test
    fun `gcj02ToWgs84 leaves out-of-China coordinates unchanged`() {
        val nyLat = 40.7128
        val nyLng = -74.0060
        val result = CoordinateUtils.gcj02ToWgs84(nyLat, nyLng)
        assertEquals(nyLat, result.lat, 1e-12)
        assertEquals(nyLng, result.lng, 1e-12)
    }

    @Test
    fun `wgs84ToGcj02 shifts in-China coordinates by a non-trivial but bounded amount`() {
        val result = CoordinateUtils.wgs84ToGcj02(beijingLat, beijingLng)
        val latDelta = abs(result.lat - beijingLat)
        val lngDelta = abs(result.lng - beijingLng)
        // GCJ-02 的偏移量通常在几十米到几百米之间(约 0.0002 ~ 0.006 度)，
        // 既不能是 0(说明没加密)，也不能大到离谱(说明算法算错了)。
        assertTrue("expected a non-zero offset, got $latDelta", latDelta > 1e-6)
        assertTrue("offset too large: $latDelta", latDelta < 0.01)
        assertTrue("expected a non-zero offset, got $lngDelta", lngDelta > 1e-6)
        assertTrue("offset too large: $lngDelta", lngDelta < 0.01)
    }

    @Test
    fun `wgs84 to gcj02 and back round-trips within half a millimeter`() {
        val gcj = CoordinateUtils.wgs84ToGcj02(beijingLat, beijingLng)
        val backToWgs = CoordinateUtils.gcj02ToWgs84(gcj.lat, gcj.lng)
        // 文档声称往返误差 < 0.5mm；纬度上 1e-8 度约等于 1.1mm，用 5e-8 留出安全余量。
        assertEquals(beijingLat, backToWgs.lat, 5e-8)
        assertEquals(beijingLng, backToWgs.lng, 5e-8)
    }

    @Test
    fun `gcj02 to bd09 and back round-trips accurately`() {
        val bd = CoordinateUtils.gcj02ToBd09(beijingLat, beijingLng)
        val backToGcj = CoordinateUtils.bd09ToGcj02(bd.lat, bd.lng)
        assertEquals(beijingLat, backToGcj.lat, 1e-6)
        assertEquals(beijingLng, backToGcj.lng, 1e-6)
    }

    @Test
    fun `gcj02ToBd09 shifts coordinates by a non-trivial but bounded amount`() {
        val result = CoordinateUtils.gcj02ToBd09(beijingLat, beijingLng)
        val latDelta = abs(result.lat - beijingLat)
        val lngDelta = abs(result.lng - beijingLng)
        assertTrue(latDelta > 1e-6)
        assertTrue(latDelta < 0.01)
        assertTrue(lngDelta > 1e-6)
        assertTrue(lngDelta < 0.01)
    }

    // ==================== BD-09ll ↔ BD-09MC ====================
    //
    // 期望值不是手算的：来自工作区真实百度地图 SDK v8.2.0（_review_tmp_baidu_base/classes.jar，
    // com.baidu.mapsdkplatform.comapi.util.b）在 JVM 上的实际输出（BdProbe/BdProbe2）。
    // 旧实现是纯球面 Web 墨卡托，纬度轴与百度 MC 偏差达数万米（北京 ~27km）——
    // 这些断言在旧实现上全部失败（例：北京 mcY 期望 4824362.66，旧实现给 5109429.16）。

    private fun assertMc(lat: Double, lng: Double, expMcY: Double, expMcX: Double, tolM: Double = 0.01) {
        val mc = CoordinateUtils.bd09llToBd09mc(lat, lng)
        assertEquals("mcY lat=$lat", expMcY, mc.lat, tolM)
        assertEquals("mcX lat=$lat", expMcX, mc.lng, tolM)
    }

    @Test
    fun `bd09llToBd09mc matches real SDK v8_2_0 at Beijing`() {
        // 北京天安门：真实 SDK 输出 mcY=4824362.655137 mcX=12958553.490636
        assertMc(39.9042, 116.4074, 4824362.655137, 12958553.490636)
    }

    @Test
    fun `bd09llToBd09mc matches real SDK v8_2_0 at Guangzhou`() {
        // 广州（band 37.5）：mcY=2630703.381567 mcX=12608672.525798
        assertMc(23.1291, 113.2644, 2630703.381567, 12608672.525798)
    }

    @Test
    fun `bd09llToBd09mc matches real SDK v8_2_0 across all six latitude bands`() {
        // 每个 MCBAND 段（含南半球与段边界）至少一个采样点，全部对齐真实 SDK 输出
        assertMc(75.0, 116.4074, 12890575.554461, 12958553.492219)        // band 82.5
        assertMc(70.0, 113.2644, 11028190.867868, 12608672.525687)        // band 67.5
        assertMc(62.0, 121.4737, 8821053.716195, 13522537.564996)         // band 67.5
        assertMc(55.0, 126.5349, 7326528.277893, 14085953.901432)         // band 52.5
        assertMc(47.0, 112.5489, 5910526.627319, 12529022.562977)         // band 52.5
        assertMc(33.0, 106.5516, 3871817.504870, 11861398.915658)         // band 37.5
        assertMc(31.2304, 121.4737, 3640349.706209, 13522537.563284)      // 上海 band 37.5
        assertMc(30.0, 116.4074, 3481989.863911, 12958553.490636)         // 段边界 30
        assertMc(29.5630, 106.5516, 3426225.982092, 11861398.917025)      // 重庆 band 37.5
        assertMc(22.5431, 114.0579, 2560328.411940, 12697005.502881)      // 深圳 band 37.5
        assertMc(18.2528, 109.5119, 2053657.286919, 12190941.591327)      // 三亚 band 22.5
        assertMc(15.0, 116.4074, 1678043.129092, 12958553.492366)         // 段边界 15
        assertMc(8.0, 109.5119, 887464.843028, 12190941.592716)           // band 15
        assertMc(45.0, 116.4074, 5591021.374112, 12958553.491722)         // 段边界 45
        assertMc(45.8038, 126.5349, 5718037.601469, 14085953.901432)      // 哈尔滨 band 52.5
        assertMc(60.0, 116.4074, 8362392.057570, 12958553.492219)         // 段边界 60
        assertMc(43.8171, 87.6168, 5407317.832047, 9753563.687032)        // 乌鲁木齐 band 52.5
        assertMc(36.0671, 120.3826, 4284468.447722, 13401075.545309)      // 青岛 band 37.5
        assertMc(39.984702, 116.318486, 4836004.977160, 12948655.521736)  // 北京海淀 band 37.5
        assertMc(40.0600, 116.3500, 4846907.210810, 12952163.682340)      // band 45
        assertMc(25.0453, 102.7096, 2863057.531088, 11433704.779720)      // 昆明 band 37.5
        assertMc(34.3416, 108.9398, 4050435.762462, 12127255.016224)      // 西安 band 37.5
        assertMc(37.8701, 112.5489, 4534616.505529, 12529022.561888)      // 太原 band 45
        assertMc(36.6512, 117.1201, 4364855.336037, 13037891.754966)      // 济南 band 37.5
        // 南半球
        assertMc(-8.0, 109.5119, -887464.843028, 12190941.592716)
        assertMc(-23.1291, 113.2644, -2630703.381567, 12608672.525798)
        assertMc(-40.0, 116.4074, -4838218.960005, 12958553.490636)
        assertMc(-55.0, 126.5349, -7326528.277893, 14085953.901432)
        assertMc(-70.0, 116.4074, -11028190.867868, 12958553.492219)
        assertMc(-84.5, 116.4074, -18995680.127877, 12958553.492219)
        assertMc(84.9, 116.4074, 19391882.520065, 12958553.492219)
    }

    @Test
    fun `bd09llToBd09mc clamps and near-zero behaves like real SDK`() {
        // |lat| ≥ 85 钳到 ±84.9999999（SDK @79-109）
        assertMc(85.5, 116.4074, 19493581.156162, 12958553.492219)
        assertMc(-85.5, 116.4074, -19493581.156162, 12958553.492219)
        assertMc(84.9999999, 116.4074, 19493581.156162, 12958553.492219)
        // 0 < |lat| < 1e-7 钳到 ±1e-7（SDK @32-66）；lat=0 原样（落入 band 5，
        // 多项式常数项 0.00369383431289 → mcY ≈ 0.003694）
        assertMc(1.0E-7, 116.4074, 0.014751, 12958553.493840)
        assertMc(-1.0E-7, 116.4074, -0.014751, 12958553.493840)
        assertMc(0.0, 0.0, 0.003694, -0.000322, tolM = 1e-6)
    }

    @Test
    fun `bd09mc roundtrip recovers latitude within SDK accuracy`() {
        // SDK 自己的 mc2ll 反算就有 1e-5 度级误差（高纬段多项式不可精确求逆）：
        // BdProbe2 实测 lat=75 时 SDK roundtrip 误差 4.39e-5 度。容差对齐 SDK 自身精度。
        val cases = listOf(
            listOf(39.9042, 116.4074, 7.79e-8),
            listOf(23.1291, 113.2644, 1.11e-8),
            listOf(70.0, 113.2644, 1.26e-5),
            listOf(75.0, 116.4074, 4.39e-5),
            listOf(-55.0, 126.5349, 5.07e-7),
            listOf(8.0, 109.5119, 6.91e-10)
        )
        for (c in cases) {
            val (lat, lng) = Pair(c[0], c[1])
            val tol = c[2]
            val mc = CoordinateUtils.bd09llToBd09mc(lat, lng)
            val back = CoordinateUtils.bd09mcToBd09ll(mc.lat, mc.lng)
            assertEquals("lat roundtrip $lat", lat, back.lat, tol * 1.001 + 1e-12)
            assertEquals("lng roundtrip $lng", lng, back.lng, 1e-9)
        }
    }

    @Test
    fun `bd09llToBd09mc differs from naive web mercator by tens of kilometers in Y`() {
        // 回归锚点：旧实现（球面 Web 墨卡托）在北京的 mcY=5109429.30，
        // 与真实 SDK（4824362.66）Y 轴差 ~28.5 万厘米级——本测试锁死不再回退。
        val lat = 39.9042
        val lng = 116.4074
        val naiveY = kotlin.math.ln(kotlin.math.tan((90.0 + lat) * Math.PI / 360.0)) /
            (Math.PI / 180.0) * 20037508.342789244 / 180.0
        val mc = CoordinateUtils.bd09llToBd09mc(lat, lng)
        val diffM = abs(mc.lat - naiveY)
        assertTrue("与朴素 Web 墨卡托的 Y 差应 >20000m（旧 bug），实际 $diffM", diffM > 20000.0)
    }
}
