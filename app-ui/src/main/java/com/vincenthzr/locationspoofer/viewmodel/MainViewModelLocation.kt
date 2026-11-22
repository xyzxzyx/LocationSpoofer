package com.vincenthzr.locationspoofer.viewmodel

import android.content.Context
import java.util.Locale
import androidx.lifecycle.viewModelScope
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.vincenthzr.locationspoofer.ui.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

// MainViewModel 的当前位置获取、原生定位回退与模拟能力评估相关扩展函数

// 当前位置获取。
// updateInputs=false：只 invoke 回调、不写 _uiState 输入框——供采集地图页进入时静默获取真实位置
// 做镜头动画（若无条件写入 latitudeInput/longitudeInput，会静默覆盖用户手动输入/收藏点/采集点选定
// 的模拟目标坐标，还会清不掉 pinned 徽章造成不一致，并经 2 秒采样持久化到 lastMapPosition）。
// 高德/百度/原生回退三条路径均穿透此标志（仓库先例：fetchRealLocationSilent 的静默语义）。
// 注意参数顺序：forceCallback 必须保持最后一个，既有调用点（LocationTab/RouteTab）依赖 trailing lambda 语法
internal fun MainViewModel.fetchCurrentLocation(
    ctx: Context,
    updateInputs: Boolean = true,
    forceCallback: ((Double, Double) -> Unit)? = null
) {
    viewModelScope.launch(Dispatchers.Main) {
        // 没填高德 Key 时高德定位必然鉴权失败：有百度 Key 先用百度网络定位（室内也快），再不行用系统定位
        if (settingsRepository.getAmapApiKey().isBlank()) {
            val baidu = realLocationHandoff.fetchBaiduLocationGcj()
            if (baidu != null) {
                applyRealLocationGcj(baidu.first, baidu.second, forceCallback, updateInputs)
            } else {
                fallbackToNativeLocation(ctx, forceCallback, true, updateInputs)
            }
            return@launch
        }
        // 单次定位用挂起式实现（比照下方 fetchRealLocationSilent）：15 秒超时兜底、协程取消时释放 client，
        // 防止高德 SDK 永不回调导致"当前定位"入口静默无响应且 client 泄漏（viewModelScope 取消救不了普通 SDK 回调）
        val amapResult = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<Pair<Double, Double>?> { cont ->
                val client = try {
                    AMapLocationClient(ctx.applicationContext)
                } catch (e: Exception) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                fun closeClient() {
                    runCatching { client.stopLocation(); client.onDestroy() }
                }
                cont.invokeOnCancellation { closeClient() }
                client.setLocationOption(AMapLocationClientOption().apply {
                    locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
                    isOnceLocation = true
                    isNeedAddress = false // 禁用逆地理编码，防止因未开通Web服务导致 SERVICE_NOT_EXIST 鉴权错误
                })
                client.setLocationListener { loc ->
                    closeClient()
                    if (cont.isActive) {
                        // 坐标写入统一委托 applyRealLocationGcj（含 isSpoofingActive 守卫与能力重评估）；
                        // errorCode != 0（如 SERVICE_NOT_EXIST 鉴权失败）返回 null，统一走原生回退
                        cont.resume(if (loc != null && loc.errorCode == 0) loc.latitude to loc.longitude else null)
                    }
                }
                if (cont.isActive) client.startLocation() else closeClient()
            }
        }
        if (amapResult != null) {
            // 高德 SDK 返回的已是 GCJ-02 坐标，无需转换
            applyRealLocationGcj(amapResult.first, amapResult.second, forceCallback, updateInputs)
        } else {
            // 超时、协程取消或定位报错都回退到原生定位
            fallbackToNativeLocation(ctx, forceCallback, true, updateInputs)
        }
    }
}

@android.annotation.SuppressLint("MissingPermission")

