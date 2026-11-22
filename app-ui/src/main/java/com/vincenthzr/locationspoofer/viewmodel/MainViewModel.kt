package com.vincenthzr.locationspoofer.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.data.db.CompleteLocation
import com.vincenthzr.locationspoofer.data.db.EnvironmentDao
import com.vincenthzr.locationspoofer.data.db.LocationRecord
import com.vincenthzr.locationspoofer.data.model.AppState
import com.vincenthzr.locationspoofer.data.model.AppMapType
import com.vincenthzr.locationspoofer.data.model.MapEngine
import com.vincenthzr.locationspoofer.data.motion.MotionController
import com.vincenthzr.locationspoofer.data.repository.LocationRepository
import com.vincenthzr.locationspoofer.data.repository.SettingsRepository
import com.vincenthzr.locationspoofer.data.repository.WifiRepository
import com.vincenthzr.locationspoofer.ui.screen.spoofing.SpoofingUiState
import com.vincenthzr.locationspoofer.utils.EnvironmentScanner
import com.vincenthzr.locationspoofer.utils.LSPosedManager
import com.vincenthzr.locationspoofer.utils.OpenCellIdClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn

sealed interface FavoriteToggleResult {
    data class Added(val name: String) : FavoriteToggleResult
    data class Removed(val name: String) : FavoriteToggleResult
    data object Failed : FavoriteToggleResult
}

class MainViewModel(
    internal val locationRepository: LocationRepository,
    internal val settingsRepository: SettingsRepository,
    internal val lsposedManager: LSPosedManager,
    internal val environmentScanner: EnvironmentScanner,
    internal val environmentDao: EnvironmentDao,
    internal val wifiRepository: WifiRepository,
    internal val opencellidClient: OpenCellIdClient,
    internal val motionController: MotionController,
    internal val realLocationHandoff: RealLocationHandoff,
    internal val context: Context
) : ViewModel() {
    internal var lastMapMoveTime = 0L
    internal var mapMoveJob: Job? = null
    internal var gaitRecordingJob: Job? = null
    internal var mockCapabilitiesJob: Job? = null
    internal var environmentUpdateJob: Job? = null
    /** startSpoofing 的启动协程；stopSpoofing 先 cancel 再写停止配置，避免迟到的启动覆盖停止 */
    internal var startSpoofingJob: Job? = null
    /** 路线拉取协程；stopRoutePlanning/stopSpoofing 保存并 cancel，防止停止后回调继续写状态 */
    internal var fetchRouteJob: Job? = null
    /** 路线启动协程（B18-X2）：环境读取/startSpoofing/onRouteStarted 等收尾仍在异步执行，
     *  停止时 cancel 掉，并在恢复后复查 stage，防止"停止后迟到启动"重新登记路线会话 */
    internal var routeStartJob: Job? = null

    val collectionRoutes = environmentDao.observeCollectionRoutes().distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // B23-F3：不再全库常驻 CompleteLocation 设备图（旧 observeAllCompleteLocations Eagerly 在大库下
    // 每次失效全表重建四组 @Relation）。改为主键窗口装载（默认 500 条独立点位，含设备图），
    // 失效重装成本被窗口限定；设备图按需消费方走 environmentDao.getCompleteLocationById。
    val environmentLocations: StateFlow<List<CompleteLocation>> = environmentDao
        .observeStandaloneCompleteLocationsWindow()
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 独立点位主记录行 Flow（B23-F3）：只需坐标的消费方（地图覆盖层等）用它，失效只重跑一条轻量 SELECT * */
    val environmentRecords: StateFlow<List<LocationRecord>> = environmentDao
        .observeStandaloneLocationRecords()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    internal val _uiState = MutableStateFlow(
        AppState(
            mapType = try {
                AppMapType.valueOf(settingsRepository.getMapType())
            } catch (e: Exception) {
                AppMapType.NORMAL
            },
            mapEngine = try {
                MapEngine.valueOf(settingsRepository.getMapEngine())
            } catch (e: Exception) {
                MapEngine.AUTO
            },
            // Key 一开始就读进来："自动"模式要靠它决定第一帧显示哪家地图，不能等异步初始化
            amapApiKey = settingsRepository.getAmapApiKey(),
            baiduApiKey = settingsRepository.getBaiduApiKey(),
            baiduCustomStyleId = settingsRepository.getBaiduCustomStyleId(),
            googleApiKey = settingsRepository.getGoogleApiKey(),
            useGaitTemplate = settingsRepository.useGaitTemplate,
            keepLastMapPosition = settingsRepository.keepLastMapPosition,
            // 主题也要一开始就读进来，否则第一帧的深浅色和缩放都是错的
            themeMode = settingsRepository.themeMode,
            floatingBottomBar = settingsRepository.floatingBottomBar,
            liquidGlass = settingsRepository.liquidGlass,
            liquidGlassStrength = settingsRepository.liquidGlassStrength,
            adaptiveScale = settingsRepository.adaptiveScale,
            pageScale = settingsRepository.pageScale,
            predictiveBack = settingsRepository.predictiveBack,
            hideFromRecents = settingsRepository.hideFromRecents,
            currentLanguage = settingsRepository.getLanguage(),
            isLanguageSet = settingsRepository.isLanguageSet()
            // 其余设置项不在构造期同步读取：本 ViewModel 由 Koin 在 MainActivity.onCreate
            // 主线程实例化，而 getSavedLocations() 要整表解析 saved_locations 的 JSONArray
            // （每条收藏还携带 wifi/cell/bluetooth 三个长 JSON 串，解析量随收藏数线性增长），
            // appCoordinateSystems/systemHookPackages 同为 JSON 解析——收藏多或存储慢时直接
            // 拖慢首帧。这些项（收藏/坐标系映射/Hook 包名/模拟开关/海拔卫星数/token/真实度/
            // 步态模板等）改由 initialize() 里 Dispatchers.IO 上的 hydrateDeferredSettings()
            // 异步回填，这里只保留 AppState 的安全默认值（savedLocations=emptyList()，
            // 与 savedRoutes 现状一致）
        )
    )
    val uiState: StateFlow<AppState> = _uiState.asStateFlow()

    internal val _spoofingUiState =
        MutableStateFlow(SpoofingUiState())
    val spoofingUiState: StateFlow<SpoofingUiState> =
        _spoofingUiState.asStateFlow()

    internal var continuousScanJob: Job? = null

    init {
        initialize()
    }

    data class ClusterData(
        val center: LocationRecord,
        var count: Int,
        var hasWifi: Boolean,
        var hasBluetooth: Boolean,
        var hasCell: Boolean
    )

    internal var pinnedLocationRecordId: Long? = null

    internal val favoriteToggleMutex = kotlinx.coroutines.sync.Mutex()

    internal var lastEnvironmentRouteId: Long? = null
    internal var lastDbQueryLat: Double = 0.0
    internal var lastDbQueryLng: Double = 0.0
}
