package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object GeoMath {
    const val EARTH_RADIUS_M = 6378137.0

    fun distance(a: LatLng, b: LatLng): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLng = Math.toRadians(b.lng - a.lng)
        val h = sin(dLat / 2).pow(2) + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLng / 2).pow(2)
        return 2 * EARTH_RADIUS_M * atan2(sqrt(h), sqrt(1 - h))
    }

    /** 从 from 指向 to 的方位角（度，正北为 0，顺时针） */
    fun bearing(from: LatLng, to: LatLng): Float {
        val lat1 = Math.toRadians(from.lat)
        val lat2 = Math.toRadians(to.lat)
        val dLng = Math.toRadians(to.lng - from.lng)
        val y = sin(dLng) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLng)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    /** 从 start 沿 bearing 方向前进 meters 米后的位置 */
    fun destination(start: LatLng, bearingDeg: Double, meters: Double): LatLng {
        val angular = meters / EARTH_RADIUS_M
        val bearingRad = Math.toRadians(bearingDeg)
        val lat1 = Math.toRadians(start.lat)
        val lng1 = Math.toRadians(start.lng)
        val lat2 = asin(sin(lat1) * cos(angular) + cos(lat1) * sin(angular) * cos(bearingRad))
        val lng2 = lng1 + atan2(sin(bearingRad) * sin(angular) * cos(lat1), cos(angular) - sin(lat1) * sin(lat2))
        return LatLng(Math.toDegrees(lat2), Math.toDegrees(lng2))
    }
}

/**
 * 一条路线上"已行进距离 → 位置"的映射，App 和 Xposed 两端共用，保证两边对同一距离算出同一位置。
 *
 * 规则：首尾相距 30 米以内视为闭环，走到终点后从起点继续；否则走到终点后原路折返，来回往复。
 * stopAtDestination 为真时走到终点就停下。
 *
 * 红绿灯停留（B17-F6）：每个点可带 waitSec，按 waitSec*speed 折算成"虚拟距离"计入行进距离
 * ——折算距离落在该点的停留区间内时位置钉住、速度按 0 上报，
 * 停留时长走完才继续前进。App 端（MotionController）与 Hook 端（RouteEngine）共用本实现，
 * 两端对同一时刻算出同一停留状态。speedMs 未传（≤0）时不折算停留，退化为纯几何行为。
 */
class RoutePath(val points: List<LatLng>, pointWaits: List<Double> = emptyList()) {

    data class Position(
        val lat: Double,
        val lng: Double,
        val bearing: Float,
        val arrived: Boolean,
        /** 正在点位停留（红绿灯）：位置钉住，调用方按速度 0 上报 */
        val waiting: Boolean = false
    )

    /** 与 points 对齐的每点停留秒数（缺失补 0、负值/非有限钳 0）；MotionController 回写配置时据此还原 waitSec */
    val waitSecs: List<Double> = List(points.size) { i ->
        pointWaits.getOrNull(i)?.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    }

    /** waitPrefix[i] = 前 i 个点的停留秒数之和 */
    private val waitPrefix: DoubleArray = DoubleArray(points.size + 1).also { prefix ->
        for (i in waitSecs.indices) prefix[i + 1] = prefix[i] + waitSecs[i]
    }

    private val cumulative: DoubleArray = DoubleArray(points.size).also { cum ->
        for (i in 1 until points.size) cum[i] = cum[i - 1] + GeoMath.distance(points[i - 1], points[i])
    }

    val totalDistance: Double = if (points.isEmpty()) 0.0 else cumulative.last()
    // 首尾相距 30 米以内视为闭环：手工/App 录制的环形路线，停止点与起点常有 5~30 米误差，
    // 原 5 米阈值会把这类路线误判为"折返路线"，导致到达端点时位置后退数米 + bearing 瞬间反向 180°，
    // 目标 App 按相邻两点算瞬时速度时得到负向尖峰，路线段被校验标红（约每圈一次、规律性出现）。
    val isClosedLoop: Boolean = points.size >= 2 && GeoMath.distance(points.first(), points.last()) <= 30.0
    val isValid: Boolean get() = points.size >= 2 && totalDistance > 0.0

