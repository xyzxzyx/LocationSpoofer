@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorScheme

/**
 * 三星 One UI：保留独立适配器，便于在真机的 Hook 运行状态里确认命中了正确家族。
 *
 * 目前没有证据表明本项目的九类系统服务在 One UI 上换了实现类名，因此完全走 AOSP 基线候选；
 * 拿到三星 framework / APEX 反编译结果后，只需在这里或版本级适配器里补候选。
 */
object OneUiVendor : OemVendor(
    scheme = VendorScheme.ONEUI,
    family = RomFamily.ONEUI,
)
