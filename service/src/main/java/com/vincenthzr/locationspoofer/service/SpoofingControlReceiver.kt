package com.vincenthzr.locationspoofer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.vincenthzr.locationspoofer.data.motion.MotionController
import com.vincenthzr.locationspoofer.data.repository.LocationRepository
import com.vincenthzr.locationspoofer.data.repository.SettingsRepository
import com.vincenthzr.locationspoofer.data.state.NotificationActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * 供 Tasker/MacroDroid 等自动化 App 通过发送广播开启/关闭模拟定位：
 * - com.vincenthzr.locationspoofer.START（附带 int extra "favorite"：收藏列表里的索引，从 0 开始）
 * - com.vincenthzr.locationspoofer.STOP
 * 只能从用户自己已保存的收藏点里选一个启动，不接受外部传入的任意坐标。
 *
 * B35-F2/B35-F3：本接收器受自定义签名级权限保护（service/src/main/AndroidManifest.xml 中的
 * com.vincenthzr.locationspoofer.permission.CONTROL_SPOOFING，protectionLevel="signature"）。
 * android:permission 在发送侧由系统校验：不持有该权限的第三方应用发送的广播在进入
 * onReceive 之前就被丢弃，handleStart/handleStop 不会执行。只有与本项目同一签名密钥
 * 签名的应用（定义者自身天然持有）才能触发；外部自动化应用的授权方式见 README
 * 「自动化（Tasker / MacroDroid）」章节（共签发送方应用；pm grant 不能授签名级权限）。
 */
class SpoofingControlReceiver : BroadcastReceiver(), KoinComponent {
    private val locationRepository: LocationRepository by inject()
    private val settingsRepository: SettingsRepository by inject()
    private val motionController: MotionController by inject()

    companion object {
        const val ACTION_START = "com.vincenthzr.locationspoofer.START"
        const val ACTION_STOP = "com.vincenthzr.locationspoofer.STOP"
        const val EXTRA_FAVORITE = "favorite"

        // 与 BootCompletedReceiver.RECOVERY_TIMEOUT_MS 同一量级：goAsync 的广播窗口约 10s，
        // 尽量让整条启动链路（含 su 命令、服务绑定等待）在窗口内完成，pendingResult.finish()
        // 落在窗口内，避免广播被系统判超时 / PendingResult 泄漏。
        private const val START_TIMEOUT_MS = 8_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // 与 BootCompletedReceiver 一致：整条启动链路包进超时（约 8s < goAsync 约 10s 广播窗口），
                // 尽量让下面的 finish() 落在窗口内。注意超时打不断已进入的阻塞 su 调用
                // （RootManager 的 15s waitFor 上限），finish() 实际上限≈在途 su 的 15s，
                // 属尽力收敛而非硬保证。
                val action = withTimeoutOrNull(START_TIMEOUT_MS) {
                    when (intent.action) {
                        ACTION_START -> handleStart(context, intent)
                        ACTION_STOP -> handleStop(context)
                    }
                }
                if (action == null) {
                    android.util.Log.w(
                        "SpoofingControl",
                        "Spoofing control 结果=TIMEOUT action=${intent.action} (${START_TIMEOUT_MS}ms)"
                    )
                }
            } catch (t: Throwable) {
                // Tasker 触发的启动失败不能逃出协程崩掉 App 进程（镜像 BootCompletedReceiver 的兜底）
                android.util.Log.e("SpoofingControl", "Spoofing control failed", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleStart(context: Context, intent: Intent) {
        val index = intent.getIntExtra(EXTRA_FAVORITE, -1)
        val loc = settingsRepository.getSavedLocations().getOrNull(index) ?: return

        // 先记下"正在模拟"：还在进行的"交还真实位置"看到它就会作废，不会盖掉这次启动
        settingsRepository.isSpoofingActive = true
        settingsRepository.setLastSpoofedPosition(loc.lat, loc.lng)
        val now = System.currentTimeMillis()
        // 收藏点的环境 JSON 可能是空的（默认 "[]" / 手动收藏无环境）：开关开着但没数据时
        // 不能把 mock 开关原样下发——空 wifi_json/cell_json/bluetooth_json 配 mock_*=true
        // 会把目标 App 眼里的 Wi-Fi/基站/蓝牙环境整体清零，触发"无法连网"与定位饥饿
        // （真机回归，见 MainViewModelRoute.startSimulationWithPoints 同款门控）。
        // 解析失败或空容器（"[]"/"{}"）一律按无数据处理，与两条 UI 启动路径同语义。
        val hasWifi = runCatching {
            val obj = org.json.JSONObject(loc.wifiJson)
            obj.has("connectedWifi") || (obj.optJSONArray("nearbyWifi")?.length() ?: 0) > 0
        }.getOrDefault(false)
        val hasCell = runCatching { org.json.JSONArray(loc.cellJson).length() > 0 }.getOrDefault(false)
        val hasBt = runCatching { org.json.JSONArray(loc.bluetoothJson).length() > 0 }.getOrDefault(false)
        locationRepository.startSpoofing(
            context, loc.lat, loc.lng,
            "STILL", 0f, now,
            emptyList(), false,
            settingsRepository.getAppCoordinateSystems(),
            loc.wifiJson, loc.cellJson, loc.bluetoothJson,
            settingsRepository.mockWifi && hasWifi,
            settingsRepository.mockCell && hasCell,
            settingsRepository.mockBluetooth && hasBt,
            settingsRepository.enableJitter
        )
        // 与定点启动路径（MainViewModelSpoofing.startSpoofing 的 motionController.onStaticStarted）
        // 完全一致：复位残留的旧路线/摇杆会话——onStaticStarted 里 clearRoute 使 hasRoute=false，
        // FloatingJoystickService 的收集器随即 stopSelf 关掉悬浮窗；同时防止用户再推摇杆时
        // MotionController 以旧会话坐标经 writeManual patchConfig 把配置改写回旧 JOYSTICK 位置，
        // 静默顶掉本次广播指定的定点模拟。
        motionController.onStaticStarted(loc.lat, loc.lng)
    }

    /** 和通知栏的"停止模拟"走同一条路：路线、悬浮摇杆、界面一起停，并交还真实位置 */
    private fun handleStop(context: Context) {
        context.sendBroadcast(Intent(NotificationActions.STOP).setPackage(context.packageName))
    }
}
