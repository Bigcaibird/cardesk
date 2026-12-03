package com.cardesk.launcher.ui.widget

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.TypedValue
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 导航页歌名控件 [MarqueeTextView] 的版式 / 动画单测。
 *
 * 锁住：歌名宽度固定；短名不滚；超长名在固定宽度内循环滚；切歌回到开头。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
class MarqueeTextViewTest {

    private fun activity(): Activity {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        // Robolectric 的 setup() 不会把窗口置为 VISIBLE；不调 visible() 时
        // `windowVisibility == GONE`，跑马灯会一直认为页面不可见。
        controller.visible()
        return controller.get()
    }

    private fun attach(activity: Activity, width: Int = 300, height: Int = 48): MarqueeTextView {
        val tv = MarqueeTextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 38f)
            includeFontPadding = false
        }
        activity.setContentView(tv)
        tv.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        tv.layout(0, 0, width, height)
        return tv
    }

    private fun draw(tv: MarqueeTextView) {
        val bmp = Bitmap.createBitmap(tv.width, tv.height, Bitmap.Config.ARGB_8888)
        tv.draw(Canvas(bmp))
        bmp.recycle()
    }

    @Test
    fun `短歌名不滚动且宽度固定`() {
        val activity = activity()
        val tv = attach(activity)
        tv.text = "九万字"
        draw(tv)

        assertFalse("短歌名不应滚动", tv.isMarqueeScrollingForTest())
        assertEquals(0f, tv.marqueeOffsetForTest(), 0.01f)
        assertEquals("宽度由布局固定，不随文字变化", 300, tv.width)
    }

    @Test
    fun `超长歌名在固定宽度内滚动`() {
        val activity = activity()
        val tv = attach(activity)
        var clock = 1_000L
        var clockCalls = 0
        tv.marqueeClockForTest = { clockCalls++; clock }
        // Robolectric 的 measureText 近似每字 1px；600 字一定超过 300px。
        tv.text = "测试".repeat(300)
        draw(tv)
        assertTrue("控件应处于可见状态", tv.isShown)

        assertTrue("超长歌名应滚动", tv.isMarqueeScrollingForTest())
        assertEquals("刚换上停在开头", 0f, tv.marqueeOffsetForTest(), 0.01f)
        assertEquals("滚动不应改变控件宽度", 300, tv.width)

        clock = 2_000L
        draw(tv)
        assertEquals("onDraw 应被调用两次（clockCalls=$clockCalls）", 2, clockCalls)
        assertTrue(
            "驻留结束后应向左滚（offset=${tv.marqueeOffsetForTest()}）",
            tv.marqueeOffsetForTest() < -1f,
        )
    }

    @Test
    fun `切歌后长歌名回到开头`() {
        val activity = activity()
        val tv = attach(activity)
        var clock = 1_000L
        tv.marqueeClockForTest = { clock }
        tv.text = "第一首".repeat(200)
        draw(tv)

        clock = 2_000L
        draw(tv)
        assertTrue(tv.marqueeOffsetForTest() < -1f)

        // 切到另一首长歌：从左侧重新开始。
        clock = 3_000L
        tv.text = "第二首".repeat(200)
        draw(tv)
        assertTrue(tv.isMarqueeScrollingForTest())
        assertEquals(0f, tv.marqueeOffsetForTest(), 0.01f)

        // 切到短歌：停止滚动、偏移归零。
        clock = 4_000L
        tv.text = "九万字"
        draw(tv)
        assertFalse(tv.isMarqueeScrollingForTest())
        assertEquals(0f, tv.marqueeOffsetForTest(), 0.01f)
    }
    @Test
    fun `重新可见后长歌名回到开头`() {
        val activity = activity()
        val tv = attach(activity)
        var clock = 1_000L
        tv.marqueeClockForTest = { clock }
        tv.text = "测试".repeat(300)
        draw(tv)

        clock = 2_000L
        draw(tv)
        assertTrue("先滚起来", tv.marqueeOffsetForTest() < -1f)

        // 页面被隐藏期间不会走 onDraw；重新出现必须回到开头。
        tv.visibility = View.GONE
        clock = 9_000L
        tv.visibility = View.VISIBLE
        draw(tv)
        assertEquals(
            "重新可见应回到开头（offset=${tv.marqueeOffsetForTest()}）",
            0f,
            tv.marqueeOffsetForTest(),
            0.01f,
        )
    }

}
