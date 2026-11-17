# 小米系统适配 · 失效版本抢救报告（2026-11-17）

> 任务：围绕小米系统适配问题，继续从失效版本（v3 补丁链 / 归档 APK / 竞品语料 / fork 源码）
> 中抢救可用的适配知识并移植进 4.0.1 主线。
> 设备证据：`lsposed_analysis/`（Redmi K40 Gaming，M2012K10C / ares，**HyperOS 4.0.5.0.XAACNXM，
> Android 17 / API 37**，MTK MT6893）；上一轮小米排查见 `FIXES-LOCATION-SIM-2026-11-16.md`。

---

## 1. 抢救来源清单（本轮实际翻过的"失效版本"）

| 来源 | 内容 | 本轮结论 |
|---|---|---|
| `re-work/forks/{SaltedfishMo,laojichao,finalpi}`（v3.0.0-beta-1 源码） | 上一轮已抢救：HyperOsVendor 豁免名单、classCandidates 空（AOSP 基线命中）、`le_scan.ScanBinder` Android 17 BLE 适配 | 已全部在主线；无新增遗漏 |
| `re-work/compare/w147`（v3.0.0）、`compare/tao`（v3.0.1） | 与 SaltedfishMo 同源，HyperOsVendor 内容一致 | 无新增 |
| `re-work/decomp{,2}`（v3.0.19 反编译） | vendor/ 目录与 v3.0.0 相同；`installExtraHooks` 全为空实现（`01-hook-core.md:701-702`） | 无新增 |
| `re-work/compare/REPLACEMENT.md`（15 仓库调研） | 指出 Portal 有 MIUI 专属 hook | **本轮深挖对象** |
| `re-work/compare/portal_lecheeel`（Lecheeel/Portal） | `miui/MiuiBlurLocationProviderHook`（真实代码）、`MiuiTelephonyManagerHook`（注释代码）、`scope/HookScopeResolver` 把 `com.xiaomi.location.fused`/`com.oplus.location` 归为 VENDOR_LOCATION_PROCESS 并进该进程装 NLP hook | **三份关键知识**，见 §2 |
| `re-work/compare/xposedfake`（noobexon1/XposedFakeLocation，751★） | `hookMiuiLocationServices`：同样的 `MiuiBlurLocationManagerImpl` 类名 + `getBlurryLocation/getBlurryCellLocation/getBlurryCellInfos/handleGpsLocationChangedLocked` 四个方法名；`replaceLocationLikeResult` 的三种容器形态处理 | **与 Portal 互相印证**，见 §2 |
| `re-work/compare/{anydoor,fakeloc,globaltraveling,gpslocator,qcxg,boonlove,suyz2613,locjoystick}` | 仅零散提及（fakeloc 只讲"OEM 会改 framework 内部类名"的方法论；globaltraveling 只是 SSID 品牌词表） | 无可移植项 |
| `_archive/apk_history`（v34–v43）、`_archive/smali_dumps` | vendor 相关 smali 与 v3.0.19 反编译一致 | 无新增 |

> 排除项：`boonlove/suyz2613` 的 MIUI 提及只是 AppOps 注释与 MacVendor OUI 表；`fakepsnext` 的
> MIUI 提及是"system_server 里 getAnyContext 在部分 ROM（MIUI 等）拿不到，需要 PMS 兜底"——
> 主线 `SystemClassLocator` 的六层兜底已覆盖该场景。

## 2. 抢救出的三条关键知识

### 2.1 MIUI 模糊定位服务是真实位置泄漏路径（两个独立实现交叉印证）

- 类名：`com.android.server.location.MiuiBlurLocationManagerImpl`（新）/ `MiuiBlurLocationManager`（旧），
  system_server 内，小米独有。
- 方法：`getBlurryLocation`（返回真实位置按隐私降精度的 Location/容器）、`getBlurryCellLocation`、
  `getBlurryCellInfos`（真实基站降精度）。
- 危害：这条路径**绕开 LocationProviderManager 的常规改写点**（onReportLocation / acceptLocationChange
  拦不到），模拟开启时特定 App 拿到的"模糊位置"仍是真实坐标派生，与伪造 GNSS 自相矛盾——
  正是反作弊类交叉校验爱抓的特征。xposedfake（751★）与 Portal 两个互不相干的项目用同一套
  类名+方法名，可信度高。

### 2.2 小米网络定位提供方是独立 APK 进程，Portal 的解法是"进去 hook"而不是"豁免"

- `com.xiaomi.location.fused`（小米自研 NLP，对应 AOSP `com.android.location.fused`）在
  **自己进程**里内嵌高德/百度/腾讯 NLP SDK（Portal `ThirdPartyLocationHook` hook 的
  `com.amap.android.location.NetworkLocationManager` / `com.baidu.location.LocationClient` /
  `com.tencent.geolocation.nlp.TencentNLPManager` 正是为这个进程准备的）。
