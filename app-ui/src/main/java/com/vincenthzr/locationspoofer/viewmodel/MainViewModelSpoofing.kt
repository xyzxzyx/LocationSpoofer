package com.vincenthzr.locationspoofer.viewmodel

import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.data.db.MAX_ROUTE_POINTS
import com.vincenthzr.locationspoofer.data.db.cappedRoutePointsJson
import com.vincenthzr.locationspoofer.data.model.RoutePlanStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// MainViewModel 的模拟开关、摇杆移动与持续扫描相关扩展函数

/**
 * 定点模拟。路线停下后原地接着模拟时两个参数都传 false：[restartApps] 忽略"开始模拟时重启目标应用"，
 * 不打断正在用的 App；[fetchOnline] 不等 WiGLE / OpenCellID 联网查询，尽快把定点配置写下去，
 * 否则查询期间系统里仍是路线配置，位置会继续沿路线走一段再跳回停下的地方。
 */
internal fun MainViewModel.startSpoofing(restartApps: Boolean = true, fetchOnline: Boolean = true) {
    val state = _uiState.value

    if (state.isContinuousScanning || state.isStoppingCollection) {
        android.widget.Toast.makeText(
            context,
            context.getString(com.vincenthzr.locationspoofer.ui.R.string.disable_continuous_scan_first),
            android.widget.Toast.LENGTH_SHORT
        ).show()
        return
    }

    val lng = state.longitudeInput.toDoubleOrNull()
    val lat = state.latitudeInput.toDoubleOrNull()
    if (lng == null || lat == null || lng !in -180.0..180.0 || lat !in -90.0..90.0) {
        _uiState.update { it.copy(showCoordinateError = true) }
        return
    }

    if (!ensureMockModeReady()) return

    realLocationHandoff.cancel()
    settingsRepository.isSpoofingActive = true
    settingsRepository.setLastSpoofedPosition(lat, lng)

    // 存为可取消成员：stopSpoofing 先 cancel，避免停止后协程仍在写配置/复位状态
    startSpoofingJob?.cancel()
    startSpoofingJob = viewModelScope.launch {
        _uiState.update { it.copy(isSavingConfig = true) }
        if (fetchOnline && state.mockWifi && !hasLocalWifiWithin50m(lat, lng)) {
            fetchWifiFromWigleSync(lat, lng)
        }
        if (fetchOnline && state.mockCell && !hasLocalCellsWithin50m(lat, lng)) {
            fetchCellFromOpenCellIdSync(lat, lng)
        }

        evaluateMockCapabilitiesSuspend(lat, lng)

        // launch 体内写配置前复查：期间用户已 stopSpoofing（isSpoofingActive 置 false）就放弃本次启动，
        // 不再覆盖停止方写入的 desired_config
        if (!settingsRepository.isSpoofingActive) {
            _uiState.update { it.copy(isSavingConfig = false) }
            return@launch
        }

        val updatedState = _uiState.value
        val now = System.currentTimeMillis()
        locationRepository.startSpoofing(
            context, lat, lng,
            "STILL", 0f, now,
            emptyList(), false,
            updatedState.appCoordinateSystems,
            updatedState.collectedWifiJson,
            updatedState.collectedCellJson,
            updatedState.collectedBluetoothJson,
            updatedState.mockWifi && updatedState.canMockWifi,
            // 定点启动同样要求有本地基站数据才能 mock_cell：无数据时打开只会让目标 App 收到空环境
            updatedState.mockCell && updatedState.canMockCell,
            updatedState.mockBluetooth && updatedState.canMockBluetooth,
            updatedState.enableJitter
        )
        motionController.onStaticStarted(lat, lng)

        // 稍作等待，确保 root shell 完全同步到磁盘
        kotlinx.coroutines.delay(200)

        // 重启目标应用是为了让它们重新加载 Hook，免 Root 模式没有 Hook
        if (restartApps && updatedState.restartAppsOnSpoof && !locationRepository.isMockMode()) {
            restartHookedAppsSilently()
        }

        _uiState.update {
            it.copy(isSpoofingActive = true, isSavingConfig = false)
        }
    }
}

