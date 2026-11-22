package com.vincenthzr.locationspoofer.xposed.hooks

import android.os.Bundle
import com.vincenthzr.locationspoofer.utils.SpoofedMotion
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers
import java.util.Collections
import kotlin.math.abs

/**
 * 位置对象的"按接收方改写"工具。
 *
 * 系统定位服务把同一个 Location / LocationResult 对象交给所有订阅者（还会存成"最后已知位置"），
 * 所以绝不能就地改写：要给目标 App 的那一份换成独立的伪造副本，其余订阅者拿到的仍是原对象。
 *
 * 心跳每秒注入系统 GPS provider 的伪造定位带一个 extras 标记（[INJECTED_FIX_EXTRA]），
 * 非目标 App、"最后已知位置"缓存据此把它过滤掉；给目标 App 的副本会去掉这个标记。
 *
 * fail-closed：伪造链路上任何一环失败（拷贝构造不存在、deepCopy 拿不到、create 失败等）
 * 都不得把真实 Location/LocationResult 静默放行给目标 App——一律构造全新伪造对象顶上
 * （[SystemHookUtils.buildFakeLocation]），连全新构造都失败时把该参数槽位置为 null
 * （抑制本次投递：GetCurrentLocationTransport 收到 onLocation(null)、PendingIntent 缺 extra）
 * 并 [XposedBridge.log] 留痕。
 */
internal object LocationCopies {

    const val INJECTED_FIX_EXTRA = "com.lili679280.locationspoofer.injected"

    private fun isLocation(obj: Any?): Boolean =
        obj != null && LocationHooker.hasTypeByName(obj.javaClass, "android.location.Location")

    private fun isLocationResult(obj: Any?): Boolean =
        obj != null && obj.javaClass.name.endsWith("LocationResult")

    /** 给心跳注入的伪造定位打上标记 */
    fun markInjected(location: Any) {
        runCatching {
            val extras = XposedHelpers.callMethod(location, "getExtras") as? Bundle ?: Bundle()
            extras.putBoolean(INJECTED_FIX_EXTRA, true)
            XposedHelpers.callMethod(location, "setExtras", extras)
        }
    }

    private fun locationIsInjected(location: Any): Boolean = runCatching {
        (XposedHelpers.callMethod(location, "getExtras") as? Bundle)?.getBoolean(INJECTED_FIX_EXTRA, false) == true
    }.getOrDefault(false)

    private fun locationsOf(obj: Any?): List<Any> = when {
        obj == null -> emptyList()
        isLocation(obj) -> listOf(obj)
        isLocationResult(obj) -> runCatching { XposedHelpers.callMethod(obj, "asList") as? List<*> }
            .getOrNull()?.filterNotNull()?.filter(::isLocation).orEmpty()
        obj is List<*> -> obj.filterNotNull().filter(::isLocation)
        else -> emptyList()
    }

    /** 参数（或返回值）里有没有心跳注入的伪造定位 */
    fun containsInjected(values: List<Any?>): Boolean = values.any { v -> locationsOf(v).any(::locationIsInjected) }

    fun isInjected(value: Any?): Boolean = locationsOf(value).any(::locationIsInjected)

    /**
     * Location 的独立副本（Location(Location) 拷贝构造，extras 也会复制）。
     *
     * 本函数保持"失败即抛"的契约：copyLocation 的语义是"原样复刻"，调用方里有拿它复制最近
     * 真实定位缓存的地方（lastRealFixes / onReportLocation），失败时绝不能偷换成伪造对象。
     * 伪造路径（[fakeArgs] 一侧）的 fail-closed 由 [fakeSlot] 负责。
     */
    fun copyLocation(location: Any): Any = location.javaClass.getConstructor(location.javaClass).newInstance(location)

    private fun fakeCopy(location: Any, motion: SpoofedMotion, altitude: Double, accuracy: Float): Any {
        val copy = copyLocation(location)
        runCatching { (XposedHelpers.callMethod(copy, "getExtras") as? Bundle)?.remove(INJECTED_FIX_EXTRA) }
        SystemHookUtils.applyFakeLocationFields(copy, motion, altitude, accuracy)
        return copy
    }

    // ---- fail-closed 兜底：拷贝/重建失败时造全新伪造对象，再不行就抑制本次投递并留痕 ----

    private val lastLogTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 与 SystemHookUtils.logWhitelistMatch 同款 5 秒节流：心跳每秒投递，失败时不能把日志刷满 */
    private fun logThrottled(key: String, msg: String) {
        val now = System.currentTimeMillis()
        val last = lastLogTimes[key] ?: 0L
        if (now - last > 5_000L) {
            lastLogTimes[key] = now
            XposedBridge.log(msg)
        }
    }

