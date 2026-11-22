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

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.hooks.network.*
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemClassLocator
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers

private fun sysLog(msg: String) = XposedBridge.log(msg)

/**
 * 电话底层服务（PhoneInterfaceManager in com.android.phone）与 TelephonyRegistry (in system_server)
 * 基站小区拦截与伪造模块
 *
 * 核心原理：
 * 1. 全设备所有应用同步调用 TelephonyManager.getAllCellInfo() 与 getCellLocation()
 *    都会经由 ITelephony 远程 IPC 路由至 com.android.phone 中的 PhoneInterfaceManager。
 * 2. 异步基站监听（PhoneStateListener / TelephonyCallback）则通过 system_server 中的 TelephonyRegistry 分发。
 *
 * 本模块双管齐下：
 * - 在 com.android.phone 中挂载 PhoneInterfaceManager，拦截 getAllCellInfo / getCellLocation；
 * - 在 system_server 中挂载 TelephonyRegistry，按目标应用改写基站回调；
 * 派发与目标模拟坐标一致的 GSM/LTE/5G NR 基站小区数据，彻底消除基站与 GPS 的位置冲突。
 */

@Volatile
internal var isTelephonyServiceHooked = false

internal fun LocationHooker.hookSystemTelephonyService(classLoader: ClassLoader) {
    if (isTelephonyServiceHooked) return

    var phoneServiceClass = SystemClassLocator.locate(SystemComponent.TELEPHONY_PHONE_MANAGER, classLoader)

    if (phoneServiceClass == null) {
        try {
            val smClass = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
            val binder = if (smClass != null) {
                XposedHelpers.callStaticMethod(smClass, "getService", "phone") as? android.os.IBinder
            } else null
            if (binder != null) {
                phoneServiceClass = binder.javaClass
                HookStatus.classFound(SystemComponent.TELEPHONY_PHONE_MANAGER, binder.javaClass, "ServiceManager.getService")
                sysLog("[SysCell] Captured PhoneInterfaceManager from ServiceManager.getService(\"phone\"): ${binder.javaClass}")
            }
        } catch (_: Throwable) {}
    }

    if (phoneServiceClass == null) {
        sysLog("[SysCell] PhoneInterfaceManager not found in this classloader")
        return
    }

    if (hookedCallbackClasses.putIfAbsent(phoneServiceClass, true) != null) {
        isTelephonyServiceHooked = true
        return
    }

    // =========================================================================
    // 1. getAllCellInfo：向目标应用派发伪造基站列表 (GSM/LTE/5G NR)
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(phoneServiceClass, "getAllCellInfo") { chain, _ ->
            val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean("active", false)) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
            // 显式 callingPackage 与 Binder.getCallingUid() 反查包名交叉验证（B41-F3）：
            // 不一致视为谎报，丢弃显式包名、只按真实 UID 反查判定（语义见 trustedExplicitPackage）
            val callingUid = android.os.Binder.getCallingUid()
            val trustedPkg = trustedExplicitPackage(chain.thisObject, explicitPkg, callingUid)
            val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, trustedPkg, config, callingUid)

            if (!isTarget) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val mockCell = config.optBoolean("mock_cell", true)
            if (!mockCell) {
                // 与 Wi-Fi 一致：开关关闭时不能把真实基站信息透传给已被模拟 GPS 覆盖的目标应用
                // （会暴露真实城市/地区，与伪造坐标矛盾触发风控），也不伪造假数据，直接返回空列表。
                sysLog("[SysCell] getAllCellInfo suppressed (mock_cell off) for ${explicitPkg ?: "caller"}")
                return@hookAllMethods java.util.ArrayList<Any>()
            }

            val lat = config.optDouble("lat", 0.0)
            val lng = config.optDouble("lng", 0.0)

            try {
                val fakeCellList = buildFakeCellInfoList(classLoader, lat, lng, config)
                sysLog("[SysCell] Dispatched ${fakeCellList.size} fake CellInfo items to ${explicitPkg ?: "caller"}"
                )
                return@hookAllMethods fakeCellList
            } catch (e: Throwable) {
                // fail-closed（B41-F1）：构造失败返回空列表，绝不把真实基站透传给目标
                sysLog("[SysCell] buildFakeCellInfoList failed: $e")
                return@hookAllMethods java.util.ArrayList<Any>()
            }
        }
        sysLog("[SysCell] PhoneInterfaceManager.getAllCellInfo hooked")
    } catch (e: Throwable) {
        sysLog("[SysCell] hook getAllCellInfo failed: $e")
    }

    // =========================================================================
    // 2. getCellLocation：向目标应用派发对应伪造位置的 CellLocation / Bundle
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(phoneServiceClass, "getCellLocation") { chain, method ->
            val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean("active", false)) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
            // 显式 callingPackage 与 Binder.getCallingUid() 反查包名交叉验证（B41-F3）：
            // 不一致视为谎报，丢弃显式包名、只按真实 UID 反查判定（语义见 trustedExplicitPackage）
            val callingUid = android.os.Binder.getCallingUid()
            val trustedPkg = trustedExplicitPackage(chain.thisObject, explicitPkg, callingUid)
            val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, trustedPkg, config, callingUid)

            if (!isTarget) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val mockCell = config.optBoolean("mock_cell", true)

            val lat = config.optDouble("lat", 0.0)
            val lng = config.optDouble("lng", 0.0)

            try {
                // 开关关闭时用 -1（Android 约定的"未知/无基站信息"哨兵值）代替真实 lac/cid，
                // 而不是放行真实基站坐标——与 mock_cell 关闭时 getAllCellInfo 返回空列表同一语义。
                val lac = if (mockCell) ((lat * 100).toInt().coerceAtLeast(1000) % 65535) else -1
                val cid = if (mockCell) ((lng * 1000).toInt().coerceAtLeast(10000) % 268435455) else -1

                val targetMethod = method as? java.lang.reflect.Method
                val returnType = targetMethod?.returnType
                if (returnType != null) {
                    if (returnType == android.os.Bundle::class.java || returnType.name == "android.os.Bundle") {
                        val bundle = android.os.Bundle()
                        bundle.putInt("lac", lac)
                        bundle.putInt("cid", cid)
                        bundle.putInt("psc", -1)
                        sysLog("[SysCell] Dispatched fake CellLocation Bundle to ${explicitPkg ?: "caller"} (lac=$lac, cid=$cid)")
                        return@hookAllMethods bundle
                    }

                        if (returnType.name.contains("CellIdentity")) {
                            try {
                                // 先用调用方 classloader 找 CellIdentityGsm；找不到再退回系统 classloader
                                // （与旧写法用 CellIdentity 的 classloader 等价，框架类对两者都可见）。
                                // 注意不能直接引用 android.telephony.CellIdentity（API 28+），minSdk 26 下会触发 NewApi。
                                val cellIdentityGsmClass = XposedHelpers.findClassIfExists("android.telephony.CellIdentityGsm", classLoader)
                                    ?: XposedHelpers.findClassIfExists("android.telephony.CellIdentityGsm", null)
                            if (cellIdentityGsmClass != null) {
                                val fakeIdentity = this@hookSystemTelephonyService.constructCellIdentityByType(
                                    "GSM", cellIdentityGsmClass, 460, "460", 0, "00", lac, cid, 0
                                )
                                if (returnType.isInstance(fakeIdentity)) {
                                    sysLog("[SysCell] Dispatched fake CellIdentity to ${explicitPkg ?: "caller"} (lac=$lac, cid=$cid)")
                                    return@hookAllMethods fakeIdentity
                                }
                            }
                        } catch (t: Throwable) {
                            sysLog("[SysCell] construct fake CellIdentity failed: $t")
                        }
                    }

                    if (returnType.name.contains("CellLocation")) {
                        try {
                            val gsmCellLocationClass = XposedHelpers.findClass(
                                "android.telephony.gsm.GsmCellLocation", classLoader
                            )
                            val fakeLocation = XposedHelpers.newInstance(gsmCellLocationClass)
                            XposedHelpers.callMethod(fakeLocation, "setLacAndCid", lac, cid)
                            if (returnType.isInstance(fakeLocation)) {
                                sysLog("[SysCell] Dispatched fake CellLocation object to ${explicitPkg ?: "caller"} (lac=$lac, cid=$cid)")
                                return@hookAllMethods fakeLocation
                            }
                        } catch (t: Throwable) {
                            sysLog("[SysCell] construct fake CellLocation failed: $t")
                        }
                    }
                }
            } catch (e: Throwable) {
                sysLog("[SysCell] build fake CellLocation failed: $e")
            }
            // 返回类型都没匹配上或构造失败：fail-closed（B41-F1）——返回空 Bundle(-1 哨兵)，
            // 绝不把真实基站透传给目标。漏掉兜底时 lambda 的最后一个表达式是 if，
            // 会把 kotlin.Unit 当成返回值交给 binder，调用方收到 ClassCastException
            android.os.Bundle().apply {
                putInt("lac", -1)
                putInt("cid", -1)
                putInt("psc", -1)
            }
        }
        sysLog("[SysCell] PhoneInterfaceManager.getCellLocation hooked")
    } catch (e: Throwable) {
        sysLog("[SysCell] hook getCellLocation failed: $e")
    }

    // =========================================================================
    // 3. requestCellInfoUpdate：拦截现代 Android 异步基站更新请求（高德/淘宝核心）
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(phoneServiceClass, "requestCellInfoUpdate") { chain, _ ->
            val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            if (!config.optBoolean("active", false)) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            // 显式 callingPackage 与 Binder.getCallingUid 反查包名交叉验证（B41-F3）：
            // 反查结果与显式包名一致才信任显式包名；不一致说明调用方谎报 callingPackage
            // （非目标应用谎报名单内包名可骗取目标伪造坐标，目标应用谎报名单外包名可骗取
            // 真实基站），此时丢弃显式包名、只信 UID 反查：isTargetCaller 仍按真实 UID 判定，
            // 目标应用继续拿伪造数据，绝不 proceed 透传真实基站
            val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
            val callingUid = android.os.Binder.getCallingUid()
            val trustedPkg = trustedExplicitPackage(chain.thisObject, explicitPkg, callingUid)
            val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, trustedPkg, config, callingUid)

            if (!isTarget) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val mockCell = config.optBoolean("mock_cell", true)

            val lat = config.optDouble("lat", 0.0)
            val lng = config.optDouble("lng", 0.0)

            val callback = chain.args.firstOrNull { arg ->
                arg != null && (
                    LocationHooker.hasTypeByName(arg.javaClass, "android.telephony.ICellInfoCallback") ||
                    arg.javaClass.name.contains("CellInfoCallback")
                )
            }
            // B41-F3(b) 处理策略评估：保留『直接派发』设计（任务给出的允许条件均已满足），
            // 不改用『先 proceed、再 hook 回调投递层替换数据』。评估依据：
            // - PhoneInterfaceManager 原实现把 onCellInfo 派发给客户端是经 Modem/ServiceStateTracker
            //   异步回执驱动的（requestCellInfoUpdate 本身先返回，回调发生在 binder 方法返回之后）；
            //   proceed 时挂一次性 hook 会在 finally 里先行卸载、错过派发时机 → 真实基站直投目标
            //   （fail-open，比原 finding 更糟）；改成常驻投递层 hook 则要在 com.android.phone 全局
            //   拦截 ICellInfoCallback Stub$Proxy 并维护 callback→uid 映射，改动面与回归风险更大。
            //   本会话无法核对 LineageOS 源码（raw.githubusercontent.com 三次超时、本地无副本），
            //   按不可证实的同步派发假设落 proceed-first 方案不可接受。
            // - 任务允许在满足约束时保留直接派发：仅对上方 isTarget 门控（已含 B41-F3(a) 交叉
            //   验证）判定为目标的调用方派发伪造/空数据，其余一律 proceed 透传（上方 !isTarget
            //   分支），任何路径都不对目标调用方 proceed 放行真实基站。
            // - ICellInfoCallback.onCellInfo 为 oneway AIDL，直接 invoke 可行（交叉评审已证实）。
            // - 原 finding 的『异常时不投 onError/不恢复原调用』子断言经交叉评审判为不成立
            //   （HEAD :248-251 catch 后无条件落 proceed），此处保持不引入该回退路径：任何失败
            //   都走 dispatchFallbackCellList 兜底投递，绝不以真实结果恢复原调用。
            val dispatched = runCatching {
                if (callback != null) {
                    // mock_cell=false 投空列表；构造失败由 runCatching 捕获走兜底，不透传真实数据
                    val fake = if (mockCell) buildFakeCellInfoList(classLoader, lat, lng, config) else java.util.ArrayList<Any>()
                    val onCellInfoMethod = callback.javaClass.methods.firstOrNull { it.name == "onCellInfo" }
                    if (onCellInfoMethod != null) {
                        onCellInfoMethod.invoke(callback, fake)
                        sysLog("[SysCell] Intercepted requestCellInfoUpdate for ${explicitPkg ?: "caller"}, dispatched ${fake.size} cells"
                        )
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
            if (dispatched.getOrDefault(false)) return@hookAllMethods null
            // 直接派发不可用（回调缺失/onCellInfo 解析不到/构造异常）：fail-closed（B41-F1）
            return@hookAllMethods dispatchFallbackCellList(
                this, callback, classLoader, mockCell, lat, lng, config, explicitPkg
            )
        }
        sysLog("[SysCell] PhoneInterfaceManager.requestCellInfoUpdate hooked")
    } catch (e: Throwable) {
        sysLog("[SysCell] hook requestCellInfoUpdate failed: $e")
    }

    isTelephonyServiceHooked = true
}

