package com.vincenthzr.locationspoofer

import com.vincenthzr.locationspoofer.ui.components.AlertDialog
import android.Manifest
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.core.net.toUri
import com.vincenthzr.locationspoofer.data.model.GaitRecordingState
import com.vincenthzr.locationspoofer.ui.screen.InitializingScreen
import com.vincenthzr.locationspoofer.ui.screen.LanguageSelectionScreen
import com.vincenthzr.locationspoofer.ui.theme.AppColorSchemeDark
import com.vincenthzr.locationspoofer.ui.theme.AppColorSchemeLight
import com.vincenthzr.locationspoofer.ui.theme.DarkBg
import com.vincenthzr.locationspoofer.ui.theme.LightBg
import com.vincenthzr.locationspoofer.ui.theme.LocalAppDarkTheme
import com.vincenthzr.locationspoofer.ui.R as UiR
import com.vincenthzr.locationspoofer.utils.BackgroundPower
import com.vincenthzr.locationspoofer.utils.LocaleUtils
import com.vincenthzr.locationspoofer.utils.SettingsManager
import com.vincenthzr.locationspoofer.viewmodel.MainViewModel
import com.vincenthzr.locationspoofer.viewmodel.getSavedLanguage
import org.koin.androidx.viewmodel.ext.android.viewModel

private const val KEY_BACKGROUND_POWER_OPENED = "background_power_opened"
private const val STATE_BACKGROUND_POWER_DISMISSED = "background_power_dismissed"
// B21-F3：串行授权队列跨重建（旋转/低内存回收）恢复用
private const val STATE_PERMISSION_QUEUE = "permission_queue_steps"
private const val STATE_PERMISSION_CURRENT = "permission_queue_current"
private const val STATE_PERMISSION_RUNTIME_GRANTED = "permission_queue_runtime_granted"
private const val STATE_PERMISSION_IN_FLIGHT = "permission_queue_in_flight"
private const val STATE_PERMISSION_GUIDE_SHOWING = "permission_queue_guide_showing"

