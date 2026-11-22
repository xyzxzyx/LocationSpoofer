package com.vincenthzr.locationspoofer.viewmodel

import com.vincenthzr.locationspoofer.data.db.SavedRouteEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B23-F4：saved_routes 导入路径 pointsJson 抽稀的单测。
 * cappedPointsJson 按 org.json 对象数组处理（lat/lng/wait_sec），与写入端
 * LocationRepository.routePointsToJson、读取端 MainViewModelSettings 的键名一致：
 * 抽稀重序列化不得把 wait_sec 改写成 waitSec（否则红绿灯停留静默丢失）。
 */
class CappedPointsJsonTest {

    private fun entityWith(points: String) = SavedRouteEntity(name = "r", pointsJson = points)

    private fun objectsJson(count: Int): String {
        val arr = org.json.JSONArray()
        for (i in 0 until count) {
            arr.put(org.json.JSONObject().put("lat", i * 1.0).put("lng", i * 2.0).put("wait_sec", i * 0.5))
        }
        return arr.toString()
    }

    @Test
    fun `under limit returns original json`() {
        val json = objectsJson(100)
        assertEquals(json, entityWith(json).cappedPointsJson(10_000))
    }

    @Test
    fun `over limit is thinned to max points`() {
        val capped = entityWith(objectsJson(12_000)).cappedPointsJson(10_000)
        val arr = org.json.JSONArray(capped)
        assertEquals(10_000, arr.length())
    }

    @Test
    fun `wait_sec key survives thinning`() {
        val capped = entityWith(objectsJson(20_000)).cappedPointsJson(10_000)
        val arr = org.json.JSONArray(capped)
        val first = arr.getJSONObject(0)
        // 抽稀后键名仍为 wait_sec：读取端 optDouble("wait_sec") 不落 0
        assertTrue(first.has("wait_sec"))
        assertEquals(0.0, first.optDouble("wait_sec", -1.0), 1e-9)
        assertTrue(!first.has("waitSec"))
    }

    @Test
    fun `first point kept and sampling follows repo-wide uniform formula`() {
        val count = 25_000
        val capped = entityWith(objectsJson(count)).cappedPointsJson(10_000)
        val arr = org.json.JSONArray(capped)
        assertEquals(10_000, arr.length())
        // idx=0 命中 (0*step).toInt()=0：首点必保留
        assertEquals(0.0, arr.getJSONObject(0).getDouble("lat"), 1e-9)
        // 全库统一抽稀公式 (idx*step).toInt()：step=2.5 时末点为 lat=9999*2.5=24997（不保证末点，与
        // EnvironmentDao/LocateRepository 既有抽稀行为一致）
        assertEquals(24_997.0, arr.getJSONObject(arr.length() - 1).getDouble("lat"), 1e-9)
    }

    @Test
    fun `malformed json is returned as-is for read-side fallback`() {
        val dirty = "[{not-json"
        assertEquals(dirty, entityWith(dirty).cappedPointsJson(10_000))
    }

    @Test
    fun `legacy kotlinx format without wait_sec is still thinned`() {
        // 旧导出（kotlinx RoutePoint 序列化、无 wait_sec 键）也按对象数组抽稀，原对象原样保留
        val json = """[{"lat":1.0,"lng":2.0,"waitSec":3.0}]"""
        assertEquals(json, entityWith(json).cappedPointsJson(10_000))
    }
}
