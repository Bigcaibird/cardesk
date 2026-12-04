package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 媒体键目标活性单测（[MediaTargetLiveness]）。
 *
 * 这一轮修的是「缓存会话已失效，按 85 反而把播放器拉起来」：
 * tracker 的 controller 是缓存的，播放器被 force-stop 后系统已经销毁会话，
 * 但 2.5s 重扫之前缓存还在 —— 必须在下发前判死，并按「无会话」吞键。
 *
 * 这里钉死两层：
 * 1. 哪些播放态 / 枚举结果算「还能下发」；
 * 2. 缓存失效时 [MediaKeyRoute] 的决策必须是 CONSUME（只有 HANDLE 会真正下发），
 *    绝不能是 HANDLE。
 */
class MediaTargetLivenessTest {

    // ------------------------------------------------------------ 播放态边界

    @Test
    fun noPlaybackState_isNotUsable() {
        // 从没收到过 playbackState：不知道对方是什么状态，不能当目标。
        assertFalse(MediaTargetLiveness.isUsable(playbackState = null, listedInActiveSessions = true))
        assertFalse(MediaTargetLiveness.hasPlayableState(null))
    }

    @Test
    fun stateNone_isNotUsable() {
        assertFalse(
            MediaTargetLiveness.isUsable(
                playbackState = PauseRetention.STATE_NONE,
                listedInActiveSessions = true,
            ),
        )
    }

    @Test
    fun stateStopped_isNotUsable() {
        // 已停止的会话没有「可切换」的东西；按 85 只会把它惊醒。
        assertFalse(
            MediaTargetLiveness.isUsable(
                playbackState = PauseRetention.STATE_STOPPED,
                listedInActiveSessions = true,
            ),
        )
    }

    @Test
    fun pausedAndListed_isUsable() {
        // 暂停是有效目标 —— 按 85 本来就该把它切回播放。
        assertTrue(
            MediaTargetLiveness.isUsable(
                playbackState = PauseRetention.STATE_PAUSED,
                listedInActiveSessions = true,
            ),
        )
    }

    @Test
    fun playingAndListed_isUsable() {
        assertTrue(
            MediaTargetLiveness.isUsable(
                playbackState = PauseRetention.STATE_PLAYING,
                listedInActiveSessions = true,
            ),
        )
    }

    @Test
    fun bufferingAndListed_isUsable() {
        assertTrue(
            MediaTargetLiveness.isUsable(
                playbackState = PauseRetention.STATE_BUFFERING,
                listedInActiveSessions = true,
            ),
        )
    }

    // ------------------------------------------------------------ 死会话窗口

    @Test
    fun staleCache_notListed_isNotUsable_evenIfPaused() {
        // 关键回归：controller 缓存还在、播放态停在 PAUSED，
        // 但 token 已不在 getActiveSessions() 里 —— 这就是 force-stop 后的窗口。
        assertFalse(
            MediaTargetLiveness.isUsable(
                playbackState = PauseRetention.STATE_PAUSED,
                listedInActiveSessions = false,
            ),
        )
    }

    @Test
    fun staleCache_notListed_isNotUsable_evenIfPlaying() {
        assertFalse(
            MediaTargetLiveness.isUsable(
                playbackState = PauseRetention.STATE_PLAYING,
                listedInActiveSessions = false,
            ),
        )
    }

    // ------------------------------------------------------------ 决策链

    @Test
    fun staleCache_mediaKeyDecision_isConsume_neverHandle() {
        // 模拟 MediaKeyRuntime 拿到 controllablePackage()==null 之后的状态：
        // canDispatch=false → 必须吞掉，且不能进 HANDLE（HANDLE 才会真正下发）。
        val usable = MediaTargetLiveness.isUsable(
            playbackState = PauseRetention.STATE_PAUSED,
            listedInActiveSessions = false,
        )
        val verdict = MediaKeyRoute.decide(
            MediaKeyRoute.Input(
                keyCode = MediaKeyPolicy.KEYCODE_MEDIA_PLAY_PAUSE,
                action = MediaKeyRoute.KeyAction.DOWN,
                path = MediaKeyRoute.Path.ACTIVITY,
                foreground = true,
                canDispatch = usable,
                nowMs = 1_000L,
            ),
        )
        assertFalse(usable)
        assertEquals(MediaKeyRoute.Decision.CONSUME, verdict.decision)
        assertTrue(verdict.reason.contains("没有可下发的目标"))
    }
}
