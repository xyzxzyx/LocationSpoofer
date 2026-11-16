@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.versions

import com.vincenthzr.locationspoofer.vendor.RomRules
import com.vincenthzr.locationspoofer.vendor.VendorProfile
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemVersionVendor
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.ColorOsVendor

/**
 * ColorOS 16（Android 16 / API 36）专用类名差异。
 *
 * 版本门控来自抢救出的 v3.0.0 适配源码及其 PJX110 实机记录；ColorOS 私有类名候选统一由
 * [ColorOsVendor] 提供，这里透传父适配器，同时保证 Hook 状态页能明确显示命中了 ColorOS 16。
 * 所有候选找不到时仍会落到 AOSP 基线。
 * 注意：旧版专用 BLE / 定位派发器依赖当前 4.0.0 已删除的 hook 生命周期接口，不能直接移植；
 * 因此没有复制那套高风险反射代码，Root 模式完整链路仍待真机回归。
 */
object ColorOs16Vendor : SystemVersionVendor(ColorOsVendor, id = "coloros16") {
    override fun matchesVersion(profile: VendorProfile): Boolean = RomRules.isColorOs16(profile)
}
