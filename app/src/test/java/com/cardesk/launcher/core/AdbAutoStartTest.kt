package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「开机自动 ADB」执行器的**纯逻辑**单测（修复 2.0.16-preview 真车反馈）。
 *
 * 覆盖三组：
 * 1. **链路顺序**：必须与手动按钮一致 —— 开调试 → 切 USB 功能位 →（可选）切无线端口；
 *    只开无线时，adbd 没起来要先借 USB 功能位点火。
 * 2. **一次开机只做一次**：两个触发点（开机广播 / 桌面启动）共用落盘记录；
 *    成功过就跳过，失败留冷却，换开机才重来。
 * 3. **失败可见**：写成功不等于生效，回读不通过要退避重试，最后把
 *    「试了几次、哪一段没确认」落盘 —— 下一次诊断包能直接看出卡点。
 */
class AdbAutoStartTest {

    // ------------------------------------------------------------- 链路顺序

    @Test
    fun bothSwitchesOffDoesNothing() {
        val actions = FakeActions()
        val store = FakeLatchStore()

        val result = runner(actions, store).run(AdbAutoStart.plan(false, false), "桌面启动")

        assertTrue("没开开关应当跳过", result.skipped)
        assertFalse(result.ran)
        assertTrue("不该碰任何系统状态", actions.calls.isEmpty())
        assertNull(store.latch)
    }

    @Test
    fun autoDebugTurnsOnUsbFunctionLikeManualButton() {
        val actions = FakeActions()
        val store = FakeLatchStore()

        val result = runner(actions, store).run(AdbAutoStart.plan(adbAuto = true, wirelessAuto = false), "开机广播")

        assertEquals(
            "自动链路必须和手动「开启 USB 调试」一致：先开调试，再切 USB 功能位",
            listOf("debug", "usb"),
            actions.calls,
        )
        assertTrue(result.ok)
        assertEquals(1, result.attempts)
        assertTrue(result.usbVerified)
        assertNotNull("成功必须落盘，供第二个触发点去重", store.latch)
        assertTrue(store.latch!!.ok)
    }

    @Test
    fun wirelessAutoAlsoSwitchesPortAfterUsb() {
        val actions = FakeActions()
        val store = FakeLatchStore()

        val result = runner(actions, store).run(AdbAutoStart.plan(true, true), "开机广播")

        assertEquals(listOf("debug", "usb", "wireless"), actions.calls)
        assertTrue(result.ok)
        assertTrue(result.wirelessVerified)
    }

    @Test
    fun wirelessOnlyKicksUsbWhenPortStillClosed() {
        val actions = FakeActions()
        // 第一次切完端口还没起来（adbd 没跑）→ 触发「借 USB 功能位点火」
        actions.wirelessReadyOverrides += false
        val store = FakeLatchStore()

        val result = runner(actions, store).run(AdbAutoStart.plan(false, true), "开机广播")

        assertEquals(
            "只开无线时 adbd 可能没起：先切端口 → 借 USB 功能位点火 → 再切一次端口",
            listOf("debug", "wireless", "usb", "wireless"),
            actions.calls,
        )
        assertTrue(result.ok)
        assertTrue(result.wirelessVerified)
        assertTrue(result.usbVerified)
    }

    // ------------------------------------------------------------- 一次开机只做一次

    @Test
    fun secondTriggerInSameBootIsSkipped() {
        val actions = FakeActions()
        val store = FakeLatchStore()
        val clock = FakeClock(bootCount = 7, bootMs = 60_000L, now = 1_000_000L)
        val first = runner(actions, store, clock).run(AdbAutoStart.plan(true, true), "开机广播")
        assertTrue(first.ok)
        actions.calls.clear()

        // 桌面冷启动紧跟开机广播（+8 秒、同一次开机）
        clock.bootMs = 68_000L
        clock.now = 1_008_000L
        val second = runner(actions, store, clock).run(AdbAutoStart.plan(true, true), "桌面启动")

        assertTrue(second.skipped)
        assertTrue(second.ok)
        assertTrue("已经成功过就不该再动系统状态", actions.calls.isEmpty())
        assertTrue(second.title.contains("本次开机"))
    }

    @Test
    fun newBootRunsAgain() {
        val actions = FakeActions()
        val store = FakeLatchStore()
        val clock = FakeClock(bootCount = 7, bootMs = 60_000L, now = 1_000_000L)
        runner(actions, store, clock).run(AdbAutoStart.plan(true, false), "开机广播")
        actions.calls.clear()

        // 重启：开机次数 +1，单调时钟归零
        clock.bootCount = 8
        clock.bootMs = 5_000L
        clock.now = 2_000_000L
        val second = runner(actions, store, clock).run(AdbAutoStart.plan(true, false), "开机广播")

        assertFalse(second.skipped)
        assertTrue(second.ok)
        assertEquals(listOf("debug", "usb"), actions.calls)
        assertEquals(8, store.latch!!.bootCount)
    }

