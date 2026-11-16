# locaccel — 系统级步频兜底引擎（v3 liblocation_accel.so 重建版）

> 2026-11-16 从 v3.0.19 的 Ghidra 反编译 + 真机（ColorOS 16 / API 36）反汇编重建。
> 替代 4.0.0 重写时丢失的 native 层：**运动应用不进 LSPosed 作用域也有步频**。

## 架构

```
Kotlin 桥（system_server 进程）
  SystemAccelHooker.onSystemServerReady()
    ├─ System.loadLibrary("location_accel")
    ├─ accel_install("/system/lib64/libsensorservice.so")
    │     └─ ShadowHook 替换 SensorEventConnection::sendEvents 入口
    ├─ prepareStepCatalog()：反射 Sensor.mHandle → {handle,type=18} → configureStepSensors
    ├─ startHeartbeat()：15Hz accel+gravity 监听，保证 SensorService 持续冲刷批次
    └─ applyConfig()：uids / cadence / gate → configureSensors
  LocationHooker ConfigWorker（1s）→ onMotionTick(speed) → 门控喂入

native 引擎（liblocation_accel.so）
  sendEvents_hook(conn)
    1. probe_uid_offset(conn)  — 首批连接里找值==1000 的偏移（system_server 自身连接）
    2. 目标 uid：互斥锁下过滤待发缓冲里的真实步事件（type 18/19）
    3. 调原函数（写剩余真实事件、计数清零）
    4. 经 write PLT 桩直写伪造的 STEP_COUNTER 事件（累计步数）
```

## 与 v3 的差异

| 项 | v3 | 重建版 |
|---|---|---|
| hook 方式 | sendEvents replace trampoline + 3 处 inline 拦截（buffer/release/status，租约回写） | **仅 sendEvents 全量替换**：替换函数内直接完成过滤+转发，无 inline 拦截 |
| 钩点定位 | 云端下发 per-ROM 描述符（LCA1 容器）+ 本地 ELF 语义分析兜底 | **纯本地**：symtab 直查 → prologue+形状匹配（paciasp+sub sp 0x140+mutex@0xe8+0x68 步长+write 桩调用），桩地址由 JUMP_SLOT 重定位→GOT→adrp/ldr 扫描得出 |
| uid 偏移 | 云端模板（构造器分析） | **运行时探测**：心跳注册使 system_server 自建 uid=1000 连接，冲刷里扫描连接结构（0x38..0x180）找值==1000 的偏移，并以 App 连接同偏移值落在合法 uid 区间做交叉验证；96 次未命中回落 **0x38**（真机构造器实测 `str w21,[x20,#0x38]`）并记 `uid-probe-fallback` |
| 加速度伪造 | configureSensors 192-float 步态波形 + 重力系投影 | **rewrite_accel_events 已实现（v1）**：对 target uid 的加速度流（type 1/10/35）做重力基线 + 按步频正弦的三轴步态合成（相位差 2π/3 保证幅值每步一峰）——这是**不注册计步传感器的 App**（硬加固 SDK 自计步，FIELD-REPORT 问题二）唯一的系统级通道；192-float 波形参数通道保留待升级 |
| 云端 | installCloud / ECDSA 签名策略 / 云端步频 VM | **全部剥离**，步频本地计算（与 SensorStepHooker.calculateAutoCadence 同源） |

## 真机分析结论（ColorOS 16 / API 36，libsensorservice.so 503264 B）

- `SensorService::SensorEventConnection::sendEvents`：**file offset 0x2cf50**（无符号，
  paciasp 起点，区段 0x2cf50..0x2da38，2792 B）
- 连接结构偏移：`+0x28` service、`+0x30` sp\<BitTube\> channel、`+0xe8` pthread_mutex、
  `+0x118/+0x120/+0x128` 过滤记录、**`+0x140` 待发缓冲、`+0x148` 待发计数**（写完 `str wzr` 清零）
- 事件写入：`SensorEventQueue::write(conn+0x30, &buf[i*0x68], n)`——该符号是**导入**
  （framework 提供），本库经 PLT 调用；`sendEventsToAllClients` 型调度器 @0x2aee8
- 本版 ROM 的 `sendRuntimeSensorEvent` 是 OEM 定制（激活+notify，不走 sendEvents），
  不能当锚点；`SensorService::isUidActive` @0x2ed40 是导出符号
- typeinfo 名（`N7android13SensorService21SensorEventConnectionE`）被 ROM 剥除 →
  vtable/构造器路线不可用 → uid 偏移改运行时探测
- 前面 0x2ced0 有个 116 B 小包装器同样满足形状特征 → 定位取**主体最大**候选消歧

**反汇编经验教训**（离线校准踩过的坑，后续适配新 ROM 勿再犯）：

- **64 位 LDR/STR 的 imm12 按 8 缩放**：字段值 = 字节偏移/8。用 clang 汇编
  `ldr x17,[x16,#0xdd0]` 实测编码 0xF946EA11，字段在 bits[21:10] 存 0x1BA（=0xDD0/8）。
  ADD 立即数不缩放（bits[21:10] 直接存字节数）。
- **adrp 高字节有四种**：0x90/0xB0/0xD0/0xF0（immlo 在 bits[30:29]），只认 0x90 会漏一半。
- prologue 只匹配 paciasp 4 字节；`sub sp` 立即数随构建变（本机是 #0x100 不是 #0x140）。
- RELA 布局：r_sym 在 r_info 高 32 位（字节 12）、r_type 在低 32 位（字节 8）；
  本库 write 用 **R_AARCH64_GLOB_DAT(1026)** 而非 JUMP_SLOT(102)，两种都要接受。

## 验证

- 构建：`native/locaccel/build.cmd`（NDK r27c，aarch64-linux-android26）
  产物 → `app/src/main/jniLibs/arm64-v8a/liblocation_accel.so` + `libshadowhook.so`
- 真机：安装 APK → 开启模拟 → `adb logcat | findstr SysAccel` 应看到
  `install status=installed`、`uid-probe-ok`（或 fallback）、`config: enable=... cadence=...`
- 未勾运动应用的验证：LSPosed 作用域不勾该应用 → 运动应用内步数仍应推进
- 失败排查：`compatibilityStatus()` 返回状态串
  （locate-failed: send-shape-miss / write-got: write-reloc-missing /
  loaded-entry-mismatch / shadowhook-init-failed / send-hook-install-failed /
  uid-probe-fallback）

## 已知边界

- arm64-only（libshadowhook.so 为 arm64；v3 时代 shadowhook 在 x86_64 模拟器装不上）
- HAL / 硬件侧仍是真实数据（`dumpsys sensorservice` 可见真值）——与 v3 边界一致（report 02 F11）
- uid 探测依赖心跳先行：若 system_server 连接在 96 次冲刷内未出现，回落 0x38（构造器实测）
- 静止（speed ≤ 0.05 m/s）不伪造，与进程级 SensorStepHooker 的门控一致
- 设备无物理 STEP_COUNTER 时系统级伪造不可用（App 本就无法注册步监听），进程级 Hook 照常
