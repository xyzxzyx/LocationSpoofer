package com.vincenthzr.locationspoofer.ui.screen

import com.vincenthzr.locationspoofer.ui.components.AlertDialog
import com.vincenthzr.locationspoofer.ui.components.Dialog
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.vincenthzr.locationspoofer.data.model.effectiveMapEngine
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.data.db.CompleteLocation
import com.vincenthzr.locationspoofer.ui.components.AppMapController
import com.vincenthzr.locationspoofer.ui.components.AppMapView
import com.vincenthzr.locationspoofer.ui.screen.managedata.ModernEditDataDialog
import com.vincenthzr.locationspoofer.ui.screen.managedata.SwipeableDataListItem
import com.vincenthzr.locationspoofer.ui.theme.AccentBlue
import com.vincenthzr.locationspoofer.ui.theme.AccentGreen
import com.vincenthzr.locationspoofer.ui.theme.AppColors
import com.vincenthzr.locationspoofer.ui.theme.noRippleClickable
import com.vincenthzr.locationspoofer.ui.components.MapCoverageHelper
import com.vincenthzr.locationspoofer.viewmodel.FavoriteToggleResult
import com.vincenthzr.locationspoofer.viewmodel.MainViewModel
import com.vincenthzr.locationspoofer.viewmodel.ManageDataViewModel
import com.vincenthzr.locationspoofer.viewmodel.isDomesticEnvironment
import com.vincenthzr.locationspoofer.data.model.geometry
import com.vincenthzr.locationspoofer.viewmodel.selectCollectedRoute
import com.vincenthzr.locationspoofer.viewmodel.saveCollectionRouteInfo
import com.vincenthzr.locationspoofer.viewmodel.deleteCollectedRoute
import com.vincenthzr.locationspoofer.viewmodel.selectCollectedLocation
import com.vincenthzr.locationspoofer.viewmodel.selectCollectedLocationValues
import com.vincenthzr.locationspoofer.viewmodel.removeFavoriteBySourceLocationId
import com.vincenthzr.locationspoofer.viewmodel.syncFavoriteCoordinateIfExists
import com.vincenthzr.locationspoofer.viewmodel.toggleCollectedLocationFavorite
import org.koin.androidx.compose.koinViewModel
import java.util.Locale