private fun MainViewModel.fallbackToNativeLocation(
    ctx: Context,
    forceCallback: ((Double, Double) -> Unit)?,
    convertToGcj: Boolean,
    updateInputs: Boolean = true
) {
    try {
        val locationManager =
            ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        val provider =
            if (locationManager.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)) {
                android.location.LocationManager.NETWORK_PROVIDER
            } else {
                android.location.LocationManager.GPS_PROVIDER
            }

        val lastLoc = locationManager.getLastKnownLocation(provider)
        if (lastLoc != null) {
            applyNativeLocation(ctx, lastLoc, forceCallback, convertToGcj, updateInputs)
        } else if (forceCallback != null) {
            android.widget.Toast.makeText(
                ctx,
                ctx.getString(com.vincenthzr.locationspoofer.ui.R.string.waiting_gps_signal),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }

        androidx.core.location.LocationManagerCompat.getCurrentLocation(
            locationManager,
            provider,
            android.os.CancellationSignal(),
            androidx.core.content.ContextCompat.getMainExecutor(ctx)
        ) { location ->
            if (location == null) {
                // 系统定位超时（约 30 秒）也要告诉用户，否则手动点"当前定位"后什么反应都没有
                if (forceCallback != null && lastLoc == null) {
                    android.widget.Toast.makeText(
                        ctx,
                        ctx.getString(com.vincenthzr.locationspoofer.ui.R.string.native_location_failed),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                return@getCurrentLocation
            }
            if (forceCallback != null) {
                android.widget.Toast.makeText(
                    ctx,
                    ctx.getString(com.vincenthzr.locationspoofer.ui.R.string.native_location_success),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            applyNativeLocation(ctx, location, forceCallback, convertToGcj, updateInputs)
        }
    } catch (e: SecurityException) {
        if (forceCallback != null) {
            android.widget.Toast.makeText(
                ctx,
                ctx.getString(com.vincenthzr.locationspoofer.ui.R.string.location_permission_denied),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

private fun MainViewModel.applyNativeLocation(
    ctx: Context,
    location: android.location.Location,
    forceCallback: ((Double, Double) -> Unit)?,
    convertToGcj: Boolean,
    updateInputs: Boolean = true
) {
    var finalLat = location.latitude
    var finalLng = location.longitude

    if (convertToGcj) {
        // 用项目自带的坐标转换，不依赖高德 SDK
        val gcj = com.vincenthzr.locationspoofer.utils.CoordinateUtils.wgs84ToGcj02(location.latitude, location.longitude)
        finalLat = gcj.lat
        finalLng = gcj.lng
    }
    applyRealLocationGcj(finalLat, finalLng, forceCallback, updateInputs)
}

/** 把拿到的真实位置填进坐标框（框是空的，或者是用户点了"当前定位"时），并回调给调用方移动地图 */
private fun MainViewModel.applyRealLocationGcj(
    lat: Double,
    lng: Double,
    forceCallback: ((Double, Double) -> Unit)?,
    updateInputs: Boolean = true
) {
    // 模拟进行中不覆写输入框（避免真实位置静默替换模拟目标、再经 2 秒采样落盘 lastMapPosition），
    // 只 invoke 回调让"当前定位"做镜头动画
    if (_uiState.value.isSpoofingActive) {
        forceCallback?.invoke(lat, lng)
        return
    }
    if (!updateInputs) {
        // 静默定位（采集地图页进入时）：不写 _uiState，只回调给调用方移动相机，不触发能力重评估
        forceCallback?.invoke(lat, lng)
        return
    }
    if (_uiState.value.longitudeInput.isEmpty() || _uiState.value.latitudeInput.isEmpty() || forceCallback != null) {
        _uiState.update {
            it.copy(
                latitudeInput = formatCoordinateInput(lat),
                longitudeInput = formatCoordinateInput(lng),
                showCoordinateError = false
            )
        }
        forceCallback?.invoke(lat, lng)
        // 与 updateLatitude/updateLongitude 同口径：写入新坐标后重评估模拟能力，
        // 使 canMockWifi/canMockCell/canMockBluetooth 与 collected*Json 跟上
        evaluateMockCapabilities()
    }
}

internal suspend fun MainViewModel.fetchRealLocationSilent(ctx: Context): Pair<Double, Double>? {
    // 没填高德 Key 时高德定位必然鉴权失败，室内系统定位又常常拿不到，采集就一直记不下点位：
    // 先用百度定位（采集时没在模拟，GPS 是真的，可以一起用），再退回系统定位
    if (settingsRepository.getAmapApiKey().isBlank()) {
        return realLocationHandoff.fetchBaiduLocationGcj(withGps = true) ?: fallbackToNativeLocationSilent(ctx, true)
    }
    val amapResult = withTimeoutOrNull(15_000) {
        suspendCancellableCoroutine<Pair<Double, Double>?> { cont ->
            val client = try {
                AMapLocationClient(ctx.applicationContext)
            } catch (error: Exception) {
                cont.resume(null)
                return@suspendCancellableCoroutine
            }
            fun closeClient() {
                runCatching { client.stopLocation(); client.onDestroy() }
            }
            cont.invokeOnCancellation { closeClient() }
            client.setLocationOption(AMapLocationClientOption().apply {
                locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
                isOnceLocation = true
                isNeedAddress = false
            })
            client.setLocationListener { location ->
                closeClient()
                if (cont.isActive) {
                    cont.resume(if (location != null && location.errorCode == 0) {
                        location.latitude to location.longitude
                    } else null)
                }
            }
            if (cont.isActive) client.startLocation() else closeClient()
        }
    }
    return amapResult ?: fallbackToNativeLocationSilent(ctx, true)
}

@android.annotation.SuppressLint("MissingPermission")
private suspend fun MainViewModel.fallbackToNativeLocationSilent(
    ctx: Context,
    convertToGcj: Boolean
): Pair<Double, Double>? = withTimeoutOrNull(5_000) {
    suspendCancellableCoroutine { cont ->
        val locationManager = ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        val cancellation = android.os.CancellationSignal()
        cont.invokeOnCancellation { cancellation.cancel() }
        try {
            val provider = when {
                locationManager.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) -> android.location.LocationManager.NETWORK_PROVIDER
                locationManager.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) -> android.location.LocationManager.GPS_PROVIDER
                else -> {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
            }
            val lastLocation = locationManager.getLastKnownLocation(provider)
            if (lastLocation != null) {
                cont.resume(getNativeConverted(ctx, lastLocation, convertToGcj))
                return@suspendCancellableCoroutine
            }
            androidx.core.location.LocationManagerCompat.getCurrentLocation(
                locationManager,
                provider,
                cancellation,
                androidx.core.content.ContextCompat.getMainExecutor(ctx)
            ) { location ->
                if (cont.isActive) cont.resume(location?.let { getNativeConverted(ctx, it, convertToGcj) })
            }
        } catch (error: Exception) {
            cancellation.cancel()
            if (cont.isActive) cont.resume(null)
        }
    }
}

private fun MainViewModel.getNativeConverted(
    ctx: Context,
    location: android.location.Location,
    convertToGcj: Boolean
): Pair<Double, Double> {
    var finalLat = location.latitude
    var finalLng = location.longitude
    if (convertToGcj) {
        // 用项目自带的坐标转换，不依赖高德 SDK
        val gcj = com.vincenthzr.locationspoofer.utils.CoordinateUtils.wgs84ToGcj02(location.latitude, location.longitude)
        finalLat = gcj.lat
        finalLng = gcj.lng
    }
    return Pair(finalLat, finalLng)
}

// 坐标输入
internal fun MainViewModel.updateLongitude(value: String) {
    if (isValidCoord(value, isLatitude = false)) {
        _uiState.update { it.copy(longitudeInput = value, showCoordinateError = false) }
        evaluateMockCapabilities()
    } else {
        // 非法输入（空串、"-"、非有限数、越界）不写入输入框，置错误状态供 UI 展示
        _uiState.update { it.copy(showCoordinateError = true) }
    }
}

internal fun MainViewModel.updateLatitude(value: String) {
    if (isValidCoord(value, isLatitude = true)) {
        _uiState.update { it.copy(latitudeInput = value, showCoordinateError = false) }
        evaluateMockCapabilities()
    } else {
        _uiState.update { it.copy(showCoordinateError = true) }
    }
}

/** 与 startSpoofing 同口径的校验：可解析为有限 double 且按字段落在 lat∈[-90,90] / lng∈[-180,180]，空串与"-"不再放行 */
private fun MainViewModel.isValidCoord(value: String, isLatitude: Boolean): Boolean {
    val v = value.toDoubleOrNull() ?: return false
    if (!v.isFinite()) return false
    return if (isLatitude) v in -90.0..90.0 else v in -180.0..180.0
}

internal fun MainViewModel.evaluateMockCapabilities(skipPinDistanceCheck: Boolean = false) {
    mockCapabilitiesJob?.cancel()
    val state = _uiState.value
    val lat = state.latitudeInput.toDoubleOrNull()
    val lng = state.longitudeInput.toDoubleOrNull()

    if (lat == null || lng == null) {
        _uiState.update {
            it.copy(
                canMockWifi = false,
                canMockCell = false,
                canMockBluetooth = false,
                collectedWifiJson = "[]",
                collectedCellJson = "[]",
                collectedBluetoothJson = "[]",
                wifiApCount = 0,
                wifiLoadStatus = com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE
            )
        }
        return
    }

    mockCapabilitiesJob = viewModelScope.launch {
        evaluateMockCapabilitiesSuspend(lat, lng, skipPinDistanceCheck)
    }
}

internal fun MainViewModel.selectCollectedLocation(locationId: Long) {
    viewModelScope.launch {
        val record = withContext(Dispatchers.IO) {
            environmentDao.getCompleteLocationById(locationId)
        }
        if (record != null) {
            pinnedLocationRecordId = locationId
            val name = when {
                record.location.remark.isNotBlank() -> record.location.remark
                record.location.placeName.isNotBlank() -> record.location.placeName
                else -> String.format(Locale.US, "(%.5f, %.5f)", record.location.lat, record.location.lng)
            }
            _uiState.update {
                it.copy(
                    latitudeInput = record.location.lat.toString(),
                    longitudeInput = record.location.lng.toString(),
                    selectedCollectionRouteId = null,
                    pinnedCollectedLocationId = locationId,
                    pinnedLocationName = name
                )
            }
            evaluateMockCapabilitiesSuspend(record.location.lat, record.location.lng)
        }
    }
}

/**
 * 编辑保存后直接用弹窗提交的新值更新选中态：不回读 DB（写入是异步的，
 * 立即回读会拿到旧坐标，界面出现"保存后跳回旧值"）。
 */
internal fun MainViewModel.selectCollectedLocationValues(
    locationId: Long,
    lat: Double,
    lng: Double,
    placeName: String,
    remark: String
) {
    pinnedLocationRecordId = locationId
    val name = when {
        remark.isNotBlank() -> remark
        placeName.isNotBlank() -> placeName
        else -> String.format(Locale.US, "(%.5f, %.5f)", lat, lng)
    }
    _uiState.update {
        it.copy(
            latitudeInput = lat.toString(),
            longitudeInput = lng.toString(),
            selectedCollectionRouteId = null,
            pinnedCollectedLocationId = locationId,
            pinnedLocationName = name
        )
    }
    // 被钉记录按定义就位于刚提交的坐标（距离恒为 0），锁定校验若在此回读 DB 会与
    // updateManageDataMetadata 的异步写入竞态（读先于写时拿到旧坐标，>50m 误判自动解锁）；
    // 故跳过对刚写入行的 50m 回读校验，能力 JSON 由既有 environmentLocations flow 自愈
    evaluateMockCapabilities(skipPinDistanceCheck = true)
}

internal fun MainViewModel.clearPinnedCollectedLocation() {
    pinnedLocationRecordId = null
    _uiState.update {
        it.copy(
            pinnedCollectedLocationId = null,
            pinnedLocationName = null
        )
    }
    evaluateMockCapabilities()
}

/** 删除采集记录时按来源 id 同步移除对应收藏，避免留下指向不存在记录的孤儿收藏 */
internal fun MainViewModel.removeFavoriteBySourceLocationId(locationId: Long) {
    viewModelScope.launch(Dispatchers.IO) {
        val removed = settingsRepository.getSavedLocations().filter { it.sourceLocationId == locationId }
        removed.forEach { settingsRepository.removeSavedLocation(it) }
        if (removed.isNotEmpty()) {
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
            }
        }
    }
}

/** 镜头回中请求被 UI 消费后清空，防止界面重建时重复触发动画 */
internal fun MainViewModel.clearMapRecenterRequest() {
    _uiState.update { it.copy(mapRecenterRequest = null) }
}

private fun MainViewModel.calculateDistanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val dLat = Math.toRadians(lat2 - lat1)
    val dLng = Math.toRadians(lng2 - lng1)
    val a = kotlin.math.sin(dLat / 2).let { it * it } +
            kotlin.math.cos(Math.toRadians(lat1)) *
            kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLng / 2).let { it * it }
    return 2 * 6378137.0 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))
}

internal suspend fun MainViewModel.evaluateMockCapabilitiesSuspend(
    lat: Double,
    lng: Double,
    skipPinDistanceCheck: Boolean = false
) {
    val currentPinnedId = pinnedLocationRecordId
    var pinnedRecord: com.vincenthzr.locationspoofer.data.db.CompleteLocation? = null

    // skipPinDistanceCheck：弹窗编辑保存场景，被钉记录按定义就位于刚提交的坐标（距离恒为 0）。
    // 此路径不回读刚写入的行（updateManageDataMetadata 是异步写入，读先于写会拿到旧坐标，
    // >50m 误判自动解锁且无人恢复），能力 JSON 由既有 environmentLocations flow 重新发送自愈。
    if (currentPinnedId != null && !skipPinDistanceCheck) {
        val pinned = withContext(Dispatchers.IO) {
            environmentDao.getCompleteLocationById(currentPinnedId)
        }
        if (pinned != null) {
            val distToPinned = calculateDistanceMeters(lat, lng, pinned.location.lat, pinned.location.lng)
            if (distToPinned <= 50.0) {
                pinnedRecord = pinned
            } else {
                // 超出 50 米有效范围，自动解除锁定
                pinnedLocationRecordId = null
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            pinnedCollectedLocationId = null,
                            pinnedLocationName = null
                        )
                    }
                }
            }
        } else {
            pinnedLocationRecordId = null
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        pinnedCollectedLocationId = null,
                        pinnedLocationName = null
                    )
                }
            }
        }
    }

    val validRecords = environmentRecordsAt(lat, lng).toMutableList()

    // 若用户当前明确锁定了某个 50m 内的采集点，则将其置于首位最高优先级
    if (pinnedRecord != null) {
        validRecords.removeAll { it.location.id == pinnedRecord.location.id }
        validRecords.add(0, pinnedRecord)
    }

    withContext(Dispatchers.Main) {
        val current = _uiState.value
        if (current.latitudeInput.toDoubleOrNull() != lat || current.longitudeInput.toDoubleOrNull() != lng) {
            return@withContext
        }
        if (validRecords.isEmpty()) {
            _uiState.update {
                it.copy(
                    canMockWifi = false,
                    canMockCell = false,
                    canMockBluetooth = false,
                    collectedWifiJson = "[]",
                    collectedCellJson = "[]",
                    collectedBluetoothJson = "[]",
                    wifiApCount = 0,
                    wifiLoadStatus = com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE
                )
            }
        } else {
            val (wifiJson, cellJson, btJson) = locationToJson(validRecords, lat, lng)
            val hasW = try {
                val obj = org.json.JSONObject(wifiJson)
                val nearby = obj.optJSONArray("nearbyWifi")
                val connected = obj.opt("connectedWifi")
                (nearby != null && nearby.length() > 0) || (connected != null && !obj.isNull("connectedWifi"))
            } catch (e: Exception) {
                false
            }
            val hasC = try {
                val arr = org.json.JSONArray(cellJson)
                arr.length() > 0
            } catch (e: Exception) {
                false
            }
            val hasB = try {
                val arr = org.json.JSONArray(btJson)
                arr.length() > 0
            } catch (e: Exception) {
                false
            }

            val wifiCount = parseWifiCount(wifiJson)

            _uiState.update {
                it.copy(
                    canMockWifi = hasW,
                    canMockCell = hasC,
                    canMockBluetooth = hasB,
                    collectedWifiJson = wifiJson,
                    collectedCellJson = cellJson,
                    collectedBluetoothJson = btJson,
                    wifiApCount = wifiCount,
                    wifiLoadStatus = if (hasW) com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.DONE else com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE
                )
            }
        }
    }
}

