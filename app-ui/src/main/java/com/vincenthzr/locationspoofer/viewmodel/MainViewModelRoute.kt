package com.vincenthzr.locationspoofer.viewmodel

import android.widget.Toast
import com.vincenthzr.locationspoofer.data.motion.MotionController
import java.util.Locale
import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.data.model.AppState
import com.vincenthzr.locationspoofer.data.model.MapEngine
import com.vincenthzr.locationspoofer.data.model.effectiveMapEngine
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.model.RoutePlanStage
import com.vincenthzr.locationspoofer.data.model.RouteRunMode
import com.vincenthzr.locationspoofer.data.model.RouteTravelMode
import com.vincenthzr.locationspoofer.data.model.SavedLocation
import com.vincenthzr.locationspoofer.data.model.SimMode
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

// MainViewModel 的路线规划、收藏位置/路线与自动巡航相关扩展函数

/** 手动选点路线的硬上限（超过后丢弃并提示）：超限路线会把 desired_config 的 route_points 撑大 */
private const val MAX_ROUTE_POINTS = 500

internal fun MainViewModel.addRoutePoint(lat: Double, lng: Double) {
    val current = _uiState.value.routePoints
    if (current.size >= MAX_ROUTE_POINTS) {
        Toast.makeText(context, R.string.route_point_limit_reached, Toast.LENGTH_SHORT).show()
        return
    }
    _uiState.update { it.copy(routePoints = it.routePoints + RoutePoint(lat, lng)) }
}

/** 撤销最后一个路点 */

internal fun MainViewModel.undoLastRoutePoint() {
    _uiState.update { state ->
        if (state.routePoints.isEmpty()) state
        else state.copy(routePoints = state.routePoints.dropLast(1))
    }
}

/** 结束选点 → READY */

internal fun MainViewModel.finishSelectingPoints() {
    if (_uiState.value.routePoints.size < 2) return
    _uiState.update { it.copy(routePlanStage = RoutePlanStage.READY) }
}

/** 重新选点：清空路点，回到 SELECTING */

internal fun MainViewModel.restartSelectingPoints() {
    _uiState.update {
        it.copy(
            routePoints = emptyList(),
            routePlanStage = RoutePlanStage.SELECTING,
            selectedCollectionRouteId = null
        )
    }
}

/** 设置路线运行模式 */

internal fun MainViewModel.setRouteRunMode(mode: RouteRunMode) {
    _uiState.update { it.copy(routeRunMode = mode) }
}

/** 保存路线的结果：Success 落库成功；DuplicateName 与库内已有同名路线；Failed 写库异常 */
internal sealed interface SaveRouteResult {
    data object Failed : SaveRouteResult
    data object DuplicateName : SaveRouteResult
    data object Success : SaveRouteResult
}

// 串行化"重名复查 + 插入"：两处同开弹窗等并发保存不再互相穿插，
// 复查到插入之间没有留给第二条同名路线落库的窗口
private val saveRouteMutex = kotlinx.coroutines.sync.Mutex()

/**
 * 可等待的保存路线：返回结果而非 fire-and-forget，调用方（SaveRouteDialog.confirmSave）
 * 拿到结果后才决定成功提示/关弹窗、重名提示换名或失败提示重试。
 * - 插入前在保存协程内用 DB 最新快照做最终重名复查，兜住 UI 列表快照的 TOCTOU
 *   与导入合并产生的存量同名行（saved_routes 对 name 无唯一约束，REPLACE 只按主键去重）；
 * - Room 异常就地捕获为 Failed，不再沿协程默认处理器击穿进程。
 */
internal suspend fun MainViewModel.saveRoute(name: String, points: List<RoutePoint>): SaveRouteResult =
    saveRouteMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                if (locationRepository.getAllSavedRoutesList().any { it.name == name }) {
                    return@withContext SaveRouteResult.DuplicateName
                }
                locationRepository.insertSavedRoute(name, points)
                SaveRouteResult.Success
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                SaveRouteResult.Failed
            }
        }
    }

