@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks.vendor

/**
 * 全局方案会注入的系统进程。适配器只能改"在哪个类里 Hook"，改不了"在哪个进程里 Hook"——
 * 如果某个 ROM 把定位等服务挪到了这三个之外的进程，除了这里加一项，还要同步修改
 * `xposed/src/global/resources/META-INF/xposed/scope.list`（LSPosed 作用域）与
 * `LocationHooker.handleSystemProcessGlobal` 里的进程判断。
 *
 * scope.list 里 system_server（LSPosed 界面上的"系统框架"）要写成虚拟包名 `system`，写 `android` 不算推荐系统框架
 * （libxposed API 100+ 的约定，`android` 指的是 android 包的普通进程）。
 */
enum class SystemProcess {
    SYSTEM_SERVER,
    PHONE,
    BLUETOOTH,
}

/**
 * 需要跨机型/系统解析的系统内部组件枚举。
 *
 * 每一项代表一个"在不同 Android 版本 / OEM 定制 ROM 上，实现类的包名可能不一样"的系统服务
 * （或其关键内部类）。厂商适配器（[SystemHookVendor]）针对这些枚举项各自给出自己已知的候选
 * 类名，共享 Hook 代码则通过 [SystemClassLocator.locate]
 * 按"当前机型候选 → AOSP 基线候选"的顺序去解析，而不是把各家类名硬编码堆在同一个函数里。
 * 每个组件的查找结果和已挂载的方法会记录进 Hook 状态报告，App 的"运行模式与适配 → Hook 运行状态"页可以直接看到。
 *
 * 新增一个需要按机型区分类名的系统组件时：
 * 1. 在这里加一个枚举项，注明它所在的进程；
 * 2. 在 [com.vincenthzr.locationspoofer.xposed.hooks.vendor.profiles.AospVendor] 里补上它的 AOSP 基线候选；
 * 3. 共享 Hook 代码用 [SystemClassLocator.locate] 查找该组件的类；
 * 4. 各 OEM 适配器按需在自己的 `classCandidates` 里追加该项的定制候选；
 * 5. 在 App 的字符串资源里补上组件的显示名（`hook_component_<枚举名小写>`）。
 */
enum class SystemComponent(val process: SystemProcess) {
    /** LocationManagerService（定位服务总入口） */
    LOCATION_MANAGER_SERVICE(SystemProcess.SYSTEM_SERVER),

    /** LocationProviderManager（Android 12+ 底层 provider 管理器） */
    LOCATION_PROVIDER_MANAGER(SystemProcess.SYSTEM_SERVER),

    /**
     * GNSS 卫星状态派发层（GnssStatusListenerHelper / GnssManagerService 的 onSvStatusChanged
     * 扇出点）：系统内所有监听者（含 Oplus 卫星面板等 uid=1000 内部组件与未勾选 App）的
     * 星历都从这里出去，重写这里才能覆盖进程级 Hook 够不到的派发面
     */
    GNSS_STATUS_DISPATCH(SystemProcess.SYSTEM_SERVER),

    /**
     * GNSS NMEA 派发层（GnssNmeaProvider / GnssListenerMultiplexer 的 onNmeaReceived 扇出点）：
     * 真实芯片输出的 NMEA 报文（RMC/GGA 含真实坐标）经这里发给所有系统监听者——进程级
     * NmeaRewrite 只覆盖 scope 内 App，未勾选 App 与 uid=1000 内部组件会原样收到真实报文。
     * 与 GNSS_STATUS_DISPATCH 同构的缺口，在扇出入口整句改写（FIXES 2026-11-16 遗留项）。
     */
    GNSS_NMEA_DISPATCH(SystemProcess.SYSTEM_SERVER),

    /** WifiServiceImpl（Android 12+ 在 wifi APEX 里） */
    WIFI_SERVICE(SystemProcess.SYSTEM_SERVER),

    /** WifiScanningServiceImpl（getSingleScanResults） */
    WIFI_SCANNER_SERVICE(SystemProcess.SYSTEM_SERVER),

    /** ConnectivityService（Android 12+ 在 tethering APEX 里） */
    CONNECTIVITY_SERVICE(SystemProcess.SYSTEM_SERVER),

    /** TelephonyRegistry（notifyCellInfo 等主动派发入口） */
    TELEPHONY_REGISTRY(SystemProcess.SYSTEM_SERVER),

    /** AppOpsService（OP_MOCK_LOCATION 反检测） */
    APPOPS_SERVICE(SystemProcess.SYSTEM_SERVER),

    /** PhoneInterfaceManager（基站信息查询） */
    TELEPHONY_PHONE_MANAGER(SystemProcess.PHONE),

    /**
     * BLE 扫描入口：Android 17 起是 le_scan.ScanBinder（注册与启动合并为 registerAndStartScan），
     * 更早的版本是 gatt.GattService（registerScanner + startScan 两步）
     */
    BLUETOOTH_SCAN_SERVICE(SystemProcess.BLUETOOTH),

    /**
     * MIUI/HyperOS 模糊定位服务（MiuiBlurLocationManager[Impl]）：小米在 system_server 内
     * 自有的"模糊定位/模糊基站"实现，把真实位置按隐私设置降精度后单独发给特定 App——
     * 这条路径绕开 LocationProviderManager 的常规改写点，模拟开启时会把真实坐标（哪怕已模糊）
     * 送给 App，与伪造的 GNSS 自相矛盾。只有小米系 ROM 存在该类，其它机型查不到即整体跳过。
     */
    MIUI_BLUR_LOCATION_MANAGER(SystemProcess.SYSTEM_SERVER),

    /**
     * 华为 EMUI / MagicOS 的 LocationManagerService 子类覆盖点
     * （`com.android.server[.location].HwLocationManagerService`）：华为把 `getLastLocation`
     * 覆盖进自有子类，只 hook AOSP 基类会漏掉子类 override 的调用（anydoor 在华为 EMUI 9
     * 真机上以"AOSP 基类 + Hw 子类双目标"实测通过，失效版本抢救移植）。
     * 该组件只作为 [SystemComponent.LOCATION_MANAGER_SERVICE] 之外的附加投放点，
     * 候选仅由 MagicOsVendor 提供，其它机型查不到即整体跳过。
     */
    HW_LOCATION_MANAGER_OVERRIDE(SystemProcess.SYSTEM_SERVER),
}