internal suspend fun MainViewModel.hasLocalWifiWithin50m(lat: Double, lng: Double): Boolean =
    environmentRecordsAt(lat, lng).any { it.wifis.isNotEmpty() || it.connectedWifi != null }

internal suspend fun MainViewModel.hasLocalCellsWithin50m(lat: Double, lng: Double): Boolean =
    environmentRecordsAt(lat, lng).any { it.cells.isNotEmpty() }

private const val WIGLE_NAME = "WiGLE"
private const val OPENCELLID_NAME = "OpenCellID"

/**
 * 联网查询（WiGLE / OpenCellID）的结果提示：查到几条、附近没有、Token 无效还是网络问题。
 * 以前失败时什么都不说，用户无从知道配置的 Token 有没有用。
 */
private suspend fun MainViewModel.showOnlineLookupResult(
    source: String,
    lookup: com.vincenthzr.locationspoofer.utils.OnlineLookup,
    foundMessage: Int
) {
    val message = when (lookup) {
        is com.vincenthzr.locationspoofer.utils.OnlineLookup.Found -> context.getString(foundMessage, source, lookup.count)
        com.vincenthzr.locationspoofer.utils.OnlineLookup.NoData -> context.getString(R.string.online_no_data, source)
        com.vincenthzr.locationspoofer.utils.OnlineLookup.Unauthorized -> context.getString(R.string.online_unauthorized, source)
        is com.vincenthzr.locationspoofer.utils.OnlineLookup.Failed -> when (lookup.reason) {
            com.vincenthzr.locationspoofer.utils.OnlineLookup.FailReason.RATE_LIMITED -> context.getString(R.string.online_rate_limited, source)
            com.vincenthzr.locationspoofer.utils.OnlineLookup.FailReason.SERVER_ERROR -> context.getString(R.string.online_server_error, source, lookup.httpCode)
            com.vincenthzr.locationspoofer.utils.OnlineLookup.FailReason.NETWORK -> context.getString(R.string.online_network_error, source)
        }
    }
    withContext(Dispatchers.Main) {
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
    }
}

