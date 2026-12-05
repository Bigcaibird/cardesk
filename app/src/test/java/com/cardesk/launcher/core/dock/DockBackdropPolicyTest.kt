package com.cardesk.launcher.core.dock

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import com.cardesk.launcher.core.Design
import com.cardesk.launcher.core.Glass
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 「通透极简」切页时原车 Dock / 经典 Dock 叠加显示的回归测试（2.0.16-preview 4377 实车反馈）。
 *
 * 两件事必须同时成立：
 * 1. 面板窗口可见时，根背景**永远不透明** —— 它盖着原车导航栏，一透明就露馅；
 * 2. 通透观感改由「同一张壁纸底」提供 —— 底图必须采屏幕**最底部**那一条，
 *    否则接缝上下对不上（通透变成一条颜色错的边）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1920dp-h1080dp-land")
class DockBackdropPolicyTest {

    @After
    fun tearDown() {
        Glass.clear()
    }

    // ---------------------------------------------------------------- 决策

    @Test
    fun `预留区生效时通透极简铺壁纸底（不再透明）`() {
        assertEquals(
            DockBackdropMode.WALLPAPER,
            DockBackdropPolicy.mode(
                nativeInsets = true,
                desktopOnScreen = true,
                minimalStyle = true,
                hasWallpaper = true,
            ),
        )
    }

    @Test
    fun `预留区生效但拿不到壁纸底图时退纯色，也不能透明`() {
        assertEquals(
            DockBackdropMode.OPAQUE,
            DockBackdropPolicy.mode(
                nativeInsets = true,
                desktopOnScreen = true,
                minimalStyle = true,
                hasWallpaper = false,
            ),
        )
    }

    @Test
    fun `预留区生效时经典样式铺纯色`() {
        assertEquals(
            DockBackdropMode.OPAQUE,
            DockBackdropPolicy.mode(
                nativeInsets = true,
                desktopOnScreen = true,
                minimalStyle = false,
                hasWallpaper = true,
            ),
        )
    }

    @Test
    fun `桌面不在前台时通透极简也不许透（盖在别的 App 上）`() {
        assertEquals(
            DockBackdropMode.OPAQUE,
            DockBackdropPolicy.mode(
                nativeInsets = true,
                desktopOnScreen = false,
                minimalStyle = true,
                hasWallpaper = true,
            ),
        )
    }

    @Test
    fun `没有预留区的车保持原来的真透明观感`() {
        assertEquals(
            DockBackdropMode.TRANSPARENT,
            DockBackdropPolicy.mode(
                nativeInsets = false,
                desktopOnScreen = true,
                minimalStyle = true,
                hasWallpaper = true,
            ),
        )
    }

    @Test
    fun `没有预留区且桌面不在前台时铺纯色`() {
        assertEquals(
            DockBackdropMode.OPAQUE,
            DockBackdropPolicy.mode(
                nativeInsets = false,
                desktopOnScreen = false,
                minimalStyle = true,
                hasWallpaper = true,
            ),
        )
    }

    /**
     * 不变量：**只要预留区生效，可见态的根背景就不能是真透明**。
     *
     * 面板窗口和原车 `CarNavigationBar` 占同一段 `[0,968][1920,1080]`，
     * 面板是唯一盖住它的东西。任何一条组合把透明漏回来，实车就是叠加显示。
     */
    @Test
    fun `预留区生效的任意组合都不会是真透明`() {
        for (home in booleanArrayOf(true, false)) {
            for (minimal in booleanArrayOf(true, false)) {
                for (wallpaper in booleanArrayOf(true, false)) {
                    val mode = DockBackdropPolicy.mode(
                        nativeInsets = true,
                        desktopOnScreen = home,
                        minimalStyle = minimal,
                        hasWallpaper = wallpaper,
                    )
                    assertNotEquals(
                        "home=$home minimal=$minimal wallpaper=$wallpaper 不许返回透明",
                        DockBackdropMode.TRANSPARENT,
                        mode,
                    )
                }
            }
        }
    }

    /**
     * 切页现场（第三百三十四轮）：**窗口口径**下切页期间底色**不许变**。
     *
     * 旧判据用 `homeForeground`（焦点口径）：切到导航页时画中画拿焦点，
     * 桌面 `onPause` ⇒ false ⇒ 底色从壁纸底翻成实色 ⇒ **dock 栏样式跟着变**
     * （真车 2026-12-05 反馈）。现在判据是 `desktopOnScreen`（窗口口径）：
     * 切页时桌面窗口一直亮在屏幕上 ⇒ 每一步的底色必须完全一样。
     */
    @Test
    fun `来回切页（窗口一直在屏幕上）时底色完全不变`() {
        val modes = listOf(true, true, true, true, true).map { onScreen ->
            DockBackdropPolicy.mode(
                nativeInsets = true,
                desktopOnScreen = onScreen,
                minimalStyle = true,
                hasWallpaper = true,
            )
        }
        assertTrue("切页过程中每一步都必须不透明", modes.none { it == DockBackdropMode.TRANSPARENT })
        assertEquals("首页=壁纸底", DockBackdropMode.WALLPAPER, modes[0])
        assertTrue(
            "切页全程底色必须一致（不许换样式）：$modes",
            modes.all { it == DockBackdropMode.WALLPAPER },
        )
    }