internal fun MainViewModel.deleteSavedRoute(route: com.vincenthzr.locationspoofer.data.model.SavedRoute) {
    viewModelScope.launch(Dispatchers.IO) {
        // 按实体主键删除：SavedRoute 透传 SavedRouteEntity.id（映射见 MainViewModelSettings），
        // 同名路线只删目标条目；id 未携带（旧数据映射缺 id）时才退回按名称匹配
        val routes = locationRepository.getSavedRoutes().first()
        val entity = routes.firstOrNull { route.id > 0L && it.id == route.id }
            ?: routes.firstOrNull { it.name == route.name }
        if (entity != null) {
            locationRepository.deleteSavedRoute(entity)
        } else {
            // id 与 name 都查不到（多半已被别处删除/列表数据过期）：提示而非静默无效
            android.widget.Toast.makeText(
                context,
                context.getString(
                    com.vincenthzr.locationspoofer.ui.R.string.route_delete_not_found,
                    route.name
                ),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }
}

/** 设置循环模式速度 */

internal fun MainViewModel.setRouteSimMode(mode: SimMode) {
    _uiState.update {
        it.copy(
            routeSimMode = mode,
            routeTravelMode = RouteTravelMode.suggestedFor(mode) ?: it.routeTravelMode
        )
    }
}

/** 设置真实路线规划的出行方式（步行 / 驾车） */
internal fun MainViewModel.setRouteTravelMode(mode: RouteTravelMode) {
    _uiState.update { it.copy(routeTravelMode = mode) }
}

/** 设置自定义速度 (m/s) */

internal fun MainViewModel.setCustomSpeedMs(speed: Double) {
    _uiState.update { it.copy(customSpeedMs = speed.coerceIn(0.1, 100.0)) }
}

/** 获取实际生效的速度 (m/s) */

private fun MainViewModel.getEffectiveSpeedMs(): Double {
    val state = _uiState.value
    return if (state.routeSimMode == SimMode.CUSTOM) state.customSpeedMs
    else state.routeSimMode.speedMs
}

/** 摇杆推满时的速度；自定义速度未填或为 0 时回退到步行速度，避免摇杆推不动 */
internal fun MainViewModel.joystickMaxSpeedMs(): Float =
    getEffectiveSpeedMs().takeIf { it > 0.0 }?.toFloat() ?: SimMode.WALKING.speedMs.toFloat()

/** 首页地图确认选点 */

internal fun MainViewModel.confirmMapPoint(lat: Double, lng: Double, isDragging: Boolean = false) {
    // 路线模拟进行中时，定位页的地图会跟着模拟位置移动；这些镜头变化不是用户选点，
    // 否则会把模拟切成定点、路线中途停下（速度档位也随之变成"静止"显示 0 m/s）
    if (_uiState.value.routePlanStage == RoutePlanStage.RUNNING) return
    _uiState.update {
        it.copy(
            latitudeInput = formatCoordinateInput(lat),
            longitudeInput = formatCoordinateInput(lng),
            mapConfirmedPoint = Pair(lat, lng),
            showCoordinateError = false
        )
    }
    evaluateMockCapabilities()
    val state = _uiState.value
    if (state.isSpoofingActive) {
        settingsRepository.setLastSpoofedPosition(lat, lng)
        viewModelScope.launch {
            if (state.mockWifi && !hasLocalWifiWithin50m(lat, lng) && !isDragging) {
                fetchWifiFromWigleSync(lat, lng)
            }
            if (state.mockCell && !hasLocalCellsWithin50m(lat, lng) && !isDragging) {
                fetchCellFromOpenCellIdSync(lat, lng)
            }
            evaluateMockCapabilitiesSuspend(lat, lng)
            val updatedState = _uiState.value
            locationRepository.updateConfig(
                lat = lat,
                lng = lng,
                simMode = "STILL",
                simBearing = 0f,
                startTime = SpoofingState.startTimestamp,
                routePoints = emptyList(),
                isRouteMode = false,
                appCoordinateSystems = updatedState.appCoordinateSystems,
                wifiJson = updatedState.collectedWifiJson,
                cellJson = updatedState.collectedCellJson,
                bluetoothJson = updatedState.collectedBluetoothJson,
                mockWifi = updatedState.mockWifi && updatedState.canMockWifi,
                // 与定点启动路径同一门控：无本地基站数据时不把 mock_cell 下发，
                // 空 cell_json + mock_cell=true 会让假基站顶掉真实身份
                mockCell = updatedState.mockCell && updatedState.canMockCell,
                mockBluetooth = updatedState.mockBluetooth && updatedState.canMockBluetooth,
                enableJitter = updatedState.enableJitter
            )
            motionController.onStaticStarted(lat, lng)
        }
    }
}

/** 清除地图选点状态 */

internal fun MainViewModel.setUseRealRoute(use: Boolean) {
    _uiState.update { it.copy(useRealRoute = use) }
}

internal fun MainViewModel.setStayAtRouteStopPoint(stay: Boolean) {
    settingsRepository.stayAtRouteStopPoint = stay
    _uiState.update { it.copy(stayAtRouteStopPoint = stay) }
}

internal fun MainViewModel.setStopAtDestination(stop: Boolean) {
    _uiState.update { it.copy(stopAtDestination = stop) }
}

internal fun MainViewModel.setEnableStepSimulation(enable: Boolean) {
    _uiState.update { it.copy(enableStepSimulation = enable) }
}

internal fun MainViewModel.setStepCadenceSpm(spm: Int) {
    _uiState.update { it.copy(stepCadenceSpm = spm) }
}

internal fun MainViewModel.setIsAutoCadence(auto: Boolean) {
    _uiState.update { it.copy(isAutoCadence = auto) }
}

/**
 * 开始路线模拟。
 * - 手动模式：路线以暂停状态开始并自动打开悬浮摇杆，摇杆自由移动，点"开始"后沿路线前进。
 * - 循环模式：启动 spoofing，自动沿路线点按速度移动，到终点后反向循环。
 */

internal fun MainViewModel.startRoutePlanning() {
    val state = _uiState.value
    // 路线拉取进行中防重入：再次触发会 fetchRouteJob?.cancel() 掉在途拉取并立即重新进入
    // 拉取/直跑分支，造成重复网络请求与状态半初始化。UI 侧有 isFetchingRoute 全屏遮罩拦截，
    // 这里作 VM 层兜底（fetchRealRouteAndStart 内的 stage 复查只防"停止后迟到回调"，防不了本入口）
    if (state.isFetchingRoute) return
    if (state.isContinuousScanning || state.isStoppingCollection) {
        android.widget.Toast.makeText(
            context,
            context.getString(com.vincenthzr.locationspoofer.ui.R.string.disable_continuous_scan_route_first),
            android.widget.Toast.LENGTH_SHORT
        ).show()
        return
    }
    if (state.routePoints.size < 2) return
    // 手动模式完全靠悬浮摇杆操作，没有悬浮窗权限就不启动，免得路线停在起点无法控制
    if (state.routeRunMode == RouteRunMode.MANUAL && !ensureOverlayPermission()) return
    if (!ensureMockModeReady()) return
    realLocationHandoff.cancel()

    val routeProvider = if (state.useRealRoute) pickRouteProvider(state) else null
    if (state.useRealRoute && routeProvider == null) {
        // 高德、百度 Key 都没填时直接走直线，不去请求必然失败的接口
        android.widget.Toast.makeText(
            context,
            context.getString(R.string.route_plan_no_key),
            android.widget.Toast.LENGTH_LONG
        ).show()
        startSimulationWithPoints(state.routePoints, state)
    } else if (routeProvider != null) {
        _uiState.update { it.copy(isFetchingRoute = true) }
        // 存为成员：stopRoutePlanning/stopSpoofing 取消进行中的拉取，回调不再写状态/启动模拟
        fetchRouteJob?.cancel()
        fetchRouteJob = fetchRealRouteAndStart(state.routePoints, state, routeProvider)
    } else {
        startSimulationWithPoints(state.routePoints, state)
    }
}

private enum class RouteProvider { AMAP, BAIDU, GOOGLE }

/**
 * 用当前实际显示的那家地图（见 effectiveMapEngine）的路线服务，保证地图和路线是同一家；
 * 只有手动选的那家没填 Key 时，才按 高德 → 百度 → 谷歌 的顺序退到有 Key 的；一个 Key 都没有返回 null
 */
private fun MainViewModel.pickRouteProvider(state: AppState): RouteProvider? {
    val hasAmapKey = settingsRepository.getAmapApiKey().isNotBlank()
    val hasBaiduKey = settingsRepository.getBaiduApiKey().isNotBlank()
    val hasGoogleKey = settingsRepository.getGoogleApiKey().isNotBlank()
    return when {
        state.effectiveMapEngine == MapEngine.AMAP && hasAmapKey -> RouteProvider.AMAP
        state.effectiveMapEngine == MapEngine.BAIDU && hasBaiduKey -> RouteProvider.BAIDU
        state.effectiveMapEngine == MapEngine.GOOGLE && hasGoogleKey -> RouteProvider.GOOGLE
        hasAmapKey -> RouteProvider.AMAP
        hasBaiduKey -> RouteProvider.BAIDU
        hasGoogleKey -> RouteProvider.GOOGLE
        else -> null
    }
}

/** 一段规划好的路线：沿路坐标、每个导航步骤末尾在 points 里的下标、全程红绿灯数（步行为 0） */
private class RouteSegment(
    val points: List<RoutePoint>,
    val stepEndIndices: List<Int>,
    val trafficLights: Int
)

/** 把各家 SDK 的"步骤 → 坐标串"拍平成一段路线，同时记下每个步骤末尾的下标 */
private fun <S> buildSegment(
    steps: List<S>?,
    stepPoints: (S) -> List<Pair<Double, Double>>?,
    trafficLights: Int
): RouteSegment {
    val segmentPoints = mutableListOf<RoutePoint>()
    val stepEndIndices = mutableListOf<Int>()
    for (step in steps.orEmpty()) {
        stepPoints(step)?.forEach { (lat, lng) -> segmentPoints.add(RoutePoint(lat, lng, 0.0)) }
        if (segmentPoints.isNotEmpty()) stepEndIndices.add(segmentPoints.size - 1)
    }
    return RouteSegment(segmentPoints, stepEndIndices, trafficLights)
}

private fun fetchAmapSegment(
    routeSearch: com.amap.api.services.route.RouteSearchV2,
    from: RoutePoint,
    to: RoutePoint,
    travelMode: RouteTravelMode
): RouteSegment? {
    val fromAndTo = com.amap.api.services.route.RouteSearchV2.FromAndTo(
        com.amap.api.services.core.LatLonPoint(from.lat, from.lng),
        com.amap.api.services.core.LatLonPoint(to.lat, to.lng)
    )
    return when (travelMode) {
        RouteTravelMode.DRIVE -> {
            // 驾车路线查询（默认策略，速度优先，不考虑路况）
            val query = com.amap.api.services.route.RouteSearchV2.DriveRouteQuery(
                fromAndTo,
                com.amap.api.services.route.RouteSearchV2.DrivingStrategy.DEFAULT,
                null,
                null,
                ""
            )
            // V2 接口默认不返回坐标串和红绿灯数，要显式请求
            query.showFields = com.amap.api.services.route.RouteSearchV2.ShowFields.POLINE or
                    com.amap.api.services.route.RouteSearchV2.ShowFields.COST
            val path = routeSearch.calculateDriveRoute(query)?.paths?.firstOrNull() ?: return null
            buildSegment(path.steps, { s -> s.polyline?.map { it.latitude to it.longitude } }, path.cost?.trafficLights ?: 0)
        }

        RouteTravelMode.WALK -> {
            val query = com.amap.api.services.route.RouteSearchV2.WalkRouteQuery(fromAndTo)
            query.showFields = com.amap.api.services.route.RouteSearchV2.ShowFields.POLINE
            val path = routeSearch.calculateWalkRoute(query)?.paths?.firstOrNull() ?: return null
            buildSegment(path.steps, { s -> s.polyline?.map { it.latitude to it.longitude } }, 0)
        }
    }
}

/**
 * 百度路线。百度 SDK 只有异步接口，这里挂起等回调；LocationApp 里已把 SDK 坐标类型设为 GCJ02，
 * 入参和返回的坐标与高德、App 内部保持一致，不需要再转换。
 */
private suspend fun fetchBaiduSegment(
    from: RoutePoint,
    to: RoutePoint,
    travelMode: RouteTravelMode
): RouteSegment? =
    withTimeoutOrNull(15_000L) {
        suspendCancellableCoroutine { cont ->
            val search = com.baidu.mapapi.search.route.RoutePlanSearch.newInstance()
            cont.invokeOnCancellation { search.destroy() }
            fun finish(segment: RouteSegment?) {
                search.destroy()
                if (cont.isActive) cont.resume(segment)
            }
            fun isOk(result: com.baidu.mapapi.search.core.SearchResult?) =
                result != null && result.error == com.baidu.mapapi.search.core.SearchResult.ERRORNO.NO_ERROR

            search.setOnGetRoutePlanResultListener(object :
                com.baidu.mapapi.search.route.OnGetRoutePlanResultListener {
                override fun onGetDrivingRouteResult(result: com.baidu.mapapi.search.route.DrivingRouteResult?) {
                    val line = result?.takeIf { isOk(it) }?.routeLines?.firstOrNull()
                    finish(line?.let { l ->
                        buildSegment(l.allStep, { s -> s.wayPoints?.map { it.latitude to it.longitude } }, l.lightNum)
                    })
                }

                override fun onGetWalkingRouteResult(result: com.baidu.mapapi.search.route.WalkingRouteResult?) {
                    val line = result?.takeIf { isOk(it) }?.routeLines?.firstOrNull()
                    finish(line?.let { l ->
                        buildSegment(l.allStep, { s -> s.wayPoints?.map { it.latitude to it.longitude } }, 0)
                    })
                }

                override fun onGetTransitRouteResult(p0: com.baidu.mapapi.search.route.TransitRouteResult?) {}
                override fun onGetMassTransitRouteResult(p0: com.baidu.mapapi.search.route.MassTransitRouteResult?) {}
                override fun onGetIndoorRouteResult(p0: com.baidu.mapapi.search.route.IndoorRouteResult?) {}
                override fun onGetBikingRouteResult(p0: com.baidu.mapapi.search.route.BikingRouteResult?) {}
                override fun onGetIntegralRouteResult(p0: com.baidu.mapapi.search.route.IntegralRouteResult?) {}
            })
            val fromNode = com.baidu.mapapi.search.route.PlanNode.withLocation(com.baidu.mapapi.model.LatLng(from.lat, from.lng))
            val toNode = com.baidu.mapapi.search.route.PlanNode.withLocation(com.baidu.mapapi.model.LatLng(to.lat, to.lng))
            val started = when (travelMode) {
                RouteTravelMode.DRIVE -> search.drivingSearch(
                    com.baidu.mapapi.search.route.DrivingRoutePlanOption().from(fromNode).to(toNode)
                )
                RouteTravelMode.WALK -> search.walkingSearch(
                    com.baidu.mapapi.search.route.WalkingRoutePlanOption().from(fromNode).to(toNode)
                )
            }
            if (!started) finish(null)
        }
    }

private val googleRoutesClient by lazy {
    okhttp3.OkHttpClient.Builder()
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .build()
}

/**
 * 谷歌路线。Android SDK 里没有路线规划，只能直接调 Routes API（computeRoutes）。
 * 谷歌按 WGS-84 计算，App 内部统一存 GCJ-02，进出都要转换（境外时转换函数原样返回）。
 * 请求失败时抛出带谷歌错误信息的异常，由外层 Toast 提示（例如 Key 未开通 Routes API）。
 */
private fun fetchGoogleSegment(
    apiKey: String,
    androidPackage: String,
    androidCertSha1: String,
    from: RoutePoint,
    to: RoutePoint,
    travelMode: RouteTravelMode
): RouteSegment? {
    fun latLngJson(p: RoutePoint): org.json.JSONObject {
        val wgs = com.vincenthzr.locationspoofer.utils.CoordinateUtils.gcj02ToWgs84(p.lat, p.lng)
        return org.json.JSONObject().put(
            "location", org.json.JSONObject().put(
                "latLng", org.json.JSONObject().put("latitude", wgs.lat).put("longitude", wgs.lng)
            )
        )
    }

    val body = org.json.JSONObject()
        .put("origin", latLngJson(from))
        .put("destination", latLngJson(to))
        .put("travelMode", if (travelMode == RouteTravelMode.WALK) "WALK" else "DRIVE")
        .put("polylineEncoding", "ENCODED_POLYLINE")
    val request = okhttp3.Request.Builder()
        .url("https://routes.googleapis.com/directions/v2:computeRoutes")
        .header("X-Goog-Api-Key", apiKey)
        // Key 在谷歌云控制台限制为"Android 应用"时，REST 请求要自己带上包名和签名才会放行
        .header("X-Android-Package", androidPackage)
        .header("X-Android-Cert", androidCertSha1)
        // 只要每一步的坐标串，减少返回数据量（也决定计费档位）
        .header("X-Goog-FieldMask", "routes.legs.steps.polyline.encodedPolyline")
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()

    googleRoutesClient.newCall(request).execute().use { response ->
        val text = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            val message = runCatching {
                org.json.JSONObject(text).getJSONObject("error").getString("message")
            }.getOrDefault("HTTP ${response.code}")
            throw java.io.IOException("Google Routes: $message")
        }
        val route = org.json.JSONObject(text).optJSONArray("routes")?.optJSONObject(0) ?: return null
        val steps = buildList {
            val legs = route.optJSONArray("legs") ?: return null
            for (i in 0 until legs.length()) {
                val legSteps = legs.getJSONObject(i).optJSONArray("steps") ?: continue
                for (j in 0 until legSteps.length()) add(legSteps.getJSONObject(j))
            }
        }
        return buildSegment(steps, { step ->
            step.optJSONObject("polyline")?.optString("encodedPolyline")
                ?.takeIf { it.isNotEmpty() }
                ?.let(::decodeGooglePolyline)
                ?.map { (lat, lng) ->
                    val gcj = com.vincenthzr.locationspoofer.utils.CoordinateUtils.wgs84ToGcj02(lat, lng)
                    gcj.lat to gcj.lng
                }
        }, 0)
    }
}

/** 谷歌 Encoded Polyline 解码（精度 1e-5） */
private fun decodeGooglePolyline(encoded: String): List<Pair<Double, Double>> {
    val result = mutableListOf<Pair<Double, Double>>()
    var index = 0
    var lat = 0
    var lng = 0
    fun nextValue(): Int {
        var shift = 0
        var value = 0
        var b: Int
        do {
            b = encoded[index++].code - 63
            value = value or ((b and 0x1f) shl shift)
            shift += 5
        } while (b >= 0x20)
        return if (value and 1 != 0) (value shr 1).inv() else value shr 1
    }
    while (index < encoded.length) {
        lat += nextValue()
        lng += nextValue()
        result.add(lat / 1e5 to lng / 1e5)
    }
    return result
}

private fun MainViewModel.fetchRealRouteAndStart(
    points: List<RoutePoint>,
    state: AppState,
    provider: RouteProvider
): kotlinx.coroutines.Job = viewModelScope.launch(Dispatchers.IO) {
    try {
        // 拉取期间点了停止/重新选点：不继续请求也不启动
        if (_uiState.value.routePlanStage == RoutePlanStage.RUNNING ||
            _uiState.value.routePlanStage == RoutePlanStage.IDLE
        ) {
            _uiState.update { it.copy(isFetchingRoute = false) }
            return@launch
        }
        val amapRouteSearch = if (provider == RouteProvider.AMAP) {
            com.amap.api.services.core.ServiceSettings.updatePrivacyShow(context, true, true)
            com.amap.api.services.core.ServiceSettings.updatePrivacyAgree(context, true)
            com.amap.api.services.route.RouteSearchV2(context)
        } else null
        val allRealPoints = mutableListOf<RoutePoint>()
        var hasError = false

        for (i in 0 until points.size - 1) {
            // 停止/取消后不再继续分段请求：Job 已取消时 currentCoroutineContext().active 标记可发现
            val ctx = kotlinx.coroutines.currentCoroutineContext()
            if (ctx[kotlinx.coroutines.Job]?.isActive != true) {
                throw kotlinx.coroutines.CancellationException("route fetch cancelled")
            }
            // 相邻两个选点之间分段规划
            val segment = when (provider) {
                RouteProvider.AMAP -> fetchAmapSegment(amapRouteSearch!!, points[i], points[i + 1], state.routeTravelMode)
                RouteProvider.BAIDU -> fetchBaiduSegment(points[i], points[i + 1], state.routeTravelMode)
                RouteProvider.GOOGLE -> fetchGoogleSegment(
                    settingsRepository.getGoogleApiKey(),
                    context.packageName,
                    state.appSha1.replace(":", ""),
                    points[i], points[i + 1], state.routeTravelMode
                )
            }
            if (segment == null || segment.points.isEmpty()) {
                hasError = true
                break
            }
            val segmentPoints = segment.points.toMutableList()
            // 在随机几个导航步骤的末尾停 15 秒，模拟红绿灯
            if (segment.trafficLights > 0 && segment.stepEndIndices.isNotEmpty()) {
                segment.stepEndIndices.shuffled().take(segment.trafficLights).forEach { idx ->
                    segmentPoints[idx] = segmentPoints[idx].copy(waitSec = 15.0)
                }
            }
            allRealPoints.addAll(segmentPoints)
        }

        // 响应回来时用户可能已经停止：stage 不再是 READY/SELECTING 就丢弃本次结果
        val stage = _uiState.value.routePlanStage
        if (stage != RoutePlanStage.READY && stage != RoutePlanStage.SELECTING) {
            withContext(Dispatchers.Main) { _uiState.update { it.copy(isFetchingRoute = false) } }
            return@launch
        }
        if (!hasError && allRealPoints.isNotEmpty()) {
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(isFetchingRoute = false) }
                startSimulationWithPoints(allRealPoints, state)
            }
        } else {
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(isFetchingRoute = false) }
                android.widget.Toast.makeText(
                    context,
                    context.getString(R.string.route_plan_failed_fallback_straight),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                startSimulationWithPoints(points, state)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        // 被停止方取消：清遮罩即可，不回退启动
        withContext(Dispatchers.Main) { _uiState.update { it.copy(isFetchingRoute = false) } }
        throw e
    } catch (e: Exception) {
        e.printStackTrace()
        val stage = _uiState.value.routePlanStage
        if (stage != RoutePlanStage.READY && stage != RoutePlanStage.SELECTING) {
            withContext(Dispatchers.Main) { _uiState.update { it.copy(isFetchingRoute = false) } }
            return@launch
        }
        withContext(Dispatchers.Main) {
            _uiState.update { it.copy(isFetchingRoute = false) }
            var msg = context.getString(R.string.route_request_exception, e.message ?: "")
            if (e is com.amap.api.services.core.AMapException) {
                val errCode = e.errorCode
                val errMsg = e.errorMessage ?: ""
                msg = context.getString(R.string.amap_api_exception_format, errCode, errMsg)
                if (errCode == 10003 || errCode == 10012 || errCode == 10013 || errCode == 1800 || errCode == 18000 ||
                    errMsg.contains("额度") || errMsg.contains("limit", ignoreCase = true)
                ) {
                    msg = context.getString(R.string.amap_quota_exhausted_fallback_format, errMsg)
                }
            }
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG)
                .show()
            startSimulationWithPoints(points, state)
        }
    } finally {
        // 本任务结束时若成员仍指向自己则清空，避免悬挂引用
        if (fetchRouteJob === kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]) {
            fetchRouteJob = null
        }
    }
}

