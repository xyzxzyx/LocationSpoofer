package com.vincenthzr.locationspoofer.data.model

/**
 * 已保存路线（界面层模型）。[id] 透传 SavedRouteEntity 的主键：
 * 删除按 id 精确匹配，同名路线不会被误删；prefs 存储的历史数据没有 id，保持 0 并退回按名称匹配。
 */
data class SavedRoute(
    val id: Long = 0L,
    val name: String,
    val points: List<RoutePoint>
)