@Composable
fun ManageDataScreen(
    viewModel: MainViewModel,
    uiState: com.vincenthzr.locationspoofer.data.model.AppState,
    isDark: Boolean,
    onClose: () -> Unit,
    manageDataViewModel: ManageDataViewModel = koinViewModel()
) {
    val context = LocalContext.current
    // hoist 到组合期读取（lint: LocalContextGetResourceValueCall），回调里直接用
    val favoriteFailedText = stringResource(R.string.favorite_failed)
    // 带动态参数的格式串：hoist 模板后在回调里 .format(...)
    val favoritedToastTemplate = stringResource(R.string.favorited_toast)
    val unfavoritedToastTemplate = stringResource(R.string.unfavorited_toast)
    var mapController by remember { mutableStateOf<AppMapController?>(null) }
    var editingItem by remember { mutableStateOf<CompleteLocation?>(null) }
    var itemToDelete by remember { mutableStateOf<CompleteLocation?>(null) }

    val manageDataUiState by manageDataViewModel.uiState.collectAsState()
    val dataList = manageDataUiState.dataList
    val collectionRoutes = manageDataUiState.collectionRoutes
    var editingRoute by remember { mutableStateOf<com.vincenthzr.locationspoofer.data.db.CollectionRouteRecord?>(null) }
    var deletingRoute by remember { mutableStateOf<com.vincenthzr.locationspoofer.data.db.CollectionRouteRecord?>(null) }

    // DAO 写入失败提示：收集一次错误事件后清空（ManageDataViewModel.saveError）
    val saveErrorText = stringResource(R.string.collection_info_save_failed)
    LaunchedEffect(manageDataUiState.saveError) {
        manageDataUiState.saveError?.let {
            Toast.makeText(context, saveErrorText, Toast.LENGTH_SHORT).show()
            manageDataViewModel.consumeSaveError()
        }
    }

    // "已收藏"判定与收藏删除匹配完全同口径（B15-X2，见 MainViewModelRoute.isLocationFavorited）：
    // sourceLocationId 优先，无来源 id 的老收藏按 name+lat+lng 回退——角标亮的那条就是
    // 点击会删除的那条，不再出现"角标已收藏、点击却新增重复收藏"的矛盾
    val isFavoriteOf = remember(uiState.savedLocations) {
        { item: CompleteLocation ->
            com.vincenthzr.locationspoofer.viewmodel.isLocationFavorited(
                item.location.id,
                item.location.placeName,
                item.location.remark,
                item.location.lat,
                item.location.lng,
                uiState.savedLocations
            )
        }
    }

    LaunchedEffect(mapController, uiState.mapType) {
        mapController?.setMapType(uiState.mapType)
    }

    // 覆盖物重绘跟随数据内容变化执行（编辑坐标后 50m 覆盖圆要跟着挪走，不能留在旧位置）：
    // 每次 dataList/collectionRoutes 内容重发都 clear + 重画覆盖与路线（恢复 HEAD 的重绘时机）
    LaunchedEffect(mapController, dataList, collectionRoutes) {
        val controller = mapController ?: return@LaunchedEffect
        controller.clear()
        val locations = dataList.map { it.location }
        val last = locations.lastOrNull()
        MapCoverageHelper.drawCoverage(controller, locations, last?.lat, last?.lng)
        collectionRoutes.take(20).forEach { route ->
            com.vincenthzr.locationspoofer.ui.components.CollectionRouteMapHelper.draw(controller, route.route, maxOf(8, 160 / maxOf(1, collectionRoutes.size)))
        }
    }

    // 镜头适配只在地图首次就绪或数据集真正增删时执行（签名 = 数量 + 首条 id）：
    // 按原 finding 只去掉每次内容更新后的强制镜头拉回，编辑坐标（size/首条 id 不变）不再触发 moveCamera
    var lastDatasetSignature by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(mapController, dataList, collectionRoutes) {
        val controller = mapController ?: return@LaunchedEffect
        val signature = dataList.size * 31 + collectionRoutes.size * 17 +
                (dataList.firstOrNull()?.location?.id ?: 0L).toInt() * 7 +
                (collectionRoutes.firstOrNull()?.route?.id ?: 0L).toInt()
        if (signature == lastDatasetSignature) return@LaunchedEffect
        lastDatasetSignature = signature
        val lastLocation = dataList.lastOrNull()?.location
        if (collectionRoutes.isNotEmpty()) {
            val geometry = collectionRoutes.first().route.geometry()
            if (geometry.isNotEmpty()) controller.fitBounds(geometry.map { it.lat to it.lng }, 80)
        } else if (lastLocation != null) {
            controller.moveCamera(lastLocation.lat, lastLocation.lng, 15f)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AppColors.background(isDark))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            // 顶部导航栏（现代化独立圆形返回按键与标题，无右侧杂乱按钮）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 独立立体圆形返回按键
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .shadow(elevation = 6.dp, shape = CircleShape, clip = false)
                        .clip(CircleShape)
                        .background(if (isDark) Color(0xFF22272E) else Color.White)
                        .border(
                            width = 1.dp,
                            color = if (isDark) Color.White.copy(alpha = 0.14f) else Color(
                                0xFFE5E8EC
                            ),
                            shape = CircleShape
                        )
                        .noRippleClickable(onClick = onClose),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.back),
                        tint = if (isDark) Color.White else Color(0xFF1A1D20),
                        modifier = Modifier.size(21.dp)
                    )
                }

                Spacer(Modifier.width(14.dp))

                Column {
                    Text(
                        text = stringResource(R.string.title_manage_data),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.total_collected_data_count, (dataList.size + collectionRoutes.size)),
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f)
                    )
                }

                Spacer(Modifier.weight(1f))

                // 手动刷新按钮：兜底给用户一个明确的"我要看最新数据"入口（issue #60）
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .noRippleClickable(
                            onClick = { manageDataViewModel.loadManageData() }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (manageDataUiState.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = AccentBlue
                        )
                    } else {
                        Icon(
                            Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.refresh_data),
                            tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            if (manageDataUiState.isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = AccentBlue)
                }
            } else if ((dataList.isEmpty() && collectionRoutes.isEmpty())) {
                // 空数据状态质感呈现
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(
                                    if (isDark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(
                                        alpha = 0.03f
                                    )
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.Storage,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.4f),
                                modifier = Modifier.size(36.dp)
                            )
                        }
                        Text(
                            text = stringResource(R.string.no_data_collected),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = stringResource(R.string.manage_data_empty_desc),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.5f)
                        )
                    }
                }
            } else {
                // 地图概览卡片
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.36f)
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .border(
                            0.8.dp,
                            if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f),
                            RoundedCornerShape(18.dp)
                        )
                ) {
                    AppMapView(
                        mapEngine = uiState.effectiveMapEngine,
                        isDomestic = viewModel.isDomesticEnvironment(),
                        modifier = Modifier.fillMaxSize(),
                        onMapReady = { controller ->
                            mapController = controller
                            controller.disableUiControls()
                        }
                    )

                    // 地图右上角覆盖范围提示胶囊
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.90f))
                            .border(
                                0.5.dp,
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.1f),
                                RoundedCornerShape(10.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(AccentGreen)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.local_collection_records_count, dataList.size, collectionRoutes.size),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                // 下部数据卡片列表（向左滑动显露编辑与删除操作，顶部平滑溶解边界）
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.64f)
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 8.dp,
                            bottom = 24.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(collectionRoutes, key = { "collection-route-${it.route.id}" }) { route ->
                            com.vincenthzr.locationspoofer.ui.components.CollectionRouteListItem(
                                route,
                                onClick = {
                                    viewModel.selectCollectedRoute(route.route.id)
                                    mapController?.let { com.vincenthzr.locationspoofer.ui.components.CollectionRouteMapHelper.show(it, route.route, 120) }
                                },
                                onEdit = { editingRoute = route.route },
                                onDelete = { deletingRoute = route.route }
                            )
                        }
                        items(dataList, key = { it.location.id }) { item ->
                            SwipeableDataListItem(
                                item = item,
                                isDark = isDark,
                                isFavorited = isFavoriteOf(item),
                                onClick = {
                                    viewModel.selectCollectedLocation(item.location.id)
                                    mapController?.animateCamera(
                                        item.location.lat,
                                        item.location.lng,
                                        17f
                                    )
                                },
                                onEdit = { editingItem = item },
                                onDelete = { itemToDelete = item },
                                onFavorite = {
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
                                }
                            )
                        }
                    }

                    // 顶部边界模糊渐变过渡（消除生硬切边）
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(18.dp)
                            .align(Alignment.TopCenter)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        AppColors.background(isDark),
                                        AppColors.background(isDark).copy(alpha = 0.85f),
                                        AppColors.background(isDark).copy(alpha = 0.40f),
                                        Color.Transparent
                                    )
                                )
                            )
                    )
                }
            }
        }
    }

    // 现代化编辑数据弹窗
    if (editingItem != null) {
        val currentItem = dataList.find { it.location.id == editingItem?.location?.id } ?: editingItem!!
        ModernEditDataDialog(
            item = currentItem,
            isDark = isDark,
            onDismiss = { editingItem = null },
            onSave = { lat, lng, placeName, remark, selectedWifiBssid, selectedBluetoothAddress, selectedCellKey ->
                manageDataViewModel.updateManageDataMetadata(
                    currentItem.location.id,
                    lat,
                    lng,
                    placeName,
                    remark,
                    selectedWifiBssid,
                    selectedBluetoothAddress,
                    selectedCellKey
                )
                // 坐标可能被改了，同步一下这条记录对应的收藏（如果有），
                // 不然收藏会因为坐标变了而找不到关联、变成孤儿数据。
                viewModel.syncFavoriteCoordinateIfExists(currentItem.location.id, lat, lng)
                // 直接采用弹窗提交的新值更新选中态，不再回读 DB（写入是异步的，立即回读会拿到旧值）
                viewModel.selectCollectedLocationValues(currentItem.location.id, lat, lng, placeName, remark)
                editingItem = null
            },
            onSaveWifi = { bssid, ssid, frequency, level, capabilities, vendor, isConnected, isDesignated, initialBssid ->
                // 编辑场景：弹窗回传的原键（新建为 null）直接传给 VM——改键时不再用新 BSSID 反查旧条目
                // （改名场景反查必为 null → 不删旧行留孤儿），VM 先删旧键再写新键，杜绝旧 wifi_devices/location_wifi 残留
                manageDataViewModel.saveOrUpdateLocationWifi(
                    locationId = currentItem.location.id,
                    bssid = bssid,
                    ssid = ssid,
                    frequency = frequency,
                    level = level,
                    capabilities = capabilities,
                    vendor = vendor,
                    isConnected = isConnected,
                    isDesignatedSimulation = isDesignated,
                    oldBssid = initialBssid
                )
            },
            onDeleteWifi = { bssid ->
                manageDataViewModel.deleteLocationWifi(
                    locationId = currentItem.location.id,
                    bssid = bssid
                )
            },
            onSaveCell = { cellKey, type, mcc, mnc, tac, ci, pci, lac, cid, psc, nci, networkId, systemId, basestationId, dbm, isRegistered, isDesignated, oldCellKey ->
                // 原键直接用回调传出的值（主键当前不可经 UI 修改，一致性加固）
                manageDataViewModel.saveOrUpdateLocationCell(
                    locationId = currentItem.location.id,
                    cellKey = cellKey,
                    type = type,
                    mcc = mcc,
                    mnc = mnc,
                    tac = tac,
                    ci = ci,
                    pci = pci,
                    lac = lac,
                    cid = cid,
                    psc = psc,
                    nci = nci,
                    networkId = networkId,
                    systemId = systemId,
                    basestationId = basestationId,
                    dbm = dbm,
                    isRegistered = isRegistered,
                    isDesignated = isDesignated,
                    oldCellKey = oldCellKey
                )
            },
            onDeleteCell = { cellKey ->
                manageDataViewModel.deleteLocationCell(
                    locationId = currentItem.location.id,
                    cellKey = cellKey
                )
            },
            onSaveBluetooth = { address, name, scanRecordHex, rssi, isDesignated, oldAddress ->
                // 原键直接用回调传出的值（改键时新键反查必为 null），VM 先删旧键再写新键
                manageDataViewModel.saveOrUpdateLocationBluetooth(
                    locationId = currentItem.location.id,
                    address = address,
                    name = name,
                    scanRecordHex = scanRecordHex,
                    rssi = rssi,
                    isDesignated = isDesignated,
                    oldAddress = oldAddress
                )
            },
            onDeleteBluetooth = { address ->
                manageDataViewModel.deleteLocationBluetooth(
                    locationId = currentItem.location.id,
                    address = address
                )
            }
        )
    }

    editingRoute?.let { route ->
        CollectionRouteInfoDialog(route, uiState.isSavingCollectionInfo,
            onDismiss = { editingRoute = null },
            onSave = { name, remark ->
                viewModel.saveCollectionRouteInfo(route.id, name, remark, closePending = false, onSaved = { editingRoute = null })
            })
    }
    deletingRoute?.let { route ->
        AlertDialog(
            onDismissRequest = { deletingRoute = null },
            title = { Text(stringResource(R.string.collection_route_delete_title)) },
            text = { Text(stringResource(R.string.collection_route_delete_message, route.name)) },
            confirmButton = { TextButton(onClick = { viewModel.deleteCollectedRoute(route.id); deletingRoute = null }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { deletingRoute = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }

    // 删除单项采集数据二次确认弹窗
    if (itemToDelete != null) {
        val targetItem = itemToDelete!!
        val displayName = when {
            targetItem.location.placeName.isNotBlank() -> targetItem.location.placeName
            targetItem.location.remark.isNotBlank() -> targetItem.location.remark
            else -> "坐标 (${
                String.format(
                    Locale.US,
                    "%.4f",
                    targetItem.location.lat
                )
            }, ${String.format(Locale.US, "%.4f", targetItem.location.lng)})"
        }

        Dialog(
            onDismissRequest = { itemToDelete = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth(0.88f)
                    .wrapContentHeight(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(13.dp))
                                .background(Color(0xFFE53935).copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.DeleteOutline,
                                contentDescription = null,
                                tint = Color(0xFFE53935),
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Text(
                            text = stringResource(R.string.delete_data_title),
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Text(
                        text = stringResource(R.string.delete_data_confirm_format, displayName),
                        fontSize = 13.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        lineHeight = 20.sp
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(
                                        alpha = 0.05f
                                    )
                                )
                                .noRippleClickable { itemToDelete = null },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.cancel),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                            )
                        }

                        Button(
                            onClick = {
                                manageDataViewModel.deleteManageDataSingle(targetItem.location.id)
                                // 按来源关联同步移除收藏，不留孤儿收藏（sourceLocationId 指向已删记录）
                                viewModel.removeFavoriteBySourceLocationId(targetItem.location.id)
                                itemToDelete = null
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE53935)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .weight(1.2f)
                                .height(42.dp)
                        ) {
                            Text(
                                stringResource(R.string.delete),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}
