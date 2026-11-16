package com.vincenthzr.locationspoofer.vendor

/**
 * Root 模式下厂商适配器的稳定标识，Hook 端用它对齐自动选择结果。
 *
 * 这里只保留"家族 → 方案"的映射，不再承担手动覆盖开关：旧版设置里的
 * `"hyperos"` / `"coloros"` / `"oneui"` 等持久化值，重新引入对应适配器后仍能被识别。
 * [id] 一旦发布就不要改名。
 */
enum class VendorScheme(val id: String) {
    AUTO("auto"),
    HYPEROS("hyperos"),
    COLOROS("coloros"),
    ONEUI("oneui"),
    ORIGINOS("originos"),
    MAGICOS("magicos"),
    FLYME("flyme"),
    AOSP("aosp");

    companion object {
        fun fromId(id: String?): VendorScheme = entries.firstOrNull { it.id == id } ?: AUTO

        fun forFamily(family: RomFamily): VendorScheme = when (family) {
            RomFamily.AOSP -> AOSP
            RomFamily.HYPEROS_MIUI -> HYPEROS
            RomFamily.COLOROS -> COLOROS
            RomFamily.ONEUI -> ONEUI
            RomFamily.ORIGINOS_FUNTOUCH -> ORIGINOS
            RomFamily.MAGICOS_EMUI -> MAGICOS
            RomFamily.FLYME -> FLYME
        }
    }
}
