package com.vincenthzr.locationspoofer.data.model

import com.vincenthzr.locationspoofer.data.db.CollectionRouteRecord
import com.vincenthzr.locationspoofer.data.db.CompleteCollectionRoute
import com.vincenthzr.locationspoofer.data.db.CompleteLocation
import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import com.vincenthzr.locationspoofer.utils.GeoMath
import com.vincenthzr.locationspoofer.utils.PolylineCoverage
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlin.math.abs
import kotlin.math.cos

private val collectionRouteJson = Json { ignoreUnknownKeys = true }

// 单条目缓存上限：超过该点数的超大路线不写入缓存，解析后直接返回，让调用方每次自行解析，
// 避免几条数 MB 的大路线把进程内存常驻成数百 MB。（导入路径抽稀上限 IMPORT_MAX_ROUTE_POINTS=10_000 在此之内，仍可正常缓存）
private const val MAX_CACHED_ROUTE_POINTS = 20_000

/**
 * 解码后几何的外扩包围盒（含 halfWidthM 走廊与端点圆帽余量），供 routeAt 每 tick 粗筛。
 * 经度以“相对展开弧起点的圆周缺口”判断：贴近但不跨越反经线的路线不会被误排除；
 * 展开跨度达到 360°（环绕全球）的路线退化为只按纬度粗筛。
 */
private class RouteBounds(
    private val minLat: Double,
    private val maxLat: Double,
    private val arcStartLng: Double,
    private val lngSpanDeg: Double,
    private val lngPadDeg: Double
) {
    fun contains(position: LatLng): Boolean {
        // 空几何的包围盒为 NaN，不含任何位置
        if (position.lat !in minLat..maxLat) return false
        if (lngSpanDeg >= 360.0) return true
        val eastward = ((position.lng - arcStartLng) % 360.0 + 360.0) % 360.0
        val gap = if (eastward <= lngSpanDeg) 0.0 else minOf(eastward - lngSpanDeg, 360.0 - eastward)
        return gap <= lngPadDeg
    }
}

// 路径不可变；模拟每 100 ms 更新位置时复用已解析路径，并限制缓存数量与单条目大小。
private val geometryCache = object : LinkedHashMap<String, List<LatLng>>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<LatLng>>): Boolean = size > 64
}

// 包围盒每条恒为几个 Double，无单条目大小问题；条数上限与 geometryCache 保持一致。
// 键须带上 halfWidthM：外扩量取决于它，两条 pointsJson 相同但半宽不同的路线不能串用包围盒。
private val routeBoundsCache = object : LinkedHashMap<Pair<String, Double>, RouteBounds>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Double>, RouteBounds>): Boolean = size > 64
}

private fun decodeRoutePoints(pointsJson: String): List<LatLng> = runCatching {
    collectionRouteJson.decodeFromString<List<RoutePoint>>(pointsJson)
        .map { LatLng(it.lat, it.lng) }
        .takeIf { points -> points.all { it.lat.isFinite() && it.lng.isFinite() && it.lat in -90.0..90.0 && it.lng in -180.0..180.0 } }
        ?: emptyList()
}.getOrDefault(emptyList())

fun CollectionRouteRecord.geometry(): List<LatLng> = synchronized(geometryCache) {
    // 超大路线不写入缓存：解析后直接返回，调用方每次自行解析，大路线不长期驻留内存。
    geometryCache[pointsJson] ?: decodeRoutePoints(pointsJson).also { points ->
        if (points.size <= MAX_CACHED_ROUTE_POINTS) geometryCache[pointsJson] = points
    }
}

/** 外扩包围盒按 pointsJson+halfWidthM 缓存；geometry 惰性解码，包围盒缓存命中时不触发解码。 */
private fun CollectionRouteRecord.expandedBounds(decode: () -> List<LatLng>): RouteBounds =
    synchronized(routeBoundsCache) {
        routeBoundsCache.getOrPut(Pair(pointsJson, halfWidthM)) { computeExpandedBounds(decode(), halfWidthM) }
    }

private fun computeExpandedBounds(points: List<LatLng>, halfWidthM: Double): RouteBounds {
    if (points.isEmpty()) return RouteBounds(Double.NaN, Double.NaN, Double.NaN, 0.0, 0.0)
    var minLat = Double.POSITIVE_INFINITY
    var maxLat = Double.NEGATIVE_INFINITY
    var minLng = Double.POSITIVE_INFINITY
    var maxLng = Double.NEGATIVE_INFINITY
    // 经度按连续展开累计，与 PolylineCoverage 的整段经度连续约定一致；跨反经线的路线展开跨度仍按实际弧长计
    var lngCursor = points.first().lng
    for (point in points) {
        if (point.lat < minLat) minLat = point.lat
        if (point.lat > maxLat) maxLat = point.lat
        lngCursor += ((point.lng - lngCursor + 540.0) % 360.0) - 180.0
        if (lngCursor < minLng) minLng = lngCursor
        if (lngCursor > maxLng) maxLng = lngCursor
    }
    // 外扩 halfWidthM 覆盖走廊与端点圆帽（PolylineCoverage 的段距离恒 ≥ 纬度差×scale）。
    val padMeters = halfWidthM * 1.05
    val latPad = (padMeters / (GeoMath.EARTH_RADIUS_M * Math.PI / 180.0)).coerceIn(0.0, 90.0)
    val paddedMinLat = (minLat - latPad).coerceAtLeast(-90.0)
    val paddedMaxLat = (maxLat + latPad).coerceAtMost(90.0)
    // 每度经度对应米数随 |lat| 增大而减小；x 分量按 cos(position.lat) 缩放，而纬度粗筛保证
    // |position.lat| ≤ 外扩后最大 |lat|，故用外扩后极值换算对包迹内任意位置都保守。
    // 另留 5% 余量吸收局部投影与真实大圆距离的微小偏差。
    val metersPerLngDegree = GeoMath.EARTH_RADIUS_M * Math.PI / 180.0 * cos(Math.toRadians(maxOf(abs(paddedMinLat), abs(paddedMaxLat))))
    val lngPadDeg = if (metersPerLngDegree > 0.0) (padMeters / metersPerLngDegree).coerceIn(0.0, 180.0) else 180.0
    return RouteBounds(
        minLat = paddedMinLat,
        maxLat = paddedMaxLat,
        arcStartLng = minLng,
        lngSpanDeg = maxLng - minLng,
        lngPadDeg = lngPadDeg
    )
}

object CollectionRouteMatcher {
    fun routeAt(routes: List<CompleteCollectionRoute>, position: LatLng, preferredId: Long? = null): CompleteCollectionRoute? {
        val covered = routes.filter { candidate ->
            val route = candidate.route
            if (candidate.samples.isEmpty() || !route.halfWidthM.isFinite()) return@filter false
            // 每 tick 先按外扩包围盒粗筛，位置明显不在走廊附近时直接排除；命中才解码几何并做精确段距离计算
            if (!route.expandedBounds { route.geometry() }.contains(position)) return@filter false
            val geometry = route.geometry()
            geometry.size >= 2 && PolylineCoverage.distanceMeters(position, geometry) <= route.halfWidthM
        }
        return covered.firstOrNull { it.route.id == preferredId } ?: covered.minByOrNull { route ->
            route.samples.minOf { GeoMath.distance(position, LatLng(it.location.lat, it.location.lng)) }
        }
    }

    fun samplesAt(route: CompleteCollectionRoute, position: LatLng): List<CompleteLocation> = route.samples
        .sortedBy { GeoMath.distance(position, LatLng(it.location.lat, it.location.lng)) }
        .take(3)
}
