@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks

import android.location.Location
import android.location.LocationManager
import com.vincenthzr.locationspoofer.utils.RouteEngine
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.hooks.network.buildFakeCellInfoList
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemClassLocator
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers
import com.vincenthzr.locationspoofer.xposed.utils.getJitteredAccuracy
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

// ==========================================================================
// MIUI/HyperOS 模糊定位服务改写（失效版本抢救移植）
//
// 来历：xposedfake（noobexon1/XposedFakeLocation，751★）与 Portal（Lecheeel）两个独立实现
// 都在 system_server 里 hook `com.android.server.location.MiuiBlurLocationManager[Impl]`：
// 这是小米自有的"模糊定位/模糊基站"隐私组件，把真实位置按用户隐私设置降精度后单独发给
// 特定 App。这条路径绕开 LocationProviderManager 的常规改写点（onReportLocation /
// acceptLocationChange 都拦不到），模拟开启时 App 可能拿到"真实坐标（哪怕已模糊）"，
// 与伪造的 GNSS 自相矛盾——对反作弊类检测就是一条真实的交叉校验线索。
//
// 移植的行为（2026-11-17 语义修正版）：
// - 调用方门控：只对目标 App 改写（isTargetCaller，与主链路 getLastLocation / getAllCellInfo
//   同一判定）；uid≤1000 系统内部组件与非目标 App 一律透传，保留 MIUI 自身的隐私降精度行为。
//   此前对任意调用方统一改写/清空，会把伪造坐标喂给没被模拟的非目标 App（如拿了模糊定位
//   权限的系统天气 App），也会把真实基站透传给目标 App。
// - getBlurryLocation：Location（或位置容器）→ 按当前帧伪造坐标重建；构造失败时返回 null
//   抑制回调，绝不回退真实对象（与 GnssStatus/NmeaRewrite 的失败语义一致）。
// - getBlurryCellLocation / getBlurryCellInfos：与主链路（getAllCellInfo / getCellLocation /
//   requestCellInfoUpdate，2026-11-16 门控修复确立）同一语义——mock_cell=true 派发与
//   getAllCellInfo 同源（buildFakeCellInfoList）的伪造基站；mock_cell=false 抑制为空。
//   此前"mock_cell=false 透传"会把真实城市/地区交给已被模拟 GPS 覆盖的目标 App，
//   与主链路自相矛盾（主链路对目标一律不透传真实基站）；移植时错引了 Wi-Fi 的
//   "关闭=透传"语义——基站链路的确立语义是"目标一律不透传真实基站"。
// - 未移植（有意）：xposedfake 还 hook 了同类的 handleGpsLocationChangedLocked 阻断 MIUI
//   缓存真实 GPS——但它的调用方识别逻辑对无包名参数的方法恒为 false（等于死代码），且阻断
//   MIUI 内部写入路径的副作用未知，在只读出口已全部覆盖的前提下收益存疑，先不动。
// ==========================================================================

private fun logBlur(msg: String) {
    XposedBridge.log(msg)
}

private val blurSuppressLogged = AtomicBoolean(false)

/** 模糊定位 Hook 一次性挂载；类不存在（非小米 ROM 或该版本没有该组件）时静默跳过。 */
internal fun LocationHooker.hookMiuiBlurLocation(classLoader: ClassLoader) {
    val blurClazz = SystemClassLocator.locate(
        SystemComponent.MIUI_BLUR_LOCATION_MANAGER,
        classLoader
    ) ?: return

    var hooked = 0
    hooked += hookBlurMethod(blurClazz, "getBlurryLocation") { chain, config, _ ->
        val original = runCatching { chain.proceed() }.getOrNull()
        // B39-F3：把调用方包名传给改写器，与主投递链的 recipientPackage(pkg) 模式对齐——
        // system_server 进程里 currentPackageName 固定为 "android"（LocationHooker.handleLoadPackage
        // 以 "android" 进入），单参 getCurrentSpoofedMotion 按 "android" 查 app_coordinate_systems
        // 必未命中，同一目标 App 从模糊链路与主链会拿到相差数百米的两套坐标
        val callerPkg = SystemHookUtils.extractPackageName(chain.args)
        rewriteBlurryLocation(config, original, callerPkg)
    }
    hooked += hookBlurMethod(blurClazz, "getBlurryCellLocation") { _, config, method ->
        rewriteBlurryCellLocation(classLoader, config, method)
    }
    hooked += hookBlurMethod(blurClazz, "getBlurryCellInfos") { _, config, _ ->
        rewriteBlurryCellInfos(classLoader, config)
    }
    if (hooked > 0) {
        logBlur("[SysLoc] MiuiBlurLocation hooked: $hooked methods on ${blurClazz.name}")
    }
}

