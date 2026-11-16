package com.vincenthzr.locationspoofer.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionStartAnchorTest {

    private val t0 = 1_700_000_000_000L

    @Test
    fun `route mode anchors elapsed to first read within window`() {
        val anchor = SessionStartAnchor()
        // 首次读到新会话：有效时刻回到 start_timestamp，第一帧位置正好落在路线起点
        assertEquals(t0, anchor.adjust(t0, t0 + 1_500, true))
        // 之后按"距首次读到"积分：1 秒后的读数对应 0.5 秒行程
        assertEquals(t0 + 1_000, anchor.adjust(t0, t0 + 2_500, true))
        assertEquals(t0 + 2_000, anchor.adjust(t0, t0 + 3_500, true))
    }

    @Test
    fun `late first read beyond window keeps wall clock`() {
        val anchor = SessionStartAnchor()
        // 窗口外（进程中途重启）：按墙钟继续，不回退路线进度
        assertEquals(t0 + 60_000, anchor.adjust(t0, t0 + 60_000, true))
        assertEquals(t0 + 61_000, anchor.adjust(t0, t0 + 61_000, true))
    }

    @Test
    fun `non route mode is never anchored`() {
        val anchor = SessionStartAnchor()
        // 定点 / 摇杆模式的 start_timestamp 是 JOYSTICK 推算基准，锚定会冻结推算
        assertEquals(t0 + 5_000, anchor.adjust(t0, t0 + 5_000, false))
    }

    @Test
    fun `new session key re anchors`() {
        val anchor = SessionStartAnchor()
        anchor.adjust(t0, t0 + 1_000, true)
        // 暂停后继续 / 换档位会写入新 start_timestamp：重新锚定，首次读到的有效时刻 = 新 start_timestamp（elapsed 归零）
        assertEquals(t0 + 30_000, anchor.adjust(t0 + 30_000, t0 + 30_500, true))
        // 500ms 后：elapsed = 0.5s
        assertEquals(t0 + 30_500, anchor.adjust(t0 + 30_000, t0 + 31_000, true))
    }

    @Test
    fun `restart with same key keeps wall clock`() {
        val anchor = SessionStartAnchor()
        anchor.adjust(t0, t0 + 1_000, true)
        // 目标 App 进程重启后重新读到同一 start_timestamp，且会话已跑出窗口：按墙钟继续
        val restarted = SessionStartAnchor()
        assertEquals(t0 + 3_600_000, restarted.adjust(t0, t0 + 3_600_000, true))
    }
}
