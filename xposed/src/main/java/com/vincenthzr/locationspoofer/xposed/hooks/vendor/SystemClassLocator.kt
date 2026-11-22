package com.vincenthzr.locationspoofer.xposed.hooks.vendor

import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers

/**
 * 系统服务实现类的统一查找：按 [VendorRegistry.classCandidates]（当前适配器候选 → AOSP 基线候选）逐层查找。
 *
 * Android 12 起 Wi-Fi、Connectivity、蓝牙等服务搬进了 APEX 模块，运行在独立的 ClassLoader 里，
 * system_server 的默认 ClassLoader 加载不到——真正找到它们的往往是后面几层兜底（相关线程的
 * contextClassLoader、LocalServices 里已注册的实例、ServiceManager 缓存、ApplicationLoaders、APEX jar）。
 * 这些兜底层同样只使用适配器给出的候选类名，所以适配器里填的定制类名在 APEX 服务上一样生效。
 *
 * 每次查找的结果（在哪一层找到、找到的类名，或者没找到）都会记进 [HookStatus]。
 */
object SystemClassLocator {

    /**
     * 未命中重试的指数退避（B43-F4）：连续未命中时跳过 getAllStackTraces/deepScan 重层，
     * 数分钟后再试一次——system_server 里服务要么早已存在，要么要等很久才起，
     * 每秒全量扫描是纯浪费 CPU。
     */
    private val lastMissAt = java.util.concurrent.ConcurrentHashMap<SystemComponent, Long>()
    private val missBackoffSec = java.util.concurrent.ConcurrentHashMap<SystemComponent, Int>()

    /**
     * locate() 结果缓存（B43-F4）：同进程内系统服务实现类不会更换（[VendorRegistry.active] 是
     * 进程级 lazy 单例、候选清单固定，各调用点对同一 component 传参恒定），按 component 缓存
     * 找到的 Class 后，后续 locate 调用不再重复任何逐层扫描（含 getAllStackTraces 与 deepScan 重层）。
     */
    private val cachedResult = java.util.concurrent.ConcurrentHashMap<SystemComponent, Class<*>>()

    /** 已执行的全量重层扫描次数（每轮未命中 +1，命中即清零）——超过上限后只保留第 1 层查找 */
    private val missAttempts = java.util.concurrent.ConcurrentHashMap<SystemComponent, Int>()

    /** 上限提示日志的一次性门（竞争胜利者才输出；命中复位允许退避复位后再次提示） */
    private val exhaustedLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<SystemComponent>()

    /** 全量重层扫描尝试上限：达到后 APEX 兜底交给 publishBinderService / addService 注册入口 hook 捕获 */
    private const val MAX_FULL_SCAN_ATTEMPTS = 8

    /** 未命中退避上限（秒） */
    private const val MAX_BACKOFF_SEC = 300

