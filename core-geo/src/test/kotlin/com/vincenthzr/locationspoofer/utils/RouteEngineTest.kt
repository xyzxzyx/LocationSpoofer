package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteEngineTest {

    private fun pointsJson(vararg latLng: Pair<Double, Double>): JSONArray {
        val arr = JSONArray()
        latLng.forEach { (lat, lng) ->
            arr.put(JSONObject().apply {
                put("lat", lat)
                put("lng", lng)
            })
        }
        return arr
    }

    /** 带每点 wait_sec 的路线 JSON：null 表示省略该键（覆盖 Hook 端解析回退路径） */
    private fun pointsJsonWithWait(vararg points: Triple<Double, Double, Double?>): JSONArray {
        val arr = JSONArray()
        points.forEach { (lat, lng, waitSec) ->
            arr.put(JSONObject().apply {
                put("lat", lat)
                put("lng", lng)
                if (waitSec != null) put("wait_sec", waitSec)
            })
        }
        return arr
    }

    private fun routeConfig(routeArray: JSONArray, speed: Double, startTimestamp: Long): JSONObject =
        JSONObject().apply {
            put("is_route_mode", true)
            put("route_points", routeArray)
            put("speed_m_s", speed)
            put("start_timestamp", startTimestamp)
        }

    @Test
    fun `non route mode falls back to the raw config coordinate`() {
        val config = JSONObject().apply {
            put("is_route_mode", false)
            put("lat", 31.5)
            put("lng", 120.5)
            put("sim_bearing", 88.0)
        }
        val motion = RouteEngine.calculateCurrentPosition(config, now = 0L)
        assertEquals(31.5, motion.lat, 0.0)
        assertEquals(120.5, motion.lng, 0.0)
        assertEquals(88f, motion.bearing)
        assertEquals(0f, motion.speed)
    }

    @Test
    fun `route mode with fewer than two points falls back to the raw config coordinate`() {
        val config = JSONObject().apply {
            put("is_route_mode", true)
            put("route_points", pointsJson(1.0 to 2.0))
            put("lat", 31.5)
            put("lng", 120.5)
        }
        val motion = RouteEngine.calculateCurrentPosition(config, now = 0L)
        assertEquals(31.5, motion.lat, 0.0)
        assertEquals(120.5, motion.lng, 0.0)
    }

    @Test
    fun `straight two-point route starts at the first point`() {
        // RouteEngine 按 JSONArray 实例缓存路线（命中要求是同一个数组对象），每个用例经
        // pointsJson() 新建 JSONArray 天然隔离，用例之间不会共享缓存条目。
        val start = 10.0 to 100.0
        val end = 10.02 to 100.0 // 正北方向，约 2.2km，明显不是闭环(缺口远大于30米阈值)
        val config = JSONObject().apply {
            put("is_route_mode", true)
            put("route_points", pointsJson(start, end))
            put("speed_m_s", 10.0)
            put("start_timestamp", 0L)
        }
        val motion = RouteEngine.calculateCurrentPosition(config, now = 0L)
        assertEquals(start.first, motion.lat, 1e-6)
        assertEquals(start.second, motion.lng, 1e-6)
    }

    @Test
    fun `straight two-point route with stop_at_destination stops exactly at the last point`() {
        val start = 10.0 to 100.0
        val end = 10.02 to 100.0
        val config = JSONObject().apply {
            put("is_route_mode", true)
            put("route_points", pointsJson(start, end))
            put("speed_m_s", 10.0)
            // start_timestamp 必须是正数——RouteEngine 把 <=0 的值当作"还没设置开始时间"，
            // 会直接拿 now 当起点，导致 elapsedSec 恒为 0，永远走不到终点。
            put("start_timestamp", 1L)
            put("stop_at_destination", true)
        }
        // 全程约 2.2km，10m/s 走完要 220s；给 10000s 保证早已到达终点。
        val motion = RouteEngine.calculateCurrentPosition(config, now = 10_000_000L)
        assertEquals(end.first, motion.lat, 1e-6)
        assertEquals(end.second, motion.lng, 1e-6)
        assertEquals(0f, motion.speed)
    }

    @Test
    fun `closed loop route treats the near-identical last point as returning to the start`() {
        // 首尾相距 6.6 米（小于 RouteEngine 30 米的闭环判定阈值），模拟 App 录制环形路线时
        // 停止点落在离起点 5~30 米处的真实缺口——30 米阈值正是为这类路线而设（原 5 米阈值会
        // 误判为折返：到达端点后位置后退 + bearing 反向 180°）。
        val a = LatLng(20.0, 110.0)
        val b = GeoMath.destination(a, 0.0, 1113.2) // 正北约 1113 米
        val c = GeoMath.destination(b, 90.0, 950.0) // 正东约 950 米
        val closeToA = GeoMath.destination(a, 45.0, 6.6) // 距起点 6.6 米：30 米新阈值下仍判闭环
        val config = JSONObject().apply {
            put("is_route_mode", true)
            put("route_points", pointsJson(a.lat to a.lng, b.lat to b.lng, c.lat to c.lng, closeToA.lat to closeToA.lng))
            put("speed_m_s", 5.0)
            // start_timestamp 必须是正数——RouteEngine 把 <=0 的值当作"还没设置开始时间"，
            // 会直接拿 now 当起点，导致 elapsedSec 恒为 0；t=0 时闭环与折返两分支输出相同，
            // 无法验证"越过总长后绕回起点"。
            put("start_timestamp", 1L)
            // realism_level=0(OFF) 且不写 speed_fluctuation_pct（默认 0）：traveled = speed*elapsed 精确无扰动，
            // 断言无需为 MotionRealism 的噪声留余量。
            put("realism_level", 0)
        }
        val path = RoutePath(listOf(a, b, c, closeToA))
        assertTrue(path.isClosedLoop)
        // 起步瞬间（traveled=0）应正好在起点 a
        val atStart = RouteEngine.calculateCurrentPosition(config, now = 1L)
        assertEquals(a.lat, atStart.lat, 1e-6)
        assertEquals(a.lng, atStart.lng, 1e-6)
        assertTrue(atStart.speed > 0f)
        // 走完一圈再 30 米：闭环越过总长后从起点继续向前绕，位置回到距起点 30 米处，
        // bearing 仍沿第一段前进方向（≈0°）。若闭环判定回归（如退回 5 米阈值），该缺口路线
        // 会被判为折返：位置从端点 closeToA 折回（距起点约 36 米而非 30 米），bearing 变为
        // 折返方向（≈40°），两条断言同时失败。
        val total = path.totalDistance
        val now = 1L + ((total + 30.0) / 5.0 * 1000L).toLong()
        val lap = RouteEngine.calculateCurrentPosition(config, now = now)
        assertEquals(30.0, GeoMath.distance(a, LatLng(lap.lat, lap.lng)), 1.0)
        assertEquals(GeoMath.bearing(a, b).toDouble(), lap.bearing.toDouble(), 1.0)
    }

    private fun joystickConfig(speed: Double, bearing: Double, startTimestamp: Long) = JSONObject().apply {
        put("is_route_mode", false)
        put("sim_mode", "JOYSTICK")
        put("lat", 31.5)
        put("lng", 120.5)
        put("sim_bearing", bearing)
        put("speed_m_s", speed)
        put("start_timestamp", startTimestamp)
    }

    @Test
    fun `joystick mode extrapolates along the bearing between config writes`() {
        val motion = RouteEngine.calculateCurrentPosition(joystickConfig(5.0, 0.0, 1_000L), now = 2_000L)
        // 正北 5 m/s 走 1 秒 ≈ 纬度增加 5 / 111 km
        assertEquals(31.5 + 5.0 / 111_320.0, motion.lat, 1e-6)
        assertEquals(120.5, motion.lng, 1e-9)
        assertEquals(5f, motion.speed)
    }

    @Test
    fun `joystick extrapolation is capped when the app stops writing config`() {
        val capped = RouteEngine.calculateCurrentPosition(joystickConfig(5.0, 90.0, 1_000L), now = 61_000L)
        val atCap = RouteEngine.calculateCurrentPosition(joystickConfig(5.0, 90.0, 1_000L), now = 4_000L)
        assertEquals(atCap.lng, capped.lng, 1e-12)
        assertTrue(capped.lng > 120.5)
    }

    @Test
    fun `released joystick stays at the written coordinate`() {
        val motion = RouteEngine.calculateCurrentPosition(joystickConfig(0.0, 45.0, 1_000L), now = 5_000L)
        assertEquals(31.5, motion.lat, 0.0)
        assertEquals(120.5, motion.lng, 0.0)
        assertEquals(0f, motion.speed)
    }

    @Test
    fun `route resumes from the paused distance offset`() {
        // 一条正北方向约 1113 米的直线路线
        val route = pointsJson(0.0 to 0.0, 0.01 to 0.0)
        fun cfg(offset: Double, start: Long) = JSONObject().apply {
            put("is_route_mode", true)
            put("route_points", route)
            put("speed_m_s", 2.0)
            put("start_timestamp", start)
            put("route_distance_offset", offset)
        }
        val paused = RouteEngine.calculateCurrentPosition(cfg(0.0, 1_000L), now = 101_000L) // 走了 200 米时暂停
        val resumed = RouteEngine.calculateCurrentPosition(cfg(200.0, 500_000L), now = 500_000L) // 继续的瞬间
        assertEquals(paused.lat, resumed.lat, 1e-9)
        val later = RouteEngine.calculateCurrentPosition(cfg(200.0, 500_000L), now = 510_000L)
        assertEquals(220.0 / 111_320.0, later.lat, 2e-6)
    }

    @Test
    fun `route altitude follows the terrain within the configured range`() {
        fun cfg(variation: Double?) = JSONObject().apply {
            put("is_route_mode", true)
            put("route_points", pointsJson(40.0 to 116.0, 40.05 to 116.0))
            put("speed_m_s", 1.4)
            put("start_timestamp", 1_000_000L)
            put("altitude", 80.0)
            put("realism_level", 2)
            variation?.let { put("altitude_variation_m", it) }
        }
        assertEquals(80.0, RouteEngine.realisticAltitude(cfg(0.0), now = 2_000_000L), 0.0)

        val values = (0..3600 step 5).map { RouteEngine.realisticAltitude(cfg(30.0), now = 1_000_000L + it * 1000L) }
        assertTrue(values.all { it in 50.0..110.0 })
        assertTrue(values.max() - values.min() > 5.0)
        // 相邻 5 秒（步行 7 米）的海拔变化不超过坡度上限加漂移
        assertTrue(values.zipWithNext { a, b -> kotlin.math.abs(b - a) }.max() < 7 * 0.08 + 0.5)

        // 旧版配置没有变化范围字段时按随机强度的漂移幅度（中档 ±3 米）处理
        val legacy = (0..600 step 10).map { RouteEngine.realisticAltitude(cfg(null), now = 1_000_000L + it * 1000L) }
        assertTrue(legacy.all { it in 77.0..83.0 })
    }

    // ---- 红绿灯停留（B17-F6）：Hook 端从 route_points 解析 wait_sec，按 waitSec*speed 折算停留 ----
    // App 端 ConfigMotionSink.writeRoute 以 {"lat","lng","wait_sec"} 下发；这里对齐 RoutePathTest 的
    // 折算口径（停留期位置钉在点上、速度 0、几何不因折算漂移）验证两端共用同一几何。

    @Test
    fun `route wait_sec pins the position at the point for the configured duration`() {
        // a→b 正东 1000 米（b 由目的地公式生成），a 停 10 秒，2 m/s：[0, 20) 折算距离停在 a
        val a = LatLng(30.0, 120.0)
        val b = GeoMath.destination(a, 90.0, 1000.0)
        val config = routeConfig(
            pointsJsonWithWait(
                Triple(a.lat, a.lng, 10.0),
                Triple(b.lat, b.lng, null) // 末点不带 wait_sec 键：缺失按 0 处理
            ),
            speed = 2.0, startTimestamp = 1_000L
        )
        // 5 秒：折算距离 10 米，落在 a 的停留区间 [0, 20)——钉在起点，速度 0
        val duringWait = RouteEngine.calculateCurrentPosition(config, now = 6_000L)
        assertEquals(a.lat, duringWait.lat, 1e-9)
        assertEquals(a.lng, duringWait.lng, 1e-9)
        assertEquals(0f, duringWait.speed)
        // 15 秒（折算 30 米）：停留已走完，行进 10 米（30 - 20 折算停留），无真实度速度浮动
        val afterWait = RouteEngine.calculateCurrentPosition(config, now = 16_000L)
        assertEquals(10.0, GeoMath.distance(a, LatLng(afterWait.lat, afterWait.lng)), 0.1)
    }

    @Test
    fun `route without wait_sec keeps pure geometry unchanged`() {
        // 同一条路线：wait_sec 全缺省时与无停留语义的旧行为逐点一致（回归护栏，防折算误伤）
        val start = 10.0 to 100.0
        val end = 10.02 to 100.0
        val config = routeConfig(pointsJson(start, end), speed = 10.0, startTimestamp = 1L)
        // now 取 1 + 30000：elapsedSec 恰为 30 → 300 米 ≈ 纬度 300/111320 度
        val motion = RouteEngine.calculateCurrentPosition(config, now = 30_001L)
        assertEquals(start.first + 300.0 / 111_320.0, motion.lat, 1e-6)
        assertTrue(motion.speed > 0f)
    }

    @Test
    fun `route wait_sec at mid-route point delays arrival on the hook side`() {
        // 0→0.01 正北约 1113 米，终点停 15 秒、2 m/s：折算到达点 = 1113.2 + 30，停留期内钉在终点
        val config = routeConfig(
            pointsJsonWithWait(Triple(0.0, 0.0, null), Triple(0.01, 0.0, 15.0)),
            speed = 2.0, startTimestamp = 1_000L
        )
        // 570 秒：几何已走完 1113.2 米，但末点停留区间 [1113.2, 1143.2) 尚未走完
        val inWait = RouteEngine.calculateCurrentPosition(config, now = 571_000L)
        assertEquals(0.01, inWait.lat, 1e-9)
        assertEquals(0.0, inWait.lng, 1e-9)
        assertEquals(0f, inWait.speed)
        // 590 秒：折算 1180 米 > 停留结束 1143.2，开始折返（非闭环路线），离终点约 36.8 米
        val afterWait = RouteEngine.calculateCurrentPosition(config, now = 591_000L)
        assertTrue(GeoMath.distance(LatLng(0.01, 0.0), LatLng(afterWait.lat, afterWait.lng)) > 30.0)
    }

    @Test
    fun `route wait_sec missing malformed or negative falls back to zero`() {
        // wait_sec 为字符串坏值：optDouble 解析失败回退默认 0，路线退化为纯几何（不抛异常、不误停）
        val a = LatLng(30.0, 120.0)
        val b = GeoMath.destination(a, 90.0, 2000.0) // 正东 2000 米，路线有效（两点不重合）
        val arr = JSONArray()
        arr.put(JSONObject().put("lat", a.lat).put("lng", a.lng))
        arr.put(JSONObject().put("lat", b.lat).put("lng", b.lng).put("wait_sec", "not-a-number"))
        val config = routeConfig(arr, speed = 2.0, startTimestamp = 1_000L)
        // 10 秒 = 20 米：坏值按 0 处理后恰好沿第一段走 20 米（若坏值被当成停留则距离为 0）
        val motion = RouteEngine.calculateCurrentPosition(config, now = 11_000L)
        assertEquals(20.0, GeoMath.distance(a, LatLng(motion.lat, motion.lng)), 0.1)
    }
}