    /**
     * 别的 App 全屏盖上来（桌面 `onStop`）⇒ 窗口口径为 false ⇒ 铺实色。
     *
     * 这时面板盖在别的 App 上，壁纸底图跟画面无关，不能再拿它冒充毛玻璃。
     */
    @Test
    fun `桌面窗口离开屏幕时铺实色`() {
        assertEquals(
            DockBackdropMode.OPAQUE,
            DockBackdropPolicy.mode(
                nativeInsets = true,
                desktopOnScreen = false,
                minimalStyle = true,
                hasWallpaper = true,
            ),
        )
    }

    // ---------------------------------------------------------------- 绘制

    /**
     * 底图矩阵必须和 `Glass.featheredBlur` 一模一样：`480x270` 按 `Design`
     * 放大 4 倍，再上移 `1080-112`，把屏幕最底部那一条对到窗口 `0..112`。
     */
    @Test
    fun `壁纸底取屏幕最底部那一条，矩阵与羽化模糊一致`() {
        val backdrop = Bitmap.createBitmap(480, 270, Bitmap.Config.ARGB_8888)
        val out = Bitmap.createBitmap(Design.W.toInt(), DockBottomProbe.DESIGN_BAR_HEIGHT, Bitmap.Config.ARGB_8888)
        try {
            Glass.publish(backdrop)
            val drawable = newDrawable()
            drawable.draw(Canvas(out))

            val vals = matrixOf(drawable)
            assertEquals("X 轴 480 → 1920 放大 4 倍", 4f, vals[Matrix.MSCALE_X], 0.01f)
            assertEquals("Y 轴 270 → 1080 放大 4 倍", 4f, vals[Matrix.MSCALE_Y], 0.01f)
            assertEquals("水平不偏移", 0f, vals[Matrix.MTRANS_X], 0.01f)
            assertEquals("取 y=968..1080 那一条", -968f, vals[Matrix.MTRANS_Y], 0.01f)
        } finally {
            Glass.clear()
            backdrop.recycle()
            out.recycle()
        }
    }

    @Test
    fun `拿不到壁纸底图时铺满不透明兜底色`() {
        val out = Bitmap.createBitmap(Design.W.toInt(), DockBottomProbe.DESIGN_BAR_HEIGHT, Bitmap.Config.ARGB_8888)
        try {
            Glass.publish(null)
            val drawable = newDrawable()
            drawable.draw(Canvas(out))

            val paint = paintOf(drawable)
            assertEquals("必须铺兜底色", FALLBACK, paint.color)
            assertEquals("兜底色必须完全不透明", 255, paint.alpha)
            assertEquals("拿不到底图时不应该挂 shader", null, paint.shader)
        } finally {
            out.recycle()
        }
    }

    @Test
    fun `壁纸底图被回收后仍然铺兜底色`() {
        val out = Bitmap.createBitmap(Design.W.toInt(), DockBottomProbe.DESIGN_BAR_HEIGHT, Bitmap.Config.ARGB_8888)
        val backdrop = Bitmap.createBitmap(480, 270, Bitmap.Config.ARGB_8888)
        try {
            Glass.publish(backdrop)
            backdrop.recycle()
            val drawable = newDrawable()
            drawable.draw(Canvas(out))

            val paint = paintOf(drawable)
            assertEquals("回收的底图不能用，必须退兜底色", FALLBACK, paint.color)
            assertEquals("兜底色必须完全不透明", 255, paint.alpha)
            assertEquals("回收的底图不应该挂 shader", null, paint.shader)
        } finally {
            Glass.clear()
            out.recycle()
        }
    }

    @Test
    fun `壁纸底对外声明不透明`() {
        @Suppress("DEPRECATION")
        assertEquals(PixelFormat.OPAQUE, newDrawable().opacity)
    }

    // ---------------------------------------------------------------- 工具

    private fun newDrawable() = DockWallpaperStripDrawable(FALLBACK).apply {
        setBounds(0, 0, Design.W.toInt(), DockBottomProbe.DESIGN_BAR_HEIGHT)
    }

    private fun matrixOf(drawable: DockWallpaperStripDrawable): FloatArray {
        val f = DockWallpaperStripDrawable::class.java.getDeclaredField("matrix").apply { isAccessible = true }
        val m = f.get(drawable) as Matrix
        return FloatArray(9).also { m.getValues(it) }
    }

    private fun paintOf(drawable: DockWallpaperStripDrawable): Paint {
        val f = DockWallpaperStripDrawable::class.java.getDeclaredField("paint").apply { isAccessible = true }
        return f.get(drawable) as Paint
    }

    private companion object {
        /** [GlobalDockService.OPAQUE_BAR_COLOR] 同一个值。 */
        const val FALLBACK = 0xFF162E2C.toInt()
    }
}
