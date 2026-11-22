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

package com.vincenthzr.locationspoofer.xposed.utils

import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.xposed.hooks.*
import java.util.concurrent.ConcurrentHashMap
import java.lang.reflect.*
import kotlin.math.*
import io.github.libxposed.api.*

/**
 * Xposed 反射辅助工具类 (Xposed Helpers)
 * 
 * 上下文:
 * LSPosed 等 Xposed 框架提供了底层的 Hook 能力，但在实际开发中，直接操作 Java 反射 (Reflection) 
 * 查找类、方法、修改私有字段的过程极其繁琐，且容易抛出异常。
 * 
 * 作用:
 * 提供一层封装，简化对类、方法、字段的查找和修改操作。
 * 关键部分解释:
 * 1. findAndHookMethod / hookAllMethods: 最核心的 Hook 方法，通过它我们可以拦截目标 App 甚至 Android 系统的任意函数调用。
 * 2. getObjectField / setObjectField: 绕过 Java 的 private 权限控制，强行读取或修改任意对象的私有变量。
 *    这在清除系统原生的 `mIsFromMockProvider` 标志位时起到了决定性作用。
 */


object XposedHelpers {
    lateinit var module: XposedModule

    fun isModuleInitialized(): Boolean = ::module.isInitialized

    // B46-F1：两个缓存都按 ClassLoader 标识键控（见 cacheOwnerKey），两个独立 ClassLoader
    // 加载的同名类互不串缓存，跨 loader 的 Method/Field 不会永久绑定。
    // 注意 ConcurrentHashMap 不允许 null 值——无法缓存"查找失败"（旧代码 fieldCache[key] = null
    // 会在运行期抛 NPE 而非返回 null），这里不缓存未命中，未命中的查找每次重新遍历类层级。
    private val fieldCache = ConcurrentHashMap<String, Field>()
    private val methodCache = ConcurrentHashMap<String, Method>()

    /**
     * B46-F1：缓存键的 owner 段 = 类名 + 该 Class 对象所属 ClassLoader 的标识
     * （identityHashCode + toString 双保险，防 identityHashCode 复用碰撞），
     * bootstrap 加载的类固定记为 "boot"。同名类在不同 loader 下键不同。
     */
    private fun cacheOwnerKey(clazz: Class<*>): String {
        val loader = clazz.classLoader
        return if (loader == null) "${clazz.name}~boot"
        else "${clazz.name}~ldr${System.identityHashCode(loader)}~$loader"
    }

    fun findClass(className: String, classLoader: ClassLoader?): Class<*> {
        return Class.forName(className, false, classLoader ?: ClassLoader.getSystemClassLoader())
    }

    fun findClassIfExists(className: String, classLoader: ClassLoader?): Class<*>? {
        return try {
            findClass(className, classLoader)
        } catch (e: Throwable) {
            null
        }
    }