/** 联网检测两个环境数据源 Token，[onResult] 在主线程收到可直接展示的结果文字 */
internal fun MainViewModel.checkEnvTokens(wigleToken: String, opencellidToken: String, onResult: (String) -> Unit) {
    viewModelScope.launch {
        fun describe(check: com.vincenthzr.locationspoofer.utils.TokenCheck?, badFormat: Int): String = context.getString(
            when (check) {
                null -> R.string.token_status_empty
                com.vincenthzr.locationspoofer.utils.TokenCheck.VALID -> R.string.token_status_valid
                com.vincenthzr.locationspoofer.utils.TokenCheck.INVALID -> R.string.token_status_invalid
                com.vincenthzr.locationspoofer.utils.TokenCheck.BAD_FORMAT -> badFormat
                // B28-F2：限流/服务器出错与"连不上服务器"分开提示（服务器可达但无法判断）
                com.vincenthzr.locationspoofer.utils.TokenCheck.RATE_LIMITED -> R.string.token_status_rate_limited
                com.vincenthzr.locationspoofer.utils.TokenCheck.SERVER_ERROR -> R.string.token_status_server_error
                com.vincenthzr.locationspoofer.utils.TokenCheck.NETWORK_ERROR -> R.string.token_status_network
            }
        )
        val wigle = wigleToken.takeIf { it.isNotBlank() }?.let { wifiRepository.validateToken(it) }
        val opencellid = opencellidToken.takeIf { it.isNotBlank() }?.let { opencellidClient.validateToken(it) }
        onResult(
            context.getString(
                R.string.token_check_result,
                describe(wigle, R.string.token_status_wigle_format),
                describe(opencellid, R.string.token_status_invalid)
            )
        )
    }
}

