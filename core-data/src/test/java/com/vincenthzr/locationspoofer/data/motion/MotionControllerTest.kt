package com.vincenthzr.locationspoofer.data.motion

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import com.vincenthzr.locationspoofer.utils.GeoMath
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionControllerTest {

    private class FakeSink : MotionController.MotionSink {
        data class Manual(val lat: Double, val lng: Double, val speed: Double)
        data class Route(
            val offset: Double,
            val start: Long,
            val preset: MotionController.SpeedPreset,
            /** writeRoute 收到的点列（含每点 waitSec）：暂停/继续/换速回写不得把它降级为 0 */
            val points: List<RoutePoint> = emptyList()
        )

        val manual: MutableList<Manual> = Collections.synchronizedList(ArrayList())
        val routes: MutableList<Route> = Collections.synchronizedList(ArrayList())
        var saved: Pair<String, List<RoutePoint>>? = null
        /** 可注入失败模式（B30-F3）：true 时 saveRoute 返回 false、writeRoute/writeManual 抛异常 */
        @Volatile var failWrites: Boolean = false

        // 在途写挂钩：blockInWriteRoute=true 时 writeRoute 进入即发 entered 信号、随后 await hold。
        // 用于把 controller.onStopped() 精确钉在"writeRoute 已开始执行、尚未落地"的窗口内
        @Volatile var blockInWriteRoute: Boolean = false
        val writeRouteEntered = CountDownLatch(1)
        val writeRouteHold = CountDownLatch(1)

        override suspend fun writeManual(lat: Double, lng: Double, bearing: Float, speedMs: Double, timestamp: Long) {
            if (failWrites) throw IllegalStateException("injected write failure")
            manual += Manual(lat, lng, speedMs)
        }

        override suspend fun writeRoute(
            lat: Double, lng: Double, bearing: Float, preset: MotionController.SpeedPreset,
            points: List<RoutePoint>, startTimestamp: Long, distanceOffset: Double, stopAtDestination: Boolean
        ) {
            if (failWrites) throw IllegalStateException("injected write failure")
            if (blockInWriteRoute) {
                writeRouteEntered.countDown()
                writeRouteHold.await()
            }
            routes += Route(distanceOffset, startTimestamp, preset, points.toList())
        }

        override suspend fun saveRoute(name: String, points: List<RoutePoint>): Boolean {
            if (failWrites) return false
            saved = name to points
            return true
        }
    }

    /** 配置写入在后台协程里异步执行，等它落到 FakeSink */
    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("condition not met in time", condition())
    }

    private var now = 1_000_000L
    private val sink = FakeSink()
    private val walking = MotionController.SpeedPreset("WALKING", 2.0)
    private val controller = MotionController(sink, realismParams = { 0 to 0 }, clock = { now }, autoTick = false)

    private val start = LatLng(30.0, 120.0)
    private val end = GeoMath.destination(start, 0.0, 1000.0) // 正北 1000 米

    private fun here() = LatLng(controller.state.value.lat, controller.state.value.lng)

    private fun startRoute() {
        controller.onRouteStarted(
            listOf(RoutePoint(start.lat, start.lng), RoutePoint(end.lat, end.lng)),
            walking, stopAtDestination = false, startTimestamp = now
        )
        controller.tick(now)
    }

    private fun advance(ms: Long) {
        now += ms
        controller.tick(now)
    }

    @Test
    fun `route playback advances along the path`() {
        startRoute()
        advance(10_000)
        assertEquals(20.0, GeoMath.distance(start, here()), 0.1)
        assertEquals(MotionController.Mode.ROUTE, controller.state.value.mode)
    }

    @Test
    fun `joystick is ignored while the route is playing`() {
        startRoute()
        controller.joystick(90.0, 1f)
        advance(5_000)
        assertEquals(10.0, GeoMath.distance(start, here()), 0.1) // 仍沿路线正北行进，没有被摇杆带偏
    }

    @Test
    fun `pause hands control to the joystick and freezes the route`() {
        startRoute()
        advance(10_000)
        controller.pause()
        val paused = here()
        assertTrue(controller.state.value.paused)
        awaitUntil { sink.manual.isNotEmpty() }
        assertEquals(0.0, sink.manual.last().speed, 0.0)

        advance(5_000) // 没推摇杆，位置不动
        assertEquals(0.0, GeoMath.distance(paused, here()), 1e-6)

        controller.joystick(90.0, 1f) // 推满向东
        advance(1_000)
        assertEquals(2.0, GeoMath.distance(paused, here()), 0.05)
        controller.joystick(0.0, 0f)
        awaitUntil { sink.manual.last().speed == 0.0 }
    }

    @Test
    fun `resume walks back to the pause point and continues from the paused distance`() {
        startRoute()
        advance(10_000) // 路线上走了 20 米
        controller.pause()
        val pausePoint = here()
        controller.joystick(90.0, 1f)
        repeat(5) { advance(1_000) } // 向东走开 10 米
        controller.joystick(0.0, 0f)
        assertEquals(10.0, GeoMath.distance(pausePoint, here()), 0.1)

        controller.resume()
        assertTrue(controller.state.value.returning)
        // 以 2 m/s 走回 10 米，全程逐步靠近、没有瞬移
        var last = GeoMath.distance(pausePoint, here())
        repeat(20) {
            if (!controller.state.value.returning) return@repeat
            advance(500)
            val d = GeoMath.distance(pausePoint, here())
            assertTrue(d <= last + 1e-6)
            assertTrue(last - d <= 1.0 + 1e-6)
            last = d
        }
        assertFalse(controller.state.value.returning)
        assertEquals(MotionController.Mode.ROUTE, controller.state.value.mode)
        awaitUntil { sink.routes.isNotEmpty() }
        assertEquals(20.0, sink.routes.last().offset, 0.01)

        advance(5_000) // 接着原路线走：20 + 10 = 30 米
        assertEquals(30.0, GeoMath.distance(start, here()), 0.1)
    }

    @Test
    fun `restored route offset survives pause resume and speed changes`() {
        // B30-X2 回归：进程恢复块读 cfg.optDouble("route_distance_offset") 作 initialRouteOffset
        // 传给 onRouteStarted（MainViewModelSettings 恢复路径）。此前恢复块丢该键、routeOffset
        // 被硬置 0，pause/resume/换速把不含原 offset 的值写回配置，Hook 端位置跳变。
        // 断言恢复带入的 50 米偏移全程保留在状态与配置写入里。
        controller.onRouteStarted(
            listOf(RoutePoint(start.lat, start.lng), RoutePoint(end.lat, end.lng)),
            walking, stopAtDestination = false, startTimestamp = now, initialRouteOffset = 50.0
        )
        controller.tick(now)
        assertEquals(50.0, GeoMath.distance(start, here()), 0.1) // 从偏移处开始，而不是路线起点

        advance(10_000) // 50 + 2m/s × 10s = 70 米
        assertEquals(70.0, GeoMath.distance(start, here()), 0.1)

        controller.pause() // traveledAt（含原 offset）固化进 pauseDistance
        controller.resume() // 按恢复后的累计偏移继续并把 offset 写回配置
        awaitUntil { sink.routes.isNotEmpty() }
        assertEquals(70.0, sink.routes.last().offset, 0.01)

        controller.setSpeedPreset(MotionController.SpeedPreset("RUNNING", 4.0))
        awaitUntil { sink.routes.last().offset == 70.0 } // 换速写入同样携带原 offset
        advance(5_000) // 70 + 4m/s × 5s = 90 米
        assertEquals(90.0, GeoMath.distance(start, here()), 0.1)
    }

    @Test
    fun `pause resume and speed change rewrite route without downgrading waitSec`() {
        // B25-F3 回归：RoutePath 此前只存 LatLng，暂停/继续/换速后的 requestRouteWrite 用
        // RoutePoint(lat,lng) 重建点列，把配置里的 wait_sec=15 重写为 0，Hook 端剩余停留被丢。
        // onRouteStarted 透传每点 waitSec 建 RoutePath，requestRouteWrite 须按 waitSecs 原样还原。
        // （onRouteStarted 本身不触发配置写入；回写只发生在 pause/resume/换速路径。）
        controller.onRouteStarted(
            listOf(RoutePoint(start.lat, start.lng, 15.0), RoutePoint(end.lat, end.lng, 0.0)),
            walking, stopAtDestination = false, startTimestamp = now
        )
        controller.tick(now)

        advance(10_000) // a 停留占 30 折算米，2m/s 走 10s = 50 折算米 → 已行进 20 米
        controller.pause()
        controller.resume()
        awaitUntil { sink.routes.size >= 1 }
        assertEquals(listOf(15.0, 0.0), sink.routes.last().points.map { it.waitSec })

        controller.setSpeedPreset(MotionController.SpeedPreset("RUNNING", 4.0))
        awaitUntil { sink.routes.size >= 2 }
        assertEquals(listOf(15.0, 0.0), sink.routes.last().points.map { it.waitSec })
    }

    @Test
    fun `changing speed during a route does not jump the position`() {
        startRoute()
        advance(10_000)
        val before = here()
        controller.setSpeedPreset(MotionController.SpeedPreset("RUNNING", 4.0))
        controller.tick(now)
        assertEquals(0.0, GeoMath.distance(before, here()), 0.01)
        advance(5_000)
        assertEquals(40.0, GeoMath.distance(start, here()), 0.1) // 20 米 + 4 m/s × 5 秒
    }

    @Test
    fun `recording samples the joystick path and saves it as a route`() = runBlocking {
        controller.onStaticStarted(start.lat, start.lng)
        controller.setSpeedPreset(walking)
        controller.tick(now)
        controller.startRecording()
        controller.joystick(90.0, 1f) // 向东 30 米
        repeat(15) { advance(1_000) }
        controller.joystick(0.0, 1f) // 转向正北 10 米
        repeat(5) { advance(1_000) }
        controller.joystick(0.0, 0f)
        controller.stopRecording()

        val state = controller.state.value
        assertTrue(state.hasPendingRecording)
        assertEquals(40.0, state.recordedDistanceM, 1.0)

        assertTrue(controller.saveRecording("测试路线"))
        val (name, points) = sink.saved!!
        assertEquals("测试路线", name)
        assertEquals(start.lat, points.first().lat, 1e-9)
        // 直线段约每 5 米一个点，不会每 100ms 记一次
        assertTrue(points.size in 7..12)
        assertFalse(controller.state.value.hasPendingRecording)
    }

    @Test
    fun `saveRecording failure is observable and does not clear pending recording`() {
        // 写入失败可被观测（B30-F3）：saveRecording 返回 false、hasPendingRecording 保留，
        // 用户可以重试；旧实现异常会直接崩掉悬浮窗协程
        startRoute()
        controller.startRecording()
        repeat(5) { advance(1_000) }
        controller.stopRecording()
        assertTrue(controller.state.value.hasPendingRecording)

        sink.failWrites = true
        runBlocking { assertFalse(controller.saveRecording("失败路线")) }
        assertTrue(controller.state.value.hasPendingRecording)

        sink.failWrites = false
        runBlocking { assertTrue(controller.saveRecording("重试路线")) }
        assertFalse(controller.state.value.hasPendingRecording)
    }

    @Test
    fun `write worker failure is contained controller keeps consistent state and pipeline still works`() {
        // 写入失败可观测的另一半面（B30-F3）：failWrites 打到写 worker 路径（writeRoute/writeManual 抛
        // IllegalStateException，落进 MotionController.kt init 写循环的静默 catch）。当前生产实现的最小
        // 语义是"至少不静默崩掉"：异常被吞、不外泄到调用方线程、控制器状态保持连贯。
        // 若要断言"失败被主动上报"，需要生产侧把 worker 异常暴露出来（如失败计数/重试回调），属生产改动，不在本文件范围。
        startRoute()
        advance(1_000)
        assertEquals(MotionController.Mode.ROUTE, controller.state.value.mode)
        assertEquals(0, sink.routes.size) // 入队前尚无落盘写入

        sink.failWrites = true
        // 触发一次会入队的路线写入：换速 → requestRouteWrite 入队，后台 worker 执行时抛异常
        controller.setSpeedPreset(MotionController.SpeedPreset("RUNNING", 4.0))

        // 异常不外泄：调用方（测试主线程）继续正常执行到这里；控制器不崩、状态连贯
        val s = controller.state.value
        assertEquals(MotionController.Mode.ROUTE, s.mode)
        assertFalse(s.paused)
        assertFalse(s.returning)
        assertTrue(s.active)
        assertEquals(MotionController.SpeedPreset("RUNNING", 4.0), s.preset)

        // 失败不得打死写管道：恢复后后续写入仍能落到 sink
        sink.failWrites = false
        controller.setSpeedPreset(walking)
        awaitUntil { sink.routes.isNotEmpty() }
        assertEquals(MotionController.SpeedPreset("WALKING", 2.0), sink.routes.last().preset)
    }

    @Test
    fun `onStopped during pending write prevents further writes for that session`() {
        // 停止后不再有该会话的配置写入（B30-F3）：onStopped 清空 pendingWrite，
        // 已入队但尚未执行的 writeRoute 不再落盘
        startRoute()
        advance(1_000)
        controller.setSpeedPreset(walking)
        awaitUntil { sink.routes.isNotEmpty() }
        val routesBefore = sink.routes.size
        // 再入队一次写入请求，然后立刻停止——合并写入协程取到的 pendingWrite 应为 null
        controller.setSpeedPreset(walking)
        controller.onStopped()
        // 等待后台合并写入协程跑完一轮
        Thread.sleep(300)
        assertEquals("no config write may land after onStopped", routesBefore, sink.routes.size)
    }

    @Test
    fun `onStopped while writeRoute is in flight lets it land exactly once and blocks later writes`() {
        // 中途停止（B30-F3）：writeRoute 已在写 worker 中执行、尚未落地时调用 onStopped。
        // 生产实现里 worker Job 从不取消（MotionController.kt init 只存 pendingWrite/cancel tickJob），
        // 无法撤回在途写——钉住当前语义：在途这一次恰好落地一次；onStopped 清掉 pendingWrite 后，
        // 该会话不再有新的配置写入落地。
        // 若要求在途写也被取消，需要生产侧保存/取消 worker Job，属生产改动，不在本文件范围。
        sink.routes.clear()
        startRoute()
        advance(1_000)
        assertEquals(0, sink.routes.size)

        sink.blockInWriteRoute = true
        controller.setSpeedPreset(walking) // 入队路线写入并触发后台执行
        assertTrue("writeRoute never entered", sink.writeRouteEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("in-flight writeRoute must not have landed yet", 0, sink.routes.size)

        controller.onStopped() // 从测试线程停止：此刻 writeRoute 正阻塞在 hold 上
        sink.writeRouteHold.countDown() // 放行在途写

        awaitUntil { sink.routes.size == 1 }
        assertEquals("in-flight writeRoute lands exactly once", 1, sink.routes.size)

        // onStopped 之后该会话不再有新配置写入：等待远超一轮写入周期，routes 不再增长
        Thread.sleep(300)
        assertEquals("no further config write may land after onStopped", 1, sink.routes.size)
    }

    @Test
    fun `manual route starts paused and Start walks to the route before following it`() {
        controller.onRouteStarted(
            listOf(RoutePoint(start.lat, start.lng), RoutePoint(end.lat, end.lng)),
            walking, stopAtDestination = false, startTimestamp = now, startPaused = true
        )
        controller.tick(now)
        assertTrue(controller.state.value.paused)
        assertTrue(controller.state.value.hasRoute)
        assertEquals(MotionController.Mode.MANUAL, controller.state.value.mode)

        controller.joystick(90.0, 1f) // 先用摇杆向东走开 6 米
        repeat(3) { advance(1_000) }
        controller.joystick(0.0, 0f)

        controller.resume() // "开始"：先走回路线起点
        assertTrue(controller.state.value.returning)
        repeat(10) { if (controller.state.value.returning) advance(1_000) }
        assertEquals(MotionController.Mode.ROUTE, controller.state.value.mode)
        awaitUntil { sink.routes.isNotEmpty() }
        assertEquals(0.0, sink.routes.last().offset, 1e-9)

        advance(5_000) // 然后沿路线正北前进 10 米
        assertEquals(10.0, GeoMath.distance(start, here()), 0.1)
    }

    @Test
    fun `stopping clears the session`() {
        startRoute()
        controller.onStopped()
        assertFalse(controller.state.value.active)
        controller.joystick(90.0, 1f)
        advance(1_000)
        assertFalse(controller.state.value.active)
    }

    @Test
    fun `in flight tick move write does not override joystick release stop write`() {
        // F1 回归：摇杆松手（主线程）与 tick（Default 线程）在途移动写入的竞态。
        // 旧实现里 tick 已读过 joyIntensity>0 后再入队 moveBy 写入，会以 speed>0、旧 start_timestamp
        // 覆盖单槽 pendingWrite 中刚入队的松手停止写入（后写者胜）——Hook 端按 JOYSTICK+speed>0
        // 继续外推最多 3 秒 × 速度，App 端却已停。两道防线：单调写入序号 + MANUAL 分支锁内复查。
        controller.onStaticStarted(start.lat, start.lng)
        controller.setSpeedPreset(walking)
        controller.tick(now)
        controller.joystick(90.0, 1f) // 推满向东
        advance(1_000)

        // 复刻竞态交错：tick 已进入 MANUAL 分支（读过 joyIntensity>0），此刻摇杆松手先入队停止写入，
        // 随后 tick 的在途 moveBy 才尝试入队移动写入
        val release = Thread {
            controller.joystick(0.0, 0f)
        }
        release.start()
        advance(1_000) // 与松手并发推进一次 tick（真实实现里 tick 在另一线程）
        release.join(2000)

        // 最终落盘必须是松手时刻的停止写入：speed=0
        awaitUntil { sink.manual.isNotEmpty() && sink.manual.last().speed == 0.0 }
        val speed = sink.manual.last().speed
        assertEquals("final pending write must be the release stop-write", 0.0, speed, 0.0)

        // 松手后再推一次确认摇杆仍可用（停止写入没有被误吞）
        val before = here()
        controller.joystick(90.0, 1f)
        advance(1_000)
        assertEquals(2.0, GeoMath.distance(before, here()), 0.05)
    }
}
