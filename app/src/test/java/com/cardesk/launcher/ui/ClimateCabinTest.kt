package com.cardesk.launcher.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.cardesk.launcher.core.Palettes
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.vehicle.HvacCodec
import com.cardesk.launcher.vehicle.VehicleController
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
class ClimateCabinTest {

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        VehicleController.init(ctx, Prefs(ctx))
        VehicleController.setBlowingMask(1) // 仅吹脸
    }

    private fun tap(view: View, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, x, y, 0))
    }

    @Test
    fun `tapping cabin airflow buttons toggles corresponding blowing mask bits`() {
        val page = ClimatePage(RuntimeEnvironment.getApplication(), Palettes.night).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 1920, 1080)
        }
        val cabinField = ClimatePage::class.java.getDeclaredField("cabin").apply { isAccessible = true }
        val cabin = cabinField.get(page) as View

        // 示意块高 236：TOP_Y=44, BOT_PAD=18 -> 三段中心 y ≈ 73 (吹窗4) / 131 (吹脸1) / 189 (吹脚2)
        // 初始仅吹脸 (1) → 点下区吹脚 → 脸+脚 (3)
        tap(cabin, 370f, 189f)
        assertEquals(3, HvacCodec.blowingMask(VehicleController.state.blowing))

        // 再点上区吹窗 → 三挡齐开 全吹 (7)
        tap(cabin, 370f, 73f)
        assertEquals(7, HvacCodec.blowingMask(VehicleController.state.blowing))

        // 再点中区吹脸 → 关掉吹脸，剩 脚+窗 (6)
        tap(cabin, 370f, 131f)
        assertEquals(6, HvacCodec.blowingMask(VehicleController.state.blowing))

        // 再点下区吹脚 → 仅剩 吹窗 (4)
        tap(cabin, 370f, 189f)
        assertEquals(4, HvacCodec.blowingMask(VehicleController.state.blowing))
    }
}
