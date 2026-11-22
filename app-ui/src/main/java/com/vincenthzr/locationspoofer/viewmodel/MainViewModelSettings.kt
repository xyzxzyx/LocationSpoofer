package com.vincenthzr.locationspoofer.viewmodel

import android.content.Context
import java.util.Locale
import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.utils.AltitudeModel
import com.vincenthzr.locationspoofer.utils.MotionRealism
import com.vincenthzr.locationspoofer.data.model.RoutePlanStage
import com.vincenthzr.locationspoofer.data.model.SimMode
import com.vincenthzr.locationspoofer.data.motion.MotionController
import com.vincenthzr.locationspoofer.data.model.AppMapType
import com.vincenthzr.locationspoofer.data.model.MapEngine
import com.vincenthzr.locationspoofer.data.model.SearchMode
import com.vincenthzr.locationspoofer.ui.screen.AppPoiItem
import com.vincenthzr.locationspoofer.ui.screen.spoofing.SpoofingIntent
import com.vincenthzr.locationspoofer.utils.XposedModuleStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vincenthzr.locationspoofer.viewmodel.MainViewModel.ClusterData

// MainViewModel 的设置、语言、Root 方案、搜索、API Key 与坐标系相关扩展函数

/** 启动时等当前定位的最长时间，超时后退回上次位置或默认坐标 */
private const val INITIAL_LOCATION_TIMEOUT_MS = 8_000L

/** 既没有定位也没有上次位置时的默认地图中心（北京，GCJ-02） */
private const val DEFAULT_MAP_LAT = 39.9042
private const val DEFAULT_MAP_LNG = 116.4074

// 初始化

/**
 * 启动时异步回填构造期不再同步读取的设置项（见 MainViewModel._uiState 初始化器处的注释）：
 * 收藏表（saved_locations 的 JSONArray 全量解析，每条还携带 wifi/cell/bluetooth 长串）、
 * 坐标系映射、Hook 包名集合均为 JSON 解析，其余（模拟开关、海拔/卫星数、token、真实度、
 * 步态模板等）不影响首帧外观——统一放到 Dispatchers.IO 读取，完成后一次 update 回填。
 *
 * 竞态防护：回填完成前用户可能已改过某项设置（现有写路径都是"读 _uiState 当前值 → 写库 →
 * update"），这里按"字段仍等于 AppState 默认值才覆盖"的约定回填，已非默认值的字段一律
 * 保留现状，不冲掉用户新写入的值。
 */
internal fun MainViewModel.hydrateDeferredSettings() {
    val savedLocations = settingsRepository.getSavedLocations()
    val appCoordinateSystems = settingsRepository.getAppCoordinateSystems()
    val systemHookPackages = settingsRepository.getSystemHookPackages()
    val isSystemHookGlobalMode = settingsRepository.isSystemHookGlobalMode
    val mockWifi = settingsRepository.mockWifi
    val mockCell = settingsRepository.mockCell
    val mockBluetooth = settingsRepository.mockBluetooth
    val enableJitter = settingsRepository.enableJitter
    val restartAppsOnSpoof = settingsRepository.restartAppsOnSpoof
    val altitude = settingsRepository.altitude
    val altitudeVariationM = settingsRepository.altitudeVariationM
    val satelliteCount = settingsRepository.satelliteCount
    val wigleToken = settingsRepository.getWigleApiToken()
    val opencellidToken = settingsRepository.getOpencellidApiToken()
    val realismLevel = settingsRepository.realismLevel
    val speedFluctuationPct = settingsRepository.speedFluctuationPct
    val gait = com.vincenthzr.locationspoofer.utils.GaitTemplate.decode(settingsRepository.gaitTemplate)
    val forceMockMode = settingsRepository.forceMockMode
    val stayAtRouteStopPoint = settingsRepository.stayAtRouteStopPoint
    val debugDumpSystemServices = settingsRepository.debugDumpSystemServices
    _uiState.update {
        it.copy(
            savedLocations = if (it.savedLocations.isEmpty()) savedLocations else it.savedLocations,
            appCoordinateSystems = if (it.appCoordinateSystems.isEmpty()) appCoordinateSystems else it.appCoordinateSystems,
            systemHookPackages = if (it.systemHookPackages.isEmpty()) systemHookPackages else it.systemHookPackages,
            // AppState 默认 false、存储默认 true：用户未显式关过（仍是默认 false）才回填
            isSystemHookGlobalMode = if (!it.isSystemHookGlobalMode) isSystemHookGlobalMode else it.isSystemHookGlobalMode,
            mockWifi = if (it.mockWifi) mockWifi else it.mockWifi,
            mockCell = if (it.mockCell) mockCell else it.mockCell,
            mockBluetooth = if (it.mockBluetooth) mockBluetooth else it.mockBluetooth,
            enableJitter = if (it.enableJitter) enableJitter else it.enableJitter,
            restartAppsOnSpoof = if (it.restartAppsOnSpoof) restartAppsOnSpoof else it.restartAppsOnSpoof,
            altitudeInput = if (it.altitudeInput == "0.0") altitude else it.altitudeInput,
            altitudeVariationM = if (it.altitudeVariationM == AltitudeModel.DEFAULT_VARIATION_M) altitudeVariationM else it.altitudeVariationM,
            satelliteCountInput = if (it.satelliteCountInput == "20") satelliteCount else it.satelliteCountInput,
            wigleToken = if (it.wigleToken.isBlank()) wigleToken else it.wigleToken,
            opencellidToken = if (it.opencellidToken.isBlank()) opencellidToken else it.opencellidToken,
            realismLevel = if (it.realismLevel == MotionRealism.DEFAULT_LEVEL_ID) realismLevel else it.realismLevel,
            speedFluctuationPct = if (it.speedFluctuationPct == MotionRealism.DEFAULT_SPEED_FLUCTUATION_PCT) speedFluctuationPct else it.speedFluctuationPct,
            gaitTemplateCadence = it.gaitTemplateCadence ?: gait?.cadenceSpm,
            gaitTemplateStrides = if (it.gaitTemplateStrides == 0) gait?.strideCount ?: 0 else it.gaitTemplateStrides,
            forceMockMode = if (!it.forceMockMode) forceMockMode else it.forceMockMode,
            stayAtRouteStopPoint = if (!it.stayAtRouteStopPoint) stayAtRouteStopPoint else it.stayAtRouteStopPoint,
            debugDumpSystemServices = if (!it.debugDumpSystemServices) debugDumpSystemServices else it.debugDumpSystemServices
        )
    }
}

