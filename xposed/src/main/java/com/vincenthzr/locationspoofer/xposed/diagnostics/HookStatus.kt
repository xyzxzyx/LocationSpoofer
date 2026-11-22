package com.vincenthzr.locationspoofer.xposed.diagnostics

import com.vincenthzr.locationspoofer.vendor.HookStatusFiles
import com.vincenthzr.locationspoofer.vendor.VendorProfile
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemProcess
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.VendorRegistry
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * 全局方案的 Hook 运行状态报告：每个系统进程把"选中了哪个适配器、每个组件在哪一层找到了哪个类、
 * 各方法实际挂上了几个重载、部署过程中的异常"写成一份 JSON，App 通过 root 读取后显示在
 * "运行模式与适配 → Hook 运行状态"页。适配新系统、排查用户反馈时不必再让用户导出完整 logcat。
 *
 * 只有调用过 [begin] 的进程（全局方案下的 system_server / com.android.phone / com.android.bluetooth）才会落盘；
 * 其它进程里的记录调用只是写内存，开销可以忽略。写文件在后台线程里合并执行，不阻塞 Hook 部署。
 */
object HookStatus {

    const val FORMAT_VERSION = 1
    val generationId: String = java.util.UUID.randomUUID().toString()
    @Volatile private var hotReload = false
    @Volatile private var closed = false
    fun markHotReload() { hotReload = true }
    @Synchronized fun close() {
        closed = true
        if (writerDelegate.isInitialized()) writer.shutdownNow()
    }

    /** 各进程报告的落盘位置，与 App 端共用（见 core-geo 的 HookStatusFiles） */
    fun reportPaths(process: SystemProcess): List<String> = HookStatusFiles.paths(process.name)

    private data class Located(val className: String, val source: String, val time: Long)

    @Volatile private var process: SystemProcess? = null
    private val located = ConcurrentHashMap<SystemComponent, Located>()
    private val missing = ConcurrentHashMap.newKeySet<SystemComponent>()
    private val methods = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()
    private val linked = ConcurrentHashMap<SystemComponent, MutableSet<String>>()
    private val errors = java.util.Collections.synchronizedList(ArrayList<String>())

