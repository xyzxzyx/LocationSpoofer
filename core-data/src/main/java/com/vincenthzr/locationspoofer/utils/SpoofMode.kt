package com.vincenthzr.locationspoofer.utils

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 运行模式：LSPosed 模块生效时走 Hook（Root 模式）；没有生效、或用户强制选择时，
 * 走系统开发者选项里的"模拟位置"接口（免 Root 模式），见 MockLocationPusher。
 *
 * 注意 XposedModuleStatus.isModuleActive 的生命周期：默认 false，仅在
 * LocationApp 收到 XposedServiceHelper 异步绑定回调（onServiceBind → update）后置 true。
 * 进程启动到绑定落地之间存在窗口，窗口内的同步判定会把"模块实际已生效"误判为免 Root 模式，
 * 见 [isMockMode] 与 [resolveMockMode] 的文档。
 */
object SpoofMode {

    /**
     * [resolveMockMode] 等待 Xposed 绑定落地的默认上限。量级对齐
     * com.vincenthzr.locationspoofer.data.repository.LocationRepository 的
     * BOOT_BIND_WAIT_MS（开机恢复 8s 预算扣掉 ~2s su 探测后留 5s）——那边是 private
     * 常量无法复用，这里按同量级本地定义；若调整等待预算，两处需同步评估。
     */
    const val BIND_WAIT_TIMEOUT_MS = 5_000L

    /**
     * [resolveMockMode] 的判定结果。MOCK / ROOT 是"确定"结论；
     * UNKNOWN 表示"绑定未在超时内落地，当前无法判定"，不是"模块未生效"。
     */
    enum class MockModeResolution {
        /** 确定走免 Root 模式：用户显式开启了 forceMockMode（不等待，立即返回）。 */
        MOCK,

        /** 确定走 Hook（Root）模式：LSPosed 服务绑定已落地，模块实际生效。 */
        ROOT,

        /**
         * 无法判定：启动窗口内 Xposed 绑定还没落地，等满 timeoutMs 仍是 false。
         * isModuleActive == false 只代表"XposedService 绑定尚未发生"，
         * 不能证明模块未生效（模块 Hook 在 system_server 侧，与 App 侧绑定独立）。
         * 调用方收到 UNKNOWN 时要么继续等（重试 / 交给绑定落地后的对账兜底），
         * 要么按自身场景的保守策略处理；禁止把它等同于 [MOCK] 推进免 Root 流程。
         */
        UNKNOWN
    }

    /**
     * 同步判定。**只在绑定已落地的上下文里可靠**：forceMockMode 为用户显式选择不受
     * 绑定影响；而 !isModuleActive.value 在启动窗口内（XposedServiceHelper 异步回调
     * 还没把状态置 true）会把模块实际已生效的设备误判成免 Root 模式。
     *
     * 可靠场景举例：绑定落地后的 UI 重算（MainViewModelSettings 对 isModuleActive
     * collect 后重算）、已经等待过绑定的 startSpoofing / recoverAfterBoot 的后续逻辑、
     * 绑定对账回调。启动窗口内或拿不准是否还在窗口内的关键决策点，改用 [resolveMockMode]。
     */
    fun isMockMode(settings: SettingsManager): Boolean =
        settings.forceMockMode || !XposedModuleStatus.isModuleActive.value

    /**
     * 绑定感知的模式判定（挂起版）。关键决策点（ensureMockModeReady、startSpoofing
     * 的会话模式快照、restartApps 门控等）用它代替同步 [isMockMode]，避免在启动窗口内
     * 把"绑定未落地"当成"模块未生效"，导致 Root 用户被按免 Root 流程处理（登记成 mock
     * 会话、误启 MockLocationPusher、restartApps 走错分支等）：
     *
     * 1. settings.forceMockMode == true → [MockModeResolution.MOCK]（用户显式选择，不等待）；
     * 2. XposedModuleStatus.isModuleActive.value == true → [MockModeResolution.ROOT]
     *    （Hook 模式，不等待）；
     * 3. 否则挂起等待 isModuleActive 变 true，至多等 timeoutMs（默认
     *    [BIND_WAIT_TIMEOUT_MS]）：等到 → [MockModeResolution.ROOT]；
     *    超时 → [MockModeResolution.UNKNOWN]——区分"确定的免 Root"与"绑定未知"，
     *    由调用方决定兜底方式（重试 / 绑定落地后的对账），不再沿用同步语义把未知当 mock。
     *
     * 挂起等待可被协程取消（withTimeoutOrNull / StateFlow.first 均响应取消与超时）。
     */
    suspend fun resolveMockMode(
        settings: SettingsManager,
        timeoutMs: Long = BIND_WAIT_TIMEOUT_MS
    ): MockModeResolution {
        if (settings.forceMockMode) return MockModeResolution.MOCK
        if (XposedModuleStatus.isModuleActive.value) return MockModeResolution.ROOT
        val bound = withTimeoutOrNull(timeoutMs) {
            XposedModuleStatus.isModuleActive.first { it }
        } ?: false
        return if (bound) MockModeResolution.ROOT else MockModeResolution.UNKNOWN
    }

    /** 是否已在开发者选项里被选为"模拟位置信息应用" */
    fun hasMockLocationPermission(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }
}
