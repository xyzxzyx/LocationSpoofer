package com.vincenthzr.locationspoofer.xposed.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GnssFastMockEngineTest {

    @Test
    fun `spoofed status is null instead of leaking the real object`() {
        // JVM 单测环境里没有 android.location 类：Plan A/B 都不可用。
        // 引擎必须返回 null（调用方据此抑制回调），绝不能把传入的真实对象原样返回——
        // 旧实现在全部失败时 return fallbackOriginalObj，等于把真实卫星状态透传给 App。
        val real = object : Any() {}
        val result = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
            GnssFastMockEngineTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
            20,
            true,
            real
        )
        assertNull(result)
    }

    @Test
    fun `cached gps satellites return empty list when reflection unavailable`() {
        val satellites = GnssFastMockEngine.getOrCreateSpoofedGpsSatellites(
            GnssFastMockEngineTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
            20
        )
        assertTrue(satellites.none())
    }

    @Test
    fun `packSvidWithFlags keeps legacy layout on old sdk`() {
        // JVM 单测里 SDK_INT=0，走 legacy 分支：svid << 8 | constellation << 4 | flags
        assertEquals(1303, GnssFastMockEngine.packSvidWithFlags(5, 1, 7))
    }

    @Test
    fun `legacy sv arrays are bounded by table size`() {
        val sv = GnssFastMockEngine.buildLegacySvArrays(20, false)
        assertEquals(20, sv.count)
        assertEquals(20, sv.svidWithFlags.size)
        assertEquals(20, sv.cn0DbHz.size)
        assertTrue(sv.svidWithFlags.all { it != 0 })
    }
}