    private fun findFieldInternal(clazz: Class<*>, fieldName: String): Field? {
        // B46-F1：键含 ClassLoader 标识，同名类跨 loader 不再串缓存；O(1) 精确 get
        val key = "${cacheOwnerKey(clazz)}#$fieldName"
        fieldCache[key]?.let { return it }
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                val f = c.getDeclaredField(fieldName)
                f.isAccessible = true
                fieldCache[key] = f
                return f
            } catch (e: NoSuchFieldException) {
                c = c.superclass
            }
        }
        // 未命中不缓存：ConcurrentHashMap 不收 null，强行存 null 会抛 NPE
        return null
    }

    fun getObjectField(obj: Any, fieldName: String): Any? {
        val field = findFieldInternal(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        return field.get(obj)
    }

    fun getIntField(obj: Any, fieldName: String): Int {
        val field = findFieldInternal(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        return field.getInt(obj)
    }

    fun getStaticObjectField(clazz: Class<*>, fieldName: String): Any? {
        val field = findFieldInternal(clazz, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        return field.get(null)
    }

    fun setObjectField(obj: Any, fieldName: String, value: Any?) {
        val field = findFieldInternal(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        field.set(obj, value)
    }

    fun setIntField(obj: Any, fieldName: String, value: Int) {
        val field = findFieldInternal(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        field.setInt(obj, value)
    }

    fun setDoubleField(obj: Any, fieldName: String, value: Double) {
        val field = findFieldInternal(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        field.setDouble(obj, value)
    }

    fun setBooleanField(obj: Any, fieldName: String, value: Boolean) {
        val field = findFieldInternal(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        field.setBoolean(obj, value)
    }

    fun setLongField(obj: Any, fieldName: String, value: Long) {
        val field = findFieldInternal(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException(fieldName)
        field.setLong(obj, value)
    }

    /**
     * B46-F3/B46-F1：精确缓存键 = loader 键控的 owner + 方法名 + 精确参数类型列表 +
     * instance/static 显式区分符（与 callStaticMethod 的查找前缀一致，修复旧实现
     * buildMethodKey 不带 "#static" 导致静态路径写入的键永远查不中、每次调用重扫
     * declaredMethods 且静态条目落入 callMethod 前缀扫描的问题）。
     */
    private fun buildMethodKey(owner: Class<*>, methodName: String, parameterTypes: Array<Class<*>>, isStatic: Boolean): String {
        val types = parameterTypes.joinToString(",") { it.name }
        val kind = if (isStatic) "#static" else "#instance"
        return "${cacheOwnerKey(owner)}#$methodName#$kind($types)"
    }

    /** 匹配纳入参数可赋值性校验：只选实际能接受这组实参的重载 */
    private fun argsMatch(method: Method, args: Array<out Any?>): Boolean {
        val types = method.parameterTypes
        for (i in types.indices) {
            val arg = args.getOrNull(i)
            val t = types[i]
            if (arg == null) {
                if (t.isPrimitive) return false
                continue
            }
            if (t.isPrimitive) {
                val boxed = when (t) {
                    java.lang.Integer.TYPE -> java.lang.Integer::class.java
                    java.lang.Long.TYPE -> java.lang.Long::class.java
                    java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
                    java.lang.Float.TYPE -> java.lang.Float::class.java
                    java.lang.Double.TYPE -> java.lang.Double::class.java
                    java.lang.Short.TYPE -> java.lang.Short::class.java
                    java.lang.Byte.TYPE -> java.lang.Byte::class.java
                    java.lang.Character.TYPE -> java.lang.Character::class.java
                    else -> t
                }
                if (!boxed.isInstance(arg)) return false
            } else if (!t.isInstance(arg)) {
                return false
            }
        }
        return true
    }

    fun callMethod(obj: Any, methodName: String, vararg args: Any?): Any? {
        // B46-F3：按实参精确类型构造 O(1) 查询键（不再全表前缀扫描）；缓存键绑定
        // loader+类+方法名+精确参数签名+instance/static，同名同 arity 重载交替传不同
        // 实参形态每次都会解析到真正能接受当前实参的重载，不永久错配。
        val argTypes = args.map { arg -> (arg?.javaClass ?: Any::class.java) as Class<*> }.toTypedArray()
        // 快路径：实参精确类型与缓存签名完全一致（最常见路径）
        val exactKey = buildMethodKey(obj.javaClass, methodName, argTypes, isStatic = false)
        methodCache[exactKey]?.let { m ->
            if (argsMatch(m, args)) return m.invoke(obj, *args)
        }
        var resolved: Method? = null
        var owner: Class<*>? = obj.javaClass
        while (owner != null && resolved == null) {
            // 桶键：null 实参宽化成 Any 后与真实签名不同的形状，退化为单键精确 get
            val bucketKey = "${cacheOwnerKey(owner)}#$methodName#instance#${args.size}"
            val bucketed = methodCache[bucketKey]
            if (bucketed != null && argsMatch(bucketed, args)) {
                resolved = bucketed
            } else {
                for (m in owner.declaredMethods) {
                    if (m.name == methodName && m.parameterCount == args.size && argsMatch(m, args)) {
                        m.isAccessible = true
                        resolved = m
                        methodCache[bucketKey] = m
                        break
                    }
                }
            }
            resolved?.let { methodCache[buildMethodKey(obj.javaClass, methodName, argTypes, false)] = it }
            owner = owner.superclass
        }
        val m = resolved ?: throw NoSuchMethodException(methodName)
        return m.invoke(obj, *args)
    }

    fun callStaticMethod(clazz: Class<*>, methodName: String, vararg args: Any?): Any? {
        // B46-F3：静态路径同样按精确键 O(1) 查缓存（键带 "#static" 区分符，与写入端一致，
        // 修复旧实现静态键永远查不中、每次调用重扫 declaredMethods 的问题），并显式限定
        // Modifier.isStatic，instance 条目不会落入静态路径。
        val argTypes = args.map { arg -> (arg?.javaClass ?: Any::class.java) as Class<*> }.toTypedArray()
        // 快路径：实参精确类型与缓存签名完全一致（最常见路径）
        val exactKey = buildMethodKey(clazz, methodName, argTypes, isStatic = true)
        methodCache[exactKey]?.let { m ->
            if (argsMatch(m, args)) return m.invoke(null, *args)
        }
        var resolved: Method? = null
        var c: Class<*>? = clazz
        while (c != null && resolved == null) {
            // 桶键：null 实参宽化成 Any 后与真实签名不同的形状，退化为单键精确 get
            val bucketKey = "${cacheOwnerKey(c)}#$methodName#static#${args.size}"
            val bucketed = methodCache[bucketKey]
            if (bucketed != null && argsMatch(bucketed, args) && Modifier.isStatic(bucketed.modifiers)) {
                resolved = bucketed
            } else {
                for (m in c.declaredMethods) {
                    if (m.name == methodName && m.parameterCount == args.size && Modifier.isStatic(m.modifiers) && argsMatch(m, args)) {
                        m.isAccessible = true
                        resolved = m
                        methodCache[bucketKey] = m
                        break
                    }
                }
            }
            resolved?.let { methodCache[buildMethodKey(clazz, methodName, argTypes, true)] = it }
            c = c.superclass
        }
        val m = resolved ?: throw NoSuchMethodException(methodName)
        return m.invoke(null, *args)
    }

    fun findMethodExact(
        clazz: Class<*>,
        methodName: String,
        vararg parameterTypes: Class<*>
    ): Method {
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                val m = c.getDeclaredMethod(methodName, *parameterTypes)
                m.isAccessible = true
                return m
            } catch (e: NoSuchMethodException) {
                c = c.superclass
            }
        }
        throw NoSuchMethodException(methodName)
    }

    fun newInstance(clazz: Class<*>, vararg args: Any?): Any {
        for (c in clazz.declaredConstructors) {
            if (c.parameterCount == args.size) {
                c.isAccessible = true
                return c.newInstance(*args)
            }
        }
        throw NoSuchMethodException("Constructor for " + clazz.name + " not found")
    }


    /**
     * 现代 Kotlin DSL 语法的 Hook 封装
     */
    inline fun hookMethod(
        className: String,
        classLoader: ClassLoader?,
        methodName: String,
        vararg paramTypes: Any,
        crossinline interceptor: (io.github.libxposed.api.XposedInterface.Chain, Executable) -> Any?
    ) {
        try {
            val clazz = findClass(className, classLoader)
            val paramTypesClass = paramTypes.map {
                when (it) {
                    is Class<*> -> it
                    is String -> findClass(it, clazz.classLoader)
                    else -> throw IllegalArgumentException("Invalid argument type")
                }
            }.toTypedArray()

            val method = findMethodExact(clazz, methodName, *paramTypesClass)
            // B46-F1：统一经 HookSwap.register——热重载收集窗口内只登记不落地，swap 用
            // replaceHook 原子替换到旧 handle 上，消除"摘旧→装新"窗口期的真实定位透传
            HookSwap.register(method, object : io.github.libxposed.api.XposedInterface.Hooker {
                override fun intercept(chain: io.github.libxposed.api.XposedInterface.Chain): Any? {
                    return interceptor(chain, method)
                }
            })
        } catch (e: Throwable) {
            // hookMethod 失败上报 HookStatus（B46-F2/B46-F4）：与 hookAllMethods 的
            // methodHooked/error 记录一致，状态页能看到"这个方法没挂上"而不是静默失败。
            // 同时走 XposedBridge.log——HookStatus 只在调用过 begin() 的系统进程落盘，
            // 跑在目标 App 进程内的 hook 失败只有日志是普适可观测通道（B46-F2）。
            com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus.error("$className#$methodName", e)
            com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus.methodHooked(className, methodName, 0)
            XposedBridge.log("hookMethod failed: $className#$methodName (paramTypes=${paramTypes.joinToString()})")
            XposedBridge.log(e)
        }
    }

    /**
     * 现代 Kotlin DSL 语法的 hookAllMethods 封装
     */
    inline fun hookAllMethods(
        clazz: Class<*>,
        methodName: String,
        crossinline interceptor: (io.github.libxposed.api.XposedInterface.Chain, Executable) -> Any?
    ): List<io.github.libxposed.api.XposedInterface.HookHandle> {
        val handles = mutableListOf<io.github.libxposed.api.XposedInterface.HookHandle>()
        var hooked = 0
        for (method in clazz.declaredMethods) {
            if (method.name == methodName && !Modifier.isAbstract(method.modifiers)) {
                try {
                    // B46-F1：经 HookSwap.register（见 hookMethod 注释）
                    val handle = HookSwap.register(method,
                        object : io.github.libxposed.api.XposedInterface.Hooker {
                            override fun intercept(chain: io.github.libxposed.api.XposedInterface.Chain): Any? {
                                return interceptor(chain, method)
                            }
                        })
                    handles.add(handle)
                    hooked++
                } catch (e: Throwable) {
                    com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus.error("${clazz.name}#$methodName", e)
                }
            }
        }
        // 记进 Hook 状态报告：0 表示这个系统版本上该类没有这个方法（方法被改名或挪走了）
        com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus.methodHooked(clazz.name, methodName, hooked)
        return handles
    }

    inline fun hookAllConstructors(
        clazz: Class<*>,
        crossinline interceptor: (io.github.libxposed.api.XposedInterface.Chain, Executable) -> Any?
    ) {
        var hooked = 0
        for (constructor in clazz.declaredConstructors) {
            try {
                // B46-F1：经 HookSwap.register（见 hookMethod 注释）
                HookSwap.register(constructor,
                    object : io.github.libxposed.api.XposedInterface.Hooker {
                        override fun intercept(chain: io.github.libxposed.api.XposedInterface.Chain): Any? {
                            return interceptor(chain, constructor)
                        }
                    })
                hooked++
            } catch (e: Throwable) {
                // 不再静默（B46-F4）：与 hookAllMethods/hookMethod 一致接入诊断与日志
                com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus.error("${clazz.name}#<init>", e)
                XposedBridge.log("hookAllConstructors failed: ${clazz.name}#<init>(...) [${e.javaClass.simpleName}: ${e.message}]")
                XposedBridge.log(e)
            }
        }
        // 记进 Hook 状态报告：0 表示该类没有可 hook 的构造器（类被混淆/改写）
        com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus.methodHooked(clazz.name, "<init>", hooked)
    }
}

object XposedBridge {
    private val openCellLogLastTimes = ConcurrentHashMap<String, Long>()

    fun log(msg: String) {
        try {
            android.util.Log.i("LocationSpoofer", msg)
        } catch (_: Throwable) {}
        try {
            if (XposedHelpers.isModuleInitialized()) {
                XposedHelpers.module.log(android.util.Log.INFO, "LocationSpoofer", msg)
            }
        } catch (_: Throwable) {}
    }
    fun logOpenCellId(msg: String) {
        log(msg)
    }
    fun logOpenCellId(msg: String, t: Throwable) {
        try {
            android.util.Log.e("LocationSpoofer", msg, t)
        } catch (_: Throwable) {}
    }
    fun logOpenCellIdEvery(key: String, msg: String, intervalMs: Long = 5_000L) {
        val now = System.currentTimeMillis()
        val last = openCellLogLastTimes[key] ?: 0L
        if (now - last > intervalMs) {
            openCellLogLastTimes[key] = now
            try {
                android.util.Log.i("LocationSpoofer", "[$key] $msg")
            } catch (_: Throwable) {}
        }
    }
    fun log(t: Throwable) {
        try {
            android.util.Log.e("LocationSpoofer", "Exception", t)
        } catch (_: Throwable) {}
        try {
            if (XposedHelpers.isModuleInitialized()) {
                XposedHelpers.module.log(android.util.Log.ERROR, "LocationSpoofer", t.message ?: "Exception", t)
            }
        } catch (_: Throwable) {}
    }
}