/**
 * 对 [clazz] 上名字为 [methodName] 的全部重载挂 Hook；模拟未开启（config 缺失或 active=false）
 * 或调用方不是目标 App 时一律透传原样（保留 MIUI 自身的隐私降精度行为），命中时由
 * [replacement] 决定返回值。返回实际挂载的方法数；方法不存在返回 0（旧版 MIUI 类名差异下属正常形态，不报错）。
 */
private fun LocationHooker.hookBlurMethod(
    clazz: Class<*>,
    methodName: String,
    replacement: (chain: XposedInterface.Chain, config: JSONObject, method: java.lang.reflect.Executable) -> Any?
): Int {
    return try {
        XposedHelpers.hookAllMethods(clazz, methodName) { chain, method ->
            val config = readConfig()
            if (config == null || !config.optBoolean("active", false)) {
                return@hookAllMethods chain.proceed()
            }
            // 调用方门控（与主链路同一判定）：uid≤1000 的系统内部组件没有显式包名，
            // isTargetCaller 恒 false → 透传；非目标 App 同样透传
            if (!SystemHookUtils.isTargetCaller(
                    chain.thisObject,
                    SystemHookUtils.extractPackageName(chain.args),
                    config,
                    SystemHookUtils.extractCallerUid(chain.args)
                )
            ) {
                return@hookAllMethods chain.proceed()
            }
            try {
                replacement(chain, config, method)
            } catch (t: Throwable) {
                logBlur("[SysLoc] MiuiBlur $methodName rewrite failed: $t")
                null
            }
        }.size
    } catch (t: Throwable) {
        logBlur("[SysLoc] MiuiBlur hook $methodName failed: $t")
        0
    }
}

/**
 * getBlurryLocation 返回值改写：Location / 位置容器 → 当前帧伪造坐标。
 * MIUI 的模糊容器形态未知，按 Location / List / 带 mLocations 字段的容器三种形态处理，
 * 其余形态整包抑制（绝不透传真实模糊位置）。
 *
 * [callerPkg]：getBlurryLocation 的调用方包名（hookBlurMethod 已用 extractPackageName 从参数里
 * 提取过）。传给 getCurrentSpoofedMotion 后坐标按包名取帧：用户在"配置应用坐标系"里给该 App
 * 配的坐标系才会命中（getCurrentSpoofedMotion → getAppTargetCoordinate 按 packageName 查
 * app_coordinate_systems），与主投递链 getCurrentSpoofedMotion("WGS-84", recipientPackage(pkg))
 * 共用同一帧坐标。提取不到（null）时保持旧行为按当前进程包名（system_server 里即 "android"）查。
 */
