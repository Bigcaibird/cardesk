package com.cardesk.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「局域网传输自动开启热点」纯 JVM 单测（第 19 项 Phase 1）。
 *
 * 覆盖验收要求的四条主路径：
 * 1. 热点已开 + 已有地址 → 不重复下发开启指令，直接就绪；
 * 2. 热点没开 → 自动开一次、显示「正在自动开启」、等热点状态、等到 IP 后刷新地址；
 * 3. 开启失败 → 宽限后降级为「请手动开启」，不崩溃；
 * 4. 关闭页面 → 轮询立即停止，不再回调，也不会去关热点。
 *
 * 另覆盖单飞令牌（连点 / 页面重建不重复开热点）与地址判据。
 */
class LanTransferAutoHotspotTest {

    private class FakeDeps(
        var hotspot: Boolean,
        var ip: String = "",
        var enableResult: Boolean = true,
        var enableTurnsHotspotOn: Boolean = true,
    ) : LanTransferAutoHotspotRunner.Deps {

        val hints = mutableListOf<String>()
        var readyUrl: String? = null
        var degradedText: String? = null
        var enableCalls = 0
        var cancelled = false
        var ticks = 0
        var ipAppearsAfterTicks = Int.MAX_VALUE
        var cancelAfterTicks = Int.MAX_VALUE
        var url = "http://192.168.43.1:18765/?t=token"

        override fun isCancelled(): Boolean = cancelled

        override fun isHotspotActive(): Boolean = hotspot

        override fun enableHotspot(): Boolean {
            enableCalls++
            if (enableResult && enableTurnsHotspotOn) hotspot = true
            return enableResult
        }

        override fun lanIp(): String = ip

        override fun url(): String = url

        override fun sleep(ms: Long) {
            ticks++
            if (ticks >= ipAppearsAfterTicks) ip = "192.168.43.1"
            if (ticks >= cancelAfterTicks) cancelled = true
        }

        override fun onHint(text: String) {
            hints += text
        }

        override fun onReady(url: String) {
            readyUrl = url
        }

        override fun onDegraded(text: String) {
            degradedText = text
        }
    }

    @Test
    fun hotspotAlreadyOn_withIp_isReadyWithoutEnabling() {
        val deps = FakeDeps(hotspot = true, ip = "192.168.43.1")

        LanTransferAutoHotspotRunner(deps).run()

        assertEquals(0, deps.enableCalls)
        assertEquals(deps.url, deps.readyUrl)
        assertNull(deps.degradedText)
        assertTrue(deps.hints.isEmpty())
    }

    @Test
    fun hotspotOnWithoutIp_waitsForIpThenReportsReady() {
        val deps = FakeDeps(hotspot = true, ip = "")
        deps.ipAppearsAfterTicks = 2

        LanTransferAutoHotspotRunner(deps).run()

        assertEquals(0, deps.enableCalls)
        assertEquals(listOf(LanTransferAutoHotspotPolicy.HINT_WAITING_IP), deps.hints)
        assertEquals(deps.url, deps.readyUrl)
        assertNull(deps.degradedText)
    }

    @Test
    fun hotspotOff_enablesOnceThenWaitsForIpAndRefreshesAddress() {
        val deps = FakeDeps(hotspot = false, ip = "")
        deps.ipAppearsAfterTicks = 2

        LanTransferAutoHotspotRunner(deps).run()

        assertEquals(1, deps.enableCalls)
        assertEquals(
            listOf(
                LanTransferAutoHotspotPolicy.HINT_ENABLING,
                LanTransferAutoHotspotPolicy.HINT_WAITING_IP,
            ),
            deps.hints,
        )
        assertEquals(deps.url, deps.readyUrl)
        assertNull(deps.degradedText)
        assertTrue(deps.hotspot)
    }

    @Test
    fun enableFailure_degradesAfterGraceWithoutCrash() {
        val deps = FakeDeps(hotspot = false, ip = "", enableResult = false)

        LanTransferAutoHotspotRunner(deps).run()

        assertEquals(1, deps.enableCalls)
        assertEquals(listOf(LanTransferAutoHotspotPolicy.HINT_ENABLING), deps.hints)
        assertNull(deps.readyUrl)
        assertEquals(LanTransferAutoHotspotPolicy.HINT_DEGRADED, deps.degradedText)
        assertFalse(deps.hotspot)
    }

    @Test
    fun enableReportsFailureButIpAppears_graceRescuesToReady() {
        // 有些 ROM 的 getWifiApState 回读不可靠：指令返回失败，热点其实已经拉起
        val deps = FakeDeps(hotspot = false, ip = "", enableResult = false)
        deps.ipAppearsAfterTicks = 1

        LanTransferAutoHotspotRunner(deps).run()

        assertEquals(1, deps.enableCalls)
        assertEquals(deps.url, deps.readyUrl)
        assertNull(deps.degradedText)
    }

    @Test
    fun cancelledBeforeStart_doesNothing() {
        val deps = FakeDeps(hotspot = false).apply { cancelled = true }

        LanTransferAutoHotspotRunner(deps).run()

        assertEquals(0, deps.enableCalls)
        assertTrue(deps.hints.isEmpty())
        assertNull(deps.readyUrl)
        assertNull(deps.degradedText)
    }

    @Test
    fun cancelledWhileWaitingIp_stopsWithoutCallbacks() {
        val deps = FakeDeps(hotspot = true, ip = "")
        deps.cancelAfterTicks = 2

        LanTransferAutoHotspotRunner(deps).run()

        assertEquals(listOf(LanTransferAutoHotspotPolicy.HINT_WAITING_IP), deps.hints)
        assertNull(deps.readyUrl)
        assertNull(deps.degradedText)
        assertTrue(deps.ticks <= 2)
    }

    @Test
    fun gate_allowsOnlyOneRunnerAndCancelInvalidatesOldToken() {
        val gate = AutoHotspotGate()
        val first = gate.begin()
        assertTrue(first != null)
        assertTrue(gate.isCurrent(first!!))
        assertNull(gate.begin())

        gate.finish(first)
        val second = gate.begin()
        assertTrue(second != null)
        assertTrue(gate.isCurrent(second!!))
        assertFalse(gate.isCurrent(first))

        gate.cancel()
        assertFalse(gate.isCurrent(second))
        // 取消后可以重新开始（比如用户重新打开页面）
        val third = gate.begin()
        assertTrue(third != null)
    }

    @Test
    fun isLanIpReady_rejectsLoopbackAndEmpty() {
        assertTrue(LanTransferAutoHotspotPolicy.isLanIpReady("192.168.43.1"))
        assertTrue(LanTransferAutoHotspotPolicy.isLanIpReady(" 10.0.0.2 "))
        assertFalse(LanTransferAutoHotspotPolicy.isLanIpReady(""))
        assertFalse(LanTransferAutoHotspotPolicy.isLanIpReady("   "))
        assertFalse(LanTransferAutoHotspotPolicy.isLanIpReady(null))
        assertFalse(LanTransferAutoHotspotPolicy.isLanIpReady("127.0.0.1"))
        assertFalse(LanTransferAutoHotspotPolicy.isLanIpReady("0.0.0.0"))
    }
}