- Portal `BinderUtils.isSystemPackages` 把 `com.xiaomi.location.fused` / `com.xiaomi.metoknlp`
  **排除在"系统应用"之外**（= 对它们照常喂假数据），且 `HookScopeResolver` 把该进程标为
  VENDOR_LOCATION_PROCESS、`FakeLocation.kt:93` 在其中装 NLP hook。
- 对比主线现状：HyperOsVendor 只是把这两个包**豁免**（不喂假数据）。豁免的副作用即
  `FIXES-LOCATION-SIM-2026-11-16.md`"已知残留"里的 **MIUI 融合引擎交叉校验**——融合服务自己
  看到真实网络定位，拿它和注入的 GNSS 互校，表现为漂移/抖动/精度红绿交替。
- **移植成本**：需要扩 LSPosed 作用域（scope.list 加 `com.xiaomi.location.fused`）+
  `SystemProcess` 加厂商定位进程 + `LocationHooker.handleSystemProcess` 分支 + NLP SDK hooker。
  这是策略变更（HANDOFF §5.6.5 已把 GMS/融合豁免策略列为待决项），**本轮不实施**，作为决策项提交。

### 2.3 MIUI 电话私有实现类（仅存档）

`MiuiTelephonyManagerHook`（Portal，全部被注释）：`com.miui.internal.telephony.BaseTelephonyManagerAndroidImpl`
与 `miui.telephony.TelephonyManagerEx`，`getCellLocation` / `getNeighboringCellInfo[ForSlot|ForSubscription]`。
属于老 MIUI（Android 9-11 时代）的私有电话栈，HyperOS 4 真机日志里 `PhoneInterfaceManager.getAllCellInfo/getCellLocation`
已被 AOSP 基线命中（见 §3），**不需要移植**，仅记录类名备查。

## 3. 真机日志复核（Redmi K40 Gaming / HyperOS 4.0.5 / API 37）

逐条核对了 `lsposed_analysis/raw/log/verbose_2026-11-16T09_26_46.183727.log`：

- **常规组件全部命中**：LocationManagerService / LocationProviderManager 三层 Registration/Transport、
  AppOpsService（`appop` 包名，`com.android.server.AppOpsService` 旧名不存在）、TelephonyRegistry、
  GnssLocationProvider / GnssManagerService。
- **Wi-Fi / Connectivity 的 SysDump "not found" 是诊断噪音**：默认 ClassLoader 找不到是正常的
  （APEX jarjar），`publishBinderService` 捕获通道随后全部命中——
  `Captured wifi from publishBinderService: com.android.server.wifi.WifiServiceImpl`、
  `Captured connectivity ... android.net.connectivity.com.android.server.ConnectivityService`、
  getScanResults / getConnectionInfo / getSingleScanResults / getNetworkCapabilities 等 hooked 全部打点。
  **结论：小米上 Wi-Fi/网络系统级 hook 无缺口**（与 fork 声称"HyperOS 4 沿用 AOSP 类名"在
  jarjar 层面也不矛盾）。
- **`MiuiBlurLocationManagerImpl` 在该设备日志中无直接证据**（当时 `debug_dump_system_services`
  dump 清单里没有该类；模糊定位类日志只有窗口 Blur 噪音）。存在性待真机复验：装新包后开
  debug dump 或直接看 `[SysLoc] MiuiBlur` 日志。Hook 设计为类不存在即静默跳过，无风险。
- **附带发现：`com.android.bluetooth` 7 次 SIGABRT tombstone**（tombstone_15/16/17/18/19/21/23/24/25，
  `system/gd/hci/hci_metrics_logging.cc:495/506` 的 `le_[add|remove]_device_to_accept_list_view.IsValid()`
  断言）。崩溃栈在 native GD HCI 层（`HciLayer::impl::on_hci_event` → `log_hci_event`），Java 层
  BLE hook（`le_scan.ScanBinder`）不经过该路径，**初步判定与模块无关**（MTK firmware / AOSP
  metrics 日志的已知崩溃形态），但如果小米真机出现"蓝牙莫名重启"，这是现成解释。存档备查，
  本轮不处理。

## 4. 本轮已移植进主线（全部未 commit）