/**
 * WiGLE / OpenCellID 在线导入后的来源标注回写（共用）。
 * 用 saveEnvironmentData 返回的记录 id 直接定位目标（替换/复用/新建三条路径都已正确返回），
 * 只写 placeName/remark（updateBasicInfo，B17-X1）：
 * - 不走 updateMetadata——那条 UPDATE 会连坐重写 lat/lng 与 selected* 三列，复用点位上
 *   用户已选定的设备会被入参静默覆盖（目标记录按 id 精确命中，lat/lng 入参本就冗余）；
 * - placeName/remark 仅在原值为空白时才写导入标注，避免覆写用户内容。
 */
private suspend fun MainViewModel.markImportedLocation(locId: Long, lat: Double, lng: Double, importLabel: String) {
    val record = environmentDao.getCompleteLocationById(locId) ?: return
    val placeName = if (record.location.placeName.isBlank()) importLabel else record.location.placeName
    val remark = if (record.location.remark.isBlank()) {
        context.getString(R.string.lat_lng_format_prefix) +
            " (${String.format("%.6f", lat)}, ${String.format("%.6f", lng)})"
    } else {
        record.location.remark
    }
    environmentDao.updateBasicInfo(locId, placeName, remark)
}

internal suspend fun MainViewModel.fetchWifiFromWigleSync(lat: Double, lng: Double) {
    // 免 Root 模式模拟不了 Wi-Fi，不必消耗查询次数
    if (locationRepository.isMockMode()) return
    val settingsToken = settingsRepository.getWigleApiToken()
    if (settingsToken.isBlank()) {
        withContext(Dispatchers.Main) {
            _uiState.update {
                it.copy(
                    wifiLoadStatus = com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE,
                    wifiApCount = 0,
                    canMockWifi = false
                )
            }
        }
        return
    }

    withContext(Dispatchers.Main) {
        _uiState.update { it.copy(wifiLoadStatus = com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.LOADING) }
    }
    // 将坐标转换对齐至 WGS-84 标准以用于 WiGLE API
    val wgs84 = com.vincenthzr.locationspoofer.utils.CoordinateUtils.gcj02ToWgs84(lat, lng)
    val wgsLat = wgs84.lat
    val wgsLng = wgs84.lng

    try {
        val lookup = wifiRepository.fetchWifiData(wgsLat, wgsLng, settingsToken)
        showOnlineLookupResult(WIGLE_NAME, lookup, R.string.online_wifi_found)
        val nearbyArr = org.json.JSONArray((lookup as? com.vincenthzr.locationspoofer.utils.OnlineLookup.Found)?.json ?: "[]")
        if (nearbyArr.length() > 0) {
            val wifiObj = org.json.JSONObject()
            wifiObj.put("isConnected", true)

            val firstAp = nearbyArr.getJSONObject(0)
            val firstBssid = firstAp.optString("bssid")
            val firstSsid = firstAp.optString("ssid")

            val connObj = org.json.JSONObject().apply {
                put("bssid", firstBssid)
                put("ssid", firstSsid)
                put(
                    "vendor",
                    com.vincenthzr.locationspoofer.utils.MacVendorHelper.getVendor(firstBssid)
                )
                put("level", -45)
                put("frequency", 2412)
                put("channel", 1)
                put("capabilities", "[WPA2-PSK-CCMP][ESS]")
                put("macAddress", "02:00:00:00:00:00")
                put("linkSpeed", 150)
                put("networkId", 1)
                put("wifiStandard", 4)
            }
            wifiObj.put("connectedWifi", connObj)

            val formattedNearby = org.json.JSONArray()
            for (i in 0 until nearbyArr.length()) {
                val ap = nearbyArr.getJSONObject(i)
                val bssid = ap.optString("bssid")
                val ssid = ap.optString("ssid")
                val level = -50 - (i * 2)
                val freq = if (i % 2 == 0) 2412 else 5180

                val itemObj = org.json.JSONObject().apply {
                    put("bssid", bssid)
                    put("ssid", ssid)
                    put(
                        "vendor",
                        com.vincenthzr.locationspoofer.utils.MacVendorHelper.getVendor(bssid)
                    )
                    put("level", level)
                    put("capabilities", "[WPA2-PSK-CCMP][ESS]")
                    put("frequency", freq)
                    put(
                        "channel",
                        com.vincenthzr.locationspoofer.utils.MacVendorHelper.frequencyToChannel(
                            freq
                        )
                    )
                }
                formattedNearby.put(itemObj)
            }
            wifiObj.put("nearbyWifi", formattedNearby)

            val formattedWifiJson = wifiObj.toString()

            withContext(Dispatchers.IO) {
                // 用 saveEnvironmentData 返回的记录 id 定位目标，避免全表精确反查误命中同坐标的其他记录
                val locId = saveEnvironmentData(lat, lng, formattedWifiJson, "[]", "[]")
                markImportedLocation(locId, lat, lng, context.getString(R.string.wigle_import))
            }

            withContext(Dispatchers.Main) {
                evaluateMockCapabilities()
                // 刷新记录统计总数
                viewModelScope.launch(Dispatchers.IO) {
                    val count = environmentDao.getRecordCount()
                    _uiState.update { it.copy(environmentRecordCount = count) }
                }
            }
        } else {
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        wifiLoadStatus = com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE,
                        wifiApCount = 0,
                        canMockWifi = false
                    )
                }
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
        withContext(Dispatchers.Main) {
            _uiState.update {
                it.copy(
                    wifiLoadStatus = com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE,
                    wifiApCount = 0,
                    canMockWifi = false
                )
            }
        }
    }
}

