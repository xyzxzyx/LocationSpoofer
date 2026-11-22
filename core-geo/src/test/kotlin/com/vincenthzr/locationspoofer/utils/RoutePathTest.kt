package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutePathTest {

    private val a = LatLng(30.0, 120.0)
    private val b = GeoMath.destination(a, 90.0, 1000.0) // 正东 1000 米

    @Test
    fun `destination and distance are consistent`() {
        assertEquals(1000.0, GeoMath.distance(a, b), 0.01)
        assertEquals(90.0, GeoMath.bearing(a, b).toDouble(), 0.01)
    }

    @Test
    fun `open route goes back and forth`() {
        val path = RoutePath(listOf(a, b))
        assertFalse(path.isClosedLoop)
        val out = path.positionAt(400.0, stopAtDestination = false)
        assertEquals(400.0, GeoMath.distance(a, LatLng(out.lat, out.lng)), 0.5)
        assertEquals(90.0, out.bearing.toDouble(), 0.5)
        val back = path.positionAt(1600.0, stopAtDestination = false) // 折返途中，距起点 400 米
        assertEquals(400.0, GeoMath.distance(a, LatLng(back.lat, back.lng)), 0.5)
        assertEquals(270.0, back.bearing.toDouble(), 0.5)
    }

    @Test
    fun `closed loop keeps going forward`() {
        val c = GeoMath.destination(b, 0.0, 1000.0)
        val path = RoutePath(listOf(a, b, c, a))
        assertTrue(path.isClosedLoop)
        val lap = path.positionAt(path.totalDistance + 300.0, stopAtDestination = false)
        assertEquals(300.0, GeoMath.distance(a, LatLng(lap.lat, lap.lng)), 0.5)
        // 接缝帧对（ε=0.01m）：末点严格等于起点时跨缝位置连续（缝跳≈0，缝两侧各距 a 约 ε），
        // bearing 分别为上一段 c→a 与下一段 a→b 的方向，无 180° 反向——钉住现状行为
        val eps = 0.01
        val before = path.positionAt(path.totalDistance - eps, stopAtDestination = false)
        assertEquals(eps, GeoMath.distance(a, LatLng(before.lat, before.lng)), 0.5)
        assertEquals(GeoMath.bearing(c, a).toDouble(), before.bearing.toDouble(), 0.5)
        val after = path.positionAt(path.totalDistance + eps, stopAtDestination = false)
        assertEquals(eps, GeoMath.distance(a, LatLng(after.lat, after.lng)), 0.5)
        assertEquals(GeoMath.bearing(a, b).toDouble(), after.bearing.toDouble(), 0.5)
    }

    @Test
    fun `recorded loop with small endpoint gap is treated as closed`() {
        // 手工/App 录制环形路线：停止点常停在离起点 5~30 米处（原 5 米阈值会误判为折返路线，
        // 到达端点时位置后退 + bearing 反向 180°，目标 App 校验出负向速度尖峰导致路线段标红）
        val end = GeoMath.destination(a, 45.0, 6.6)
        val path = RoutePath(listOf(a, end))
        assertTrue(path.isClosedLoop)
        // 越过总长后继续向前，不折返
        val lap = path.positionAt(path.totalDistance + 3.0, stopAtDestination = false)
        assertEquals(3.0, GeoMath.distance(a, LatLng(lap.lat, lap.lng)), 0.5)
        // 接缝帧对（ε=0.01m）：缝前钉在 end、缝后落回 a→end 起始段，跨缝单帧后退 ≈ 缺口 6.6m
        assertLoopSeam(path, end)
    }

    @Test
    fun `recorded loop at the 30m threshold jumps the whole gap in one frame at the seam`() {
        // 闭环判定阈值上限：首尾缺口恰取 30 米（球面距离实测 29.999999998204586 < 30，仍判闭环）。
        // 现状钉住（RoutePath.positionAt 对 isClosedLoop 路线 traveled % totalDistance 直接归零）：
        // 跨缝单帧后退 ≈ 缺口（此处 ≈30m，为 30m 阈值允许的最大单帧瞬移）——若确认不可接受并把
        // 首尾缺口桥接为虚拟闭合段平滑走过，本用例与 assertLoopSeam 需同步改为缝两侧逐帧连续位移。
        val end = GeoMath.destination(a, 45.0, 30.0)
        val path = RoutePath(listOf(a, end))
        assertTrue(path.isClosedLoop)
        assertLoopSeam(path, end)
    }

    /**
     * 缺口环的闭环接缝帧对（ε=0.01m）：totalDistance-ε 钉在终点 end、bearing 仍为 a→end 段方向；
     * totalDistance+ε 按现状落回 a 附近的 a→end 起始段（bearing 同为 a→end）——
     * 跨缝单帧后退 ≈ 缺口（≤30m）是当前实现行为（positions 在同一 45° 直线上，跳变量 = gap - 2ε）。
     */
    private fun assertLoopSeam(path: RoutePath, end: LatLng) {
        val eps = 0.01
        val before = path.positionAt(path.totalDistance - eps, stopAtDestination = false)
        assertEquals(eps, GeoMath.distance(end, LatLng(before.lat, before.lng)), 0.5)
        assertEquals(GeoMath.bearing(a, end).toDouble(), before.bearing.toDouble(), 0.5)
        val after = path.positionAt(path.totalDistance + eps, stopAtDestination = false)
        assertEquals(eps, GeoMath.distance(a, LatLng(after.lat, after.lng)), 0.5)
        assertEquals(GeoMath.bearing(a, end).toDouble(), after.bearing.toDouble(), 0.5)
        val jump = GeoMath.distance(LatLng(before.lat, before.lng), LatLng(after.lat, after.lng))
        assertEquals(GeoMath.distance(a, end), jump, 0.1)
    }

    @Test
    fun `stops at the destination when requested`() {
        val path = RoutePath(listOf(a, b))
        val end = path.positionAt(5000.0, stopAtDestination = true)
        assertTrue(end.arrived)
        assertEquals(b.lat, end.lat, 1e-9)
        assertEquals(b.lng, end.lng, 1e-9)
    }

    // ---- 红绿灯停留语义（B17-F6）：waitSec*speed 折算进累计距离 ----
    // 生产调用方 MotionController.tick(:369)/pause(:236) 与 Hook 端 RouteEngine.calculateCurrentPosition
    // 都传入 preset 速度；下面的断言按同一口径钉住"停留期位置不动、时长正确、前后行为不变"。

    @Test
    fun `no waits and no speed reproduces the pure geometry`() {
        val path = RoutePath(listOf(a, b), listOf(15.0, 0.0))
        // speed=0（未传）时停留区间为空：与不带 waitSec 的 RoutePath 完全一致
        val withWaits = path.positionAt(400.0, stopAtDestination = false)
        assertEquals(400.0, GeoMath.distance(a, LatLng(withWaits.lat, withWaits.lng)), 0.5)
        assertFalse(withWaits.waiting)
    }

    @Test
    fun `point wait pins the position for the configured duration`() {
        // a → b 正东 1000 米；a 停 10 秒。2 m/s 时：[0,20) 停在 a，20 米后开始前进
        val path = RoutePath(listOf(a, b), listOf(10.0, 0.0))
        val duringWait = path.positionAt(10.0, stopAtDestination = false, speedMs = 2.0)
        assertEquals(a.lat, duringWait.lat, 1e-9)
        assertEquals(a.lng, duringWait.lng, 1e-9)
        assertTrue(duringWait.waiting)

        // 停留刚结束：恰好在 a 点、已不在停留态
        val justDeparted = path.positionAt(20.0 + 1e-9, stopAtDestination = false, speedMs = 2.0)
        assertFalse(justDeparted.waiting)
        // 停留走完后行进正常：折算距离 30 → 几何 30 米（10s 停留占掉 20 折算米）
        val moving = path.positionAt(40.0, stopAtDestination = false, speedMs = 2.0)
        assertEquals(20.0, GeoMath.distance(a, LatLng(moving.lat, moving.lng)), 0.5)
        assertFalse(moving.waiting)
    }

    @Test
    fun `mid-route point wait delays arrival without shifting geometry`() {
        val path = RoutePath(listOf(a, b), listOf(0.0, 15.0))
        // 2 m/s：到达 b 的折算距离 = 1000 + 15*2 = 1030 米
        val beforeArrival = path.positionAt(1010.0, stopAtDestination = false, speedMs = 2.0)
        // 1010 落在 [1000+0, 1030) 停留区间：钉在 b，速度上报方会按 0 处理
        assertTrue(beforeArrival.waiting)
        assertEquals(b.lat, beforeArrival.lat, 1e-9)
        assertEquals(b.lng, beforeArrival.lng, 1e-9)

        // 停留结束继续走（闭环不成立则折返）：离开 b 后按折返几何回程
        val afterWait = path.positionAt(1040.0, stopAtDestination = false, speedMs = 2.0)
        assertFalse(afterWait.waiting)
        // 折返 10 米：距 a 1000-10=990 米处
        assertEquals(990.0, GeoMath.distance(a, LatLng(afterWait.lat, afterWait.lng)), 0.5)
    }

    @Test
    fun `stopAtDestination waits through the last point before arriving`() {
        val path = RoutePath(listOf(a, b), listOf(0.0, 15.0))
        val inWait = path.positionAt(1015.0, stopAtDestination = true, speedMs = 2.0)
        // 停留期内尚未"到达"（到达在停留走完后）：钉在 b
        assertTrue(inWait.waiting)
        assertFalse(inWait.arrived)
        assertEquals(b.lat, inWait.lat, 1e-9)

        val arrived = path.positionAt(2000.0, stopAtDestination = true, speedMs = 2.0)
        assertTrue(arrived.arrived)
        assertEquals(b.lat, arrived.lat, 1e-9)
    }

    @Test
    fun `closed loop wait wraps consistently each lap`() {
        val c = GeoMath.destination(b, 0.0, 1000.0)
        // a→b→c→a 三角闭环（c→a 为对角约 1414 米），a 停 5 秒、2 m/s：
        // 一圈折算长度 = totalDistance + 5*2，
        // 起点停留计在每圈开头（折算 [0, 5*speed)）
        val path = RoutePath(listOf(a, b, c, a), listOf(5.0, 0.0, 0.0, 0.0))
        assertTrue(path.isClosedLoop)
        val lap = path.totalDistance + 5.0 * 2.0
        val lapWait = path.positionAt(6.0, stopAtDestination = false, speedMs = 2.0)
        // 每圈开头先停在 a（第 0 点停留区间 [0, 5*2)）
        assertTrue(lapWait.waiting)
        assertEquals(a.lat, lapWait.lat, 1e-9)
        // 停留结束继续前进：折算 16 → 剩 6 米沿第一段
        val moving = path.positionAt(16.0, stopAtDestination = false, speedMs = 2.0)
        assertFalse(moving.waiting)
        assertEquals(6.0, GeoMath.distance(a, LatLng(moving.lat, moving.lng)), 0.5)
        // 第二圈同样回到 a 停留：lap + 6 折算落回第 0 点停留区间
        val secondLap = path.positionAt(lap + 6.0, stopAtDestination = false, speedMs = 2.0)
        assertTrue(secondLap.waiting)
        assertEquals(a.lat, secondLap.lat, 1e-9)
    }

    @Test
    fun `waitSecs are sanitized for restore round-trips`() {
        // 负值/非有限钳 0、缺省补 0：MotionController.requestRouteWrite 依此还原 waitSec 下发
        val path = RoutePath(listOf(a, b), listOf(-5.0, Double.NaN))
        assertEquals(listOf(0.0, 0.0), path.waitSecs)
        assertEquals(15.0, RoutePath(listOf(a, b), listOf(15.0)).waitSecs[0], 1e-12)
    }

    // ---- B23-X2 回归：多点路线（100+ 段、含零长段）下二分查找与 HEAD 线性扫描逐点一致 ----
    // 参考实现按 speed=0（纯几何）口径重写 HEAD 的 O(n) 线性扫描 + 折回/闭环取模映射，
    // 对每个累计端点（含零长段产生的重复累计值）与段内采样逐一断言位置相同。

    /** 段长模式：i%7∈{0,3} 为零长段（含首段 0 与末段 119），其余 varied */
    private fun stepLen(i: Int): Double = when (i % 7) {
        0, 3 -> 0.0
        1 -> 30.0
        2 -> 55.0
        4 -> 12.5
        5 -> 47.0
        else -> 21.0
    }

    /** 与 positionAt 相同的 traveled→along 映射（speed=0）：闭环取模，开路线 forward/折回镜像 */
    private fun alongOf(traveled: Double, total: Double, closed: Boolean): Double {
        val t = traveled.coerceAtLeast(0.0)
        if (closed) return t % total
        val inCycle = t % (2 * total)
        return if (inCycle <= total) inCycle else 2 * total - inCycle
    }

    /** HEAD 线性扫描参考实现：给定 along 返回插值位置（与二分查找必须完全一致） */
    private fun assertMatchesReference(
        pos: RoutePath.Position,
        pts: List<LatLng>,
        cum: DoubleArray,
        along: Double
    ) {
        var seg = 0
        while (seg < pts.size - 2 && cum[seg + 1] < along) seg++
        val from = pts[seg]
        val to = pts[seg + 1]
        val segLen = (cum[seg + 1] - cum[seg]).coerceAtLeast(0.0001)
        val ratio = ((along - cum[seg]) / segLen).coerceIn(0.0, 1.0)
        val expected = LatLng(
            from.lat + (to.lat - from.lat) * ratio,
            from.lng + (to.lng - from.lng) * ratio
        )
        // 容差 1e-6 米：折回分支生产代码按 pts[seg+1]→pts[seg] 方向插值，与参考的正向插值代数等价
        // 但浮点舍入可差 ~1 ulp（~1e-9 m）；段选错的最小误差为最短非零段长 12.5 m，远高于容差
        assertEquals(0.0, GeoMath.distance(LatLng(pos.lat, pos.lng), expected), 1e-6)
    }

    @Test
    fun `multi point open route matches linear scan at every boundary and foldback`() {
        // 120 段（121 点）东/北交替折线，含 35 个零长段（首段与末段均为零 → 首尾累计值重复）
        val pts = mutableListOf(a)
        var cur = a
        repeat(120) { i ->
            val len = stepLen(i)
            if (len > 0.0) cur = GeoMath.destination(cur, if (i % 2 == 0) 90.0 else 0.0, len)
            pts.add(cur)
        }
        assertEquals(121, pts.size)
        val path = RoutePath(pts)
        assertFalse(path.isClosedLoop)
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + GeoMath.distance(pts[i - 1], pts[i])
        val total = path.totalDistance
        assertEquals(total, cum.last(), 1e-9)
        assertTrue((1 until pts.size).count { cum[it] == cum[it - 1] } >= 30)

        // 1) 正向：每个累计端点（含零长段重复值）恰落在对应点上，且与线性扫描一致
        for (i in pts.indices) {
            val pos = path.positionAt(cum[i], stopAtDestination = false)
            assertMatchesReference(pos, pts, cum, alongOf(cum[i], total, closed = false))
            if (cum[i] < total) assertFalse("node $i", pos.waiting)
        }
        // 2) 正向段内采样：位置一致 + bearing 为所在段方向（选错段会立刻暴露）
        for (i in 0 until pts.size - 1) {
            val segLen = cum[i + 1] - cum[i]
            if (segLen <= 0.0) continue
            for (frac in listOf(0.25, 0.5, 0.75)) {
                val along = cum[i] + segLen * frac
                val pos = path.positionAt(along, stopAtDestination = false)
                assertMatchesReference(pos, pts, cum, along)
                assertFalse(pos.waiting)
                assertEquals(GeoMath.bearing(pts[i], pts[i + 1]).toDouble(), pos.bearing.toDouble(), 1e-6)
            }
        }
        // 3) 折回分支：traveled = total + r，r 覆盖每个反向段端点（along 恰落在段端点）
        for (j in 1 until pts.size - 1) {
            val traveled = total + (total - cum[j])
            val along = alongOf(traveled, total, closed = false)
            val pos = path.positionAt(traveled, stopAtDestination = false)
            assertMatchesReference(pos, pts, cum, along)
            // along == total（末段零长时 j=n-2 命中 traveled==total）落入前半程末点分类，
            // waiting 标志属 B17-F6 语义，不在此钉死
            if (along < total) assertFalse("reverse node $j", pos.waiting)
        }
        // 4) 折回段内采样：bearing 为反向段方向
        for (i in 0 until pts.size - 1) {
            val segLen = cum[i + 1] - cum[i]
            if (segLen <= 0.0) continue
            for (frac in listOf(0.25, 0.75)) {
                val traveled = total + (total - cum[i + 1]) + segLen * frac
                val pos = path.positionAt(traveled, stopAtDestination = false)
                assertMatchesReference(pos, pts, cum, alongOf(traveled, total, closed = false))
                assertFalse(pos.waiting)
                assertEquals(GeoMath.bearing(pts[i + 1], pts[i]).toDouble(), pos.bearing.toDouble(), 1e-6)
            }
        }
        // 5) 周期回绕边界：traveled = 2·total 等价于 0，4·total + x 等价于 x
        val wrapStart = path.positionAt(2 * total, stopAtDestination = false)
        assertEquals(0.0, GeoMath.distance(LatLng(wrapStart.lat, wrapStart.lng), pts[0]), 1e-9)
        val multiCycle = path.positionAt(4 * total + cum[9], stopAtDestination = false)
        assertMatchesReference(multiCycle, pts, cum, alongOf(4 * total + cum[9], total, closed = false))
    }

    @Test
    fun `multi point closed loop wraps through every segment boundary`() {
        // 闭环 121 段（122 点）：去程东/北交替 60 段 + 原路回程 61 段，末点严格等于起点
        // （isClosedLoop），覆盖 traveled >= totalDistance 的闭环回绕分支与每圈回绕后的二分边界
        val fwd = mutableListOf(a)
        var cur = a
        repeat(60) { i ->
            val len = stepLen(i)
            if (len > 0.0) cur = GeoMath.destination(cur, if (i % 2 == 0) 90.0 else 0.0, len)
            fwd.add(cur)
        }
        val pts: List<LatLng> = fwd + fwd.reversed()
        assertEquals(122, pts.size)
        assertEquals(a.lat, pts.last().lat, 0.0)
        assertEquals(a.lng, pts.last().lng, 0.0)
        val path = RoutePath(pts)
        assertTrue(path.isClosedLoop)
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + GeoMath.distance(pts[i - 1], pts[i])
        val total = path.totalDistance

        // 每一圈回绕（traveled = laps·total + cum[j]）与多圈累计，全部与线性扫描一致
        for (j in pts.indices) {
            for (laps in 1..5) {
                val traveled = laps * total + cum[j]
                val pos = path.positionAt(traveled, stopAtDestination = false)
                assertMatchesReference(pos, pts, cum, alongOf(traveled, total, closed = true))
                assertFalse("lap node j=$j laps=$laps", pos.waiting)
            }
        }
        // 圈内段中点采样：位置一致 + bearing 为所在段方向（回程段方向与去程相反）
        for (i in 0 until pts.size - 1) {
            val segLen = cum[i + 1] - cum[i]
            if (segLen <= 0.0) continue
            val along = cum[i] + segLen * 0.5
            val pos = path.positionAt(along, stopAtDestination = false)
            assertMatchesReference(pos, pts, cum, along)
            assertFalse(pos.waiting)
            assertEquals(GeoMath.bearing(pts[i], pts[i + 1]).toDouble(), pos.bearing.toDouble(), 1e-6)
        }
    }
}
