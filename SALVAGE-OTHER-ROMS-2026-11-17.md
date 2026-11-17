# 其他系统适配 · 失效版本抢救报告（2026-11-17）

> 任务：除小米（HyperOS/MIUI）与 OPPO（ColorOS/OxygenOS）之外的其他系统适配 Hook 抢救——
> 覆盖 **三星 One UI、vivo OriginOS/Funtouch、华为/荣耀 EMUI/MagicOS、魅族 Flyme** 四个家族。
> 方法与 `SALVAGE-XIAOMI-2026-11-17.md` 相同：翻失效版本（v3 补丁链 / 归档 smali / 竞品语料 /
> fork 源码）提取可移植的适配知识，能安全落地的移植进 4.0.1 主线，拿不准的列为决策项。
> 本轮所有改动未 commit；动手前工作区已备份（`_backup/wip-tracked-20261117.patch` +
> `_backup/untracked-20261117/`）。

---

## 1. 抢救来源清单（本轮实际翻过的语料与关键词）

| 来源 | 关键词扫描 | 本轮结论 |
|---|---|---|
| `re-work/forks/{SaltedfishMo,laojichao,finalpi,DaYongLiuLiu,ZSflee}`、`re-work/compare/{w147,tao,boonlove,suyz2613,lili679280}`（v3 同源分支） | samsung/oneui/vivo/bbk/huawei/emui/magic/flyme/meizu 全量 | 同源 fork 的 vendor 目录就是本项目自己的骨架（OneUiVendor 空、OriginOS/EMUI/Flyme 连 profile 都没有，报告 `01-hook-core.md:950` 已证）；`DaYongLiuLiu`/`boonlove` 的命中是 SystemUI/蓝牙守卫与 GCJ 坐标"magic"变量名，**误报** |
| `re-work/decomp{,2}`（v3.0.19 反编译）+ `_archive/smali_dumps` | 同上 | v3.0.19 的 OEM 检测属性表（ej2.java：`ro.build.version.oneui`/`sem`、`ro.vivo.os.version`、`ro.build.version.emui`/`magic`、`ro.flyme.published`）**已在主线 RomRules 全部对齐**（含主线补的 `ro.vivo.os.build.display.id`）；v3.0.19 对这四个家族**无任何 hook 级特化**（`installExtraHooks` 全空） |
| `re-work/compare/portal_lecheeel`（Portal） | vendor 类名 + 进程分类 | `HookScopeResolver`：vendor 定位进程**只有** `com.xiaomi.location.fused` 与 `com.oplus.location`（小米/OPPO 专属），vivo/华为/三星/魅族没有对应知识；`rom/RomUtils.kt` 只有 MIUI/EMUI 的 getprop 探测（App 侧 UI 用）；`hooks/fused/AndroidFusedLocationProviderHook.kt` 是 **AOSP 层通用知识**（见 §3.4） |
| `re-work/compare/xposedfake`（751★） | MANUFACTURER 分支 | 只有 `isXiaomiFamilyDevice` 一处厂商分支（小米 salvage 已覆盖）；无其他 ROM 知识 |
| `re-work/compare/anydoor{,-kinematics}`（MIT，华为 EMUI 9 真机实测通过） | HwLocation|**`SystemHooks.java:63-72`：华为把 `getLastLocation` 覆盖进 `HwLocationManagerService`，anydoor 用"基类+子类双目标"hook——**本轮唯一抢救出的厂商级 hook 知识**，见 §2.1 |
| `re-work/compare/fakeloc`（MIT） | provider 名称 | `LocationHooks.kt:207-239` 的 provider 保留名单（`lbs`=MTK、`hiflp`=高通/华为）——**跨厂商通用知识**，见 §2.2 |
| `re-work/compare/fakepsnext`（Apache-2.0） | OEM 设置页 | `KeepAliveHelper.kt:86-116` 各厂商自启动/电池设置页 ComponentName 表——**App 侧适配**，本轮未移植，见 §5.1 |
| `re-work/compare/{qcxg,gpslocator,globaltraveling,locjoystick,wjl}`、`re-work/reports` | 同上 | qcxg 的 `com.android.location.fused`/`com.android.ons` 命中是豁免名单（主线 BASE_EXEMPT_PACKAGES 已继承）；其余为误报（SSID 品牌词、UI 文案、MacVendor OUI 表） |
| `lsposed_analysis/` | 设备证据 | 只有小米真机（Redmi K40 Gaming）；四个目标家族**无真机日志**，本轮移植全部标注"待真机验证" |