    @Test
    fun sameBootFallsBackToMonotonicClockWhenBootCountMissing() {
        // 有些 ROM 读不到 boot_count（-1）—— 只能靠单调时钟回退判断重启
        val previous = latch(bootCount = -1, bootMs = 120_000L)
        assertTrue(AdbAutoRunner.sameBoot(previous, -1, 130_000L))
        assertFalse("elapsedRealtime 明显回退 = 重启过", AdbAutoRunner.sameBoot(previous, -1, 3_000L))
    }

    @Test
    fun sameBootToleratesSmallClockJitter() {
        // 重启后 10 秒内又被触发时，elapsedRealtime 可能刚好比上次记录略小 —— 容差内算同一次开机
        val previous = latch(bootMs = 20_000L)
        assertTrue(AdbAutoRunner.sameBoot(previous, 3, 10_000L))
        assertFalse(AdbAutoRunner.sameBoot(previous, 3, 4_000L))
    }

    @Test
    fun upgradesFromUsbOnlyToWirelessInSameBoot() {
        val actions = FakeActions()
        val store = FakeLatchStore()
        val clock = FakeClock(bootCount = 7, bootMs = 60_000L, now = 1_000_000L)
        runner(actions, store, clock).run(AdbAutoStart.plan(true, false), "开机广播")
        actions.calls.clear()

        // 用户开机后才把「无线 ADB 自启」也打开：同一次开机也要补上，不能拿旧记录糊弄
        clock.bootMs = 90_000L
        clock.now = 1_030_000L
        val second = runner(actions, store, clock).run(AdbAutoStart.plan(true, true), "桌面启动")

        assertFalse(second.skipped)
        assertEquals(listOf("debug", "usb", "wireless"), actions.calls)
        assertTrue(second.wirelessVerified)
    }

    // ------------------------------------------------------------- 失败与重试

    @Test
    fun retriesAfterTransientVerificationFailure() {
        val actions = FakeActions()
        actions.usbReadyOverrides += false
        val store = FakeLatchStore()
        val sleeps = mutableListOf<Long>()

        val result = runner(actions, store, sleeps = sleeps).run(AdbAutoStart.plan(true, false), "开机广播")

        assertTrue(result.ok)
        assertEquals("第一次没过校验要重试", 2, result.attempts)
        assertEquals(listOf("debug", "usb", "debug", "usb"), actions.calls)
        assertEquals("重试前要退避", 1, sleeps.size)
    }

    @Test
    fun givesUpAfterMaxAttemptsAndPersistsFailure() {
        val actions = FakeActions()
        repeat(AdbAutoStart.MAX_ATTEMPTS) { actions.usbReadyOverrides += false }
        val store = FakeLatchStore()
        val sleeps = mutableListOf<Long>()

        val result = runner(actions, store, sleeps = sleeps).run(AdbAutoStart.plan(true, false), "开机广播")

        assertFalse(result.ok)
        assertTrue(result.ran)
        assertEquals(AdbAutoStart.MAX_ATTEMPTS, result.attempts)
        assertEquals("重试之间各睡一次，最后一次后不再等", AdbAutoStart.MAX_ATTEMPTS - 1, sleeps.size)
        assertNotNull(store.latch)
        assertFalse("失败也要落盘 —— 否则诊断分不清「没触发」和「触发失败」", store.latch!!.ok)
        assertEquals(AdbAutoStart.MAX_ATTEMPTS, store.latch!!.attempts)
        assertTrue(result.detail.contains("共尝试"))
        assertTrue("失败详情要写清哪一段没确认", result.detail.contains("adb=未确认"))
    }

    @Test
    fun debugFailureSkipsUsbAndRetries() {
        val actions = FakeActions()
        actions.debugOutcome = AdbOutcome(false, "调试开关写入失败", "adb_enabled 回读不一致")
        val store = FakeLatchStore()

        val result = runner(actions, store).run(AdbAutoStart.plan(true, true), "桌面启动")

        assertEquals("调试开关都没开成，就不该去切 USB / 端口", 0, actions.calls.count { it == "usb" })
        assertEquals(AdbAutoStart.MAX_ATTEMPTS, actions.calls.count { it == "debug" })
        assertFalse(result.ok)
        assertEquals("调试开关写入失败", result.title)
    }

