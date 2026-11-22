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
import org.junit.Assert.assertSame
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

    @Test
    fun `no two adapters that can match the same profile share a priority`() {
        // select() 用 maxByOrNull 取 priority 最大者，并列时按 ALL 的注册顺序取先注册者。
        // 当前各家族互斥（OemVendor.matches 只认 profile.family），并列不可达；若未来新增的适配器
        // 能与现有适配器同时命中同一设备且 priority 相同，胜者就会被列表顺序静默决定——直接禁止。
        // 家族样本之外再补 ColorOS 16 真机画像，覆盖"版本级适配器"这类最容易撞车的形态。
        val profiles = samples.values +
            VendorProfile("OPPO", "OPPO", "PJX110", "", 36, "16", mapOf("ro.build.version.oplusrom" to "V16.0.1"))
        for (profile in profiles) {
            val coMatchingTies = VendorRegistry.ALL
                .filter { it.matches(profile) }
                .groupBy { it.priority }
                .filterValues { it.size > 1 }
            assertTrue(
                "adapters that can co-match on $profile share priority: " +
                    coMatchingTies.map { (p, vs) -> "$p=${vs.map { v -> v.id }}" },
                coMatchingTies.isEmpty(),
            )
        }
    }

    // ---------- 组合层：classCandidates 合并断言（VendorRegistry.kt:85-93） ----------

    /**
     * JVM 单测里 [VendorProfile.current] 是反射空画像（VendorProfile 全 try/catch、RomRules 纯 Kotlin）：
     * 所有字段为空 → familyOf 落 AOSP → active 恒为 AospVendor。合并链的"主路径"断言依赖该前提，
     * 先钉住前提本身，防止未来画像采集逻辑变化后下面的断言悄悄失真。
     */
    private fun assertJvmBaselineActive() {
        assertSame(AospVendor, VendorRegistry.active)
    }

    /** 被测组件：ColorOS 的 OEM 候选与 AOSP 基线在 ScanController 上有交集，适合同时断言追尾与去重 */
    private val mergeComponent = SystemComponent.BLUETOOTH_SCAN_SERVICE

    /**
     * 把 [VendorRegistry.active] 的 lazy 委托字段（`active$delegate`，VendorRegistry.kt:52）临时替换为
     * 指定适配器的 Lazy，finally 里恢复原委托。Kotlin object 的属性委托编译成 static final 字段，
     * 普通 Field.set 会抛 IllegalAccessException，只能走 Unsafe（jdk.unsupported，JVM 单测可用）。
     */
    private fun <T> withActiveDelegate(adapter: SystemHookVendor, block: () -> T): T {
        val field = VendorRegistry::class.java.getDeclaredField("active\$delegate")
        field.isAccessible = true
        val original = field.get(null) as Lazy<SystemHookVendor>
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val offset = unsafe.staticFieldOffset(field)
        val base = unsafe.staticFieldBase(field)
        // 单线程测试用 NONE 模式的 Lazy 即可；替换与恢复都带 volatile 语义
        unsafe.putObjectVolatile(base, offset, lazy(LazyThreadSafetyMode.NONE) { adapter })
        try {
            return block()
        } finally {
            unsafe.putObjectVolatile(base, offset, original)
        }
    }

    @Test
    fun `classCandidates on jvm empty profile is exactly the aosp baseline`() {
        assertJvmBaselineActive()
        // 反射空画像下 active=AospVendor：合并去重链的 OEM 段为空，结果就是基线（追加 AOSP 的主路径）
        val merged = VendorRegistry.classCandidates(SystemComponent.LOCATION_MANAGER_SERVICE)
        assertEquals(AospVendor.classCandidates(SystemComponent.LOCATION_MANAGER_SERVICE), merged)
        assertTrue("baseline components must be non-empty", merged.isNotEmpty())
        for (component in SystemComponent.entries - setOf(
            SystemComponent.MIUI_BLUR_LOCATION_MANAGER,
            SystemComponent.HW_LOCATION_MANAGER_OVERRIDE,
        )) {
            assertEquals(component.name, AospVendor.classCandidates(component), VendorRegistry.classCandidates(component))
        }
    }

    @Test
    fun `classCandidates merges oem candidates first then appends aosp baseline`() {
        assertJvmBaselineActive()
        withActiveDelegate(ColorOsVendor) {
            val merged = VendorRegistry.classCandidates(mergeComponent)
            val oem = ColorOsVendor.classCandidates(mergeComponent)
            val aosp = AospVendor.classCandidates(mergeComponent)

            // OEM 候选在前：ColorOS 的 TransitionalScanHelper（ColorOsVendor.kt:31-34）位于
            // AOSP 的 GattService（AospVendor.kt:90-97）之前；AOSP 候选整体追尾
            assertTrue(
                "OEM candidates must come before the AOSP tail: $merged",
                merged.indexOf("com.android.bluetooth.le_scan.TransitionalScanHelper") <
                    merged.indexOf("com.android.bluetooth.gatt.GattService"),
            )
            // 交集候选 ScanController 去重后只出现一次（distinct 生效）
            assertEquals(1, merged.count { it == "com.android.bluetooth.le_scan.ScanController" })
            assertEquals((oem + aosp).distinct(), merged)
        }
        // finally 恢复后组合层回到反射画像对应的 active
        assertSame(AospVendor, VendorRegistry.active)
    }

    /** classCandidates() 抛异常的假适配器（覆盖 VendorRegistry.kt:86-91 的 catch → emptyList 分支） */
    private class ThrowingVendor : SystemHookVendor {
        override val id = "throwing"
        override val family = RomFamily.AOSP
        override val priority = 100
        override fun matches(profile: VendorProfile) = true
        override fun classCandidates(component: SystemComponent): List<String> =
            throw IllegalStateException("boom from ${id}")
    }

    @Test
    fun `classCandidates swallows throwing oem adapter and keeps aosp baseline`() {
        assertJvmBaselineActive()
        withActiveDelegate(ThrowingVendor()) {
            // OEM 段被吞为空、异常不上抛；:92 仍会追加基线，结果仅剩 AOSP 基线
            assertEquals(AospVendor.classCandidates(mergeComponent), VendorRegistry.classCandidates(mergeComponent))
        }
        assertSame(AospVendor, VendorRegistry.active)
    }

    // ---------- 组合层：select 兜底验证（VendorRegistry.kt:57-73） ----------

    /**
     * 测试内实现 [SystemHookVendor] 的假适配器：只实现 id/family/priority/matches 四个抽象成员，
     * classCandidates / additionalExemptPackages / removedBaseExemptPackages 走接口默认实现。
     */
    private class FakeVendor(
        override val id: String,
        override val family: RomFamily = RomFamily.AOSP,
        override val priority: Int = 90,
        private val matchResult: Boolean = true,
    ) : SystemHookVendor {
        override fun matches(profile: VendorProfile) = matchResult
    }

    /** matches() 抛异常的假适配器：select 必须把它过滤掉，而不是把异常抛给调用方 */
    private class ThrowingMatchesVendor(override val priority: Int = 100) : SystemHookVendor {
        override val id = "matches-throws"
        override val family = RomFamily.AOSP
        override fun matches(profile: VendorProfile): Boolean = throw IllegalStateException("boom from matches of ${id}")
    }

    private val anyProfile = VendorProfile("Google", "google", "", "", 36, "16", emptyMap())

    @Test
    fun `select filters adapters whose matches throws`() {
        val ok = FakeVendor("ok", priority = 10, matchResult = true)
        // 抛异常者（更高优先级）被过滤，回落到其余命中者；异常既不上抛也不让抛异常者当选
        assertSame(ok, VendorRegistry.select(anyProfile, listOf(ThrowingMatchesVendor(), ok)))
        // 唯一候选都抛异常时回落 AospVendor
        assertSame(AospVendor, VendorRegistry.select(anyProfile, listOf(ThrowingMatchesVendor())))
    }

    @Test
    fun `select falls back to aosp when candidates are empty or nothing matches`() {
        assertSame(AospVendor, VendorRegistry.select(anyProfile, emptyList()))
        assertSame(AospVendor, VendorRegistry.select(anyProfile, listOf(FakeVendor("no", matchResult = false))))
    }

    @Test
    fun `select breaks priority ties by list order`() {
        val first = FakeVendor("first", priority = 50)
        val second = FakeVendor("second", priority = 50)
        // maxByOrNull 并列取列表先出现者：交换顺序后胜者也交换
        assertSame(first, VendorRegistry.select(anyProfile, listOf(first, second)))
        assertSame(second, VendorRegistry.select(anyProfile, listOf(second, first)))
    }

    @Test
    fun `select keeps existing semantics with default candidates`() {
        // 缺省 candidates = ALL：现有调用方与选择语义不变，每个家族样本仍选回自己的适配器
        for ((family, profile) in samples) {
            assertEquals(family.name, VendorScheme.forFamily(family).id, VendorRegistry.select(profile).id)
        }
    }
}
