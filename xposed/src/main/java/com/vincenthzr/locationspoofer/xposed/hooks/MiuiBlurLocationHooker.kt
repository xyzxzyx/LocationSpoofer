@file:Suppress("SpellCheckingInspection", "unused")

package com.vincenthzr.locationspoofer.xposed.hooks

import android.location.Location
import android.location.LocationManager
import com.vincenthzr.locationspoofer.utils.RouteEngine
import com.vincenthzr.locationspoofer.xposed.LocationHooker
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
// acceptLocationChange 都拦不到它），模拟开启时 App 可能拿到"真实坐标（哪怕已模糊）"，
// 与伪造的 GNSS 自相矛盾——对反作弊类检测就是一条真实的交叉校验线索。
//
// 移植的行为（三个只读出口，均为改写返回值）：
// - getBlurryLocation：Location（或位置容器）→ 按当前帧伪造坐标重建；构造失败时返回 null
//   抑制回调，绝不回退真实对象（与 GnssStatus/NmeaRewrite 的失败语义一致）。
// - getBlurryCellLocation / getBlurryCellInfos：仅当 mock_cell=true 时清空（null/空表），
//   mock_cell=false 透传——与 2026-11-16 网络子系统门控语义对齐（不开基站伪造 = 全透传）。
//
// 未移植（有意）：xposedfake 还 hook 了同类的 handleGpsLocationChangedLocked 阻断 MIUI
// 缓存真实 GPS——但它的调用方识别逻辑对无包名参数的方法恒为 false（等于死代码），且阻断
// MIUI 内部写入路径的副作用未知，在只读出口已全部覆盖的前提下收益存疑，先不动。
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
    hooked += hookBlurMethod(blurClazz, "getBlurryLocation") { chain, config ->
        val original = runCatching { chain.proceed() }.getOrNull()
        rewriteBlurryLocation(config, original)
    }
    hooked += hookBlurMethod(blurClazz, "getBlurryCellLocation") { chain, config ->
        if (config.optBoolean("mock_cell", false)) null else chain.proceed()
    }
    hooked += hookBlurMethod(blurClazz, "getBlurryCellInfos") { chain, config ->
        if (config.optBoolean("mock_cell", false)) emptyList<Any>() else chain.proceed()
    }
    if (hooked > 0) {
        logBlur("[SysLoc] MiuiBlurLocation hooked: $hooked methods on ${blurClazz.name}")
    }
}

/**
 * 对 [clazz] 上名字为 [methodName] 的全部重载挂 Hook；模拟未开启（config 缺失或 active=false）
 * 时一律透传原样（保留 MIUI 自身的隐私降精度行为），开启时由 [replacement] 决定返回值。
 * 返回实际挂载的方法数；方法不存在返回 0（旧版 MIUI 类名差异下属正常形态，不报错）。
 */
private fun LocationHooker.hookBlurMethod(
    clazz: Class<*>,
    methodName: String,
    replacement: (chain: XposedInterface.Chain, config: JSONObject) -> Any?
): Int {
    return try {
        XposedHelpers.hookAllMethods(clazz, methodName) { chain, _ ->
            val config = readConfig()
            if (config == null || !config.optBoolean("active", false)) {
                return@hookAllMethods chain.proceed()
            }
            try {
                replacement(chain, config)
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
 */
private fun LocationHooker.rewriteBlurryLocation(config: JSONObject, original: Any?): Any? {
    try {
        val motion = getCurrentSpoofedMotion("WGS-84") ?: return null
        val altitude = RouteEngine.realisticAltitude(config, effectiveSessionNow(config))
        val accuracy = getJitteredAccuracy()
        val cl = Location::class.java.classLoader
        fun fake(provider: String?): Any? =
            SystemHookUtils.buildFakeLocation(cl, provider ?: LocationManager.FUSED_PROVIDER, motion, altitude, accuracy)

        return when (original) {
            null -> null
            is Location -> fake(original.provider) ?: suppressOnce("buildFakeLocation failed")
            is List<*> -> {
                val template = original.firstOrNull() as? Location
                val newFake = fake(template?.provider)
                if (newFake == null) suppressOnce("buildFakeLocation failed") else ArrayList(listOf(newFake))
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
                    val template = (locationsField.get(original) as? List<*>)?.firstOrNull() as? Location
                    val newFake = fake(template?.provider)
                    if (newFake != null) {
                        locationsField.set(original, ArrayList(listOf(newFake)))
                        original
                    } else suppressOnce("buildFakeLocation failed")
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

/** 伪造失败时绝不回退真实模糊位置；只记一次日志，后续静默返回 null。 */
private fun suppressOnce(reason: String): Any? {
    if (blurSuppressLogged.compareAndSet(false, true)) {
        logBlur("[SysLoc] MiuiBlur getBlurryLocation suppressed ($reason); real blurry location will not pass through")
    }
    return null
}