@OptIn(kotlinx.coroutines.FlowPreview::class)
internal fun MainViewModel.initialize() {
    // 配置写入失败（多为 Root 权限被收回或系统目录不可写）时提示一次，10 秒内不重复
    viewModelScope.launch {
        var lastShown = 0L
        locationRepository.configWriteFailures.collect {
            val now = System.currentTimeMillis()
            if (now - lastShown < 10_000L) return@collect
            lastShown = now
            android.widget.Toast.makeText(context, R.string.config_write_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    viewModelScope.launch(Dispatchers.IO) {
        // 收藏表/坐标系/Hook 包名等 JSON 解析项移出构造期后在此异步回填（注释见上）
        hydrateDeferredSettings()
        mergeLegacyRecords()
        locationRepository.recoverAfterBoot(context)

        // 模拟中恢复模拟坐标；否则（开启了"停留在上次位置"时）恢复上次选定的位置，不再自动跳到真实位置（issue #68）
        val restoredPosition = when {
            // lastSpoofed 成对快照读（SettingsRepository.getLastSpoofedPosition）：lat/lng 两键各取一次后成对返回，
            // 消除两次独立 getter 之间被并发批量写入插入的撕裂窗口；"0" 哨兵语义与原独立 getter 一致
            settingsRepository.isSpoofingActive -> settingsRepository.getLastSpoofedPosition()
            settingsRepository.keepLastMapPosition -> settingsRepository.getLastMapPosition()
            else -> null
        }

        // 进程被后台杀死后重开：从持久化的 desired_config 恢复路线会话的界面状态。
        // Hook 侧会话由 ConfigManager 自动恢复并重发布（不中断），但 UI 此前会硬编码回 IDLE、
        // routePoints 清空——用户看到"路线数据丢了"，且无法正常停止/暂停这次模拟。
        // （真机复现 2026-11-16：切后台时间一长出现"丢失路线数据"）
        var restoredRoutePoints: List<RoutePoint> = emptyList()
        var restoredRouteMode = false
        var restoredSimMode = "STILL"
        var restoredSpeedMs = 0.0
        var restoredStartTs = 0L
        var restoredStopAtDestination = false
        var restoredRouteOffset = 0.0
        var restoredRealismLevel = -1
        var restoredSpeedPct = -1
        if (settingsRepository.isSpoofingActive) {
            locationRepository.currentConfig()?.let { cfg ->
                restoredRouteMode = cfg.optBoolean("is_route_mode", false)
                restoredSimMode = cfg.optString("sim_mode", "STILL")
                restoredSpeedMs = cfg.optDouble("speed_m_s", 0.0)
                restoredStartTs = cfg.optLong("start_timestamp", 0L)
                restoredStopAtDestination = cfg.optBoolean("stop_at_destination", false)
                restoredRouteOffset = cfg.optDouble("route_distance_offset", 0.0).takeIf { it.isFinite() } ?: 0.0
                restoredRealismLevel = cfg.optInt("realism_level", -1)
                restoredSpeedPct = cfg.optInt("speed_fluctuation_pct", -1)
                val arr = cfg.optJSONArray("route_points")
                if (arr != null && arr.length() >= 2) {
                    restoredRoutePoints = (0 until arr.length()).mapNotNull { i ->
                        val p = arr.optJSONObject(i) ?: return@mapNotNull null
                        val lat = p.optDouble("lat", Double.NaN)
                        val lng = p.optDouble("lng", Double.NaN)
                        val wait = p.optDouble("wait_sec", 0.0).takeIf { it.isFinite() } ?: 0.0
                        if (lat.isNaN() || lng.isNaN()) null else RoutePoint(lat, lng, wait)
                    }
                }
            }
        }
        val routeStage = when {
            !settingsRepository.isSpoofingActive -> RoutePlanStage.IDLE
            restoredRouteMode && restoredRoutePoints.size >= 2 -> RoutePlanStage.RUNNING
            else -> RoutePlanStage.IDLE
        }

        _uiState.update {
            it.copy(
                isInitializing = false,
                isSpoofingActive = settingsRepository.isSpoofingActive,
                latitudeInput = restoredPosition?.first ?: it.latitudeInput,
                longitudeInput = restoredPosition?.second ?: it.longitudeInput,
                routePlanStage = routeStage,
                // 恢复的路线会话：路点列表与速度档位跟持久化配置对齐；定点/无路线保持 IDLE 清空
                routePoints = if (routeStage == RoutePlanStage.RUNNING) restoredRoutePoints else emptyList(),
                // 非路线会话不把 routeSimMode 硬置为 STILL：归位到界面默认 WALKING，
                // 保留用户上次选择的档位（STILL 会让 getEffectiveSpeedMs 回退到 0 速度）
                routeSimMode = if (routeStage == RoutePlanStage.RUNNING) {
                    // B20-X2：MANUAL 非循环路线会话落盘 sim_mode="STILL"（MainViewModelRoute.kt:649），
                    // 恢复时不能映射出 STILL 档——否则开循环路线不下速度选择时
                    // getEffectiveSpeedMs()=0.0 会把 speed_m_s=0 下发给 Hook 端，
                    // 被 RouteEngine coerceAtLeast(0.1) 钳成 0.1m/s 爬行，与 UI 摇杆兜底 1.4m/s 分叉。
                    // 速度选择器（RouteConfigDialog）本就不提供 STILL，排除后走 WALKING 兜底
                    SimMode.entries.firstOrNull { it.name == restoredSimMode && it != SimMode.STILL }
                        ?: SimMode.WALKING
                } else it.routeSimMode,
                customSpeedMs = if (restoredSpeedMs > 0.0) restoredSpeedMs else it.customSpeedMs,
                amapApiKey = settingsRepository.getAmapApiKey(),
                baiduApiKey = settingsRepository.getBaiduApiKey(),
                baiduCustomStyleId = settingsRepository.getBaiduCustomStyleId(),
                googleApiKey = settingsRepository.getGoogleApiKey(),
                appSha1 = getAppSignatureSHA1(),
                checkBetaUpdates = settingsRepository.checkBetaUpdates
            )
        }
        // 恢复路径回填真实度快照字段：SpoofingState 的 -1 哨兵会让 putPersistentSettings 退回读当前设置，
        // 与会话开始时的值分叉（模拟途中速度浮动突然变化）
        if (restoredRealismLevel >= 0) com.vincenthzr.locationspoofer.data.state.SpoofingState.realismLevel = restoredRealismLevel
        if (restoredSpeedPct >= 0) com.vincenthzr.locationspoofer.data.state.SpoofingState.speedFluctuationPct = restoredSpeedPct
        // 路线会话恢复：不能用 syncFromSpoofingStateIfIdle（它会恢复成"定点在路线起点"，
        // 与 Hook 侧正在沿路线推进的位置冲突）。正确做法是用持久化的原始 start_timestamp
        // 调 onRouteStarted——MotionController.traveledAt() 与 Hook 端 RouteEngine 同一公式
        // （offset + 自 start_timestamp 起按速度行进），首个 tick 后 UI 位置自动对齐 Hook 侧。
        // route_distance_offset 一并恢复：暂停继续/换速偏移不再被硬置 0
        if (routeStage == RoutePlanStage.RUNNING && restoredStartTs > 0L) {
            motionController.onRouteStarted(
                restoredRoutePoints,
                MotionController.SpeedPreset(restoredSimMode, restoredSpeedMs),
                restoredStopAtDestination,
                restoredStartTs,
                startPaused = false,
                initialRouteOffset = restoredRouteOffset
            )
        } else {
            // 定点恢复：按 SpoofingState 接上位置（原有行为）
            motionController.syncFromSpoofingStateIfIdle()
        }
        if (restoredPosition == null) {
            fetchCurrentLocation(context)
            // 拿不到当前位置（定位关闭、室内没信号）时退回上次选定的位置，都没有再用默认坐标，
            // 保证地图最终有个落点（地图界面在拿到初始坐标前不会把镜头位置当成选点）
            viewModelScope.launch {
                delay(INITIAL_LOCATION_TIMEOUT_MS)
                val fallback = settingsRepository.getLastMapPosition()
                    ?: (formatCoordinateInput(DEFAULT_MAP_LAT) to formatCoordinateInput(DEFAULT_MAP_LNG))
                _uiState.update {
                    if (it.latitudeInput.isEmpty() || it.longitudeInput.isEmpty()) {
                        it.copy(latitudeInput = fallback.first, longitudeInput = fallback.second)
                    } else it
                }
            }
        }
        withContext(Dispatchers.Main) { evaluateMockCapabilities() }
    }

    observeMotionController()

    // 停止后交还真实位置时，把地图移到真实位置（效果同点一次"当前定位"）
    viewModelScope.launch {
        realLocationHandoff.realLocation.collect { (lat, lng) ->
            _uiState.update {
                it.copy(
                    latitudeInput = formatCoordinateInput(lat),
                    longitudeInput = formatCoordinateInput(lng),
                    showCoordinateError = false,
                    mapRecenterRequest = com.vincenthzr.locationspoofer.data.model.MapRecenterRequest(lat, lng)
                )
            }
        }
    }

    // 通知栏的"停止模拟"：界面还在时由这里处理，连路线一起彻底停止
    viewModelScope.launch {
        ExternalStopRequests.requests.collect { stopSpoofing(fullStop = true) }
    }

    // 监听环境数据变更，同一坐标追加设备时记录数量不变，也必须刷新模拟能力。
    // B23-F3：统计与重估改订阅轻量聚合摘要（三个标量 COUNT，引用全部环境表 → 任何设备/关联
    // 写入都会重发，实时性与旧全图 Flow 一致），不再依赖全库常驻 CompleteLocation 重建来数数
    viewModelScope.launch {
        combine(environmentDao.observeEnvironmentSummary(), collectionRoutes) { summary, routes -> summary to routes }.collect { (summary, _) ->
            _uiState.update { it.copy(environmentRecordCount = summary.standaloneCount + summary.routeCount) }
            evaluateMockCapabilities()
        }
    }

    // 持续记录当前选定的位置，供下次打开时恢复；路线模拟时位置每 100ms 变一次，按 2 秒采样落盘
    viewModelScope.launch {
        _uiState
            .map { it.latitudeInput to it.longitudeInput }
            .distinctUntilChanged()
            .sample(2_000)
            .collect { (lat, lng) ->
                if (lat.toDoubleOrNull() != null && lng.toDoubleOrNull() != null) {
                    settingsRepository.setLastMapPosition(lat, lng)
                }
            }
    }

    viewModelScope.launch {
        XposedModuleStatus.isModuleActive.collect { active ->
            _uiState.update {
                it.copy(
                    isMockMode = locationRepository.isMockMode(),
                    hookedApps = if (active) lsposedManager.getHookedApps(context) else emptyList()
                )
            }
        }
    }

    viewModelScope.launch {
        locationRepository.getSavedRoutes().collect { entities ->
            val routes = entities.map { entity ->
                val points = mutableListOf<RoutePoint>()
                try {
                    val arr = org.json.JSONArray(entity.pointsJson)
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        // 已保存路线回读补 wait_sec（B17-F6）：insertSavedRoute 已随 routePointsToJson
                        // 持久化红绿灯停留，缺 key/非法按 0 处理，不再读回时归零
                        val wait = obj.optDouble("wait_sec", 0.0).takeIf { it.isFinite() } ?: 0.0
                        points.add(RoutePoint(obj.getDouble("lat"), obj.getDouble("lng"), wait))
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                // 透传实体主键：删除按 id 精确匹配，同名路线不再被误删
                com.vincenthzr.locationspoofer.data.model.SavedRoute(entity.id, entity.name, points)
            }
            _uiState.update { it.copy(savedRoutes = routes) }
        }
    }
}

private suspend fun MainViewModel.mergeLegacyRecords() {
    // B23-F3：一次性迁移走分批组装（500 行/批，随批释放），不再一次性全量装载设备图
    val allComplete = environmentDao.getAllCompleteLocationsPaged().filter { it.location.collectionRouteId == null }
    if (allComplete.isEmpty()) return

    // 按近似坐标分组（四舍五入到4位小数，约11米）
    val grouped = allComplete.groupBy {
        Pair(
            String.format(java.util.Locale.US, "%.4f", it.location.lat),
            String.format(java.util.Locale.US, "%.4f", it.location.lng)
        )
    }.filter { it.value.size > 1 }

    for ((_, group) in grouped) {
        // 选取时间戳最新的记录作为主记录
        val primary = group.maxByOrNull { it.location.timestamp } ?: continue
        val others = group.filter { it.location.id != primary.location.id }

        // B17-F9：location_connected_wifi 主键是 locationId 单列（Entities.kt:83），
        // insertConnectedWifi 在主键上 REPLACE（EnvironmentDao.kt:15-16）——
        // 无条件迁移会用 other 的较旧指纹覆盖主记录已有的已连接 Wi-Fi（LocationConnectedWifi
        // 无时间戳字段，主记录是组内 timestamp 最新，判空守卫即正确语义）。
        // 主记录没有指纹时，多条 other 均有时取 timestamp 最新的，而不是循环顺序上"最后一条胜出"
        if (primary.connectedWifi == null) {
            others.filter { it.connectedWifi != null }
                .maxByOrNull { it.location.timestamp }
                ?.connectedWifi
                ?.let { environmentDao.insertConnectedWifi(it.copy(locationId = primary.location.id)) }
        }

        for (other in others) {
            // 迁移周围 Wi-Fi 列表
            other.wifis.forEach { lw ->
                environmentDao.insertLocationWifi(lw.locationWifi.copy(locationId = primary.location.id))
            }
            // 迁移周边蓝牙列表
            other.bluetooths.forEach { lb ->
                environmentDao.insertLocationBluetooth(lb.locationBluetooth.copy(locationId = primary.location.id))
            }
            // 迁移基站列表
            other.cells.forEach { lc ->
                environmentDao.insertLocationCell(lc.locationCell.copy(locationId = primary.location.id))
            }

            // 删除旧的独立记录
            environmentDao.deleteLocation(other.location.id)
        }
    }
}

internal fun MainViewModel.setMapType(type: AppMapType) {
    settingsRepository.setMapType(type.name)
    _uiState.update { it.copy(mapType = type) }
}

internal fun MainViewModel.setMapEngine(engine: MapEngine) {
    settingsRepository.setMapEngine(engine.name)
    _uiState.update { it.copy(mapEngine = engine) }
}

internal fun MainViewModel.setDebugDumpSystemServices(enabled: Boolean) {
    settingsRepository.debugDumpSystemServices = enabled
    _uiState.update { it.copy(debugDumpSystemServices = enabled) }
    viewModelScope.launch { locationRepository.patchConfig { } }
}

internal fun MainViewModel.testRootSetup() {
    viewModelScope.launch(Dispatchers.IO) {
        _uiState.update { it.copy(isTestingRootSetup = true) }
        val result = locationRepository.testRootSetup()
        _uiState.update { it.copy(isTestingRootSetup = false, rootSetupTestResult = result) }
    }
}

internal fun MainViewModel.dismissRootSetupTestResult() {
    _uiState.update { it.copy(rootSetupTestResult = null) }
}

/** 从 LSPosed 作用域与系统级 Hook 目标应用拉取当前生效的目标 App 列表，触发"确认重启应用"弹窗 */

internal fun MainViewModel.requestRestartHookedApps() {
    val targetPackages = mutableSetOf<String>()
    targetPackages.addAll(lsposedManager.getHookedApps(context).map { it.packageName })
    targetPackages.addAll(settingsRepository.getSystemHookPackages())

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
    val pm = context.packageManager
    val apps = targetPackages.filter { it.isNotBlank() && !exempt.contains(it) }.mapNotNull { pkg ->
        try {
            val info = pm.getApplicationInfo(pkg, 0)
            val label = pm.getApplicationLabel(info).toString()
            val isSystem = (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            com.vincenthzr.locationspoofer.data.model.AppInfoItem(pkg, label, isSystem)
        } catch (_: Exception) {
            com.vincenthzr.locationspoofer.data.model.AppInfoItem(pkg, pkg, false)
        }
    }.sortedBy { it.appName }

    _uiState.update { it.copy(hookedAppsToRestart = apps) }
}

internal fun MainViewModel.dismissRestartHookedAppsDialog() {
    _uiState.update { it.copy(hookedAppsToRestart = null) }
}

/**
 * 用户确认后检查 Root 授权，再强制停止目标 App，
 * 让它们下次启动时加载当前模块并订阅框架配置。
 */

internal fun MainViewModel.confirmRestartHookedApps(onDone: (Int) -> Unit = {}) {
    val apps = _uiState.value.hookedAppsToRestart ?: return
    _uiState.update { it.copy(isRestartingHookedApps = true, hookedAppsToRestart = null) }
    viewModelScope.launch(Dispatchers.IO) {
        locationRepository.checkRootAccess()
        locationRepository.forceStopApps(apps.map { it.packageName })
        _uiState.update { it.copy(isRestartingHookedApps = false) }
        withContext(Dispatchers.Main) { onDone(apps.size) }
    }
}

internal fun MainViewModel.setSearchMode(mode: SearchMode) {
    _uiState.update { it.copy(searchMode = mode) }
}

internal suspend fun MainViewModel.performLocalSearch(): List<AppPoiItem> {
    // B17-F9：O(n²) 的 150 米聚类循环 + 排序原先跑在调用方调度器上（LocationTab/RouteTab 的
    // rememberCoroutineScope 直调，即主线程），记录多时会卡 UI；取数+聚类+排序切到
    // Dispatchers.Default，标签/标题的 context.getString 与结果映射留在主线程段
    val clusters = withContext(Dispatchers.Default) {
        // B23-F3：搜索聚类走分批组装（500 行/批），不再一次性全量装载设备图
        val allRecords = environmentDao.getAllCompleteLocationsPaged()
        if (allRecords.isEmpty()) {
            return@withContext emptyList<ClusterData>()
        }

        // 简单的聚类逻辑：按大约 150 米的距离进行分组
        val grouped = mutableListOf<ClusterData>()

        for (record in allRecords) {
            val loc = record.location
            val hasW = record.wifis.isNotEmpty()
            val hasB = record.bluetooths.isNotEmpty()
            val hasC = record.cells.isNotEmpty()

            var foundCluster = false
            for (i in grouped.indices) {
                val cluster = grouped[i]
                val dLat = Math.toRadians(cluster.center.lat - loc.lat)
                val dLng = Math.toRadians(cluster.center.lng - loc.lng)
                val a = kotlin.math.sin(dLat / 2).let { it * it } +
                        kotlin.math.cos(Math.toRadians(loc.lat)) *
                        kotlin.math.cos(Math.toRadians(cluster.center.lat)) *
                        kotlin.math.sin(dLng / 2).let { it * it }
                val distance =
                    2 * 6378137.0 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))

                if (distance <= 150.0) { // 150 米聚类半径
                    cluster.count += 1
                    cluster.hasWifi = cluster.hasWifi || hasW
                    cluster.hasBluetooth = cluster.hasBluetooth || hasB
                    cluster.hasCell = cluster.hasCell || hasC
                    foundCluster = true
                    break
                }
            }
            if (!foundCluster) {
                grouped.add(ClusterData(loc, 1, hasW, hasB, hasC))
            }
        }

        grouped.sortByDescending { it.count }
        grouped
    }

    return clusters.map { cluster ->
        val tags = mutableListOf<String>()
        if (cluster.hasWifi) tags.add("Wi-Fi")
        if (cluster.hasBluetooth) tags.add(context.getString(R.string.tag_bluetooth))
        if (cluster.hasCell) tags.add(context.getString(R.string.tag_cell))

        val tagStr = if (tags.isNotEmpty()) " [${tags.joinToString(", ")}]" else ""

        val baseTitle = when {
            cluster.center.remark.isNotEmpty() -> cluster.center.remark
            cluster.center.placeName.isNotEmpty() -> cluster.center.placeName
            else -> context.getString(R.string.local_collected_hotspot)
        }

        val recordsSnippet = context.getString(R.string.contains_records_format, cluster.count)
        com.vincenthzr.locationspoofer.ui.screen.AppPoiItem(
            title = "$baseTitle$tagStr",
            snippet = "$recordsSnippet (${
                String.format(
                    "%.4f",
                    cluster.center.lat
                )
            }, ${String.format("%.4f", cluster.center.lng)})",
            lat = cluster.center.lat,
            lng = cluster.center.lng
        )
    }
}

internal fun MainViewModel.selectLanguage(languageCode: String) {
    settingsRepository.setLanguage(languageCode)
    settingsRepository.setLanguageSet(true)
    _uiState.update { it.copy(isLanguageSet = true, currentLanguage = languageCode) }
}

fun MainViewModel.getSavedLanguage(): String = settingsRepository.getLanguage()

internal fun MainViewModel.setAltitude(altitude: String) {
    // 只接受可解析为有限 double 且在合理区间（±10000m）的输入；非法保持原值
    val v = altitude.toDoubleOrNull()
    if (v == null || !v.isFinite() || v !in -10_000.0..10_000.0) return
    settingsRepository.altitude = altitude
    _uiState.update { it.copy(altitudeInput = altitude) }
}

internal fun MainViewModel.setAltitudeVariation(meters: Int) {
    val value = meters.coerceIn(0, AltitudeModel.MAX_VARIATION_M)
    settingsRepository.altitudeVariationM = value
    _uiState.update { it.copy(altitudeVariationM = value) }
}

internal fun MainViewModel.setSatelliteCount(count: String) {
    // 过滤非法输入并 clamp 到 4..32，非法回退 20（与 Xposed 端 optInt("satellite_count", 20) 口径一致）
    val v = count.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
    val clamped = (v ?: 20).coerceIn(4, 32)
    val normalized = clamped.toString()
    settingsRepository.satelliteCount = normalized
    _uiState.update { it.copy(satelliteCountInput = normalized) }
}

/**
 * "开始模拟"弹窗点确认时一次性提交弹窗内的选项副本：五个开关 + 海拔/变化范围 + 卫星数。
 * 与逐项 setter（toggleMockWifi 等，RouteConfigDialog 路线弹窗仍在用）不同，这里只在确认时
 * 批量落库并刷新 uiState——弹窗内编辑不落盘，取消不留痕。海拔/卫星数沿用各 setter 的
 * 校验/clamp 口径；模拟运行中由 syncMockSettings 把开关同步进运行配置。
 */
internal fun MainViewModel.commitSpoofingDialogOptions(
    mockWifi: Boolean,
    mockCell: Boolean,
    mockBluetooth: Boolean,
    enableJitter: Boolean,
    restartAppsOnSpoof: Boolean,
    altitude: String,
    altitudeVariationM: Int,
    satelliteCount: String
) {
    settingsRepository.mockWifi = mockWifi
    settingsRepository.mockCell = mockCell
    settingsRepository.mockBluetooth = mockBluetooth
    settingsRepository.enableJitter = enableJitter
    settingsRepository.restartAppsOnSpoof = restartAppsOnSpoof
    // 海拔/卫星数与 setAltitude/setSatelliteCount 同口径：非法保持原值 / clamp 到 4..32
    val altitudeValue = altitude.toDoubleOrNull()
    val validAltitude = altitudeValue != null && altitudeValue.isFinite() && altitudeValue in -10_000.0..10_000.0
    val satValue = satelliteCount.toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
    val normalizedSat = (satValue ?: 20).coerceIn(4, 32).toString()
    if (validAltitude) settingsRepository.altitude = altitude
    settingsRepository.altitudeVariationM = altitudeVariationM.coerceIn(0, AltitudeModel.MAX_VARIATION_M)
    settingsRepository.satelliteCount = normalizedSat

    _uiState.update {
        it.copy(
            mockWifi = mockWifi,
            mockCell = mockCell,
            mockBluetooth = mockBluetooth,
            enableJitter = enableJitter,
            restartAppsOnSpoof = restartAppsOnSpoof,
            altitudeInput = if (validAltitude) altitude else it.altitudeInput,
            altitudeVariationM = altitudeVariationM.coerceIn(0, AltitudeModel.MAX_VARIATION_M),
            satelliteCountInput = normalizedSat
        )
    }
    // 运行中同步开关进配置文件（非运行时为空操作），语义与逐项 toggle 一致
    syncMockSettings()
}

internal fun MainViewModel.isDomesticEnvironment(): Boolean = true

internal fun MainViewModel.normalizeCellArrayForStorage(cellsArray: org.json.JSONArray): org.json.JSONArray {
    val formattedCells = org.json.JSONArray()
    for (i in 0 until cellsArray.length()) {
        val cell = cellsArray.optJSONObject(i) ?: continue
        val area = cellArea(cell)
        val identity = cellIdentity(cell)
        if (area <= 0 || identity <= 0) {
            continue
        }

        val type = normalizeCellType(cell.optString("type", cell.optString("radio", "LTE")))
        val cellObj = org.json.JSONObject().apply {
            put("type", type)
            put("radio", cell.optString("radio", type))
            put("mcc", positiveCellInt(cell, "mcc", default = 460))
            put("mnc", positiveCellInt(cell, "mnc", "net", default = 0))
            put("tac", area)
            put("lac", area)
            put("ci", identity)
            put("cid", identity)
            put("cellid", identity)
            put(
                "pci",
                positiveCellInt(cell, "pci", default = (identity % 504).coerceIn(0, 503))
            )
            put("dbm", cellSignalDbm(cell, i))
            put("isRegistered", cell.optBoolean("isRegistered", i == 0))
        }
        formattedCells.put(cellObj)
    }
    return formattedCells
}

internal fun MainViewModel.normalizeCellType(rawType: String): String {
    return when (rawType.uppercase(java.util.Locale.US)) {
        "GSM" -> "GSM"
        "UMTS", "WCDMA" -> "WCDMA"
        "NR", "NR5G", "5G" -> "NR"
        // CDMA 不再错标为 LTE：保留原类型，xposed 端 CellInfoListBuilder 有对应构造分支
        "CDMA" -> "CDMA"
        else -> "LTE"
    }
}

internal fun MainViewModel.cellArea(cell: org.json.JSONObject): Int =
    positiveCellInt(cell, "tac", "lac", "area", default = 0)

internal fun MainViewModel.cellIdentity(cell: org.json.JSONObject): Int =
    positiveCellInt(cell, "ci", "cid", "cellid", "cell", default = 0)

internal fun MainViewModel.positiveCellInt(cell: org.json.JSONObject, vararg keys: String, default: Int): Int {
    for (key in keys) {
        if (!cell.has(key) || cell.isNull(key)) continue
        val value = cell.optInt(key, Int.MIN_VALUE)
        if (value > 0) return value
        val parsed = cell.optString(key).toIntOrNull()
        if (parsed != null && parsed > 0) return parsed
    }
    return default
}

internal fun MainViewModel.cellSignalDbm(cell: org.json.JSONObject, index: Int): Int {
    val direct = cell.optInt("dbm", Int.MIN_VALUE)
    if (direct in -140..-40) return direct
    val average = cell.optInt("averageSignalStrength", Int.MIN_VALUE)
    if (average in -140..-40) return average
    val signal = cell.optInt("signal", Int.MIN_VALUE)
    if (signal in -140..-40) return signal
    return (-70 - index * 3).coerceAtLeast(-110)
}

// 定点模拟

@android.annotation.SuppressLint("MissingPermission")

internal fun MainViewModel.setAmapApiKey(key: String) {
    settingsRepository.setAmapApiKey(key)
    _uiState.update { it.copy(amapApiKey = key) }
    // Key 变更立即重新喂给 SDK 静态入口（B21-F1），不再要求重启
    reapplyMapSdkKeys()
}

internal fun MainViewModel.setBaiduApiKey(key: String) {
    settingsRepository.setBaiduApiKey(key)
    _uiState.update { it.copy(baiduApiKey = key) }
    reapplyMapSdkKeys()
}

/** 百度个性化样式 ID（B3-F4）：只写偏好，随下次暗色 setDarkMode 生效；与百度 ak 一同保存 */
internal fun MainViewModel.setBaiduCustomStyleId(styleId: String) {
    settingsRepository.setBaiduCustomStyleId(styleId.trim())
    _uiState.update { it.copy(baiduCustomStyleId = styleId.trim()) }
}

/** Google Key 变更只落库，不重应用：Places 仅在进程启动期初始化，运行期无法重初始化，
 *  生效依赖重启（设置页保存/导入完成处对 Google Key 变更补发重启提示，B21-F1）。 */
internal fun MainViewModel.setGoogleApiKey(key: String) {
    settingsRepository.setGoogleApiKey(key)
    _uiState.update { it.copy(googleApiKey = key) }
}

/** Key 变更后重新调用 MapsInitializer/AMapLocationClient/ServiceSettings/SDKInitializer.setApiKey（幂等）。
 *  applyMapSdkKeys 是 LocationApp companion object 上的 @JvmStatic 方法（编译产物为 LocationApp
 *  类的 public static 方法），invoke(null, context) 对静态方法合法；反射失败（如单测环境）时静默跳过。 */
private fun MainViewModel.reapplyMapSdkKeys() {
    try {
        val appClass = Class.forName("com.vincenthzr.locationspoofer.LocationApp")
        appClass.getDeclaredMethod("applyMapSdkKeys", android.content.Context::class.java).let {
            it.isAccessible = true
            it.invoke(null, context)
        }
    } catch (_: Throwable) {
        // 反射失败（如单测环境）时静默跳过：设置页本就有"重启生效"提示兜底
    }
}

internal fun MainViewModel.setWigleApiToken(token: String) {
    settingsRepository.setWigleApiToken(token)
    _uiState.update { it.copy(wigleToken = token) }
}

internal fun MainViewModel.setOpencellidApiToken(token: String) {
    settingsRepository.setOpencellidApiToken(token)
    _uiState.update { it.copy(opencellidToken = token) }
}

@Suppress("DEPRECATION")

private fun MainViewModel.getAppSignatureSHA1(): String {
    try {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.GET_SIGNATURES
        )
        val signatures = info.signatures ?: return "Unknown"
        if (signatures.isEmpty()) return "Unknown"
        val cert = signatures[0].toByteArray()
        val md = java.security.MessageDigest.getInstance("SHA1")
        val publicKey = md.digest(cert)
        val hexString = StringBuilder()
        for (b in publicKey) {
            val appendString = Integer.toHexString(0xFF and b.toInt())
            if (appendString.length == 1) hexString.append("0")
            hexString.append(appendString)
            hexString.append(":")
        }
        return hexString.toString().dropLast(1).uppercase()
    } catch (e: Exception) {
        e.printStackTrace()
    }
    return "Unknown"
}

