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
        // 之后按"距首次读到"积分：距首次读到 1 秒 → 行程 1 秒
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

    @Test
    fun `wall clock rollback after anchoring clamps to session start`() {
        val anchor = SessionStartAnchor()
        anchor.adjust(t0, t0 + 1_500, true) // 锚定：arrivalAt = t0 + 1_500
        // 墙钟回拨（now < arrivalAt）：(now - arrivalAt) 为负，被 coerceAtLeast(0) 钳为 0，
        // 返回 startTimestamp；RouteEngine 的 elapsedSec = 0，位置跳回路线起点。
        // ⚠ 当前行为固化，勿误读为设计意图：这是对已知问题 P1-5 的现状快照——路线积分用
        // 非单调墙钟（生产端 BaseLocationHooker.effectiveSessionNow 以 System.currentTimeMillis()
        // 作 now），墙钟回拨会导致公里数倒退 / 位置跳回起点。"锚定后 elapsed 单调不减"的
        // 正确语义需要改生产代码 SessionStartAnchor，不在本测试文件范围。
        assertEquals(t0, anchor.adjust(t0, t0 - 500, true))
    }

    @Test
    fun `wall clock jump forward after anchoring shifts elapsed as a whole`() {
        val anchor = SessionStartAnchor()
        anchor.adjust(t0, t0 + 1_500, true) // 锚定：arrivalAt = t0 + 1_500
        // 墙钟大幅前跳（60 秒）：返回值按 startTimestamp + (now - arrivalAt) 整体前移 60 秒，
        // 路线位置按 speed × 跳变量瞬移。
        // ⚠ 当前行为固化，非期望语义：同样是 P1-5（非单调墙钟）的现状快照，前移量与瞬移
        // 距离完全取决于墙钟跳变幅度，不代表这是可接受的行为。
        assertEquals(t0 + 60_000, anchor.adjust(t0, t0 + 61_500, true))
    }

    @Test
    fun `first read exactly at window boundary still anchors`() {
        val anchor = SessionStartAnchor()
        // 窗口含边界：now - startTimestamp == windowMs（10_000）时条件为 <=，仍走锚定，
        // 返回 startTimestamp（elapsed 归零）
        assertEquals(t0, anchor.adjust(t0, t0 + 10_000, true))
    }

    @Test
    fun `first read before start timestamp clamps to start timestamp`() {
        val anchor = SessionStartAnchor()
        // 首读时 now < startTimestamp（如配置时钟晚于墙钟）：now - startTimestamp 为负，
        // 仍在窗口内 → 锚定且 arrivalAt = now，返回 startTimestamp + (now - arrivalAt)
        // = startTimestamp（差值恰为 0）
        assertEquals(t0, anchor.adjust(t0, t0 - 5_000, true))
    }
}
