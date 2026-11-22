package com.vincenthzr.locationspoofer.vendor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** B33-F1：写定报告后其余回退路径上的旧报告位置由 HookStatusFiles 统一收敛 */
class HookStatusFilesTest {

    @Test
    fun `dual-path process returns the other candidate in candidate order`() {
        val all = HookStatusFiles.paths("PHONE")
        assertEquals(2, all.size)
        // 首选路径写定 → 清理兜底路径上的旧报告
        assertEquals(listOf(all[1]), HookStatusFiles.stalePaths("PHONE", all[0]))
        // 曾退到兜底路径、首选恢复后写定 → 清理首选路径上的旧报告
        assertEquals(listOf(all[0]), HookStatusFiles.stalePaths("PHONE", all[1]))
    }

    @Test
    fun `single-path process has no stale paths`() {
        val all = HookStatusFiles.paths("SYSTEM_SERVER")
        assertEquals(1, all.size)
        assertTrue(HookStatusFiles.stalePaths("SYSTEM_SERVER", all[0]).isEmpty())
    }

    @Test
    fun `unknown process and unknown written path are tolerated`() {
        assertTrue(HookStatusFiles.stalePaths("NO_SUCH_PROCESS", "/data/x/locationspoofer_status.json").isEmpty())
        // writtenPath 不在候选表里时视为不排除任何路径（防御式：写端只传候选表内的路径）
        assertEquals(HookStatusFiles.paths("PHONE"), HookStatusFiles.stalePaths("PHONE", "/not/a/candidate"))
    }
}