    /** 未命中冷却是否已过；未过则直接返回 null（调用方稍后由轮询再试） */
    private fun cooledDown(component: SystemComponent): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastMissAt[component] ?: return true
        val backoff = (missBackoffSec[component] ?: 1).coerceIn(1, MAX_BACKOFF_SEC)
        return now - last >= backoff * 1_000L
    }

    private fun recordMiss(component: SystemComponent) {
        val now = android.os.SystemClock.elapsedRealtime()
        // 指数退避：1s → 2s → 4s → … → 300s 封顶（merge 原子递增，并发未命中不丢步）；
        // 同时累计全量扫描次数，超过上限后不再重层扫描
        missBackoffSec.merge(component, 1) { prev, _ -> (prev * 2).coerceAtMost(MAX_BACKOFF_SEC) }
        missAttempts.merge(component, 1, Int::plus)
        lastMissAt[component] = now
    }

    private fun recordHit(component: SystemComponent) {
        lastMissAt.remove(component)
        missBackoffSec.remove(component)
        missAttempts.remove(component)
        exhaustedLogged.remove(component)
    }

    /**
     * @param extraLoaders 在默认 ClassLoader 之后优先尝试的 ClassLoader（如已找到的 WifiServiceImpl 所在的 APEX ClassLoader）
     * @param threadKeywords 线程名包含任一关键字时，扫描它的 contextClassLoader（APEX 服务常挂在专属 Handler 线程上）
     * @param serviceNames ServiceManager 里的服务名，从已注册实例的 ClassLoader 里找
     * @param deepScan 是否扫描 LocalServices 与 ApplicationLoaders 里的全部 ClassLoader（开销较大，只给确实在 APEX 里的服务用）
     * @param apexJars 上面都找不到时，直接用这些 APEX jar 新建 ClassLoader 加载
     */
    fun locate(
        component: SystemComponent,
        classLoader: ClassLoader,
        extraLoaders: List<ClassLoader?> = emptyList(),
        threadKeywords: List<String> = emptyList(),
        serviceNames: List<String> = emptyList(),
        deepScan: Boolean = false,
        apexJars: List<String> = emptyList(),
    ): Class<*>? {
        // 0. 命中缓存直接返回：system_server 内类不会被更换，按 component 缓存后重复 locate
        //    不再产生任何扫描与日志（同一 component 的各调用点传参恒定，缓存不会串味）
        cachedResult[component]?.let { return it }

        val names = VendorRegistry.classCandidates(component)
        fun find(cl: ClassLoader?): Class<*>? = names.firstNotNullOfOrNull { XposedHelpers.findClassIfExists(it, cl) }
        fun found(clazz: Class<*>, source: String): Class<*> {
            XposedBridge.log("[Vendor] $component -> ${clazz.name} (vendor=${VendorRegistry.active.id}, via $source)")
            HookStatus.classFound(component, clazz, source)
            recordHit(component)
            cachedResult[component] = clazz
            return clazz
        }

        // 0.1 指数退避 + 尝试上限：最近未命中且冷却未过时跳过本轮全量扫描（thread/deepScan 层开销大），
        //     连续失败达到 [MAX_FULL_SCAN_ATTEMPTS] 次后，全量重层永久停用（APEX 服务改由
        //     publishBinderService / addService 注册入口 hook 与 ServiceManager 缓存兜底捕获）
        val inBackoff = !cooledDown(component)
        val attempts = missAttempts[component] ?: 0
        val exhausted = attempts >= MAX_FULL_SCAN_ATTEMPTS
        if (exhausted && exhaustedLogged.add(component)) {
            // 到达上限时只提示一次（putIfAbsent/add 语义保证并发竞争下只有一个胜利者）：
            // 短路路径不走 recordMiss，计数停在 [MAX_FULL_SCAN_ATTEMPTS, +∞)，行为不再变化
            XposedBridge.log("[Vendor] $component full-scan budget exhausted, remaining layers disabled " +
                "(waiting for publishBinderService/addService capture)")
        }

        // 1. 默认 ClassLoader 与调用方指定的 ClassLoader
        for (cl in listOf(classLoader) + extraLoaders) {
            find(cl)?.let { return found(it, "classLoader") }
        }
        if (inBackoff || exhausted) {
            return null
        }

        // 2. 相关线程的 contextClassLoader
        if (threadKeywords.isNotEmpty()) {
            try {
                for (t in Thread.getAllStackTraces().keys) {
                    if (threadKeywords.none { t.name.contains(it, ignoreCase = true) }) continue
                    val cl = t.contextClassLoader ?: continue
                    find(cl)?.let { return found(it, "thread:${t.name}") }
                }
            } catch (t: Throwable) {
                XposedBridge.log("[Vendor] $component thread scan error: $t")
            }
        }

        // 3. ServiceManager 缓存里已注册实例的 ClassLoader
        if (serviceNames.isNotEmpty()) {
            try {
                val sm = XposedHelpers.findClassIfExists("android.os.ServiceManager", classLoader)
                val cache = sm?.let { XposedHelpers.getStaticObjectField(it, "sCache") as? Map<*, *> }
                cache?.forEach { (name, service) ->
                    if (name !in serviceNames) return@forEach
                    val cl = service?.javaClass?.classLoader ?: return@forEach
                    find(cl)?.let { return found(it, "ServiceManager[$name]") }
                }
            } catch (t: Throwable) {
                XposedBridge.log("[Vendor] $component ServiceManager scan error: $t")
            }
        }

        if (deepScan) {
            // 4. LocalServices 里登记的所有本地服务（键和值的 ClassLoader 都试）
            try {
                val ls = XposedHelpers.findClassIfExists("com.android.server.LocalServices", classLoader)
                val objects = ls?.let { XposedHelpers.getStaticObjectField(it, "sLocalServiceObjects") as? Map<*, *> }
                objects?.forEach { (key, service) ->
                    for (cl in listOf((key as? Class<*>)?.classLoader, service?.javaClass?.classLoader)) {
                        if (cl == null) continue
                        find(cl)?.let { return found(it, "LocalServices") }
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("[Vendor] $component LocalServices scan error: $t")
            }

            // 5. ApplicationLoaders 缓存的全部 ClassLoader
            try {
                val loadersClass = Class.forName("android.app.ApplicationLoaders")
                val instance = loadersClass.getMethod("getDefault").invoke(null)
                for (field in loadersClass.declaredFields) {
                    if (!Map::class.java.isAssignableFrom(field.type)) continue
                    field.isAccessible = true
                    val map = field.get(instance) as? Map<*, *> ?: continue
                    for (cl in map.values) {
                        if (cl !is ClassLoader) continue
                        find(cl)?.let { return found(it, "ApplicationLoaders") }
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("[Vendor] $component ApplicationLoaders scan error: $t")
            }
        }

        // 6. 直接从 APEX jar 加载
        for (path in apexJars) {
            if (!java.io.File(path).exists()) continue
            try {
                find(dalvik.system.PathClassLoader(path, classLoader))?.let { return found(it, "apex:$path") }
            } catch (t: Throwable) {
                XposedBridge.log("[Vendor] $component load $path failed: $t")
            }
        }

        // 全量扫描跑完仍未命中：计一次失败（累计进尝试上限），并进入下一轮指数退避
        XposedBridge.log("[Vendor] $component not found, candidates=$names")
        HookStatus.classMissing(component)
        recordMiss(component)
        return null
    }
}