private fun MainViewModel.startSimulationWithPoints(pointsToRun: List<RoutePoint>, state: AppState) {
    if (pointsToRun.size < 2) return
    // 用户取消守卫：入口只在等待配置（READY）/选点（SELECTING）阶段有效。
    // 用户已停止（stage 已被置 IDLE）或已有会话在跑（RUNNING，含进程恢复的路线会话）时，
    // 迟到的拉取回调/重复触发在这里直接忽略，防双会话、防覆盖运行中的会话；
    // 停止路径里的定点 startSpoofing 不走这里，不受影响。
    val stage = _uiState.value.routePlanStage
    if (stage != RoutePlanStage.READY && stage != RoutePlanStage.SELECTING) return
    val startPoint = pointsToRun.first()

    _uiState.update {
        it.copy(
            latitudeInput = formatCoordinateInput(startPoint.lat),
            longitudeInput = formatCoordinateInput(startPoint.lng),
            routePlanStage = RoutePlanStage.RUNNING,
            routePoints = pointsToRun
        )
    }

    val isLoop = _uiState.value.routeRunMode == RouteRunMode.LOOP
    val now = System.currentTimeMillis()
    val speed = getEffectiveSpeedMs()

    SpoofingState.startTimestamp = now
    SpoofingState.latitude = startPoint.lat
    SpoofingState.longitude = startPoint.lng
    SpoofingState.simBearing = 0f

    // 和定点模拟一样记下"正在模拟"：界面重建后（退出再打开、从通知打开）才知道要显示停止按钮，
    // 通知栏的停止和"交还真实位置"也靠它判断有没有新的模拟在跑
    settingsRepository.isSpoofingActive = true
    settingsRepository.setLastSpoofedPosition(startPoint.lat, startPoint.lng)

    // 存为成员（B18-X2，与 fetchRouteJob/startSpoofingJob 同模式）：stopRoutePlanning/stopSpoofing
    // 停止时 cancel，且恢复后复查 stage——否则停止方先拿到 sessionMutex 时 startSpoofing 静默返回，
    // 尾部仍会重新登记路线会话、弹悬浮摇杆、把 UI isSpoofingActive 重新置 true
    routeStartJob?.cancel()
    routeStartJob = viewModelScope.launch {
        // 配置必须来自路线起点，避免将此前地图位置的环境数据带入模拟。
        val records = environmentRecordsAt(startPoint.lat, startPoint.lng)
        val (wifi, cell, bluetooth) = locationToJson(records, startPoint.lat, startPoint.lng)
        // 读环境数据期间已经点了停止：不再启动，免得路线在界面显示"已停止"时照样跑
        if (_uiState.value.routePlanStage != RoutePlanStage.RUNNING) return@launch
        // canMock* 按"路线起点 50m 内有没有对应环境数据"重估：路线起点往往不是定位页当前评估过的点，
        // 沿用定位页的 canMock* 会把空的 wifi/cell 环境配上 mock_*=true 下发，清零目标 App 的网络环境。
        // locationToJson 空数据形状：wifi="{}"、cell="[]"、bluetooth="[]"（MainViewModelDataIO:196）
        val hasLocalWifi = runCatching {
            val obj = org.json.JSONObject(wifi)
            obj.has("connectedWifi") || (obj.optJSONArray("nearbyWifi")?.length() ?: 0) > 0
        }.getOrDefault(false)
        val hasLocalCell = runCatching { org.json.JSONArray(cell).length() > 0 }.getOrDefault(false)
        val hasLocalBt = runCatching { org.json.JSONArray(bluetooth).length() > 0 }.getOrDefault(false)
        _uiState.update {
            it.copy(
                collectedWifiJson = wifi,
                collectedCellJson = cell,
                collectedBluetoothJson = bluetooth,
                canMockWifi = hasLocalWifi,
                canMockCell = hasLocalCell,
                canMockBluetooth = hasLocalBt
            )
        }
        locationRepository.startSpoofing(
            context,
            startPoint.lat,
            startPoint.lng,
            if (isLoop) _uiState.value.routeSimMode.name else "STILL",
            0f,
            now,
            pointsToRun,
            isLoop,
            _uiState.value.appCoordinateSystems,
            _uiState.value.collectedWifiJson,
            _uiState.value.collectedCellJson,
            _uiState.value.collectedBluetoothJson,
            // 与定点启动路径（MainViewModelSpoofing.startSpoofing）保持同一门控：
            // 开关开着但路线起点 50m 内没有对应的环境采集数据时，不能把 mock 开关原样下发——
            // wifi_json 为空的 mock_wifi=true 会把目标 App 眼里的 Wi-Fi/基站/蓝牙环境整体清零，
            // 触发"无法连接网络"与定位饥饿（真机复现 2026-11-16 晚间轮）。
            _uiState.value.mockWifi && _uiState.value.canMockWifi,
            _uiState.value.mockCell && _uiState.value.canMockCell,
            _uiState.value.mockBluetooth && _uiState.value.canMockBluetooth,
            _uiState.value.enableJitter,
            speedMs = speed,
            stopAtDestination = _uiState.value.stopAtDestination,
            enableStepSimulation = _uiState.value.enableStepSimulation,
            stepCadenceSpm = _uiState.value.stepCadenceSpm,
            isAutoCadence = _uiState.value.isAutoCadence
        )
        // startSpoofing 可能被停止方抢先（sessionMutex 内 isSpoofingActive 复查后静默返回，
        // 或本协程已被 stopRoutePlanning/stopSpoofing cancel）：复查不满足即放弃收尾，
        // 不再登记路线会话、不弹摇杆、不回写 isSpoofingActive（B18-X2）
        if (_uiState.value.routePlanStage != RoutePlanStage.RUNNING) return@launch
        val preset = MotionController.SpeedPreset(_uiState.value.routeSimMode.name, joystickMaxSpeedMs().toDouble())
        // 手动模式同样加载路线，只是以暂停状态开始、由悬浮摇杆控制，点"开始"后沿路线前进
        motionController.onRouteStarted(pointsToRun, preset, _uiState.value.stopAtDestination, now, startPaused = !isLoop)
        // 悬浮摇杆只在手动模式下出现；停止模拟后它会随 MotionController 结束会话自行关闭
        if (!isLoop) locationRepository.setFloatingJoystickVisible(context, true)
        _uiState.update {
            it.copy(isSpoofingActive = true)
        }
    }
}

