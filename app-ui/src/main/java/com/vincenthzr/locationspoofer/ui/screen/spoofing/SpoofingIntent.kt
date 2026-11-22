package com.vincenthzr.locationspoofer.ui.screen.spoofing

import com.vincenthzr.locationspoofer.data.model.SearchMode

/**
 * 定义 SpoofingScreen 上的所有用户操作。
 * 通过 MVI 架构建立严格的单向数据流 (UDF)。
 */
sealed class SpoofingIntent {
    // 导航 / 弹窗
    data class SetSaveDialogVisible(val visible: Boolean) : SpoofingIntent()
    data class SetSavedLocationsVisible(val visible: Boolean) : SpoofingIntent()
    data class SetMapTypeDialogVisible(val visible: Boolean) : SpoofingIntent()
    data class SetCustomCoordDialogVisible(val visible: Boolean) : SpoofingIntent()
    data class SetStartSpoofingDialogVisible(val visible: Boolean) : SpoofingIntent()

    // 底部抽屉与搜索界面
    data class SetSearchActive(val active: Boolean) : SpoofingIntent()
    data class UpdateSearchQuery(val query: String) : SpoofingIntent()
    data object HideSearchResults : SpoofingIntent()
    data object ClearSearchResults : SpoofingIntent()
    data class SetSearchResults(
        val results: List<com.vincenthzr.locationspoofer.ui.screen.AppPoiItem>,
        val show: Boolean,
        val query: String = "",
        /** 本次请求对应的搜索模式；缓存命中要求模式一致，LOCAL 与 POI 结果不共用一份缓存 */
        val searchMode: SearchMode? = null
    ) : SpoofingIntent()

    // 地图操作
    data class ConfirmMapPoint(val lat: Double, val lng: Double) : SpoofingIntent()
    data class MapPointMoved(val lat: Double, val lng: Double) : SpoofingIntent()
}
