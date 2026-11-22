package com.vincenthzr.locationspoofer.viewmodel

import android.widget.Toast
import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.data.db.CompleteLocation
import com.vincenthzr.locationspoofer.data.model.CollectionRouteMatcher
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.model.geometry
import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import com.vincenthzr.locationspoofer.utils.GeoMath
import com.vincenthzr.locationspoofer.ui.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun MainViewModel.setRouteCollection(enabled: Boolean) {
    if (_uiState.value.isContinuousScanning || _uiState.value.isStoppingCollection) return
    _uiState.update { it.copy(isRouteCollection = enabled, isDrawingCollectionRoute = enabled && it.collectionRoutePoints.size < 2) }
}

/** 采集路线的硬上限（超过后丢弃并提示）：超限路线会把 pointsJson 撑大，拖慢库与恢复遍历 */
private const val MAX_COLLECTION_ROUTE_POINTS = 500

internal fun MainViewModel.addCollectionRoutePoint(lat: Double, lng: Double) {
    if (_uiState.value.isContinuousScanning || _uiState.value.isStoppingCollection) return
    val state = _uiState.value
    val previous = state.collectionRoutePoints.lastOrNull()
    if (previous != null && GeoMath.distance(LatLng(previous.lat, previous.lng), LatLng(lat, lng)) < 2.0) return
    if (state.collectionRoutePoints.size >= MAX_COLLECTION_ROUTE_POINTS) {
        Toast.makeText(context, R.string.route_point_limit_reached, Toast.LENGTH_SHORT).show()
        return
    }
    _uiState.update { it.copy(collectionRoutePoints = it.collectionRoutePoints + RoutePoint(lat, lng)) }
}

internal fun MainViewModel.undoCollectionRoutePoint() {
    if (!_uiState.value.isContinuousScanning && !_uiState.value.isStoppingCollection) {
        _uiState.update { it.copy(collectionRoutePoints = it.collectionRoutePoints.dropLast(1)) }
    }
}

/** 清空采集路线残留点，回到"新路线起点"。isRouteCollection 保留：它只是 UI 的采集模式选择。 */
internal fun MainViewModel.clearCollectionRoutePoints() {
    _uiState.update { it.copy(collectionRoutePoints = emptyList(), isDrawingCollectionRoute = false) }
}

internal fun MainViewModel.drawCollectionRoute() {
    if (_uiState.value.isContinuousScanning || _uiState.value.isStoppingCollection) return
    // 进入绘制前先清掉上次采集/绘制残留的点，保证"编辑绘制"= 新路线起点；
    // 否则残留 ≥2 个旧点时开始采集会按旧路线 50m 折线判定，静默采不到点（B6-X1）
    clearCollectionRoutePoints()
    _uiState.update { it.copy(isRouteCollection = true, isDrawingCollectionRoute = true) }
}

internal fun MainViewModel.finishCollectionRouteDrawing() {
    if (_uiState.value.collectionRoutePoints.size >= 2) {
        _uiState.update { it.copy(isDrawingCollectionRoute = false) }
    }
}

internal fun MainViewModel.saveCollectionRouteInfo(id: Long, name: String, remark: String, closePending: Boolean = true, onSaved: () -> Unit = {}) {
    if (_uiState.value.isSavingCollectionInfo || name.isBlank()) return
    _uiState.update { it.copy(isSavingCollectionInfo = true) }
    viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) { environmentDao.updateCollectionRouteInfo(id, name.trim(), remark.trim()) }
            _uiState.update {
                it.copy(isSavingCollectionInfo = false, pendingCollectionRoute = if (closePending) null else it.pendingCollectionRoute)
            }
            onSaved()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            _uiState.update { it.copy(isSavingCollectionInfo = false) }
            android.widget.Toast.makeText(context, R.string.collection_info_save_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}

internal fun MainViewModel.skipCollectionRouteInfo() {
    if (!_uiState.value.isSavingCollectionInfo) _uiState.update { it.copy(pendingCollectionRoute = null) }
}

