# 适配进度

本文件记录本修改版在各机型上的**实机验证**情况，App"运行模式与适配 → 完整适配进度"显示的就是这份文件。
只登记在真机上实际测过的结果，没测过的一律写"未验证"，不要凭推测填写。

- Root 模式的模拟在系统服务层进行（Hook 系统进程，对全设备生效，可在软件里指定只模拟哪些应用）。
- 免 Root 模式走系统的模拟位置接口，结果单独记在"免 Root 模式"表里。
- Root 模式按 ROM 家族自动选择适配器：`AospVendor` 是 Pixel 实测的兜底基线；HyperOS / MIUI、ColorOS / OxygenOS、One UI、OriginOS / Funtouch OS、MagicOS / EMUI、Flyme 均有家族适配器，ColorOS 16（Android 16）另有版本级适配器。未实机验证的家族沿用 AOSP 系统服务候选。
- Root 模式实测时，App"运行模式与适配 → Hook 运行状态"页会列出每个组件是否找到类、方法是否挂上，可作为登记依据。
- "按系统"表格第一列的系统名会被 App 用来查找"本机状态"（关键字见 `core-geo` 的 `RomFamily.progressKeywords`），改名时注意保留。

**状态说明**：✅ 实测通过 · ⚠️ 部分可用（见备注） · ❌ 实测不可用 · ❔ 未验证

---

## 适配情况

### 按系统

| 系统 | 适配器 | 状态 | 已验证的系统版本 | 备注 |
|---|---|---|---|---|
| 原生 AOSP / Pixel | `AospVendor` | ⚠️ | Android 17 | Pixel 8 Pro 实测定位、路线和停止后回到真实位置；Wi-Fi / 基站 / 蓝牙 / 计步未单独验证，见下方"按组件" |
| 小米 HyperOS / MIUI | `HyperOsVendor` | ⚠️ | HyperOS 4.0.5（Android 17） | Redmi K40 Gaming 真机：系统级 hook 挂载全绿（定位三层投递 / Wi-Fi / Connectivity jarjar 类 / 基站 / AppOps，2026-11-16 LSPosed 日志核实）；GnssStatus args 修复后"精度红绿交替"待复验；MIUI 模糊定位出口（模糊位置 / 模糊基站）已补调用方门控并对齐主链路语义（2026-11-17，`MiuiBlurLocationHooker` 重写，mock_cell=false 时不再透传真实小区），真机复验待做：模糊定位授权 App 的位置应恢复真实、mock_cell=false 时模糊基站出口不吐真实小区；融合引擎豁免策略待决策（`SALVAGE-XIAOMI-2026-11-17.md` §6） |
| OPPO ColorOS / 一加 OxygenOS | `ColorOsVendor` / `ColorOs16Vendor` | ❔ | — | ColorOS 16 候选来自 v3 实机资料（BLE 扫描入口与 jarjar 后的 ConnectivityService 类名，见 `ColorOsVendor.kt`）；本版未做 Root 模式真机复验，厂商定位组件另行豁免。2026-11-17 补充：system_server 侧新增系统级 GNSS 星历 / NMEA 扇出改写（`GNSS_STATUS_DISPATCH` / `GNSS_NMEA_DISPATCH`），Oplus 卫星面板等 uid=1000 组件应拿到模拟星历，候选命中情况需真机确认（日志关键字 `hookGnssNmeaDispatch`） |
| 三星 One UI | `OneUiVendor` | ❔ | — | 本版自动命中家族适配器，系统服务候选沿用 AOSP 基线；失效版本抢救未发现 One UI 专属 Hook 知识（语料中厂商级实现只有小米/OPPO），未实机验证（`SALVAGE-OTHER-ROMS-2026-11-17.md`） |
| vivo OriginOS | `OriginOsVendor`（Root）；无（免 Root 模式） | ⚠️ | OriginOS 6（Android 16） | V2307A 未 Root 实测，需允许后台高耗电；Root 模式未验证，详见下方"免 Root 模式"；Root 层抢救未发现 OriginOS 专属类名覆盖，AOSP 基线不变（`SALVAGE-OTHER-ROMS-2026-11-17.md`） |
| 其他（MagicOS / EMUI、Flyme） | `MagicOsVendor` / `FlymeVendor` | ❔ | — | 本版自动命中家族适配器；新增华为 `HwLocationManagerService` getLastLocation 附加投放点（anydoor EMUI 9 真机证据，失效版本抢救移植，**待真机复验**）与 provider 白名单（EMUI/骁龙 `hiflp`、MTK `lbs` 不再被清除）；未实机验证（`SALVAGE-OTHER-ROMS-2026-11-17.md`） |