/**
 * 强制重启已勾选作用域的目标 App，让它们加载当前模块并订阅框架配置。
 * 由"开始模拟"弹窗里的开关驱动，用户已经通过默认打开的开关预先同意，这里不再二次确认。
 */

private suspend fun MainViewModel.restartHookedAppsSilently() {
    val targetPackages = mutableSetOf<String>()
    // 1. LSPosed 传统作用域勾选的应用
    targetPackages.addAll(lsposedManager.getHookedApps(context).map { it.packageName })
    // 2. 系统级 Hook 目标应用包名列表
    targetPackages.addAll(settingsRepository.getSystemHookPackages())

    // 严格排除系统核心组件、电话服务、SystemUI 与自身，避免误杀核心服务或导致自身退出
    val exempt = setOf(
        context.packageName,
        "android",
        "system",
        "system_server",
        "com.android.systemui",
        "com.android.phone",
        "com.android.bluetooth",
        "com.android.server.telecom",
        "com.xiaomi.metoknlp",
        "com.google.android.gms"
    )
    val toKill = targetPackages.filter { it.isNotBlank() && !exempt.contains(it) }
    if (toKill.isNotEmpty()) {
        locationRepository.checkRootAccess() // 确认 Root 授权，以便强制停止目标应用
        locationRepository.forceStopApps(toKill)
    }
}

/**
 * 停止模拟。[fullStop] 为 true 时（通知栏的"停止模拟"）不管"路线停止后留在原地"开没开，都彻底停止并回到真实位置。
 */
internal fun MainViewModel.stopSpoofing(fullStop: Boolean = false) {
    // 路线模拟进行中时（比如在定位页点了停止），按停止路线处理，连路线一起取消，
    // 否则定位图标没了但路线和"巡航中"状态还留在路线页
    if (_uiState.value.routePlanStage == RoutePlanStage.RUNNING) {
        stopRoutePlanning(stayAtStopPoint = !fullStop && _uiState.value.stayAtRouteStopPoint)
        return
    }
    // 界面重建后（例如退出再从通知打开）界面状态可能还没反映正在跑的模拟，所以三处都看
    val running = _uiState.value.isSpoofingActive || settingsRepository.isSpoofingActive || motionController.state.value.active
    if (!running) {
        // 已经停了、只剩"交还真实位置"那几秒：通知栏的停止让它立即结束
        if (fullStop) realLocationHandoff.finishNow()
        return
    }
    settingsRepository.isSpoofingActive = false
    motionController.onStopped()
    environmentUpdateJob?.cancel()
    // 取消仍在进行的启动协程：不再写配置、不再复位 isSavingConfig 之外的启动后状态
    startSpoofingJob?.cancel()
    startSpoofingJob = null
    // 取消进行中的路线拉取：停止模拟时加载遮罩回调不再启动新会话
    fetchRouteJob?.cancel()
    fetchRouteJob = null
    // 取消进行中的路线启动收尾（B18-X2）：不再登记路线会话/弹摇杆/回写 isSpoofingActive
    routeStartJob?.cancel()
    routeStartJob = null
    viewModelScope.launch {
        // prefs 写入与配置写入收进同一 NonCancellable 临界区：即使 ViewModel/协程被取消，
        // "置 inactive + 写停止配置"也必须完整落地，否则框架里留着 active 会话
        withContext(NonCancellable) {
            settingsRepository.isSpoofingActive = false
            locationRepository.stopSpoofing(context)
        }
        _uiState.update {
            it.copy(isSpoofingActive = false, isSavingConfig = false)
        }
        realLocationHandoff.start()
    }
}

/**
 * 免 Root 模式开始模拟前的检查：没被选为"模拟位置信息应用"时弹出设置引导并返回 false。Root 模式直接返回 true。
 */
internal fun MainViewModel.ensureMockModeReady(): Boolean {
    if (!locationRepository.isMockMode()) return true
    if (!com.vincenthzr.locationspoofer.utils.SpoofMode.hasMockLocationPermission(context)) {
        _uiState.update { it.copy(showMockSetupDialog = true) }
        return false
    }
    return true
}

