@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemHookVendor
import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorProfile

/**
 * AOSP 基线适配器：所有机型的兜底，[matches] 恒为 `true`、[priority] 恒为最低。
 *
 * 这里集中维护"原生 Android 上各系统服务实现类的标准候选名"。它同时充当两个角色：
 * 1. 在原生 / 接近原生系统（Pixel、LineageOS 等）上作为实际生效的适配器；
 * 2. 在任何 OEM 适配器命中时，作为 [com.vincenthzr.locationspoofer.xposed.hooks.vendor.VendorRegistry]
 *    自动追加的基线候选来源——所以即便某个 OEM 适配器只覆盖了个别组件，其余组件仍能回落到这里。
 *
 * 维护约定：**新增系统版本导致的原生类名变化优先加在这里**（作为新候选追加，不要删旧的，以免影响老设备），
 * 只有当某个类名是某家 OEM 独有的定制时，才放到对应的 OEM 适配器里。
 */
object AospVendor : SystemHookVendor {
    override val id = "aosp"
    override val family = RomFamily.AOSP
    override val priority = Int.MIN_VALUE
    override fun matches(profile: VendorProfile) = true

    override fun classCandidates(component: SystemComponent): List<String> = when (component) {
        SystemComponent.LOCATION_MANAGER_SERVICE -> listOf(
            "com.android.server.location.LocationManagerService",
            "com.android.server.LocationManagerService",
        )
        SystemComponent.LOCATION_PROVIDER_MANAGER -> listOf(
            "com.android.server.location.provider.LocationProviderManager",
        )
        SystemComponent.GNSS_STATUS_DISPATCH -> listOf(
            // API 31~34：卫星状态扇出在独立 Helper 里
            "com.android.server.location.gnss.GnssStatusListenerHelper",
            // API 34+ 逐步并入 GnssManagerService；OEM（如 Oplus）的派发也可能挂在这里
            "com.android.server.location.gnss.GnssManagerService",
            // API 33+（部分 ROM 为 API 34+）：GnssStatusListenerHelper 被 GnssStatusProvider 取代，
            // 它持有 GnssListenerMultiplexer 并把 onSvStatusChanged 扇出给所有 IGnssStatusListener
            // （ColorOS 16 / Android 16 真机验证：GnssStatusListenerHelper 不存在，
            //   services.jar 里实际类为 GnssStatusProvider + GnssListenerMultiplexer）
            "com.android.server.location.gnss.GnssStatusProvider",
            "com.android.server.location.gnss.GnssListenerMultiplexer",
            // pre-S 包名候选（B44-F1）：API<31 时 gnss 子包不存在，provider/helper 直接在
            // com.android.server.location 下
            "com.android.server.location.GnssStatusListenerHelper",
            // 老版本回退：provider 自带监听扇出
            "com.android.server.location.GnssLocationProvider",
            "com.android.server.location.gnss.GnssLocationProvider",
        )
        SystemComponent.GNSS_NMEA_DISPATCH -> listOf(
            // API 31+：NMEA 扇出入口（provider 持有多路复用器，把真实 RMC/GGA/GSV 发给所有监听者）
            "com.android.server.location.gnss.GnssNmeaProvider",
            // API 34+ 逐步并入 GnssManagerService（与 GNSS_STATUS_DISPATCH 同构）
            "com.android.server.location.gnss.GnssManagerService",
            // 复用器基类：部分 ROM 的扇出直接挂在它或其子类上（ColorOS 16 实证形态）
            "com.android.server.location.gnss.GnssListenerMultiplexer",
            // pre-S 包名候选（B44-F1）：API<31 时 provider 直接在 com.android.server.location 下
            "com.android.server.location.GnssLocationProvider",
            // 旧版本回退：provider 自带 NMEA 处理（handleNmeaMessage）
            "com.android.server.location.gnss.GnssLocationProvider",
        )
        SystemComponent.WIFI_SERVICE -> listOf(
            "com.android.server.wifi.WifiServiceImpl",
        )
        SystemComponent.WIFI_SCANNER_SERVICE -> listOf(
            "com.android.server.wifi.scanner.WifiScanningServiceImpl",
        )
        SystemComponent.CONNECTIVITY_SERVICE -> listOf(
            // pre-T 真实旧名：minSdk=26 覆盖的老设备（API<31 时服务名未经 jarjar）按名解析全靠它
            "com.android.server.ConnectivityService",
            // Android 12+（Tethering APEX）：真机实证的实际类名（B44-F2），
            // jarjar 重定位前缀为 android.net.connectivity（见 SALVAGE-XIAOMI-2026-11-17.md）
            "android.net.connectivity.com.android.server.ConnectivityService",
        )
        SystemComponent.TELEPHONY_PHONE_MANAGER -> listOf(
            "com.android.internal.telephony.PhoneInterfaceManager",
            "com.android.server.telephony.PhoneInterfaceManager",
            "com.android.phone.PhoneInterfaceManager",
        )
        SystemComponent.TELEPHONY_REGISTRY -> listOf(
            "com.android.server.TelephonyRegistry",
        )
        SystemComponent.APPOPS_SERVICE -> listOf(
            "com.android.server.appop.AppOpsService",
            "com.android.server.AppOpsService",
        )
        SystemComponent.BLUETOOTH_SCAN_SERVICE -> listOf(
            // Android 17（2025-03 起主线）：le_scan 包拆分，注册与启动合并为 ScanBinder.registerAndStartScan
            "com.android.bluetooth.le_scan.ScanBinder",
            // 2025-03 主线重构：GattService 的 registerScanner 下沉到 ScanController
            "com.android.bluetooth.le_scan.ScanController",
            "com.android.bluetooth.gatt.GattService",
            "com.android.bluetooth.btservice.AdapterService",
        )
        // MIUI 模糊定位是小米独有定制类，原生系统不存在；候选只由 HyperOsVendor 提供
        SystemComponent.MIUI_BLUR_LOCATION_MANAGER -> emptyList()
        // HwLocationManagerService 是华为 EMUI/MagicOS 的独有覆盖点，候选只由 MagicOsVendor 提供
        SystemComponent.HW_LOCATION_MANAGER_OVERRIDE -> emptyList()
    }

    /**
     * 原生 Android 上 GMS 就是系统的定位融合引擎（谷歌地图等 App 的位置由它算出），必须照常喂模拟数据；
     * 否则它用真实 Wi-Fi / 基站算出真实位置，把模拟的 GNSS 判为"移动过快"丢弃，地图会跳回真实位置。
     * 以后新增厂商适配器时，若该系统有自己的定位融合服务，需要自行决定是否也取消 GMS 豁免。
     */
    override fun removedBaseExemptPackages(): Set<String> = setOf("com.google.android.gms")
}