### 免 Root 模式（vivo V2307A，OriginOS 6，Android 16）

都在开着 Wi-Fi、已允许后台高耗电的情况下实测。

| 项目 | 状态 | 备注 |
|---|---|---|
| 定点模拟 | ✅ | 高德冷启动后约 72 秒没有跳回；单次测试 |
| 路线模拟 | ✅ | 高德沿路移动，约 50 秒没有跳回；单次测试 |
| 悬浮摇杆 | ⚠️ | 方向准确、松手就停；只移动了几十米，未确认高德跟随 |
| 未允许后台高耗电 | ❌ | 约 6 秒后进程被系统冻结、停止推送，高德随后回到真实位置 |
| 微信 | ❌ | 实测位置不变，原因未查明 |

### 按组件（Pixel 8 Pro，Android 17）

| 组件 | 所在进程 | 状态 | 备注 |
|---|---|---|---|
| 定点模拟（GPS / 网络 / 融合定位） | system_server | ✅ | 远距离切换后谷歌地图实时跟随；Google Play 服务不再豁免，否则会用真实 Wi-Fi / 基站算出真实位置 |
| 路线模拟 | system_server | ✅ | 心跳每秒向系统 GPS 注入一帧定位；模拟开始前就已打开的 App 也能跟随 |
| 停止后回到真实位置 | 本软件 | ✅ | 用百度网络定位拿到真实位置，在那里模拟 5 秒再停止，谷歌地图随即回到原位（需填百度 Key） |
| 覆盖安装热重载 | system_server / com.android.phone | ✅ | 覆盖安装后无需重启；卸载后重新安装需要重启一次 |
| Wi-Fi 扫描结果与已连接信息 | system_server | ❔ | |
| 基站信息 | com.android.phone | ❔ | |
| 蓝牙扫描 | com.android.bluetooth | ❔ | |
| 计步 / 传感器 | 目标应用进程 | ❔ | 需要在 LSPosed 作用域里额外勾选运动应用 |

### 实测设备

| 设备 | 系统版本 | 验证日期 | 备注 |
|---|---|---|---|
| Pixel 8 Pro (husky) | Android 17 | 2026-10 | LSPosed 2.2.1（API 102），arm64-v8a 调试版 |
| vivo V2307A | OriginOS 6（Android 16） | 2026-10 | 未 Root，免 Root 模式实测；Root 模式未验证 |
| Redmi K40 Gaming (ares) | HyperOS 4.0.5.0.XAACNXM（Android 17 / API 37） | 2026-11 | KernelSU + LSPosed；系统级 hook 挂载经日志核实（SALVAGE-XIAOMI-2026-11-17.md §3），功能级复验未完成 |

---

## 目标应用兼容性

| 应用 | 状态 | 备注 |
|---|---|---|
| 谷歌地图 | ✅ | 定点、远距离切换、路线、停止后回原位均正常 |

---

## 如何更新本文件

完成一次实机验证后，在对应表格里新增或修改一行，至少写清楚：

1. **设备与系统版本**：系统版本写真实的版本号，例如：
   ```bash
   adb shell getprop ro.build.version.release
   ```
2. **Root 方案与 LSPosed 版本**：记录实际版本以便复现。
3. **验证了哪些组件 / 应用**：没测的保持 ❔，不要因为"应该没问题"就标 ✅。
4. **验证日期**：精确到月即可。
5. **问题与现象**：标 ⚠️ 或 ❌ 时写明现象，最好附上关键日志。

新增了厂商或系统版本适配器（`vendor/profiles/` 下）时，同时在"适配情况 → 按系统"里补一行。