/** 停止路线模拟，重置所有状态 */

/**
 * 停止路线模拟。[stayAtStopPoint] 为 true 时不回到真实位置，改为在路线停下的地方接着定点模拟
 * （路线设置里的"停止后留在原地"）；之后在定位页再点停止才彻底结束。
 * [onStopped] 在停止完全落地后回调（主线程；彻底停止路径 = stopSpoofing 与 realLocationHandoff
 * 收尾完成之后），供"运行中载入收藏路线"这类要在停止后接管界面状态的调用方使用——
 * UI 的 IDLE+清空复位在这里同步执行（B18-X2），stopSpoofing 与交还真实位置仍在协程里异步进行，
 * 会覆盖运行配置的写入方仍要等 [onStopped] 再动手。默认 null，原有行为不变。
 */
internal fun MainViewModel.stopRoutePlanning(
    stayAtStopPoint: Boolean = _uiState.value.stayAtRouteStopPoint,
    onStopped: (() -> Unit)? = null
) {
    // 先取消进行中的路线拉取与启动协程：回调/收尾不再写状态、登记路线会话、弹摇杆（B18-X2）
    fetchRouteJob?.cancel()
    fetchRouteJob = null
    routeStartJob?.cancel()
    routeStartJob = null
    val motion = motionController.state.value
    // 路线还没真正跑起来（启动中就点了停止）时没有"停下的地方"，按普通停止处理
    if (stayAtStopPoint && motion.active) {
        motionController.onStopped()
        environmentUpdateJob?.cancel()
        _uiState.update {
            it.copy(
                routePlanStage = RoutePlanStage.IDLE,
                routePoints = emptyList(),
                routeRunMode = RouteRunMode.LOOP,
                latitudeInput = formatCoordinateInput(motion.lat),
                longitudeInput = formatCoordinateInput(motion.lng)
            )
        }
        startSpoofing(restartApps = false, fetchOnline = false)
        onStopped?.invoke()
        return
    }
    settingsRepository.isSpoofingActive = false
    motionController.onStopped()
    environmentUpdateJob?.cancel()
    // UI 复位同步执行（B18-X2）：此前在 stopSpoofing 完成后才把 stage 置回 IDLE，
    // 停止点击到复位之间存在主线程派发窗口，期间 :625 的启动守卫拦不住迟到的启动收尾。
    // 与 stayAtStopPoint 分支的同步复位同口径；stopSpoofing 与 realLocationHandoff 留在协程里
    _uiState.update {
        it.copy(
            isSpoofingActive = false,
            routePlanStage = RoutePlanStage.IDLE,
            routePoints = emptyList(),
            routeRunMode = RouteRunMode.LOOP
        )
    }
    viewModelScope.launch {
        locationRepository.stopSpoofing(context)
        realLocationHandoff.start()
        // 停止已完全落地：此后调用方写入的状态（如载入路线的 READY）不会被这里的收尾覆盖
        onStopped?.invoke()
    }
}