internal fun MainViewModel.dismissMockSetupDialog() {
    _uiState.update { it.copy(showMockSetupDialog = false) }
}

/** 打开开发者选项，让用户选择"模拟位置信息应用"；开发者选项没开时退回"关于手机"页 */
internal fun MainViewModel.openDeveloperOptions() {
    _uiState.update { it.copy(showMockSetupDialog = false) }
    val intents = listOf(
        android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        android.content.Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS)
    )
    for (intent in intents) {
        try {
            context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {
        }
    }
}

/**
 * 悬浮摇杆只服务于"摇杆手动控制"的路线模拟，没有"显示在其他应用上层"权限时无法操作。
 * 缺权限时提示并跳到系统授权页，返回 false，由调用方放弃这次启动；用户授权回来后重新开始即可。
 */
internal fun MainViewModel.ensureOverlayPermission(): Boolean {
    if (android.provider.Settings.canDrawOverlays(context)) return true
    android.widget.Toast.makeText(
        context,
        context.getString(R.string.overlay_permission_required),
        android.widget.Toast.LENGTH_LONG
    ).show()
    context.startActivity(
        android.content.Intent(
            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:${context.packageName}")
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    return false
}

// 路线规划状态机

/** 进入全屏地图，进入选点阶段 */

internal fun MainViewModel.toggleMockWifi() {
    val newVal = !_uiState.value.mockWifi
    settingsRepository.mockWifi = newVal
    _uiState.update { it.copy(mockWifi = newVal) }
    syncMockSettings()
}

internal fun MainViewModel.toggleMockCell() {
    val newVal = !_uiState.value.mockCell
    settingsRepository.mockCell = newVal
    _uiState.update { it.copy(mockCell = newVal) }
    syncMockSettings()
}

internal fun MainViewModel.toggleMockBluetooth() {
    val newVal = !_uiState.value.mockBluetooth
    settingsRepository.mockBluetooth = newVal
    _uiState.update { it.copy(mockBluetooth = newVal) }
    syncMockSettings()
}

internal fun MainViewModel.toggleEnableJitter() {
    val newVal = !_uiState.value.enableJitter
    settingsRepository.enableJitter = newVal
    _uiState.update { it.copy(enableJitter = newVal) }
    syncMockSettings()
}

/** 只影响下一次"开始模拟"的行为，不需要像其他 mock 开关那样实时同步到运行中的配置 */

internal fun MainViewModel.toggleRestartAppsOnSpoof() {
    val newVal = !_uiState.value.restartAppsOnSpoof
    settingsRepository.restartAppsOnSpoof = newVal
    _uiState.update { it.copy(restartAppsOnSpoof = newVal) }
}

// internal：commitSpoofingDialogOptions（弹窗确认的批量提交）也要在确认时同步运行中配置
internal fun MainViewModel.syncMockSettings() {
    if (!_uiState.value.isSpoofingActive) return
    val state = _uiState.value
    // 只改开关字段，不动位置与路线状态（整份重写会用界面里过时的状态覆盖掉悬浮窗 / 路线的运动状态）
    viewModelScope.launch {
        locationRepository.patchConfig { json ->
            json.put("mock_wifi", state.mockWifi && state.canMockWifi)
            // 与 wifi/bluetooth 同一门控：点位 50m 内没有基站采集数据（cell_json 为空）时不下发
            // mock_cell，否则目标 App 的真实网络身份被一套空环境假基站顶掉
            json.put("mock_cell", state.mockCell && state.canMockCell)
            json.put("mock_bluetooth", state.mockBluetooth && state.canMockBluetooth)
            json.put("enable_jitter", state.enableJitter)
        }
    }
}

/** 区分基站用的字段（不含信号强度，它每轮都变） */
private val CELL_KEY_FIELDS = listOf("type", "mcc", "mnc", "tac", "lac", "ci", "cid", "nci", "pci", "psc", "networkId", "systemId", "basestationId")

/** 一次 Wi-Fi 扫描结果里所有热点的 BSSID（含已连接的那个） */
private fun wifiBssids(wifiJson: String): List<String> = runCatching {
    val obj = org.json.JSONObject(wifiJson)
    buildList {
        obj.optJSONObject("connectedWifi")?.optString("bssid")?.takeIf { it.isNotEmpty() }?.let(::add)
        val nearby = obj.optJSONArray("nearbyWifi") ?: return@buildList
        for (i in 0 until nearby.length()) nearby.getJSONObject(i).optString("bssid").takeIf { it.isNotEmpty() }?.let(::add)
    }
}.getOrDefault(emptyList())

/** JSON 数组里每一项按 [key] 取出的非空标识 */
private fun jsonArrayKeys(json: String, key: (org.json.JSONObject) -> String): List<String> = runCatching {
    val arr = org.json.JSONArray(json)
    (0 until arr.length()).map { key(arr.getJSONObject(it)) }.filter { it.isNotEmpty() }
}.getOrDefault(emptyList())

internal fun MainViewModel.toggleContinuousScanning() {
    val state = _uiState.value
    if (state.isStoppingCollection || state.pendingCollectionLocations.isNotEmpty() || state.pendingCollectionRoute != null) return
    if (state.isSpoofingActive) {
        android.widget.Toast.makeText(
            context,
            context.getString(R.string.stop_spoofing_before_scan),
            android.widget.Toast.LENGTH_SHORT
        ).show()
        return
    }

    if (state.isContinuousScanning) {
        _uiState.update { it.copy(isContinuousScanning = false, isStoppingCollection = true) }
        // 最后一轮 NonCancellable 扫描与保存结束后，finally 才显示信息弹窗。
        continuousScanJob?.cancel()
        return
    }

    if (state.isRouteCollection && (state.isDrawingCollectionRoute || state.collectionRoutePoints.size < 2)) return

    _uiState.update {
        it.copy(
            isContinuousScanning = true,
            scannedWifiCount = 0,
            scannedCellCount = 0,
            scannedBluetoothCount = 0
        )
    }
    continuousScanJob = viewModelScope.launch(Dispatchers.IO) {
        val savedIds = linkedSetOf<Long>()
        // 计数按设备去重：同一个热点 / 基站 / 蓝牙每轮都会再扫到，直接累加会越采越多（数据库里本来就是去重存的）
        val seenWifi = mutableSetOf<String>()
        val seenCells = mutableSetOf<String>()
        val seenBluetooth = mutableSetOf<String>()
        // 点位采集整次只记一个点：开始时定一次位，之后每轮都记到这里。人没动时网络定位每次也会漂几十米，
        // 偶尔漂出几公里，逐轮重新定位会把同一批设备散落到许多点位上；要采别处就停止、换地方、再开始
        var pointAnchor: Pair<Double, Double>? = null
        var routeId: Long? = null
        try {
            if (state.isRouteCollection) {
                val route = com.vincenthzr.locationspoofer.data.db.CollectionRouteRecord(
                    name = context.getString(R.string.collection_route_default_name,
                        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date())),
                    // 采集路线落库同样套用 MAX_ROUTE_POINTS 上限（B23-F4）：手绘路线不受导入文件大小约束，
                    // 超大路线的 pointsJson 会让选中/重放时 geometry() 在主线程做 O(n) 解析
                    pointsJson = cappedRoutePointsJson(
                        kotlinx.serialization.json.Json.encodeToString(
                            kotlinx.serialization.builtins.ListSerializer(com.vincenthzr.locationspoofer.data.model.RoutePoint.serializer()),
                            state.collectionRoutePoints),
                        MAX_ROUTE_POINTS
                    ),
                    halfWidthM = 50.0
                )
                withContext(NonCancellable) { routeId = environmentDao.insertCollectionRoute(route) }
            }
            while (isActive) {
                val realLoc = if (state.isRouteCollection) {
                    fetchRealLocationSilent(context)
                } else {
                    pointAnchor ?: fetchRealLocationSilent(context)?.also { pointAnchor = it }
                }
                val insideRoute = !state.isRouteCollection || (realLoc != null &&
                    com.vincenthzr.locationspoofer.utils.PolylineCoverage.distanceMeters(
                        com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng(realLoc.first, realLoc.second),
                        state.collectionRoutePoints.map { com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng(it.lat, it.lng) }
                    ) <= 50.0)
                if (realLoc != null && insideRoute) {
                    val lat = realLoc.first
                    val lng = realLoc.second
                    withContext(NonCancellable) {
                        val wifiJson = environmentScanner.scanWifi()
                        val cellJson = environmentScanner.scanCell()
                        val bluetoothJson = environmentScanner.scanBluetooth()
                        val id = saveEnvironmentData(lat, lng, wifiJson, cellJson, bluetoothJson, mergeNearby = true, collectionRouteId = routeId)
                        savedIds += id
                        seenWifi += wifiBssids(wifiJson)
                        seenCells += jsonArrayKeys(cellJson) { cell -> CELL_KEY_FIELDS.joinToString("_") { cell.opt(it)?.toString().orEmpty() } }
                        seenBluetooth += jsonArrayKeys(bluetoothJson) { it.optString("address") }
                        _uiState.update {
                            it.copy(
                                scannedWifiCount = seenWifi.size,
                                scannedCellCount = seenCells.size,
                                scannedBluetoothCount = seenBluetooth.size
                            )
                        }
                    }
                }
                delay(10_000)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error.printStackTrace()
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(context, R.string.collection_save_failed, android.widget.Toast.LENGTH_LONG).show()
            }
        } finally {
            withContext(NonCancellable) {
                val records = try {
                    savedIds.mapNotNull { environmentDao.getCompleteLocationById(it)?.location }
                } catch (error: Exception) {
                    error.printStackTrace()
                    emptyList()
                }
                val savedRoute = routeId?.let { id ->
                    if (savedIds.isEmpty()) {
                        environmentDao.deleteCollectionRoute(id)
                        null
                    } else runCatching { environmentDao.getCollectionRoute(id)?.route }.getOrNull()
                }
                withContext(Dispatchers.Main) {
                    val requestedStop = _uiState.value.isStoppingCollection
                    continuousScanJob = null
                    _uiState.update {
                        it.copy(
                            isContinuousScanning = false,
                            isStoppingCollection = false,
                            pendingCollectionLocations = if (routeId == null) records else emptyList(),
                            pendingCollectionRoute = savedRoute,
                            // 采集结束清掉残留点：中断/结束后旧点不清会导致下次"开始采集"仍按
                            // 旧路线 50m 折线判定、静默采不到点；采集中不可能处于绘制态
                            // （toggleContinuousScanning 已拦截），此处可无条件清
                            collectionRoutePoints = emptyList(),
                            isDrawingCollectionRoute = false
                        )
                    }
                    if (requestedStop && savedIds.isEmpty()) {
                        android.widget.Toast.makeText(context, R.string.collection_no_saved_points, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
}

internal fun MainViewModel.skipCollectionInfo() {
    if (_uiState.value.isSavingCollectionInfo) return
    _uiState.update { it.copy(pendingCollectionLocations = it.pendingCollectionLocations.drop(1)) }
}

internal fun MainViewModel.saveCollectionInfo(locationId: Long, placeName: String, remark: String) {
    val state = _uiState.value
    if (state.isSavingCollectionInfo || state.pendingCollectionLocations.firstOrNull()?.id != locationId) return
    _uiState.update { it.copy(isSavingCollectionInfo = true) }
    viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                environmentDao.updateBasicInfo(locationId, placeName.trim(), remark.trim())
            }
            _uiState.update {
                it.copy(
                    isSavingCollectionInfo = false,
                    pendingCollectionLocations = it.pendingCollectionLocations.drop(1),
                    pinnedLocationName = if (it.pinnedCollectedLocationId == locationId) {
                        remark.trim().ifBlank { placeName.trim() }.ifBlank { it.pinnedLocationName }
                    } else it.pinnedLocationName
                )
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            _uiState.update { it.copy(isSavingCollectionInfo = false) }
            android.widget.Toast.makeText(context, R.string.collection_info_save_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
