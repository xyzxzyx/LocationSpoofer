# 字段排查与修复实录（2026-11-16 ~ 2026-11-17）

> 对应症状：hook 运动校园（`com.zjwh.android_wh_physicalfitness`）后切后台出现「定位刷新迟缓 / 需要重新加载 / 轨迹瞬移到目标点 / 切后台久了丢路线数据」。
> 设备：OnePlus PLR110（ColorOS 16.1.0 / Android 16 / API 36，KernelSU + LSPosed API 102）。
> 本文是逐环实锤的根因链与修复清单；所有结论都有日志或命令输出支撑，标注了证据位置。

## 症状一：切后台 → 定位刷新停摆（54.7 秒空窗）

### 根因

ColorOS 把「无前台组件」的后台进程按 **`Cached(nirvana)[(cch-empty)]`** 秒杀（`logcat -b events` 的 `am_kill` 模式确认）。目标进程被杀：

- 全部定位监听器 binder 死亡（`Listener died and removed` ×16 + `GNSS status listener died` ×7）
- system_server 心跳单线程被冻结/死亡目标的 binder 拖住 → **所有目标**的投递全部停摆（帧级分析：rw 22.5/s → 0）
- App 进程内的 DispatchProbe 线程还在走 → 「App 内部状态活着、位置不动」的假象

### 修复（SystemLocationServiceHooker）

1. **心跳投递线程池化**：每目标独立投递（2–6 工作线程），单 tick 总等待 150ms 上限，队列 64 满时丢弃最旧——一个冻结目标不再拖垮全局
2. **帧龄丢弃**：投递任务执行时帧龄 > 2 秒直接丢弃——解冻/拉活后不回放旧帧（防瞬移）
3. **三路径前台保活**（TargetProcessKeepAlive，见下）
4. **Root 豁免**（部分有效）：deviceidle whitelist + appops 后台运行允许 + active standby bucket，每次开始模拟对白名单目标自动执行

### 后台保活：三路径

| 路径 | 场景 | 机制 |
|---|---|---|
| A 预防 | 进程活着、业务起服务 | hook 候选服务 onCreate/onStartCommand，叠加静默前台态（幂等） |
| B 空闲补拉 | 进程活着但空闲 | 进程内 startForegroundService 启动候选服务（15s 退避 + 3 败熔断） |
| C 杀后拉活 | 进程已被杀 | system_server（uid 1000）systemContext.startForegroundService 拉活 → 注入 hook 履行义务（10s 限频 + 30s 双 strike 熔断） |

候选服务：高德 `APSService`、`RunLocationService`、`DaemonService`、`PluginRunService`、图库 FGS。

## 症状二：瞬移到目标点（449.7m / 400m 单跳）

### 根因

`LocationRepository.recoverAfterBoot()` 在 App 进程死亡/更新后**重新 `startSpoofing()`**——发布一份「定点 + 无路线 + 新 start_timestamp」的全新会话，**覆盖掉 Hook 侧正在推进的路线会话**。触发链：`MY_PACKAGE_REPLACED` 广播 + 用户打开 App 的 `initialize()` 各触发一次。帧级证据：路线推进位置 → 目标点 449.7m 跳变，与配置重载时间戳严丝合缝。

### 修复

- `recoverAfterBoot` 不再重发配置（Root 模式下模拟由 system_server 心跳持续投递，不依赖 App 进程存活），只确保前台保活服务在跑
- App 侧从持久化 `desired_config` 恢复 UI 路线会话（`routePlanStage=RUNNING` + 完整路点 + 原始 `start_timestamp`）——UI 用与 Hook 端同源的 `traveledAt()` 公式，首个 tick 自动对齐

## 症状三：切后台久了「丢路线数据」

### 根因

进程被杀 → 重开 App → `initialize()` 硬编码 `routePlanStage=IDLE` + 清空 `routePoints`——Hook 侧会话其实活着（`ConfigManager.desired_config` 持久化 + 自动重发布），但 UI 显示路线消失。

### 修复

`initialize()` 从 `currentConfig()` 恢复路线会话显示（含 `stop_at_destination` / `sim_mode` / `speed_m_s`）。

## 症状四：「无法连接网络」红条（中午正常晚上坏）

### 根因