// 和 enableEdgeToEdge 默认的导航栏遮罩一样
private val LIGHT_NAV_SCRIM = Color.argb(0xE6, 0xFF, 0xFF, 0xFF)
private val DARK_NAV_SCRIM = Color.argb(0x80, 0x1B, 0x1B, 0x1B)

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModel()

    private val runtimePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val locationGranted = results[Manifest.permission.ACCESS_FINE_LOCATION]
                ?: (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            // B21-F3：只记录结果并解除等待，下一步由 advancePermissionQueue 发起
            //（原来这里背靠背连弹后台定位/悬浮窗/电池优化，互相覆盖）
            runtimePermissionsGranted = locationGranted
            onQueueStepReturned()
        }

    private val backgroundLocationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // API 30+ 上后台定位不能直接弹窗请求（请求即拒绝）：引导弹窗（B21-F2）
                // 插到剩余步骤最前面，纳入 B21-F3 队列按序弹出，不和后续界面叠加
                permissionQueue =
                    listOf(PermissionStep.BackgroundLocationGuide) + (permissionQueue ?: emptyList())
            }
            onQueueStepReturned()
        }

    /**
     * B21-F3：悬浮窗设置页、后台定位引导详情页、电池优化对话框统一走 for-result 启动，
     * 每个步骤都有恰好一次的返回回调来推进串行队列（不依赖 onPause/onWindowFocusChanged
     * 启发式——系统对话框在不同版本上对生命周期的影响不一致）
     */
    private val settingsResultLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            onQueueStepReturned()
        }

    /** 一个系统界面步骤结束：解除等待、清掉当前步骤并推进队列 */
    private fun onQueueStepReturned() {
        queueStepInFlight = false
        currentStep = null
        advancePermissionQueue()
    }

    /** 后台定位被拒时跳应用详情/位置设置页的引导弹窗（B21-F2）；B21-F3 起由队列逐步驱动 */
    private var showBackgroundLocationGuide by mutableStateOf(false)

    /** @return true 表示已发起跳转（结果回调会推进队列）；false 时调用方需自行放行队列 */
    private fun openAppDetailsForBackgroundLocation(): Boolean {
        return try {
            settingsResultLauncher.launch(
                android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:$packageName".toUri()
                )
            )
            true
        } catch (_: Exception) {
            try {
                settingsResultLauncher.launch(
                    android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        val prefs = newBase.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val isLangSet = prefs.getBoolean("is_language_set", false)
        val lang = if (isLangSet) prefs.getString("language", "") ?: "" else ""

        val context = if (lang.isNotEmpty()) {
            LocaleUtils.wrap(newBase, lang)
        } else {
            newBase
        }
        super.attachBaseContext(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // 仅在初始启动或语言变更后同步系统 Locale
        // AppCompatDelegate.setApplicationLocales 会自动处理持久化
        val savedLang = viewModel.getSavedLanguage()
        val currentLocales = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        if (savedLang.isNotEmpty() && (currentLocales.isEmpty || currentLocales.toLanguageTags() != savedLang)) {
            androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
                androidx.core.os.LocaleListCompat.forLanguageTags(savedLang)
            )
        }

        // 语言切换、旋转等导致的重建不重复跳转授权页，只在冷启动时检查一次（B21-X1）：
        // savedInstanceState != null 表示这是重建，跳过权限检查（与注释意图一致）
        overlayPromptHandled = savedInstanceState != null
        if (savedInstanceState == null) {
            checkAndRequestPermissions()
        }

        backgroundPowerPromptDismissed = savedInstanceState?.getBoolean(STATE_BACKGROUND_POWER_DISMISSED) == true

        // B21-F3：从重建状态恢复串行授权队列（保存逻辑见 onSaveInstanceState）。
        // 队列仍在跑时不重复发起新一轮 checkAndRequestPermissions，等用户从当前系统界面
        // 返回，由各步骤的 result 回调继续推进
        savedInstanceState?.getStringArray(STATE_PERMISSION_QUEUE)?.let { names ->
            val restored = names.mapNotNull { PermissionStep.fromName(it) }
            if (restored.isNotEmpty()) {
                permissionQueue = restored
                currentStep = savedInstanceState.getString(STATE_PERMISSION_CURRENT)
                    ?.let { PermissionStep.fromName(it) }
                runtimePermissionsGranted = savedInstanceState.getBoolean(STATE_PERMISSION_RUNTIME_GRANTED)
                queueStepInFlight = savedInstanceState.getBoolean(STATE_PERMISSION_IN_FLIGHT)
                showBackgroundLocationGuide = savedInstanceState.getBoolean(STATE_PERMISSION_GUIDE_SHOWING)
            }
        }

        // B22-F3（API 26–30 冷启动先亮后暗）：第一帧前就按持久化的主题给窗口上深浅色。
        // Compose 的 SideEffect 要等首帧组合提交后才跑，那时 windowBackground 已经按
        // themes.xml 的 @color/window_background 画过一帧（values-night 只随 uiMode 解析，
        // 应用内手动选的深色在 API<31 上不会体现）→ 先亮后暗。这里在 setContent 之前
        // 同步读 SettingsManager（SharedPreferences，可同步读）算出深浅色并直接刷窗口背景，
        // 让首帧就与所选主题一致；组合提交后的 SideEffect 继续负责运行中切换。
        applyWindowBackgroundBeforeFirstFrame()
        applyWindowNightMode(SettingsManager(this).themeMode)

        setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides this@MainActivity
            ) {
                val uiState by viewModel.uiState.collectAsState()
                val systemDark = isSystemInDarkTheme()
                val isDark = when (uiState.themeMode) {
                    SettingsManager.THEME_MODE_LIGHT -> false
                    SettingsManager.THEME_MODE_DARK -> true
                    else -> systemDark
                }
                // 状态栏图标的深浅默认只看系统，手动选了深浅色要跟着改
                DisposableEffect(isDark) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { isDark },
                        navigationBarStyle = SystemBarStyle.auto(LIGHT_NAV_SCRIM, DARK_NAV_SCRIM) { isDark }
                    )
                    onDispose { }
                }
                val colorScheme = if (isDark) AppColorSchemeDark else AppColorSchemeLight
                // 窗口背景和系统启动画面也要和软件的深浅色一致，否则冷启动会闪一下系统的颜色
                SideEffect { window.setBackgroundDrawable(ColorDrawable(colorScheme.background.toArgb())) }
                LaunchedEffect(uiState.themeMode) { applyWindowNightMode(uiState.themeMode) }
                // 从最近任务中隐藏：改的是本 App 已有任务的属性，切走后多任务界面就不再显示
                LaunchedEffect(uiState.hideFromRecents) {
                    runCatching {
                        getSystemService(android.app.ActivityManager::class.java)
                            ?.appTasks
                            ?.forEach { it.setExcludeFromRecents(uiState.hideFromRecents) }
                    }
                }
                // 步态录制（倒计时/采集）在 Activity 级 ViewModel 的协程里跑，用户中途退出
                // 设置页甚至熄屏把手机放进口袋后录制仍要继续：常亮必须挂在 Activity 窗口上，
                // 不能绑定在设置页组合（页面销毁即清掉，熄屏后加速度计数据会中断）。
                // Processing 阶段只做 CPU 提取、不采传感器，不需要常亮
                DisposableEffect(uiState.gaitRecording) {
                    val recording = uiState.gaitRecording
                    val keepAwake = recording is GaitRecordingState.Countdown || recording is GaitRecordingState.Recording
                    if (keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    onDispose { }
                }
                val baseDensity = LocalDensity.current
                val appDensity = remember(baseDensity.density, baseDensity.fontScale, uiState.adaptiveScale, uiState.pageScale) {
                    Density(
                        baseDensity.density * uiState.adaptiveScale * uiState.pageScale,
                        baseDensity.fontScale.coerceAtMost(1.15f)
                    )
                }

                // 核心：在 Compose 层级内部通过 CompositionLocalProvider 动态刷新
                // 使用 remember(uiState.currentLanguage) 确保语言切换时重新计算 Context
                val context = LocalContext.current
                val wrappedContext = remember(uiState.currentLanguage) {
                    if (uiState.currentLanguage.isNotEmpty()) {
                        LocaleUtils.wrap(context, uiState.currentLanguage)
                    } else {
                        context
                    }
                }
                val configuration = wrappedContext.resources.configuration

                CompositionLocalProvider(
                    LocalContext provides wrappedContext,
                    LocalConfiguration provides configuration,
                    LocalDensity provides appDensity,
                    LocalAppDarkTheme provides isDark
                ) {
                    MaterialTheme(colorScheme = colorScheme) {
                        top.yukonga.miuix.kmp.theme.MiuixTheme(
                            colors = if (isDark) {
                                top.yukonga.miuix.kmp.theme.darkColorScheme()
                            } else {
                                top.yukonga.miuix.kmp.theme.lightColorScheme()
                            }
                        ) {
                            Surface(
                                modifier = Modifier.fillMaxSize(),
                                color = MaterialTheme.colorScheme.background
                            ) {
                                MainScreen(
                                    viewModel = viewModel,
                                    uiState = uiState,
                                    isDark = isDark
                                )
                                if (!uiState.isInitializing) BackgroundPowerPrompt()
                                if (showBackgroundLocationGuide) {
                                    // 用项目 ScaledDialogs 包装（DialogUsageTest 守护）
                                    AlertDialog(
                                        onDismissRequest = {
                                            showBackgroundLocationGuide = false
                                            // 引导弹窗被关闭（含返回键）也要放行队列，否则后续步骤卡住
                                            onQueueStepReturned()
                                        },
                                        title = { Text(stringResource(com.vincenthzr.locationspoofer.ui.R.string.background_location_denied_title)) },
                                        text = { Text(stringResource(com.vincenthzr.locationspoofer.ui.R.string.background_location_denied_text)) },
                                        confirmButton = {
                                            TextButton(onClick = {
                                                showBackgroundLocationGuide = false
                                                // 引导弹窗确认→打开详情/位置设置页（for-result 启动），
                                                // 返回回调推进队列继续弹剩余步骤；跳不起来时自行放行
                                                if (!openAppDetailsForBackgroundLocation()) onQueueStepReturned()
                                            }) {
                                                Text(stringResource(com.vincenthzr.locationspoofer.ui.R.string.background_location_open_settings))
                                            }
                                        },
                                        dismissButton = {
                                            TextButton(onClick = {
                                                showBackgroundLocationGuide = false
                                                onQueueStepReturned()
                                            }) {
                                                Text(stringResource(com.vincenthzr.locationspoofer.ui.R.string.cancel))
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** 让系统下次画启动画面时就用选好的深浅色。Android 12 以下没有这个接口，只能靠窗口背景 */
    private fun applyWindowNightMode(themeMode: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        getSystemService(UiModeManager::class.java)?.setApplicationNightMode(
            when (themeMode) {
                SettingsManager.THEME_MODE_LIGHT -> UiModeManager.MODE_NIGHT_NO
                SettingsManager.THEME_MODE_DARK -> UiModeManager.MODE_NIGHT_YES
                else -> UiModeManager.MODE_NIGHT_AUTO
            }
        )
    }

    /**
     * B22-F3：首帧前按持久化主题同步刷窗口背景（与 [applyWindowNightMode] 一起在
     * [onCreate] 的 setContent 之前调用）。API 26–30 上应用内手动选的深色不经过
     * uiMode（applyWindowNightMode 在 SDK_INT < S 直接 return），values-night 的
     * window_background 不解析，只能在这里直接给窗口上色。深浅色取自 app-ui 的
     * AppColors（LightBg/DarkBg），与 values(-night)/colors.xml 的 window_background、
     * Compose 的 AppColorScheme*.background 三方同源，首帧起就不跳色。
     */
    private fun applyWindowBackgroundBeforeFirstFrame() {
        val dark = when (SettingsManager(this).themeMode) {
            SettingsManager.THEME_MODE_LIGHT -> false
            SettingsManager.THEME_MODE_DARK -> true
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
        window.setBackgroundDrawable(ColorDrawable(if (dark) DarkBg.toArgb() else LightBg.toArgb()))
    }

    private fun checkAndRequestPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_PHONE_STATE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val notGranted = permissions.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

        // B21-F3：所有授权界面进串行队列，一次只发起一步，避免互相覆盖。
        // 全部已授予时后续步骤（后台定位/电池优化）仍要照旧发起，先置 granted
        runtimePermissionsGranted = notGranted.isEmpty()
        permissionQueue = buildList {
            if (notGranted.isNotEmpty()) add(PermissionStep.RuntimePermissions(notGranted))
            add(PermissionStep.BackgroundLocation)
            add(PermissionStep.OverlaySettings)
            add(PermissionStep.BatteryOptimization)
        }
        advancePermissionQueue()
    }

    // ========== B21-F3：系统授权界面串行队列 ==========
    // 运行时权限对话框、后台定位对话框、悬浮窗设置页、电池优化对话框此前背靠背串发，
    // 后一个界面立即覆盖前一个（悬浮窗设置页 Activity 顶掉刚弹出的后台定位对话框，
    // 电池优化对话框又叠在悬浮窗设置页之上）。现在改为队列：一次只发起一步，发起后
    // 置 queueStepInFlight 等待用户返回；所有系统界面统一经 result launcher 发起，
    // 返回回调（onQueueStepReturned）解除等待并推进下一步；引导弹窗是应用内对话框，
    // 由其按钮/关闭回调推进。不依赖 onResume/onWindowFocusChanged 启发式（系统对话框
    // 对生命周期的影响因版本而异）。队列经 onSaveInstanceState 跨重建恢复。

    /** 队列节点：RuntimePermissions 携带本次要请求的权限列表 */
    private sealed class PermissionStep {
        class RuntimePermissions(val permissions: List<String>) : PermissionStep()
        data object BackgroundLocation : PermissionStep()
        data object OverlaySettings : PermissionStep()
        data object BatteryOptimization : PermissionStep()
        data object BackgroundLocationGuide : PermissionStep()

        /** 旋转/进程回收后经 onSaveInstanceState 恢复队列用 */
        fun saveName(): String = when (this) {
            is RuntimePermissions -> "RuntimePermissions"
            BackgroundLocation -> "BackgroundLocation"
            OverlaySettings -> "OverlaySettings"
            BatteryOptimization -> "BatteryOptimization"
            BackgroundLocationGuide -> "BackgroundLocationGuide"
        }

        companion object {
            fun fromName(name: String): PermissionStep? = when (name) {
                "BackgroundLocation" -> BackgroundLocation
                "OverlaySettings" -> OverlaySettings
                "BatteryOptimization" -> BatteryOptimization
                "BackgroundLocationGuide" -> BackgroundLocationGuide
                else -> null // RuntimePermissions 在重建后走 granted 分支重建，不恢复
            }
        }
    }

    /** 待执行队列；null 表示当前没有排队中的授权流程 */
    private var permissionQueue: List<PermissionStep>? = null

    /** 当前已发起、等待用户返回的步骤；与 queueStepInFlight 一起用于状态恢复 */
    private var currentStep: PermissionStep? = null

    /** 当前已有系统界面在等待用户返回；防同一轮返回被重复推进 */
    private var queueStepInFlight = false

    /** 运行时权限结果（供后续节点判断是否继续请求后台定位/电池优化豁免） */
    private var runtimePermissionsGranted = false

    /** 整条队列走完才置 true（onWindowFocusChanged 用它门控 vivo 后台高耗电提示） */
    private var permissionsRequested = false

    private fun advancePermissionQueue() {
        if (queueStepInFlight) return // 上一系统界面还没回来，等用户处理完
        val queue = permissionQueue ?: return
        if (queue.isEmpty()) {
            permissionQueue = null
            // 整条队列走完才放行 vivo 后台高耗电提示（B21-F3）
            permissionsRequested = true
            return
        }
        when (val step = queue.first()) {
            is PermissionStep.RuntimePermissions -> {
                permissionQueue = queue.drop(1)
                currentStep = step
                queueStepInFlight = true
                runtimePermissionLauncher.launch(step.permissions.toTypedArray())
            }
            PermissionStep.BackgroundLocation -> {
                permissionQueue = queue.drop(1)
                if (runtimePermissionsGranted && checkBackgroundLocation()) {
                    currentStep = step
                    queueStepInFlight = true
                } else {
                    advancePermissionQueue() // 没弹界面（未授予/已授权/低版本）：接着走
                }
            }
            PermissionStep.OverlaySettings -> {
                permissionQueue = queue.drop(1)
                if (requestOverlayPermissionIfNeeded()) {
                    currentStep = step
                    queueStepInFlight = true
                } else {
                    advancePermissionQueue() // 已授权或已处理过：接着走
                }
            }
            PermissionStep.BatteryOptimization -> {
                permissionQueue = queue.drop(1)
                if (runtimePermissionsGranted && requestIgnoreBatteryOptimizations()) {
                    currentStep = step
                    queueStepInFlight = true
                } else {
                    advancePermissionQueue() // 已豁免/弹不出：接着走
                }
            }
            PermissionStep.BackgroundLocationGuide -> {
                permissionQueue = queue.drop(1)
                currentStep = step
                showBackgroundLocationGuide = true
                // 应用内对话框不占系统窗口，但必须等用户选择后再出队：
                // 确认→for-result 跳设置页、返回回调推进；取消/关闭→对话框回调推进。
                // 否则剩余步骤（悬浮窗设置页/电池优化）会立刻叠加在引导弹窗之上
                queueStepInFlight = true
            }
        }
    }

    private var backgroundPowerPromptDismissed = false
    private var showBackgroundPowerPrompt by mutableStateOf(false)

    /**
     * vivo 要允许后台高耗电，否则免 Root 模式会被冻结。系统权限弹窗和授权页都在上面时窗口没有焦点，
     * 拿回焦点说明它们都结束了，这时才提示。查不到开关状态：每次启动都提示，点过"去设置"才不再提示
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // B21-F3：队列推进只由各步骤的返回回调驱动（不在这里推进，避免与回调双重推进）。
        // 拿回焦点且整条队列已走完（permissionsRequested）才提示 vivo 后台高耗电
        if (!hasFocus || !permissionsRequested || backgroundPowerPromptDismissed || !BackgroundPower.needsSetup) return
        val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_BACKGROUND_POWER_OPENED, false)) showBackgroundPowerPrompt = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 选语言、旋转屏幕导致的重建不算新的启动
        outState.putBoolean(STATE_BACKGROUND_POWER_DISMISSED, backgroundPowerPromptDismissed)
        // B21-F3：串行授权队列跨重建恢复（否则旋转屏幕会丢掉剩余步骤，后台定位/悬浮窗/
        // 电池优化就再也不弹了）。RuntimePermissions 不持久化：重建后按 granted 处理，
        // 结果回调丢失的运行时权限下次冷启动仍会重新检查
        permissionQueue?.let { queue ->
            outState.putStringArray(
                STATE_PERMISSION_QUEUE,
                queue.map { it.saveName() }.toTypedArray()
            )
        }
        currentStep?.let { outState.putString(STATE_PERMISSION_CURRENT, it.saveName()) }
        outState.putBoolean(STATE_PERMISSION_RUNTIME_GRANTED, runtimePermissionsGranted)
        outState.putBoolean(STATE_PERMISSION_IN_FLIGHT, queueStepInFlight)
        // 引导弹窗是 Compose 状态，不持久化的话旋转后弹窗消失而队列还在等它（卡死）
        outState.putBoolean(STATE_PERMISSION_GUIDE_SHOWING, currentStep is PermissionStep.BackgroundLocationGuide)
    }

    @Composable
    private fun BackgroundPowerPrompt() {
        if (!showBackgroundPowerPrompt) return
        AlertDialog(
            onDismissRequest = { dismissBackgroundPowerPrompt() },
            title = { Text(stringResource(UiR.string.background_power_title)) },
            text = { Text(stringResource(UiR.string.background_power_text)) },
            confirmButton = {
                TextButton(onClick = {
                    showBackgroundPowerPrompt = false
                    getSharedPreferences("app_settings", Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_BACKGROUND_POWER_OPENED, true).apply()
                    BackgroundPower.openSettings(this@MainActivity)
                }) {
                    Text(stringResource(UiR.string.background_power_open))
                }
            },
            dismissButton = {
                TextButton(onClick = { dismissBackgroundPowerPrompt() }) {
                    Text(stringResource(UiR.string.background_power_later))
                }
            }
        )
    }

    private fun dismissBackgroundPowerPrompt() {
        showBackgroundPowerPrompt = false
        backgroundPowerPromptDismissed = true
    }

    private var overlayPromptHandled = false

    /**
     * 悬浮摇杆需要"显示在其他应用上层"权限：没有就跳系统授权页。B21-F3 起经
     * settingsResultLauncher for-result 启动，返回回调推进串行队列
     * @return true 表示打开了悬浮窗设置页（本轮已由队列驱动推进）
     */
    private fun requestOverlayPermissionIfNeeded(): Boolean {
        if (overlayPromptHandled || android.provider.Settings.canDrawOverlays(this)) return false
        overlayPromptHandled = true
        android.widget.Toast.makeText(
            this,
            getString(com.vincenthzr.locationspoofer.ui.R.string.overlay_permission_on_launch),
            android.widget.Toast.LENGTH_LONG
        ).show()
        return try {
            settingsResultLauncher.launch(
                android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    "package:$packageName".toUri()
                )
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    /** @return true 表示弹出了请求对话框（本轮已由队列驱动推进） */
    private fun checkBackgroundLocation(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                return true
            }
        }
        return false
    }

    /**
     * 后台持续模拟需要豁免电池优化（本应用不上架 Play 商店）。B21-F3 起经
     * settingsResultLauncher for-result 启动，返回回调推进串行队列
     * @return true 表示弹出了系统对话框或打开了设置页（本轮已由队列驱动推进）
     */
    @android.annotation.SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations(): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return false
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return false
        return try {
            settingsResultLauncher.launch(
                android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData("package:$packageName".toUri())
            )
            true
        } catch (_: Exception) {
            try {
                settingsResultLauncher.launch(
                    android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}

@Composable
fun MainScreen(
    viewModel: MainViewModel,
    uiState: com.vincenthzr.locationspoofer.data.model.AppState,
    isDark: Boolean
) {
    when {
        uiState.isInitializing -> InitializingScreen(isDark)
        !uiState.isLanguageSet -> LanguageSelectionScreen(viewModel)
        else -> com.vincenthzr.locationspoofer.ui.screen.MainScaffoldScreen(
            viewModel = viewModel,
            uiState = uiState
        )
    }
    com.vincenthzr.locationspoofer.ui.screen.CollectionInfoDialogHost(viewModel, uiState)
    com.vincenthzr.locationspoofer.ui.screen.settings.MockSetupDialogHost(viewModel, uiState)
}