internal fun MainViewModel.setAppCoordinateSystem(pkg: String, sys: String) {
    val currentMap = _uiState.value.appCoordinateSystems.toMutableMap()
    currentMap[pkg] = sys
    settingsRepository.setAppCoordinateSystems(currentMap)
    _uiState.update { it.copy(appCoordinateSystems = currentMap) }

    // 如果模拟处于开启状态，则更新配置
    if (_uiState.value.isSpoofingActive) {
        viewModelScope.launch {
            // 只刷新坐标系映射与常驻设置字段（系统级模拟目标等由 patchConfig 自动刷新），不动位置与路线状态
            locationRepository.patchConfig { it.put("app_coordinate_systems", org.json.JSONObject(currentMap)) }
        }
    }
}

/**
 * 移除某包的自定义坐标系映射，使该包恢复 hook 侧默认算法。
 * 选择弹窗把 "AUTO" 作为默认推荐项回传，此前会经 setAppCoordinateSystem 无条件写入并
 * 持久化（而 hook 侧 CoordinateConverter 对 "AUTO" 与缺省同等处理，条目无实际效果），
 * 且全 UI 无移除入口，Customized 计数/过滤/徽章会永久累积只是碰过默认项的应用。
 */
internal fun MainViewModel.removeAppCoordinateSystem(pkg: String) {
    val currentMap = _uiState.value.appCoordinateSystems.toMutableMap()
    if (currentMap.remove(pkg) == null) return
    settingsRepository.setAppCoordinateSystems(currentMap)
    _uiState.update { it.copy(appCoordinateSystems = currentMap) }

    // 与 setAppCoordinateSystem 一致：模拟开启时同步刷新配置文件里的映射
    if (_uiState.value.isSpoofingActive) {
        viewModelScope.launch {
            locationRepository.patchConfig { it.put("app_coordinate_systems", org.json.JSONObject(currentMap)) }
        }
    }
}