    /** 读模板的 provider 名（fresh Location 构造要带 provider），读不到按 GPS 处理 */
    private fun providerOf(template: Any): String =
        runCatching { XposedHelpers.callMethod(template, "getProvider") as? String }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "gps"

    /** 构造一个全新的伪造 Location（extras 是新建 Bundle，天然不带 INJECTED_FIX_EXTRA 标记） */
    private fun freshFakeLocation(template: Any, motion: SpoofedMotion, altitude: Double, accuracy: Float): Any? =
        SystemHookUtils.buildFakeLocation(
            template.javaClass.classLoader ?: ClassLoader.getSystemClassLoader(),
            providerOf(template),
            motion,
            altitude,
            accuracy
        )

    /** 校验改写真的落上了（applyFakeLocationFields 内部吞掉一切反射异常，反射链断掉时会静默跳过） */
    private fun rewrittenAsExpected(loc: Any, motion: SpoofedMotion): Boolean =
        runCatching { XposedHelpers.callMethod(loc, "getLatitude") as? Double }
            .getOrNull()?.let { abs(it - motion.lat) < 1e-6 } ?: false

    /** copyLocation 失败后的兜底：造全新伪造 Location；造不出就把槽位置 null（抑制本次投递） */
    private fun freshOrSuppress(template: Any, motion: SpoofedMotion, altitude: Double, accuracy: Float): Any? {
        val fresh = runCatching { freshFakeLocation(template, motion, altitude, accuracy) }.getOrNull()
        if (fresh != null) return fresh
        logThrottled(
            "suppress:${template.javaClass.name}",
            "[LocCopies] fresh fake location unavailable (${template.javaClass.name}), suppressing this delivery (fail-closed)"
        )
        return null
    }

    /**
     * 单个 Location 的伪造槽位（fail-closed）：copyLocation 失败（OEM/混淆变体没有
     * Location(Location) 拷贝构造等）或改写没落上时，构造全新伪造 Location 顶上；
     * 连全新构造也失败返回 null 占位。绝不返回模板原对象——那等于把真实定位放给目标 App。
     */
    private fun fakeSlot(template: Any, motion: SpoofedMotion, altitude: Double, accuracy: Float): Any? =
        try {
            val copy = fakeCopy(template, motion, altitude, accuracy)
            if (rewrittenAsExpected(copy, motion)) {
                copy
            } else {
                logThrottled(
                    "copyVerify:${template.javaClass.name}",
                    "[LocCopies] fake copy rewrite not applied (${template.javaClass.name}), fail-closed to fresh fake location"
                )
                freshOrSuppress(template, motion, altitude, accuracy)
            }
        } catch (t: Throwable) {
            logThrottled(
                "copy:${template.javaClass.name}",
                "[LocCopies] copyLocation failed (${template.javaClass.name}), fail-closed to fresh fake location: $t"
            )
            freshOrSuppress(template, motion, altitude, accuracy)
        }

    /** 全新伪造 LocationResult：按模板成员数造 fresh Location，create 失败退 wrap；模板读不出成员就造单个 gps 定位 */
    private fun freshFakeResult(template: Any, motion: SpoofedMotion, altitude: Double, accuracy: Float): Any? {
        val loader = template.javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
        val templates = locationsOf(template)
        val copies = if (templates.isNotEmpty()) {
            templates.mapNotNull { freshFakeLocation(it, motion, altitude, accuracy) }
        } else {
            listOfNotNull(SystemHookUtils.buildFakeLocation(loader, "gps", motion, altitude, accuracy))
        }
        if (copies.isEmpty()) return null
        return runCatching { XposedHelpers.callStaticMethod(template.javaClass, "create", copies) }.getOrNull()
            ?: runCatching { XposedHelpers.callStaticMethod(template.javaClass, "wrap", copies) }.getOrNull()
    }

    /**
     * LocationResult 的伪造副本：先整体拷贝，再改拷贝里的每个 Location，改写结果可验证才采用；
     * 否则按成员各自 fail-closed 重建（create 失败再造全新 LocationResult），全链路失败返回 null
     * （抑制本次投递）。绝不返回原 result——那等于把真实定位放给目标 App。
     */
    private fun fakeResultCopy(result: Any, motion: SpoofedMotion, altitude: Double, accuracy: Float): Any? {
        val deep = runCatching { XposedHelpers.callMethod(result, "deepCopy") }.getOrNull()
        if (deep != null && isLocationResult(deep)) {
            val deepLocs = locationsOf(deep)
            if (deepLocs.isNotEmpty()) {
                deepLocs.forEach { loc ->
                    runCatching { (XposedHelpers.callMethod(loc, "getExtras") as? Bundle)?.remove(INJECTED_FIX_EXTRA) }
                    SystemHookUtils.applyFakeLocationFields(loc, motion, altitude, accuracy)
                }
                if (rewrittenAsExpected(deepLocs.last(), motion)) return deep
                logThrottled(
                    "deepVerify:${result.javaClass.name}",
                    "[LocCopies] deepCopy rewrite not applied (${result.javaClass.name}), fail-closed to rebuild"
                )
            }
        }
        // deepCopy 不可用 / 改写没落上：按成员重建（每个成员各自 fail-closed，类型语义保持）
        val copies = locationsOf(result).map { fakeSlot(it, motion, altitude, accuracy) }.filterNotNull()
        if (copies.isNotEmpty()) {
            runCatching { XposedHelpers.callStaticMethod(result.javaClass, "create", copies) }.getOrNull()
                ?.let { return it }
        }
        // create 失败或成员全灭：全新伪造 LocationResult（create → wrap）
        val fresh = freshFakeResult(result, motion, altitude, accuracy)
        if (fresh != null) return fresh
        logThrottled(
            "suppressResult:${result.javaClass.name}",
            "[LocCopies] cannot build fake LocationResult (${result.javaClass.name}), suppressing this delivery (fail-closed)"
        )
        return null
    }

