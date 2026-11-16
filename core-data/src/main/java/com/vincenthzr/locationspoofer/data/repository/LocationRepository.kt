package com.vincenthzr.locationspoofer.data.repository

import android.content.Context
import android.location.LocationManager
import android.os.Build
import com.vincenthzr.locationspoofer.data.db.SavedRouteDao
import com.vincenthzr.locationspoofer.data.db.SavedRouteEntity
import com.vincenthzr.locationspoofer.data.model.RootSetupTestResult
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import com.vincenthzr.locationspoofer.utils.ConfigManager
import com.vincenthzr.locationspoofer.utils.LSPosedManager
import com.vincenthzr.locationspoofer.utils.RootManager
import com.vincenthzr.locationspoofer.utils.SettingsManager
import com.vincenthzr.locationspoofer.utils.SpoofMode
import org.json.JSONArray
import org.json.JSONObject

class LocationRepository(
    private val configManager: ConfigManager,
    private val rootManager: RootManager,
    private val lsposedManager: LSPosedManager,
    private val settingsManager: SettingsManager,
    private val savedRouteDao: SavedRouteDao,
    private val spoofingServiceController: SpoofingServiceController
) {
    /** 用户在设置里选择的 root 方案；解析失败（脏数据/尚未设置）时退回 AUTO */
    suspend fun checkRootAccess(): Boolean = rootManager.checkRootAccess()

    /** 检测 Root 权限与框架配置通道是否正常，返回完整诊断结果供设置页"测试"按钮展示 */
    suspend fun testRootSetup(): RootSetupTestResult = rootManager.testRootSetup()

    /** 强制停止目标 App，让它们下次启动时加载当前模块并订阅框架配置 */
    suspend fun forceStopApps(packages: List<String>) = rootManager.forceStopApps(packages)

    /**
     * 设备重启 / App 更新后的统一自愈入口：恢复 Root 后台运行权限，
     * 并在模拟定位此前处于开启状态时重新调用 startSpoofing() 发布完整配置。
     * 供 BootCompletedReceiver 和 MainViewModel.initialize() 共同复用，
     * 避免这段逻辑两处各写一份。
     */
    suspend fun recoverAfterBoot(context: Context): Boolean {
        val hasRoot = rootManager.checkRootAccess()

        if (settingsManager.isSpoofingActive) {
            // Root 模式下模拟由 system_server 的 Hook 心跳持续投递，不依赖本 App 进程存活；
            // App 进程死亡/更新后重新 startSpoofing() 会发布一份"定点 + 无路线 + 新 start_timestamp"
            // 的全新会话，把正在运行的路线模拟覆盖掉——目标 App 瞬间跳到 lastSpoofed 点
            //（真机复现 2026-11-16 21:48：重装 APK 后 MY_PACKAGE_REPLACED + 用户打开 App 各触发一次，
            // 路线推进位置 → 目标点 449.7m 跳变）。这里只确保前台保活服务在跑，不重写框架配置。
            if (!spoofingServiceController.isRunning) {
                val lastLat = settingsManager.lastSpoofedLat.toDoubleOrNull() ?: 0.0
                val lastLng = settingsManager.lastSpoofedLng.toDoubleOrNull() ?: 0.0
                if (lastLat != 0.0 && lastLng != 0.0) {
                    spoofingServiceController.startForeground(context, lastLat, lastLng, isMockMode())
                }
            }
        } else if (spoofingServiceController.isRunning) {
            stopSpoofing(context)
        }

        return hasRoot
    }

    fun isModuleActive(): Boolean = lsposedManager.isModuleActive()

    /** 当前是否走免 Root 模式，见 [SpoofMode] */
    fun isMockMode(): Boolean = SpoofMode.isMockMode(settingsManager)

    suspend fun startSpoofing(
        context: Context,
        lat: Double,
        lng: Double,
        simMode: String,
        simBearing: Float,
        startTime: Long,
        routePoints: List<RoutePoint>,
        isRouteMode: Boolean,
        appCoordinateSystems: Map<String, String>,
        wifiJson: String = "[]",
        cellJson: String = "[]",
        bluetoothJson: String = "[]",
        mockWifi: Boolean = true,
        mockCell: Boolean = true,
        mockBluetooth: Boolean = true,
        enableJitter: Boolean = true,
        speedMs: Double = 0.0,
        stopAtDestination: Boolean = false,
        enableStepSimulation: Boolean = true,
        stepCadenceSpm: Int = 165,
        isAutoCadence: Boolean = true
    ) {
        SpoofingState.isActive = true
        SpoofingState.latitude = lat
        SpoofingState.longitude = lng
        SpoofingState.startTimestamp = startTime
        SpoofingState.realismLevel = settingsManager.realismLevel
        SpoofingState.speedFluctuationPct = settingsManager.speedFluctuationPct
        SpoofingState.routeDistanceOffset = 0.0
        SpoofingState.simMode = simMode
        SpoofingState.simBearing = simBearing
        SpoofingState.wifiJson = wifiJson
        SpoofingState.cellJson = cellJson
        SpoofingState.bluetoothJson = bluetoothJson
        SpoofingState.routeJson = routePointsToJson(routePoints)
        SpoofingState.isRouteMode = isRouteMode
        SpoofingState.enableJitter = enableJitter

        // 与 stopSpoofing() 里的 revokeMockLocation() 对称：上一次停止模拟时会把
        // android:mock_location 重置为 default（用于避免被系统安全中心一直记录为"模拟中"），
        // 如果这里不重新授予，第二次开始模拟时该 AppOps 就会一直停留在 default，
        // 导致"模拟一次后关闭再开就再也无法模拟"。
        // 免 Root 模式这个权限由用户在开发者选项里选，不去碰 su
        if (!isMockMode()) rootManager.grantMockLocation()

        val alt = settingsManager.altitude.toDoubleOrNull() ?: 0.0
        val satCount = settingsManager.satelliteCount.toIntOrNull() ?: 20
        configManager.saveConfig(
            lat,
            lng,
            true,
            simMode,
            simBearing,
            startTime,
            routePoints,
            isRouteMode,
            SpoofingState.wifiJson,
            appCoordinateSystems,
            SpoofingState.cellJson,
            SpoofingState.bluetoothJson,
            mockWifi,
            mockCell,
            mockBluetooth,
            enableJitter,
            alt,
            satCount,
            speedMs,
            stopAtDestination,
            enableStepSimulation,
            stepCadenceSpm,
            isAutoCadence
        )

        spoofingServiceController.startForeground(context, lat, lng, isMockMode())

        // Root 模式下对系统级 Hook 的目标 App 施加后台保活豁免（deviceidle 白名单 + appops 后台运行
        // 允许 + active 桶）：目标切后台不被冻结器冻结/杀死，定位投递才不会因为 binder 缓冲无人消费
        // 而降频（SystemLocationServiceHooker 的冻结降频是兜底，不是首选）。免 Root 模式无 root
        // shell，跳过。
        if (!isMockMode()) {
            val targets = configManager.currentConfig()?.optJSONArray("system_hook_packages")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it, null) }
            }.orEmpty()
            if (targets.isNotEmpty()) {
                rootManager.applyTargetKeepAliveExemptions(targets)
            }
        }
    }

    suspend fun stopSpoofing(context: Context) {
        val mockMode = isMockMode()
        SpoofingState.isActive = false
        SpoofingState.latitude = 0.0
        SpoofingState.longitude = 0.0
        SpoofingState.wifiJson = "[]"
        SpoofingState.cellJson = "[]"
        SpoofingState.bluetoothJson = "[]"
        SpoofingState.routeJson = "[]"
        SpoofingState.isRouteMode = false
        configManager.saveConfig(0.0, 0.0, false)

        // 1. 撤销免 Root 模式登记的测试定位源。放在这里而不只靠服务：进程被杀后服务不在了，定位源还会残留
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm != null) {
            val providers = buildList {
                add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            }
            for (provider in providers) {
                runCatching { lm.setTestProviderEnabled(provider, false) }
                runCatching { lm.removeTestProvider(provider) }
            }
        }

        // 2. 停止前台模拟服务
        spoofingServiceController.stop(context)

        // 3. 彻底重置系统的 mock_location 状态，防止被澎湃OS/系统安全中心记录为模拟中。
        // 免 Root 模式不能重置：这个权限就是用户在开发者选项里选的"模拟位置信息应用"，重置等于取消选择
        if (!mockMode) rootManager.revokeMockLocation()
    }

    val isFloatingJoystickShowing: Boolean get() = spoofingServiceController.isFloatingJoystickShowing

    /** 最近一次发布的完整配置（含路线几何/速度/模式），UI 恢复路线会话显示用；无会话时为 null */
    fun currentConfig(): org.json.JSONObject? = configManager.currentConfig()

    fun setFloatingJoystickVisible(context: Context, visible: Boolean) =
        spoofingServiceController.setFloatingJoystickVisible(context, visible)

    /** 只改配置里的部分字段，见 [ConfigManager.patchConfig] */
    suspend fun patchConfig(mutate: (JSONObject) -> Unit): Boolean = configManager.patchConfig(mutate)

    /** 系统进程读取的配置写入失败事件，界面据此提示用户 */
    val configWriteFailures get() = configManager.writeFailures

    /** 路线 / 摇杆移动过程中刷新周边 Wi-Fi、基站、蓝牙数据，不改动位置和运动状态 */
    suspend fun updateEnvironment(wifiJson: String, cellJson: String, bluetoothJson: String) {
        SpoofingState.wifiJson = wifiJson
        SpoofingState.cellJson = cellJson
        SpoofingState.bluetoothJson = bluetoothJson
        configManager.patchConfig { configManager.putEnvironment(it, wifiJson, cellJson, bluetoothJson) }
    }

    suspend fun updateConfig(
        lat: Double,
        lng: Double,
        simMode: String,
        simBearing: Float,
        startTime: Long,
        routePoints: List<RoutePoint>,
        isRouteMode: Boolean,
        appCoordinateSystems: Map<String, String>,
        wifiJson: String = SpoofingState.wifiJson,
        cellJson: String = SpoofingState.cellJson,
        bluetoothJson: String = SpoofingState.bluetoothJson,
        mockWifi: Boolean = true,
        mockCell: Boolean = true,
        mockBluetooth: Boolean = true,
        enableJitter: Boolean = true,
        speedMs: Double = 0.0,
        stopAtDestination: Boolean = false,
        enableStepSimulation: Boolean = true,
        stepCadenceSpm: Int = 165,
        isAutoCadence: Boolean = true
    ) {
        SpoofingState.latitude = lat
        SpoofingState.longitude = lng
        SpoofingState.startTimestamp = startTime
        SpoofingState.simMode = simMode
        SpoofingState.simBearing = simBearing
        SpoofingState.routeJson = routePointsToJson(routePoints)
        SpoofingState.isRouteMode = isRouteMode
        SpoofingState.wifiJson = wifiJson
        SpoofingState.cellJson = cellJson
        SpoofingState.bluetoothJson = bluetoothJson
        SpoofingState.enableJitter = enableJitter
        val alt = settingsManager.altitude.toDoubleOrNull() ?: 0.0
        val satCount = settingsManager.satelliteCount.toIntOrNull() ?: 20
        configManager.saveConfig(
            lat,
            lng,
            true,
            simMode,
            simBearing,
            startTime,
            routePoints,
            isRouteMode,
            SpoofingState.wifiJson,
            appCoordinateSystems,
            SpoofingState.cellJson,
            SpoofingState.bluetoothJson,
            mockWifi,
            mockCell,
            mockBluetooth,
            enableJitter,
            alt,
            satCount,
            speedMs,
            stopAtDestination,
            enableStepSimulation,
            stepCadenceSpm,
            isAutoCadence
        )
    }

    private fun routePointsToJson(points: List<RoutePoint>): String {
        val arr = JSONArray()
        points.forEach { p ->
            arr.put(JSONObject().apply {
                put("lat", p.lat)
                put("lng", p.lng)
            })
        }
        return arr.toString()
    }

    fun getSavedRoutes(): kotlinx.coroutines.flow.Flow<List<SavedRouteEntity>> {
        return savedRouteDao.getAllSavedRoutes()
    }

    suspend fun getAllSavedRoutesList(): List<SavedRouteEntity> {
        return savedRouteDao.getAllSavedRoutesList()
    }

    suspend fun insertSavedRoute(name: String, points: List<RoutePoint>) {
        val pointsJson = routePointsToJson(points)
        savedRouteDao.insertSavedRoute(
            SavedRouteEntity(
                name = name,
                pointsJson = pointsJson
            )
        )
    }

    suspend fun insertSavedRouteEntity(route: SavedRouteEntity) {
        savedRouteDao.insertSavedRoute(route)
    }

    suspend fun deleteSavedRoute(route: SavedRouteEntity) {
        savedRouteDao.deleteSavedRoute(route)
    }
}
