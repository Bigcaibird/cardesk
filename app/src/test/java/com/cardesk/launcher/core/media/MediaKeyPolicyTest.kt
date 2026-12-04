package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 媒体键策略单测（[MediaKeyPolicy]）。
 *
 * 第 333 轮返工要钉死的行为：
 * 1. 85 / 126 / 127 各走各的语义，不上错通道；
 * 2. 没有会话时，普通媒体键**一律不转发、不拉起播放器**（只有「用户主动选源」例外）；
 * 3. 去重只认**同一次物理按下**（`keyCode + downTime`）：同一条键从 Activity +
 *    MediaSession + 广播几条路到达只处理一次，但 201ms 的两次独立按下必须切两次。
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

    // ------------------------------------------------------------ 同一次物理按键

    @Test
    fun physical_sameDownTime_isSameEvent() {
        // 同一个 KeyEvent 从 Activity / MediaSession / 有序广播到达：downTime 相同
        assertTrue(MediaKeyPolicy.isSamePhysicalEvent(85, 1_000L, 85, 1_000L))
    }

    @Test
    fun physical_twoPresses201msApart_areDifferentEvents() {
        // 验收场景：201ms 内按两下必须切两次，不能按时间窗口去重
        assertFalse(MediaKeyPolicy.isSamePhysicalEvent(85, 1_201L, 85, 1_000L))
    }

    @Test
    fun physical_differentKey_isNotSameEvent() {
        assertFalse(MediaKeyPolicy.isSamePhysicalEvent(127, 1_000L, 85, 1_000L))
    }

    @Test
    fun physical_unknownDownTime_isNeverDeduped() {
        // downTime 拿不到（合成事件）时宁可多接一次，也不能吞掉用户的按键
        assertFalse(MediaKeyPolicy.isSamePhysicalEvent(85, 0L, 85, 0L))
        assertFalse(MediaKeyPolicy.isSamePhysicalEvent(85, 1_000L, 85, 0L))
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
