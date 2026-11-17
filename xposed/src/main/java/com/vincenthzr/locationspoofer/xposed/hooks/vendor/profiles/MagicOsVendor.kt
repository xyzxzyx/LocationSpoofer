@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorScheme
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent

/**
 * 华为 / 荣耀：EMUI / MagicOS。
 *
 * 九类系统服务的实现类名没有证据表明 EMUI/MagicOS 做了整体替换，常规组件沿用 AOSP 基线
 * （anydoor 项目在华为 EMUI 9 / Android 9 真机上以 AOSP 类名全链实测通过，见
 * `SALVAGE-OTHER-ROMS-2026-11-17.md`）。保留家族适配器使 Root 模式运行状态能明确显示本机方案，
 * 并为后续按 EMUI / MagicOS 大版本补类名差异提供入口。
 *
 * 已确认的差异点是 [HW_LOCATION_MANAGER_OVERRIDE] 指向的 `HwLocationManagerService`：
 * EMUI 把 `getLastLocation` 覆盖进 system_server 内的自有子类，只 hook AOSP 基类
 * `LocationManagerService` 会漏掉子类 override 的调用。候选类名来自失效版本抢救
 * （anydoor SystemHooks：基类 + 子类双目标 hook `getLastLocation`，EMUI 9 真机验证），
 * 新旧两个包名都保留；Hook 行为见 `SystemLocationServiceHooker` 的附加投放点。
 */
object MagicOsVendor : OemVendor(
    scheme = VendorScheme.MAGICOS,
    family = RomFamily.MAGICOS_EMUI,
) {
    override fun classCandidates(component: SystemComponent): List<String> = when (component) {
        SystemComponent.HW_LOCATION_MANAGER_OVERRIDE -> listOf(
            // EMUI/MagicOS system_server 内的 LocationManagerService 子类：老版本包在
            // com.android.server 下，新版本挪进 com.android.server.location。两个名字均来自
            // 失效版本抢救（anydoor 真机验证），实际存在性按机型待复验。
            "com.android.server.location.HwLocationManagerService",
            "com.android.server.HwLocationManagerService",
        )
        else -> emptyList()
    }
}
