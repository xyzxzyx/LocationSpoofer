package com.vincenthzr.locationspoofer.data.repository

import android.content.Context
import android.location.LocationManager
import android.os.Build
import com.vincenthzr.locationspoofer.data.db.SavedRouteDao
import com.vincenthzr.locationspoofer.data.db.SavedRouteEntity
import com.vincenthzr.locationspoofer.data.model.RootSetupTestResult
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import com.vincenthzr.locationspoofer.utils.ConfigManager
import com.vincenthzr.locationspoofer.utils.LSPosedManager
import com.vincenthzr.locationspoofer.utils.RootManager
import com.vincenthzr.locationspoofer.utils.SettingsManager
import com.vincenthzr.locationspoofer.utils.SpoofMode
import com.vincenthzr.locationspoofer.utils.XposedModuleStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

class LocationRepository(
    private val appContext: Context,
    private val configManager: ConfigManager,
    private val rootManager: RootManager,
    private val lsposedManager: LSPosedManager,
    private val settingsManager: SettingsManager,
    private val savedRouteDao: SavedRouteDao,
    private val spoofingServiceController: SpoofingServiceController
) {
    /**
     * 会话互斥：startSpoofing/stopSpoofing/updateConfig/recoverAfterBoot 对 SpoofingState 与
     * desired_config 的写入串进同一临界区。start 进入临界区后复查 prefs.isSpoofingActive，
     * 等锁期间被停止的启动直接作废（不复活已停止的会话）；stopSpoofing 递增 ConfigManager
     * 的会话序号（acquireSessionToken(active=false)），先到会话携带旧序号的 active 写入会被
     * writeLocked 丢弃——消除多入口（UI / 通知栏 / Tasker / 开机恢复）并发下
     * "已停止的会话继续投递伪造定位"。
     * prefs.isSpoofingActive 是调用方的启动/停止意图标记，先于仓库调用写入，临界区内作为最终依据复查。
     */
    private val sessionMutex = Mutex()

    /** 最近一次向前台服务登记的会话模式（true=mock）；开机窗口登记后由绑定对账校对 */
    @Volatile private var lastRegisteredServiceMockMode: Boolean? = null

    /** 进行中的绑定对账观察者；会话正常启动/停止时取消 */
    private var reconciliationJob: kotlinx.coroutines.Job? = null

    /** 绑定对账观察者用；本仓库是 Koin single，随进程存活，观察者随会话结束自行退出 */
    private val reconciliationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    companion object {
        /**
         * 开机恢复等待 Xposed 绑定落地的最长时间。BootCompletedReceiver 对整条恢复链路有
         * 8s 预算（RECOVERY_TIMEOUT_MS），su 探测约占 2s，这里只留 5s，超时后按持久化的
         * 上次会话模式恢复，交给绑定对账兜底。
         */
        private const val BOOT_BIND_WAIT_MS = 5_000L

        /** 窗口期登记的会话等待绑定落地做模式对账的最长时间 */
        private const val BIND_RECONCILE_WAIT_MS = 30_000L

        /**
         * 路线点位序列化上限（route_points 加固）：超出上限的路线在序列化/入库前均匀抽稀。
         * 无界路线会把 prefs（desired_config）与 saved_routes 的 pointsJson 撑大，拖慢冷启动解析
         * 与恢复遍历；发布通道对 >128KB 已有 FD 文件兜底，这里只管 prefs 体积。
         */
        const val MAX_PERSISTED_ROUTE_POINTS = 10_000
    }

    /** 用户在设置里选择的 root 方案；解析失败（脏数据/尚未设置）时退回 AUTO */
    suspend fun checkRootAccess(): Boolean = rootManager.checkRootAccess()

    /** 检测 Root 权限与框架配置通道是否正常，返回完整诊断结果供设置页"测试"按钮展示 */
    suspend fun testRootSetup(): RootSetupTestResult = rootManager.testRootSetup()

    /** 强制停止目标 App，让它们下次启动时加载当前模块并订阅框架配置 */
    suspend fun forceStopApps(packages: List<String>) = rootManager.forceStopApps(packages)

    /**
     * 设备重启 / App 更新后的统一自愈入口：恢复 Root 后台运行权限，
     * 并在模拟定位此前处于开启状态时重新调用 startSpoofing() 发布完整配置。
     * 供 BootCompletedReceiver 和 MainViewModel.initialize() 共同复用，
     * 避免这段逻辑两处各写一份。
     */
    suspend fun recoverAfterBoot(context: Context): Boolean {
        val hasRoot = rootManager.checkRootAccess()
        var stopLeftoverService = false

        // 开机/重装窗口内 Xposed 绑定还没落地，isModuleActive() 读到的瞬时值几乎必然是 false；
        // 用它判模式会把 Root 会话登记成免 Root（服务端 startMockPushing 注册测试定位源失败后
        // abortMockMode 直接把正在跑的 Hook 会话停掉）。等绑定结果落地（或超时）再做后续判定。
        if (settingsManager.isSpoofingActive && !settingsManager.forceMockMode) {
            withTimeoutOrNull(BOOT_BIND_WAIT_MS) {
                XposedModuleStatus.isModuleActive.first { it }
            }
        }

        sessionMutex.withLock {
            if (settingsManager.isSpoofingActive) {
                // Root 模式下模拟由 system_server 的 Hook 心跳持续投递，不依赖本 App 进程存活；
                // App 进程死亡/更新后重新 startSpoofing() 会发布一份"定点 + 无路线 + 新 start_timestamp"
                // 的全新会话，把正在运行的路线模拟覆盖掉——目标 App 瞬间跳到 lastSpoofed 点
                //（真机复现 2026-11-16 21:48：重装 APK 后 MY_PACKAGE_REPLACED + 用户打开 App 各触发一次，
                // 路线推进位置 → 目标点 449.7m 跳变）。这里只确保前台保活服务在跑，不重写框架配置。
                if (!spoofingServiceController.isRunning) {
                    // lastSpoofed 同样可能被脏值污染：非有限回退，避免 Infinity 坐标进入前台服务/配置。
                    // 成对快照读（SettingsManager.getLastSpoofedPosition）：lat/lng 各取一次后成对返回，
                    // 消除两次独立读取之间被并发批量写入插入的"A 会话纬度 + B 会话经度"撕裂窗口
                    val (rawLastLat, rawLastLng) = settingsManager.getLastSpoofedPosition()
                    val lastLat = rawLastLat.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                    val lastLng = rawLastLng.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                    if (lastLat != 0.0 && lastLng != 0.0) {
                        // 会话模式不读启动窗口的瞬时值：
                        // - 用户显式开了"强制免 Root"→ mock；
                        // - startSpoofing 持久化的"上次会话实际模式"存在 → 直接用它（权威）；
                        // - 绑定已落地 → 以实际判定为准；
                        // - 无 Root → 几乎不可能是 Hook 会话，按 mock（保持旧行为，免 Root 用户恢复不受影响）；
                        // - 其余（有 Root、绑定等待超时、又无模式记录）→ null：不猜。此时错启 mock 推送
                        //   会在 MockLocationPusher.start() 抛 SecurityException 后触发 abortMockMode 的
                        //   STOP 广播，把还在跑的 Hook 会话连坐停掉——宁可不启前台服务（Hook 投递不依赖
                        //   本 App 进程），交给绑定对账落地后按实际模式补启。
                        val sessionMockMode = when {
                            settingsManager.forceMockMode -> true
                            settingsManager.lastSessionMockMode != null -> settingsManager.lastSessionMockMode!!
                            XposedModuleStatus.isModuleActive.value -> false
                            !hasRoot -> true
                            else -> null
                        }
                        if (sessionMockMode == null) {
                            // 有 Root、绑定等待超时、又无上次会话模式记录：不猜模式，不启服务；
                            // 绑定落地后由对账按实际模式补启（坐标用持久化的恢复点）
                            launchModeReconciliation(startIfAbsent = true, lat = lastLat, lng = lastLng)
                        } else {
                            spoofingServiceController.startForeground(context, lastLat, lastLng, sessionMockMode)
                            lastRegisteredServiceMockMode = sessionMockMode
                            // 绑定等待超时 + 无模式记录时窗口期登记仍可能带着错的 mockMode：
                            // 起绑定对账，落地后按实际模式纠正（见 launchModeReconciliation）
                            launchModeReconciliation()
                        }
                    }
                }
            } else if (spoofingServiceController.isRunning) {
                val configStillActive = configManager.currentConfig()?.optBoolean("active", false) == true
                // stopSpoofing 自己也要取 sessionMutex（非重入锁）：锁内直接调用会自锁死等。
                // 只记标记，收敛动作统一放到锁外执行；配置仍 active 的残留也交给锁外的
                // "prefs 为准收敛"处理，不再无条件跳过停写（跳过会留下 active 残留，
                // 被 ConfigManager 重连/重启原样重发布给框架，已停止的模拟复活）。
                stopLeftoverService = !configStillActive
            }
        }

        // 分叉收敛（以 prefs 为准）：
        // 1) 配置已 inactive 但保活服务还在跑：上一轮停止只完成一半，补一次完整 stop。
        // 2) prefs 已停但 desired_config 仍 active：stop 的 prefs 写入与配置写入之间进程被杀，
        //    或旧版本"联网窗口内停止被启动协程覆盖"留下的残留。ConfigManager 重连（init 的
        //    service collect）与 3 秒 pending 重试循环会把 lastJson 原样重发布给框架，active
        //    残留会让已停止的模拟复活——这里完整 stop 写回 inactive 配置并撤销测试定位源，
        //    阻断重发布。反向分叉（prefs=true 而配置 inactive）不自动重建会话：用残缺状态重新
        //    发布 active 会把旧路线/坐标甚至 (0,0) 停止配置回放成活动会话（见上方对重复
        //    startSpoofing 的说明），框架侧保持 inactive 是安全侧，界面由 initialize 按 prefs 恢复。
        // 两个收敛动作只在启动窗口（MainViewModel.initialize / BootCompletedReceiver）执行，
        // 执行前复查 prefs：窗口期间用户已经发起新会话（prefs 重新为 true）时让位，不清掉新会话。
        val prefsStillInactive = !settingsManager.isSpoofingActive
        if (stopLeftoverService && prefsStillInactive) {
            stopSpoofing(context)
        } else if (prefsStillInactive &&
            configManager.currentConfig()?.optBoolean("active", false) == true
        ) {
            stopSpoofing(context)
        }

        return hasRoot
    }

    fun isModuleActive(): Boolean = lsposedManager.isModuleActive()

    /** 当前是否走免 Root 模式，见 [SpoofMode] */
    fun isMockMode(): Boolean = SpoofMode.isMockMode(settingsManager)

    /**
     * 窗口期会话的模式对账：启动窗口内（绑定等待超时 + 无持久化模式记录）恢复路径可能没启
     * 前台服务、或带着错的 mockMode 启了。这里等 Xposed 绑定落地后：
     * 1. [startIfAbsent] 且会话仍活跃但服务没跑 → 按实际模式补启前台服务（恢复路径
     *    "宁可不启、不猜模式"的兜底，保活通知不缺失）；
     * 2. 服务在跑但登记模式与实际不一致 → 按实际模式重发启动：登记成 mock 但实际是 Root 时，
     *    服务端 isRunning&&mockMode=false 分支会停掉错启的 mock 推送，Root 会话不再被
     *    MockLocationPusher 注册失败连坐停掉；
     * 3. 模式一致 → 不动服务。
     * 每次只挂一个观察者；会话结束（prefs 停）或超时后自行退出。
     */
    private fun launchModeReconciliation(startIfAbsent: Boolean = false, lat: Double = 0.0, lng: Double = 0.0) {
        val registeredMockMode = lastRegisteredServiceMockMode
        reconciliationJob?.cancel()
        reconciliationJob = reconciliationScope.launch {
            val bound = withTimeoutOrNull(BIND_RECONCILE_WAIT_MS) {
                XposedModuleStatus.isModuleActive.first { it }
            }
            if (bound != true) return@launch
            if (!settingsManager.isSpoofingActive) return@launch
            if (registeredMockMode == null) {
                // 补启路径：服务已在跑说明别处已经按某个模式登记，不需要这里补
                if (!startIfAbsent || spoofingServiceController.isRunning) return@launch
            } else {
                // 校正路径：服务没了（会话已停/服务被杀）没有对账对象
                if (!spoofingServiceController.isRunning) return@launch
            }
            sessionMutex.withLock {
                // 双重复查：等锁期间会话可能已被停止或以正确模式重新登记
                if (!settingsManager.isSpoofingActive) return@withLock
                if (lastRegisteredServiceMockMode != registeredMockMode) return@withLock
                if (registeredMockMode == null) {
                    // 补启：按实际模式登记前台服务（窗口期没敢猜模式），坐标用恢复点
                    if (spoofingServiceController.isRunning) return@withLock
                    spoofingServiceController.startForeground(appContext, lat, lng, isMockMode())
                    lastRegisteredServiceMockMode = isMockMode()
                } else {
                    // 校正：只切换服务的 mock 推送分支，不重建通知
                    if (!spoofingServiceController.isRunning) return@withLock
                    val actualMockMode = isMockMode()
                    if (actualMockMode == registeredMockMode) return@withLock
                    spoofingServiceController.reconfigureSession(appContext, actualMockMode)
                    lastRegisteredServiceMockMode = actualMockMode
                    // 猜测模式被纠正时同步回写"上次会话实际模式"：猜测路径已把临时值落进
                    // prefs（见 startSpoofing 决策表），不跟着纠正的话，Root 会话停止时
                    // stopSpoofing 会按陈旧的 mock 记录漏 revoke mock_location，
                    // 系统安全中心里残留"模拟位置中"
                    settingsManager.lastSessionMockMode = actualMockMode
                }
            }
        }
    }

    suspend fun startSpoofing(
        context: Context,
        lat: Double,
        lng: Double,
        simMode: String,
        simBearing: Float,
        startTime: Long,
        routePoints: List<RoutePoint>,
        isRouteMode: Boolean,
        appCoordinateSystems: Map<String, String>,
        wifiJson: String = "[]",
        cellJson: String = "[]",
        bluetoothJson: String = "[]",
        mockWifi: Boolean = true,
        mockCell: Boolean = true,
        mockBluetooth: Boolean = true,
        enableJitter: Boolean = true,
        speedMs: Double = 0.0,
        stopAtDestination: Boolean = false,
        enableStepSimulation: Boolean = true,
        stepCadenceSpm: Int = 165,
        isAutoCadence: Boolean = true,
        /** 停止后的"交还真实位置"临时会话：prefs 已停但需要发布短暂 active 配置，复查条件取反 */
        isPostStopHandoff: Boolean = false
    ) {
        // Root 老用户（上次会话是 Hook 模式）在绑定落地前外部启动（Tasker 开机 START 等）：
        // 瞬时 isMockMode() 会把会话登记成 mock，MockLocationPusher 注册失败触发 abortMockMode
        // 把刚启动的会话连坐停掉。等绑定落地再定模式；mock 用户无持久化 root 记录，不等待不加延迟。
        if (!settingsManager.forceMockMode &&
            settingsManager.lastSessionMockMode == false &&
            !XposedModuleStatus.isModuleActive.value
        ) {
            withTimeoutOrNull(BOOT_BIND_WAIT_MS) {
                XposedModuleStatus.isModuleActive.first { it }
            }
        }

        // Root 探测放锁外（进入临界区前）：su 调用最慢 15s，不能拖住 sessionMutex 上排队
        // 的其他 start/stop 入口。只在决策表前三项（强制 mock / 持久化记录 / 绑定已落地）
        // 都可能不命中时才探测；探测结果只在锁内决策表落到最后一项时参与判定，
        // 其余分支以锁内复查到的条件为准。
        val hasRoot = if (!settingsManager.forceMockMode &&
            settingsManager.lastSessionMockMode == null &&
            !XposedModuleStatus.isModuleActive.value
        ) {
            rootManager.checkRootAccess()
        } else false

        sessionMutex.withLock {
            // 复查启动意图：常规启动要求 prefs 已记"正在模拟"（等锁期间被停止的启动直接作废，
            // 不发布任何 active 写入、不复活已停止的会话）；停止后交还真实位置的临时会话相反，
            // 只在"期间又开始了新模拟"时让位（prefs 已被新会话置回 true）。
            if (isPostStopHandoff) {
                if (settingsManager.isSpoofingActive) return@withLock
            } else if (!settingsManager.isSpoofingActive) {
                return@withLock
            }

            // 会话模式沿用 recoverAfterBoot 的决策表，不裸读绑定窗口的瞬时 isMockMode()：
            // - 用户显式开了"强制免 Root"→ mock；
            // - startSpoofing 持久化的"上次会话实际模式"存在 → 以记录为准（权威）；
            //   记录为 false（上次是 Hook 会话）时绝不回退瞬时值——超时窗口内 isMockMode()
            //   恒为 true，回退会把 Root 会话登记成 mock：跳过 grant → MockLocationPusher
            //   注册测试定位源失败 → abortMockMode 的 STOP 广播把刚启动的会话连坐停掉
            //   （真机复现链路，见 SpoofingService.abortMockMode）；
            // - 绑定已落地 → 以实际判定为准（此时 isMockMode() 已是绑定后的真实值）；
            // - 无 Root → 几乎不可能是 Hook 会话，按 mock；
            // - 其余（有 Root、绑定等待超时、无模式记录）：无法在本窗口分辨"装了 LSPosed 的
            //   Root 老用户"与"有 su 但从没装 LSPosed 的免 Root 用户"（后者绑定永远不落地，
            //   猜 Root 会让模拟静默失效且无记录可供下次启动参考）。故临时按 mock 登记，
            //   并做两件事兜底：① grantMockLocation 补授 appops——此时模拟位置权限可能停在
            //   上次 Root 会话 stop 的 revoke 残留（default），不补授会让 MockLocationPusher
            //   注册测试定位源抛 SecurityException 触发 abortMockMode 连坐停会话；② 挂绑定
            //   对账观察者（launchModeReconciliation），绑定落地后按实际模式纠正——实际是
            //   Root 时 reconfigureSession 切掉 mock 推送分支，残余危害只剩有界的 30 秒
            //   双通道投递窗口（系统"模拟位置中"标记同窗口，自愈），StopReceiver 消费 active
            //   字段不受影响。猜测值落进 lastSessionMockMode 后，下次启动/恢复即有记录可依。
            var modeGuessed = false
            val sessionMockMode = when {
                settingsManager.forceMockMode -> true
                settingsManager.lastSessionMockMode != null -> settingsManager.lastSessionMockMode!!
                XposedModuleStatus.isModuleActive.value -> isMockMode()
                !hasRoot -> true
                // 有 Root、无记录、绑定未落地：按 mock 临时登记 + grant + 对账兜底（见上）
                else -> {
                    modeGuessed = true
                    true
                }
            }
            // 猜测 mock 的窗口期会话也要 grant：appops 可能是上次 Root 会话 revoke 的残留
            if (!sessionMockMode || modeGuessed) rootManager.grantMockLocation()
            settingsManager.lastSessionMockMode = sessionMockMode

            SpoofingState.isActive = true
            SpoofingState.latitude = lat
            SpoofingState.longitude = lng
            SpoofingState.startTimestamp = startTime
            SpoofingState.realismLevel = settingsManager.realismLevel
            SpoofingState.speedFluctuationPct = settingsManager.speedFluctuationPct
            SpoofingState.routeDistanceOffset = 0.0
            SpoofingState.simMode = simMode
            SpoofingState.simBearing = simBearing
            SpoofingState.wifiJson = wifiJson
            SpoofingState.cellJson = cellJson
            SpoofingState.bluetoothJson = bluetoothJson
            SpoofingState.routeJson = routePointsToJson(routePoints)
            SpoofingState.isRouteMode = isRouteMode
            SpoofingState.enableJitter = enableJitter

            // 与 stopSpoofing() 里的 revokeMockLocation() 对称：上一次停止模拟时会把
            // android:mock_location 重置为 default（用于避免被系统安全中心一直记录为"模拟中"），
            // 如果这里不重新授予，第二次开始模拟时该 AppOps 就会一直停留在 default，
            // 导致"模拟一次后关闭再开就再也无法模拟"。
            // 免 Root 模式这个权限由用户在开发者选项里选，不去碰 su；grant 已按模式在上方执行
            val alt = settingsManager.altitude.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it in -10_000.0..10_000.0 } ?: 0.0
            val satCount = (settingsManager.satelliteCount.toIntOrNull() ?: 20).coerceIn(4, 32)
            configManager.saveConfig(
                lat,
                lng,
                true,
                simMode,
                simBearing,
                startTime,
                routePoints,
                isRouteMode,
                SpoofingState.wifiJson,
                appCoordinateSystems,
                SpoofingState.cellJson,
                SpoofingState.bluetoothJson,
                mockWifi,
                mockCell,
                mockBluetooth,
                enableJitter,
                alt,
                satCount,
                speedMs,
                stopAtDestination,
                enableStepSimulation,
                stepCadenceSpm,
                isAutoCadence,
                sessionToken = configManager.acquireSessionToken(active = true)
            )

            spoofingServiceController.startForeground(context, lat, lng, sessionMockMode)
            lastRegisteredServiceMockMode = sessionMockMode
            // 会话以实际模式（绑定已落地）或权威记录/强制 mock 登记，不需要对账；
            // 有 Root + 无记录 + 绑定未落地的窗口期登记带着猜测的 mock 模式（见上方决策表
            // 注释：grant 补授 + 对账纠正），起绑定对账观察者兜底
            if (modeGuessed) {
                launchModeReconciliation()
            } else {
                reconciliationJob?.cancel()
            }

            // Root 模式下对系统级 Hook 的目标 App 施加后台保活豁免（deviceidle 白名单 + appops 后台运行
            // 允许 + active 桶）：目标切后台不被冻结器冻结/杀死，定位投递才不会因为 binder 缓冲无人消费
            // 而降频（SystemLocationServiceHooker 的冻结降频是兜底，不是首选）。免 Root 模式无 root
            // shell，跳过。
            if (!sessionMockMode) {
                val targets = configManager.currentConfig()?.optJSONArray("system_hook_packages")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it, null) }
                }.orEmpty()
                if (targets.isNotEmpty()) {
                    rootManager.applyTargetKeepAliveExemptions(targets)
                }
            }
        }
    }

    suspend fun stopSpoofing(context: Context) {
        sessionMutex.withLock {
            // 撤销 mock_location 以"会话实际模式"为准（startSpoofing 持久化的记录），不读
            // isMockMode() 瞬时值：运行中绑定翻转（模块被停用/重新生效）会误撤用户在开发者
            // 选项里的"模拟位置信息应用"选择，或漏撤 Root 会话的授权记录；无记录时（从未
            // 启动过会话的收尾路径）退回瞬时判定，保持旧行为。
            val mockMode = settingsManager.lastSessionMockMode ?: isMockMode()
            // 停止方递增会话序号：之后晚到的旧会话 active=true 写入会被 writeLocked 丢弃
            val stopToken = configManager.acquireSessionToken(active = false)
            SpoofingState.isActive = false
            SpoofingState.latitude = 0.0
            SpoofingState.longitude = 0.0
            SpoofingState.wifiJson = "[]"
            SpoofingState.cellJson = "[]"
            SpoofingState.bluetoothJson = "[]"
            SpoofingState.routeJson = "[]"
            SpoofingState.isRouteMode = false
            configManager.saveConfig(0.0, 0.0, false, sessionToken = stopToken)
            settingsManager.clearLastSpoofedSession()
            reconciliationJob?.cancel()
            lastRegisteredServiceMockMode = null

            // 1. 撤销免 Root 模式登记的测试定位源。放在这里而不只靠服务：进程被杀后服务不在了，定位源还会残留
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (lm != null) {
                val providers = buildList {
                    add(LocationManager.GPS_PROVIDER)
                    add(LocationManager.NETWORK_PROVIDER)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                }
                for (provider in providers) {
                    runCatching { lm.setTestProviderEnabled(provider, false) }
                    runCatching { lm.removeTestProvider(provider) }
                }
            }

            // 2. 停止前台模拟服务
            spoofingServiceController.stop(context)

            // 3. 彻底重置系统的 mock_location 状态，防止被澎湃OS/系统安全中心记录为模拟中。
            // 免 Root 模式不能重置：这个权限就是用户在开发者选项里选的"模拟位置信息应用"，重置等于取消选择
            if (!mockMode) rootManager.revokeMockLocation()
        }
    }

    val isFloatingJoystickShowing: Boolean get() = spoofingServiceController.isFloatingJoystickShowing

    /** 最近一次发布的完整配置（含路线几何/速度/模式），UI 恢复路线会话显示用；无会话时为 null */
    fun currentConfig(): org.json.JSONObject? = configManager.currentConfig()

    fun setFloatingJoystickVisible(context: Context, visible: Boolean) =
        spoofingServiceController.setFloatingJoystickVisible(context, visible)

    /** 只改配置里的部分字段，见 [ConfigManager.patchConfig] */
    suspend fun patchConfig(mutate: (JSONObject) -> Unit): Boolean = configManager.patchConfig(mutate)

    /** 系统进程读取的配置写入失败事件，界面据此提示用户 */
    val configWriteFailures get() = configManager.writeFailures

    /** 路线 / 摇杆移动过程中刷新周边 Wi-Fi、基站、蓝牙数据，不改动位置和运动状态 */
    suspend fun updateEnvironment(wifiJson: String, cellJson: String, bluetoothJson: String) {
        // 会话已停止时不再回写状态：晚到的环境刷新会把 stopSpoofing 刚清空的
        // SpoofingState.wifi/cell/bluetooth 重新填上，残留到下一次会话的开头
        if (!settingsManager.isSpoofingActive) return
        SpoofingState.wifiJson = wifiJson
        SpoofingState.cellJson = cellJson
        SpoofingState.bluetoothJson = bluetoothJson
        configManager.patchConfig { configManager.putEnvironment(it, wifiJson, cellJson, bluetoothJson) }
    }

    suspend fun updateConfig(
        lat: Double,
        lng: Double,
        simMode: String,
        simBearing: Float,
        startTime: Long,
        routePoints: List<RoutePoint>,
        isRouteMode: Boolean,
        appCoordinateSystems: Map<String, String>,
        wifiJson: String = SpoofingState.wifiJson,
        cellJson: String = SpoofingState.cellJson,
        bluetoothJson: String = SpoofingState.bluetoothJson,
        mockWifi: Boolean = true,
        mockCell: Boolean = true,
        mockBluetooth: Boolean = true,
        enableJitter: Boolean = true,
        speedMs: Double = 0.0,
        stopAtDestination: Boolean = false,
        enableStepSimulation: Boolean = true,
        stepCadenceSpm: Int = 165,
        isAutoCadence: Boolean = true
    ) {
        sessionMutex.withLock {
            // updateConfig 只属于活跃会话（地图上改点时刷新位置）：等锁期间会话已被停止时，
            // 不再发布 active=true 的整份配置——此前无复查，晚到的整份重写会复活已停止的会话
            if (!settingsManager.isSpoofingActive) return@withLock
            SpoofingState.latitude = lat
            SpoofingState.longitude = lng
            SpoofingState.startTimestamp = startTime
            SpoofingState.simMode = simMode
            SpoofingState.simBearing = simBearing
            SpoofingState.routeJson = routePointsToJson(routePoints)
            SpoofingState.isRouteMode = isRouteMode
            SpoofingState.wifiJson = wifiJson
            SpoofingState.cellJson = cellJson
            SpoofingState.bluetoothJson = bluetoothJson
            SpoofingState.enableJitter = enableJitter
            // 与 startSpoofing 同款边界校验：脏值（Infinity/NaN/越界）不入配置
            val alt = settingsManager.altitude.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it in -10_000.0..10_000.0 } ?: 0.0
            val satCount = (settingsManager.satelliteCount.toIntOrNull() ?: 20).coerceIn(4, 32)
            configManager.saveConfig(
                lat,
                lng,
                true,
                simMode,
                simBearing,
                startTime,
                routePoints,
                isRouteMode,
                SpoofingState.wifiJson,
                appCoordinateSystems,
                SpoofingState.cellJson,
                SpoofingState.bluetoothJson,
                mockWifi,
                mockCell,
                mockBluetooth,
                enableJitter,
                alt,
                satCount,
                speedMs,
                stopAtDestination,
                enableStepSimulation,
                stepCadenceSpm,
                isAutoCadence,
                // 当前活跃会话的序号：带序号写入，停止方递增序号后晚到的重写会被丢弃
                sessionToken = configManager.currentSessionToken()
            )
        }
    }

    private fun routePointsToJson(points: List<RoutePoint>): String {
        // 超限抽稀：等距取样保留首尾，避免采集/导入把数万点的路线原样写进持久化
        val capped = if (points.size > MAX_PERSISTED_ROUTE_POINTS) {
            val step = points.size.toDouble() / MAX_PERSISTED_ROUTE_POINTS
            List(MAX_PERSISTED_ROUTE_POINTS) { idx ->
                points[(idx * step).toInt().coerceIn(0, points.size - 1)]
            }
        } else points
        val arr = JSONArray()
        capped.forEach { p ->
            // 序列化时校验有限性与合法区间：NaN/Infinity 点进配置会让下游解析出崩溃坐标
            if (!p.lat.isFinite() || !p.lng.isFinite() ||
                p.lat !in -90.0..90.0 || p.lng !in -180.0..180.0
            ) return@forEach
            arr.put(JSONObject().apply {
                put("lat", p.lat)
                put("lng", p.lng)
                // wait_sec 全链路贯通：恢复路径与 Xposed 端按它实现红绿灯停留
                put("wait_sec", p.waitSec)
            })
        }
        return arr.toString()
    }

    fun getSavedRoutes(): kotlinx.coroutines.flow.Flow<List<SavedRouteEntity>> {
        return savedRouteDao.getAllSavedRoutes()
    }

    suspend fun getAllSavedRoutesList(): List<SavedRouteEntity> {
        return savedRouteDao.getAllSavedRoutesList()
    }

    suspend fun insertSavedRoute(name: String, points: List<RoutePoint>) {
        val pointsJson = routePointsToJson(points)
        savedRouteDao.insertSavedRoute(
            SavedRouteEntity(
                name = name,
                pointsJson = pointsJson
            )
        )
    }

    suspend fun insertSavedRouteEntity(route: SavedRouteEntity) {
        savedRouteDao.insertSavedRoute(route)
    }

    suspend fun deleteSavedRoute(route: SavedRouteEntity) {
        savedRouteDao.deleteSavedRoute(route)
    }
}