    fun positionAt(distanceTraveled: Double, stopAtDestination: Boolean, speedMs: Double = 0.0): Position {
        require(isValid) { "route needs at least two distinct points" }
        val traveled = distanceTraveled.coerceAtLeast(0.0)
        // 停留按 waitSec*speed 折算进累计距离；speed<=0（未传速度的旧调用/测试）时折算为 0，
        // 停留区间全部为空，行为与旧版纯几何实现一致
        val speed = if (speedMs.isFinite() && speedMs > 0.0) speedMs else 0.0
        val n = points.size
        val last = points[n - 1]

        // 折算空间：arrive(i) = 到达第 i 点（几何累计 + 之前各点停留折算）；
        // 停留区间 [arrive(i), depart(i))，走完才离开该点继续下一段。
        fun arriveAt(i: Int) = cumulative[i] + waitPrefix[i] * speed
        fun departAt(i: Int) = arriveAt(i) + waitSecs[i] * speed

        // stopAtDestination 的"到达"要等末点停留走完（末点的 wait_sec 同样生效），
        // 停留窗口内走上面的常规路径返回 waiting，不提前判 arrived
        if (stopAtDestination && traveled >= departAt(n - 1)) {
            return Position(last.lat, last.lng, GeoMath.bearing(points[n - 2], last), arrived = true)
        }

        // 前半程/闭环一圈的折算长度：全程各段 + 各点停留折算
        val forwardLegs = departAt(n - 1)

        if (isClosedLoop || traveled % (forwardLegs + totalDistance + waitPrefix[n - 1] * speed) <= forwardLegs) {
            val v = if (isClosedLoop) traveled % forwardLegs else traveled % (forwardLegs + totalDistance + waitPrefix[n - 1] * speed)
            // 二分查找替代每 tick 的 O(n) 线性扫描（B23-X2 口径，cumulative/waitPrefix 均单调）
            var lo = 0
            var hi = n - 2
            var seg = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (departAt(mid) <= v) {
                    seg = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            if (seg < 0) {
                // v < depart(0)：会话起点/闭环回绕后先在起点停留 waits[0]*speed
                return Position(
                    points[0].lat, points[0].lng,
                    GeoMath.bearing(points[0], points[1]),
                    arrived = false, waiting = true
                )
            }
            val next = seg + 1
            if (v < arriveAt(next)) {
                // 行进在第 seg 段上
                val from = points[seg]
                val to = points[next]
                val segLen = (cumulative[next] - cumulative[seg]).coerceAtLeast(0.0001)
                val ratio = ((v - departAt(seg)) / segLen).coerceIn(0.0, 1.0)
                return Position(
                    from.lat + (to.lat - from.lat) * ratio,
                    from.lng + (to.lng - from.lng) * ratio,
                    GeoMath.bearing(from, to),
                    arrived = false
                )
            }
            // 在第 next 点停留（[arriveAt(next), departAt(next))）：bearing 取即将驶出方向，
            // 末点没有下一段则取驶入方向
            return Position(
                points[next].lat, points[next].lng,
                if (next < n - 1) GeoMath.bearing(points[next], points[next + 1]) else GeoMath.bearing(points[n - 2], last),
                arrived = false, waiting = true
            )
        }

        // 折返段：从终点往回走。终点自身的停留已计入前半程末尾，折返途中其余各点到达后再停留。
        // 折返段折算长度 = totalDistance + waitPrefix[n-1]*speed（第 0 点的停留计在折返末尾，
        // 与下一圈开头的停留首尾相接）；生产路径上第 0 点（起点）不会被打上红绿灯停留
        // （步骤末尾下标从第一段的终点起，起点不是步骤末尾，手工/录制点 waitSec=0），
        // waits[0]>0 时起点停留会在折返末尾与圈头各计一次——仅理论边界，不影响实际路线。
        val r = traveled % (forwardLegs + totalDistance + waitPrefix[n - 1] * speed) - forwardLegs
        // 折返到达第 m 点的折算距离（RA(n-1)=0，随 m 减小而增大）：
        // 先走 (totalDistance - cumulative[m]) 的几何距离，再算上途中在 m+1..n-2 各点的停留折算
        fun reverseArriveAt(m: Int) =
            (totalDistance - cumulative[m]) + (waitPrefix[n - 1] - waitPrefix[m + 1]) * speed

        // reverseArriveAt 随 m 严格递减：找满足 RA(m) <= r 的最小 m（最近一次到达的点）
        var lo = 0
        var hi = n - 2
        var seg = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (reverseArriveAt(mid) <= r) {
                seg = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        if (seg < 0) {
            // r < 折返第一段长度：正在从终点走向 n-2
            val from = points[n - 1]
            val to = points[n - 2]
            val segLen = (cumulative[n - 1] - cumulative[n - 2]).coerceAtLeast(0.0001)
            val ratio = (r / segLen).coerceIn(0.0, 1.0)
            return Position(
                from.lat + (to.lat - from.lat) * ratio,
                from.lng + (to.lng - from.lng) * ratio,
                GeoMath.bearing(from, to),
                arrived = false
            )
        }
        if (r < reverseArriveAt(seg) + waitSecs[seg] * speed) {
            // 在第 seg 点停留（折返方向）：bearing 取即将驶出（往 seg-1）方向，起点则取正向第一段
            return Position(
                points[seg].lat, points[seg].lng,
                if (seg >= 1) GeoMath.bearing(points[seg], points[seg - 1]) else GeoMath.bearing(points[0], points[1]),
                arrived = false, waiting = true
            )
        }
        // 正在从 seg 走向 seg-1 的折返段上（seg==0 时停留区间覆盖到折返段末尾，不会进到这里）
        val from = points[seg]
        val to = points[seg - 1]
        val segLen = (cumulative[seg] - cumulative[seg - 1]).coerceAtLeast(0.0001)
        val ratio = ((r - reverseArriveAt(seg) - waitSecs[seg] * speed) / segLen).coerceIn(0.0, 1.0)
        return Position(
            from.lat + (to.lat - from.lat) * ratio,
            from.lng + (to.lng - from.lng) * ratio,
            GeoMath.bearing(from, to),
            arrived = false
        )
    }
}
