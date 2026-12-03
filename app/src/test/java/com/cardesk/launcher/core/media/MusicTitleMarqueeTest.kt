package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌名跑马灯**纯逻辑**单测。
 *
 * 版式规则：歌名区域宽度固定，收藏 / 播放按钮位置不随歌名长短变化；
 * 超长歌名在区域内连续循环滚动，切歌或重新可见时回到开头。
 */
class MusicTitleMarqueeTest {

    private val eps = 0.01f

    private fun travelMs(textWidth: Float, gapPx: Float, speed: Float = 36f): Double =
        (textWidth + gapPx) / speed * 1000.0

    // ------------------------------------------------------------ needsScroll

    @Test
    fun needsScroll_whenTextWider() {
        assertTrue(MusicTitleMarquee.needsScroll(300f, 200f))
    }

    @Test
    fun needsScroll_whenTextFits() {
        assertFalse(MusicTitleMarquee.needsScroll(150f, 200f))
    }

    @Test
    fun needsScroll_toleratesSubPixel() {
        assertFalse(MusicTitleMarquee.needsScroll(200.4f, 200f))
        assertTrue(MusicTitleMarquee.needsScroll(202f, 200f))
    }

    @Test
    fun needsScroll_whenViewportNotMeasured() {
        assertFalse(MusicTitleMarquee.needsScroll(300f, 0f))
    }

    // ------------------------------------------------------------ offset

    @Test
    fun offset_shortTitleNeverMoves() {
        assertEquals(0f, MusicTitleMarquee.offset(150f, 200f, 48f, 0L), eps)
        assertEquals(0f, MusicTitleMarquee.offset(150f, 200f, 48f, 60_000L), eps)
    }

    @Test
    fun offset_staysAtStartDuringInitialPause() {
        assertEquals(0f, MusicTitleMarquee.offset(300f, 200f, 40f, 0L), eps)
        assertEquals(0f, MusicTitleMarquee.offset(300f, 200f, 40f, 899L), eps)
        assertEquals(0f, MusicTitleMarquee.offset(300f, 200f, 40f, 900L), eps)
    }

    @Test
    fun offset_movesLeftAfterPauseAtConfiguredSpeed() {
        // 驻留 900ms 后再过 1000ms，按 36px/s 应左移 36px。
        assertEquals(-36f, MusicTitleMarquee.offset(300f, 200f, 40f, 1_900L), eps)
        assertEquals(-72f, MusicTitleMarquee.offset(300f, 200f, 40f, 2_900L), eps)
    }

    @Test
    fun offset_neverPositive() {
        var t = 0L
        while (t <= 30_000L) {
            val o = MusicTitleMarquee.offset(300f, 200f, 40f, t)
            assertTrue("t=$t offset=$o 必须 <= 0", o <= 0f)
            t += 37L
        }
    }

    @Test
    fun offset_wrapsToStartAfterOneCycle() {
        val travel = travelMs(300f, 40f)
        // 走完「文字 + 间距」后，下一份正好接上，偏移回到 0 附近。
        val justAfterCycle = MusicTitleMarquee.START_PAUSE_MS + travel.toLong() + 2L
        assertEquals(0f, MusicTitleMarquee.offset(300f, 200f, 40f, justAfterCycle), 0.2f)
    }

    @Test
    fun offset_negativeSpeedDoesNotExplode() {
        // 防御性：速度 <= 0 时不应滚动（避免除零 / 反向）。
        assertEquals(0f, MusicTitleMarquee.offset(300f, 200f, 40f, 5_000L, 0f), eps)
    }

    // ------------------------------------------------------------ cycleMs

    @Test
    fun cycleMs_zeroWhenNoScrollNeeded() {
        assertEquals(0L, MusicTitleMarquee.cycleMs(150f, 200f, 40f))
    }

    @Test
    fun cycleMs_includesPauseAndGap() {
        val noGap = MusicTitleMarquee.cycleMs(300f, 200f, 0f)
        val withGap = MusicTitleMarquee.cycleMs(300f, 200f, 40f)
        assertEquals(MusicTitleMarquee.START_PAUSE_MS + 300.0 / 36.0 * 1000.0, noGap.toDouble(), 2.0)
        assertEquals((40.0 / 36.0 * 1000.0), (withGap - noGap).toDouble(), 2.0)
    }

    // ------------------------------------------------------------ state

    @Test
    fun state_anchorsOnFirstSetText() {
        val state = MusicTitleMarqueeState()
        state.setText("很长的歌名", 1_000L)
        assertEquals(0f, state.offset(1_000L, 300f, 200f, 40f), eps)
        assertEquals(-36f, state.offset(2_900L, 300f, 200f, 40f), eps)
    }

    @Test
    fun state_sameTextDoesNotRestart() {
        val state = MusicTitleMarqueeState()
        state.setText("很长的歌名", 1_000L)
        // 媒体状态每秒 tick 一次，重复设置同一文本不能把滚动拉回开头。
        state.setText("很长的歌名", 5_000L)
        assertEquals(-36f, state.offset(2_900L, 300f, 200f, 40f), eps)
    }

    @Test
    fun state_newTextRestartsFromZero() {
        val state = MusicTitleMarqueeState()
        state.setText("第一首很长的歌名", 1_000L)
        state.setText("第二首很长的歌名", 5_000L)
        assertEquals(0f, state.offset(5_000L, 300f, 200f, 40f), eps)
        assertEquals(-36f, state.offset(6_900L, 300f, 200f, 40f), eps)
    }

    @Test
    fun state_resetReturnsToStart() {
        val state = MusicTitleMarqueeState()
        state.setText("很长的歌名", 1_000L)
        state.reset(5_000L)
        assertEquals(0f, state.offset(5_000L, 300f, 200f, 40f), eps)
        assertEquals(0f, state.offset(5_800L, 300f, 200f, 40f), eps)
    }

    @Test
    fun state_shortTextAlwaysZero() {
        val state = MusicTitleMarqueeState()
        state.setText("短歌名", 1_000L)
        assertEquals(0f, state.offset(9_000L, 120f, 200f, 40f), eps)
    }
}
