package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 媒体键策略单测（[MediaKeyPolicy]）。
 *
 * 这一轮修的是「无会话按媒体键把播放器拉起来」，三条行为必须在 JVM 上钉死：
 * 1. 85 / 126 / 127 各走各的语义，不上错通道；
 * 2. 没有会话时，普通媒体键**不允许**拉起播放器，只有「用户主动选源」可以；
 * 3. 同一次按下从 Activity + 广播两条路到达时只处理一次。
 */
class MediaKeyPolicyTest {

    // ------------------------------------------------------------ 键码 → 动作

    @Test
    fun actionFor_threeMediaKeys() {
        assertEquals(MediaKeyPolicy.Action.TOGGLE, MediaKeyPolicy.actionFor(85))
        assertEquals(MediaKeyPolicy.Action.PLAY, MediaKeyPolicy.actionFor(126))
        assertEquals(MediaKeyPolicy.Action.PAUSE, MediaKeyPolicy.actionFor(127))
    }

    @Test
    fun actionFor_otherKeysAreNotOurs() {
        // 上一曲/下一曲有自己的会话通道，不归这个策略管
        assertNull(MediaKeyPolicy.actionFor(87))
        assertNull(MediaKeyPolicy.actionFor(88))
        // 返回键 / 音量键更不能误吞
        assertNull(MediaKeyPolicy.actionFor(4))
        assertNull(MediaKeyPolicy.actionFor(24))
        assertNull(MediaKeyPolicy.actionFor(-1))
    }

    // ------------------------------------------------------------ 无会话能不能下发

    @Test
    fun withoutSession_userMediaKeyMustNotLaunch() {
        // 红灯：方向盘 PLAY / 旋钮 85 在没有会话时**绝不能**拉起播放器
        assertFalse(
            MediaKeyPolicy.shouldDispatchWithoutSession(
                MediaKeyPolicy.Origin.MEDIA_KEY,
                sourceAlive = false,
            ),
        )
    }

    @Test
    fun withoutSession_sourceStillAlive_maySendTargetedWakeUp() {
        // 有会话 / 第三方广播样本 = 来源还活着，只发定向事件，不打开界面
        assertTrue(
            MediaKeyPolicy.shouldDispatchWithoutSession(
                MediaKeyPolicy.Origin.MEDIA_KEY,
                sourceAlive = true,
            ),
        )
    }

    @Test
    fun withoutSession_userSelectedSource_mayLaunch() {
        // 用户在界面上主动选了源 → 允许拉起
        assertTrue(
            MediaKeyPolicy.shouldDispatchWithoutSession(
                MediaKeyPolicy.Origin.SOURCE_SELECTED,
                sourceAlive = false,
            ),
        )
        assertTrue(
            MediaKeyPolicy.shouldDispatchWithoutSession(
                MediaKeyPolicy.Origin.SOURCE_SELECTED,
                sourceAlive = true,
            ),
        )
    }

    // ------------------------------------------------------------ 两条路去重

    @Test
    fun duplicate_neverHandled() {
        // lastHandled <= 0 = 从没处理过，第一次永远不吞
        assertFalse(MediaKeyPolicy.isDuplicate(nowMs = 1_000L, lastHandledMs = 0L))
        assertFalse(MediaKeyPolicy.isDuplicate(nowMs = 1_000L, lastHandledMs = -1L))
    }

    @Test
    fun duplicate_insideWindow() {
        assertTrue(MediaKeyPolicy.isDuplicate(nowMs = 1_000L, lastHandledMs = 1_000L))
        assertTrue(MediaKeyPolicy.isDuplicate(nowMs = 1_100L, lastHandledMs = 1_000L))
        // 窗口边界含 600ms：真车上第二条路常在这个量级到达
        assertTrue(MediaKeyPolicy.isDuplicate(nowMs = 1_600L, lastHandledMs = 1_000L))
    }

    @Test
    fun duplicate_outsideWindow() {
        assertFalse(MediaKeyPolicy.isDuplicate(nowMs = 1_601L, lastHandledMs = 1_000L))
        assertFalse(MediaKeyPolicy.isDuplicate(nowMs = 5_000L, lastHandledMs = 1_000L))
    }

    @Test
    fun duplicate_clockWentBackwards_doesNotSwallowKey() {
        // 时钟回拨宁可多处理一次，也不能把用户的按键吞掉
        assertFalse(MediaKeyPolicy.isDuplicate(nowMs = 900L, lastHandledMs = 1_000L))
    }

    @Test
    fun duplicate_customWindow() {
        assertFalse(MediaKeyPolicy.isDuplicate(nowMs = 1_150L, lastHandledMs = 1_000L, windowMs = 100L))
        assertTrue(MediaKeyPolicy.isDuplicate(nowMs = 1_100L, lastHandledMs = 1_000L, windowMs = 100L))
    }

    // ------------------------------------------------------------ 开机叫醒（唯一的例外）

    @Test
    fun wakeOnBoot_onlyWhenSessionMissingAndTargetIsThirdParty() {
        assertTrue(
            MediaKeyPolicy.shouldWakeOnBoot(
                hasSession = false,
                rememberedPkg = "com.example.music",
                isCarAudio = false,
            ),
        )
    }

    @Test
    fun wakeOnBoot_neverWithSession() {
        assertFalse(
            MediaKeyPolicy.shouldWakeOnBoot(
                hasSession = true,
                rememberedPkg = "com.example.music",
                isCarAudio = false,
            ),
        )
    }

    @Test
    fun wakeOnBoot_neverForCarOwnedAudio() {
        // 车机自带音源有自己的 owner，不能由我们用媒体键叫
        assertFalse(
            MediaKeyPolicy.shouldWakeOnBoot(
                hasSession = false,
                rememberedPkg = "com.example.music",
                isCarAudio = true,
            ),
        )
    }

    @Test
    fun wakeOnBoot_neverWithoutRememberedPackage() {
        assertFalse(
            MediaKeyPolicy.shouldWakeOnBoot(
                hasSession = false,
                rememberedPkg = "",
                isCarAudio = false,
            ),
        )
    }
}
