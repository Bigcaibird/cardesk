package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音乐卡单指横滑切歌的纯逻辑单测（第326轮）。
 *
 * 口径：**左滑 = 下一首，右滑 = 上一首**，与 Dock 媒体卡既有滑动一致；
 * 触发要同时满足「够远」（[MusicCardSwipe.TRIGGER_PX]）和「够横」（[MusicCardSwipe.AXIS_RATIO]）。
 */
class MusicCardSwipeTest {

    private val eps = 1e-3f

    /** 左滑（dx 为负）= 下一首。 */
    @Test
    fun step_leftIsNext() {
        assertEquals(1, MusicCardSwipe.step(-60f, 0f))
    }

    /** 右滑（dx 为正）= 上一首。 */
    @Test
    fun step_rightIsPrev() {
        assertEquals(-1, MusicCardSwipe.step(60f, 0f))
    }

    /** 不到阈值不切歌（轻点时的抖动不能切）。 */
    @Test
    fun step_belowThresholdIgnored() {
        assertEquals(0, MusicCardSwipe.step(-(MusicCardSwipe.TRIGGER_PX - 0.1f), 0f))
        assertEquals(0, MusicCardSwipe.step(MusicCardSwipe.TRIGGER_PX - 0.1f, 0f))
    }

    /** 正好到阈值就算一次切歌（边界包含）。 */
    @Test
    fun step_atThresholdTriggers() {
        assertEquals(1, MusicCardSwipe.step(-MusicCardSwipe.TRIGGER_PX, 0f))
        assertEquals(-1, MusicCardSwipe.step(MusicCardSwipe.TRIGGER_PX, 0f))
    }

    /** 斜着划（纵向位移占比太大）不切歌 —— 卡片上还有长按拖拽。 */
    @Test
    fun step_diagonalIgnored() {
        assertEquals(0, MusicCardSwipe.step(-40f, 40f))
        assertEquals(0, MusicCardSwipe.step(-40f, 30f))
    }

    /** 横向明显大于纵向才算横滑。 */
    @Test
    fun step_mostlyHorizontalAccepted() {
        assertEquals(1, MusicCardSwipe.step(-40f, 10f))
        assertEquals(-1, MusicCardSwipe.step(40f, 10f))
    }

    /** 是否构成横滑：只跟方向口径一致，不看左右。 */
    @Test
    fun isSwiping_matchesStep() {
        assertTrue(MusicCardSwipe.isSwiping(-60f, 4f))
        assertTrue(MusicCardSwipe.isSwiping(60f, 4f))
        assertFalse(MusicCardSwipe.isSwiping(-10f, 0f))
        assertFalse(MusicCardSwipe.isSwiping(-60f, 60f))
    }

    /** 跟手位移：有阻尼（0.4 倍），且被夹在 ±40 内。 */
    @Test
    fun offset_dampedAndClamped() {
        assertEquals(-8f, MusicCardSwipe.offset(-20f), eps)
        assertEquals(4f, MusicCardSwipe.offset(10f), eps)
        assertEquals(-MusicCardSwipe.MAX_OFFSET_PX, MusicCardSwipe.offset(-600f), eps)
        assertEquals(MusicCardSwipe.MAX_OFFSET_PX, MusicCardSwipe.offset(600f), eps)
    }

    /** 方向提示文案跟着滑动方向走。 */
    @Test
    fun hintText_perDirection() {
        assertEquals("下一首", MusicCardSwipe.hintText(-1f))
        assertEquals("上一首", MusicCardSwipe.hintText(1f))
    }

    /** 落盘用的方向键名。 */
    @Test
    fun directionName_perStep() {
        assertEquals("next", MusicCardSwipe.directionName(1))
        assertEquals("prev", MusicCardSwipe.directionName(-1))
        assertEquals("", MusicCardSwipe.directionName(0))
    }
}