/** 进入"系统级模拟应用"选择页时按需加载全量已安装 App 列表 */
internal fun MainViewModel.loadInstalledAppsForSystemHook() {
    _uiState.update { it.copy(isLoadingInstalledApps = true) }
    viewModelScope.launch(Dispatchers.IO) {
        val apps = lsposedManager.getAllInstalledApps(context)
        _uiState.update { it.copy(installedAppsForSystemHook = apps, isLoadingInstalledApps = false) }
    }
}

internal fun MainViewModel.setSystemHookGlobalMode(enabled: Boolean) {
    settingsRepository.isSystemHookGlobalMode = enabled
    _uiState.update { it.copy(isSystemHookGlobalMode = enabled) }

    refreshSystemHookConfig()
}

private fun MainViewModel.refreshSystemHookConfig() {
    if (_uiState.value.isSpoofingActive) {
        viewModelScope.launch {
            // 只刷新坐标系映射与常驻设置字段（系统级模拟目标等由 patchConfig 自动刷新），不动位置与路线状态
            locationRepository.patchConfig { it.put("app_coordinate_systems", org.json.JSONObject(_uiState.value.appCoordinateSystems)) }
        }
    }
}

internal fun MainViewModel.selectAllUserAppsForSystemHook() {
    val userAppPkgs = _uiState.value.installedAppsForSystemHook
        .filter { !it.isSystem }
        .map { it.packageName }
        .toSet()
    val newSet = _uiState.value.systemHookPackages + userAppPkgs
    settingsRepository.setSystemHookPackages(newSet)
    _uiState.update { it.copy(systemHookPackages = newSet) }

    if (_uiState.value.isSpoofingActive) {
        viewModelScope.launch {
            // 只刷新坐标系映射与常驻设置字段（系统级模拟目标等由 patchConfig 自动刷新），不动位置与路线状态
            locationRepository.patchConfig { it.put("app_coordinate_systems", org.json.JSONObject(_uiState.value.appCoordinateSystems)) }
        }
    }
}

