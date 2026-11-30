package com.cardesk.launcher.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「开机自动关闭启停」（[IssAutoStart]）的单测。
 *
 * ## 验的是什么
 *
 * 1. **开关关着**：不应该触发任何写入；
 * 2. **已经确凿关闭**：当读回状态确凿为关（`isOn == false`）时不重复触发写入；
 * 3. **读不到或开着**：当状态为未知（`isOn == null`）或开着（`isOn == true`）时必须允许触发写入；
 * 4. **冷却控制**：10分钟内不重复触发，超过 10 分钟或初次启动允许触发；
 * 5. **跳过原因**：校验不同场景下产生的说明文字与排查口径一致。
 */
class IssAutoStartTest {

    @Test
    fun `冷却逻辑判定正确`() {
        val now = 1_000_000L
        // 初次（lastAt = 0）
        assertTrue(IssAutoStart.cooldownElapsed(0L, now))
        // 9分钟前（未过10分钟冷却）
        assertFalse(IssAutoStart.cooldownElapsed(now - 9 * 60 * 1000L, now))
        // 恰好10分钟前
        assertTrue(IssAutoStart.cooldownElapsed(now - 10 * 60 * 1000L, now))
        // 11分钟前
        assertTrue(IssAutoStart.cooldownElapsed(now - 11 * 60 * 1000L, now))
    }

    @Test
    fun `alreadyClosed 准确区分确凿关闭与读不到`() {
        // 读到 0，确凿已关
        val closedState = IssControl.State(supported = true, raw = IssControl.OFF)
        assertTrue(IssAutoStart.alreadyClosed(closedState))

        // 读到 1 且有信号，确凿开着
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        assertFalse(IssAutoStart.alreadyClosed(openState))

        // 读不到（raw = null）
        val nullRawState = IssControl.State(supported = true, raw = null)
        assertFalse(IssAutoStart.alreadyClosed(nullRawState))

        // 读到默认值 1 但不支持探针为 false（信号缺失）
        val unsupportedState = IssControl.State(supported = false, raw = IssControl.ON)
        assertFalse(IssAutoStart.alreadyClosed(unsupportedState))

        // 传入 null 状态
        assertFalse(IssAutoStart.alreadyClosed(null))
    }

    @Test
    fun `shouldRun 前置条件全链路覆盖`() {
        val now = 2_000_000L
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        val closedState = IssControl.State(supported = true, raw = IssControl.OFF)
        val unknownState = IssControl.State(supported = null, raw = null)

        // 1. 开关关闭时，无论状态如何都不执行
        assertFalse(IssAutoStart.shouldRun(false, openState, 0L, now))
        assertFalse(IssAutoStart.shouldRun(false, null, 0L, now))

        // 2. 开关打开且启停开着，初次启动执行
        assertTrue(IssAutoStart.shouldRun(true, openState, 0L, now))

        // 3. 开关打开且启停未知/读不到，必须执行（宁可补下发不可遗漏）
        assertTrue(IssAutoStart.shouldRun(true, unknownState, 0L, now))
        assertTrue(IssAutoStart.shouldRun(true, null, 0L, now))

        // 4. 开关打开但启停已经确凿关闭，不重复执行
        assertFalse(IssAutoStart.shouldRun(true, closedState, 0L, now))

        // 5. 开关打开、启停开着，但在冷却中（2分钟前执行过），跳过
        assertFalse(IssAutoStart.shouldRun(true, openState, now - 2 * 60 * 1000L, now))

        // 6. 开关打开、启停开着，冷却已过（15分钟前执行过），允许执行
        assertTrue(IssAutoStart.shouldRun(true, openState, now - 15 * 60 * 1000L, now))
    }

    @Test
    fun `skipReason 生成可读原因`() {
        val now = 2_000_000L
        val closedState = IssControl.State(supported = true, raw = IssControl.OFF)
        val openState = IssControl.State(supported = true, raw = IssControl.ON)

        assertEquals("开关关闭", IssAutoStart.skipReason(false, openState, 0L, now))
        assertEquals("启停已确凿关闭", IssAutoStart.skipReason(true, closedState, 0L, now))
        assertTrue(IssAutoStart.skipReason(true, openState, now - 5000L, now).startsWith("冷却中"))
        assertEquals("", IssAutoStart.skipReason(true, openState, 0L, now))
    }
}
