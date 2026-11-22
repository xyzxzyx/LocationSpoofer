package com.vincenthzr.locationspoofer.ui.screen.tabs

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import com.vincenthzr.locationspoofer.ui.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vincenthzr.locationspoofer.data.model.effectiveMapEngine
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.data.model.AppState
import com.vincenthzr.locationspoofer.data.model.SearchMode
import com.vincenthzr.locationspoofer.ui.components.LOCATE_ME_ZOOM
import com.vincenthzr.locationspoofer.ui.components.AppMapController
import com.vincenthzr.locationspoofer.ui.components.LocalEnvironmentDataDialog
import com.vincenthzr.locationspoofer.ui.screen.*
import com.vincenthzr.locationspoofer.ui.screen.spoofing.SpoofingIntent
import com.vincenthzr.locationspoofer.ui.theme.AccentBlue
import com.vincenthzr.locationspoofer.ui.theme.noRippleClickable
import com.vincenthzr.locationspoofer.viewmodel.FavoriteToggleResult
import com.vincenthzr.locationspoofer.viewmodel.MainViewModel
import com.vincenthzr.locationspoofer.viewmodel.ManageDataViewModel
import com.vincenthzr.locationspoofer.viewmodel.commitSpoofingDialogOptions
import com.vincenthzr.locationspoofer.viewmodel.fetchCurrentLocation
import com.vincenthzr.locationspoofer.viewmodel.handleSpoofingIntent
import com.vincenthzr.locationspoofer.viewmodel.importEnvironmentData
import com.vincenthzr.locationspoofer.viewmodel.isDomesticEnvironment
import com.vincenthzr.locationspoofer.viewmodel.loadSavedLocation
import com.vincenthzr.locationspoofer.viewmodel.performLocalSearch
import com.vincenthzr.locationspoofer.viewmodel.removeSavedLocation
import com.vincenthzr.locationspoofer.viewmodel.saveCurrentLocation
import com.vincenthzr.locationspoofer.viewmodel.selectCollectedRoute
import com.vincenthzr.locationspoofer.viewmodel.selectCollectedLocation
import com.vincenthzr.locationspoofer.viewmodel.setMapEngine
import com.vincenthzr.locationspoofer.viewmodel.setMapType
import com.vincenthzr.locationspoofer.viewmodel.setSearchMode
import com.vincenthzr.locationspoofer.viewmodel.startSpoofing
import com.vincenthzr.locationspoofer.viewmodel.stopSpoofing
import com.vincenthzr.locationspoofer.viewmodel.toggleCollectedLocationFavorite
import com.vincenthzr.locationspoofer.viewmodel.updateLatitude
import com.vincenthzr.locationspoofer.viewmodel.updateLongitude
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import com.vincenthzr.locationspoofer.ui.screen.tabs.location.*
import java.util.Locale

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun LocationTab(
    viewModel: MainViewModel,
    uiState: AppState,
    mapController: AppMapController?,
    tabBarHeight: Dp = 90.dp,
    manageDataViewModel: ManageDataViewModel = koinViewModel(),
    onCollectionRouteSelected: () -> Unit = {}
) {
    val context = LocalContext.current
    // hoist 到组合期读取（lint: LocalContextGetResourceValueCall），回调里直接用
    val importMergeSuccessText = stringResource(R.string.import_merge_success)
    val importParseFailedText = stringResource(R.string.import_parse_failed)
    val keyRestartHintText = stringResource(R.string.restart_required_hint)
    val favoriteFailedText = stringResource(R.string.favorite_failed)
    // 带动态参数的格式串：hoist 模板后在回调里 .format(...)
    val locatedToSavedPointTemplate = stringResource(R.string.located_to_saved_point)
    val pinnedCollectedToastTemplate = stringResource(R.string.pinned_collected_location_toast)
    val favoritedToastTemplate = stringResource(R.string.favorited_toast)
    val unfavoritedToastTemplate = stringResource(R.string.unfavorited_toast)
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val spoofingUiState by viewModel.spoofingUiState.collectAsState()
    val isDark = isAppInDarkTheme()
    val coroutineScope = rememberCoroutineScope()
    val searchFocusRequester = remember { FocusRequester() }
    val isSearching = spoofingUiState.isSearchActive
    val onIntent = { intent: SpoofingIntent -> viewModel.handleSpoofingIntent(intent) }
    val searchCacheDurationMs = 30_000L
    var searchBounds by remember { mutableStateOf(Rect.Zero) }
    var searchResultBounds by remember { mutableStateOf(Rect.Zero) }
    var showLocalDataDialog by remember { mutableStateOf(false) }

    // 在页面顶层持久记录测量高度，绝不随搜索页面切换而重置为 0，彻底消除返回时“先回高位再跳动”的测量延迟
    var persistentSavedCardHeightPx by remember { mutableIntStateOf(0) }
    var persistentCoordCardHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current

    val savedCardHeightDp = if (persistentSavedCardHeightPx > 0) {
        with(density) { persistentSavedCardHeightPx.toDp() }
    } else {
        180.dp
    }

    val coordCardHeightDp = if (persistentCoordCardHeightPx > 0) {
        with(density) { persistentCoordCardHeightPx.toDp() }
    } else {
        210.dp
    }

    var panelState by remember {
        mutableStateOf(
            if (uiState.isSpoofingActive) LocationPanelState.COLLAPSED else LocationPanelState.DEFAULT
        )
    }

    LaunchedEffect(uiState.isSpoofingActive) {
        if (uiState.isSpoofingActive) {
            panelState = LocationPanelState.COLLAPSED
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            // 按成败分别提示（B14-F1 第三份/B17-F1）：pkg==null 或落库异常时不再弹"导入合并成功"；
            // 导入改写了 Google Key 时补发重启提示（Places 仅进程启动期初始化，B21-F1）
            viewModel.importEnvironmentData(it) { success, googleKeyChanged ->
                Toast.makeText(
                    context,
                    if (success) importMergeSuccessText else importParseFailedText,
                    Toast.LENGTH_SHORT
                ).show()
                if (success && googleKeyChanged) {
                    Toast.makeText(
                        context,
                        keyRestartHintText,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    val submitSearch: () -> Unit = {
        focusManager.clearFocus()
        keyboardController?.hide()
        val now = System.currentTimeMillis()
        // 发起请求前捕获本次关键字与模式，回调只关联本次请求（丢弃过期响应）
        val requestKeyword = spoofingUiState.searchQuery
        val requestMode = uiState.searchMode
        val hasRecentSearchCache =
            spoofingUiState.searchResults.isNotEmpty() &&
                    spoofingUiState.cachedSearchQuery == requestKeyword &&
                    // 缓存命中要求 searchMode 一致：LOCAL 与 POI 结果不共用一份缓存
                    spoofingUiState.cachedSearchMode == requestMode &&
                    now - spoofingUiState.cachedSearchAt <= searchCacheDurationMs

        if (hasRecentSearchCache) {
            onIntent(
                SpoofingIntent.SetSearchResults(
                    results = spoofingUiState.searchResults,
                    show = true,
                    query = requestKeyword,
                    searchMode = requestMode
                )
            )
        } else if (uiState.searchMode == SearchMode.LOCAL) {
            coroutineScope.launch {
                val results = viewModel.performLocalSearch()
                // 只接收本次请求的结果：关键字已被改写或搜索模式已切换时丢弃过期响应
                if (spoofingUiState.searchQuery == requestKeyword && uiState.searchMode == requestMode) {
                    onIntent(
                        SpoofingIntent.SetSearchResults(
                            results = results,
                            show = true,
                            query = requestKeyword,
                            searchMode = requestMode
                        )
                    )
                }
            }
        } else if (requestKeyword.isNotBlank()) {
            performPoiSearch(
                context = context,
                mapEngine = uiState.effectiveMapEngine,
                keyword = requestKeyword,
                isDomestic = viewModel.isDomesticEnvironment()
            ) { results, requestKeywordOfResponse ->
                // 只接收本次请求的结果：回调带回了请求关键字，关键字已被改写或搜索模式已切换时丢弃过期响应
                val fresh = spoofingUiState.searchQuery == requestKeywordOfResponse && uiState.searchMode == requestMode
                if (fresh) {
                    onIntent(
                        SpoofingIntent.SetSearchResults(
                            results = results,
                            show = true,
                            query = requestKeyword,
                            searchMode = requestMode
                        )
                    )
                }
            }
        }
    }

    LaunchedEffect(isSearching) {
        if (isSearching) {
            searchFocusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    BackHandler(enabled = isSearching) {
        focusManager.clearFocus()
        keyboardController?.hide()
        onIntent(SpoofingIntent.SetSearchActive(false))
    }

    // 悬浮卡片避让底部控制栏高度：
    // COLLAPSED（仅搜索）：避让搜索框，停留在 tabBarHeight + 74dp
    // DEFAULT（展示坐标卡片）：避让坐标卡片与搜索框顶部，停留在 tabBarHeight + coordCardHeightDp + 82dp
    // EXPANDED（完全展开收藏卡片）：保持 DEFAULT 状态高度，无需进一步顶至屏幕最上方
    val rawFabBottomPadding by animateDpAsState(
        targetValue = when (panelState) {
            LocationPanelState.EXPANDED -> tabBarHeight + coordCardHeightDp + 82.dp
            LocationPanelState.DEFAULT -> tabBarHeight + coordCardHeightDp + 82.dp
            LocationPanelState.COLLAPSED -> tabBarHeight + 74.dp
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "location_fab_bottom_padding"
    )
    val fabBottomPadding = rawFabBottomPadding.coerceAtLeast(0.dp)

    SharedTransitionLayout {
        AnimatedContent(
            targetState = isSearching,
            transitionSpec = {
                androidx.compose.animation.EnterTransition.None togetherWith
                        androidx.compose.animation.ExitTransition.None
            },
            label = "location_search_transition"
        ) content@{ searchActive ->
            val searchModifier = Modifier
                .sharedElement(
                    sharedContentState = rememberSharedContentState(key = "location_search_bar"),
                    animatedVisibilityScope = this@content,
                    boundsTransform = { initialBounds, targetBounds ->
                        val isTopSearchTransition = (initialBounds.top < 350f && targetBounds.top > 350f) ||
                                (initialBounds.top > 350f && targetBounds.top < 350f)
                        if (isTopSearchTransition) {
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        } else {
                            snap()
                        }
                    }
                )
                .onGloballyPositioned { searchBounds = it.boundsInRoot() }

            Box(modifier = Modifier.fillMaxSize()) {
                // 悬浮功能按钮（主动避让底部面板，在面板高度变化时平滑跟随）
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = fabBottomPadding),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.End
                ) {
                    MapControlButton(
                        icon = Icons.Rounded.MyLocation,
                        onClick = {
                            viewModel.fetchCurrentLocation(context) { lat, lng ->
                                mapController?.animateCamera(lat, lng, LOCATE_ME_ZOOM)
                            }
                        }
                    )
                    MapControlButton(
                        icon = Icons.Rounded.Layers,
                        onClick = {
                            onIntent(SpoofingIntent.SetMapTypeDialogVisible(true))
                        }
                    )
                    MapControlButton(
                        icon = Icons.Rounded.Star,
                        onClick = {
                            onIntent(SpoofingIntent.SetSavedLocationsVisible(true))
                        }
                    )
                    MapControlButton(
                        icon = Icons.Rounded.Storage,
                        onClick = {
                            showLocalDataDialog = true
                        }
                    )
                }

                LocationControlPanel(
                    modifier = Modifier.align(Alignment.BottomCenter),
                    uiState = uiState,
                    isDark = isDark,
                    panelState = panelState,
                    onPanelStateChange = { panelState = it },
                    viewModel = viewModel,
                    tabBarHeight = tabBarHeight,
                    savedCardHeightDp = savedCardHeightDp,
                    coordCardHeightDp = coordCardHeightDp,
                    onSavedCardHeightMeasured = { persistentSavedCardHeightPx = it },
                    onCoordCardHeightMeasured = { persistentCoordCardHeightPx = it },
                    onSaveClick = { onIntent(SpoofingIntent.SetSaveDialogVisible(true)) },
                    onCustomClick = { onIntent(SpoofingIntent.SetCustomCoordDialogVisible(true)) },
                    onStartFixedSpoofing = {
                        onIntent(SpoofingIntent.SetStartSpoofingDialogVisible(true))
                    },
                    onStopSpoofing = { viewModel.stopSpoofing() },
                    onSelectSavedLocation = { location ->
                        viewModel.loadSavedLocation(location)
                        mapController?.animateCamera(location.lat, location.lng, 17.5f)
                        Toast.makeText(
                            context,
                            locatedToSavedPointTemplate.format(location.name),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onDeleteSavedLocation = { location ->
                        viewModel.removeSavedLocation(location)
                    },
                    onOpenManageSavedLocations = {
                        onIntent(SpoofingIntent.SetSavedLocationsVisible(true))
                    },
                    searchBar = { barModifier ->
                        if (!searchActive) {
                            HomeSearchBar(
                                query = spoofingUiState.searchQuery,
                                searchMode = uiState.searchMode,
                                onSearchModeChange = viewModel::setSearchMode,
                                onQueryChange = { onIntent(SpoofingIntent.UpdateSearchQuery(it)) },
                                onSearch = submitSearch,
                                onFocus = { onIntent(SpoofingIntent.SetSearchActive(true)) },
                                modifier = searchModifier.then(barModifier),
                                focusRequester = searchFocusRequester
                            )
                        } else {
                            // 保持占位高度与尺寸结构恒定，绝不在全屏搜索返回时发生二次重构与停顿
                            Spacer(modifier = barModifier.height(52.dp))
                        }
                    }
                )

                if (searchActive && spoofingUiState.showSearchResults) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(searchBounds, searchResultBounds) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val up = waitForUpOrCancellation()
                                    if (up != null &&
                                        (up.position - down.position).getDistance() < viewConfiguration.touchSlop &&
                                        !searchBounds.contains(up.position) &&
                                        !searchResultBounds.contains(up.position)
                                    ) {
                                        onIntent(SpoofingIntent.HideSearchResults)
                                    }
                                }
                            }
                    )
                }

                if (searchActive) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(top = 8.dp)
                    ) {
                        HomeSearchBar(
                            query = spoofingUiState.searchQuery,
                            searchMode = uiState.searchMode,
                            onSearchModeChange = viewModel::setSearchMode,
                            onQueryChange = { onIntent(SpoofingIntent.UpdateSearchQuery(it)) },
                            onSearch = submitSearch,
                            onFocus = { onIntent(SpoofingIntent.SetSearchActive(true)) },
                            modifier = searchModifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp),
                            focusRequester = searchFocusRequester
                        )

                        AnimatedVisibility(
                            visible = spoofingUiState.showSearchResults && spoofingUiState.searchResults.isNotEmpty(),
                            enter = fadeIn(tween(160)) + expandVertically(tween(220)),
                            exit = fadeOut(tween(120)) + shrinkVertically(tween(160))
                        ) {
                            Card(
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                elevation = CardDefaults.cardElevation(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                                    .onGloballyPositioned { searchResultBounds = it.boundsInRoot() }
                            ) {
                                LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                                    items(spoofingUiState.searchResults) { poi ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .noRippleClickable {
                                                    viewModel.updateLatitude(poi.lat.toString())
                                                    viewModel.updateLongitude(poi.lng.toString())
                                                    mapController?.animateCamera(
                                                        poi.lat,
                                                        poi.lng,
                                                        17.5f
                                                    )
                                                    onIntent(SpoofingIntent.HideSearchResults)
                                                    onIntent(SpoofingIntent.SetSearchActive(false))
                                                }
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(36.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(AccentBlue.copy(alpha = 0.12f)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    Icons.Rounded.Place,
                                                    null,
                                                    tint = AccentBlue,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                            Spacer(Modifier.width(12.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    poi.title,
                                                    fontWeight = FontWeight.Medium,
                                                    fontSize = 14.sp,
                                                    color = MaterialTheme.colorScheme.onBackground
                                                )
                                                Text(
                                                    poi.snippet,
                                                    fontSize = 11.5.sp,
                                                    color = MaterialTheme.colorScheme.onBackground.copy(
                                                        alpha = 0.6f
                                                    )
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showLocalDataDialog) {
        val manageDataUiState by manageDataViewModel.uiState.collectAsState()
        LocalEnvironmentDataDialog(
            dataList = manageDataUiState.dataList,
            collectionRoutes = manageDataUiState.collectionRoutes,
            onSelectRoute = { route ->
                viewModel.selectCollectedRoute(route.route.id)
                onCollectionRouteSelected()
                showLocalDataDialog = false
            },
            isLoading = manageDataUiState.isLoading,
            savedLocations = uiState.savedLocations,
            onSelectPoint = { item ->
                val lat = item.location.lat
                val lng = item.location.lng
                viewModel.selectCollectedLocation(item.location.id)
                mapController?.animateCamera(lat, lng, 17.5f)
                val label = when {
                    item.location.remark.isNotBlank() -> item.location.remark
                    item.location.placeName.isNotBlank() -> item.location.placeName
                    else -> "(${String.format(Locale.US, "%.5f", lat)}, ${
                        String.format(
                            Locale.US,
                            "%.5f",
                            lng
                        )
                    })"
                }
                Toast.makeText(
                    context,
                    pinnedCollectedToastTemplate.format(label),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onFavorite = { item ->
                viewModel.toggleCollectedLocationFavorite(item.location.id) { result ->
                    val message = when (result) {
                        is FavoriteToggleResult.Added -> favoritedToastTemplate.format(
                            result.name
                        )

                        is FavoriteToggleResult.Removed -> unfavoritedToastTemplate.format(
                            result.name
                        )

                        FavoriteToggleResult.Failed -> favoriteFailedText
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
            onImportClick = {
                importLauncher.launch(arrayOf("application/json", "*/*"))
            },
            onDismiss = { showLocalDataDialog = false }
        )
    }

    if (spoofingUiState.showSavedLocationsDialog) {
        SavedLocationsDialog(
            savedLocations = uiState.savedLocations,
            onDismiss = { onIntent(SpoofingIntent.SetSavedLocationsVisible(false)) },
            onSelect = { location ->
                viewModel.loadSavedLocation(location)
                mapController?.animateCamera(location.lat, location.lng, 17.5f)
                onIntent(SpoofingIntent.SetSavedLocationsVisible(false))
                Toast.makeText(
                    context,
                    locatedToSavedPointTemplate.format(location.name),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onDelete = viewModel::removeSavedLocation
        )
    }

    if (spoofingUiState.showSaveDialog) {
        SaveNameDialog(
            title = stringResource(R.string.save_current_location),
            isDark = isDark,
            onConfirm = { name ->
                viewModel.saveCurrentLocation(name)
                onIntent(SpoofingIntent.SetSaveDialogVisible(false))
            },
            onDismiss = { onIntent(SpoofingIntent.SetSaveDialogVisible(false)) }
        )
    }

    if (spoofingUiState.showStartSpoofingDialog) {
        StartSpoofingDialog(
            uiState = uiState,
            isDark = isDark,
            onDismiss = { onIntent(SpoofingIntent.SetStartSpoofingDialogVisible(false)) },
            onConfirm = {
                viewModel.startSpoofing()
                onIntent(SpoofingIntent.SetStartSpoofingDialogVisible(false))
            },
            // 弹窗内开关/输入只改本地副本；点"开始模拟"才经这里批量落库
            onConfirmOptions = { options ->
                viewModel.commitSpoofingDialogOptions(
                    mockWifi = options.mockWifi,
                    mockCell = options.mockCell,
                    mockBluetooth = options.mockBluetooth,
                    enableJitter = options.enableJitter,
                    restartAppsOnSpoof = options.restartAppsOnSpoof,
                    altitude = options.altitudeInput,
                    altitudeVariationM = options.altitudeVariationM,
                    satelliteCount = options.satelliteCountInput
                )
            }
        )
    }

    if (spoofingUiState.showCustomCoordDialog) {
        // 弹窗内部已做有限数与 ±90/±180 校验；这里只在合法时写输入框并动镜头
        CustomCoordinateDialog(
            initialLat = uiState.latitudeInput,
            initialLng = uiState.longitudeInput,
            isDark = isDark,
            onDismiss = { onIntent(SpoofingIntent.SetCustomCoordDialogVisible(false)) },
            onConfirm = { lat, lng ->
                val latVal = lat.toDoubleOrNull()?.takeIf { it.isFinite() && it in -90.0..90.0 }
                val lngVal = lng.toDoubleOrNull()?.takeIf { it.isFinite() && it in -180.0..180.0 }
                if (latVal != null && lngVal != null) {
                    viewModel.updateLatitude(lat)
                    viewModel.updateLongitude(lng)
                    mapController?.animateCamera(latVal, lngVal, 17.5f)
                    onIntent(SpoofingIntent.SetCustomCoordDialogVisible(false))
                }
                // 非法输入不关闭弹窗、不 animateCamera，由弹窗就地提示
            }
        )
    }

    if (spoofingUiState.showMapTypeDialog) {
        com.vincenthzr.locationspoofer.ui.components.MapTypeDialog(
            currentMapType = uiState.mapType,
            onMapTypeSelected = viewModel::setMapType,
            currentMapEngine = uiState.mapEngine,
            onMapEngineSelected = viewModel::setMapEngine,
            onDismiss = { onIntent(SpoofingIntent.SetMapTypeDialogVisible(false)) }
        )
    }
}