/**
 * requestCellInfoUpdate 的兜底投递（fail-closed，B41-F1）：
 * 直接派发不可用（回调缺失 / onCellInfo 解析不到 / 伪造构造异常）时，给回调补投一份伪造
 * 或空列表——onCellInfo 尚未被成功调用过，不会重复派发；绝不 proceed 让真实服务把真实基站
 * 经回调投给目标。兜底自身也失败时返回空 ArrayList 占位（同时避免 lambda 末表达式为
 * kotlin.Unit 导致调用方 ClassCastException）。
 */
private fun dispatchFallbackCellList(
    module: LocationHooker,
    callback: Any?,
    classLoader: ClassLoader,
    mockCell: Boolean,
    lat: Double,
    lng: Double,
    config: org.json.JSONObject,
    pkgForLog: String?
): Any? {
    if (callback != null) {
        val fake = runCatching {
            if (mockCell) module.buildFakeCellInfoList(classLoader, lat, lng, config) else java.util.ArrayList<Any>()
        }.getOrElse {
            sysLog("[SysCell] fallback buildFakeCellInfoList failed: $it")
            java.util.ArrayList<Any>()
        }
        try {
            val onCellInfoMethod = callback.javaClass.methods.firstOrNull { it.name == "onCellInfo" }
            if (onCellInfoMethod != null) {
                onCellInfoMethod.invoke(callback, fake)
                sysLog("[SysCell] requestCellInfoUpdate fail-closed: dispatched ${fake.size} cells to ${pkgForLog ?: "caller"}"
                )
                return null
            }
        } catch (t: Throwable) {
            sysLog("[SysCell] fail-closed callback delivery failed: $t")
        }
    }
    return java.util.ArrayList<Any>()
}