// 保存位置
internal fun MainViewModel.saveCurrentLocation(name: String) {
    val lng = _uiState.value.longitudeInput.toDoubleOrNull() ?: return
    val lat = _uiState.value.latitudeInput.toDoubleOrNull() ?: return
    val state = _uiState.value
    settingsRepository.addSavedLocation(
        SavedLocation(
            name,
            lat,
            lng,
            state.collectedWifiJson,
            state.collectedCellJson,
            // 此前漏了这一段，导致从定位页保存的收藏点丢失蓝牙指纹
            state.collectedBluetoothJson
        )
    )
    _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
}

/**
 * 收藏取名口径：地名优先，其次备注，都没有时用坐标占位（与卡片标题 LocalDataItem.primaryTitle
 * 同一优先级，否则收藏成功的 Toast 报的名字会和用户在列表上看到的标题对不上）。
 * 独立顶层函数：收藏匹配（toggleCollectedLocationFavorite 的 name+lat+lng 回退）与
 * "已收藏"角标判定（LocalEnvironmentDataDialog / ManageDataScreen）必须共用同一口径。
 */
internal fun resolveFavoriteName(placeName: String, remark: String, lat: Double, lng: Double): String =
    when {
        placeName.isNotBlank() -> placeName
        remark.isNotBlank() -> remark
        else -> String.format(Locale.US, "(%.5f, %.5f)", lat, lng)
    }

