package com.cardesk.launcher.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cardesk.launcher.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 「局域网传输」页刷新行为的回归测试（第 19 项 Phase 1 闪屏修复）。
 *
 * 以前「刷新文件列表」的写法是 `select(selectedKey)` —— 整页
 * `removeAllViews()` 重建：状态行、二维码、按钮、玻璃面板全部重新创建，
 * 刷新一次页面就闪一次。现在改为只重建列表容器。
 *
 * 这里盯两件事：
 *  1. 连点刷新后，页面上的状态行还是**同一个 View 实例**（= 整页没被重建）；
 *  2. 「共享目录文件（N 个）」标题只有一份（= 行没有越刷越多）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LanTransferPageRefreshTest {

    @Test
    fun `刷新文件列表只重建列表_不重建整页`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        layout(decor)
        val launcher = findLauncher(decor)
        assertNotNull("LauncherView 应该挂在窗口里", launcher)
        call(launcher!!, "showSettings")
        shadowOf(Looper.getMainLooper()).idle()
        val overlay = findField<SettingsOverlay>(launcher, "settings")
        assertNotNull("设置页应该打开了", overlay)

        overlay!!.showPageKey("lan")
        shadowOf(Looper.getMainLooper()).idle()

        val statusBefore = textViews(overlay, "未启动。").single()
        assertEquals("列表标题只该有一份", 1, textViews(overlay, "共享目录文件（").size)

        val refresh = textViews(overlay, "刷新文件列表").single()
        repeat(3) {
            refresh.performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }

        val statusAfter = textViews(overlay, "未启动。").single()
        assertSame("刷新不该重建整页（状态行必须是同一个实例）", statusBefore, statusAfter)
        assertEquals("连点刷新后标题仍只有一份", 1, textViews(overlay, "共享目录文件（").size)
        assertTrue("刷新按钮自己也不该被重建", refresh.parent != null)
    }

    // —— 与 SettingsLayoutRenderTest 同款的取视图/反射小工具 ——

    private fun layout(decor: View) {
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1920, 1080)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun textViews(root: View, prefix: String): List<TextView> {
        val out = ArrayList<TextView>()
        fun walk(v: View) {
            if (v is TextView && v.text?.toString()?.startsWith(prefix) == true) out.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun findLauncher(view: View): LauncherView? {
        if (view is LauncherView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) findLauncher(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private inline fun <reified T> findField(target: Any, name: String): T? {
        val f = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(target) as? T
    }

    private fun call(target: Any, method: String, vararg args: Any?): Any? {
        val types = args.map {
            when (it) {
                is Int -> Int::class.java
                is Boolean -> Boolean::class.java
                is String -> String::class.java
                else -> Any::class.java
            }
        }.toTypedArray()
        val m = LauncherView::class.java.getDeclaredMethod(method, *types)
        m.isAccessible = true
        return m.invoke(target, *args)
    }
}
