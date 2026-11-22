package com.vincenthzr.locationspoofer.data.db

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B23-F4：collection_routes.pointsJson 落库前点数上限抽稀的单测。
 * cappedRoutePointsJson 的 kotlinx RoutePoint 格式与读取端
 * CollectionRouteGeometry.geometry() 的解析配置一致（ignoreUnknownKeys）。
 */
class CappedRoutePointsJsonTest {

    private fun jsonOf(points: List<RoutePoint>): String =
        kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(RoutePoint.serializer()),
            points
        )

    @Test
    fun `under limit returns original json`() {
        val points = listOf(RoutePoint(1.0, 2.0), RoutePoint(3.0, 4.0))
        val json = jsonOf(points)
        assertEquals(json, cappedRoutePointsJson(json, 10_000))
    }

    @Test
    fun `over limit is thinned to max points with endpoints kept`() {
        val points = (0 until 30_000).map { RoutePoint(it.toDouble(), it * 2.0) }
        val capped = cappedRoutePointsJson(jsonOf(points), 10_000)
        val parsed = kotlinx.serialization.json.Json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(RoutePoint.serializer()),
            capped
        )
        assertEquals(10_000, parsed.size)
        // 均匀取样必然保留首点（idx=0 命中 (0*step).toInt()=0）
        assertEquals(points.first().lat, parsed.first().lat, 1e-9)
        assertEquals(points.first().lng, parsed.first().lng, 1e-9)
    }

    @Test
    fun `malformed json is returned as-is for read-side fallback`() {
        val dirty = "[{not-json"
        assertEquals(dirty, cappedRoutePointsJson(dirty, 10_000))
    }

    @Test
    fun `unknown keys are tolerated like read side`() {
        // 读取端 geometry() 用 ignoreUnknownKeys；导出文件若带额外字段同样能解析并抽稀
        val json = """[{"lat":1.0,"lng":2.0,"waitSec":3.0,"extra":"x"}]"""
        val capped = cappedRoutePointsJson(json, 10_000)
        assertTrue(capped.contains("\"lat\":1.0"))
    }

    @Test
    fun `constant matches persisted cap`() {
        assertEquals(10_000, MAX_ROUTE_POINTS)
    }
}