private fun MainViewModel.resolveFavoriteName(record: com.vincenthzr.locationspoofer.data.db.CompleteLocation): String =
    resolveFavoriteName(record.location.placeName, record.location.remark, record.location.lat, record.location.lng)

/**
 * 单条收藏是否对应这条采集点（B15-X2）：与 SettingsManager.isSameSavedLocation 完全同口径——
 * 有来源 id 按 sourceLocationId 关联；无来源 id 的老收藏按 name+lat+lng 三者同时相等回退。
 * 收藏删除匹配与"已收藏"角标判定共用本判定，保证角标亮的那条就是点击会删的那条。
 */
internal fun matchesFavoriteLocation(
    saved: com.vincenthzr.locationspoofer.data.model.SavedLocation,
    locationId: Long,
    placeName: String,
    remark: String,
    lat: Double,
    lng: Double
): Boolean =
    saved.sourceLocationId == locationId ||
        (saved.sourceLocationId == null &&
            saved.name == resolveFavoriteName(placeName, remark, lat, lng) &&
            saved.lat == lat && saved.lng == lng)

/**
 * "这条采集点是否已收藏"的判定：任一收藏命中 [matchesFavoriteLocation] 即已收藏。
 */
internal fun isLocationFavorited(
    locationId: Long,
    placeName: String,
    remark: String,
    lat: Double,
    lng: Double,
    savedLocations: List<com.vincenthzr.locationspoofer.data.model.SavedLocation>
): Boolean = savedLocations.any {
    matchesFavoriteLocation(it, locationId, placeName, remark, lat, lng)
}

