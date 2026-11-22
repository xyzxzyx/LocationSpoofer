package com.vincenthzr.locationspoofer.xposed.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

/**
 * B46-F1/B46-F3 修复的验证基准：
 * 1. 同 arity 重载交替传不同实参形态，每次都解析到真正能接受当前实参的重载
 *    （AOSP LocationResult create(List)/create(Location...)/wrap(List)/wrap(Location...)
 *    的镜像，见 refs/17.0.0/aosp/location/java/android/location/LocationResult.java:64/77/91/101）；
 * 2. 两个独立 ClassLoader 加载同名类时，methodCache/fieldCache 互不串用，
 *    跨 loader 的 Method/Field 不会被永久绑定。
 *
 * 注：vararg 方法按反射 parameterCount=1（数组参数）参与匹配，多实参展开不在本 helper
 * 契约内（与修复前一致），故 wrap(Location...)/create(Location...) 用数组形态驱动。
 */
class XposedHelpersMethodCacheTest {

    /**
     * 子优先 ClassLoader：本项目包内的类在每个 loader 中独立定义（child-first），
     * 其余（Kotlin stdlib、JUnit）委托给父 loader——parent=null 会因无法解析 stdlib 而
     * NoClassDefFoundError；纯 parent-first 则 loadClass 永远返回同一个 Class，测不了隔离。
     */
    class ChildFirstLoader(url: URL) : java.net.URLClassLoader(arrayOf(url), XposedHelpersMethodCacheTest::class.java.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("com.vincenthzr.locationspoofer.xposed.utils.XposedHelpersMethodCacheTest$")) {
                try {
                    return findClass(name)
                } catch (_: ClassNotFoundException) {
                }
            }
            return super.loadClass(name, resolve)
        }
    }

    /** AOSP LocationResult.create/wrap 同 arity 重载的镜像：重载选择通过 kind 可区分 */
    class ProbeResult private constructor(private val kind: String) {
        companion object {
            @JvmStatic fun create(locations: List<ProbeLoc>): ProbeResult = ProbeResult("list")
            @JvmStatic fun create(vararg locations: ProbeLoc): ProbeResult = ProbeResult("vararg")
            @JvmStatic fun wrap(locations: List<ProbeLoc>): ProbeResult = ProbeResult("wrap-list")
            @JvmStatic fun wrap(vararg locations: ProbeLoc): ProbeResult = ProbeResult("wrap-vararg")
        }
        fun getKind(): String = kind
    }

    class ProbeLoc(val id: Int)

    /** 实例方法同 arity 重载：fmt(String)/fmt(int) */
    class ProbeFmt {
        fun fmt(x: String): String = "S"
        fun fmt(x: Int): String = "I"
    }

    @Test
    fun `same-arity static overloads alternate correctly by argument shape`() {
        val clazz = ProbeResult::class.java
        val loc = ProbeLoc(1)
        val list = listOf(loc)
        val array = arrayOf(loc)
        for (round in 1..3) {
            assertEquals("list", (XposedHelpers.callStaticMethod(clazz, "create", list) as ProbeResult).getKind())
            assertEquals("vararg", (XposedHelpers.callStaticMethod(clazz, "create", array) as ProbeResult).getKind())
            assertEquals("wrap-list", (XposedHelpers.callStaticMethod(clazz, "wrap", list) as ProbeResult).getKind())
            assertEquals("wrap-vararg", (XposedHelpers.callStaticMethod(clazz, "wrap", array) as ProbeResult).getKind())
        }
    }

    @Test
    fun `instance overloads alternate correctly and are not bound to the first same-name method`() {
        val target = ProbeFmt()
        for (round in 1..3) {
            assertEquals("S", XposedHelpers.callMethod(target, "fmt", "abc"))
            assertEquals("I", XposedHelpers.callMethod(target, "fmt", 7))
        }
    }

    @Test
    fun `arguments that fit no overload keep raising NoSuchMethodException`() {
        // Integer 既不能赋给 List 也不能赋给 ProbeLoc[]：不匹配继续遍历而非绑定首个同名方法
        assertThrows(NoSuchMethodException::class.java) {
            XposedHelpers.callStaticMethod(ProbeResult::class.java, "create", 42)
        }
    }

    @Test
    fun `same-named classes from two classloaders do not share cache entries`() {
        val url = ProbeLoc::class.java.protectionDomain?.codeSource?.location
            ?: error("test classes have no code source location")
        val loaderA = ChildFirstLoader(url)
        val loaderB = ChildFirstLoader(url)
        try {
            val resultClassName = ProbeResult::class.java.name
            val locClassName = ProbeLoc::class.java.name
            val clsA = loaderA.loadClass(resultClassName)
            val clsB = loaderB.loadClass(resultClassName)
            assertEquals(clsA.name, clsB.name)
            assertNotSame(clsA, clsB)
            assertNotSame(clsA, ProbeResult::class.java)

            val locA = loaderA.loadClass(locClassName).getDeclaredConstructor(Int::class.java).newInstance(1)
            val locB = loaderB.loadClass(locClassName).getDeclaredConstructor(Int::class.java).newInstance(1)

            // 先用 loaderA 的同名类触发缓存写入
            val resultA = XposedHelpers.callStaticMethod(clsA, "create", listOf(locA)) as Any
            assertEquals("list", resultA.javaClass.getMethod("getKind").invoke(resultA))
            assertSame(loaderA, resultA.javaClass.classLoader)

            // 再用 loaderB 的同名类调用：若缓存按类名串用，会绑定 loaderA 的 Method，
            // 元素类型不匹配在运行期抛错；修复后应独立解析出 loaderB 的方法
            val resultB = XposedHelpers.callStaticMethod(clsB, "create", listOf(locB)) as Any
            assertEquals("list", resultB.javaClass.getMethod("getKind").invoke(resultB))
            assertSame(loaderB, resultB.javaClass.classLoader)

            // 两个 loader 的同名类字段查找同样互不串用（fieldCache 键控）：
            // 若串用，第二次 get 会拿到 loaderA 的 Field 并在 field.get 上抛 IllegalArgumentException
            assertEquals(1, XposedHelpers.getObjectField(locA, "id"))
            assertEquals(1, XposedHelpers.getObjectField(locB, "id"))
        } finally {
            loaderA.close()
            loaderB.close()
        }
    }
}
