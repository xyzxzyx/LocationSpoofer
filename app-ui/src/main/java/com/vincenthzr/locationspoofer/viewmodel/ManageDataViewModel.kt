package com.vincenthzr.locationspoofer.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.data.db.EnvironmentDao
import com.vincenthzr.locationspoofer.ui.screen.managedata.ManageDataUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ManageDataViewModel(private val environmentDao: EnvironmentDao) : ViewModel() {
    private val _uiState = MutableStateFlow(ManageDataUiState())
    val uiState: StateFlow<ManageDataUiState> = _uiState.asStateFlow()
    private var observationJob: Job? = null

    init {
        loadManageData()
    }

    fun loadManageData() {
        observationJob?.cancel()
        _uiState.update { it.copy(isLoading = true) }
        observationJob = viewModelScope.launch {
            // B23-F3：管理列表只装载可见窗口（默认 500 条）独立点位的完整设备图，
            // 不再订阅 observeAllCompleteLocations 全库常驻（大库下每次失效全表重建四组 @Relation）
            combine(environmentDao.observeStandaloneCompleteLocationsWindow(), environmentDao.observeCollectionRoutes()) { list, routes ->
                list to routes
            }.distinctUntilChanged().collect { (list, routes) ->
                _uiState.update { it.copy(dataList = list, collectionRoutes = routes, isLoading = false) }
            }
        }
    }

    /**
     * DAO 调用统一包装：失败置 saveError 状态（UI 侧收集并 Toast/展示），
     * CancellationException 原样重抛，不让异常逃出协程崩掉进程。
     * core-data 层拿不到 Context，错误文案由 UI 侧解析。
     */
    private fun launchDao(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                error.printStackTrace()
                _uiState.update { it.copy(saveError = error.message ?: "database error") }
            }
        }

    /** UI 侧消费一次错误事件（展示 Toast 后清空） */
    fun consumeSaveError() {
        _uiState.update { it.copy(saveError = null) }
    }

    fun deleteManageDataSingle(id: Long) {
        launchDao { environmentDao.deleteLocation(id) }
    }

    fun updateManageDataMetadata(
        id: Long,
        lat: Double,
        lng: Double,
        placeName: String,
        remark: String,
        selectedWifiBssid: String?,
        selectedBluetoothAddress: String?,
        selectedCellKey: String?
    ) {
        launchDao {
            environmentDao.updateMetadata(
                id,
                lat,
                lng,
                placeName,
                remark,
                selectedWifiBssid,
                selectedBluetoothAddress,
                selectedCellKey
            )
        }
    }

    fun saveOrUpdateLocationWifi(
        locationId: Long,
        bssid: String,
        ssid: String,
        frequency: Int,
        level: Int,
        capabilities: String,
        vendor: String = "",
        isConnected: Boolean = false,
        isDesignatedSimulation: Boolean = false,
        /** 编辑时传入旧 BSSID：键变更先删旧行再写新行，杜绝孤儿设备/关联行 */
        oldBssid: String? = null
    ) {
        launchDao {
            val normalized = bssid.uppercase().trim()
            val normalizedOld = oldBssid?.uppercase()?.trim()
            // BSSID 变更（编辑场景）：先按旧键删除设备与关联，再写新键。
            // wifi_devices.bssid 是全局主键（location_wifi 对其 FK CASCADE），同一 BSSID 可被多个点位引用：
            // 仅当无其他点位仍引用旧 BSSID 时才删设备行，避免级联误删其他点位的同名 Wi-Fi。
            if (normalizedOld != null && normalizedOld != normalized) {
                environmentDao.deleteLocationWifi(locationId, normalizedOld)
                if (environmentDao.countOtherWifiReferences(normalizedOld, locationId) == 0) {
                    environmentDao.deleteWifiDevice(normalizedOld)
                }
                // 旧键若被指定（selectedWifiBssid）或标记为当前连接，改键后会指向不存在的键，
                // 参照 deleteLocationWifi 的清理模式同步清掉，避免悬空引用
                val before = _uiState.value.dataList.find { it.location.id == locationId }
                if (before?.location?.selectedWifiBssid.equals(normalizedOld, ignoreCase = true)) {
                    environmentDao.updateSelectedWifi(locationId, null)
                }
                if (before?.connectedWifi?.bssid.equals(normalizedOld, ignoreCase = true)) {
                    environmentDao.deleteConnectedWifi(locationId)
                }
            }
            val device = com.vincenthzr.locationspoofer.data.db.WifiDevice(
                bssid = normalized,
                ssid = ssid.trim(),
                frequency = frequency,
                capabilities = capabilities.ifBlank { "[WPA2-PSK-CCMP][RSN]" },
                vendor = vendor
            )
            environmentDao.insertWifiDevice(device)
            environmentDao.insertLocationWifi(
                com.vincenthzr.locationspoofer.data.db.LocationWifi(
                    locationId = locationId,
                    bssid = normalized,
                    level = level
                )
            )

            if (isConnected) {
                val conn = com.vincenthzr.locationspoofer.data.db.LocationConnectedWifi(
                    locationId = locationId,
                    bssid = normalized,
                    ssid = ssid.trim(),
                    vendor = vendor,
                    macAddress = normalized,
                    frequency = frequency,
                    linkSpeed = 65,
                    level = level,
                    capabilities = capabilities.ifBlank { "[WPA2-PSK-CCMP][RSN]" },
                    networkId = 1,
                    wifiStandard = 6
                )
                environmentDao.insertConnectedWifi(conn)
            } else {
                // 取消"已连接"：先把当前连接记录按键比对清掉，再考虑指定标记
                val target = _uiState.value.dataList.find { it.location.id == locationId }
                if (target?.connectedWifi?.bssid.equals(normalized, ignoreCase = true)) {
                    environmentDao.deleteConnectedWifi(locationId)
                }
            }

            if (isDesignatedSimulation) {
                environmentDao.updateSelectedWifi(locationId, normalized)
            } else {
                // 取消指定：当前指定条目就是这条时清 selectedWifiBssid
                val target = _uiState.value.dataList.find { it.location.id == locationId }
                if (target?.location?.selectedWifiBssid.equals(normalized, ignoreCase = true)) {
                    environmentDao.updateSelectedWifi(locationId, null)
                }
            }
        }
    }

    fun deleteLocationWifi(locationId: Long, bssid: String) {
        launchDao {
            environmentDao.deleteLocationWifi(locationId, bssid)
            // 设备行按 BSSID 全局唯一：仅当无其他点位仍引用旧 BSSID 时才删，避免 CASCADE 误删他点关联行
            if (environmentDao.countOtherWifiReferences(bssid, locationId) == 0) {
                environmentDao.deleteWifiDevice(bssid)
            }
            val target = _uiState.value.dataList.find { it.location.id == locationId }
            if (target?.connectedWifi?.bssid.equals(bssid, ignoreCase = true)) {
                environmentDao.deleteConnectedWifi(locationId)
            }
            if (target?.location?.selectedWifiBssid.equals(bssid, ignoreCase = true)) {
                environmentDao.updateSelectedWifi(locationId, null)
            }
        }
    }

    fun saveOrUpdateLocationCell(
        locationId: Long,
        cellKey: String,
        type: String,
        mcc: Int,
        mnc: Int,
        tac: Int = 0,
        ci: Int = 0,
        pci: Int = 0,
        lac: Int = 0,
        cid: Int = 0,
        psc: Int = 0,
        nci: Long = 0,
        networkId: Int = 0,
        systemId: Int = 0,
        basestationId: Int = 0,
        dbm: Int = -85,
        isRegistered: Boolean = false,
        isDesignated: Boolean = false,
        /** 编辑时传入旧 cellKey：键变更先删旧行再写新行 */
        oldCellKey: String? = null
    ) {
        launchDao {
            val normalized = cellKey.trim()
            val normalizedOld = oldCellKey?.trim()
            if (normalizedOld != null && normalizedOld != normalized) {
                environmentDao.deleteLocationCell(locationId, normalizedOld)
                environmentDao.deleteCellDevice(normalizedOld)
            }
            val device = com.vincenthzr.locationspoofer.data.db.CellDevice(
                cellKey = normalized,
                type = type.uppercase().trim(),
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
                basestationId = basestationId
            )
            environmentDao.insertCellDevice(device)
            environmentDao.insertLocationCell(
                com.vincenthzr.locationspoofer.data.db.LocationCell(
                    locationId = locationId,
                    cellKey = normalized,
                    dbm = dbm,
                    isRegistered = isRegistered || isDesignated
                )
            )
            if (isDesignated) {
                environmentDao.updateSelectedCell(locationId, normalized)
            } else {
                val target = _uiState.value.dataList.find { it.location.id == locationId }
                if (target?.location?.selectedCellKey.equals(normalized, ignoreCase = true)) {
                    environmentDao.updateSelectedCell(locationId, null)
                }
            }
        }
    }

    fun deleteLocationCell(locationId: Long, cellKey: String) {
        launchDao {
            environmentDao.deleteLocationCell(locationId, cellKey)
            val target = _uiState.value.dataList.find { it.location.id == locationId }
            if (target?.location?.selectedCellKey.equals(cellKey, ignoreCase = true)) {
                environmentDao.updateSelectedCell(locationId, null)
            }
        }
    }

    fun saveOrUpdateLocationBluetooth(
        locationId: Long,
        address: String,
        name: String,
        scanRecordHex: String = "",
        rssi: Int = -60,
        isDesignated: Boolean = false,
        /** 编辑时传入旧地址：键变更先删旧行再写新行 */
        oldAddress: String? = null
    ) {
        launchDao {
            val normalized = address.uppercase().trim()
            val normalizedOld = oldAddress?.uppercase()?.trim()
            if (normalizedOld != null && normalizedOld != normalized) {
                environmentDao.deleteLocationBluetooth(locationId, normalizedOld)
                // 设备行按地址全局唯一：仅当无其他点位仍引用旧地址时才删，避免 CASCADE 误删他点关联行
                if (environmentDao.countOtherBluetoothReferences(normalizedOld, locationId) == 0) {
                    environmentDao.deleteBluetoothDevice(normalizedOld)
                }
            }
            val device = com.vincenthzr.locationspoofer.data.db.BluetoothDevice(
                address = normalized,
                name = name.trim(),
                scanRecordHex = scanRecordHex.trim()
            )
            environmentDao.insertBluetoothDevice(device)
            environmentDao.insertLocationBluetooth(
                com.vincenthzr.locationspoofer.data.db.LocationBluetooth(
                    locationId = locationId,
                    address = normalized,
                    rssi = rssi
                )
            )
            if (isDesignated) {
                environmentDao.updateSelectedBluetooth(locationId, normalized)
            } else {
                val target = _uiState.value.dataList.find { it.location.id == locationId }
                if (target?.location?.selectedBluetoothAddress.equals(normalized, ignoreCase = true)) {
                    environmentDao.updateSelectedBluetooth(locationId, null)
                }
            }
        }
    }

    fun deleteLocationBluetooth(locationId: Long, address: String) {
        launchDao {
            environmentDao.deleteLocationBluetooth(locationId, address)
            val target = _uiState.value.dataList.find { it.location.id == locationId }
            if (target?.location?.selectedBluetoothAddress.equals(address, ignoreCase = true)) {
                environmentDao.updateSelectedBluetooth(locationId, null)
            }
        }
    }

}
