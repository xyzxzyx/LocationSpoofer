@file:Suppress(
    "UNUSED_PARAMETER",
    "UNUSED_VARIABLE",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "DEPRECATION",
    "NAME_SHADOWING",
    "FunctionName",
    "PrivatePropertyName",
    "SpellCheckingInspection",
    "RedundantUnitReturnType",
    "RemoveRedundantQualifierName",
    "OPT_IN_USAGE",
    "unused",
    "UnusedImport"
)

package com.vincenthzr.locationspoofer.xposed.hooks

import android.os.IBinder
import android.os.IInterface
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.hooks.network.*
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.VendorRegistry
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemClassLocator
import com.vincenthzr.locationspoofer.xposed.utils.*
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap

private fun sysLog(msg: String) = XposedBridge.log(msg)

/**
 * com.android.bluetooth 系统级蓝牙与 BLE 信标拦截派发引擎
 *
 * 核心原理：
 * 全设备所有应用通过 BluetoothLeScanner 进行 BLE 扫描时，均会经由 IBluetoothGatt
 * 远程 IPC 路由至 com.android.bluetooth 进程中的 GattService。
 *
 * 本模块在 com.android.bluetooth 进程内拦截 BLE 扫描入口（Android 17 起是 le_scan.ScanBinder，更早是 GattService）：
 * 1. 当目标应用调用 registerScanner / startScan / registerAndStartScan 时，记录其 IScannerCallback 监听句柄；
 * 2. 绑定 IBinder.linkToDeath，客户端退出时自动移除；
 * 3. 启动系统级 BLE 周期性主动派发定时器：当配置开启 mock_bluetooth 且包含虚拟蓝牙设备（如打卡信标）时，
 *    周期性向目标应用的 IScannerCallback 派发伪造的 ScanResult，彻底解决室内无真实打卡机信号的问题；
 * 4. 拦截并阻止向目标应用派发真实物理硬件捕获的外部蓝牙信标，防止真实环境特征泄露。
 */

private data class BleScannerRegistration(
    val callbackRef: WeakReference<Any>,
    val packageName: String,
    val registeredTime: Long = System.currentTimeMillis(),
    /** 扫描方 UID，-1 表示不知道；每次派发都据此重新判断它还是不是目标 */
    val uid: Int = -1
)

/** 抓到的扫描者按当前设置重新判断：移出名单、切换模式后立即生效 */
private fun BleScannerRegistration.isStillTarget(config: JSONObject): Boolean =
    SystemHookUtils.isTargetCaller(null, packageName.takeUnless { it == "unknown" }, config, uid.takeIf { it > 1000 })

private val activeBleScanners = ConcurrentHashMap<IBinder, BleScannerRegistration>()

@Volatile
private var isBleTimerStarted = false

@Volatile
internal var isBluetoothServiceHooked = false

internal fun saveSystemBleReloadState(): Array<Any> = activeBleScanners.mapNotNull { (binder, info) ->
    info.callbackRef.get()?.let { callback -> arrayOf<Any>(binder, callback, info.packageName, info.registeredTime, info.uid) }
}.toTypedArray()

internal fun clearSystemBleReloadState() {
    isBleTimerStarted = false
    activeBleScanners.clear()
}

internal fun LocationHooker.restoreSystemBleReloadState(value: Any?) {
    (value as? Array<*>)?.filterIsInstance<Array<*>>()?.forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        val callback = row[1]!!
        activeBleScanners[binder] = BleScannerRegistration(WeakReference(callback), row[2] as String, row[3] as Long, row.getOrNull(4) as? Int ?: -1)
        ensureScannerCallbackHooked(callback)
        runCatching { ModuleBinderDeaths.watch(binder) { activeBleScanners.remove(binder) } }
    }
}

