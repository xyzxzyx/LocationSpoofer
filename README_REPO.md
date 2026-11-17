# LocationSpoofer

Xposed/LSPosed 模块：Root 模式下在 `system_server` 内拦截系统定位服务，对白名单应用派发伪造的 GNSS 定位、卫星星座与 NMEA 报文；免 Root 模式走 MockLocation。4.0.1 起，定位模拟链路完成了一轮真机驱动的加固（详见 [docs/FIELD-FIXES-2026-11-17.md](docs/FIELD-FIXES-2026-11-17.md)）。

> 仅用于测试与开发用途（应用兼容性测试、定位服务调试等）。请遵守当地法律法规，勿用于作弊等场景。

## 功能总览

### 定位模拟（Root 模式核心链路）

- **系统级三层投递**：`LocationManagerService` 注册捕获 + `LocationProviderManager.acceptLocationChange/deliverOnLocationChanged` 改写 + 400ms（2.5Hz）心跳主动推送，覆盖 getLastLocation / 注册监听 / 单次定位 / PendingIntent 四类入口
- **GNSS 卫星星座**：GPS/北斗/GLONASS/Galileo 四星座轮转模板（`GnssConstellationTable`），GnssStatus / NMEA GGA-GSV 同口径；`GnssManagerService` 扇出点整批重写让未勾选应用与系统面板也拿到一致星历
- **NMEA 重写**（`NmeaRewrite`）：RMC/GGA/GLL/GSA/GSV 全句式改写，句序超出模拟星历整句丢弃，杜绝真实星历反推真实位置
- **路线模拟**（`RoutePath` + `RouteEngine`）：闭环判定阈值 30m、`SessionStartAnchor` 修起点偏差、确定性抖动（`LocationJitter`，跨进程/通道同帧同偏移）
- **Wi-Fi / 基站 / 蓝牙 / 连接性** 全套系统服务 hook，按 `mock_wifi/mock_cell/mock_bluetooth` 门控，空环境数据自动透传真实环境（防"无法连接网络"误判）
- **步频模拟**：进程内 `SensorStepHooker` + 系统级 `SystemAccelHooker`（native `liblocation_accel.so`，重建自 3.0.19）双通道
- **厂商适配**（`VendorRegistry`）：AOSP 兜底 + HyperOS/ColorOS/OneUI/OriginOS/MagicOS/Flyme 家族适配器，ColorOS 16 有版本级适配器

### 后台保活（2026-11-17 新增，见下文"为什么需要它"）

三路径互补，针对 ColorOS/MIUI 等对后台进程的 Cached 秒杀：

| 路径 | 触发场景 | 机制 |
|---|---|---|
| A 预防 | 进程活着，目标业务自己起服务 | hook 候选服务（高德 APSService / RunLocationService / DaemonService 等）的 onCreate，叠加静默前台态 |
| B 空闲补拉 | 进程活着但无任何前台服务 | 进程内 `startForegroundService` 启动候选服务（15s 退避 + 3 败熔断） |
| C 杀后拉活 | 进程被系统杀掉 | `system_server`（uid 1000，BG-FGS 启动检查豁免）调 systemContext 拉活，注入的 hook 履行 startForeground 义务（10s 限频 + 双 strike 熔断） |

路径 C 同时修复了会话级单线程心跳被冻结目标拖垮的问题：心跳投递已线程池化（单 tick 150ms 上限 + 2 秒帧龄丢弃），单个冻结/死亡目标不再拖垮其它目标的刷新。

### App UI

- 地图选点（高德/百度/腾讯/Google 引擎可切）、路线规划（真实路网 + 录制回放）、悬浮摇杆
- 环境采集（Wi-Fi/基站/蓝牙 50m 邻域数据，WiGLE/OpenCellID 在线补采）
- 自定义坐标算法（`app_coordinate_systems` 按 App 选 WGS-84/GCJ-02/BD-09）
- Hook 运行状态页（`/data/system/locationspoofer_status.json`，无需导出 logcat 即可诊断）
- 应用内更新（GitHub Releases）

## 构建要求

- JDK 21（`gradle-daemon-jvm.properties` 固定）
- Android SDK 37（build-tools 37.0.0）
- 本地签名配置：`keystore.properties` 指向 `local.keystore`（仓库不含；无签名配置时 release 只出 unsigned）

```bat
gradlew.bat :app:assembleDebug          # 调试包（x86_64 模拟器不可用，仅 arm64-v8a / armeabi-v7a）
gradlew.bat test lint :app:assembleRelease --continue   # 全量门禁
```

模块工程结构：

```
app/         壳 + JNI（native/locaccel → app/src/main/jniLibs）
app-ui/      Compose UI + MainViewModel 分片
core-data/   状态/配置/仓库层（SpoofingState、ConfigManager、MotionController）
core-geo/    纯几何/抖动/海拔（可 JVM 单测）
service/     前台保活服务、BootReceiver、悬浮摇杆
xposed/      模块主体（hooks/、vendor/、diagnostics/、utils/）
native/      locaccel C++（重建的系统级步频引擎）
```

## 为什么需要后台保活（字段排查实录摘要）

ColorOS 16 真机（PLR110）实测：目标应用切后台 ~1 秒即被按 `Cached(nirvana)[(cch-empty)]` 回收——定位监听器 binder 全灭，system_server 心跳失去投递对象（54.7 秒空窗），用户切回前台看到"定位刷新迟缓/重新加载"。`dumpsys deviceidle whitelist` 与 appops 豁免对这条回收路径无效。

保活链路本身也经历了一轮"修复未生效"排查，沉淀出三条通用经验（详见 field-fixes 文档）：

1. **LSPosed 热重载不换 system_server 里的旧 dex**——装机后必须重启框架才生效（`load_kind: hot-reload` 即旧代码）
2. **FGS 类型校验跟随目标 targetSdk 而非系统 API level**——targetSdk ≤ 33 的应用无 manifest 类型调 startForeground 合法（API 34 的 `MissingForegroundServiceTypeException` 只对 targetSdk ≥ 34 生效）
3. **保活链路每个静默出口都要有日志**——三个断点（热重载残留、类型门误杀、`getDeclaredMethod` 反射抛 IllegalAccessException 被吞）都是靠探针逐环定位的

## 排查工具

- `xposed/src/main/.../diagnostics/HookStatus.kt`：每个系统进程把 hook 命中情况落盘 JSON
- 探针日志（`[KeepAlive]`、`[DispatchProbe]`、`[SysAccel]`）默认开启，量已节流（5s/60s 去重）；生产发布前可按 field-fixes 文档移除 INSTR-TEMP 段

## 相关文档

- [docs/FIELD-FIXES-2026-11-17.md](docs/FIELD-FIXES-2026-11-17.md) —— 本轮真机排查的完整根因链与修复清单
- [ADAPTATION_PROGRESS.md](ADAPTATION_PROGRESS.md) —— 各 ROM 家族真机验证状态（只登记实测结果）
- [native/locaccel/README.md](native/locaccel/README.md) —— 系统级步频引擎的钩点定位与 uid 探测设计
- [xposed/src/main/.../vendor/README.md](xposed/src/main/java/com/vincenthzr/locationspoofer/xposed/hooks/vendor/README.md) —— 新 ROM 适配流程
