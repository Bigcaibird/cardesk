package com.cardesk.launcher.vehicle

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.time.Duration

/**
 * 「启动期排队 → 服务就绪/超时 → 补发 → 失败汇总」的集成单测。
 *
 * [StartupWriteGateTest] 只覆盖纯队列策略；这里注入假通道/假逻辑走
 * [VehicleController.act] 与 flushStartupGate 的真实调用链，
 * 重点验证三件以前没有测试兜底的事：
 *  1. 主驾/副驾座椅是两个独立去重键，不互相覆盖；
 *  2. 单侧直写只作废该侧排队值；
 *  3. 补发多条失败只弹一条汇总 toast，条数正确。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VehicleControllerStartupGateTest {

    private companion object {
        const val FAILURE = "setFunctionValue 全部重载都失败"
    }

    /** 由用例推进的假时钟，控制 15s 启动窗口。 */
    private var now = 1_000L

    private lateinit var gateway: FakeGateway

    private class FakeGateway : VehicleGateway {
        override val id = "fake"
        override val displayName = "测试通道"
        override var on360State: ((Boolean) -> Unit)? = null

        var connected = false
        var writeOk = true
        private var error: String? = null

        /** 按调用顺序记录 (func, zone, value)。 */
        val writes = mutableListOf<Triple<Int, Int, Int>>()

        override fun connect(onResult: (Boolean) -> Unit) {
            connected = true
            onResult(true)
        }

        override fun disconnect() {
            connected = false
        }

        override fun isConnected(): Boolean = connected

        override fun isServiceConnected(): Boolean = connected

        override fun setHvac(func: Int, zone: Int, value: Int): Boolean {
            writes += Triple(func, zone, value)
            if (!writeOk) error = FAILURE
            return writeOk
        }

        override fun setTemp(zone: Int, celsius: Float): Boolean = writeOk

        override fun readAll(): Map<Int, Int> = emptyMap()

        override fun registerListener(listener: (func: Int, zone: Int, value: Int) -> Unit) = Unit

        override fun unregisterListener(listener: (func: Int, zone: Int, value: Int) -> Unit) = Unit

        override fun lastError(): String? = error
    }

    @Before
    fun setUp() {
        gateway = FakeGateway()
        val logic = HvacLogic(
            clock = { now },
            write = { func, zone, value -> gateway.setHvac(func, zone, value) },
        )
        VehicleController.installForTest(
            testGateway = gateway,
            testLogic = logic,
            context = RuntimeEnvironment.getApplication(),
            clock = { now },
        )
    }

    @After
    fun tearDown() {
        VehicleController.resetAfterTest()
    }

    @Test
    fun `two seat zones queue independently and replay in order after ready`() {
        // 服务未就绪：两条自动任务分别写主驾 1 档、副驾 2 档。
        VehicleController.setSeatLevel(HvacIds.ZONE_DRIVER, heat = true, level = 1, deferUntilReady = true)
        VehicleController.setSeatLevel(HvacIds.ZONE_PASSENGER, heat = true, level = 2, deferUntilReady = true)

        // D1 回归：以前两条共用 "座椅加热" 键，后写覆盖前写，这里只会剩 1 条。
        assertEquals(2, VehicleController.pendingStartupWrites)
        assertTrue("排队期间不能写车", gateway.writes.isEmpty())

        // 服务就绪，250ms 轮询触发补发。
        gateway.connected = true
        idleMain(300)

        assertEquals(0, VehicleController.pendingStartupWrites)
        // 每个 zone 一笔主写入 + 一笔互斥清零，顺序与入队一致。
        assertEquals(
            listOf(
                Triple(HvacIds.SEAT_HEAT, HvacIds.ZONE_DRIVER, HvacCodec.seatRaw(HvacIds.SEAT_HEAT, 1)),
                Triple(HvacIds.SEAT_VENT, HvacIds.ZONE_DRIVER, 0),
                Triple(HvacIds.SEAT_HEAT, HvacIds.ZONE_PASSENGER, HvacCodec.seatRaw(HvacIds.SEAT_HEAT, 2)),
                Triple(HvacIds.SEAT_VENT, HvacIds.ZONE_PASSENGER, 0),
            ),
            gateway.writes,
        )
        // 补发成功不打扰用户。
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `direct write on one zone only cancels that zone`() {
        VehicleController.setSeatLevel(HvacIds.ZONE_DRIVER, heat = true, level = 1, deferUntilReady = true)
        VehicleController.setSeatLevel(HvacIds.ZONE_PASSENGER, heat = true, level = 2, deferUntilReady = true)
        assertEquals(2, VehicleController.pendingStartupWrites)

        // 窗口内用户把主驾座椅加热调到 3 档（defer=false，立即直写并乐观更新）。
        VehicleController.setSeatLevel(HvacIds.ZONE_DRIVER, heat = true, level = 3)

        assertEquals(1, VehicleController.pendingStartupWrites)

        gateway.connected = true
        idleMain(300)

        // 主驾是直写的 3 档（没有被队列里的旧值 1 档覆盖），副驾仍按队列补 2 档。
        val heatWrites = gateway.writes.filter { it.first == HvacIds.SEAT_HEAT }
        assertEquals(
            listOf(
                Triple(HvacIds.SEAT_HEAT, HvacIds.ZONE_DRIVER, HvacCodec.seatRaw(HvacIds.SEAT_HEAT, 3)),
                Triple(HvacIds.SEAT_HEAT, HvacIds.ZONE_PASSENGER, HvacCodec.seatRaw(HvacIds.SEAT_HEAT, 2)),
            ),
            heatWrites,
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `replay failures collapse into exactly one summary toast`() {
        gateway.writeOk = false

        VehicleController.setSeatLevel(HvacIds.ZONE_DRIVER, heat = true, level = 1, deferUntilReady = true)
        VehicleController.setSeatLevel(HvacIds.ZONE_PASSENGER, heat = true, level = 2, deferUntilReady = true)
        assertEquals(2, VehicleController.pendingStartupWrites)

        // 服务始终不就绪：15s 窗口耗尽后补发一次，两条都失败。
        now += 15_000L
        idleMain(300)

        assertEquals(0, VehicleController.pendingStartupWrites)
        // 补发期间逐条 suppressed，整轮结束只弹一条，且带失败条数。
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(
            "车控写入失败：$FAILURE（2 项操作）",
            ShadowToast.getTextOfLatestToast(),
        )
    }

    /** 让主线程的 250ms 补发轮询（以及它 post 的回读）跑起来。 */
    private fun idleMain(millis: Long) {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(millis))
    }
}