/**
 * B41-F3(a)：显式 callingPackage 与 Binder UID 反查包名的交叉验证。
 *
 * 显式包名是调用方可任意填写的 IPC 字符串：uid>=10000 的应用谎报名单内包名即可被判为目标、
 * 拿到目标伪造坐标（配置泄露面）；反过来目标应用也能谎报非名单包名骗取真实基站。
 * 这里用 [SystemHookUtils.resolveCallingPackages]（基于 getSystemContext 的 PackageManager
 * 反查，带 mContext 降级与豁免/降级逻辑，避免另起一套反查实现漂移）按真实 UID 反查包名集合，
 * 与显式包名交叉验证：一致才保留显式包名参与判定，不一致（或反查为空、UID<=1000 系统/Root
 * 进程）一律丢弃显式包名返回 null，让 [SystemHookUtils.isTargetCaller] 只按真实 UID 反查判定。
 *
 * 丢弃方向是双向收紧：
 * - 谎报目标包名的非目标应用 → 显式包名被弃，UID 反查不是目标 → proceed 透传（与原语义一致）。
 * - 谎报非目标包名的目标应用 → 显式包名被弃，但 overrideUid 按真实 UID 判定仍命中目标 → 继续拿伪造数据。
 */
private fun trustedExplicitPackage(
    serviceInstance: Any?,
    explicitPkg: String?,
    callingUid: Int
): String? {
    if (explicitPkg == null) return null
    val clean = explicitPkg.substringBefore(":").trim()
    if (clean.isEmpty()) return null
    val uidPackages = runCatching {
        SystemHookUtils.resolveCallingPackages(serviceInstance, callingUid)
    }.getOrNull().orEmpty()
    // 反查为空（PM 不可用/瞬时失败）时不信任显式包名：宁可只按 UID 判定，不给谎报留窗口
    if (uidPackages.isEmpty()) return null
    return if (uidPackages.any { it.substringBefore(":") == clean }) {
        explicitPkg
    } else {
        sysLog("[SysCell] callingPackage mismatch: claimed=$clean uidPkgs=$uidPackages uid=$callingUid, discard explicit pkg")
        null
    }
}

/** Preserve the registry cache; transform only permission-checked recipient callbacks. */
internal fun LocationHooker.hookSystemTelephonyRegistry(classLoader: ClassLoader) {
    val registryClass = SystemClassLocator.locate(SystemComponent.TELEPHONY_REGISTRY, classLoader) ?: return
    if (hookedCallbackClasses.putIfAbsent(registryClass, true) != null) return
    val delivery = TelephonyCallbackDelivery(this, classLoader)
    hotReloadCloseables.add(delivery)
    delivery.install(registryClass)
}