private fun LocationHooker.rewriteBlurryLocation(config: JSONObject, original: Any?, callerPkg: String?): Any? {
    try {
        val motion = getCurrentSpoofedMotion("WGS-84", callerPkg) ?: return null
        val altitude = RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
        val accuracy = getJitteredAccuracy()
        val cl = Location::class.java.classLoader
        fun fake(provider: String?): Any? =
            SystemHookUtils.buildFakeLocation(cl, provider ?: LocationManager.FUSED_PROVIDER, motion, altitude, accuracy)

        return when (original) {
            null -> null
            is Location -> fake(original.provider) ?: suppressOnce("buildFakeLocation failed")
            is List<*> -> {
                // B39-F4：逐条按其自身 provider 造伪造项，保持条目数与真实模糊容器一致
                //（此前只以 firstOrNull 作模板造 1 条整体替换，条目计数交叉比对露馅）。
                // 空容器 0→0 保持原样（与主链 fakeArgs 对空 List 透传一致，空列表无真实位置可泄露）；
                // null / 非 Location 条目无法改写，按本文件 fail-closed 规则整包抑制
                if (original.isEmpty()) return original
                val rewritten = original.map { item ->
                    when {
                        item is Location -> fake(item.provider)
                        else -> return suppressOnce("unrewritable blurry list entry ${item?.javaClass?.name}")
                    }
                }
                when {
                    rewritten.all { it == null } -> suppressOnce("buildFakeLocation failed")
                    rewritten.any { it == null } ->
                        // 宁可整包抑制，不放行条目数被压缩的残缺容器
                        suppressOnce("buildFakeLocation failed (partial)")
                    else -> ArrayList(rewritten)
                }
            }
            else -> {
                // 仓内 XposedHelpers 未公开 findField，这里就地沿类层级找 mLocations
                val locationsField = runCatching {
                    var c: Class<*>? = original.javaClass
                    var found: java.lang.reflect.Field? = null
                    while (c != null && found == null) {
                        found = try {
                            c.getDeclaredField("mLocations").also { it.isAccessible = true }
                        } catch (_: NoSuchFieldException) {
                            c = c.superclass
                            null
                        }
                    }
                    found
                }.getOrNull()
                if (locationsField != null) {
                    // B39-F4：逐元素按其自身 provider 改写后原位 set 回同长列表，保持容器条目数。
                    // null / 非 Location 条目无法改写，与 List 分支同规则整包抑制（fail-closed）
                    val locations = locationsField.get(original) as? List<*>
                    if (locations == null) {
                        suppressOnce("unreadable mLocations container")
                    } else if (locations.isEmpty()) {
                        original // 空 mLocations 无内容可改写，保持原空容器，不凭空造条目
                    } else {
                        val rewritten = locations.map { item ->
                            when {
                                item is Location -> fake(item.provider)
                                else -> return suppressOnce("unrewritable blurry entry ${item?.javaClass?.name}")
                            }
                        }
                        when {
                            rewritten.all { it == null } ->
                                suppressOnce("buildFakeLocation failed")
                            rewritten.any { it == null } ->
                                // 宁可整包抑制，不放行条目数被压缩的残缺容器
                                suppressOnce("buildFakeLocation failed (partial)")
                            else -> {
                                locationsField.set(original, ArrayList(rewritten))
                                original
                            }
                        }
                    }
                } else {
                    suppressOnce("unknown blurry container ${original.javaClass.name}")
                }
            }
        }
    } catch (t: Throwable) {
        logBlur("[SysLoc] MiuiBlur getBlurryLocation rewrite failed: $t")
        return null
    }
}

/**
 * getBlurryCellLocation 返回值改写：与主链路 getAllCellInfo / getCellLocation 同一门控语义。
 * mock_cell=false → null（抑制；真实基站会暴露真实城市/地区，主链路对目标一律不透传）；
 * mock_cell=true → 与 getAllCellInfo 同源（buildFakeCellInfoList）的伪造基站。
 * 返回值按声明类型分派（CellIdentity / Bundle / CellLocation），识别不了的容器一律 null 抑制。
 */
private fun LocationHooker.rewriteBlurryCellLocation(
    classLoader: ClassLoader,
    config: JSONObject,
    method: java.lang.reflect.Executable
): Any? {
    if (!config.optBoolean("mock_cell", true)) return null
    val cells = buildFakeCellInfoList(classLoader, config.optDouble("lat", 0.0), config.optDouble("lng", 0.0), config)
    val identity = cells.firstOrNull()?.let { cell ->
        runCatching { XposedHelpers.callMethod(cell, "getCellIdentity") }.getOrNull()
    } ?: return null
    val returnType = (method as? java.lang.reflect.Method)?.returnType?.name ?: return identity
    return when {
        returnType.contains("CellIdentity") -> identity
        returnType == "android.os.Bundle" -> android.os.Bundle().also { bundle ->
            runCatching {
                XposedHelpers.callMethod(identity, "asCellLocation")?.let { cellLocation ->
                    XposedHelpers.callMethod(cellLocation, "fillInNotifierBundle", bundle)
                }
            }
        }
        returnType == "android.telephony.CellLocation" -> runCatching {
            XposedHelpers.callMethod(identity, "asCellLocation")
        }.getOrNull()
        else -> null // 未知容器形态：抑制，绝不透传真实模糊基站
    }
}

/**
 * getBlurryCellInfos 返回值改写：mock_cell=false → 空列表（抑制，与主链路
 * getAllCellInfo mock_cell=false 语义一致）；mock_cell=true → 同源伪造基站列表。
 */
private fun LocationHooker.rewriteBlurryCellInfos(classLoader: ClassLoader, config: JSONObject): Any? {
    if (!config.optBoolean("mock_cell", true)) return emptyList<Any>()
    return buildFakeCellInfoList(classLoader, config.optDouble("lat", 0.0), config.optDouble("lng", 0.0), config)
}

/** 伪造失败时绝不回退真实模糊位置；只记一次日志，后续静默返回 null。 */
private fun suppressOnce(reason: String): Any? {
    if (blurSuppressLogged.compareAndSet(false, true)) {
        logBlur("[SysLoc] MiuiBlur getBlurryLocation suppressed ($reason); real blurry location will not pass through")
    }
    return null
}
