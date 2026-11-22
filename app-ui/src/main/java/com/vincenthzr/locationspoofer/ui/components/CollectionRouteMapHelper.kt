package com.vincenthzr.locationspoofer.ui.components

import android.graphics.Color
import com.vincenthzr.locationspoofer.data.db.CollectionRouteRecord
import com.vincenthzr.locationspoofer.data.model.geometry
import com.vincenthzr.locationspoofer.utils.GeoMath

object CollectionRouteMapHelper {
    fun draw(controller: AppMapController, route: CollectionRouteRecord, maxCircles: Int = 80) {
        val points = route.geometry()
        if (points.size < 2) return
        // 半径钳制（与 CollectionRouteListItem.displayHalfWidthM 同语义）：畸形 halfWidthM
        // （非有限值/非正值/超界值）经导入链路无校验落库后，会原样传入引擎 addCircle
        // （Baidu 侧 toInt() 还会溢出），故在 draw() 入口统一钳到 [1, 5000] 米。
        val radius = route.halfWidthM.takeIf { it.isFinite() && it > 0 }?.coerceIn(1.0, 5000.0) ?: 50.0
        controller.addPolyline(points.map { it.lat to it.lng }, Color.rgb(59, 130, 246), 9f)
        val lengths = points.zipWithNext().map { (a, b) -> GeoMath.distance(a, b) }
        val total = lengths.sum()
        val step = maxOf(25.0, total / maxOf(1, maxCircles - 1))
        var distance = 0.0
        var segmentStart = 0.0
        var index = 0
        var circles = 0
        // 终点圆（循环外）占用最后一个预算名额，保证本次 draw 总圆数 ≤ maxCircles
        // （与 MapCoverageHelper 的硬上限语义一致），短路线不受影响。
        val bodyBudget = (maxCircles - 1).coerceAtLeast(0)
        while (distance <= total && circles < bodyBudget) {
            while (index < lengths.lastIndex && distance > segmentStart + lengths[index]) {
                segmentStart += lengths[index++]
            }
            val point = GeoMath.destination(points[index], GeoMath.bearing(points[index], points[index + 1]).toDouble(), distance - segmentStart)
            controller.addCircle(point.lat, point.lng, radius, Color.argb(24, 59, 130, 246), Color.TRANSPARENT, 0f)
            distance += step
            circles++
        }
        val last = points.last()
        controller.addCircle(last.lat, last.lng, radius, Color.argb(24, 59, 130, 246), Color.TRANSPARENT, 0f)
        controller.addMarker(points.first().lat, points.first().lng, route.name, MarkerType.GREEN)
        controller.addMarker(last.lat, last.lng, route.name, MarkerType.RED)
    }

    fun show(controller: AppMapController, route: CollectionRouteRecord, bottomPadding: Int = 360) {
        controller.clear()
        draw(controller, route)
        controller.fitBounds(route.geometry().map { it.lat to it.lng }, 80, 120, 80, bottomPadding)
    }
}