/** 串行化收藏切换：避免短时间内两次点击的"判断是否已收藏"互相在对方写入落盘前读取，
 *  导致本该互相抵消的两次操作都走进同一个分支。 */

/**
 * 收藏/取消收藏一条采集记录。"本地采集数据源"弹窗和"管理采集数据"页共用同一个入口，
 * 避免两处各自维护一份几乎相同的逻辑而互相漂移。
 */
internal fun MainViewModel.toggleCollectedLocationFavorite(
    locationId: Long,
    onResult: (FavoriteToggleResult) -> Unit
) {
    viewModelScope.launch {
        favoriteToggleMutex.withLock {
            val record = withContext(Dispatchers.IO) {
                environmentDao.getCompleteLocationById(locationId)
            }
            if (record == null) {
                onResult(FavoriteToggleResult.Failed)
                return@withLock
            }

            val lat = record.location.lat
            val lng = record.location.lng
            // 删除匹配（B15-X2）：与"已收藏"角标判定（isLocationFavorited）、
            // SettingsManager.isSameSavedLocation 完全同口径——sourceLocationId 优先，
            // 无来源 id 的老收藏按 name+lat+lng 三者同时相等回退。不再保留坐标-only 子句
            // （此前收藏同坐标不同名的采集点会静默删掉用户手动收藏及其 wifi/cell/蓝牙快照），
            // 也不再有 name-only 子句（同名不同坐标的手动收藏会被误删）。
            val existing = settingsRepository.getSavedLocations().firstOrNull {
                matchesFavoriteLocation(it, locationId, record.location.placeName, record.location.remark, lat, lng)
            }

            if (existing != null) {
                settingsRepository.removeSavedLocation(existing)
                _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
                onResult(FavoriteToggleResult.Removed(existing.name))
            } else {
                val name = resolveFavoriteName(record)
                val (wifiJson, cellJson, btJson) = locationToJson(listOf(record), lat, lng)
                settingsRepository.addSavedLocation(
                    SavedLocation(name, lat, lng, wifiJson, cellJson, btJson, sourceLocationId = locationId)
                )
                _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
                onResult(FavoriteToggleResult.Added(name))
            }
        }
    }
}

/**
 * 编辑采集点坐标后，同步更新它对应的收藏记录坐标（按 sourceLocationId 关联），
 * 避免收藏因为坐标变了而找不到关联、变成孤儿数据。老版本收藏（没有 sourceLocationId）
 * 本来就是按坐标关联的独立快照，不受这次编辑影响，这里也不会去动它们。
 */

internal fun MainViewModel.syncFavoriteCoordinateIfExists(locationId: Long, newLat: Double, newLng: Double) {
    val existing = settingsRepository.getSavedLocations()
        .firstOrNull { it.sourceLocationId == locationId } ?: return
    if (existing.lat == newLat && existing.lng == newLng) return
    settingsRepository.removeSavedLocation(existing)
    settingsRepository.addSavedLocation(existing.copy(lat = newLat, lng = newLng))
    _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
}

internal fun MainViewModel.parseWifiCount(wifiJson: String?): Int {
    if (wifiJson.isNullOrBlank()) return 0
    return try {
        val obj = org.json.JSONObject(wifiJson)
        val nearbyCount = obj.optJSONArray("nearbyWifi")?.length() ?: 0
        val connectedCount = if (obj.optBoolean("isConnected", false) && !obj.isNull("connectedWifi")) 1 else 0
        nearbyCount + connectedCount
    } catch (e: Exception) {
        try {
            org.json.JSONArray(wifiJson).length()
        } catch (e2: Exception) {
            0
        }
    }
}

internal fun MainViewModel.loadSavedLocation(loc: SavedLocation) {
    val wifiCount = parseWifiCount(loc.wifiJson)
    // 收藏点自带完整环境快照，蓝牙指纹同样回填：此前只回填 wifi/cell，
    // 选了带蓝牙采集数据的收藏后蓝牙环境仍是上一个点位的残留
    val hasBluetooth = runCatching { org.json.JSONArray(loc.bluetoothJson).length() > 0 }.getOrDefault(false)
    _uiState.update {
        it.copy(
            latitudeInput = String.format(java.util.Locale.US, "%.6f", loc.lat),
            longitudeInput = String.format(java.util.Locale.US, "%.6f", loc.lng),
            collectedWifiJson = loc.wifiJson,
            collectedCellJson = loc.cellJson,
            collectedBluetoothJson = loc.bluetoothJson,
            // 按需重估：canMockBluetooth 跟随回填的蓝牙快照（引擎侧发送前还会按 DB 重估覆盖，
            // 这里只负责界面状态一致，避免开关开着但环境为空下发）
            canMockBluetooth = hasBluetooth,
            wifiApCount = wifiCount,
            wifiLoadStatus = if (wifiCount > 0) com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.DONE else com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE
        )
    }
}

internal fun MainViewModel.removeSavedLocation(location: SavedLocation) {
    settingsRepository.removeSavedLocation(location)
    _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
}

