package com.vincenthzr.locationspoofer.utils

import android.content.Context
import android.content.SharedPreferences
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.model.SavedLocation
import com.vincenthzr.locationspoofer.data.model.SavedRoute
import com.vincenthzr.locationspoofer.data.security.SecureTokenStore
import org.json.JSONArray
import org.json.JSONObject

class SettingsManager(context: Context) {
    companion object {
        const val THEME_MODE_SYSTEM = 0
        const val THEME_MODE_LIGHT = 1
        const val THEME_MODE_DARK = 2
        const val GLASS_STRENGTH_MIN = 0.5f
        const val GLASS_STRENGTH_MAX = 2f
        const val PAGE_SCALE_MIN = 0.8f
        const val PAGE_SCALE_MAX = 1.1f
        private const val ADAPTIVE_REFERENCE_WIDTH_DP = 411f
        private const val ADAPTIVE_MAX_PHONE_WIDTH_DP = 600

        /** 把手机的逻辑宽度换算到统一宽度要乘的系数（vivo 360dp、Pixel 8 Pro 448dp）；平板不换算 */
        fun computeAdaptiveScale(smallestWidthDp: Int): Float =
            if (smallestWidthDp <= 0 || smallestWidthDp >= ADAPTIVE_MAX_PHONE_WIDTH_DP) 1f
            else (smallestWidthDp / ADAPTIVE_REFERENCE_WIDTH_DP).coerceIn(0.8f, 1.2f)
    }

    private val smallestWidthDp: Int = context.resources.configuration.smallestScreenWidthDp