    @Test
    fun failureCooldownSkipsSecondTrigger() {
        val actions = FakeActions()
        repeat(AdbAutoStart.MAX_ATTEMPTS) { actions.usbReadyOverrides += false }
        val store = FakeLatchStore()
        val clock = FakeClock(bootCount = 7, bootMs = 60_000L, now = 1_000_000L)
        runner(actions, store, clock).run(AdbAutoStart.plan(true, false), "开机广播")
        actions.calls.clear()

        // 桌面启动 30 秒后到：冷却期内不再折腾 adbd
        clock.bootMs = 90_000L
        clock.now = 1_030_000L
        val second = runner(actions, store, clock).run(AdbAutoStart.plan(true, false), "桌面启动")

        assertTrue(second.skipped)
        assertTrue(actions.calls.isEmpty())
        assertTrue(second.title.contains("不足"))
    }

    @Test
    fun failureCooldownExpires() {
        val actions = FakeActions()
        repeat(AdbAutoStart.MAX_ATTEMPTS) { actions.usbReadyOverrides += false }
        val store = FakeLatchStore()
        val clock = FakeClock(bootCount = 7, bootMs = 60_000L, now = 1_000_000L)
        runner(actions, store, clock).run(AdbAutoStart.plan(true, false), "开机广播")
        actions.calls.clear()

        clock.bootMs = 200_000L
        clock.now = 1_000_000L + AdbAutoStart.FAIL_RETRY_COOLDOWN_MS + 1
        val second = runner(actions, store, clock).run(AdbAutoStart.plan(true, false), "桌面启动")

        assertFalse(second.skipped)
        assertTrue(second.ok)
    }

    // ------------------------------------------------------------- 假实现

    private class FakeClock(
        var bootCount: Int,
        var bootMs: Long,
        var now: Long,
    )

    private fun runner(
        actions: FakeActions,
        store: FakeLatchStore,
        clock: FakeClock = FakeClock(bootCount = 3, bootMs = 60_000L, now = 1_000_000L),
        sleeps: MutableList<Long> = mutableListOf(),
    ) = AdbAutoRunner(
        actions = actions,
        store = store,
        bootCount = { clock.bootCount },
        bootMs = { clock.bootMs },
        nowMs = { clock.now },
        sleeper = { sleeps += it },
    )

    private fun latch(bootCount: Int = 3, bootMs: Long = 60_000L) = AdbAutoLatch(
        bootCount = bootCount,
        bootMs = bootMs,
        atMs = 1_000_000L,
        trigger = "开机广播",
        ok = false,
        usbVerified = false,
        wirelessVerified = false,
        attempts = AdbAutoStart.MAX_ATTEMPTS,
        title = "自动 ADB 未完成",
        detail = "",
    )

    private class FakeLatchStore : AdbAutoLatchStore {
        var latch: AdbAutoLatch? = null
        override fun load(): AdbAutoLatch? = latch
        override fun save(latch: AdbAutoLatch) {
            this.latch = latch
        }
    }

    private class FakeActions : AdbAutoActions {

        val calls = mutableListOf<String>()

        var debugOutcome = AdbOutcome(true, "调试开关已开启", "3 项已写入并回读")
        var usbOutcome = AdbOutcome(true, "USB 接口已切到 ADB", "")

        /** 当前系统侧「可调试」状态（`adb_enabled` + adbd/功能位）。 */
        var usbReady = true

        /** 5555 当前是否接受连接；切过无线端口后默认会打开（除非测试故意让它不打开）。 */
        var wirelessOpen = false
        var wirelessOpensOnEnable = true

        /** 需要模拟「第一次没通过校验」时按次覆盖，取空后回落到状态值。 */
        val usbReadyOverrides = ArrayDeque<Boolean>()
        val wirelessReadyOverrides = ArrayDeque<Boolean>()

        var adbd = "running"

        override fun enableDebug(): AdbOutcome {
            calls += "debug"
            return debugOutcome
        }

        override fun enableUsb(): AdbOutcome {
            calls += "usb"
            return usbOutcome
        }

        override fun enableWireless(): AdbOutcome {
            calls += "wireless"
            if (wirelessOpensOnEnable) wirelessOpen = true
            return AdbOutcome(true, "无线端口已切到 5555", "")
        }

        override fun usbReady(): Boolean =
            if (usbReadyOverrides.isNotEmpty()) usbReadyOverrides.removeFirst() else usbReady

        override fun wirelessReady(): Boolean =
            if (wirelessReadyOverrides.isNotEmpty()) wirelessReadyOverrides.removeFirst() else wirelessOpen

        override fun adbdState(): String = adbd
    }
}