internal suspend fun MainViewModel.fetchCellFromOpenCellIdSync(lat: Double, lng: Double) {
    // 免 Root 模式模拟不了基站，不必消耗查询次数
    if (locationRepository.isMockMode()) return
    val tokenToUse = settingsRepository.getOpencellidApiToken()
    if (tokenToUse.isBlank()) {
        return
    }
    val wgs84 = com.vincenthzr.locationspoofer.utils.CoordinateUtils.gcj02ToWgs84(lat, lng)
    val wgsLat = wgs84.lat
    val wgsLng = wgs84.lng

    try {
        val lookup = opencellidClient.fetchCellData(wgsLat, wgsLng, tokenToUse)
        showOnlineLookupResult(OPENCELLID_NAME, lookup, R.string.online_cell_found)
        val cellsArray = org.json.JSONArray((lookup as? com.vincenthzr.locationspoofer.utils.OnlineLookup.Found)?.json ?: "[]")
        if (cellsArray.length() > 0) {
            val formattedCells = normalizeCellArrayForStorage(cellsArray)
            if (formattedCells.length() == 0) {
                return
            }

            withContext(Dispatchers.IO) {
                // 用 saveEnvironmentData 返回的记录 id 定位目标，避免全表精确反查误命中同坐标的其他记录
                val locId = saveEnvironmentData(lat, lng, "{}", formattedCells.toString(), "[]")
                markImportedLocation(locId, lat, lng, context.getString(R.string.opencellid_import))
            }

            withContext(Dispatchers.Main) {
                evaluateMockCapabilities()
                // 刷新记录统计总数
                viewModelScope.launch(Dispatchers.IO) {
                    val count = environmentDao.getRecordCount()
                    _uiState.update { it.copy(environmentRecordCount = count) }
                }
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
}