| 改动 | 文件 | 说明 |
|---|---|---|
| 新组件 | `xposed/.../vendor/SystemComponent.kt` | `MIUI_BLUR_LOCATION_MANAGER(SYSTEM_SERVER)`，KDoc 注明小米独有 |
| 候选类名 | `xposed/.../vendor/profiles/HyperOsVendor.kt` | override `classCandidates`：Impl 新名 + 旧名；KDoc 更新抢救出处与融合引擎决策项引用 |
| AOSP 基线 | `xposed/.../vendor/profiles/AospVendor.kt` | 该组件返回空（OEM 独有类名放 OEM 适配器的既有约定） |
| Hook 实现 | `xposed/.../hooks/MiuiBlurLocationHooker.kt`（新） | `getBlurryLocation` → 当前帧伪造坐标（WGS-84，与系统派发同口径；三种容器形态；失败抑制不回退真实）；`getBlurryCellLocation/Infos` → 仅 `mock_cell=true` 清空、false 透传（与 2026-11-16 网络门控语义对齐）；`handleGpsLocationChangedLocked` 有意不移植（xposedfake 的调用方识别对该方法恒 false，属死代码，阻断写入路径副作用未知） |
| 部署 | `xposed/.../LocationHooker.kt`（system_server 分支） | `VendorRegistry.active.family == HYPEROS_MIUI` 才部署；非小米机型不发起查找、无日志噪音 |
| 状态页 | `app-ui/.../HookStatusScreen.kt` + 两份 strings.xml | 组件显示名（zh/en）；顺带补上 S1 就缺的 `GNSS_STATUS_DISPATCH` 显示名 |
| 测试 | `xposed/src/test/.../VendorRegistryTest.kt` | `every component has an aosp baseline candidate` 加 OEM 独有组件例外 + 断言 HyperOs 候选存在 |

设计约束（沿用 FIXES 里的既有原则）：
- 伪造失败一律 null/空抑制，**绝不回退真实对象**；
- `mock_cell=false` = 全透传（2026-11-16 断网修复确立的门控语义）；
- active=false 时三个出口全部透传，MIUI 自身隐私降精度行为不受影响。

## 5. 验证状态

- `gradlew :xposed:compileDebugKotlin`：**未取得干净结论**——编译时另一会话正在同工作区
  连续写入（7:17–7:32 之间 SystemLocationServiceHooker / TargetProcessKeepAlive / WifiStateHooker /
  SystemWifiServiceHooker / MainViewModelSettings / AMap / Baidu / LocationGetter / LocationProvider
  均有其改动，`TargetProcessKeepAlive.kt` 为其新增文件），首次编译吃到中间态（1984 行语法错误，
  与其写入竞态）。待其写入停止后需重跑：`:xposed:testDebugUnitTest`（含 VendorRegistryTest）+
  `:app:assembleDebug`。
- 真机（未验证，按 ADAPTATION_PROGRESS 登记规范不打 ✅）：
  1. 小米设备装新包 → `adb logcat | findstr MiuiBlur`：类存在则应看到
     `MiuiBlur getBlurryLocation hooked (N params)`；类不存在则只有 `[Vendor] MIUI_BLUR_LOCATION_MANAGER
     not found`（预期形态，不是故障）。
  2. 开模拟后用开了"模糊定位"的系统应用对比位置；mock_cell=true 时检查模糊基站出口不再吐真实小区。
  3. 回归：HyperOS 4 上现有 hook 挂载行（SysLoc/SysWifi/SysCell）不受影响。

## 6. 决策项（不在本轮实施）

1. **融合引擎策略**：维持"豁免" vs Portal 路线"进 `com.xiaomi.location.fused` 进程 hook NLP 输出"。
   后者能根治"MIUI 融合引擎交叉校验"残留，代价是 LSPosed 作用域扩张 + 新进程分支 +
   NLP SDK hooker（候选类名已抢救齐：§2.2）。建议在小米真机复现"精度红绿交替"后再定。
2. **蓝牙 tombstone**：与模块初步无关（§3），若真机复现蓝牙重启再深挖。
3. `handleGpsLocationChangedLocked` 写入侧阻断：待确认 MIUI 内部行为后可补（§4 Hook 实现行有说明）。

## 7. 并发会话记录（防混淆）

本轮执行期间（07:17–07:32+）检测到另一会话在同一工作区做 **ColorOS 目标进程保活**
（`TargetProcessKeepAlive.kt` 新文件 + LocationHooker 三处接线：Application 侧 promote、
ConfigWorker/心跳侧二次触发、停止时 teardown，注释引 ColorOS `Cached(nirvana)` 秒杀复现）
与卫星数 `coerceIn(4,32)` 口径修复（LocationGetterHooker / AMapHooker）。两组改动文件交集仅
`LocationHooker.kt` / `SystemLocationServiceHooker.kt`，已确认共存（它为定点编辑，未覆盖本轮
MIUI deploy 块）。**提交时注意区分两组改动的 commit 边界。**
