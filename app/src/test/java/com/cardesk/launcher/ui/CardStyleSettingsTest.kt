package com.cardesk.launcher.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import com.cardesk.launcher.MainActivity
import com.cardesk.launcher.core.Palettes
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.Shape
import com.cardesk.launcher.core.Skin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 卡片风格设置（第五十八轮）的交互回归。
 *
 * 钉住三件事：
 * 1. 「卡片风格」页真的有**透明度 / 圆角**两个滑块 + 一个颜色入口；
 * 2. 拖动滑块会**落盘**并通知桌面；
 * 3. 桌面应用后，**全局 token**（卡片面 alpha）和**圆角**都跟着变。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
class CardStyleSettingsTest {

    private fun activity(): MainActivity {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        return a
    }

    private fun <T> findAll(root: View, type: Class<T>): List<T> {
        val out = ArrayList<T>()
        if (type.isInstance(root)) @Suppress("UNCHECKED_CAST") out.add(root as T)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) out.addAll(findAll(root.getChildAt(i), type))
        }
        return out
    }

    private fun findLauncher(view: View): LauncherView? {
        if (view is LauncherView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) findLauncher(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private inline fun <reified T> findField(launcher: LauncherView, name: String): T? {
        val f = LauncherView::class.java.getDeclaredField(name)
        f.isAccessible = true
        return f.get(launcher) as? T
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

    /**
     * 模拟用户拖动滑块。
     *
     *  走的是 fromUser=false，页面会忽略；
     * 所以直接把视图内部那个监听器取出来，按「用户拖动」调用一次。
     * 字段名在不同 Android 版本里变过，
     * 所以按**类型**找，不按名字。
     */
    private fun userSeek(bar: SeekBar, progress: Int) {
        var listener: SeekBar.OnSeekBarChangeListener? = null
        var clazz: Class<*>? = bar.javaClass
        while (clazz != null && listener == null) {
            clazz.declaredFields.forEach { f ->
                if (SeekBar.OnSeekBarChangeListener::class.java.isAssignableFrom(f.type)) {
                    f.isAccessible = true
                    listener = f.get(bar) as? SeekBar.OnSeekBarChangeListener
                }
            }
            clazz = clazz.superclass
        }
        assertNotNull("应该能从 SeekBar 里取到变化监听器", listener)
        listener!!.onProgressChanged(bar, progress, true)
    }

    @Test
    fun 卡片风格页有透明度和圆角两个滑块() {
        val a = activity()
        val prefs = Prefs(a.applicationContext)
        val overlay = SettingsOverlay(a, prefs, Palettes.night)
        overlay.showPageKey("cardstyle")
        shadowOf(Looper.getMainLooper()).idle()
        val bars = findAll(overlay, SeekBar::class.java)
        assertEquals("卡片风格页应该有 2 个滑块（透明度 / 圆角）", 2, bars.size)
    }

    @Test
    fun 拖动滑块会落盘并通知桌面() {
        val a = activity()
        val prefs = Prefs(a.applicationContext)
        prefs.cardOpacity = 100
        prefs.cardRadius = 28
        val overlay = SettingsOverlay(a, prefs, Palettes.night)
        overlay.showPageKey("cardstyle")
        shadowOf(Looper.getMainLooper()).idle()
        var changed = 0
        overlay.onCardStyleChange = { changed++ }
        val bars = findAll(overlay, SeekBar::class.java)
        // 第 0 个是透明度（第三百二十二轮起 0..100，步长 5）→ 60 对应 progress = 60/5 = 12
        userSeek(bars[0], 12)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("透明度要落盘", 60, prefs.cardOpacity)
        assertTrue("要通知桌面生效", changed > 0)
        // 第 1 个是圆角（0..48，步长 2）→ 12 对应 progress = 12/2 = 6
        userSeek(bars[1], 6)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("圆角要落盘", 12, prefs.cardRadius)
    }

    @Test
    fun 桌面应用后全局token跟着变() {
        val a = activity()
        val prefs = Prefs(a.applicationContext)
        prefs.cardOpacity = 60
        prefs.cardRadius = 12
        prefs.cardColor = 0
        val root = a.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1920, 1080)
        shadowOf(Looper.getMainLooper()).idle()
        val launcher = findLauncher(root)
        assertNotNull("LauncherView 应该挂在窗口里", launcher)

        call(launcher!!, "applyCardStyle")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("卡片圆角要生效", 12f, Shape.CARD, 0.01f)
        assertEquals("内嵌块圆角要等比缩放", 12f * 18f / 28f, Shape.INNER, 0.01f)
        // 第242轮设计改造：卡片底改为 62% 白（夜间 66%），`surface` 自带 alpha，
        // 60% 透明度是在这个自带 alpha 上再乘 0.6，而不是固定压到 0x99。
        val baseSurface = if (Skin.isNight) Palettes.night.surface else Palettes.day.surface
        val expectedAlpha = (((baseSurface ushr 24) and 0xFF) * 60 + 50) / 100
        assertEquals(
            "卡片面的 alpha 要按透明度缩放",
            expectedAlpha,
            (Skin.surface ushr 24) and 0xFF,
        )
    }

    @Test
    fun 恢复跟随主题后颜色回到主题值() {
        val a = activity()
        val prefs = Prefs(a.applicationContext)
        prefs.cardColor = 0xFF3A6EA5.toInt()
        val overlay = SettingsOverlay(a, prefs, Palettes.night)
        overlay.showPageKey("cardstyle")
        shadowOf(Looper.getMainLooper()).idle()
        // 页面上的「恢复跟随主题颜色」按钮
        val buttons = findAll(overlay, android.widget.TextView::class.java)
            .filter { it.text.toString() == "恢复跟随主题颜色" }
        assertEquals("应该有一个恢复按钮", 1, buttons.size)
        buttons[0].performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("颜色要回到跟随主题（0）", 0, prefs.cardColor)
    }

    @Test
    fun Dock页与弹窗浮层页独立调节各区域透明度() {
        val a = activity()
        val prefs = Prefs(a.applicationContext)
        prefs.cardOpacity = 100
        prefs.dockOpacity = 100
        prefs.climateOpacity = 100
        prefs.drawerOpacity = 100
        prefs.floatOpacity = 100
        prefs.dialogOpacity = 100

        val overlay = SettingsOverlay(a, prefs, Palettes.night)
        var dockChanged = 0
        var overlayChanged = 0
        overlay.onDockStyleChange = { dockChanged++ }
        overlay.onOverlayOpacityChange = { overlayChanged++ }

        // 1) Dock 页：第 0 个滑块是 Dock 圆角，第 1 个滑块是 Dock 透明度（0..100，步长 5）
        overlay.showPageKey("dock")
        shadowOf(Looper.getMainLooper()).idle()
        val dockBars = findAll(overlay, SeekBar::class.java)
        assertEquals("Dock 页应该有 2 个滑块（圆角 / 透明度）", 2, dockBars.size)
        userSeek(dockBars[1], 10) // 10 * 5 = 50%
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Dock 透明度要落盘", 50, prefs.dockOpacity)
        assertEquals("改 Dock 透明度不能动卡片透明度", 100, prefs.cardOpacity)
        assertTrue("要通知 Dock 刷新", dockChanged > 0)

        // 2) 弹窗与浮层页：4 个独立滑块（空调 / 应用抽屉 / 最近任务与悬浮窗 / 设置与通用弹窗）
        overlay.showPageKey("overlays")
        shadowOf(Looper.getMainLooper()).idle()
        val ovBars = findAll(overlay, SeekBar::class.java)
        assertEquals("弹窗与浮层页应该有 4 个透明度滑块", 4, ovBars.size)
        userSeek(ovBars[0], 12) // 60%
        userSeek(ovBars[1], 14) // 70%
        userSeek(ovBars[2], 16) // 80%
        userSeek(ovBars[3], 18) // 90%
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(60, prefs.climateOpacity)
        assertEquals(70, prefs.drawerOpacity)
        assertEquals(80, prefs.floatOpacity)
        assertEquals(90, prefs.dialogOpacity)
        assertEquals("改浮层透明度不能动卡片透明度", 100, prefs.cardOpacity)
        assertTrue("要通知浮层刷新", overlayChanged >= 4)

        // 3) 桌面应用卡片透明度 = 30% 时，Dock 与设置弹窗 token 不受影响
        val root = a.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1920, 1080)
        shadowOf(Looper.getMainLooper()).idle()
        val launcher = findLauncher(root)!!
        prefs.cardOpacity = 30
        prefs.dockOpacity = 100
        prefs.dialogOpacity = 100
        call(launcher, "applyCardStyle")
        shadowOf(Looper.getMainLooper()).idle()

        val basePal = if (Skin.isNight) Palettes.night else Palettes.day
        assertEquals("卡片透明度改到 30% 时，Dock 背板 alpha 应保持 100%", basePal.dock, Skin.NAV_BG)
        assertEquals("卡片透明度改到 30% 时，弹窗表面 alpha 应保持 100%", basePal.surface, Skin.dialogSurface)
    }
}
