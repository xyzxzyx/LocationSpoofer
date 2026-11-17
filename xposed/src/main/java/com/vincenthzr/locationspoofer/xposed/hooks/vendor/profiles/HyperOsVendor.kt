@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorScheme

/**
 * 小米 / 红米 / POCO：HyperOS 与 MIUI。
 *
 * 抢救出的 v3.0.0 源码在 HyperOS 4 实机上确认本项目使用的 framework 服务沿用 AOSP 类名
 * （小米 17 Pro Max 开发验证机逐组件实测：定位 GPS/网络/被动 provider、Wi-Fi 扫描与已连接
 * 信息、NetworkCapabilities 脱敏、AppOps、基站——见该仓库根目录 ADAPTATION_PROGRESS.md），
 * 所以常规组件不覆盖 [classCandidates]；Redmi K40 Gaming / HyperOS 4.0.5（Android 17 / API 37）
 * 真机日志进一步确认 Wi-Fi / Connectivity 虽在默认 ClassLoader 报 not found，
 * 但 publishBinderService 捕获通道全部命中（含 jarjar 后的
 * `android.net.connectivity.com.android.server.ConnectivityService`）。
 *
 * 真正的差异有两类：
 * 1. 小米自有的定位融合和场景感知组件必须豁免（[additionalExemptPackages]），否则系统拿真实
 *    网络定位与注入的 GNSS 结果互相校验，表现为坐标漂移或抖动。豁免只是"不喂假数据"，
 *    融合服务自身仍可能拿真实结果与模拟 GNSS 打架——彻底解法（进 `com.xiaomi.location.fused`
 *    进程改写 NLP 输出，Portal 实测路线）涉及 LSPosed 作用域扩张，属策略决策，见
 *    `SALVAGE-XIAOMI-2026-11-17.md`，未在本版实施。
 * 2. 小米独有的"模糊定位"系统服务（[MIUI_BLUR_LOCATION_MANAGER] 指向的
 *    `MiuiBlurLocationManager[Impl]`）：把真实位置按隐私降精度后单独发给特定 App，绕开
 *    LocationProviderManager 常规改写点。候选类名来自失效版本抢救（xposedfake 与 Portal
 *    两个独立实现一致），Hook 行为见 `MiuiBlurLocationHooker`。
 */
object HyperOsVendor : OemVendor(
    scheme = VendorScheme.HYPEROS,
    family = RomFamily.HYPEROS_MIUI,
    priority = 100,
    exemptPackages = setOf(
        "com.xiaomi.metoknlp",
        "com.xiaomi.location.fused",
        "com.xiaomi.aicr",
        "com.xiaomi.hypercomm",
        "com.miui.powerinsight",
        "com.miui.powerkeeper",
    ),
) {
    override fun classCandidates(component: SystemComponent): List<String> = when (component) {
        SystemComponent.MIUI_BLUR_LOCATION_MANAGER -> listOf(
            // HyperOS 4.x / 新版 MIUI 的实现类；旧 MIUI 为无 Impl 后缀的抽象/实现类名。
            // 两个名字均来自失效版本抢救（xposedfake SystemServicesHooks / Portal
            // MiuiBlurLocationProviderHook 一致），HyperOS 4.0.5 上的实际存在性待真机复验。
            "com.android.server.location.MiuiBlurLocationManagerImpl",
            "com.android.server.location.MiuiBlurLocationManager",
        )
        else -> emptyList()
    }
}
