package com.vincenthzr.locationspoofer.utils

/**
 * 会话起始锚定（Session Start Anchor）。
 *
 * 背景：路线模拟时，配置从 App 发布到 Hook 端生效之间有延迟（文件写入 + 广播 + 心跳节拍，
 * 实测可达 1~2 秒）。Hook 端按 `start_timestamp` 积分路线位置时，这段延迟会被直接积分成位移，
 * 表现为"路线模拟一开头，目标 App 看到的点就已经沿路线前进了几米"。
 *
 * 规则：
 * - 仅路线模式（is_route_mode）参与锚定；定点 / 摇杆模式的 `start_timestamp` 是 JOYSTICK
 *   推算基准，多路复用是有意设计，不做锚定。
 * - `start_timestamp` 变化（新会话、暂停后继续、换档位）时，若"当前时刻 − start_timestamp"
 *   在 [windowMs] 窗口内，以 Hook 端首次读到该会话的时刻为起点（elapsed 归零），
 *   第一帧位置正好落在路线起点；
 *   超过窗口说明是目标 App 进程中途重启（或会话已跑了很远），按墙钟继续，不回退路线进度。
 * - 返回"有效当前时刻"，调用方应把它作为 `now` 传给 [RouteEngine.calculateCurrentPosition]；
 *   同一进程内多线程共享本实例，内部加锁。
 *
 * 纯 Kotlin、无 Android 依赖，由 SessionStartAnchorTest 覆盖。
 */
class SessionStartAnchor(private val windowMs: Long = 10_000L) {

    private val lock = Any()
    private var anchoredKey: Long = 0L
    private var arrivalAt: Long = 0L

    fun adjust(startTimestamp: Long, now: Long, isRouteMode: Boolean): Long = synchronized(lock) {
        if (!isRouteMode || startTimestamp <= 0L) return now
        if (anchoredKey != startTimestamp) {
            anchoredKey = startTimestamp
            // 窗口内：视为"配置刚发布"，锚定到首次读到时刻；窗口外：进程中途重启，按墙钟继续
            arrivalAt = if (now - startTimestamp <= windowMs) now else startTimestamp
        }
        return startTimestamp + (now - arrivalAt).coerceAtLeast(0L)
    }
}