internal fun MainViewModel.selectCollectedRoute(id: Long) {
    val route = collectionRoutes.value.firstOrNull { it.route.id == id } ?: return
    val point = route.route.geometry().firstOrNull() ?: return
    // 与 startRoutePlanning/toggleContinuousScanning 一致的拦截式守卫：
    // 模拟运行中或停止收尾中直接拒绝选择，否则会把 routePlanStage 从 RUNNING 直写 READY、
    // 整体覆盖运行中会话的 routePoints，路线页失去停止入口。旧的"先停后选"做法还有时序
    // 缺陷：stopRoutePlanning 的收尾 _uiState.update 要等挂起的 stopSpoofing 返回后才把
    // stage 写回 IDLE、routePoints 清空，会把本函数同步写入的 READY/所选路线覆盖掉。
    if (_uiState.value.routePlanStage == com.vincenthzr.locationspoofer.data.model.RoutePlanStage.RUNNING ||
        _uiState.value.isSpoofingActive || _uiState.value.isContinuousScanning || _uiState.value.isStoppingCollection
    ) {
        android.widget.Toast.makeText(
            context,
            context.getString(R.string.stop_spoofing_before_scan),
            android.widget.Toast.LENGTH_SHORT
        ).show()
        return
    }
    pinnedLocationRecordId = null
    _uiState.update {
        it.copy(selectedCollectionRouteId = id, pinnedCollectedLocationId = null, pinnedLocationName = null,
            latitudeInput = point.lat.toString(), longitudeInput = point.lng.toString(),
            routePoints = route.route.geometry().map { p -> RoutePoint(p.lat, p.lng) },
            routePlanStage = com.vincenthzr.locationspoofer.data.model.RoutePlanStage.READY,
            // 进入新路线绘制/选择时清掉上次采集残留的点，避免残点混进新路线
            collectionRoutePoints = emptyList(),
            isDrawingCollectionRoute = false,
            useRealRoute = false)
    }
    evaluateMockCapabilities()
}

internal fun MainViewModel.deleteCollectedRoute(id: Long) {
    viewModelScope.launch(Dispatchers.IO) {
        try {
            environmentDao.deleteCollectionRoute(id)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error.printStackTrace()
        }
    }
    _uiState.update { if (it.selectedCollectionRouteId == id) it.copy(selectedCollectionRouteId = null) else it }
}

/** 界面能力判断与模拟移动使用同一匹配规则，避免路线中部采样稀疏时丢失环境数据。 */
internal suspend fun MainViewModel.environmentRecordsAt(lat: Double, lng: Double): List<CompleteLocation> {
    val position = LatLng(lat, lng)
    val routes = collectionRoutes.value
    val selected = _uiState.value.selectedCollectionRouteId
    val route = CollectionRouteMatcher.routeAt(routes, position, selected)
    if (route != null) return CollectionRouteMatcher.samplesAt(route, position)
    // B23-F3：按需以 50m 半径查库装载（含四组关联、距离升序），不再过滤全量常驻 StateFlow——
    // 大库下"全图重建后再按 50m 过滤"每次失效都要重扫全表
    return environmentDao.findNearbyCompleteLocations(lat, lng, 50.0)
}

internal fun MainViewModel.prepareRouteSimulationOptions(onReady: () -> Unit) {
    // 路线拉取进行中防重入：此时 routePoints 仍是被拉取的直线点，再进入会覆盖经纬度输入、
    // 重估 mock 能力并弹出配置弹窗，与拉取完成后写入的真实路线互相踩踏。
    // UI 侧有 isFetchingRoute 全屏遮罩拦截，这里作 VM 层兜底（与 startRoutePlanning 同口径）
    if (_uiState.value.isFetchingRoute) return
    val point = _uiState.value.routePoints.firstOrNull() ?: return
    viewModelScope.launch {
        _uiState.update { it.copy(latitudeInput = point.lat.toString(), longitudeInput = point.lng.toString()) }
        evaluateMockCapabilitiesSuspend(point.lat, point.lng)
        _uiState.update { state -> state.copy(
            mockWifi = state.mockWifi || state.canMockWifi,
            mockCell = state.mockCell || state.canMockCell,
            mockBluetooth = state.mockBluetooth || state.canMockBluetooth
        ) }
        settingsRepository.mockWifi = _uiState.value.mockWifi
        settingsRepository.mockCell = _uiState.value.mockCell
        settingsRepository.mockBluetooth = _uiState.value.mockBluetooth
        onReady()
    }
}
