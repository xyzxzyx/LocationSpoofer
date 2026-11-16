@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorScheme
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent

/**
 * OPPO / OnePlus / realme：ColorOS / OxygenOS。
 *
 * `com.oplus.location` / `com.oplus.locationproxy` 是 ColorOS 真机日志中反复出现的自有定位
 * 组件，必须保持真实位置，避免厂商融合服务与注入位置互相校验。更高版本的类名差异由
 * [com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.versions.ColorOs16Vendor]
 * 单独覆盖，其余组件始终回落到 AOSP 基线。
 */
object ColorOsVendor : OemVendor(
    scheme = VendorScheme.COLOROS,
    family = RomFamily.COLOROS,
    priority = 90,
    exemptPackages = setOf(
        "com.oplus.location",
        "com.oplus.locationproxy",
    ),
) {
    /**
     * 这些是 ColorOS 自有实现名，不写进全局 AOSP 基线；普通 ColorOS 版本也按候选尝试，
     * 找不到时 `VendorRegistry` 会自动接上 AOSP 基线。
     */
    override fun classCandidates(component: SystemComponent): List<String> = when (component) {
        SystemComponent.BLUETOOTH_SCAN_SERVICE -> listOf(
            "com.android.bluetooth.le_scan.ScanController",
            "com.android.bluetooth.le_scan.TransitionalScanHelper",
        )
        SystemComponent.CONNECTIVITY_SERVICE -> listOf(
            "android.net.connectivity.com.android.server.ConnectivityService",
        )
        else -> emptyList()
    }
}
