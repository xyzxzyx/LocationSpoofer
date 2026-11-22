package com.vincenthzr.locationspoofer.xposed.utils

import org.junit.Assert.*
import org.junit.Test

class HotReloadHostTest {
    private val loader = ClassLoader.getSystemClassLoader()

    @Test fun newGenerationReinstallsUsingSavedHostWithoutPackageCallbackReplay() {
        val oldGeneration = HotReloadHost("android", loader)
        val events = mutableListOf<String>()
        var newGenerationHost: HotReloadHost? = null
        reinstallAfterHotReload(oldGeneration.save(), { error("Saved host must take priority") },
            { host -> events += "swap:${host.packageName}" },
            { events += "unhook" }, { host -> newGenerationHost = host; events += "install" })
        // B46-F1：swap（replaceHook 原子交接）先于 unhook——摘旧之前新拦截器已接管旧 handle，
        // 不存在"无人值守"的真实定位透传窗口
        assertEquals(listOf("swap:android", "unhook", "install"), events)
        assertEquals("android", newGenerationHost?.packageName)
        assertSame(loader, newGenerationHost?.classLoader)
        assertNull("No old module-defined state object crosses the boundary", oldGeneration.save().javaClass.classLoader)
    }

    @Test fun firstUpgradeFromLegacyVersionRecoversAlreadyRunningHost() {
        var installed = false
        reinstallAfterHotReload(null, { HotReloadHost("com.android.phone", loader) },
            { assertEquals("com.android.phone", it.packageName) }, {}, {
                assertEquals("com.android.phone", it.packageName)
                assertSame(loader, it.classLoader)
                installed = true
            })
        assertTrue(installed)
    }

    @Test fun missingHostCannotRemoveWorkingHooks() {
        var swapped = false
        var removed = false
        try {
            reinstallAfterHotReload(null, { null },
                { swapped = true }, { removed = true }, { fail("No valid host") })
            fail("Expected an explicit reload failure")
        } catch (_: IllegalStateException) {
            // host 解析失败时三步都不得执行：不换、不摘、不装（可用钩必须原样保留）
            assertFalse("Must not swap before the host is resolved", swapped)
            assertFalse(removed)
        }
    }

    @Test fun invalidOrModuleDefinedStateUsesHostRecovery() {
        val invalid = listOf(HotReloadHost("android", loader), arrayOf("", loader), arrayOf("android", "not a loader"), emptyArray<Any>())
        invalid.forEach { state ->
            reinstallAfterHotReload(state, { HotReloadHost("com.android.bluetooth", loader) },
                { assertEquals("com.android.bluetooth", it.packageName) }, {}, {
                    assertEquals("com.android.bluetooth", it.packageName)
                })
        }
    }
}
