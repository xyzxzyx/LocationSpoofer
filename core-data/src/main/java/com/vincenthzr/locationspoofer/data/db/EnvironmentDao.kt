package com.vincenthzr.locationspoofer.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import com.vincenthzr.locationspoofer.utils.GeoMath
import kotlin.math.abs
import kotlin.math.cos

/** 分页/窗口批量大小（B23-F3）：一次组装的 CompleteLocation 行数上限 */
const val LOCATION_PAGE_SIZE = 500
/** 单条 IN 查询的 locationId 上限（规避 SQLite 变量上限） */
const val DAO_RELATION_ID_BATCH = 200
/** 单条 IN 查询的设备键（bssid/address/cellKey）上限 */
const val DAO_RELATION_KEY_BATCH = 400

/** 采集路线 pointsJson 解析器：与读取端 CollectionRouteGeometry.geometry() 同配置 */
private val routePointsJsonParser = Json { ignoreUnknownKeys = true }

/**
 * 解析 [pointsJson]（kotlinx RoutePoint 数组）并均匀抽稀到 [maxPoints] 个点后重新序列化。
 * 供导入/采集落库前限制 collection_routes.pointsJson 体积（B23-F4）：选中/重放该路线时
 * geometry() 会在主线程按完整 pointsJson 做 O(n) 解析，超限路线必须在入口截断。
 * 解析失败（脏数据）时原样返回，交由读取端 geometry() 的 runCatching 容错兜底。
 */
fun cappedRoutePointsJson(pointsJson: String, maxPoints: Int): String {
    val points = runCatching {
        routePointsJsonParser.decodeFromString(ListSerializer(RoutePoint.serializer()), pointsJson)
    }.getOrNull() ?: return pointsJson
    if (points.size <= maxPoints) return pointsJson
    val step = points.size.toDouble() / maxPoints
    val capped = List(maxPoints) { idx -> points[(idx * step).toInt().coerceIn(0, points.size - 1)] }
    return runCatching {
        routePointsJsonParser.encodeToString(ListSerializer(RoutePoint.serializer()), capped)
    }.getOrDefault(pointsJson)
}
/** observeEnvironmentSummary 的返回行（标量聚合，无表映射） */
data class EnvironmentSummaryRow(
    val standaloneCount: Int,
    val routeCount: Int,
    val relationCount: Int
)

