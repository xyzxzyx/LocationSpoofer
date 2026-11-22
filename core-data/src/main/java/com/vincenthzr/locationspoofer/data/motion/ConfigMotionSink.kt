package com.vincenthzr.locationspoofer.data.motion

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.repository.LocationRepository
import com.vincenthzr.locationspoofer.utils.ConfigManager
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** [MotionController] 的生产实现：只改配置里的运动字段，路线保存到"已保存路线" */
class ConfigMotionSink(
    private val locationRepository: LocationRepository,
    private val configManager: ConfigManager
) : MotionController.MotionSink {

    /**
     * 局部更新配置，失败（配置尚未发布或写入异常）时重试；
     * 连续失败说明运动状态（速度 / 路线 / 暂停点）与 Hook 端会分叉，必须记录——
     * 此前失败被静默吞掉，Hook 端继续按旧 speed_m_s / start_timestamp 积分，位置随时间线性偏离。
     */
    private suspend fun patchWithRetry(mutate: (JSONObject) -> Unit): Boolean {
        repeat(3) { attempt ->
            if (locationRepository.patchConfig(mutate)) return true
            delay(50L * (attempt + 1))
        }
        android.util.Log.w("ConfigMotionSink", "patchConfig 连续失败 3 次，运动状态可能与 Hook 端不一致")
        return false
    }

    /** 非路线模式，Xposed 端在两次写入之间按方向和速度推算位置（见 RouteEngine 的 JOYSTICK 分支） */
    override suspend fun writeManual(lat: Double, lng: Double, bearing: Float, speedMs: Double, timestamp: Long) {
        patchWithRetry { json ->
            configManager.putPosition(json, lat, lng)
            json.put("is_route_mode", false)
            json.put("sim_mode", "JOYSTICK")
            json.put("sim_bearing", bearing.toDouble())
            json.put("speed_m_s", speedMs)
            json.put("start_timestamp", timestamp)
        }
    }

    override suspend fun writeRoute(
        lat: Double,
        lng: Double,
        bearing: Float,
        preset: MotionController.SpeedPreset,
        points: List<RoutePoint>,
        startTimestamp: Long,
        distanceOffset: Double,
        stopAtDestination: Boolean
    ) {
        // 序列化补 wait_sec：红绿灯停留信息随路线下发（Xposed 端 RoutePath 按它实现停留）
        val routeArray = JSONArray().apply {
            points.forEach { put(JSONObject().put("lat", it.lat).put("lng", it.lng).put("wait_sec", it.waitSec)) }
        }
        patchWithRetry { json ->
            configManager.putPosition(json, lat, lng)
            json.put("is_route_mode", true)
            json.put("route_points", routeArray)
            json.put("sim_mode", preset.name)
            json.put("sim_bearing", bearing.toDouble())
            json.put("speed_m_s", preset.speedMs)
            json.put("start_timestamp", startTimestamp)
            json.put("route_distance_offset", distanceOffset)
            json.put("stop_at_destination", stopAtDestination)
        }
    }

    /** 失败返回 false：悬浮窗的 lifecycleScope.launch 里不会再有未捕获异常崩进程 */
    override suspend fun saveRoute(name: String, points: List<RoutePoint>): Boolean = try {
        locationRepository.insertSavedRoute(name, points)
        true
    } catch (e: Exception) {
        android.util.Log.e("ConfigMotionSink", "saveRoute failed", e)
        false
    }
}
