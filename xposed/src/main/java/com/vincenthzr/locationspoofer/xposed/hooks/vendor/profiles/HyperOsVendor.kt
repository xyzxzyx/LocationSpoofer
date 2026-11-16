@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorScheme

/**
 * 小米 / 红米 / POCO：HyperOS 与 MIUI。
 *
 * 抢救出的 v3.0.0 源码在 HyperOS 4 实机上确认本项目使用的 framework 服务沿用 AOSP 类名，
 * 所以这里不覆盖 [classCandidates]；真正的差异是小米自有的定位融合和场景感知组件必须豁免，
 * 否则系统会拿真实网络定位与注入的 GNSS 结果互相校验，表现为坐标漂移或抖动。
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
)