    /** 当前安装的是预览版（版本名带 -preview.N 之类的后缀）时，默认接收预览版更新 */
    private val isPrereleaseBuild: Boolean = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty().contains('-')
    }.getOrDefault(false)

    private val prefs: SharedPreferences =
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    /** 环境数据源 Token 的加密存储（B11-F3）：不再落 app_settings 明文，见 [SecureTokenStore] */
    private val secureTokenStore = SecureTokenStore(context)

    init {
        // 自动升级迁移：
        // 修复之前版本将 mockWifi / mockCell / mockBluetooth 错误绑定导致旧配置中被意外写入 false 的历史遗留问题。
        // 在系统级 Hook 架构下，Wi-Fi、基站与蓝牙均由系统服务自动实时合成高拟真环境数据，
        // 必须默认保持开启以彻底杜绝高德/阿里/抖音等通过物理 Wi-Fi BSSID 与基站反查真实位置。
        // 同时确保系统级全局模拟模式（is_system_hook_global_mode）默认开启。
        if (!prefs.getBoolean("mock_switches_migrated_v3", false)) {
            prefs.edit()
                .putBoolean("mock_wifi", true)
                .putBoolean("mock_cell", true)
                .putBoolean("mock_bluetooth", true)
                .putBoolean("is_system_hook_global_mode", true)
                .putBoolean("mock_switches_migrated_v3", true)
                .apply()
        }
    }

    var language: String
        get() = prefs.getString("language", "") ?: ""
        set(value) = prefs.edit().putString("language", value).apply()

    var isLanguageSet: Boolean
        get() = prefs.getBoolean("is_language_set", false)
        set(value) = prefs.edit().putBoolean("is_language_set", value).apply()

    var amapApiKey: String
        get() = prefs.getString("amap_api_key", "") ?: ""
        set(value) = prefs.edit().putString("amap_api_key", value).apply()

    var baiduApiKey: String
        get() = prefs.getString("baidu_api_key", "") ?: ""
        set(value) = prefs.edit().putString("baidu_api_key", value).apply()

    /** 百度个性化地图样式 ID（B3-F4）：与创建它的账号 ak 绑定，必须随百度 ak 一并配置才有暗色效果 */
    var baiduCustomStyleId: String
        get() = prefs.getString("baidu_custom_style_id", "") ?: ""
        set(value) = prefs.edit().putString("baidu_custom_style_id", value).apply()

    var googleApiKey: String
        get() = prefs.getString("google_api_key", "") ?: ""
        set(value) = prefs.edit().putString("google_api_key", value).apply()

    /** WiGLE "Encoded for use"（Basic 凭据）：加密存储（B11-F3），旧明文值由 SecureTokenStore 迁移 */
    var wigleApiToken: String
        get() = secureTokenStore.getWigleToken()
        set(value) = secureTokenStore.setWigleToken(value)

    /** OpenCellID API Token：加密存储（B11-F3），旧明文值由 SecureTokenStore 迁移 */
    var opencellidApiToken: String
        get() = secureTokenStore.getOpencellidToken()
        set(value) = secureTokenStore.setOpencellidToken(value)

    var mapType: String
        get() = prefs.getString("map_type", "NORMAL") ?: "NORMAL"
        set(value) = prefs.edit().putString("map_type", value).apply()

    var mapEngine: String
        get() = prefs.getString("map_engine", "AUTO") ?: "AUTO"
        set(value) = prefs.edit().putString("map_engine", value).apply()

    /** 适配新系统用：开机时把各系统服务候选类的方法 / 字段列表写进 Xposed 日志（全局方案，需重启生效） */
    var debugDumpSystemServices: Boolean
        get() = prefs.getBoolean("debug_dump_system_services", false)
        set(value) = prefs.edit().putBoolean("debug_dump_system_services", value).apply()

    var ignoredVersion: String
        get() = prefs.getString("ignored_version", "") ?: ""
        set(value) = prefs.edit().putString("ignored_version", value).apply()

    var checkBetaUpdates: Boolean
        get() = prefs.getBoolean("check_beta_updates", isPrereleaseBuild)
        set(value) = prefs.edit().putBoolean("check_beta_updates", value).apply()

    var isSpoofingActive: Boolean
        get() = prefs.getBoolean("is_spoofing_active", false)
        set(value) = prefs.edit().putBoolean("is_spoofing_active", value).apply()

    /**
     * 上一次（或当前）会话实际生效的模拟模式：true = 免 Root（系统模拟位置接口），false = Root（Hook）。
     * 开机/外部启动窗口内 XposedModuleStatus.isModuleActive 还是瞬时未绑定值，不能用来判定
     * 恢复会话该走哪种模式；恢复路径改读这里持久化的"上次会话实际模式"。
     * 与坐标一起在 [setLastSpoofedPosition] 里原子落盘，停止时清空。
     */
    var lastSessionMockMode: Boolean?
        get() = when (prefs.getString("last_session_mock_mode", null)) {
            "mock" -> true
            "root" -> false
            else -> null
        }
        set(value) = prefs.edit()
            .putString("last_session_mock_mode", when (value) {
                true -> "mock"
                false -> "root"
                null -> null
            })
            .apply()

    /**
     * 起点 lat/lng 的一次性成对快照读：先读 lat 后读 lng 各取一次后成对返回。
     * 调用方拿到的是相邻两次读取的成对结果，消除调用侧两次独立 getter 之间被并发
     * 批量写入（[setLastSpoofedPosition] / [clearLastSpoofedSession]）插入的
     * "A 会话纬度 + B 会话经度"撕裂窗口。键恒有值（未写入过时默认 "0"），恒为非空
     * Pair；"0" 的语义由调用方按需处理（如 LocationRepository 的非有限回退）。
     * 写路径只有 [setLastSpoofedPosition] 的单 Editor 批量事务，无单 key setter 可绕过。
     */
    fun getLastSpoofedPosition(): Pair<String, String> {
        val lat = prefs.getString("last_spoofed_lat", "0") ?: "0"
        val lng = prefs.getString("last_spoofed_lng", "0") ?: "0"
        return lat to lng
    }

    /**
     * lastSpoofedLat/Lng 的原子合成写：两条记录由单个 Editor 批量 apply() 一次落盘
     * （一次 SharedPreferences 事务，等效原子）。
     * 单独的 apply 各自异步提交，进程在两次写之间被杀会留下"半个坐标对"；
     * 合成后起点恢复不再拿到 lat 新/lng 旧的错位组合。
     */
    fun setLastSpoofedPosition(lat: Double, lng: Double) {
        prefs.edit()
            .putString("last_spoofed_lat", lat.toString())
            .putString("last_spoofed_lng", lng.toString())
            .apply()
    }

    /** 会话结束/异常收尾时连同坐标一起清掉，恢复路径不再看到陈旧的模式记录 */
    fun clearLastSpoofedSession() {
        prefs.edit()
            .remove("last_session_mock_mode")
            .putString("last_spoofed_lat", "0")
            .putString("last_spoofed_lng", "0")
            .apply()
    }

    var mockWifi: Boolean
        get() = prefs.getBoolean("mock_wifi", true)
        set(value) = prefs.edit().putBoolean("mock_wifi", value).apply()

    var mockCell: Boolean
        get() = prefs.getBoolean("mock_cell", true)
        set(value) = prefs.edit().putBoolean("mock_cell", value).apply()

    var mockBluetooth: Boolean
        get() = prefs.getBoolean("mock_bluetooth", true)
        set(value) = prefs.edit().putBoolean("mock_bluetooth", value).apply()

    var enableJitter: Boolean
        get() = prefs.getBoolean("enable_jitter", true)
        set(value) = prefs.edit().putBoolean("enable_jitter", value).apply()

    /** 即使 LSPosed 模块生效也使用免 Root 模式（系统模拟位置），见 [SpoofMode] */
    var forceMockMode: Boolean
        get() = prefs.getBoolean("force_mock_mode", false)
        set(value) = prefs.edit().putBoolean("force_mock_mode", value).apply()

    /** 深色模式：[THEME_MODE_SYSTEM] / [THEME_MODE_LIGHT] / [THEME_MODE_DARK] */
    var themeMode: Int
        get() = prefs.getInt("theme_mode", THEME_MODE_SYSTEM)
        set(value) = prefs.edit().putInt("theme_mode", value).apply()

    var floatingBottomBar: Boolean
        get() = prefs.getBoolean("floating_bottom_bar", true)
        set(value) = prefs.edit().putBoolean("floating_bottom_bar", value).apply()

    var liquidGlass: Boolean
        get() = prefs.getBoolean("liquid_glass", true)
        set(value) = prefs.edit().putBoolean("liquid_glass", value).apply()

    /** 液态玻璃的模糊和折射倍率，1 是默认效果 */
    var liquidGlassStrength: Float
        get() = prefs.getFloat("liquid_glass_strength", 1f).coerceIn(GLASS_STRENGTH_MIN, GLASS_STRENGTH_MAX)
        set(value) = prefs.edit().putFloat("liquid_glass_strength", value).apply()

    var pageScale: Float
        get() = prefs.getFloat("page_scale", 1f).coerceIn(PAGE_SCALE_MIN, PAGE_SCALE_MAX)
        set(value) = prefs.edit().putFloat("page_scale", value).apply()

    /**
     * 界面缩放 100% 对应的系数：第一次打开软件时按屏幕算一次，之后不再变。
     * 存的是相对系统的倍数，用户后来调系统显示大小，软件也会跟着变。设备相关，不导出
     */
    val adaptiveScale: Float
        get() {
            val saved = prefs.getFloat("adaptive_scale", 0f)
            if (saved > 0f) return saved
            return computeAdaptiveScale(smallestWidthDp).also { prefs.edit().putFloat("adaptive_scale", it).apply() }
        }

    fun registerChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    var predictiveBack: Boolean
        get() = prefs.getBoolean("predictive_back", true)
        set(value) = prefs.edit().putBoolean("predictive_back", value).apply()

    /** 不在最近任务（多任务）列表里显示本 App */
    var hideFromRecents: Boolean
        get() = prefs.getBoolean("hide_from_recents", false)
        set(value) = prefs.edit().putBoolean("hide_from_recents", value).apply()

    /** 开始模拟时是否强制重启已勾选作用域的目标 App，让它们加载当前模块并订阅框架配置 */
    var restartAppsOnSpoof: Boolean
        get() = prefs.getBoolean("restart_apps_on_spoof", true)
        set(value) = prefs.edit().putBoolean("restart_apps_on_spoof", value).apply()

    var altitude: String
        get() = prefs.getString("altitude", "0.0") ?: "0.0"
        set(value) = prefs.edit().putString("altitude", value).apply()

    /** 海拔相对基准值的最大起伏（±米），0 表示固定海拔 */
    var altitudeVariationM: Int
        get() = prefs.getInt("altitude_variation_m", AltitudeModel.DEFAULT_VARIATION_M)
        set(value) = prefs.edit().putInt("altitude_variation_m", value).apply()

    /** 运动真实度随机强度，取值见 MotionRealism.Level.id */
    var realismLevel: Int
        get() = prefs.getInt("realism_level", MotionRealism.DEFAULT_LEVEL_ID)
        set(value) = prefs.edit().putInt("realism_level", value).apply()

    /** 路线模拟速度浮动范围（±百分比） */
    var speedFluctuationPct: Int
        get() = prefs.getInt("speed_fluctuation_pct", MotionRealism.DEFAULT_SPEED_FLUCTUATION_PCT)
        set(value) = prefs.edit().putInt("speed_fluctuation_pct", value).apply()

    /** system_server 侧定位注入周期（毫秒），缺省 400 = 现行行为；越界值读取时回落缺省（InjectCadence 同口径） */
    var heartbeatIntervalMs: Long
        get() {
            val v = prefs.getLong("heartbeat_interval_ms", InjectCadence.DEFAULT_HEARTBEAT_INTERVAL_MS)
            return if (v in InjectCadence.MIN_HEARTBEAT_INTERVAL_MS..InjectCadence.MAX_HEARTBEAT_INTERVAL_MS) v
            else InjectCadence.DEFAULT_HEARTBEAT_INTERVAL_MS
        }
        set(value) = prefs.edit().putLong("heartbeat_interval_ms", value).apply()

    /** App 侧定位推送周期（毫秒），缺省 1000 = 现行行为；越界值读取时回落缺省 */
    var motionTickMs: Long
        get() {
            val v = prefs.getLong("motion_tick_ms", InjectCadence.DEFAULT_MOTION_TICK_MS)
            return if (v in InjectCadence.MIN_MOTION_TICK_MS..InjectCadence.MAX_MOTION_TICK_MS) v
            else InjectCadence.DEFAULT_MOTION_TICK_MS
        }
        set(value) = prefs.edit().putLong("motion_tick_ms", value).apply()

    /** 录制的个人步态模板（GaitTemplate.encode() 的结果），空串表示未录制 */
    var gaitTemplate: String
        get() = prefs.getString("gait_template", "") ?: ""
        set(value) = prefs.edit().putString("gait_template", value).apply()

    var useGaitTemplate: Boolean
        get() = prefs.getBoolean("use_gait_template", false)
        set(value) = prefs.edit().putBoolean("use_gait_template", value).apply()

    /** 打开 App 时地图停留在上次选定的位置，而不是自动跳到真实位置；默认关闭，打开时定位到当前位置 */
    var keepLastMapPosition: Boolean
        get() = prefs.getBoolean("keep_last_map_position", false)
        set(value) = prefs.edit().putBoolean("keep_last_map_position", value).apply()

    /** 路线停止后不回到真实位置，在停下的地方接着定点模拟 */
    var stayAtRouteStopPoint: Boolean
        get() = prefs.getBoolean("stay_at_route_stop_point", false)
        set(value) = prefs.edit().putBoolean("stay_at_route_stop_point", value).apply()

    var lastMapLat: String
        get() = prefs.getString("last_map_lat", "") ?: ""
        set(value) = prefs.edit().putString("last_map_lat", value).apply()

    var lastMapLng: String
        get() = prefs.getString("last_map_lng", "") ?: ""
        set(value) = prefs.edit().putString("last_map_lng", value).apply()

    var satelliteCount: String
        get() = prefs.getString("satellite_count", "10") ?: "10"
        set(value) = prefs.edit().putString("satellite_count", value).apply()

    fun getSavedLocations(): List<SavedLocation> {
        val jsonString = prefs.getString("saved_locations", "[]") ?: "[]"
        val list = mutableListOf<SavedLocation>()
        try {
            val jsonArray = JSONArray(jsonString)
            for (i in 0 until jsonArray.length()) {
                // 逐条容错（opt）：坏条目跳过，不再因单条脏记录丢掉整张收藏表
                val obj = jsonArray.optJSONObject(i) ?: continue
                val lat = obj.optDouble("lat", Double.NaN)
                val lng = obj.optDouble("lng", Double.NaN)
                if (!lat.isFinite() || !lng.isFinite()) continue
                list.add(
                    SavedLocation(
                        name = obj.optString("name", ""),
                        lat = lat,
                        lng = lng,
                        wifiJson = obj.optString("wifiJson", "[]"),
                        cellJson = obj.optString("cellJson", "[]"),
                        bluetoothJson = obj.optString("bluetoothJson", "[]"),
                        // 老版本写入的收藏没有这个 key，has() 为 false 时保持 null
                        sourceLocationId = if (obj.has("sourceLocationId")) obj.optLong("sourceLocationId") else null
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return list
    }

    /**
     * 两条收藏是否视为"同一条"：都来自同一条采集记录（sourceLocationId 相同且非空）时按
     * 来源关联判断——这样编辑过采集点坐标也认得出来；否则退回按 name+lat+lng 精确匹配
     * （手动收藏、或老版本写入的没有来源 id 的收藏）。不能只按坐标匹配，那样会把同一坐标
     * 下其他名字/其他来源的收藏一并命中。
     */
    private fun isSameSavedLocation(a: SavedLocation, b: SavedLocation): Boolean {
        if (a.sourceLocationId != null && b.sourceLocationId != null) {
            return a.sourceLocationId == b.sourceLocationId
        }
        return a.name == b.name && a.lat == b.lat && a.lng == b.lng
    }

    /**
     * 收藏表读改写的互斥锁：本类所有写入口（addSavedLocation/removeSavedLocation/
     * saveLocationList）与下方复合原子 API（updateSavedLocations/mergeSavedLocations）
     * 的单次调用都在锁内完成"读整表 → 修改 → 写回"，入口互相之间整体串行，
     * 防止两个并发写各自基于旧快照互相覆盖丢条目。
     *
     * 注意：锁只串行化"经过本类入口"的读写。调用方在锁外自行 getSavedLocations() 取快照、
     * 内存改完再经入口写回的复合读改写（导入合并 applyImportPackage、收藏切换
     * toggleCollectedLocationFavorite、按来源删收藏 removeFavoriteBySourceLocationId、
     * syncFavoriteCoordinateIfExists 的读→删→加），其快照读取不在锁内，与收藏写并发时
     * 后写者仍会整表覆盖前写者丢条目——这类调用方必须整体迁移到下方复合 API，
     * 让整个读-合并-写都落进这把锁，才能真正串行。
     */
    private val savedLocationsLock = Any()

    fun addSavedLocation(location: SavedLocation) {
        synchronized(savedLocationsLock) {
            val list = getSavedLocations().toMutableList()
            list.removeAll { isSameSavedLocation(it, location) }
            list.add(location)
            saveLocationList(list)
        }
    }

    fun removeSavedLocation(location: SavedLocation) {
        synchronized(savedLocationsLock) {
            val list = getSavedLocations().toMutableList()
            list.removeAll { isSameSavedLocation(it, location) }
            saveLocationList(list)
        }
    }

    fun saveLocationList(list: List<SavedLocation>) {
        synchronized(savedLocationsLock) {
            val jsonArray = JSONArray()
            list.forEach {
                val obj = JSONObject()
                obj.put("name", it.name)
                obj.put("lat", it.lat)
                obj.put("lng", it.lng)
                obj.put("wifiJson", it.wifiJson)
                obj.put("cellJson", it.cellJson)
                obj.put("bluetoothJson", it.bluetoothJson)
                if (it.sourceLocationId != null) {
                    obj.put("sourceLocationId", it.sourceLocationId)
                }
                jsonArray.put(obj)
            }
            prefs.edit().putString("saved_locations", jsonArray.toString()).apply()
        }
    }

    /**
     * 复合原子 API（B28-F4）：整个"读整表 → [transform] 修改 → 写回"都在
     * [savedLocationsLock] 内一次完成，消除调用方在锁外拿快照、内存改完再写回的
     * 跨多次加锁调用的复合读改写竞态（后写者整表覆盖前写者丢条目）。
     * transform 收到锁内当前整表的可变副本，直接在其上增删改；返回前统一落盘。
     * transform 抛异常时异常向上传播且不写回，表保持原值。
     * 调用方：导入合并、收藏切换 toggleCollectedLocationFavorite、
     * syncFavoriteCoordinateIfExists、removeFavoriteBySourceLocationId 等复合读改写整体迁移至此。
     */
    fun updateSavedLocations(transform: (MutableList<SavedLocation>) -> Unit) {
        synchronized(savedLocationsLock) {
            val list = getSavedLocations().toMutableList()
            transform(list)
            saveLocationList(list)
        }
    }

    /**
     * 原子合并（B28-F4）：[toAdd] 中不与现有收藏重复（按 [isSame] 判定）的才追加，
     * 整个"读整表 → 查重 → 追加 → 写回"在 [savedLocationsLock] 内一次完成。
     * 返回实际新增的条目（已存在的不重复写入）；没有新增时不落盘、表保持原值。
     * 调用方：导入合并 applyImportPackage（此前读在锁外，与主线程收藏写并发会丢收藏）。
     */
    fun mergeSavedLocations(
        toAdd: List<SavedLocation>,
        isSame: (SavedLocation, SavedLocation) -> Boolean
    ): List<SavedLocation> {
        synchronized(savedLocationsLock) {
            val list = getSavedLocations().toMutableList()
            val added = mutableListOf<SavedLocation>()
            toAdd.forEach { loc ->
                if (list.none { isSame(it, loc) }) {
                    list.add(loc)
                    added.add(loc)
                }
            }
            if (added.isNotEmpty()) {
                saveLocationList(list)
            }
            return added
        }
    }

    fun getSavedRoutes(): List<SavedRoute> {
        val jsonString = prefs.getString("saved_routes", "[]") ?: "[]"
        val list = mutableListOf<SavedRoute>()
        try {
            val jsonArray = JSONArray(jsonString)
            for (i in 0 until jsonArray.length()) {
                // 逐条容错：一条坏记录只丢自己，不再整表解析失败返回空
                val obj = jsonArray.optJSONObject(i) ?: continue
                val pointsArray = obj.optJSONArray("points") ?: continue
                val name = obj.optString("name", "")
                if (name.isBlank()) continue
                val points = (0 until pointsArray.length()).mapNotNull { j ->
                    val p = pointsArray.optJSONObject(j) ?: return@mapNotNull null
                    val lat = p.optDouble("lat", Double.NaN)
                    val lng = p.optDouble("lng", Double.NaN)
                    if (!lat.isFinite() || !lng.isFinite()) return@mapNotNull null
                    // 回读红绿灯停留秒数（B17-F6）：与 saveRouteList 的 wait_sec 持久化对应，缺失按 0
                    val wait = p.optDouble("wait_sec", 0.0).takeIf { it.isFinite() } ?: 0.0
                    RoutePoint(lat, lng, wait)
                }
                if (points.isEmpty()) continue
                list.add(SavedRoute(name = name, points = points))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return list
    }

    /**
     * 路线表读改写的互斥锁（B28-F4 (b)）：与收藏路径同模式。addSavedRoute/removeSavedRoute
     * 的"读整表 → 增/删 → 写回"必须整体在锁内完成——只锁三个入口的各自单次调用挡不住
     * 复合读改写竞态。当前路线 prefs 增删无存活调用方（UI 实际走 Room），属一致性加固。
     */
    private val savedRoutesLock = Any()

    fun addSavedRoute(route: SavedRoute) {
        synchronized(savedRoutesLock) {
            val list = getSavedRoutes().toMutableList()
            list.add(route)
            saveRouteList(list)
        }
    }

    fun removeSavedRoute(route: SavedRoute) {
        synchronized(savedRoutesLock) {
            val list = getSavedRoutes().toMutableList()
            // 按整体相等（name+points）精确删除，不再按 name 全删：同名路线不会被误伤
            list.removeAll { it == route }
            saveRouteList(list)
        }
    }

    private fun saveRouteList(list: List<SavedRoute>) {
        synchronized(savedRoutesLock) {
            val jsonArray = JSONArray()
            list.forEach { route ->
                val obj = JSONObject()
                obj.put("name", route.name)
                val pointsArray = JSONArray()
                route.points.forEach { p ->
                    val pObj = JSONObject()
                    pObj.put("lat", p.lat)
                    pObj.put("lng", p.lng)
                    // 红绿灯停留秒数随路线持久化（B17-F6），回读见 getSavedRoutes
                    pObj.put("wait_sec", p.waitSec)
                    pointsArray.put(pObj)
                }
                obj.put("points", pointsArray)
                jsonArray.put(obj)
            }
            prefs.edit().putString("saved_routes", jsonArray.toString()).apply()
        }
    }

    fun getAppCoordinateSystems(): Map<String, String> {
        val jsonString = prefs.getString("app_coordinate_systems", "{}") ?: "{}"
        val map = mutableMapOf<String, String>()
        try {
            val jsonObj = JSONObject(jsonString)
            for (key in jsonObj.keys()) {
                // 历史版本/导入数据可能残留 "AUTO" 条目：hook 侧对 "AUTO" 与缺省同等处理，
                // 留着只会让 UI 把它计为"已自定义"。读取时过滤，保证 containsKey 恒为非默认自定义配置
                val value = jsonObj.getString(key)
                if (value != "AUTO") {
                    map[key] = value
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return map
    }

    fun setAppCoordinateSystems(map: Map<String, String>) {
        val jsonObj = JSONObject()
        map.forEach { (k, v) ->
            // "AUTO" 与未配置在 hook 侧（CoordinateConverter）完全等价，绝不持久化该值，
            // 保证 UI 侧 containsKey 恒为"非默认的自定义配置"（导入数据同样过滤）
            if (v != "AUTO") {
                jsonObj.put(k, v)
            }
        }
        prefs.edit().putString("app_coordinate_systems", jsonObj.toString()).apply()
    }

    /** 移除单个包名的坐标系映射（恢复"未配置"状态）；整个键不存在时视为已移除 */
    fun removeAppCoordinateSystem(packageName: String) {
        val map = getAppCoordinateSystems().toMutableMap()
        if (map.remove(packageName) != null || prefs.contains("app_coordinate_systems")) {
            setAppCoordinateSystems(map)
        }
    }

    /** system_server 级定位 Hook（实验性）里被勾选生效的目标 App 包名集合 */
    fun getSystemHookPackages(): Set<String> {
        val jsonString = prefs.getString("system_hook_packages", "[]") ?: "[]"
        val set = mutableSetOf<String>()
        try {
            val jsonArray = JSONArray(jsonString)
            for (i in 0 until jsonArray.length()) {
                set.add(jsonArray.getString(i))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return set
    }

    fun setSystemHookPackages(packages: Set<String>) {
        val jsonArray = JSONArray()
        packages.forEach { jsonArray.put(it) }
        prefs.edit().putString("system_hook_packages", jsonArray.toString()).apply()
    }

    /** 是否开启全局模拟模式（除本应用与系统基础核心外对所有应用生效） */
    var isSystemHookGlobalMode: Boolean
        get() = prefs.getBoolean("is_system_hook_global_mode", true)
        set(value) = prefs.edit().putBoolean("is_system_hook_global_mode", value).apply()
}
