package com.vincenthzr.locationspoofer.xposed.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * bd09llToBd09mc（Hook 层扩展函数）的对照测试。
 *
 * 期望值来自真实百度地图 SDK v8.2.0（_review_tmp_baidu_base/classes.jar，
 * com.baidu.mapsdkplatform.comapi.util.b）在 JVM 上的实测输出——
 * 旧实现是纯球面 Web 墨卡托，纬度轴与百度 MC（纬度分段 MCBAND/LL2MC 多项式）
 * Y 轴偏差约 2.7 万米（北京实测 4824362.66 vs 旧实现 5109429.30）。
 * 数学实现收敛在 CoordinateUtils（唯一 source of truth），这里锁 Hook 层的
 * Pair 方向（first=mcY/纬向、second=mcX/经向，7 处调用点均按此解构）与委托不回退。
 */
class CoordinateConverterBd09mcTest {

    @Test
    fun `wrapper matches real SDK v8_2_0 at Beijing`() {
        val (mcY, mcX) = bd09llToBd09mc(39.9042, 116.4074)
        assertEquals(4824362.655137, mcY, 0.01)
        assertEquals(12958553.490636, mcX, 0.01)
    }

    @Test
    fun `wrapper matches real SDK v8_2_0 at Guangzhou`() {
        val (mcY, mcX) = bd09llToBd09mc(23.1291, 113.2644)
        assertEquals(2630703.381567, mcY, 0.01)
        assertEquals(12608672.525798, mcX, 0.01)
    }

    @Test
    fun `wrapper is Y-first and delegates to CoordinateUtils`() {
        val lat = 31.2304
        val lng = 121.4737
        val (mcY, mcX) = bd09llToBd09mc(lat, lng)
        val viaSource = CoordinateUtils.bd09llToBd09mc(lat, lng)
        assertEquals(viaSource.lat, mcY, 0.0)
        assertEquals(viaSource.lng, mcX, 0.0)
        // Y（纬向）必须落在 0~20037508 米制范围内，且与 X（经向）不同轴
        assertEquals(true, kotlin.math.abs(mcY) < 20037508.35)
        assertEquals(true, mcY != mcX)
    }
}
