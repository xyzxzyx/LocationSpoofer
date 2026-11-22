package com.vincenthzr.locationspoofer.ui.components.map

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.baidu.mapapi.map.BaiduMap
import com.baidu.mapapi.map.Stroke
import com.baidu.mapapi.map.TextureMapView
import com.baidu.mapapi.model.LatLng
import com.vincenthzr.locationspoofer.data.model.AppMapType
import com.vincenthzr.locationspoofer.ui.components.AppMapController
import com.vincenthzr.locationspoofer.ui.components.AppMapMarker
import com.vincenthzr.locationspoofer.ui.components.MarkerType

private const val TAG = "BaiduMapEngineAdapter"

class BaiduMapControllerImpl(
    private val map: BaiduMap,
    private val mapView: TextureMapView,
    /** 兜底暗色覆盖层的宿主容器（TextureMapView 外层的 FrameLayout），可为 null（如单测桩） */
    private val overlayHost: android.view.ViewGroup?,
    private val context: Context
) : AppMapController {
    private var isDarkMode: Boolean = false
    private var currentMapType: AppMapType = AppMapType.NORMAL

    override fun setDarkMode(isDark: Boolean, context: Context) {
        isDarkMode = isDark
        val customStyleOptions = com.baidu.mapapi.map.MapCustomStyleOptions()
        if (isDark) {
            // B3-F4：个性化样式 ID 与创建它的账号 ak 绑定，写死一个必然对用户自填的 ak 失效。
            // 优先用设置页里随百度 ak 一并配置的样式 ID；未配置时走"绝对黑色矩阵图层"兜底暗色——
            // 不依赖任何在线样式，保证暗色模式永远可感知（地图变暗），而不是静默保持亮色。
            val styleId = readBaiduCustomStyleId(context)
            if (styleId.isNotBlank()) {
                customStyleOptions.customStyleId(styleId)
                mapView.setMapCustomStyle(
                    customStyleOptions,
                    object : com.baidu.mapapi.map.CustomMapStyleCallBack {
                        override fun onPreLoadLastCustomMapStyle(p0: String?): Boolean = false
                        override fun onCustomMapStyleLoadSuccess(p0: Boolean, p1: String?): Boolean =
                            true

                        override fun onCustomMapStyleLoadFailed(
                            p0: Int,
                            p1: String?,
                            p2: String?
                        ): Boolean {
                            // B3-F4：加载失败不能再静默——至少记日志并给用户可见提示，
                            // 否则暗色失效用户完全无感知（地图悄悄保持亮色）。
                            // Toast 必须在主线程弹，SDK 回调线程没有文档保证，统一 post 到主 Looper
                            Log.w(
                                TAG,
                                "Baidu custom map style load failed: errorCode=$p0, message=$p1, styleId=$p2"
                            )
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                Toast.makeText(
                                    context,
                                    context.getString(
                                        com.vincenthzr.locationspoofer.ui.R.string.baidu_dark_style_load_failed
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                                // 在线样式失败时同样上兜底暗色层，保证暗色始终可感知
                                applyFallbackDarkOverlay()
                            }
                            return false
                        }
                    })
                mapView.setMapCustomStyleEnable(true)
            } else {
                // 无样式 ID：用本地覆盖层做免账号暗色兜底（见 applyFallbackDarkOverlay）
                applyFallbackDarkOverlay()
            }
        } else {
            mapView.setMapCustomStyleEnable(false)
            removeFallbackDarkOverlay()
        }
        setMapType(currentMapType)
    }

    /** 读取设置页里与百度 ak 一并配置的个性化样式 ID（B3-F4） */
    private fun readBaiduCustomStyleId(context: Context): String = try {
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getString("baidu_custom_style_id", "") ?: ""
    } catch (e: Exception) {
        Log.w(TAG, "read baidu_custom_style_id failed", e)
        ""
    }

    /**
     * 免账号暗色兜底：在地图外层容器上叠一个半透明黑色层。
     * 百度"个性化样式"必须用开发者控制台创建、与账号 ak 绑定，本地没有可内置的官方暗色样式文件，
     * 无法走 setCustomStyleFilePathAndMode 本地样式回退；覆盖层不依赖任何在线资源，
     * 保证没配样式 ID 的用户也能立刻感知暗色模式已生效。
     *
     * 注意：不能把覆盖层 addView 进 TextureMapView——本仓 SDK 8.2.0 的 TextureMapView.addView
     * 对非 MapViewLayoutParams 的调用是 no-op（javap 反编译已核实），所以挂到外层 FrameLayout 上。
     */
    private var darkCoverView: android.view.View? = null

    private fun applyFallbackDarkOverlay() {
        val host = overlayHost ?: return
        host.post {
            if (darkCoverView == null) {
                darkCoverView = android.view.View(context).apply {
                    setBackgroundColor(0xB3000000.toInt())
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            }
            darkCoverView?.let { cover ->
                if (cover.parent == null) {
                    host.addView(
                        cover,
                        android.view.ViewGroup.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
                cover.bringToFront()
            }
        }
    }

    private fun removeFallbackDarkOverlay() {
        val cover = darkCoverView ?: return
        darkCoverView = null
        (cover.parent as? android.view.ViewGroup)?.removeView(cover)
    }

    override fun clear() {
        map.clear()
    }

    override fun addPolyline(points: List<Pair<Double, Double>>, colorInt: Int, width: Float) {
        if (points.size < 2) return
        val latLngList = points.map {
            LatLng(it.first, it.second)
        }
        map.addOverlay(
            com.baidu.mapapi.map.PolylineOptions()
                .color(colorInt)
                .width(width)
                .points(latLngList)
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
        map.addOverlay(
            com.baidu.mapapi.map.CircleOptions()
                .center(LatLng(lat, lng))
                .radius(radius.toInt())
                .fillColor(fillColorInt)
                .stroke(Stroke(strokeWidth, strokeColorInt))
        )
    }

    override fun addMarker(
        lat: Double,
        lng: Double,
        title: String,
        type: MarkerType
    ): AppMapMarker {
        val bitmap = GaodeMarkerHelper.getMarkerBitmap(context, title, type)
        val descriptor = com.baidu.mapapi.map.BitmapDescriptorFactory.fromBitmap(bitmap)
        val marker = map.addOverlay(
            com.baidu.mapapi.map.MarkerOptions()
                .position(LatLng(lat, lng))
                .title(title)
                .icon(descriptor)
                .anchor(0.5f, 0.9f)
        ) as? com.baidu.mapapi.map.Marker
        return object : AppMapMarker {
            override fun setPosition(lat: Double, lng: Double) {
                marker?.position = LatLng(lat, lng)
            }
        }
    }

    override fun animateCamera(lat: Double, lng: Double, zoom: Float?) {
        val update = if (zoom != null) com.baidu.mapapi.map.MapStatusUpdateFactory.newLatLngZoom(
            LatLng(lat, lng), zoom
        )
        else com.baidu.mapapi.map.MapStatusUpdateFactory.newLatLng(
            LatLng(lat, lng)
        )
        map.animateMapStatus(update)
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
        try {
            var minLat = 90.0
            var maxLat = -90.0
            var minLng = 180.0
            var maxLng = -180.0
            points.forEach {
                if (it.first < minLat) minLat = it.first
                if (it.first > maxLat) maxLat = it.first
                if (it.second < minLng) minLng = it.second
                if (it.second > maxLng) maxLng = it.second
            }
            val verticalDiff = maxLat - minLat
            val centerLat =
                (minLat + maxLat) / 2 - (if (paddingBottom > paddingTop) verticalDiff * 0.15 else 0.0)
            val centerLng = (minLng + maxLng) / 2

            val results = FloatArray(1)
            android.location.Location.distanceBetween(minLat, minLng, maxLat, maxLng, results)
            val distance = results[0]

            val zoom = when {
                distance < 80 -> 18.5f
                distance < 250 -> 17.5f
                distance < 600 -> 16.5f
                distance < 1500 -> 15.5f
                distance < 3500 -> 14.5f
                distance < 8000 -> 13.5f
                distance < 18000 -> 12.5f
                distance < 45000 -> 11.5f
                distance < 100000 -> 10.5f
                distance < 250000 -> 9.5f
                else -> 8.5f
            }

            val update = com.baidu.mapapi.map.MapStatusUpdateFactory.newLatLngZoom(
                LatLng(centerLat, centerLng), zoom
            )
            map.animateMapStatus(update)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun moveCamera(lat: Double, lng: Double, zoom: Float?) {
        val update = if (zoom != null) com.baidu.mapapi.map.MapStatusUpdateFactory.newLatLngZoom(
            LatLng(lat, lng), zoom
        )
        else com.baidu.mapapi.map.MapStatusUpdateFactory.newLatLng(
            LatLng(lat, lng)
        )
        map.setMapStatus(update)
    }

    override val cameraTargetLat: Double?
        get() = map.mapStatus?.target?.latitude
    override val cameraTargetLng: Double?
        get() = map.mapStatus?.target?.longitude

    private var cameraFinishListener: ((Double, Double) -> Unit)? = null
    private var cameraMoveListener: ((Double, Double) -> Unit)? = null

    init {
        map.setOnMapStatusChangeListener(object :
            BaiduMap.OnMapStatusChangeListener {
            private var lastReason: Int = 0
            override fun onMapStatusChangeStart(p0: com.baidu.mapapi.map.MapStatus?) {}
            override fun onMapStatusChangeStart(p0: com.baidu.mapapi.map.MapStatus?, p1: Int) {
                lastReason = p1
            }

            override fun onMapStatusChange(p0: com.baidu.mapapi.map.MapStatus?) {
                if (lastReason == BaiduMap.OnMapStatusChangeListener.REASON_GESTURE) {
                    p0?.target?.let {
                        cameraMoveListener?.invoke(it.latitude, it.longitude)
                    }
                }
            }

            override fun onMapStatusChangeFinish(p0: com.baidu.mapapi.map.MapStatus?) {
                if (lastReason == BaiduMap.OnMapStatusChangeListener.REASON_GESTURE) {
                    p0?.target?.let {
                        cameraFinishListener?.invoke(it.latitude, it.longitude)
                    }
                }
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
        // B1-X2：隐藏百度自带的 +/- 缩放按钮（与 AMap/Google 的 isZoomControlsEnabled=false 对齐）。
        // 注意不能用 map.uiSettings.isZoomEnabled——本仓 SDK 8.2.0 的 UiSettings 没有该属性（javap 已核实），
        // TextureMapView.showZoomControls(boolean) 才是正确 API
        mapView.showZoomControls(false)
        map.uiSettings.isZoomGesturesEnabled = true
        map.uiSettings.isScrollGesturesEnabled = true
        map.uiSettings.isOverlookingGesturesEnabled = true
        map.uiSettings.isRotateGesturesEnabled = true
    }

    override fun setMapType(type: AppMapType) {
        currentMapType = type
        when (type) {
            AppMapType.NORMAL -> {
                map.mapType = BaiduMap.MAP_TYPE_NORMAL
            }

            AppMapType.SATELLITE -> {
                map.mapType = BaiduMap.MAP_TYPE_SATELLITE
            }

            AppMapType.MAP_3D -> {
                map.mapType = BaiduMap.MAP_TYPE_NORMAL
            }
        }
    }
}

@Composable
fun BaiduMapViewContainer(
    context: Context,
    lifecycleOwner: LifecycleOwner,
    isDark: Boolean,
    modifier: Modifier,
    onMapReady: (AppMapController) -> Unit,
    onControllerCreated: (AppMapController) -> Unit
) {
    val baiduMapView = remember {
        TextureMapView(context)
    }

    // B3-F4：暗色兜底覆盖层需要一个宿主容器。TextureMapView.addView 对非 MapViewLayoutParams
    // 的调用是 no-op（javap 反编译 SDK 8.2.0 核实），覆盖层不能塞进 mapView，包一层 FrameLayout
    val mapHost = remember {
        android.widget.FrameLayout(context).apply { addView(baiduMapView) }
    }

    DisposableEffect(lifecycleOwner.lifecycle, baiduMapView) {
        // 销毁只在 onDispose 里做一次：界面关闭时 ON_DESTROY 和 onDispose 都会到，重复销毁会弄坏地图 SDK 的共享渲染状态，
        // 进程还活着时再打开界面，新地图就会停在空白或 SDK 默认的北京
        var resumed = false
        fun resume() { if (!resumed) { resumed = true; baiduMapView.onResume() } }
        fun pause() { if (resumed) { resumed = false; baiduMapView.onPause() } }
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
            baiduMapView.onDestroy()
        }
    }

    AndroidView(
        factory = {
            mapHost.apply {
                baiduMapView.setOnTouchListener { v, _ -> v.parent?.requestDisallowInterceptTouchEvent(true); false }
                baiduMapView.map.setOnMapLoadedCallback {
                    val controller =
                        BaiduMapControllerImpl(baiduMapView.map, baiduMapView, mapHost, context)
                    onControllerCreated(controller)
                    controller.setDarkMode(isDark, context)
                    onMapReady(controller)
                }
            }
        },
        modifier = modifier
    )
}