internal fun LocationHooker.hookSystemBluetoothService(classLoader: ClassLoader) {
    if (isBluetoothServiceHooked) return

    // 扫描入口类：Android 17 的 le_scan.ScanBinder/ScanController，或更早版本的
    // GattService（可能在 bluetooth APEX 里）；都找不到时从 ServiceManager 里已注册的
    // GATT 服务实例拿真实类。
    // HyperOS 4.0.5 真机实证：locate() 命中的第一个类（GattService）未必持有扫描入口方法
    // （该 ROM 的 GattService 上 registerScanner/startScan/registerAndStartScan 全部不存在），
    // 所以入口方法必须对"所有能解析到的候选类 + ServiceManager 捕获的真实服务类"逐个尝试。
    val scanServiceClass = SystemClassLocator.locate(
        SystemComponent.BLUETOOTH_SCAN_SERVICE, classLoader,
        apexJars = listOf(
            "/apex/com.android.btservices/javalib/service-bluetooth.jar",
            "/apex/com.android.bluetooth/javalib/service-bluetooth.jar"
        )
    )

    val entryClasses = LinkedHashSet<Class<*>>()
    for (name in VendorRegistry.classCandidates(SystemComponent.BLUETOOTH_SCAN_SERVICE)) {
        XposedHelpers.findClassIfExists(name, classLoader)?.let { entryClasses.add(it) }
    }
    // ServiceManager 里已注册的真实 GATT 服务实例类：OEM 把入口挪进自有子类时唯一可靠的落点
    try {
        val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
        val binder = smClass?.let {
            XposedHelpers.callStaticMethod(it, "getService", "bluetooth_gatt") as? android.os.IBinder
        }
        if (binder != null) {
            if (scanServiceClass == null) {
                HookStatus.classFound(SystemComponent.BLUETOOTH_SCAN_SERVICE, binder.javaClass, "ServiceManager.getService")
                sysLog("[SysBle] Captured GattService from ServiceManager.getService(\"bluetooth_gatt\"): ${binder.javaClass}")
            }
            entryClasses.add(binder.javaClass)
        }
    } catch (_: Throwable) {}
    if (scanServiceClass == null && entryClasses.isEmpty()) {
        sysLog("[SysBle] BLE scan service not found in com.android.bluetooth")
        return
    }
    scanServiceClass?.let { entryClasses.add(it) }
    // 运行期发现的入口类可能不在候选名单里（OEM 子类），登记进状态报告的合并口径；
    // 候选类本来就会参与合并，重复登记只会造成口径噪音
    val candidateNames = VendorRegistry.classCandidates(SystemComponent.BLUETOOTH_SCAN_SERVICE).toSet()
    entryClasses.filter { it.name !in candidateNames }
        .forEach { HookStatus.linkClassToComponent(SystemComponent.BLUETOOTH_SCAN_SERVICE, it.name) }

    startSystemBleHeartbeat(classLoader)

    // 三个方法名分属不同 Android 版本，每个版本上只存在其中一部分（Hook 运行状态里其余的显示 ×0）：
    // - registerScanner：旧版本的第一步，只登记回调，此时还没开始扫描；
    // - startScan：旧版本的第二步，扫描开始，立即派发一次虚拟信标；
    // - registerAndStartScan：Android 17 合并成一步。此刻客户端还没收到 scannerId，
    //   BluetoothLeScanner 会丢弃这之前到达的结果，所以首次派发延后一点，之后由心跳定时器持续推送。
    // 按优先级逐类尝试，挂上即停：委托链（如 ScanBinder → ScanController 同名方法）上
    // 内外两层都 hook 会让同一次客户端调用登记两次、首波虚拟信标重复派发
    var hookedEntries = 0
    for (clazz in entryClasses) {
        if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) continue
        var perClass = 0
        perClass += hookScannerEntry(clazz, "registerScanner", classLoader, dispatchDelayMs = null)
        perClass += hookScannerEntry(clazz, "startScan", classLoader, dispatchDelayMs = 0L, register = false)
        perClass += hookScannerEntry(clazz, "registerAndStartScan", classLoader, dispatchDelayMs = 500L)
        hookedEntries += perClass
        if (perClass > 0) break
    }

    // OEM 兜底：已知方法名全部落空时，按签名找扫描入口——注册入口的共同特征是参数里带
    // IScannerCallback（客户端回调句柄）。对每个命中签名的方法名照常装拦截器并记进状态报告，
    // 适配日志里就能直接看到 OEM 实际用的入口名。
    if (hookedEntries == 0) {
        for (clazz in entryClasses) {
            val names = LinkedHashSet<String>()
            try {
                for (m in clazz.declaredMethods) {
                    if (Modifier.isStatic(m.modifiers) || m.isSynthetic || m.isBridge) continue
                    if (m.name.startsWith("on") || m.name.startsWith("unregister") || m.name.startsWith("stop")) continue
                    val hit = m.parameterTypes.any { p ->
                        val n = p.name
                        n == "android.bluetooth.le.IScannerCallback" || n.endsWith(".IScannerCallback")
                    }
                    if (hit) names.add(m.name)
                }
            } catch (_: Throwable) {}
            if (names.isEmpty()) continue
            sysLog("[SysBle] Known entries all missing on ${clazz.name}; signature fallback: $names")
            for (n in names) {
                hookedEntries += hookScannerEntry(clazz, n, classLoader, dispatchDelayMs = null)
            }
        }
    }

    sysLog("[SysBle] hookSystemBluetoothService done: entryClasses=${entryClasses.map { it.name }} hookedEntries=$hookedEntries")
    isBluetoothServiceHooked = true
}