    // 普通 App 进程里 hookAllMethods 也会调到这里，写线程只在真正需要落盘的系统进程里创建
    private val writerDelegate = lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "LocationSpoofer-HookStatus").apply { isDaemon = true }
        }
    }
    private val writer by writerDelegate
    private val writePending = AtomicBoolean(false)

    /** 在系统进程开始部署 Hook 时调用，之后的记录才会落盘 */
    fun begin(process: SystemProcess) {
        this.process = process
        scheduleWrite()
    }

    fun classFound(component: SystemComponent, clazz: Class<*>, source: String) {
        missing.remove(component)
        located[component] = Located(clazz.name, source, System.currentTimeMillis())
        scheduleWrite()
    }

    /** 查找失败只在还没找到过时记为缺失——服务稍后通过 addService / 轮询被捕获时会被 [classFound] 覆盖 */
    fun classMissing(component: SystemComponent) {
        if (!located.containsKey(component)) missing.add(component)
        scheduleWrite()
    }

    /** 由 XposedHelpers.hookAllMethods 调用：某个类的某个方法名实际挂上了几个重载（0 表示该版本上没有这个方法） */
    fun methodHooked(className: String, methodName: String, count: Int) {
        methods.getOrPut(className) { ConcurrentHashMap() }.merge(methodName, count) { a, b -> maxOf(a, b) }
        if (process != null) scheduleWrite()
    }

    /**
     * 把运行期发现的"不在候选名单里的实际被 Hook 类"归到某个组件名下（ServiceManager 捕获的
     * OEM 子类、从实例字段挖出来的派发对象等）。组件卡片按候选类 + 定位类 + 这里登记的类
     * 合并方法记录——否则 hooks 明明挂在别名的类上，状态页却显示"未挂上方法"
     * （HyperOS 4.0.5 真机实证：GNSS 扇出 hook 挂在 GnssStatusProvider 上，
     * 卡片却只看 GnssManagerService 名下的记录）。
     */
    fun linkClassToComponent(component: SystemComponent, className: String) {
        linked.getOrPut(component) { ConcurrentHashMap.newKeySet() }.add(className)
        scheduleWrite()
    }

    @Volatile private var configPath: String? = null
    @Volatile private var configModified = 0L

    /** 当前配置来源与发布时刻，用于确认各系统进程是否收到了框架更新。 */
    fun configLoaded(path: String, modified: Long) {
        if (path == configPath && modified == configModified) return
        configPath = path
        configModified = modified
        scheduleWrite()
    }

    fun error(where: String, t: Throwable) {
        synchronized(errors) {
            if (errors.size < 20) errors += "$where: ${t.javaClass.simpleName}: ${t.message}"
        }
        scheduleWrite()
    }

    @Synchronized private fun scheduleWrite() {
        if (closed || process == null) return
        if (!writePending.compareAndSet(false, true)) return
        writer.schedule({
            writePending.set(false)
            write()
        }, 1500, TimeUnit.MILLISECONDS)
    }

    private fun write() {
        val proc = process ?: return
        val json = try {
            toJson(proc)
        } catch (t: Throwable) {
            return
        }
        for (path in reportPaths(proc)) {
            // B37-F3：把 tmp 引用提到 try 外，catch 分支才能清掉半途写入的残留
            var pending: File? = null
            try {
                val file = File(path)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                pending = tmp
                tmp.writeText(json.toString())
                // 收紧为 owner-only（B37-F3）：root 读取不需要 world-readable，
                // 组/其他可读会把 hook 状态细节暴露给其他 App。注意单独
                // setReadable(true, true) 达不到目的：libcore 的 setPermission0
                // 只在现有 mode 上做 |=/&~（enable=true 只加位），清不掉
                // writeText 默认 0666&~umask 留下的组/其他读位；
                // 先全清读写位再置回 owner 位，整体重设为 0600。
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
                if (tmp.renameTo(file)) {
                    // B33-F1：写定后清理其余回退路径上的旧代次报告。双路径下 App 读端
                    // 对候选路径短路取第一份可读报告，之前的写曾退到第二条路径时，旧报告
                    // 会残留在死路径上，首选路径恢复后又被持续读到（同开机内 isStale 拦不住）。
                    // 删除失败静默忽略，不影响本次写结果。
                    for (stale in HookStatusFiles.stalePaths(proc.name, path)) {
                        runCatching { File(stale).delete() }
                    }
                    return
                }
                // rename 失败删除 tmp 残留（同目录下堆积 .tmp 文件）
                tmp.delete()
            } catch (_: Throwable) {
                // 该目录不可写，尝试下一个位置；best-effort 清掉半途写入的 tmp 残留
                pending?.delete()
            }
        }
    }

    private fun toJson(proc: SystemProcess): JSONObject {
        val profile = VendorProfile.current
        val active = VendorRegistry.active
        val components = JSONArray()
        for (component in SystemComponent.entries.filter { it.process == proc }) {
            val loc = located[component]
            components.put(JSONObject().apply {
                put("name", component.name)
                put("found", loc != null)
                // 查找过但没找到，区别于"还没轮到查找"（例如服务稍后才注册）
                put("searched", loc != null || component in missing)
                if (loc != null) {
                    put("class", loc.className)
                    put("source", loc.source)
                }
                // 方法记录合并口径：定位类 + 该组件全部候选类 + linkClassToComponent 登记的运行期发现类。
                // hooks 可能在候选列表后段的类上成功（定位类只是第一个找到的候选），只看定位类会把
                // 实际已挂载的组件误显示为"未挂上方法"
                val mergedMethods = LinkedHashMap<String, Int>()
                val classKeys = LinkedHashSet<String>()
                loc?.className?.let { classKeys.add(it) }
                classKeys.addAll(VendorRegistry.classCandidates(component))
                linked[component]?.let { classKeys.addAll(it) }
                for (className in classKeys) {
                    for ((methodName, count) in methods[className].orEmpty()) {
                        mergedMethods.merge(methodName, count) { a, b -> maxOf(a, b) }
                    }
                }
                if (loc != null) {
                    put("methods", JSONObject(mergedMethods.toSortedMap() as Map<*, *>))
                }
            })
        }
        return JSONObject().apply {
            put("format", FORMAT_VERSION)
            put("generation", generationId)
            put("load_kind", if (hotReload) "hot-reload" else "initial")
            put("pid", android.os.Process.myPid())
            put("process", proc.name)
            put("updated_at", System.currentTimeMillis())
            put("vendor", JSONObject().apply {
                put("id", active.id)
                put("family", active.family.name)
            })
            configPath?.let { put("config", JSONObject().put("path", it).put("modified", configModified)) }
            put("system", profile.systemLabel)
            put("model", profile.model)
            put("components", components)
            put("errors", JSONArray(synchronized(errors) { errors.toList() }))
        }
    }
}