> 排除项：`REPLACEMENT.md` §4 记载 v4.0.0-preview.2 砍掉了多厂商特化（vendor profiles 只剩
> 三个），`compare/lili679280` 里没有这四个家族的新增知识——同源 v4 preview 不是抢救来源。

## 2. 抢救出的可用知识

### 2.1 华为 EMUI/MagicOS：`getLastLocation` 覆盖进自有子类（已移植）

- 类名：`com.android.server.location.HwLocationManagerService`（新包）/ `com.android.server.HwLocationManagerService`（旧包），system_server 内，`LocationManagerService` 的华为子类。
- 证据：anydoor `SystemHooks.java` 先 hook AOSP 基类（两个包名候选），再把两个 Hw 类名 `findClassIfExists` **追加为额外 hook 目标**，对每个目标 `hookAll(c, "getLastLocation", ...)` 并打印命中数；项目 README 明确写"已在华为 EMUI 9 / Android 9 真机实测通过"。hookAll 只命中**声明方法**，能命中即说明 Hw 子类确实 override 了 `getLastLocation`——只 hook AOSP 基类会漏掉子类 override 的调用。
- 危害：EMUI/MagicOS 上目标应用走 `getLastLocation` 同步查询时，若只挂基类，子类 override 直接返回真实位置，伪造静默失效。
- 移植方式（本轮）：新增组件 `HW_LOCATION_MANAGER_OVERRIDE`（AospVendor 按约定返回空）+ `MagicOsVendor.classCandidates` 提供两个候选 + `SystemLocationServiceHooker.hookSystemLocationService` 内提取 `hookGetLastLocationOn(target)` 局部函数，对基类与 Hw 类各挂一次（`MAGICOS_EMUI` 家族门控，非华为机型 locate 不到即静默跳过，无日志噪音）。**不做** LOCATION_MANAGER_SERVICE 候选替换——语料没有 Hw 类声明 register\* 方法族的证据，替换候选会让注册捕获链整体押注在未证实的类上，风险不对称。

### 2.2 provider 保留名单：`hiflp`/`lbs`/`gnss`/`nlp`/`indoor`（已移植，跨厂商）

- 来源：fakeloc `LocationHooks.kt:207-239`（STANDARD_PROVIDERS，注释含完整来源表）。
- 语义：`getAllProviders`/`getProviders` 的清洗应该是**保留名单**（keep-list）而不是删除名单——mock 工具注册的 test provider 名字任意（"FakeLoc"、"test"…），只有"不在原生名单内"是可判据；而厂商自有 provider（`lbs`=MTK frameworks、`hiflp`=高通/华为 vendor frameworks、`gnss`/`nlp`=旧厂商树、`indoor`=室内定位扩展）必须放行，否则既破坏依赖它们的 App，又让 provider 列表与真机不符成为检测特征。
- 主线现状：`hookLocationProviders` 里后装的 `getAllProviders`/`getProviders` hook 在 active 时把返回**短路成 `["gps","network","passive"]`**——`fused` 与全部厂商 provider 消失（与 AUDIT-LOCATION-SIM-2026-11-15 P1-3"前一个清洗逻辑成死代码"同源），在华为/骁龙机（`hiflp`）与 MTK 机（`lbs`）上必然露馅。
- 移植方式（本轮）：新增 `STOCK_PROVIDER_NAMES` 白名单常量，两个 hook 改为 `proceed()` 后按白名单过滤（不再短路）：`getAllProviders` 过滤 + 保证 gps 在列；`getProviders(String, boolean)` 重载叠加第一个参数的名字过滤，语义不回退。模块本身不自注册 test provider（全库无 `addTestProvider`），白名单不会误伤自身。

### 2.3 各厂商 App 侧"自启动/电池"设置页（未移植，存档）

fakepsnext `KeepAliveHelper.kt:86-116`（`Build.MANUFACTURER` 分支）：

