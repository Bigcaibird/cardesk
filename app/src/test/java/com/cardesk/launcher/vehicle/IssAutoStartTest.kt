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

    // ================================================================== 第二次修复（12-02）

    /**
     * 真车时间线（诊断包 `summary.txt`，2026-12-02）。
     *
     * | 事件 | 墙上时钟 | 开机内 |
     * | --- | --- | --- |
     * | 上一次自动关闭（上一次开机） | 18:30:18 | 5s |
     * | 车机重启（点火循环） | — | 归零 |
     * | 本次开机 | 18:30:52 | 0s |
     * | 桌面冷启动触发 | 18:31:13 | 21s |
     *
     * 老代码在这里看到 `18:31:13 - 18:30:18 = 55s < 10min`，直接跳过，
     * 这一整个点火循环再没关过启停。
     */
    private object RealTimeline {
        const val LAST_AT = 1_796_207_418_156L          // 2026-12-02 18:30:18
        const val LAST_BOOT_AT = 1_796_207_413_156L     // 18:30:13（上一次开机）
        const val NOW_BOOT_AT = 1_796_207_452_156L      // 18:30:52（本次开机）

        val last = IssAutoStart.BootMark(bootCount = 41, uptimeMs = 5_000L, bootAtMs = LAST_BOOT_AT)
        val now = IssAutoStart.BootMark(bootCount = 42, uptimeMs = 21_000L, bootAtMs = NOW_BOOT_AT)
    }

    @Test
    fun `冷启动跨重启后冷却必须作废`() {
        val last = RealTimeline.last
        val now = RealTimeline.now
        val lastAt = RealTimeline.LAST_AT

        // 墙上时钟只差 55 秒 —— 老代码就是在这里被挡住的
        val wallGap = (now.bootAtMs + now.uptimeMs) - lastAt
        assertEquals(55_000L, wallGap)
        assertFalse("按老口径确实还在 10 分钟冷却里", IssAutoStart.cooldownElapsed(lastAt, now.bootAtMs + now.uptimeMs))

        // 但中间重启过，冷却必须作废
        assertTrue("开机次数变了就是重启过", IssAutoStart.rebootedSince(last, now))
        assertEquals(0L, IssAutoStart.cooldownRemainingMs(lastAt, last, now))

        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        assertTrue("冷启动后必须执行", IssAutoStart.shouldRun(true, openState, lastAt, last, now))
    }

    @Test
    fun `同一次开机内的冷却依然生效`() {
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        // 55 秒后、没重启
        val last = IssAutoStart.BootMark(bootCount = 42, uptimeMs = 5_000L, bootAtMs = RealTimeline.NOW_BOOT_AT)
        val now = IssAutoStart.BootMark(bootCount = 42, uptimeMs = 60_000L, bootAtMs = RealTimeline.NOW_BOOT_AT)
        val lastAt = RealTimeline.NOW_BOOT_AT + 5_000L

        assertFalse(IssAutoStart.rebootedSince(last, now))
        assertEquals(600_000L - 55_000L, IssAutoStart.cooldownRemainingMs(lastAt, last, now))
        assertFalse(IssAutoStart.shouldRun(true, openState, lastAt, last, now))
    }

    @Test
    fun `老版本留下的数据没有开机标记`() {
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        // 升级上来的用户：只有 iss_auto_last_at，另三个字段都是默认值
        val last = IssAutoStart.BootMark(IssAutoStart.UNKNOWN_BOOT_COUNT, 0L, 0L)
        val now = IssAutoStart.BootMark(42, 21_000L, RealTimeline.NOW_BOOT_AT)
        val lastAt = RealTimeline.LAST_AT

        assertFalse("判不了就不能乱判重启", IssAutoStart.rebootedSince(last, now))
        // 退化成老口径：55 秒仍在冷却里（只能等下一次开机或 10 分钟）
        assertEquals(600_000L - 55_000L, IssAutoStart.cooldownRemainingMs(lastAt, last, now))
        assertFalse(IssAutoStart.shouldRun(true, openState, lastAt, last, now))

        // 老记录 + RTC 回退：剩下的时间不能超过一个窗口（否则会「卡」好几天）
        val rtcBack = IssAutoStart.BootMark(
            IssAutoStart.UNKNOWN_BOOT_COUNT,
            21_000L,
            RealTimeline.LAST_AT - 12 * 60 * 60 * 1000L,
        )
        assertEquals(IssAutoStart.COOLDOWN_MS, IssAutoStart.cooldownRemainingMs(lastAt, last, rtcBack))
    }

    @Test
    fun `开机内单调时钟倒退也是重启`() {
        // 开机次数读不到（个别固件/权限收紧），只剩单调时钟可用
        val last = IssAutoStart.BootMark(IssAutoStart.UNKNOWN_BOOT_COUNT, 300_000L, 0L)
        val now = IssAutoStart.BootMark(IssAutoStart.UNKNOWN_BOOT_COUNT, 20_000L, 0L)
        assertTrue(IssAutoStart.rebootedSince(last, now))
    }

    @Test
    fun `上一次开机只跑了 5 秒时靠开机时刻识别重启`() {
        // 这正是真实时序：单调时钟「倒退」不成立（21s > 5s），只能看开机时刻
        val last = IssAutoStart.BootMark(IssAutoStart.UNKNOWN_BOOT_COUNT, 5_000L, 1_796_207_413_156L)
        val now = IssAutoStart.BootMark(IssAutoStart.UNKNOWN_BOOT_COUNT, 21_000L, 1_796_207_452_156L)
        assertTrue(IssAutoStart.rebootedSince(last, now))
    }

    @Test
    fun `熄火锁车三小时后重启再次执行`() {
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        val last = RealTimeline.last
        val lastAt = RealTimeline.LAST_AT
        // 锁车 3 小时后再点火：开机时刻整体后移 3 小时
        val now = IssAutoStart.BootMark(
            bootCount = 42,
            uptimeMs = 30_000L,
            bootAtMs = RealTimeline.LAST_BOOT_AT + 3 * 60 * 60 * 1000L,
        )

        assertTrue(IssAutoStart.rebootedSince(last, now))
        assertEquals(0L, IssAutoStart.cooldownRemainingMs(lastAt, last, now))
        assertTrue(IssAutoStart.shouldRun(true, openState, lastAt, last, now))
    }

    @Test
    fun `撞上时钟回退也不会把冷却拖长`() {
        // 车机 RTC 没电池/复位，重启后墙上时钟比上次记录**更早**：
        // 光看 now - lastAt 会得到负数，冷却看起来「还剩十几个小时」。
        val last = RealTimeline.last
        val now = IssAutoStart.BootMark(
            bootCount = 42,
            uptimeMs = 30_000L,
            bootAtMs = RealTimeline.LAST_BOOT_AT - 24 * 60 * 60 * 1000L,
        )
        assertTrue("重启过的记录不能按墙上时钟算", IssAutoStart.rebootedSince(last, now))
        assertEquals(0L, IssAutoStart.cooldownRemainingMs(RealTimeline.LAST_AT, last, now))
    }

    @Test
    fun `未确认次数越多退避越长且封顶十分钟`() {
        assertEquals(0L, IssAutoStart.backoffMs(0))
        assertEquals(60_000L, IssAutoStart.backoffMs(1))
        assertEquals(120_000L, IssAutoStart.backoffMs(2))
        assertEquals(240_000L, IssAutoStart.backoffMs(3))
        assertEquals(480_000L, IssAutoStart.backoffMs(4))
        assertEquals(IssAutoStart.COOLDOWN_MS, IssAutoStart.backoffMs(5))
        assertEquals(IssAutoStart.COOLDOWN_MS, IssAutoStart.backoffMs(99))
    }

    @Test
    fun `冷却窗口按确定性分三档`() {
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        val unknownState = IssControl.State(supported = false, raw = IssControl.ON)
        val closedState = IssControl.State(supported = true, raw = IssControl.OFF)

        // 上次没确认 → 退避
        assertEquals(120_000L, IssAutoStart.effectiveCooldownMs(openState, 2))
        // 明确还开着 → 60 秒就重试（发动机重启把它重置了，不用等十分钟）
        assertEquals(IssAutoStart.RETRY_COOLDOWN_MS, IssAutoStart.effectiveCooldownMs(openState, 0))
        // 读不到 / 已关闭 → 正常十分钟
        assertEquals(IssAutoStart.COOLDOWN_MS, IssAutoStart.effectiveCooldownMs(unknownState, 0))
        assertEquals(IssAutoStart.COOLDOWN_MS, IssAutoStart.effectiveCooldownMs(closedState, 0))
    }

    @Test
    fun `回读明确开着时两分钟就会再试一次`() {
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        val bootAt = RealTimeline.NOW_BOOT_AT
        val last = IssAutoStart.BootMark(42, 5_000L, bootAt)
        val now = IssAutoStart.BootMark(42, 5_000L + 120_000L, bootAt)
        val lastAt = bootAt + 5_000L

        // 老口径：两分钟 < 十分钟 → 跳过（用户投诉的「整个行程都不关」）
        assertFalse(IssAutoStart.shouldRun(true, openState, lastAt, lastAt + 120_000L))
        // 新口径：既然回读明确是「开着」，一分钟后就该重试
        assertTrue(IssAutoStart.shouldRun(true, openState, lastAt, last, now))
    }

    @Test
    fun `连续未确认时按退避拉长间隔`() {
        val unknownState = IssControl.State(supported = false, raw = IssControl.ON)
        val bootAt = RealTimeline.NOW_BOOT_AT
        val last = IssAutoStart.BootMark(42, 5_000L, bootAt)
        val lastAt = bootAt + 5_000L

        // 已经连挂 4 次 → 退避 8 分钟，第 5 分钟还不该动
        val at5min = IssAutoStart.BootMark(42, 5_000L + 300_000L, bootAt)
        assertFalse(IssAutoStart.shouldRun(true, unknownState, lastAt, last, at5min, unconfirmed = 4))
        // 第 9 分钟可以再试
        val at9min = IssAutoStart.BootMark(42, 5_000L + 540_000L, bootAt)
        assertTrue(IssAutoStart.shouldRun(true, unknownState, lastAt, last, at9min, unconfirmed = 4))
    }

    @Test
    fun `skipReason 带上未确认次数`() {
        val openState = IssControl.State(supported = true, raw = IssControl.ON)
        val bootAt = RealTimeline.NOW_BOOT_AT
        val last = IssAutoStart.BootMark(42, 5_000L, bootAt)
        val now = IssAutoStart.BootMark(42, 15_000L, bootAt)
        val reason = IssAutoStart.skipReason(true, openState, bootAt + 5_000L, last, now, unconfirmed = 1)
        assertTrue(reason.startsWith("冷却中"))
        assertTrue("排障要知道挂过几次", reason.contains("未确认 1 次"))
    }

    @Test
    fun `信号没就绪时不算可读`() {
        // 冷启动那几秒：功能号在、信号没上来，厂商返回默认值 1
        assertFalse(IssAutoStart.isReadable(IssControl.State(supported = false, raw = IssControl.ON)))
        assertFalse(IssAutoStart.isReadable(IssControl.State(supported = null, raw = null)))
        assertFalse(IssAutoStart.isReadable(null))
        // 读到 0 或「1 + 固件确认有信号」才算可读
        assertTrue(IssAutoStart.isReadable(IssControl.State(supported = false, raw = IssControl.OFF)))
        assertTrue(IssAutoStart.isReadable(IssControl.State(supported = true, raw = IssControl.ON)))
    }

    @Test
    fun `只在通电或行驶时才下发`() {
        assertTrue(IssAutoStart.isPowered(AdaptapiSensors.IGNITION_ACTIVE))
        assertTrue(IssAutoStart.isPowered(AdaptapiSensors.IGNITION_DRIVING))
        assertFalse(IssAutoStart.isPowered(AdaptapiSensors.IGNITION_INACTIVE))
        assertFalse(IssAutoStart.isPowered(AdaptapiSensors.IGNITION_CONVENIENCE))
        assertFalse(IssAutoStart.isPowered(AdaptapiSensors.IGNITION_ABANDON))
        // 读不到点火状态 → 放行（宁可多试，不要整段不执行）
        assertTrue(IssAutoStart.isPowered(null))
    }
}
