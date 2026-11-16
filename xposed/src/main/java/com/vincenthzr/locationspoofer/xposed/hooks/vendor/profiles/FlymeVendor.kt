@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorScheme

/**
 * 魅族 Flyme：保留独立家族适配器，系统服务候选当前沿用 AOSP 基线。
 */
object FlymeVendor : OemVendor(
    scheme = VendorScheme.FLYME,
    family = RomFamily.FLYME,
)
