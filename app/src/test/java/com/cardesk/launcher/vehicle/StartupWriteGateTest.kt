package com.cardesk.launcher.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 启动期写入排队策略的单测：覆盖「服务未就绪先排队 → 就绪后补发」
 * 以及「窗口耗尽后只汇总提示一次」两段行为。
 *
 * 这里只测纯队列策略；「排队 → 补发 → 汇总 toast」的整条调用链
 * 由 [VehicleControllerStartupGateTest] 覆盖。
 */
class StartupWriteGateTest {

    @Test
    fun `startup action is deferred while vehicle service is not ready`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        gate.reset(nowMs = 1_000L)

        var written = false
        val queued = gate.submit("座椅加热:1", nowMs = 1_200L) { written = true }

        assertTrue(queued)
        // 排队期间绝不能落一次真实写入：那正是冷启动失败 toast 的来源。
        assertFalse(written)
        assertEquals(1, gate.size)
        assertEquals(listOf("座椅加热:1"), gate.keys)
    }

    @Test
    fun `queued actions are replayed once after the service becomes ready`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        gate.reset(nowMs = 0L)
        var writes = 0
        gate.submit("ac_on", nowMs = 200L) { writes++ }

        val drained = gate.drain()
        assertEquals(1, drained.size)
        drained.forEach { it.run() }

        assertEquals(1, writes)
        assertTrue(gate.drain().isEmpty())
        assertEquals(0, gate.size)
    }

    @Test
    fun `same key keeps only the last value to avoid duplicate writes`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        gate.reset(nowMs = 0L)
        val applied = mutableListOf<Int>()

        gate.submit("座椅加热:1", nowMs = 10L) { applied += 1 }
        gate.submit("座椅加热:1", nowMs = 20L) { applied += 2 }
        gate.submit("座椅加热:1", nowMs = 30L) { applied += 3 }

        val drained = gate.drain()
        assertEquals(1, drained.size)
        drained.single().run()
        assertEquals(listOf(3), applied)
    }

    @Test
    fun `different zones of the same op are queued independently`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        gate.reset(nowMs = 0L)
        val order = mutableListOf<String>()

        // 主驾/副驾是同一功能的两个 zone：key 必须带 zone，后写不能覆盖前写。
        gate.submit("座椅加热:1", nowMs = 10L) { order += "主驾" }
        gate.submit("座椅加热:4", nowMs = 20L) { order += "副驾" }

        assertEquals(2, gate.size)
        assertEquals(listOf("座椅加热:1", "座椅加热:4"), gate.keys)

        // 只作废主驾，副驾的排队值仍然保留。
        gate.remove("座椅加热:1")
        assertEquals(listOf("座椅加热:4"), gate.keys)

        gate.drain().forEach { it.run() }
        assertEquals(listOf("副驾"), order)
    }

    @Test
    fun `different ops keep first-seen order`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        gate.reset(nowMs = 0L)
        val order = mutableListOf<String>()

        gate.submit("ac", nowMs = 1L) { order += "ac" }
        gate.submit("fan", nowMs = 2L) { order += "fan" }
        gate.submit("defrost", nowMs = 3L) { order += "defrost" }

        gate.drain().forEach { it.run() }
        assertEquals(listOf("ac", "fan", "defrost"), order)
    }

    @Test
    fun `newer direct write cancels the queued value`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        gate.reset(nowMs = 0L)
        var replayed = false
        gate.submit("座椅加热:1", nowMs = 100L) { replayed = true }

        // 服务刚就绪时用户又点了一次：直写立即执行，排队里的旧值必须作废，
        // 否则补发会用旧值覆盖用户的新意图。
        gate.remove("座椅加热:1")

        assertTrue(gate.drain().isEmpty())
        assertFalse(replayed)
    }

    @Test
    fun `after the startup window actions execute immediately`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        gate.reset(nowMs = 0L)

        assertTrue(gate.withinWindow(14_999L))
        assertFalse(gate.withinWindow(15_000L))

        // false = 排队器不接管，调用方走原来的直写+失败提示路径。
        var executedByCaller = false
        val queued = gate.submit("defrost", nowMs = 15_001L) { executedByCaller = true }
        assertFalse(queued)
        assertFalse("窗口耗尽后动作不能悄悄丢掉", executedByCaller)
    }

    @Test
    fun `gate without reset never takes over writes`() {
        val gate = StartupWriteGate(windowMs = 15_000L)
        assertFalse(gate.submit("ac", nowMs = 99L) { })
        assertEquals(0, gate.size)
    }

    @Test
    fun `sustained failure is reported once with a summary`() {
        // 0 条失败 = 不打扰用户
        assertNull(startupWriteFailureToast(failures = 0, reason = null))

        // 窗口耗尽后仍没就绪：多条失败合并成一条
        val text = startupWriteFailureToast(failures = 3, reason = "setFunctionValue 全部重载都失败")
        assertEquals("车控写入失败：setFunctionValue 全部重载都失败（3 项操作）", text)

        // 单条失败不带条数后缀
        assertEquals(
            "车控写入失败：车机服务未就绪",
            startupWriteFailureToast(failures = 1, reason = null),
        )
    }
}