/**
 * 在扫描入口方法前置拦截目标应用。
 * @return 实际挂上的重载数（0 = 这个系统版本上该方法不存在）
 * @param register 是否从参数里取出 IScannerCallback 登记为活跃扫描者（之后由心跳定时器持续派发虚拟信标）
 * @param dispatchDelayMs 非空时表示这次调用会开始扫描，在这么久之后立即派发一次虚拟信标
 */
private fun LocationHooker.hookScannerEntry(
    serviceClass: Class<*>,
    methodName: String,
    classLoader: ClassLoader,
    dispatchDelayMs: Long?,
    register: Boolean = true
): Int {
    return try {
        XposedHelpers.hookAllMethods(serviceClass, methodName) { chain, _ ->
            try {
                val config = readConfig()
                val explicitPkg = config?.let { SystemHookUtils.extractPackageName(chain.args) }
                // 登记用 isCaptureCandidate：模拟开始前就在扫描的 App 也要先记下，模拟开始后才能接上；
                // 派发虚拟信标仍要求现在就是目标
                if (config != null && register && SystemHookUtils.isCaptureCandidate(chain.thisObject, explicitPkg, config)) {
                    registerTargetScanner(chain.args, explicitPkg)
                }
                if (config != null && SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config)) {
                    val mocking = config.optBoolean("active", false) && config.optBoolean("mock_bluetooth", true)
                    if (dispatchDelayMs != null && mocking) {
                        sysLog("[SysBle] Target app started BLE scan via $methodName: ${explicitPkg ?: "caller"}")
                        if (dispatchDelayMs == 0L) {
                            dispatchFakeBeaconsToActiveScanners(config, classLoader)
                        } else {
                            val delayed = ownReloadTimer(Timer("LocationSpoofer-SysBleFirst", true))
                            delayed.schedule(object : TimerTask() {
                                override fun run() {
                                    try {
                                        dispatchFakeBeaconsToActiveScanners(readConfig() ?: return, classLoader)
                                    } catch (_: Throwable) {} finally {
                                        delayed.cancel()
                                        releaseReloadTimer(delayed)
                                    }
                                }
                            }, dispatchDelayMs)
                        }
                    }
                }
            } catch (e: Throwable) {
                sysLog("[SysBle] $methodName pre-hook error: $e")
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }.size
    } catch (e: Throwable) {
        sysLog("[SysBle] hook $methodName failed: $e")
        0
    }
}