internal fun MainViewModel.clearAllSystemHookApps() {
    val emptySet = emptySet<String>()
    settingsRepository.setSystemHookPackages(emptySet)
    _uiState.update { it.copy(systemHookPackages = emptySet) }

    if (_uiState.value.isSpoofingActive) {
        viewModelScope.launch {
            // 只刷新坐标系映射与常驻设置字段（系统级模拟目标等由 patchConfig 自动刷新），不动位置与路线状态
            locationRepository.patchConfig { it.put("app_coordinate_systems", org.json.JSONObject(_uiState.value.appCoordinateSystems)) }
        }
    }
}

internal fun MainViewModel.setSystemHookPackageEnabled(pkg: String, enabled: Boolean) {
    val currentSet = _uiState.value.systemHookPackages.toMutableSet()
    if (enabled) currentSet.add(pkg) else currentSet.remove(pkg)
    settingsRepository.setSystemHookPackages(currentSet)
    _uiState.update { it.copy(systemHookPackages = currentSet) }

    // 如果模拟处于开启状态，立即刷新配置文件让新的 system_hook_packages 生效
    if (_uiState.value.isSpoofingActive) {
        viewModelScope.launch {
            // 只刷新坐标系映射与常驻设置字段（系统级模拟目标等由 patchConfig 自动刷新），不动位置与路线状态
            locationRepository.patchConfig { it.put("app_coordinate_systems", org.json.JSONObject(_uiState.value.appCoordinateSystems)) }
        }
    }
}

