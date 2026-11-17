package com.vincenthzr.locationspoofer.xposed.hooks.vendor

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorProfile
import com.vincenthzr.locationspoofer.vendor.VendorScheme
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.AospVendor
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.ColorOsVendor
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.HyperOsVendor
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.MagicOsVendor
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.versions.ColorOs16Vendor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VendorRegistryTest {

    /** 每个家族各一份典型的设备画像 */
    private val samples = mapOf(
        RomFamily.HYPEROS_MIUI to VendorProfile("Xiaomi", "Xiaomi", "", "", 36, "17", mapOf("ro.mi.os.version.name" to "OS4.0")),
        RomFamily.COLOROS to VendorProfile("OPPO", "OPPO", "", "", 35, "15", mapOf("ro.build.version.oplusrom" to "V15.0.0")),
        RomFamily.ONEUI to VendorProfile("samsung", "samsung", "", "", 34, "14", mapOf("ro.build.version.oneui" to "60100")),
        RomFamily.ORIGINOS_FUNTOUCH to VendorProfile("vivo", "vivo", "", "", 35, "15", mapOf("ro.vivo.os.version" to "5.0")),
        RomFamily.MAGICOS_EMUI to VendorProfile("HONOR", "HONOR", "", "", 35, "15", mapOf("ro.build.version.magic" to "9.0")),
        RomFamily.FLYME to VendorProfile("Meizu", "meizu", "", "", 35, "15", emptyMap()),
        RomFamily.AOSP to VendorProfile("Google", "google", "", "", 36, "16", emptyMap()),
    )

    @Test
    fun `samples cover every family`() {
        assertEquals(RomFamily.entries.toSet(), samples.keys)
        for ((family, profile) in samples) assertEquals(family, profile.family)
    }

    @Test
    fun `every family selects its own vendor`() {
        for ((family, profile) in samples) {
            assertEquals(family.name, VendorScheme.forFamily(family).id, VendorRegistry.select(profile).id)
            assertEquals(family.name, family, VendorRegistry.select(profile).family)
        }
        assertEquals(AospVendor, VendorRegistry.ALL.last())
    }

    @Test
    fun `coloros 16 selects its version adapter and falls back for other versions`() {
        val colorOs16 = VendorProfile("OPPO", "OPPO", "PJX110", "", 36, "16", mapOf("ro.build.version.oplusrom" to "V16.0.1"))
        assertEquals("coloros16", VendorRegistry.select(colorOs16).id)
        assertTrue(
            ColorOsVendor.classCandidates(SystemComponent.BLUETOOTH_SCAN_SERVICE)
                .contains("com.android.bluetooth.le_scan.TransitionalScanHelper")
        )
        assertTrue(
            ColorOs16Vendor.classCandidates(SystemComponent.CONNECTIVITY_SERVICE)
                .contains("android.net.connectivity.com.android.server.ConnectivityService")
        )
        assertFalse(
            AospVendor.classCandidates(SystemComponent.BLUETOOTH_SCAN_SERVICE)
                .contains("com.android.bluetooth.le_scan.TransitionalScanHelper")
        )
        assertEquals(RomFamily.COLOROS, ColorOs16Vendor.family)

        // 同一 ROM 大版本但 API 不同，或同一 API 但 ROM 版本不同，都不能套用私有类名。
        assertEquals("coloros", VendorRegistry.select(colorOs16.copy(sdkInt = 35)).id)
        assertEquals(
            "coloros",
            VendorRegistry.select(colorOs16.copy(props = mapOf("ro.build.version.oplusrom" to "V15.0.0"))).id
        )
    }

    @Test
    fun `vendor specific system services stay exempt`() {
        assertTrue(HyperOsVendor.additionalExemptPackages().contains("com.xiaomi.metoknlp"))
        assertTrue(ColorOsVendor.additionalExemptPackages().contains("com.oplus.locationproxy"))
        assertTrue(ColorOs16Vendor.additionalExemptPackages().contains("com.oplus.location"))
        assertFalse(AospVendor.additionalExemptPackages().contains("com.xiaomi.metoknlp"))
    }

    @Test
    fun `every component has an aosp baseline candidate`() {
        // MIUI_BLUR_LOCATION_MANAGER 是小米独有定制类（AospVendor KDoc 的维护约定：
        // OEM 独有类名放对应 OEM 适配器），原生系统不存在，按设计没有 AOSP 基线候选；
        // HW_LOCATION_MANAGER_OVERRIDE 同理，是华为 EMUI/MagicOS 的独有覆盖点。
        // 两者相关部署都按家族门控，非对应机型不会发起查找。
        val oemOnlyComponents = setOf(
            SystemComponent.MIUI_BLUR_LOCATION_MANAGER,
            SystemComponent.HW_LOCATION_MANAGER_OVERRIDE,
        )
        for (component in SystemComponent.entries - oemOnlyComponents) {
            assertTrue("$component has no AOSP candidate", AospVendor.classCandidates(component).isNotEmpty())
        }
        assertTrue(AospVendor.classCandidates(SystemComponent.MIUI_BLUR_LOCATION_MANAGER).isEmpty())
        assertTrue(AospVendor.classCandidates(SystemComponent.HW_LOCATION_MANAGER_OVERRIDE).isEmpty())
        assertTrue(
            HyperOsVendor.classCandidates(SystemComponent.MIUI_BLUR_LOCATION_MANAGER)
                .contains("com.android.server.location.MiuiBlurLocationManagerImpl")
        )
        assertTrue(
            MagicOsVendor.classCandidates(SystemComponent.HW_LOCATION_MANAGER_OVERRIDE)
                .contains("com.android.server.location.HwLocationManagerService")
        )
        assertEquals(AospVendor, VendorRegistry.ALL.last())
    }

    @Test
    fun `magic os provides only the hw override candidates`() {
        val profile = samples.getValue(RomFamily.MAGICOS_EMUI)
        assertEquals("magicos", VendorRegistry.select(profile).id)
        // 常规组件沿用 AOSP 基线：EMUI/MagicOS 没有整体替换九类系统服务（anydoor EMUI 9 实测）。
        for (component in SystemComponent.entries - SystemComponent.HW_LOCATION_MANAGER_OVERRIDE) {
            assertTrue(
                "$component should stay on the AOSP baseline",
                MagicOsVendor.classCandidates(component).isEmpty()
            )
        }
        // 抢救出的两个候选：新旧包名都保留，SystemClassLocator 按序尝试。
        assertEquals(
            listOf(
                "com.android.server.location.HwLocationManagerService",
                "com.android.server.HwLocationManagerService",
            ),
            MagicOsVendor.classCandidates(SystemComponent.HW_LOCATION_MANAGER_OVERRIDE)
        )
    }

    @Test
    fun `aosp gms exemption is still removed only on the baseline`() {
        assertTrue(AospVendor.removedBaseExemptPackages().contains("com.google.android.gms"))
        for (family in RomFamily.entries - RomFamily.AOSP) {
            val profile = samples.getValue(family)
            assertTrue(family.name, VendorRegistry.select(profile).removedBaseExemptPackages().isEmpty())
        }
    }
}
