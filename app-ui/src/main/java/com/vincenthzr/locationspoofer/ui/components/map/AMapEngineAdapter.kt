package com.vincenthzr.locationspoofer.ui.components.map

import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.TextureMapView
import com.amap.api.maps.model.BitmapDescriptorFactory
import com.amap.api.maps.model.CameraPosition
import com.amap.api.maps.model.LatLng as AMapLatLng
import com.amap.api.maps.model.MarkerOptions as AMapMarkerOptions
import com.amap.api.maps.model.PolylineOptions as AMapPolylineOptions
import com.vincenthzr.locationspoofer.data.model.AppMapType
import com.vincenthzr.locationspoofer.ui.components.AppMapController
import com.vincenthzr.locationspoofer.ui.components.AppMapMarker
import com.vincenthzr.locationspoofer.ui.components.MarkerType
import kotlin.math.abs

class AMapControllerImpl(
    private val map: AMap,
    private val context: Context
) : AppMapController {
    private var isDarkMode: Boolean = false
    private var currentMapType: AppMapType = AppMapType.NORMAL

    // 程序化镜头回声抑制（B1-X1/B3-X1 残余）：AMap 的 OnCameraChangeListener 不区分手势来源
    // （无百度 REASON_GESTURE 的等价物，接口仅 onCameraChange/onCameraChangeFinish），
    // 程序化 moveCamera/animateCamera 同样触发回调，不抑制就会被当成用户选点上报。
    // 机制：每次程序化镜头操作前登记预期落点（expected-target）；onCameraChangeFinish
    // 命中预期落点时吞掉本次上报并解除抑制；未命中（手势中途接管了程序化动画）立即解除
    // 抑制并放行本次上报——用户的实际落点不丢；再加时间上限兜底：预期落点与当前镜头一致时
    // （如 setMapType 保 target 的 moveCamera）SDK 可能不发任何相机事件，纯事件驱动清除会
    // 永久滞留，把之后所有用户手势的首次选点吞掉。
    private var suppressProgrammaticCamera: Boolean = false
    private var suppressSinceMs: Long = 0L

    /** 登记的预期落点（SDK 原生坐标）；null 表示不带目标的通配抑制（fitBounds） */
    private var expectedLat: Double? = null
    private var expectedLng: Double? = null

    /** 抑制标志是否仍然有效：超过窗口视为回声丢失/被手势打断，自动失效放行后续手势 */
    private fun isSuppressActive(): Boolean =
        suppressProgrammaticCamera && System.currentTimeMillis() - suppressSinceMs <= SUPPRESS_MAX_MS

    private fun armSuppress(lat: Double, lng: Double) {
        suppressProgrammaticCamera = true
        suppressSinceMs = System.currentTimeMillis()
        expectedLat = lat
        expectedLng = lng
    }

    /** 不带预期目标的通配抑制（fitBounds 无法预知解算出的中心点） */
    private fun armSuppressWildcard() {
        suppressProgrammaticCamera = true
        suppressSinceMs = System.currentTimeMillis()
        expectedLat = null
        expectedLng = null
    }

    private companion object {
        /** 程序化回声的最长抑制窗口：正常回声（含动画停稳回调）远小于 2 秒；窗口过期视为回声丢失 */
        private const val SUPPRESS_MAX_MS = 2_000L

        /** 预期落点命中容差：GCJ-02 往返换算误差 < 0.5 毫米，取 1e-6 度（约 0.1 米）足够宽 */
        private const val EXPECTED_TOLERANCE_DEG = 1e-6
    }

    override fun setDarkMode(isDark: Boolean, context: Context) {
        isDarkMode = isDark
        setMapType(currentMapType)
    }

    override fun clear() {
        map.clear()
    }

    override fun addPolyline(points: List<Pair<Double, Double>>, colorInt: Int, width: Float) {
        map.addPolyline(
            AMapPolylineOptions().color(colorInt).width(width).apply {
                points.forEach { add(AMapLatLng(it.first, it.second)) }
            }
        )
    }

    override fun addCircle(
        lat: Double,
        lng: Double,
        radius: Double,
        fillColorInt: Int,
        strokeColorInt: Int,
        strokeWidth: Float
    ) {
        map.addCircle(
            com.amap.api.maps.model.CircleOptions()
                .center(AMapLatLng(lat, lng))
                .radius(radius)
                .fillColor(fillColorInt)
                .strokeColor(strokeColorInt)
                .strokeWidth(strokeWidth)
        )
    }

    override fun addMarker(
        lat: Double,
        lng: Double,
        title: String,
        type: MarkerType
    ): AppMapMarker {
        val bitmap = GaodeMarkerHelper.getMarkerBitmap(context, title, type)
        val marker = map.addMarker(
            AMapMarkerOptions()
                .position(AMapLatLng(lat, lng))
                .title(title)
                .icon(BitmapDescriptorFactory.fromBitmap(bitmap))
                .anchor(0.5f, 0.9f)
        )
        return object : AppMapMarker {
            override fun setPosition(lat: Double, lng: Double) {
                marker?.position = AMapLatLng(lat, lng)
            }
        }
    }

    override fun animateCamera(lat: Double, lng: Double, zoom: Float?) {
        armSuppress(lat, lng)
        if (zoom != null) map.animateCamera(
            CameraUpdateFactory.newLatLngZoom(
                AMapLatLng(lat, lng),
                zoom
            )
        )
        else map.animateCamera(CameraUpdateFactory.newLatLng(AMapLatLng(lat, lng)))
    }

    override fun fitBounds(points: List<Pair<Double, Double>>, padding: Int) {
        fitBounds(points, padding, padding, padding, padding)
    }

    override fun fitBounds(
        points: List<Pair<Double, Double>>,
        paddingLeft: Int,
        paddingTop: Int,
        paddingRight: Int,
        paddingBottom: Int
    ) {
        if (points.isEmpty()) return
        val builder = com.amap.api.maps.model.LatLngBounds.Builder()
        points.forEach { builder.include(AMapLatLng(it.first, it.second)) }
        try {
            val bounds = builder.build()
            try {
                armSuppressWildcard()
                map.animateCamera(
                    CameraUpdateFactory.newLatLngBoundsRect(
                        bounds,
                        paddingLeft,
                        paddingRight,
                        paddingTop,
                        paddingBottom
                    )
                )
            } catch (t: Throwable) {
                armSuppressWildcard()
                map.animateCamera(
                    CameraUpdateFactory.newLatLngBounds(
                        bounds,
                        maxOf(paddingLeft, paddingRight, paddingTop, paddingBottom)
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun moveCamera(lat: Double, lng: Double, zoom: Float?) {
        armSuppress(lat, lng)
        if (zoom != null) map.moveCamera(
            CameraUpdateFactory.newLatLngZoom(
                AMapLatLng(lat, lng),
                zoom
            )
        )
        else map.moveCamera(CameraUpdateFactory.newLatLng(AMapLatLng(lat, lng)))
    }

    override val cameraTargetLat: Double? get() = map.cameraPosition?.target?.latitude
    override val cameraTargetLng: Double? get() = map.cameraPosition?.target?.longitude

    private var cameraFinishListener: ((Double, Double) -> Unit)? = null
    private var cameraMoveListener: ((Double, Double) -> Unit)? = null

    init {
        map.setOnCameraChangeListener(object : AMap.OnCameraChangeListener {
            override fun onCameraChange(p0: CameraPosition?) {
                // 抑制窗口内的移动上报（含动画中间点）一律压住
                if (isSuppressActive()) return
                p0?.target?.let { cameraMoveListener?.invoke(it.latitude, it.longitude) }
            }

            override fun onCameraChangeFinish(p0: CameraPosition?) {
                if (isSuppressActive()) {
                    val lat = p0?.target?.latitude
                    val lng = p0?.target?.longitude
                    val hasExpected = expectedLat != null && expectedLng != null
                    val hit = hasExpected && lat != null && lng != null &&
                        abs(expectedLat!! - lat) <= EXPECTED_TOLERANCE_DEG &&
                        abs(expectedLng!! - lng) <= EXPECTED_TOLERANCE_DEG
                    // 无论命中与否都解除抑制：窗口内只消费一次 finish
                    suppressProgrammaticCamera = false
                    expectedLat = null
                    expectedLng = null
                    when {
                        // 程序化回声（命中预期落点）：吞掉本次 finish，不当选点
                        hit -> {}
                        // 有预期但未命中：手势中途接管了程序化动画，这是用户的实际落点，放行
                        hasExpected -> cameraFinishListener?.invoke(lat!!, lng!!)
                        // 通配抑制（fitBounds，来源程序性）：无法预知解算中心，本次吞掉；
                        // 窗口过期后手势恢复上报
                        else -> {}
                    }
                    return
                }
                p0?.target?.let { cameraFinishListener?.invoke(it.latitude, it.longitude) }
            }
        })
    }

    override fun setOnCameraChangeListener(onFinish: (lat: Double, lng: Double) -> Unit) {
        cameraFinishListener = onFinish
    }

    override fun setOnCameraMoveListener(onMove: (lat: Double, lng: Double) -> Unit) {
        cameraMoveListener = onMove
    }

    override fun disableUiControls() {
        map.uiSettings.isZoomControlsEnabled = false
        map.uiSettings.isMyLocationButtonEnabled = false
        map.uiSettings.isCompassEnabled = false
        map.uiSettings.setAllGesturesEnabled(true)
    }

    override fun setMapType(type: AppMapType) {
        currentMapType = type
        when (type) {
            AppMapType.NORMAL -> {
                map.mapType = if (isDarkMode) AMap.MAP_TYPE_NIGHT else AMap.MAP_TYPE_NORMAL
                val cameraPosition = map.cameraPosition ?: return
                val newCam = CameraPosition(
                    cameraPosition.target,
                    cameraPosition.zoom,
                    0f,
                    cameraPosition.bearing
                )
                armSuppress(cameraPosition.target.latitude, cameraPosition.target.longitude)
                map.moveCamera(CameraUpdateFactory.newCameraPosition(newCam))
            }

            AppMapType.SATELLITE -> {
                map.mapType = AMap.MAP_TYPE_SATELLITE
                val cameraPosition = map.cameraPosition ?: return
                val newCam = CameraPosition(
                    cameraPosition.target,
                    cameraPosition.zoom,
                    0f,
                    cameraPosition.bearing
                )
                armSuppress(cameraPosition.target.latitude, cameraPosition.target.longitude)
                map.moveCamera(CameraUpdateFactory.newCameraPosition(newCam))
            }

            AppMapType.MAP_3D -> {
                map.mapType = if (isDarkMode) AMap.MAP_TYPE_NIGHT else AMap.MAP_TYPE_NORMAL
                val cameraPosition = map.cameraPosition ?: return
                val newCam = CameraPosition(
                    cameraPosition.target,
                    cameraPosition.zoom,
                    45f,
                    cameraPosition.bearing
                )
                armSuppress(cameraPosition.target.latitude, cameraPosition.target.longitude)
                map.moveCamera(CameraUpdateFactory.newCameraPosition(newCam))
            }
        }
    }
}

@Composable
fun AMapViewContainer(
    context: Context,
    lifecycleOwner: LifecycleOwner,
    isDark: Boolean,
    modifier: Modifier,
    onMapReady: (AppMapController) -> Unit,
    onControllerCreated: (AppMapController) -> Unit
) {
    val amapView = remember {
        val view = TextureMapView(context)
        view.onCreate(Bundle())
        view
    }

    DisposableEffect(lifecycleOwner.lifecycle, amapView) {
        // 销毁只在 onDispose 里做一次：界面关闭时 ON_DESTROY 和 onDispose 都会到，重复销毁会弄坏地图 SDK 的共享渲染状态，
        // 进程还活着时再打开界面，新地图就会停在空白或 SDK 默认的北京
        var resumed = false
        fun resume() { if (!resumed) { resumed = true; amapView.onResume() } }
        fun pause() { if (resumed) { resumed = false; amapView.onPause() } }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resume()
                Lifecycle.Event.ON_PAUSE -> pause()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            resume()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            pause()
            amapView.onDestroy()
        }
    }

    AndroidView(
        factory = {
            amapView.apply {
                setOnTouchListener { v, _ -> v.parent?.requestDisallowInterceptTouchEvent(true); false }
                map.setOnMapLoadedListener {
                    val controller = AMapControllerImpl(map, context)
                    onControllerCreated(controller)
                    controller.setDarkMode(isDark, context)
                    onMapReady(controller)
                }
            }
        },
        modifier = modifier
    )
}