@Dao
interface EnvironmentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocation(record: LocationRecord): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConnectedWifi(wifi: LocationConnectedWifi)

    @Upsert
    suspend fun insertWifiDevice(device: WifiDevice)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocationWifi(record: LocationWifi)

    @Upsert
    suspend fun insertBluetoothDevice(device: BluetoothDevice)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocationBluetooth(record: LocationBluetooth)

    @Upsert
    suspend fun insertCellDevice(device: CellDevice)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocationCell(record: LocationCell)

    @Transaction
    @Query("SELECT * FROM location_records WHERE id = :id LIMIT 1")
    suspend fun getCompleteLocationById(id: Long): CompleteLocation?

    /**
     * 导入/手动保存路径的坐标去重（B23-F2）：与采集路径 findOrCreateCollectionLocation 统一为
     * 20 米径向容差（同一 radiusM 语义、含日期线处理），替换原先 0.0001° 双轴盒式查询——
     * 旧语义在 ~11-20 米偏移时既被采集路径合并、又被本路径判为"新点"重复插行。
     * 仅匹配独立点位（collectionRouteId IS NULL）；盒式粗筛（getLocationsInBounds，含日期线环绕）
     * 后按 GeoMath.distance 取 20 米内最近一条，时间戳新者优先（同 20 米内多条时沿用旧查询
     * ORDER BY timestamp DESC 的"最新胜出"语义）。
     */
    @Transaction
    suspend fun findLocationByCoordinates(lat: Double, lng: Double): LocationRecord? {
        val radiusM = 20.0
        val latDelta = radiusM / 110_000.0
        val lngDelta = latDelta / maxOf(0.000001, abs(cos(Math.toRadians(lat))))
        fun normalizeLongitude(value: Double) = ((value + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        val candidates = getLocationsInBounds(
            lat - latDelta, lat + latDelta,
            if (lngDelta >= 180.0) -180.0 else normalizeLongitude(lng - lngDelta),
            if (lngDelta >= 180.0) 180.0 else normalizeLongitude(lng + lngDelta)
        )
        val position = LatLng(lat, lng)
        return candidates.asSequence()
            .filter { it.collectionRouteId == null }
            .filter { GeoMath.distance(position, LatLng(it.lat, it.lng)) <= radiusM + 0.000001 }
            .maxByOrNull { it.timestamp }
    }

    @Query("""
        SELECT * FROM location_records
        WHERE lat BETWEEN :minLat AND :maxLat AND (
            (:minLng <= :maxLng AND lng BETWEEN :minLng AND :maxLng) OR
            (:minLng > :maxLng AND (lng >= :minLng OR lng <= :maxLng))
        ) ORDER BY id
    """)
    suspend fun getLocationsInBounds(minLat: Double, maxLat: Double, minLng: Double, maxLng: Double): List<LocationRecord>

    /** 复用最近的 20 米内点位；保持锚点坐标不变，避免移动采集串联成一个大点位。 */
    @Transaction
    suspend fun findOrCreateCollectionLocation(lat: Double, lng: Double, collectionRouteId: Long? = null): Long {
        val radiusM = 20.0
        val latDelta = radiusM / 110_000.0
        val lngDelta = latDelta / maxOf(0.000001, abs(cos(Math.toRadians(lat))))
        fun normalizeLongitude(value: Double) = ((value + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        val candidates = getLocationsInBounds(
            lat - latDelta, lat + latDelta,
            if (lngDelta >= 180.0) -180.0 else normalizeLongitude(lng - lngDelta),
            if (lngDelta >= 180.0) 180.0 else normalizeLongitude(lng + lngDelta)
        )
        val position = LatLng(lat, lng)
        val nearest = candidates.filter { it.collectionRouteId == collectionRouteId }
            .minByOrNull { GeoMath.distance(position, LatLng(it.lat, it.lng)) }
        if (nearest != null && GeoMath.distance(position, LatLng(nearest.lat, nearest.lng)) <= radiusM + 0.000001) {
            updateCollectionTimestamp(nearest.id, System.currentTimeMillis())
            return nearest.id
        }
        return insertLocation(LocationRecord(lat = lat, lng = lng, collectionRouteId = collectionRouteId))
    }

    @Insert
    suspend fun insertCollectionRoute(route: CollectionRouteRecord): Long

    @Transaction
    @Query("SELECT * FROM collection_routes ORDER BY timestamp DESC")
    fun observeCollectionRoutes(): Flow<List<CompleteCollectionRoute>>

    @Transaction
    @Query("SELECT * FROM collection_routes ORDER BY timestamp DESC")
    suspend fun getCollectionRoutes(): List<CompleteCollectionRoute>

    @Transaction
    @Query("SELECT * FROM collection_routes WHERE id = :id")
    suspend fun getCollectionRoute(id: Long): CompleteCollectionRoute?

    @Query("UPDATE collection_routes SET name = :name, remark = :remark WHERE id = :id")
    suspend fun updateCollectionRouteInfo(id: Long, name: String, remark: String)

    @Query("DELETE FROM collection_routes WHERE id = :id")
    suspend fun deleteCollectionRoute(id: Long)

    @Transaction
    suspend fun insertCompleteLocationData(value: CompleteLocation, routeId: Long? = null) {
        val id = insertLocation(value.location.copy(id = 0, collectionRouteId = routeId))
        value.connectedWifi?.let { insertConnectedWifi(it.copy(locationId = id)) }
        value.wifis.forEach { insertWifiDevice(it.device); insertLocationWifi(it.locationWifi.copy(locationId = id)) }
        value.cells.forEach { insertCellDevice(it.device); insertLocationCell(it.locationCell.copy(locationId = id)) }
        value.bluetooths.forEach { insertBluetoothDevice(it.device); insertLocationBluetooth(it.locationBluetooth.copy(locationId = id)) }
    }

    @Transaction
    suspend fun insertCompleteCollectionRoute(value: CompleteCollectionRoute) {
        val id = insertCollectionRoute(value.route.copy(id = 0))
        value.samples.forEach { insertCompleteLocationData(it, id) }
    }

    /**
     * 导入落库单事务：locations 与 collectionRoutes 全部成功才提交，任一条失败整体回滚。
     * [maxRoutePoints] 为单条路线的采样点与 pointsJson 点数上限：samples 超出时均匀抽稀；
     * route.pointsJson（选中/重放的主线程 O(n) 解析来源，B23-F4）超出时按 kotlinx RoutePoint
     * 格式解析→均匀抽稀→重新序列化，确保落库点数不超上限。解析失败（脏数据）时原样落库，
     * 交由读取端 CollectionRouteGeometry.geometry() 的 runCatching 容错兜底。
     */
    @Transaction
    suspend fun insertImportPackageInTransaction(
        locations: List<CompleteLocation>,
        routes: List<CompleteCollectionRoute>,
        maxRoutePoints: Int
    ) {
        locations.forEach { insertCompleteLocationData(it) }
        routes.forEach { route ->
            val points = route.samples
            val cappedSamples = if (points.size > maxRoutePoints) {
                val step = points.size.toDouble() / maxRoutePoints
                List(maxRoutePoints) { idx ->
                    points[(idx * step).toInt().coerceIn(0, points.size - 1)]
                }
            } else points
            insertCompleteCollectionRoute(
                route.copy(
                    samples = cappedSamples,
                    route = route.route.copy(pointsJson = cappedRoutePointsJson(route.route.pointsJson, maxRoutePoints))
                )
            )
        }
    }

    @Query("UPDATE location_records SET timestamp = :timestamp WHERE id = :id")
    suspend fun updateCollectionTimestamp(id: Long, timestamp: Long)

    @Query("UPDATE location_records SET placeName = :placeName, remark = :remark WHERE id = :id")
    suspend fun updateBasicInfo(id: Long, placeName: String, remark: String)

    @Query("SELECT * FROM location_records")
    suspend fun getAllLocations(): List<LocationRecord>

    // ---- B23-F3：按需分页查询面 ----
    // 全库常驻（observeAllCompleteLocations Eagerly + getAllCompleteLocations 全量加载）在大库下
    // 每次失效都要为每行构建完整四组 @Relation 设备图。改为：主键窗口分批取 location_records，
    // 再按 locationId 分块批量取关联行 + 设备行，一次组装一批（随取随释放，失效重建只跑轻量 COUNT/SELECT *）。

    /** 每批装载的主记录条数；采集约 10s/点，500 行一批足以把单次组装压到毫秒级 */
    @Transaction
    suspend fun getLocationsPage(page: Int, pageSize: Int = LOCATION_PAGE_SIZE): List<CompleteLocation> {
        val records = getPageLocationRecords(page * pageSize, pageSize)
        if (records.isEmpty()) return emptyList()
        return assembleCompleteLocations(records)
    }

    /** 主键升序主记录窗口（无关联，内存占用仅行本身） */
    @Query("SELECT * FROM location_records ORDER BY id LIMIT :pageSize OFFSET :offset")
    suspend fun getPageLocationRecords(offset: Int, pageSize: Int): List<LocationRecord>

    /** 分批组装直至取尽全库（主键升序，与旧全量查询的结果序一致；一次性导出/迁移类消费方用） */
    @Transaction
    suspend fun getAllCompleteLocationsPaged(): List<CompleteLocation> {
        val result = ArrayList<CompleteLocation>()
        var page = 0
        while (true) {
            val batch = getLocationsPage(page)
            if (batch.isEmpty()) break
            result.addAll(batch)
            if (batch.size < LOCATION_PAGE_SIZE) break
            page++
        }
        return result
    }

    /** 同上，但只取独立点位（collectionRouteId IS NULL）：导出 locations 用 */
    @Transaction
    suspend fun getStandaloneCompleteLocationsPaged(): List<CompleteLocation> {
        val result = ArrayList<CompleteLocation>()
        var page = 0
        while (true) {
            val batch = getLocationsPage(page)
            if (batch.isEmpty()) break
            result.addAll(batch.filter { it.location.collectionRouteId == null })
            if (batch.size < LOCATION_PAGE_SIZE) break
            page++
        }
        return result
    }

    /** 主键窗口查询：管理列表可见窗口的行来源 */
    @Query("SELECT * FROM location_records WHERE collectionRouteId IS NULL ORDER BY id LIMIT :windowSize")
    suspend fun getStandaloneLocationRecordsWindow(windowSize: Int): List<LocationRecord>

    /** 轻量失效 Flow：独立点位主记录行（只 SELECT *，失效重发不构建设备图；地图覆盖层用） */
    @Query("SELECT * FROM location_records WHERE collectionRouteId IS NULL ORDER BY id")
    fun observeStandaloneLocationRecords(): Flow<List<LocationRecord>>

    /**
     * 管理列表可见窗口 Flow（B23-F3）：只装载窗口内（默认 500 条）独立点位的完整设备图。
     * 以 observeEnvironmentSummary 作失效哨兵——旧 observeAllCompleteLocations 追踪的
     * 九张表（records/routes/四组关联/三张设备表）任一变更都会重发（设备追加与设备信息
     * 更新也能触发，实时性与旧 Flow 一致），重装成本被窗口限定。
     */
    fun observeStandaloneCompleteLocationsWindow(windowSize: Int = LOCATION_PAGE_SIZE): Flow<List<CompleteLocation>> =
        observeEnvironmentSummary().map { assembleCompleteLocations(getStandaloneLocationRecordsWindow(windowSize)) }

    /**
     * 全库聚合摘要 Flow（B23-F3）：独立点位数 + 路线数（= getRecordCount 的两半）+
     * 关联/设备行总数。查询引用全部九张环境表 → 任一表写入都会重发（Room 失效按表追踪），
     * 供"记录数统计 + 能力重估"类消费方只跑标量 COUNT，替代全图重建后再数一遍。
     */
    @Query("""
        SELECT
          (SELECT COUNT(*) FROM location_records WHERE collectionRouteId IS NULL) AS standaloneCount,
          (SELECT COUNT(*) FROM collection_routes) AS routeCount,
          (SELECT COUNT(*) FROM location_connected_wifi) +
          (SELECT COUNT(*) FROM location_wifi) +
          (SELECT COUNT(*) FROM location_cells) +
          (SELECT COUNT(*) FROM location_bluetooth) +
          (SELECT COUNT(*) FROM wifi_devices) +
          (SELECT COUNT(*) FROM cell_devices) +
          (SELECT COUNT(*) FROM bluetooth_devices) AS relationCount
    """)
    fun observeEnvironmentSummary(): Flow<EnvironmentSummaryRow>

    /**
     * 以 (lat,lng) 为圆心、radiusM 为半径的完整点位装载（含四组关联），距离升序。
     * 复用 getLocationsInBounds 的日期线感知包围盒做粗筛（lat/lng 有复合索引），再径向精筛。
     * 供"附近环境数据"类消费方按需取数，替代全量常驻过滤（B23-F3）。
     */
    @Transaction
    suspend fun findNearbyCompleteLocations(lat: Double, lng: Double, radiusM: Double): List<CompleteLocation> {
        val latDelta = radiusM / 110_000.0
        val lngDelta = latDelta / maxOf(0.000001, abs(cos(Math.toRadians(lat))))
        fun normalizeLongitude(value: Double) = ((value + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        val candidates = getLocationsInBounds(
            lat - latDelta, lat + latDelta,
            if (lngDelta >= 180.0) -180.0 else normalizeLongitude(lng - lngDelta),
            if (lngDelta >= 180.0) 180.0 else normalizeLongitude(lng + lngDelta)
        )
        val position = LatLng(lat, lng)
        val hits = candidates.asSequence()
            .filter { it.collectionRouteId == null }
            .map { it to GeoMath.distance(position, LatLng(it.lat, it.lng)) }
            .filter { it.second <= radiusM + 0.000001 }
            .sortedBy { it.second }
            .map { it.first }
            .toList()
        if (hits.isEmpty()) return emptyList()
        return assembleCompleteLocations(hits)
    }

    /** 分块两步装载四组关联并按 records 顺序组装（同批只建一次索引 Map） */
    private suspend fun assembleCompleteLocations(records: List<LocationRecord>): List<CompleteLocation> {
        if (records.isEmpty()) return emptyList()
        val connectedBy = HashMap<Long, LocationConnectedWifi>()
        val wifiBy = HashMap<Long, MutableList<LocationWithWifi>>()
        val btBy = HashMap<Long, MutableList<LocationWithBluetooth>>()
        val cellBy = HashMap<Long, MutableList<LocationWithCell>>()
        val ids = records.map { it.id }
        var from = 0
        while (from < ids.size) {
            val chunk = ids.subList(from, minOf(from + DAO_RELATION_ID_BATCH, ids.size)).toSet()
            getConnectedWifiRowsFor(chunk).forEach { connectedBy[it.locationId] = it }

            val wifiRows = getLocationWifiRowsFor(chunk)
            val wifiDevices = wifiRows.chunked(DAO_RELATION_KEY_BATCH)
                .flatMap { keys -> getWifiDevicesFor(keys.map { it.bssid }.toSet()) }
                .associateBy { it.bssid }
            wifiRows.forEach { row ->
                wifiDevices[row.bssid]?.let { wifiBy.getOrPut(row.locationId) { mutableListOf() }.add(LocationWithWifi(row, it)) }
            }

            val btRows = getLocationBluetoothRowsFor(chunk)
            val btDevices = btRows.chunked(DAO_RELATION_KEY_BATCH)
                .flatMap { keys -> getBluetoothDevicesFor(keys.map { it.address }.toSet()) }
                .associateBy { it.address }
            btRows.forEach { row ->
                btDevices[row.address]?.let { btBy.getOrPut(row.locationId) { mutableListOf() }.add(LocationWithBluetooth(row, it)) }
            }

            val cellRows = getLocationCellRowsFor(chunk)
            val cellDevices = cellRows.chunked(DAO_RELATION_KEY_BATCH)
                .flatMap { keys -> getCellDevicesFor(keys.map { it.cellKey }.toSet()) }
                .associateBy { it.cellKey }
            cellRows.forEach { row ->
                cellDevices[row.cellKey]?.let { cellBy.getOrPut(row.locationId) { mutableListOf() }.add(LocationWithCell(row, it)) }
            }
            from += DAO_RELATION_ID_BATCH
        }
        return records.map { record ->
            CompleteLocation(
                location = record,
                connectedWifi = connectedBy[record.id],
                wifis = wifiBy[record.id].orEmpty(),
                bluetooths = btBy[record.id].orEmpty(),
                cells = cellBy[record.id].orEmpty()
            )
        }
    }

    // 关联行/设备行批量查询：IN 变量按批切分，规避 SQLite 变量上限
    @Query("SELECT * FROM location_connected_wifi WHERE locationId IN (:locationIds)")
    suspend fun getConnectedWifiRowsFor(locationIds: Set<Long>): List<LocationConnectedWifi>

    @Query("SELECT * FROM location_wifi WHERE locationId IN (:locationIds)")
    suspend fun getLocationWifiRowsFor(locationIds: Set<Long>): List<LocationWifi>

    @Query("SELECT * FROM wifi_devices WHERE bssid IN (:bssids)")
    suspend fun getWifiDevicesFor(bssids: Set<String>): List<WifiDevice>

    @Query("SELECT * FROM location_bluetooth WHERE locationId IN (:locationIds)")
    suspend fun getLocationBluetoothRowsFor(locationIds: Set<Long>): List<LocationBluetooth>

    @Query("SELECT * FROM bluetooth_devices WHERE address IN (:addresses)")
    suspend fun getBluetoothDevicesFor(addresses: Set<String>): List<BluetoothDevice>

    @Query("SELECT * FROM location_cells WHERE locationId IN (:locationIds)")
    suspend fun getLocationCellRowsFor(locationIds: Set<Long>): List<LocationCell>

    @Query("SELECT * FROM cell_devices WHERE cellKey IN (:cellKeys)")
    suspend fun getCellDevicesFor(cellKeys: Set<String>): List<CellDevice>

    @Query("SELECT (SELECT COUNT(*) FROM location_records WHERE collectionRouteId IS NULL) + (SELECT COUNT(*) FROM collection_routes)")
    suspend fun getRecordCount(): Int

    @Query("DELETE FROM location_records")
    suspend fun clearAll()

    @Query("DELETE FROM location_records WHERE id = :id")
    suspend fun deleteLocation(id: Long)

    @Query("DELETE FROM location_wifi WHERE locationId = :locationId AND bssid = :bssid")
    suspend fun deleteLocationWifi(locationId: Long, bssid: String)

    @Query("DELETE FROM wifi_devices WHERE bssid = :bssid")
    suspend fun deleteWifiDevice(bssid: String)

    /** 除指定点位外是否还有其他点位关联此 BSSID（wifi_devices 为全局主键，跨点位共享时禁止全局删设备行，避免 CASCADE 误删他点关联行） */
    @Query("SELECT COUNT(*) FROM location_wifi WHERE bssid = :bssid AND locationId != :locationId")
    suspend fun countOtherWifiReferences(bssid: String, locationId: Long): Int

    @Query("DELETE FROM location_connected_wifi WHERE locationId = :locationId")
    suspend fun deleteConnectedWifi(locationId: Long)

    @Query("DELETE FROM location_cells WHERE locationId = :locationId AND cellKey = :cellKey")
    suspend fun deleteLocationCell(locationId: Long, cellKey: String)

    @Query("DELETE FROM cell_devices WHERE cellKey = :cellKey")
    suspend fun deleteCellDevice(cellKey: String)

    @Query("DELETE FROM location_bluetooth WHERE locationId = :locationId AND address = :address")
    suspend fun deleteLocationBluetooth(locationId: Long, address: String)

    @Query("DELETE FROM bluetooth_devices WHERE address = :address")
    suspend fun deleteBluetoothDevice(address: String)

    /** 除指定点位外是否还有其他点位关联此蓝牙地址（跨点位共享时禁止全局删设备行） */
    @Query("SELECT COUNT(*) FROM location_bluetooth WHERE address = :address AND locationId != :locationId")
    suspend fun countOtherBluetoothReferences(address: String, locationId: Long): Int

    @Query("UPDATE location_records SET selectedWifiBssid = :selectedWifiBssid WHERE id = :id")
    suspend fun updateSelectedWifi(id: Long, selectedWifiBssid: String?)

    @Query("UPDATE location_records SET selectedCellKey = :selectedCellKey WHERE id = :id")
    suspend fun updateSelectedCell(id: Long, selectedCellKey: String?)

    @Query("UPDATE location_records SET selectedBluetoothAddress = :selectedBluetoothAddress WHERE id = :id")
    suspend fun updateSelectedBluetooth(id: Long, selectedBluetoothAddress: String?)

    @Query("UPDATE location_records SET lat = :lat, lng = :lng, placeName = :placeName, remark = :remark, selectedWifiBssid = :selectedWifiBssid, selectedBluetoothAddress = :selectedBluetoothAddress, selectedCellKey = :selectedCellKey WHERE id = :id")
    suspend fun updateMetadata(id: Long, lat: Double, lng: Double, placeName: String, remark: String, selectedWifiBssid: String?, selectedBluetoothAddress: String?, selectedCellKey: String?)

}