internal fun MainViewModel.getIgnoredVersion(): String = settingsRepository.getIgnoredVersion()

internal fun MainViewModel.setIgnoredVersion(version: String) {
    settingsRepository.setIgnoredVersion(version)
}

internal fun MainViewModel.setCheckBetaUpdates(enabled: Boolean) {
    settingsRepository.checkBetaUpdates = enabled
    _uiState.update { it.copy(checkBetaUpdates = enabled) }
}

internal fun MainViewModel.handleSpoofingIntent(intent: SpoofingIntent) {
    when (intent) {
        is SpoofingIntent.SetSaveDialogVisible -> _spoofingUiState.update {
            it.copy(
                showSaveDialog = intent.visible
            )
        }

        is SpoofingIntent.SetSavedLocationsVisible -> _spoofingUiState.update {
            it.copy(
                showSavedLocationsDialog = intent.visible
            )
        }

        is SpoofingIntent.SetMapTypeDialogVisible -> _spoofingUiState.update {
            it.copy(
                showMapTypeDialog = intent.visible
            )
        }

        is SpoofingIntent.SetCustomCoordDialogVisible -> _spoofingUiState.update {
            it.copy(
                showCustomCoordDialog = intent.visible
            )
        }

        is SpoofingIntent.SetStartSpoofingDialogVisible -> {
            // "有本地数据的 mock 项默认开启"的默认值逻辑已下沉到 StartSpoofingDialog 的本地副本
            // 初始值（remember 快照时按 canMock* 置开），打开弹窗不再改全局状态、不写
            // settingsRepository——取消（丢弃副本）即不留痕，点确认才经
            // commitSpoofingDialogOptions 批量落库。
            _spoofingUiState.update { it.copy(showStartSpoofingDialog = intent.visible) }
        }

        // 底部抽屉与搜索界面
        is SpoofingIntent.SetSearchActive -> _spoofingUiState.update {
            it.copy(
                isSearchActive = intent.active
            )
        }

        SpoofingIntent.HideSearchResults -> _spoofingUiState.update {
            it.copy(showSearchResults = false)
        }

        is SpoofingIntent.UpdateSearchQuery -> _spoofingUiState.update {
            it.copy(
                searchQuery = intent.query
            )
        }

        SpoofingIntent.HideSearchResults -> _spoofingUiState.update {
            it.copy(showSearchResults = false)
        }

        SpoofingIntent.ClearSearchResults -> _spoofingUiState.update {
            it.copy(
                searchResults = emptyList(),
                showSearchResults = false
            )
        }

        is SpoofingIntent.SetSearchResults -> _spoofingUiState.update {
            val query = intent.query.ifBlank { it.searchQuery }
            it.copy(
                searchResults = intent.results,
                showSearchResults = intent.show,
                cachedSearchQuery = if (intent.results.isNotEmpty()) query else it.cachedSearchQuery,
                cachedSearchAt = if (intent.results.isNotEmpty()) System.currentTimeMillis() else it.cachedSearchAt,
                // 记录结果所属的搜索模式，供缓存命中判定；未指定时保留旧值
                cachedSearchMode = if (intent.results.isNotEmpty()) intent.searchMode ?: it.cachedSearchMode else it.cachedSearchMode
            )
        }

        is SpoofingIntent.ConfirmMapPoint -> confirmMapPoint(
            intent.lat,
            intent.lng
        )

        is SpoofingIntent.MapPointMoved -> {
            val now = System.currentTimeMillis()
            if (now - lastMapMoveTime > 500) {
                lastMapMoveTime = now
                confirmMapPoint(intent.lat, intent.lng, isDragging = true)
            } else {
                mapMoveJob?.cancel()
                mapMoveJob = viewModelScope.launch {
                    delay(500 - (now - lastMapMoveTime))
                    lastMapMoveTime = System.currentTimeMillis()
                    confirmMapPoint(intent.lat, intent.lng, isDragging = true)
                }
            }
        }
    }
}