internal fun MainViewModel.addSavedRoute(name: String) {
    val points = _uiState.value.routePoints
    if (points.size >= 2) {
        // 保存前校验重名：同名自动加后缀 (2)、(3)…，不再静默并列两条同名路线
        val existing = settingsRepository.getSavedRoutes()
        var finalName = name
        var suffix = 2
        while (existing.any { it.name == finalName }) {
            finalName = "$name ($suffix)"
            suffix++
        }
        settingsRepository.addSavedRoute(
            com.vincenthzr.locationspoofer.data.model.SavedRoute(
                name = finalName,
                points = points
            )
        )
        _uiState.update { it.copy(savedRoutes = settingsRepository.getSavedRoutes()) }
    }
}

internal fun MainViewModel.removeSavedRoute(route: com.vincenthzr.locationspoofer.data.model.SavedRoute) {
    // 按唯一键删除：同名路线只删目标条目，不按 name 全删
    settingsRepository.removeSavedRoute(route)
    _uiState.update { it.copy(savedRoutes = settingsRepository.getSavedRoutes()) }
}

/**
 * 载入收藏路线。返回是否真正载入：少于 2 个点的路线拒绝载入并提示，返回 false；
 * 载入成功返回 true。挂起函数——路线/定点模拟运行中要先彻底停止（stopSpoofing 是挂起链路，
 * 停止的收尾写回在协程里异步进行），停止完全落地后才能写 READY，否则载入会被停止收尾覆盖。
 */
internal suspend fun MainViewModel.loadSavedRoute(route: com.vincenthzr.locationspoofer.data.model.SavedRoute): Boolean {
    // 少于 2 个点的路线跑不起来，先拒绝：不动正在运行的会话，只提示
    if (route.points.size < 2) {
        android.widget.Toast.makeText(
            context,
            context.getString(com.vincenthzr.locationspoofer.ui.R.string.route_need_more_points, route.name),
            android.widget.Toast.LENGTH_SHORT
        ).show()
        return false
    }
    // 超限路线抽稀到 MAX_ROUTE_POINTS 内再装载（历史库中的无界大路线不再原样撑爆 UI 与 desired_config）
    val pointsToLoad = if (route.points.size > MAX_ROUTE_POINTS) {
        val step = route.points.size.toDouble() / MAX_ROUTE_POINTS
        List(MAX_ROUTE_POINTS) { idx -> route.points[(idx * step).toInt().coerceIn(0, route.points.size - 1)] }
    } else route.points
    // 阶段守卫：路线/定点模拟运行中先彻底停止再加载，防止载入的路线覆盖运行中的会话。
    // 挂起等待停止的收尾写回（IDLE+清空）完成，之后下面写入的 READY+routePoints 才不会被覆盖
    if (_uiState.value.routePlanStage == com.vincenthzr.locationspoofer.data.model.RoutePlanStage.RUNNING ||
        _uiState.value.isSpoofingActive
    ) {
        suspendCancellableCoroutine { cont ->
            stopRoutePlanning(stayAtStopPoint = false, onStopped = {
                if (cont.isActive) cont.resume(Unit)
            })
        }
    }
    _uiState.update {
        it.copy(
            routePoints = pointsToLoad,
            routePlanStage = com.vincenthzr.locationspoofer.data.model.RoutePlanStage.READY,
            // 与 restartSelectingPoints 同口径：进入新路线时清掉上次采集路线的选中态，
            // 否则环境匹配仍按旧采集路线圈定，新载入路线沿途取不到正确环境数据
            selectedCollectionRouteId = null
        )
    }
    return true
}

// 搜索

// 内部工具

/**
 * 路线播放、摇杆（包括悬浮窗摇杆）移动时由进程级 MotionController 推进位置，
 * 这里把位置同步到界面，并按移动距离刷新周边环境数据；悬浮窗切换的速度档位也同步回界面。
 */
internal fun MainViewModel.observeMotionController() {
    viewModelScope.launch {
        motionController.state.collect { st ->
            if (!st.active) return@collect
            if (st.mode == MotionController.Mode.ROUTE || st.mode == MotionController.Mode.MANUAL) {
                updatePosition(st.lat, st.lng, st.bearing)
            }
            // 速度档位同步只认路线会话（ROUTE，或 MANUAL 且挂有路线——手动模式/暂停续走）：
            // 定点模拟（STATIC）与定点+摇杆（MANUAL 且无路线）的档位是控制器默认值，
            // 不回写界面，否则定点启动会把用户在路线页选的速度档悄悄拉回 WALKING
            val isRouteSession = st.mode == MotionController.Mode.ROUTE ||
                (st.mode == MotionController.Mode.MANUAL && st.hasRoute)
            if (isRouteSession) {
                val simMode = SimMode.entries.firstOrNull { it.name == st.preset.name }
                if (simMode != null && simMode != _uiState.value.routeSimMode) {
                    _uiState.update { it.copy(routeSimMode = simMode) }
                }
            }
        }
    }
}

/** 更新当前模拟位置到 UI 和 SpoofingState */
private fun MainViewModel.updatePosition(lat: Double, lng: Double, bearing: Float) {
    _uiState.update {
        it.copy(
            latitudeInput = formatCoordinateInput(lat),
            longitudeInput = formatCoordinateInput(lng),
            simBearing = bearing,
            showCoordinateError = false
        )
    }
    SpoofingState.latitude = lat
    SpoofingState.longitude = lng
    SpoofingState.simBearing = bearing

    // 检查是否需要查询数据库（例如：自上次查询以来移动了超过 20 米）
    val dLat = Math.toRadians(lat - lastDbQueryLat)
    val dLng = Math.toRadians(lng - lastDbQueryLng)
    val a = kotlin.math.sin(dLat / 2).let { it * it } + kotlin.math.cos(
        Math.toRadians(lastDbQueryLat)
    ) * kotlin.math.cos(Math.toRadians(lat)) * kotlin.math.sin(dLng / 2).let { it * it }
    val distance =
        2 * 6378137.0 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))

    val coveredRouteId = com.vincenthzr.locationspoofer.data.model.CollectionRouteMatcher.routeAt(
        collectionRoutes.value,
        com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng(lat, lng),
        _uiState.value.selectedCollectionRouteId
    )?.route?.id
    // 跨越路线边界立即切换环境；沿途仍按 20 米刷新附近样本。
    if (distance > 20.0 || coveredRouteId != lastEnvironmentRouteId) {
        lastEnvironmentRouteId = coveredRouteId
        lastDbQueryLat = lat
        lastDbQueryLng = lng

        environmentUpdateJob?.cancel()
        environmentUpdateJob = viewModelScope.launch {
            val records = environmentRecordsAt(lat, lng)
            val jsons = locationToJson(records, lat, lng)
            locationRepository.updateEnvironment(jsons.first, jsons.second, jsons.third)
        }
    }
}

