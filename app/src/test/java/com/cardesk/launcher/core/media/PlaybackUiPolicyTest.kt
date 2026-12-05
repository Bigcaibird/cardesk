package com.cardesk.launcher.core.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第九十七轮：真机诊断包（4183）里 wecarflow 缓冲时 PLAYING + position 卡 2.5s，
 * 老逻辑直接改判暂停 → 播放键图标来回跳。这里的口径是：
 * 短暂卡顿不算暂停，长时间停滞（STALL_UI_MS 以上）才算。
 *
 * 第三百三十四轮再加一条：**位置是地面真相** ——
 * 蓝牙会话（AVRCP）自报的播放态会自己翻，但位置一直在往前走，
 * 所以「位置在推进」⇒ 界面显示在放，不看会话自报的状态。
 */
class PlaybackUiPolicyTest {

    @Test
    fun playingWithoutStall_isPlaying() {
        assertTrue(PlaybackUiPolicy.uiPlaying(observedPlaying = true, advancing = true, stalledMs = 0L))
    }

    @Test
    fun shortBufferingStall_staysPlaying() {
        // 关键回归：2.5s 的缓冲卡顿在真机上很常见，不能把界面改成「暂停」
        assertTrue(PlaybackUiPolicy.uiPlaying(observedPlaying = true, advancing = true, stalledMs = 2_500L))
        assertTrue(PlaybackUiPolicy.uiPlaying(observedPlaying = true, advancing = true, stalledMs = 5_999L))
    }

    @Test
    fun longStall_isTreatedAsPaused() {
        assertFalse(
            PlaybackUiPolicy.uiPlaying(observedPlaying = true, advancing = true, stalledMs = PlaybackUiPolicy.STALL_UI_MS),
        )
        assertFalse(PlaybackUiPolicy.uiPlaying(observedPlaying = true, advancing = true, stalledMs = 30_000L))
    }

    @Test
    fun pausedSession_isPausedRegardlessOfStall() {
        assertFalse(PlaybackUiPolicy.uiPlaying(observedPlaying = false, advancing = false, stalledMs = 0L))
        assertFalse(PlaybackUiPolicy.uiPlaying(observedPlaying = false, advancing = false, stalledMs = 2_500L))
    }

    /**
     * 蓝牙现场（真车 2026-12-05）：会话自报 PAUSED，但**位置一直在往前走**。
     *
     * 这时歌确实在放 ⇒ 界面必须显示「在放」，
     * 否则播放键会跟着会话自报的状态一起翻（用户反馈的「一直在跳」）。
     */
    @Test
    fun sessionSaysPaused_butPositionAdvances_isPlaying() {
        assertTrue(PlaybackUiPolicy.uiPlaying(observedPlaying = false, advancing = true, stalledMs = 0L))
        assertTrue(PlaybackUiPolicy.uiPlaying(observedPlaying = false, advancing = true, stalledMs = 3_000L))
    }

    /**
     * 反过来：会话自报 PLAYING，但位置长时间不动 ⇒ 真没在放（卡死 / 假播放）。
     */
    @Test
    fun sessionSaysPlaying_butPositionFrozen_isPausedAfterStallUi() {
        assertTrue(
            "停滞还没到 UI 阈值时，先按会话自报的处理",
            PlaybackUiPolicy.uiPlaying(observedPlaying = true, advancing = false, stalledMs = 2_500L),
        )
        assertFalse(
            PlaybackUiPolicy.uiPlaying(observedPlaying = true, advancing = false, stalledMs = PlaybackUiPolicy.STALL_UI_MS),
        )
    }

    @Test
    fun clearGrace_coversOneRescanWindow() {
        // 会话消失的宽限期必须覆盖 2.5s 周扫的一次空窗，否则界面会在
        // 「暂无播放」和歌名之间来回跳
        assertTrue(MusicController.NULL_SESSION_CLEAR_MS >= 2_500L)
    }
}
