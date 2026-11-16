@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorProfile
import com.vincenthzr.locationspoofer.vendor.VendorScheme
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemHookVendor

/**
 * 厂商级适配器的公共骨架：按 core-geo 的 `RomRules` 得到的家族自动命中，并统一声明该家族不应被模拟的
 * 系统组件。系统服务类名差异由具体版本适配器提供；所有未覆盖的组件继续回落到 AOSP 基线。
 *
 * 适配器保持无状态；`additionalExemptPackages` 返回的集合也不可变。
 */
abstract class OemVendor(
    scheme: VendorScheme,
    override val family: RomFamily,
    override val priority: Int = 90,
    private val exemptPackages: Set<String> = emptySet(),
) : SystemHookVendor {
    final override val id: String = scheme.id

    final override fun matches(profile: VendorProfile): Boolean = profile.family == family

    override fun classCandidates(component: SystemComponent): List<String> = emptyList()

    final override fun additionalExemptPackages(): Set<String> = exemptPackages
}
