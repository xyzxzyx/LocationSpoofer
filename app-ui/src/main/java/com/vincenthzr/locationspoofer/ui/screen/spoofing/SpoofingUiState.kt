package com.vincenthzr.locationspoofer.ui.screen.spoofing

import com.vincenthzr.locationspoofer.data.model.SearchMode
import com.vincenthzr.locationspoofer.ui.screen.AppPoiItem

/**
 * Holds all transient UI state for the SpoofingScreen.
 * This separates view-specific toggles from the core business state (AppState).
 */
data class SpoofingUiState(
    // Dialog Toggles
    val showSaveDialog: Boolean = false,
    val showSavedLocationsDialog: Boolean = false,
    val showMapTypeDialog: Boolean = false,
    val showCustomCoordDialog: Boolean = false,
    val showStartSpoofingDialog: Boolean = false,

    // 底部抽屉与搜索状态
    val isSearchActive: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<AppPoiItem> = emptyList(),
    val showSearchResults: Boolean = false,
    val cachedSearchQuery: String = "",
    val cachedSearchAt: Long = 0L,
    /** 生成当前缓存结果时使用的搜索模式：缓存命中要求模式一致 */
    val cachedSearchMode: SearchMode? = null,

)
