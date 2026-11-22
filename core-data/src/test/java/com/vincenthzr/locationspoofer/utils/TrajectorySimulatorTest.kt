package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.model.SimulatedLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class TrajectorySimulatorTest {

    @Test
    fun `getModeParams returns the documented speed and jitter presets`() {
        assertEquals(TrajectorySimulator.ModeParams(1.4, 2.0, 5.0), TrajectorySimulator.getModeParams("WALKING"))
        assertEquals(TrajectorySimulator.ModeParams(3.0, 3.0, 8.0), TrajectorySimulator.getModeParams("RUNNING"))
        assertEquals(TrajectorySimulator.ModeParams(5.5, 0.0, 3.0), TrajectorySimulator.getModeParams("CYCLING"))
        assertEquals(TrajectorySimulator.ModeParams(15.0, 0.0, 2.0), TrajectorySimulator.getModeParams("DRIVING"))
        assertEquals(TrajectorySimulator.ModeParams(0.0, 0.0, 2.0), TrajectorySimulator.getModeParams("STILL"))
        assertEquals(TrajectorySimulator.ModeParams(0.0, 0.0, 2.0), TrajectorySimulator.getModeParams("unknown-mode"))
    }

    @Test
    fun `calculateSimulatedLocation returns the exact start point when elapsed time is not positive`() {
        val result = TrajectorySimulator.calculateSimulatedLocation(
            baseLat = 30.0,
            baseLng = 120.0,
            startTimestamp = 1_000L,
            simModeName = "DRIVING",
            bearingDeg = 45f,
            currentTime = 1_000L,
            enableJitter = false
        )
        assertEquals(30.0, result.lat, 0.0)
        assertEquals(120.0, result.lng, 0.0)
        assertEquals(0f, result.speed)
        assertEquals(45f, result.bearing)
    }

    @Test
    fun `calculateSimulatedLocation moving due north keeps longitude fixed`() {
        // 从赤道(0,0)朝正北(bearing=0)走，经度理论上应保持不变(球面几何的特例)。
        val speedMs = 15.0 // DRIVING
        val elapsedSec = 100.0
        val distance = speedMs * elapsedSec
        val earthRadius = 6378137.0
        val expectedLatDelta = Math.toDegrees(distance / earthRadius)

        val result = TrajectorySimulator.calculateSimulatedLocation(
            baseLat = 0.0,
            baseLng = 0.0,
            startTimestamp = 0L,
            simModeName = "DRIVING",
            bearingDeg = 0f,
            currentTime = (elapsedSec * 1000).toLong(),
            enableJitter = false
        )

        assertEquals(expectedLatDelta, result.lat, 1e-9)
        assertEquals(0.0, result.lng, 1e-9)
        assertEquals(speedMs.toFloat(), result.speed)
        assertEquals(5.0f, result.accuracy) // enableJitter=false 时精度固定为基准值
        assertEquals(10.0, result.altitude, 0.0) // enableJitter=false 时海拔固定为基准值
    }

    @Test
    fun `calculateSimulatedLocation moving due east keeps latitude fixed at the equator`() {
        val speedMs = 15.0
        val elapsedSec = 100.0
        val distance = speedMs * elapsedSec
        val earthRadius = 6378137.0
        val expectedLngDelta = Math.toDegrees(distance / earthRadius)

        val result = TrajectorySimulator.calculateSimulatedLocation(
            baseLat = 0.0,
            baseLng = 0.0,
            startTimestamp = 0L,
            simModeName = "DRIVING",
            bearingDeg = 90f,
            currentTime = (elapsedSec * 1000).toLong(),
            enableJitter = false
        )

        assertEquals(0.0, result.lat, 1e-9)
        assertEquals(expectedLngDelta, result.lng, 1e-9)
    }

    @Test
    fun `calculateSimulatedLocation with jitter enabled keeps accuracy and altitude within documented bounds`() {
        val result = TrajectorySimulator.calculateSimulatedLocation(
            baseLat = 31.2304,
            baseLng = 121.4737,
            startTimestamp = 0L,
            simModeName = "WALKING",
            bearingDeg = 10f,
            currentTime = 5_000L,
            enableJitter = true
        )
        assertTrue(result.accuracy in 2.0f..50.0f)
        assertTrue(result.altitude in 0.0..100.0)
    }

    @Test
    fun `calculateRoutePosition with fewer than two points returns that point with zero speed`() {
        val single = TrajectorySimulator.calculateRoutePosition(
            points = listOf(RoutePoint(10.0, 20.0)),
            startTimestamp = 0L,
            simModeName = "DRIVING",
            currentTime = 5_000L
        )
        assertEquals(10.0, single.lat, 0.0)
        assertEquals(20.0, single.lng, 0.0)
        assertEquals(0f, single.speed)

        val empty = TrajectorySimulator.calculateRoutePosition(
            points = emptyList(),
            startTimestamp = 0L,
            simModeName = "DRIVING",
            currentTime = 5_000L
        )
        assertEquals(0.0, empty.lat, 0.0)
        assertEquals(0.0, empty.lng, 0.0)
    }

    @Test
    fun `calculateRoutePosition starts at the first point when elapsed time is not positive`() {
        val points = listOf(RoutePoint(10.0, 20.0), RoutePoint(11.0, 21.0))
        val result = TrajectorySimulator.calculateRoutePosition(
            points = points,
            startTimestamp = 10_000L,
            simModeName = "DRIVING",
            currentTime = 10_000L
        )
        assertEquals(10.0, result.lat, 0.0)
        assertEquals(20.0, result.lng, 0.0)
    }

    @Test
    fun `calculateRoutePosition on a straight two-point route stops at the end point after enough time`() {
        val from = RoutePoint(22.0, 114.0)
        val to = RoutePoint(22.01, 114.0) // 正北方向，约 1.1km
        val points = listOf(from, to)
        val speedMs = 15.0 // DRIVING

        // 非闭环路线没有折返逻辑("走到终点后原路折返、来回往复"是 core-geo RoutePath.positionAt
        // 的语义，不属于本函数)：实现走完全程后 from==to=lastPoint（非闭环分支 !found 路径），
        // segLenFinal==0、interpDist==0，位置从此冻结在末点。
        // 半程时间点：位置应落在 from/to 之间。
        val halfTimeMs = 40_000L // 40s * 15m/s = 600m，小于全程约1.1km，肯定还在 from->to 这一段上
        val result = TrajectorySimulator.calculateRoutePosition(
            points = points,
            startTimestamp = 0L,
            simModeName = "DRIVING",
            currentTime = halfTimeMs,
            enableJitter = false
        )
        // 走了一段之后纬度应该介于 from 和 to 之间，且明显大于起点
        assertTrue(result.lat > from.lat)
        assertTrue(result.lat < to.lat)
        // 经度理论上不变(正北方向)
        assertEquals(from.lng, result.lng, 1e-6)

        // 走完全程之后（15m/s × 200s = 3000m > 全程约1.1km）：位置精确冻结在末点而非折返。
        // delta 1e-9（约0.1mm）仅吸收 toRadians/toDegrees 往返的浮点舍入；若实现被改为折返
        // 语义或末点冻结被破坏，此断言会失败。
        val endResult = TrajectorySimulator.calculateRoutePosition(
            points = points,
            startTimestamp = 0L,
            simModeName = "DRIVING",
            currentTime = 200_000L,
            enableJitter = false
        )
        assertEquals(to.lat, endResult.lat, 1e-9)
        assertEquals(to.lng, endResult.lng, 1e-9)
        // 冻结段 from==to：速度必须同步为 0（帧内一致性，见 calculateRoutePosition 末尾
        // "帧内一致性（B29-F2）"注释处），坐标静止而速度非 0 属于回归。
        assertEquals(0f, endResult.speed)
    }

    @Test
    fun `calculateRoutePosition with all points identical returns the first point at rest instead of hanging`() {
        // 回归用例（HANDOFF P1-8 / B29-F1）：所有点坐标相同（>=2 个）、waitSec=0、speed>0(DRIVING)
        // 的退化输入，历史上使 calculateRoutePosition 的 isLoop 分支 while(true) 永远 break 不出去
        // （fullLoopDistance==0，remainingDist 每圈不减反增）而挂死。
        // 生产侧防护位于 TrajectorySimulator.calculateRoutePosition isLoop 分支的
        // "退化路线防护（B29-F1）"注释处（编写本用例时在 TrajectorySimulator.kt:183-189，
        // 行号会随编辑漂移，以注释标记为准）：fullLoopDistance 非有限或 <=0 时直接返回首点静止位置。
        // 用守护线程 + join 超时包一层：若该防护被回退，本断言在 5s 后以明确失败信号退出，
        // 而不是把整个测试进程挂死（daemon 线程不会阻止 JVM 退出）。
        val outcome = AtomicReference<SimulatedLocation?>()
        val worker = Thread {
            outcome.set(
                TrajectorySimulator.calculateRoutePosition(
                    points = listOf(RoutePoint(22.0, 114.0), RoutePoint(22.0, 114.0)),
                    startTimestamp = 0L,
                    simModeName = "DRIVING",
                    currentTime = 60_000L,
                    enableJitter = false
                )
            )
        }
        worker.isDaemon = true
        worker.start()
        worker.join(5_000)
        assertTrue(
            "calculateRoutePosition 在全同点退化输入上 5s 内未返回（疑似挂死）：" +
                "isLoop 分支的\"退化路线防护（B29-F1）\"可能被回退，见 TrajectorySimulator.kt",
            !worker.isAlive
        )
        // 防护路径不做三角函数插值，坐标必须逐位精确等于首点，且是静止位置（speed==0）
        val result = outcome.get()!!
        assertEquals(22.0, result.lat, 0.0)
        assertEquals(114.0, result.lng, 0.0)
        assertEquals(0f, result.speed)
    }
}
