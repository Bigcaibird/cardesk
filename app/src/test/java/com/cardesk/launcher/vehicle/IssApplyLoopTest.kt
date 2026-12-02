package com.cardesk.launcher.vehicle

import com.cardesk.launcher.vehicle.IssAutoStart.BootMark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「`写下去` ≠ `生效`」这条链路的单测（BUG-20261130-01 第二次修复）。
 *
 * ## 验的是什么
 *
 * 真车上的三种失败形态，这里各来一遍：
 *
 * 1. **第一次就生效**：写完第一次回读就确认关闭 → 只写一次；
 * 2. **收下了但没执行**（诊断包里最常见的那种）：`writeFunction` 返回 true，
 *    回读一直是 1 → 必须重试，且重试有硬上限，不能无限戳车机；
 * 3. **迟到生效**：第一轮的回读窗口没赶上，第二轮开始前才读到关闭
 *    → 不应该再白写一次。
 *
 * 另外还有「指令根本发不出去」和「回读抛异常」两条防线。
 */
class IssApplyLoopTest {

    private val on = IssControl.State(supported = true, raw = IssControl.ON)
    private val off = IssControl.State(supported = true, raw = IssControl.OFF)

    @Test
    fun `第一次写入就确认关闭`() {
        var writes = 0
        var polls = 0
        val loop = IssApplyLoop(
            write = { writes++; true },
            read = { polls++; if (polls >= 2) off else on },
            sleep = {},
        )
        val outcome = loop.run()

        assertEquals(1, writes)
        assertEquals(1, outcome.attempts)
        assertTrue(outcome.written)
        assertTrue(outcome.confirmed)
        assertTrue(outcome.ok)
    }

    @Test
    fun `收下指令但车机没执行时必须重试且有上限`() {
        var writes = 0
        val loop = IssApplyLoop(
            write = { writes++; true },
            read = { on },   // 车机没执行：回读永远是「开着」
            sleep = {},
        )
        val outcome = loop.run()

        assertEquals(IssApplyLoop.DEFAULT_ATTEMPTS, writes)
        assertEquals(IssApplyLoop.DEFAULT_ATTEMPTS, outcome.attempts)
        assertTrue("通道收下了，written 应为 true", outcome.written)
        assertFalse("回读没确认，不能算成功", outcome.confirmed)
        assertFalse(outcome.ok)
    }

    @Test
    fun `第二次写入后才生效`() {
        var writes = 0
        var polls = 0
        val loop = IssApplyLoop(
            write = { writes++; true },
            read = {
                polls++
                // 第一次写入后的 10 次回读都还是开着，第二次写入后才关
                if (writes >= 2 && polls >= IssApplyLoop.DEFAULT_CONFIRM_POLLS + 1) off else on
            },
            sleep = {},
        )
        val outcome = loop.run()

        assertEquals(2, writes)
        assertEquals(2, outcome.attempts)
        assertTrue(outcome.written)
        assertTrue(outcome.confirmed)
    }

    @Test
    fun `上一轮迟到生效时不再重复写入`() {
        var writes = 0
        var polls = 0
        val loop = IssApplyLoop(
            write = { writes++; true },
            read = {
                polls++
                // 第一轮整整 10 次回读都没赶上，第二轮开始前才读到关闭
                if (polls > IssApplyLoop.DEFAULT_CONFIRM_POLLS) off else on
            },
            sleep = {},
        )
        val outcome = loop.run()

        assertEquals("只写过一次，不该再补一刀", 1, writes)
        assertEquals(1, outcome.attempts)
        assertTrue(outcome.confirmed)
    }

    @Test
    fun `指令根本发不出去`() {
        var writes = 0
        val loop = IssApplyLoop(
            write = { writes++; false },
            read = { null },
            sleep = {},
        )
        val outcome = loop.run()

        assertEquals(IssApplyLoop.DEFAULT_ATTEMPTS, writes)
        assertFalse(outcome.written)
        assertFalse(outcome.confirmed)
        assertFalse(outcome.ok)
    }

    @Test
    fun `回读抛异常按未知处理不崩`() {
        val loop = IssApplyLoop(
            write = { true },
            read = { throw IllegalStateException("binder 挂了") },
            sleep = {},
        )
        val outcome = loop.run()

        assertTrue(outcome.written)
        assertFalse(outcome.confirmed)
    }

    @Test
    fun `确认窗口用完就该收手`() {
        var sleeps = 0
        val loop = IssApplyLoop(
            write = { true },
            read = { on },
            sleep = { sleeps++ },
            attempts = 1,
            confirmPolls = 3,
        )
        loop.run()

        assertEquals("3 次回读各睡一次", 3, sleeps)
    }
}
