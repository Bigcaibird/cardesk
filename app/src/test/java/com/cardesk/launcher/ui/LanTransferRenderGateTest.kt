package com.cardesk.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「局域网传输」页渲染闸门的纯 JVM 单测（第 19 项 Phase 1 闪屏修复）。
 *
 * 覆盖验收里点名的三件事：
 *  - 重复相同状态不触发刷新；
 *  - IP 未就绪 → 就绪只刷新**一次**（就绪要立刻上屏，不能等去抖窗口）；
 *  - 热点状态抖动（就绪 ↔ 未就绪来回跳）被去抖。
 *
 * 闸门不碰 Android，时间由调用方传入 —— 所以这些用例可以直接 `offer(state, t)`。
 */
class LanTransferRenderGateTest {

    private val root = "/storage/emulated/0/Download/CarDesk"

    private fun running(ready: Boolean, hint: String = "", address: String? = null) =
        LanTransferPageState(
            running = true,
            ipReady = ready,
            address = address ?: if (ready) "http://192.168.5.1:18765/?t=abcdef123456" else "",
            hint = hint,
            rootPath = root,
        )

    private fun stopped(hint: String = "") =
        LanTransferPageState(false, false, "", hint, root)

    @Test
    fun `相同状态重复提交只重绘一次`() {
        val gate = LanTransferRenderGate()
        val state = running(ready = false, hint = "正在自动开启车机热点…")

        assertTrue("首帧必须画", gate.offer(state, 0L))
        assertFalse(gate.offer(state, 100L))
        assertFalse(gate.offer(state, 200L))
        assertFalse(gate.offer(state, 900L))
        assertEquals(state, gate.current)
    }

    @Test
    fun `IP 未就绪到就绪只重绘一次_且立刻上屏`() {
        val gate = LanTransferRenderGate()
        val waiting = running(ready = false, hint = "热点已开启，正在等待局域网地址…")
        val ready = running(ready = true)

        assertTrue(gate.offer(waiting, 0L))
        // 轮询每 700ms 一次，状态没变就不该画
        assertFalse(gate.offer(waiting, 700L))
        assertFalse(gate.offer(waiting, 1_400L))
        // 地址终于拿到：去抖窗口不该拖住二维码
        assertTrue(gate.offer(ready, 1_450L))
        // 之后重复的 onReady / ensure / 轮询回调全部丢弃
        assertFalse(gate.offer(ready, 1_500L))
        assertFalse(gate.offer(ready, 2_150L))
        assertEquals(ready, gate.current)
        assertNull(gate.pendingState)
    }

    @Test
    fun `就绪状态抖动在保持窗口内被去抖`() {
        val gate = LanTransferRenderGate()
        val waiting = running(ready = false, hint = "热点已开启，正在等待局域网地址…")
        val ready = running(ready = true)

        assertTrue(gate.offer(waiting, 0L))
        assertTrue(gate.offer(ready, 700L)) // 真实跃迁：立刻画
        // 刚就绪又掉回未就绪（一次轮询的抖动）—— 不许画出来
        assertFalse(gate.offer(waiting, 1_000L))
        assertEquals(waiting, gate.pendingState)
        // 下一个轮询又回到就绪：与屏幕上这一帧相同，什么都不用做
        assertFalse(gate.offer(ready, 1_300L))
        assertNull("抖回来以后 pending 必须清掉", gate.pendingState)
        assertEquals(ready, gate.current)
    }

    @Test
    fun `抖动持续超过保持窗口后仍然落定`() {
        val gate = LanTransferRenderGate()
        val waiting = running(ready = false)
        val ready = running(ready = true)

        assertTrue(gate.offer(waiting, 0L))
        assertTrue(gate.offer(ready, 700L))
        assertFalse(gate.offer(waiting, 1_000L))
        // 还在窗口里：继续压住，并给出复检时间
        assertFalse(gate.offer(waiting, 1_300L))
        assertEquals(300L, gate.recheckInMs(1_300L))
        // 窗口结束（900ms）后同一状态可以落定 —— 真实变化不会被永久吞掉
        assertTrue(gate.offer(waiting, 1_600L))
        assertEquals(waiting, gate.current)
        assertEquals(0L, gate.recheckInMs(1_600L))
    }

    @Test
    fun `没有待复检状态时不需要复检`() {
        val gate = LanTransferRenderGate()
        gate.offer(running(ready = true), 0L)
        assertEquals(0L, gate.recheckInMs(10_000L))
    }

    @Test
    fun `用户直接操作可以强制落定`() {
        val gate = LanTransferRenderGate()
        val waiting = running(ready = false)
        val ready = running(ready = true)

        assertTrue(gate.offer(waiting, 0L))
        assertTrue(gate.offer(ready, 700L))
        // 就绪后马上又掉回未就绪：正常会被压住
        assertFalse(gate.offer(waiting, 800L))
        // 但用户点了「停止服务」，这一帧必须立刻出现
        gate.force(stopped(), 820L)
        assertEquals(stopped(), gate.current)
        assertEquals(0L, gate.recheckInMs(820L))
    }

    @Test
    fun `提示文案变化会重绘`() {
        val gate = LanTransferRenderGate()
        assertTrue(gate.offer(stopped(hint = ""), 0L))
        // 自动热点进入「正在开启」是真实的状态变化，必须让用户看到
        assertTrue(gate.offer(stopped(hint = LanTransferAutoHotspotPolicy.HINT_ENABLING), 350L))
        assertEquals(
            LanTransferAutoHotspotPolicy.HINT_ENABLING,
            gate.current?.hint,
        )
    }

    @Test
    fun `就绪后状态行给出地址_未就绪时只画提示`() {
        val ready = running(ready = true)
        assertTrue(ready.showQr)
        assertTrue(ready.statusText.contains("http://192.168.5.1:18765/?t=abcdef123456"))
        assertTrue(ready.statusText.contains("目录：$root"))
        assertEquals("停止服务", ready.toggleText)

        val waiting = running(ready = false, hint = "热点已开启，正在等待局域网地址…")
        assertFalse(waiting.showQr)
        assertTrue(waiting.statusText.startsWith("热点已开启，正在等待局域网地址…"))
        assertFalse(waiting.qrHintText.contains("扫"))
    }

    @Test
    fun `未运行时二维码不出现_并给出启动说明`() {
        val stopped = stopped()
        assertFalse(stopped.showQr)
        assertTrue(stopped.statusText.startsWith("未启动。"))
        assertEquals("启动局域网传输", stopped.toggleText)
        assertEquals("启动服务后这里会出现二维码", stopped.qrHintText)
    }
}