/** 从扫描入口的参数里取出目标应用的 IScannerCallback，登记为活跃扫描者并在客户端退出时自动移除 */
private fun LocationHooker.registerTargetScanner(args: List<Any?>, explicitPkg: String?) {
    val callback = args.firstOrNull { arg ->
        arg != null && (LocationHooker.hasTypeByName(arg.javaClass, "android.bluetooth.le.IScannerCallback") ||
            arg.javaClass.name.contains("IScannerCallback"))
    } ?: return
    val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder) ?: return
    val pkgName = explicitPkg ?: "unknown"
    activeBleScanners[binder] = BleScannerRegistration(
        callbackRef = WeakReference(callback),
        packageName = pkgName,
        uid = android.os.Binder.getCallingUid()
    )
    try {
        ModuleBinderDeaths.watch(binder) {
            activeBleScanners.remove(binder)
            sysLog("[SysBle] Scanner callback died and removed for $pkgName")
        }
    } catch (_: Throwable) {}
    ensureScannerCallbackHooked(callback)
    sysLog("[SysBle] Registered target BLE scanner for $pkgName (total active: ${activeBleScanners.size})")
}

/** 启动系统级 BLE 主动派发定时器（每 1200ms 向活跃的目标应用推送虚拟信标） */
private fun LocationHooker.startSystemBleHeartbeat(classLoader: ClassLoader) {
    if (isBleTimerStarted) return
    synchronized(activeBleScanners) {
        if (isBleTimerStarted) return
        isBleTimerStarted = true
    }

    val timer = ownReloadTimer(Timer("LocationSpoofer-SysBleHeartbeat", true))
    timer.scheduleAtFixedRate(object : TimerTask() {
        override fun run() {
            try {
                if (activeBleScanners.isEmpty()) return
                val config = readConfig() ?: return
                if (!config.optBoolean("active", false) || !config.optBoolean("mock_bluetooth", true)) return

                dispatchFakeBeaconsToActiveScanners(config, classLoader)
            } catch (_: Throwable) {}
        }
    }, 1200L, 1200L)
}

/** 向当前所有处于活跃状态的目标应用 IScannerCallback 派发配置中的虚拟 BLE 信标 */
private fun LocationHooker.dispatchFakeBeaconsToActiveScanners(config: JSONObject, classLoader: ClassLoader) {
    val bluetoothArray = config.optJSONArray("bluetooth_json") ?: return
    if (bluetoothArray.length() == 0) return

    for ((binder, info) in activeBleScanners) {
        if (!binder.isBinderAlive) {
            activeBleScanners.remove(binder)
            continue
        }
        if (!info.isStillTarget(config)) continue
        val callback = info.callbackRef.get()
        if (callback != null) {
            try {
                deliverBleScanResults(config, callback, classLoader)
            } catch (e: Throwable) {
                activeBleScanners.remove(binder)
            }
        }
    }
}

private fun LocationHooker.ensureScannerCallbackHooked(callback: Any) {
    val clazz = callback.javaClass
    if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return
    val methods = arrayOf("onScanResult", "onBatchScanResults")
    for (mName in methods) {
        try {
            // Hook 的是所有 App 共用的回调代理类：只拦登记过、且现在仍是目标的扫描者，
            // 本软件（采集蓝牙）和名单外的 App 照常收到真实结果
            XposedHelpers.hookAllMethods(clazz, mName) { innerChain, _ ->
                val binder = (innerChain.thisObject as? IInterface)?.asBinder() ?: (innerChain.thisObject as? IBinder)
                val config = readConfig()
                val info = binder?.let { activeBleScanners[it] }
                val isTarget = config != null && info != null && info.isStillTarget(config)
                // 吞真实扫描结果加"bluetooth_json 非空"前置条件（B40-F3）：
                // 与派发路径 :289-290 同一口径——mock 开启但未配信标时目标 App 的 BLE
                // 全黑洞本身就是可检测特征，改为透传真实扫描
                val hasBeacons = config?.optJSONArray("bluetooth_json")?.length() ?: 0 > 0
                if (syntheticBleDelivery.current != true && isTarget && hasBeacons && config != null && config.optBoolean("active", false) && config.optBoolean("mock_bluetooth", true)) {
                    // 阻止真实物理硬件扫描到的外部蓝牙设备特征泄漏给目标应用
                    return@hookAllMethods null
                }
                return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }
}
