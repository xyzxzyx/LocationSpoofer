@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorScheme

/**
 * vivo / iQOO：OriginOS / Funtouch OS。
 *
 * 当前系统服务候选沿用 AOSP 基线；保留家族适配器使 Root 模式运行状态能明确显示本机方案，
 * 并为后续按 OriginOS 大版本补类名差异提供入口。
 */
object OriginOsVendor : OemVendor(
    scheme = VendorScheme.ORIGINOS,
    family = RomFamily.ORIGINOS_FUNTOUCH,
)
