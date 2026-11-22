package com.vincenthzr.locationspoofer.service

import android.annotation.SuppressLint
import android.content.Context
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.vincenthzr.locationspoofer.utils.CoordinateUtils
import com.vincenthzr.locationspoofer.utils.LocationJitter
import com.vincenthzr.locationspoofer.utils.RouteEngine
import org.json.JSONObject

/**
 * 免 Root 模式：通过系统开发者选项里的"模拟位置"接口推送位置，需要用户把本 App 选为"模拟位置信息应用"。
 *
 * 参考的开源实现：
 * - 测试定位源的登记、重试与撤销：FakeTraveler 的 MockedLocationProvider（GPL-3.0，mcastillof/FakeTraveler）；
 *   和它一样同时接管 GPS、网络，以及 Android 12 起的融合定位
 * - GPS / 网络定位源的属性取值：GoGoGo 的 ServiceGo（GPL-3.0，ZCShou/GoGoGo），按真实定位源的属性填写
 *
 * 不用谷歌服务的 setMockMode：谷歌地图靠上面的测试定位源就能跟随，而关闭这个模式会清掉谷歌服务记住的位置，
 * 停止后打开谷歌地图一直没有蓝点（实测，室内拿不到新定位时恢复不了）。
 *
 * 位置由 [RouteEngine] 按配置推算，和 Root 模式的 Hook 用同一套路线、摇杆与速度逻辑。
 */
class MockLocationPusher(private val context: Context) {

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    // 按配置的会话盐缓存实例（B32-F3）：盐由 App 进程会话启动时合成（start_timestamp xor
    // SecureRandom）随配置 session_salt 下发，同一会话复用同一实例；盐变化（新会话）才重建。
    // 不能类加载时按配置构造（config 在 push 时才到达）；缺盐时 LocationJitter.sessionSalt
    // 从 start_timestamp 兜底派生，不退回 0L（盐=0 时 seedFor 退化为旧硬编码种子，等于未修）。
    @Volatile
    private var jitter: LocationJitter? = null
    @Volatile
    private var jitterSalt = Long.MIN_VALUE

    /** 按配置的会话盐取 jitter 实例：同盐复用，盐变化重建（无锁快路径 + 同步块双检）。
     *  写序必须是「先 instance 后 key」（volatile 释放链，防快路径读到 key 已换、实例未换的
     *  中间态误用旧盐实例），与 CoordinateConverter 的 jitterFor 同一套约定。 */
    private fun jitterFor(config: JSONObject): LocationJitter {
        val salt = LocationJitter.sessionSalt(config)
        jitter?.takeIf { jitterSalt == salt }?.let { return it }
        synchronized(this) {
            jitter?.takeIf { jitterSalt == salt }?.let { return it }
            val fresh = LocationJitter(salt)
            jitter = fresh
            jitterSalt = salt
            return fresh
        }
    }
    private val providers = buildList {
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
    }

    /** 登记测试定位源；没被选为"模拟位置信息应用"时抛出 [SecurityException]；重试耗尽仍失败时抛出最后一个异常 */
    fun start() {
        for (provider in providers) addProvider(provider)
    }

