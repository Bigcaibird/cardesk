package com.cardesk.launcher.ui.shell

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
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
 * Dock 媒体胶囊歌名的固定宽度跑马灯。
 *
 * 锁住两件事：
 * ① 长歌名在文本区内滚动，而不是被省略号截掉；
 * ② 切歌 / 切回短歌名时回到左端，短歌名不滚。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
class DockBarMarqueeTest {

    private fun activity(): Activity {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        controller.visible()
        return controller.get()
    }

    private fun dock(activity: Activity): DockBarView {
        val view = DockBarView(activity)
        activity.setContentView(view)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 1200, 120)
        return view
    }

    private fun draw(view: View) {
        val bitmap = Bitmap.createBitmap(
            view.width.coerceAtLeast(1),
            view.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        view.draw(Canvas(bitmap))
    }

    @Test
    fun `Dock 长歌名在固定文本区内滚动且切歌回到开头`() {
        val activity = activity()
        val view = dock(activity)
        var clock = 1_000L
        view.mediaMarqueeClockForTest = { clock }

        view.bindMedia("长歌名".repeat(60), "歌手", true, 0.2f)
        draw(view)
        assertTrue("Dock 长歌名应滚动", view.mediaTitleScrollingForTest())
        assertEquals("刚换上应停在开头", 0f, view.mediaTitleOffsetForTest(), 0.01f)

        clock = 2_000L
        draw(view)
        assertTrue(
            "驻留结束后应向左滚（offset=${view.mediaTitleOffsetForTest()}）",
            view.mediaTitleOffsetForTest() < -1f,
        )

        // 切到短歌名：不滚动，偏移归零。
        view.bindMedia("九万字", "歌手", true, 0.2f)
        clock = 2_500L
        draw(view)
        assertFalse("短歌名不应滚动", view.mediaTitleScrollingForTest())
        assertEquals(0f, view.mediaTitleOffsetForTest(), 0.01f)

        // 再切到另一首长歌：必须从头开始，不继承上一首的进度。
        view.bindMedia("第二首".repeat(60), "歌手", true, 0.2f)
        clock = 3_000L
        draw(view)
        assertTrue("新长歌名应滚动", view.mediaTitleScrollingForTest())
        assertEquals("切歌后应回到开头", 0f, view.mediaTitleOffsetForTest(), 0.01f)
    }
}