| 厂商 | ComponentName |
|---|---|
| 华为/荣耀 | `com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity`、`.optimize.process.ProtectActivity`、`.appcontrol.activity.StartupAppControlActivity` |
| vivo/iQOO | `com.iqoo.secure/.ui.phoneoptimize.AddWhiteListActivity`、`.MainGuideActivity`；`com.vivo.permissionmanager/.activity.PurviewTabActivity` |
| 魅族 | `com.meizu.safe/.security.SHOW_APPSEC` |
| 三星 | `com.samsung.android.lool/.sm.ui.battery.BatteryActivity` |

主线已有 `app-ui/.../utils/BackgroundPower.kt`（vivo"后台高耗电"，OriginOS 6 实测，条目与 fakepsnext 不同且互补）。**本轮不移植**：属 App 侧 UX 而非 Hook，且 `MainViewModelSettings.kt` 正被并发会话编辑，等 Root 侧真机复验后再决定是否做成按家族的设置引导。

### 2.4 AOSP fused provider 层（未移植，决策项存档）

Portal `hooks/fused/AndroidFusedLocationProviderHook.kt`（全 AOSP 类名，跨厂商通用）：

- `com.android.location.fused.FusedLocationProvider.chooseBestLocation(Location, Location)`：fused 选择结果的改写点；
- `com.android.location.fused.FusedLocationProvider$ChildLocationListener`：子 provider 投递监听。
- Portal 用独立进程分类 `FUSED_PROCESS`（`com.android.location.fused` 包名进程）装这两个 hook；v3.0.19 的 scope.list（`01-hook-core.md:567-570`）与 qcxg 的 scope.list 同样包含 `com.android.location.fused`；anydoor 把该包放进 ALWAYS_EXEMPT。
- 主线现状：scope.list 只有 `system`/`com.android.phone`/`com.android.bluetooth`，`com.android.location.fused` 进程内既不 hook 也无豁免语义差异（BASE_EXEMPT_PACKAGES 已含该包）。**移植需要扩 LSPosed 作用域**，与小米融合引擎决策（`SALVAGE-XIAOMI-2026-11-17.md` §6.1）同类，本轮列为决策项不实施。

## 3. 各家族负结论（同样重要，防止后续重复挖掘）

- **One UI（三星）**：全语料（15 个竞品 + fork + v3 反编译 + 归档 smali）**没有任何**三星专属定位 hook 知识。Portal/xposedfake 的厂商级实现只有 miui/ + oplus/；三星独有知识仅 fakepsnext 的电池设置页（§2.3）。OneUiVendor 维持纯 AOSP 基线，KDoc 的"拿到三星 framework 反编译后再补候选"仍然是唯一正道。
- **OriginOS/Funtouch（vivo）**：Root 层无任何专属类名/进程知识（Portal 的 VENDOR_LOCATION_PROCESS 无 vivo 条目）。vivo 适配知识在主线本来就在 App 侧（BackgroundPower，OriginOS 6 实测）。v3 报告确认 OriginOS 连 profile 都没有。
- **Flyme（魅族）**：全语料零命中（唯一知识是 v3 检测属性 `ro.flyme.published`，主线已对齐）。维持纯 AOSP 基线。
- **MagicOS/EMUI（华为/荣耀）**：唯一有实质产出（§2.1）。注意 anydoor 的真机证据是 **EMUI 9 / Android 9（API 28 时代）**，MagicOS 4/5+（API 31+）上 Hw 类是否仍存在、是否仍 override 同签名方法**待真机复验**；主线 hook 设计为"类不存在即静默跳过 + hook 失败只记日志"，无回归风险。

## 4. 本轮已移植进主线（全部未 commit）

