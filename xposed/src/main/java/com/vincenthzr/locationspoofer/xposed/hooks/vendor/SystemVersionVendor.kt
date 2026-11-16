@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor

import com.vincenthzr.locationspoofer.vendor.RomFamily
import com.vincenthzr.locationspoofer.vendor.VendorProfile

/**
 * 系统大版本适配器基类：在厂商级适配器之上，只对匹配该版本的设备覆盖少量差异。
 *
 * 命中条件先经过 [parent]，避免跨厂商误匹配；未覆写的组件、豁免名单都自动透传给父适配器，
 * [VendorRegistry] 仍会在类候选末尾追加 AOSP 基线。默认优先级比父适配器高 10。
 */
abstract class SystemVersionVendor(
    protected val parent: SystemHookVendor,
    final override val id: String,
) : SystemHookVendor {
    override val family: RomFamily get() = parent.family
    override val priority: Int = parent.priority + 10

    protected abstract fun matchesVersion(profile: VendorProfile): Boolean

    final override fun matches(profile: VendorProfile): Boolean =
        parent.matches(profile) && try {
            matchesVersion(profile)
        } catch (_: Throwable) {
            false
        }

    override fun classCandidates(component: SystemComponent): List<String> =
        parent.classCandidates(component)

    override fun additionalExemptPackages(): Set<String> =
        super<SystemHookVendor>.additionalExemptPackages() + parent.additionalExemptPackages()

    override fun removedBaseExemptPackages(): Set<String> =
        super<SystemHookVendor>.removedBaseExemptPackages() + parent.removedBaseExemptPackages()
}