    /** 按当前配置推送一次位置；配置未激活时不推送 */
    fun push(config: JSONObject) {
        if (!config.optBoolean("active", false)) return
        val now = System.currentTimeMillis()
        val motion = RouteEngine.calculateCurrentPosition(config, now)
        // 配置里的坐标是 GCJ-02，系统定位接口统一用 WGS-84
        val wgs = CoordinateUtils.gcj02ToWgs84(motion.lat, motion.lng)
        // 确定性抖动：偏移只依赖绝对时间，与 Hook 层、其他进程同一时刻完全一致
        val enableJitter = config.optBoolean("enable_jitter", true)
        val jitter = jitterFor(config)
        val (lat, lng) = if (enableJitter) {
            val (dLat, dLng) = jitter.drift(now / 1000.0)
            wgs.lat + dLat to wgs.lng + dLng
        } else wgs.lat to wgs.lng
        val altitude = RouteEngine.realisticAltitude(config, now)
        val accuracy = jitter.accuracy(now / 1000.0, enableJitter)
        // 与 GnssStatus 引擎同口径（coerceIn 4~32）：satellite_count=0/超界时 mock Location
        // 的 satellites extra 不与伪造 GnssStatus 矛盾
        val satellites = config.optInt("satellite_count", 20).coerceIn(4, 32)

        for (provider in providers) {
            val location = buildLocation(provider, lat, lng, altitude, motion.bearing, motion.speed, now, satellites,
                if (provider == LocationManager.NETWORK_PROVIDER) NETWORK_ACCURACY_M else accuracy)
            try {
                locationManager.setTestProviderLocation(provider, location)
            } catch (e: IllegalArgumentException) {
                // 停止时 LocationRepository 先撤销定位源、再停服务，这一瞬间定位源已不存在，下一轮任务就被取消；
                // 持续失败的源单独记录，不再每秒静默吞掉
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "test provider $provider no longer registered")
            }
        }
    }

    /** 撤销测试定位源，系统恢复真实定位 */
    fun stop() {
        for (provider in providers) removeProvider(provider)
    }

    @SuppressLint("WrongConstant")
    private fun addProvider(provider: String) {
        var lastError: Throwable? = null
        repeat(MAX_RETRY_COUNT) {
            try {
                removeProvider(provider)
                val gps = provider == LocationManager.GPS_PROVIDER
                val network = provider == LocationManager.NETWORK_PROVIDER
                val power = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (gps) ProviderProperties.POWER_USAGE_HIGH else ProviderProperties.POWER_USAGE_LOW
                } else {
                    @Suppress("DEPRECATION") if (gps) Criteria.POWER_HIGH else Criteria.POWER_LOW
                }
                val accuracy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (network) ProviderProperties.ACCURACY_COARSE else ProviderProperties.ACCURACY_FINE
                } else {
                    @Suppress("DEPRECATION") if (network) Criteria.ACCURACY_COARSE else Criteria.ACCURACY_FINE
                }
                locationManager.addTestProvider(
                    provider,
                    network,       // requiresNetwork
                    gps,           // requiresSatellite
                    network,       // requiresCell
                    false,         // hasMonetaryCost
                    true,          // supportsAltitude
                    true,          // supportsSpeed
                    true,          // supportsBearing
                    power,
                    accuracy
                )
                locationManager.setTestProviderEnabled(provider, true)
                return
            } catch (e: SecurityException) {
                // 没有模拟位置权限，重试也没用
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
        }
        // 重试耗尽：把失败上抛给调用方（SpoofingService.startMockPushing 与 SecurityException
        // 同样走 abortMockMode 收尾并给用户可见提示），不再静默吞掉
        Log.e(TAG, "Could not add test provider $provider", lastError)
        throw (lastError ?: IllegalStateException("addTestProvider($provider) failed"))
    }

    private fun removeProvider(provider: String) {
        try {
            locationManager.setTestProviderEnabled(provider, false)
        } catch (_: Throwable) {
        }
        try {
            locationManager.removeTestProvider(provider)
        } catch (_: Throwable) {
        }
    }

    private fun buildLocation(
        provider: String,
        lat: Double,
        lng: Double,
        altitude: Double,
        bearing: Float,
        speed: Float,
        time: Long,
        satellites: Int,
        accuracy: Float
    ) = Location(provider).apply {
        latitude = lat
        longitude = lng
        this.altitude = altitude
        this.bearing = bearing
        this.speed = speed
        this.accuracy = accuracy
        this.time = time
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        verticalAccuracyMeters = accuracy * 1.5f
        speedAccuracyMetersPerSecond = 0.5f
        bearingAccuracyDegrees = if (speed > 0f) 10f else 180f
        extras = Bundle().apply { putInt("satellites", satellites) }
    }

    private companion object {
        const val TAG = "MockLocationPusher"
        const val MAX_RETRY_COUNT = 3

        /** 网络定位本来就不如 GPS 准，给一个常见的室外网络定位精度 */
        const val NETWORK_ACCURACY_M = 12f
    }
}