两条启动路径 mock 门控不一致 + SettingsManager v3 迁移重置开关：

1. 中午走**定点**路径（`mockWifi && canMockWifi` 门控，无环境数据 → mock_wifi=false → 正常）
2. 20:50 重装 APK → `SettingsManager` v3 迁移把 mock_wifi/cell/bluetooth **强制回 true**（prefs 实锤：`app_settings.xml` mtime 与迁移标志）
3. 晚上走**路线**路径（裸传 `_uiState.value.mockWifi`，**无 canMockWifi 门控**）→ `mock_wifi=true` + `wifi_json={}` 空数据下发 → 目标 App 的 Wi-Fi/基站/蓝牙环境被清零 → 定位 SDK 饥饿重试

### 修复

路线启动路径补齐与定点路径同款门控，且按**路线起点**重估 `canMockWifi/Cell/Bluetooth`（路线起点 ≠ 定位页评估点）。

## 「修复未生效」专项（这轮最大的教训）

三轮「还是一样」的真相：**修复代码从未运行**。逐环实锤：

| 环 | 断点 | 实锤 | 修复 |
|---|---|---|---|
| ① 代码上电 | LSPosed 热重载不换 system_server 里的旧 dex | HookStatus `load_kind: hot-reload` + pid 跨天不变 | 装机后必须重启框架（`svc power reboot`） |
| ② 类型门 | `pickService` 按「系统 API≥29」要求 manifest FGS 类型；真实边界是**目标 targetSdk≥34**（运动校园=33，无类型合法） | pm dump targetSdk=33 + 运行时 types=0x9 成功 | 类型门跟随 targetSdk |
| ③ systemContext | 保活函数自写 `getDeclaredMethod("currentActivityThread")` 在 ColorOS 16 抛 IllegalAccessException 被 `runCatching` 吞 → **恒 null** | 探针实锤 `probe: systemContext=null, abort` ×N | 复用已验证的 `SystemHookUtils.getSystemContext()`（getMethod 版） |

三条通用经验：

1. LSPosed 下「已构建+已安装」≠「已生效」——看 `load_kind` 和进程内行为，不看装机时间戳
2. FGS 类型约束跟随 **targetSdk**，不是系统 API level
3. 保活/恢复这类多环节链路，**每个静默出口都要留日志**——三个断点全是靠探针逐环定位的

## 投递质量修复（同一窗口发现）

- **GlobalMode 匹配日志无节流**：全局模式下每次目标 IPC 都打一行 → 实测 56 行/秒、4 分钟刷满 4MB 日志轮转。加 5 秒节流（与白名单分支同款）
- **派发频率口径**：心跳 400ms × 每监听器副本，实测前台 22.5 次/秒（9 监听器）——日志量级据此设定节流参数
- **App 进程配置读取**：`SystemHookUtils.configSnapshot`（LocationHooker.readConfig 同步写入）供静态路径取数

## 仍开放的问题

- ~~**locaccel native 加载失败**（`libshadowhook.so not found` in LSPosed classloader namespace）~~——2026-11-21 已随系统级步频引擎整体移除而关闭：`SystemAccelHooker` / `SystemAccelNative` / `ShadowHookStubs` / `native/locaccel` 及打包的 `liblocation_accel.so` 已删除，步频模拟只保留进程内 `SensorStepHooker` 单通道，主定位链路不受影响
- 路径 C（system 拉活）的三层证据（tick probe → system start FGS ok → FGS promoted）真机验证进行中
- ColorOS 对**持有 FGS 的进程**是否仍会回收（我们的前提"OS 尊重 FGS"）——待字段复测确认

## 复现/验证命令备查

```bat
:: 保活链路证据
adb shell "su -c 'grep KeepAlive /data/adb/lspd/log/verbose_<最新>.log'"

:: 投递节奏帧级分析（jumps/stalls/rate）
adb shell "su -c 'tail -c 4000000 /data/adb/lspd/log/verbose_<最新>.log'" > vt.log

:: HookStatus（无需 logcat）
adb shell "su -c 'cat /data/system/locationspoofer_status.json'"

:: 冻结状态（cgroup v2）
adb shell "su -c 'cat /proc/<pid>/cgroup'"
adb shell "su -c 'cat /sys/fs/cgroup<0::路径>/cgroup.freeze'"
```