| 改动 | 文件 | 说明 |
|---|---|---|
| 新组件 | `xposed/.../vendor/SystemComponent.kt` | `HW_LOCATION_MANAGER_OVERRIDE(SYSTEM_SERVER)`，KDoc 注明 EMUI/MagicOS 独有覆盖点与抢救出处 |
| AOSP 基线 | `xposed/.../vendor/profiles/AospVendor.kt` | 该组件返回空（OEM 独有类名放 OEM 适配器的既有约定） |
| 候选类名 | `xposed/.../vendor/profiles/MagicOsVendor.kt` | override `classCandidates`：新/旧两个 Hw 包名；KDoc 更新抢救出处，明确"常规组件维持 AOSP 基线"的证据边界 |
| Hook 实现 | `xposed/.../hooks/SystemLocationServiceHooker.kt` | `hookGetLastLocationOn(target)` 局部函数化（逻辑零改动）；`MAGICOS_EMUI` 门控下 locate `HW_LOCATION_MANAGER_OVERRIDE`，命中且非基类时追加投放点 |
| Provider 白名单 | `xposed/.../hooks/LocationProviderHooker.kt` | `STOCK_PROVIDER_NAMES` 常量（含来源表）；`getAllProviders`/`getProviders` 由短路改为白名单过滤；`getProviders(String,…)` 重载叠加名字过滤 |
| 状态页 | `app-ui/.../HookStatusScreen.kt` + 两份 strings.xml | `hook_component_hw_location_manager_override` 显示名（zh/en） |
| 测试 | `xposed/src/test/.../VendorRegistryTest.kt` | OEM 独有组件例外集加 HW 组件 + 断言 MagicOs 候选内容 + 新增 `magic os provides only the hw override candidates` 用例（其余组件必须保持 AOSP 基线空覆盖） |
| 进度表 | `ADAPTATION_PROGRESS.md` | One UI / vivo / MagicOS·Flyme 三行补抢救出处与待验证标注（按登记规范不打 ✅） |

设计约束（沿用既有原则）：伪造失败一律 proceed 回原值/抑制，绝不回退真实；类不存在即静默跳过；
非对应家族不发起查找；`active=false` 时 provider 列表完全透传。

## 5. 决策项（不在本轮实施）

1. **AOSP fused 进程是否进 LSPosed 作用域**（§2.4）：候选类名已抢救齐；能根治 fused 层 `chooseBestLocation` 的漏网，代价是作用域扩张 + 新进程分支。建议与小米融合引擎决策一起定（同属"豁免 vs 进进程"）。
2. **App 侧厂商设置页引导**（§2.3）：Root 模式真机复验时一并确认 vivo Root 行为后再做统一设计。
3. **EMUI/MagicOS 12+ 的 `HwLocationManagerService` 复验**：真机拿到后看 Hook 运行状态页该组件是否命中；若 MagicOS 已裁掉该类，则该适配自动退化为空操作，无需回滚。
4. **LocationProviderManager / GNSS 派发在 EMUI 的类名**：语料无证据（anydoor 只用到基类 + LPM AOSP 名），EMUI 12+ 是否重命名待真机 dump。

## 6. 验证状态

- `gradlew :xposed:testDebugUnitTest :app:assembleDebug`：见构建日志（本轮运行时另一会话同工作区改动仍在进行，若遇中间态编译错误需停后重跑——与 `SALVAGE-XIAOMI-2026-11-17.md` §5 同样的并发约束）。
- 真机（未验证，按 ADAPTATION_PROGRESS 登记规范不打 ✅）：
  1. 华为/荣耀设备装新包 → Hook 运行状态页看"华为定位覆盖（EMUI/MagicOS）"组件：类存在应显示 `HwLocationManagerService.getLastLocation hooked`；类不存在则该组件不出现（预期形态，非故障）。开模拟后用"最近位置"类应用验证同步查询不再回真实坐标。
  2. 任意机型开模拟 → 目标应用里 `LocationManager.getProviders(true)` 应含 `fused`；骁龙/华为机型应保留 `hiflp`，MTK 机型保留 `lbs`；注册任意名字的 test provider 应被隐藏。
  3. 回归：小米真机现有 hook 挂载行（SysLoc/SysWifi/SysCell/MiuiBlur）不受影响——本轮改动的 `hookGetLastLocationOn` 提取对小米路径逻辑零改动。

## 7. 并发会话记录（防混淆）

本轮执行期间（另一会话在 ColorOS 目标进程保活 / 卫星数口径上继续工作，文件交集
`SystemLocationServiceHooker.kt`、`LocationProviderHooker.kt`、`AospVendor.kt`、`SystemComponent.kt`、
`HookStatusScreen.kt`、strings.xml、`VendorRegistryTest.kt`）。本轮全部为定点插入（新枚举项、
新 when 分支、局部函数提取、白名单常量），未改写其行；`LocationProviderHooker` 的白名单改动
在其 `:453/:461` 两处 hook 内，与其保活/卫星改动无语义交集。提交时注意区分两组改动的 commit 边界。