    /**
     * 把参数里出现的所有位置（单个 Location、List<Location>、LocationResult）替换成伪造副本，
     * 返回新的参数数组；原对象不动，其他订阅者不受影响。
     *
     * fail-closed：任何一层伪造失败都构造全新伪造对象顶上，实在不行把该槽位置为 null（抑制本次
     * 投递）并 [XposedBridge.log] 留痕——绝不把真实 Location/LocationResult 放行给目标 App。
     * 仅非位置参数（provider 名、回调、IRemoteCallback 等）在意外异常时原样放行；
     * 位置属性判定本身再失败，按"位置槽位"处理（宁可多抑制，不可放真实对象）。
     */
    fun fakeArgs(args: List<Any?>, motion: SpoofedMotion, altitude: Double, accuracy: Float): Array<Any?> =
        args.map { arg ->
            runCatching {
                when {
                    arg == null -> null
                    isLocation(arg) -> fakeSlot(arg, motion, altitude, accuracy)
                    isLocationResult(arg) -> fakeResultCopy(arg, motion, altitude, accuracy)
                    arg is List<*> && arg.isNotEmpty() && arg.all(::isLocation) ->
                        // 单个槽位伪造失败就丢弃该元素（丢弃比塞 null 进 List<Location> 安全，
                        // App 遍历 null 元素会 NPE）；留下的一律是伪造副本
                        rebuildList(arg) { fakeSlot(it!!, motion, altitude, accuracy) }
                    else -> arg
                }
            }.getOrElse { t ->
                // 位置属性判定本身再抛错（极端情况）也按"位置槽位"处理：宁可抑制，不可放行真实对象
                val locationLike = runCatching { arg == null || isLocation(arg) || isLocationResult(arg) || arg is List<*> }
                    .getOrDefault(true)
                if (locationLike) {
                    logThrottled(
                        "outer:${arg?.javaClass?.name}",
                        "[LocCopies] unexpected failure faking ${arg?.javaClass?.name}, suppressing slot (fail-closed): $t"
                    )
                    null
                } else {
                    arg
                }
            }
        }.toTypedArray()

    /**
     * 按原 List 的具体类型/不可变语义重建元素映射后的新 List（B38-F10）：
     * - 伪造失败的槽位（transform 返回 null）直接丢弃，不进结果 List（与 mapNotNull 语义一致，
     *   丢弃比塞 null 进 List<Location> 安全——App 遍历 null 元素会 NPE）；留下的一律是伪造副本；
     * - 原具体类有公开的 Collection 拷贝构造 → 用它重建（保留原具体类型，如 CopyOnWriteArrayList）；
     * - 原类不可用（Arrays$ArrayList 固定大小、Collections$UnmodifiableList 等）且原 List 只读
     *   → 组装进中间 ArrayList 后包 [Collections.unmodifiableList]，保持只读语义；
     * - 仅原 List 本就可变（实现 RandomAccess/mutable 接口）才返回 ArrayList。
     * 反射全程失败时退回上面的只读语义路径，绝不返回原 List。
     */
    private fun rebuildList(original: List<*>, transform: Function1<Any?, Any?>): List<Any?> {
        val mapped = ArrayList<Any?>(original.size)
        for (element in original) transform(element)?.let { mapped.add(it) }
        val copyCtor = runCatching { original.javaClass.getConstructor(Collection::class.java) }.getOrNull()
        if (copyCtor != null) {
            val rebuilt = runCatching { copyCtor.newInstance(mapped) as List<*> }.getOrNull()
            if (rebuilt != null) return rebuilt
        }
        val mutableOriginal = original is java.util.RandomAccess ||
            original is java.util.Deque<*> || original is java.util.Queue<*>
        return if (mutableOriginal) {
            mapped
        } else {
            Collections.unmodifiableList(mapped)
        }
    }
}
