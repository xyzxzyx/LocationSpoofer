package com.vincenthzr.locationspoofer.ui.components

import com.vincenthzr.locationspoofer.ui.theme.isAppInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vincenthzr.locationspoofer.data.model.AppMapType
import com.vincenthzr.locationspoofer.data.model.MapEngine
import com.vincenthzr.locationspoofer.ui.components.map.AMapViewContainer
import com.vincenthzr.locationspoofer.ui.components.map.BaiduMapViewContainer
import com.vincenthzr.locationspoofer.ui.components.map.GoogleMapViewContainer

interface AppMapMarker {
    fun setPosition(lat: Double, lng: Double)
}

enum class MarkerType { GREEN, RED, ORANGE, DEFAULT }

/** "当前定位"按钮的缩放级别：街道级，能看清身边的路（原来是 16，偏远看不清路） */
const val LOCATE_ME_ZOOM = 18f

interface AppMapController {
    fun clear()
    fun addPolyline(points: List<Pair<Double, Double>>, colorInt: Int, width: Float)
    fun addCircle(
        lat: Double,
        lng: Double,
        radius: Double,
        fillColorInt: Int,
        strokeColorInt: Int,
        strokeWidth: Float
    )

    fun addMarker(lat: Double, lng: Double, title: String, type: MarkerType): AppMapMarker
    fun animateCamera(lat: Double, lng: Double, zoom: Float? = null)
    fun fitBounds(points: List<Pair<Double, Double>>, padding: Int)
    fun fitBounds(
        points: List<Pair<Double, Double>>,
        paddingLeft: Int,
        paddingTop: Int,
        paddingRight: Int,
        paddingBottom: Int
    ) {
        fitBounds(points, maxOf(paddingLeft, paddingRight, paddingTop, paddingBottom))
    }

    fun moveCamera(lat: Double, lng: Double, zoom: Float? = null)
    val cameraTargetLat: Double?
    val cameraTargetLng: Double?
    fun setOnCameraChangeListener(onFinish: (lat: Double, lng: Double) -> Unit)
    fun setOnCameraMoveListener(onMove: (lat: Double, lng: Double) -> Unit)
    fun disableUiControls()
    fun setMapType(type: AppMapType)
    fun setDarkMode(isDark: Boolean, context: android.content.Context)
}

// Re-export implementations for backwards compatibility if needed
typealias AMapControllerImpl = com.vincenthzr.locationspoofer.ui.components.map.AMapControllerImpl
typealias BaiduMapControllerImpl = com.vincenthzr.locationspoofer.ui.components.map.BaiduMapControllerImpl
typealias GMapControllerImpl = com.vincenthzr.locationspoofer.ui.components.map.GMapControllerImpl
typealias GaodeMarkerHelper = com.vincenthzr.locationspoofer.ui.components.map.GaodeMarkerHelper

/**
 * 多引擎地图视图：按 [mapEngine] 选择高德/百度/Google 容器。
 *
 * 契约：[mapEngine] 必须传**已解析的引擎**（即 [com.vincenthzr.locationspoofer.data.model.AppState.effectiveMapEngine]，
 * AUTO 已按 API Key 情况展开为 AMAP/BAIDU/GOOGLE），不得直接传原始设置值 [com.vincenthzr.locationspoofer.data.model.AppState.mapEngine]：
 * 本组件内部**不做** AUTO→AMAP 静默兜底（AppMapView 拿不到 API Key，复制 Key 判定会形成第二份口径），
 * 只填百度 Key 的用户若误传原始值会静默落到高德底图。非预期值一律走 when 的 else 分支，由 AMap 容器兜底渲染。
 *
 * @param mapEngine 已解析的地图引擎（调用方必须传 `uiState.effectiveMapEngine`，见上）
 */
@Composable
fun AppMapView(
    mapEngine: MapEngine,
    isDomestic: Boolean,
    modifier: Modifier = Modifier,
    onMapReady: (AppMapController) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isDark = isAppInDarkTheme()

    // 契约：mapEngine 必须传"已解析"的引擎（AppState.effectiveMapEngine，AUTO 已按 Key 情况展开），
    // 不得把原始设置值直接传进来——本组件不做 AUTO 兜底，非预期值一律走下方 else 分支由 AMap 容器兜底。

    // 引擎切换时把 controller 重置为 null：旧 controller 包装的是旧容器 onDispose 里已销毁的 SDK 视图，
    // 留着会让暗色同步等后续调用落到死视图上（引擎切换旧 controller 不失效）
    var mapController by remember(mapEngine) { mutableStateOf<AppMapController?>(null) }

    LaunchedEffect(isDark, mapController) {
        mapController?.setDarkMode(isDark, context)
    }

    val (guardedCreated, guardedReady) = rememberGuardedMapCallbacks(
        engine = mapEngine,
        onControllerCreated = { mapController = it },
        onMapReady = onMapReady
    )

    when (mapEngine) {
        MapEngine.BAIDU -> {
            BaiduMapViewContainer(
                context = context,
                lifecycleOwner = lifecycleOwner,
                isDark = isDark,
                modifier = modifier,
                onMapReady = guardedReady,
                onControllerCreated = guardedCreated
            )
        }

        MapEngine.GOOGLE -> {
            GoogleMapViewContainer(
                context = context,
                lifecycleOwner = lifecycleOwner,
                isDark = isDark,
                modifier = modifier,
                onMapReady = guardedReady,
                onControllerCreated = guardedCreated
            )
        }

        else -> {
            AMapViewContainer(
                context = context,
                lifecycleOwner = lifecycleOwner,
                isDark = isDark,
                modifier = modifier,
                onMapReady = guardedReady,
                onControllerCreated = guardedCreated
            )
        }
    }
}

/**
 * 地图加载回调的"容器存活"包装：地图 SDK 的加载回调是异步的，引擎切换（或页面关闭）后
 * 旧容器的迟到回调仍可能到达。这里按引擎各存一份存活标志：引擎切换时重置为存活，
 * 这组回调所属的容器离开组合（onDispose）时置为不存活，之后的迟到回调直接丢弃，
 * 已销毁 SDK 视图的 controller 不会再被写进状态或交给调用方。
 */
@Composable
private fun rememberGuardedMapCallbacks(
    engine: MapEngine,
    onControllerCreated: (AppMapController) -> Unit,
    onMapReady: (AppMapController) -> Unit
): Pair<(AppMapController) -> Unit, (AppMapController) -> Unit> {
    val alive = remember(engine) { mutableStateOf(true) }
    DisposableEffect(engine) {
        onDispose { alive.value = false }
    }
    val onControllerCreatedIfAlive: (AppMapController) -> Unit =
        { controller -> if (alive.value) onControllerCreated(controller) }
    val onMapReadyIfAlive: (AppMapController) -> Unit =
        { controller -> if (alive.value) onMapReady(controller) }
    return onControllerCreatedIfAlive to onMapReadyIfAlive
}
