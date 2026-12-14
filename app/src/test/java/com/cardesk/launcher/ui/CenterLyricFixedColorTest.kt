package com.cardesk.launcher.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.cardesk.launcher.MainActivity
import com.cardesk.launcher.core.Palette
import com.cardesk.launcher.core.Palettes
import com.cardesk.launcher.core.Skin
import com.cardesk.launcher.core.media.CenterLyricPalette
import com.cardesk.launcher.core.media.LyricLayout
import com.cardesk.launcher.ui.pages.ScenePage
import com.cardesk.launcher.ui.widget.LyricScalePreviewView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 首页中央大字歌词**固定白绿**的渲染回归。
 *
 * 这条测试专门对着「动态取色」的旧毛病：同一句歌词，换壁纸 / 切日夜 / 换封面后
 * 颜色会变。做法是**同一份歌词画多遍**，把不同条件下的像素逐个颜色数出来，
 * 要求完全相等：
 *
 * - 夜间 + 深壁纸 + 洋红封面；
 * - 日间 + 浅壁纸 + 绿色封面；
 * - 夜间 + 纯白壁纸（旧逻辑会把字换成深色）。
 *
 * 每遍都先画一张「关掉歌词」的底图再相减，避免状态栏 / 天气 / 卡片里
 * 恰好同色的像素混进来。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CenterLyricFixedColorTest {

    private val lines = listOf(
        "夜色温柔地落在我肩上",
        "风雨里追赶",
        "星光落下来",
    )

    @Test
    fun `桌面大字歌词在日夜壁纸与封面色下保持同一套白绿`() {
        val (decor, scenePage, _) = launch()

        val nightDark = renderScene(
            decor,
            scenePage,
            Palettes.night,
            top = 0xFF0B1020.toInt(),
            center = 0xFF121A2B.toInt(),
            mediaAccent = 0xFFFF00FF.toInt(),
        )
        val dayLight = renderScene(
            decor,
            scenePage,
            Palettes.day,
            top = 0xFFFFFFFF.toInt(),
            center = 0xFFF2F0E8.toInt(),
            mediaAccent = 0xFF00FF00.toInt(),
        )
        val nightWhite = renderScene(
            decor,
            scenePage,
            Palettes.night,
            top = 0xFFFFFFFF.toInt(),
            center = 0xFFFFFFFF.toInt(),
            mediaAccent = null,
        )

        // 三种条件下，固定色的像素数必须一个不差。
        assertEquals("已唱翠绿会随壁纸 / 日夜变化", nightDark.active, dayLight.active)
        assertEquals("已唱翠绿会随壁纸 / 日夜变化", nightDark.active, nightWhite.active)
        assertEquals("未唱纯白会随壁纸 / 日夜变化", nightDark.inactive, dayLight.inactive)
        assertEquals("未唱纯白会随壁纸 / 日夜变化", nightDark.inactive, nightWhite.inactive)
        assertEquals("衬句柔白会随壁纸 / 日夜变化", nightDark.near, dayLight.near)
        assertEquals("衬句柔白会随壁纸 / 日夜变化", nightDark.near, nightWhite.near)
        println("[fixed-color] scene: nightDark=$nightDark dayLight=$dayLight nightWhite=$nightWhite")

        // 不是「一个像素都没画」那种假通过。
        // 注：Folia 动效对衬句叠加了景深透明度/柔焦，不再是纯不透明 NEAR RGB，
        // 主句已唱翠绿与未唱纯白仍保持固定色。
        assertTrue("已唱翠绿没画出来：$nightDark", nightDark.active > 200)
        assertTrue("未唱纯白没画出来：$nightDark", nightDark.inactive > 200)
    }

    @Test
    fun `设置页预览条也用同一套固定白绿`() {
        val (_, _, activity) = launch()
        val preview = LyricScalePreviewView(activity).apply {
            layout = LyricLayout.THREE
            scale = 1f
            lineGapScale = 1f
            lyricLines = lines
        }
        preview.measure(
            View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(430, View.MeasureSpec.EXACTLY),
        )
        preview.layout(0, 0, 960, 430)

        fun activeCount(pal: Palette, top: Int, center: Int): Int {
            Skin.apply(pal)
            Skin.setBackdrop(top, center)
            shadowOf(Looper.getMainLooper()).idle()
            val bmp = Bitmap.createBitmap(960, 430, Bitmap.Config.ARGB_8888)
            preview.draw(Canvas(bmp))
            val px = IntArray(960 * 430)
            bmp.getPixels(px, 0, 960, 0, 0, 960, 430)
            return px.count { it == CenterLyricPalette.ACTIVE }
        }

        val night = activeCount(Palettes.night, 0xFF0B1020.toInt(), 0xFF121A2B.toInt())
        val day = activeCount(Palettes.day, 0xFFFFFFFF.toInt(), 0xFFF2F0E8.toInt())
        val white = activeCount(Palettes.night, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())

        // 预览条的底板颜色会跟着日夜变，抗锯齿边缘和底板混合后会有几个像素
        // 恰好落回纯绿；这里钉的是「颜色没换」而不是「每一帧逐像素相同」，
        // 所以只允许 0.5% 以内的栅格化抖动。
        val tolerance = 20
        assertTrue(
            "预览条当前句的颜色会随日夜变化：$night vs $day",
            abs(night - day) <= tolerance,
        )
        assertTrue(
            "预览条当前句的颜色会随壁纸变化：$night vs $white",
            abs(night - white) <= tolerance,
        )
        assertTrue("预览条当前句没画出固定翠绿：$night", night > 100)
        println("[fixed-color] preview: night=$night day=$day white=$white")
    }

    /**
     * 日间设置页预览条的可读性回归。
     *
     * 旧实现用 `Skin.surface` 当底板：日间是半透明白 → 白字 / 柔白字等于白底白字。
     * 这里不看「代码里写了什么颜色」，而是**真的在日间主题下画一帧**，
     * 再从像素里取底板色和歌词色，算实际对比度。
     */
    @Test
    fun `日间预览条底板固定深色且白绿可读`() {
        val (_, _, activity) = launch()
        val preview = LyricScalePreviewView(activity).apply {
            layout = LyricLayout.THREE
            scale = 1f
            lineGapScale = 1f
            lyricLines = lines
        }
        preview.measure(
            View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(430, View.MeasureSpec.EXACTLY),
        )
        preview.layout(0, 0, 960, 430)

        Skin.apply(Palettes.day)
        Skin.setBackdrop(0xFFFFFFFF.toInt(), 0xFFF2F0E8.toInt())
        shadowOf(Looper.getMainLooper()).idle()

        val bmp = Bitmap.createBitmap(960, 430, Bitmap.Config.ARGB_8888)
        preview.draw(Canvas(bmp))
        val px = IntArray(960 * 430)
        bmp.getPixels(px, 0, 960, 0, 0, 960, 430)

        // 底板 = 出现次数最多的颜色（描边只有一圈，不会改变众数）。
        val bg = px.toList().groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        assertEquals(
            "日间预览条底板必须固定为深色，不能跟日间 Skin.surface 变白",
            CenterLyricPalette.PREVIEW_BACKDROP,
            bg,
        )
        assertEquals("预览底板必须是不透明色", 255, (bg ushr 24) and 0xFF)
        assertTrue("预览底板亮度仍然偏高：${relativeLuminance(bg)}", relativeLuminance(bg) < 0.05)

        val activePx = px.count { it == CenterLyricPalette.ACTIVE }
        val nearPx = px.count { it == CenterLyricPalette.NEAR }
        assertTrue("日间预览条没画出已唱翠绿：$activePx", activePx > 100)
        assertTrue("日间预览条没画出衬句柔白：$nearPx", nearPx > 100)

        val activeContrast = contrastRatio(CenterLyricPalette.ACTIVE, bg)
        val nearContrast = contrastRatio(CenterLyricPalette.NEAR, bg)
        println(
            "[fixed-color] preview(day): bg=#${Integer.toHexString(bg)} " +
                "active=$activePx($activeContrast:1) near=$nearPx($nearContrast:1)",
        )
        assertTrue("已唱翠绿在日间预览底板上对比度不足：$activeContrast:1", activeContrast >= 7.0)
        assertTrue("衬句柔白在日间预览底板上对比度不足：$nearContrast:1", nearContrast >= 7.0)
    }

    /** WCAG 相对亮度（sRGB）。 */
    private fun relativeLuminance(color: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel((color shr 16) and 0xFF) +
            0.7152 * channel((color shr 8) and 0xFF) +
            0.0722 * channel(color and 0xFF)
    }

    /** WCAG 对比度（1:1 ~ 21:1）。 */
    private fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    /** 起 Activity、量屏幕、拿场景页；跟 [LyricsPreviewRenderTest] 同一套。 */
    private fun launch(): Triple<View, ScenePage, MainActivity> {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1920, 1080)
        shadowOf(Looper.getMainLooper()).idle()

        val launcher = findLauncher(decor)
        assertNotNull("LauncherView 应该挂在窗口里", launcher)
        val field = LauncherView::class.java.getDeclaredField("scenePage").apply { isAccessible = true }
        val scenePage = field.get(launcher) as ScenePage
        scenePage.showCenterLyric = true
        scenePage.lyricLayout = LyricLayout.THREE
        scenePage.setLyricWindow(lines, 1)
        scenePage.setLyricWipeImmediate(0.5f)
        return Triple(decor, scenePage, activity)
    }

    private fun findLauncher(view: View): LauncherView? {
        if (view is LauncherView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) findLauncher(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    /**
     * 换皮肤 / 壁纸 / 封面色画一帧，返回**歌词区域里三种固定色各有多少像素**。
     *
     * 先关歌词画一张底图，再开歌词画一张，两次相减 —— 只留下歌词自己画出来的像素。
     */
    private fun renderScene(
        decor: View,
        scenePage: ScenePage,
        pal: Palette,
        top: Int,
        center: Int,
        mediaAccent: Int?,
    ): Counts {
        Skin.apply(pal)
        Skin.setBackdrop(top, center)
        scenePage.mediaAccent = mediaAccent
        shadowOf(Looper.getMainLooper()).idle()

        scenePage.showCenterLyric = false
        decor.invalidate()
        shadowOf(Looper.getMainLooper()).idle()
        val base = count(shot(decor))

        scenePage.showCenterLyric = true
        scenePage.setLyricWindow(lines, 1)
        scenePage.setLyricWipeImmediate(0.5f)
        decor.invalidate()
        shadowOf(Looper.getMainLooper()).idle()
        val withLyric = count(shot(decor))

        return Counts(
            active = withLyric.active - base.active,
            inactive = withLyric.inactive - base.inactive,
            near = withLyric.near - base.near,
        )
    }

    /**
     * 只扫中央歌词区：x 0..1453（歌词最右安全线）、y 240..763。
     *
     * 避开顶部天气（y < 223）、底部卡片（y >= 764）和右侧车况卡（x > 1453）。
     */
    private fun count(bmp: Bitmap): Counts {
        val x0 = 0
        val y0 = 240
        val w = 1453
        val h = 764 - y0
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, x0, y0, w, h)
        return Counts(
            active = px.count { it == CenterLyricPalette.ACTIVE },
            inactive = px.count { it == CenterLyricPalette.INACTIVE },
            near = px.count { it == CenterLyricPalette.NEAR },
        )
    }

    private fun shot(decor: View): Bitmap {
        val bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        return bmp
    }

    private data class Counts(val active: Int, val inactive: Int, val near: Int) {
        override fun toString(): String = "active=$active, inactive=$inactive, near=$near"
    }
}
