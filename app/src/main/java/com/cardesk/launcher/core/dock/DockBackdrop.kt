package com.cardesk.launcher.core.dock

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import com.cardesk.launcher.core.Design
import com.cardesk.launcher.core.Glass

/**
 * 全局 Dock 面板窗口**可见时**，最底层该铺什么。
 *
 * 三种取值对应三种窗口处境，见 [DockBackdropPolicy.mode]。
 */
enum class DockBackdropMode {
    /** 真透明：面板没压在原车导航栏上，透过去看到的是桌面自己的内容。 */
    TRANSPARENT,

    /** 不透明壁纸底 + 上层羽化模糊：既保留「通透」观感，又把原车栏彻底盖住。 */
    WALLPAPER,

    /** 纯不透明底色（[GlobalDockService] 里的 `OPAQUE_BAR_COLOR`）。 */
    OPAQUE,
}

/**
 * 全局 Dock 面板「可见态」根背景的决策（纯函数，便于单测）。
 *
 * ## 为什么需要这个决策
 *
 * 预留区生效的设备上，我们的面板窗口（`TYPE_NAVIGATION_BAR_PANEL`）和原车
 * `CarNavigationBar` 占的是**同一段** `[0,968][1920,1080]`，而且面板在它上面 ——
 * 原车那条栏没有别的办法压住，**只有面板的不透明像素**能盖住它
 * （见 [GlobalDockService.applyBlank] 的注释）。
 *
 * 但「通透极简」样式又要求整条 Dock 是半透明毛玻璃（
 * [com.cardesk.launcher.ui.shell.DockBarView] 的 `featheredBlur` 分支：顶部
 * alpha 0、底部 alpha 1 的模糊壁纸 + 雾面渐变）。如果根背景直接铺
 * `Color.TRANSPARENT`，那 112px 里 alpha < 1 的部分就会把原车栏透出来 ——
 * 实车表现就是「原车 Dock 和我们这条通透 Dock 叠在一起」。
 *
 * 所以「通透」不能靠**透明**换，只能靠**同一张壁纸底图**换：
 * 根背景铺不透明的模糊壁纸（[DockWallpaperStripDrawable]），
 * 上面照旧画 `featheredBlur`。两者采的是同一块壁纸、同一个矩阵，
 * 叠出来的观感仍是毛玻璃，但底下已经没有缝可以露出原车栏。
 *
 * ## 第三百三十四轮：判据从「焦点」改成「窗口」（切页时 Dock 样式会变）
 *
 * 真车反馈（2026-12-05）：**切换页面时 dock 栏的样式会变**，
 * 「像是 dock 栏下面多了一层什么」。
 *
 * 根因：这里的判据用的是 `homeForeground` —— 那是**焦点**口径
 * （`onResume`/`onPause`）。切到导航页时画中画承载面（`ActivityView`）
 * 把焦点抢走 → 桌面走 `onPause` → `homeForeground=false` ⇒ 根背景从
 * `WALLPAPER`（壁纸底 + 羽化毛玻璃）翻成 `OPAQUE`（一条实色）⇒
 * **dock 栏整条换了个样子**；切回首页又翻回去 —— 来回切页就在两种样式之间闪。
 *
 * 判据必须换成**窗口口径**（`onStart`/`onStop`，见
 * [com.cardesk.launcher.core.HomeForeground.isOnScreen]）：
 * 切页时桌面窗口一直亮在屏幕上（用户眼前就是我们的桌面），
 * 只有别的 App 全屏盖上来时才会 `onStop`。
 *
 * ## 关键不变量
 *
 * **预留区生效（`nativeInsets == true`）时，可见态永远不能返回
 * [DockBackdropMode.TRANSPARENT]。** [DockBackdropPolicyTest] 守着这条。
 */
object DockBackdropPolicy {

    /**
     * @param nativeInsets 预留区是否生效（面板是否压在原车导航栏上）
     * @param desktopOnScreen 桌面**窗口**是否还在屏幕上（`onStart`/`onStop` 口径）
     * @param minimalStyle 是否「通透极简」样式（`Prefs.dockStyle == DOCK_STYLE_MINIMAL`）
     * @param hasWallpaper 是否拿得到壁纸底图（[Glass.backdrop] 非空且未回收）
     */
    fun mode(
        nativeInsets: Boolean,
        desktopOnScreen: Boolean,
        minimalStyle: Boolean,
        hasWallpaper: Boolean,
    ): DockBackdropMode = when {
        // 桌面窗口不在屏幕上：面板盖在别的 App 上，壁纸底图跟画面无关，铺纯色。
        !desktopOnScreen -> DockBackdropMode.OPAQUE
        // 经典玻璃样式：本来就是整条不透明底 + 玻璃卡面。
        !minimalStyle -> DockBackdropMode.OPAQUE
        // 预留区生效 + 有壁纸：不透明壁纸底，观感依旧是通透毛玻璃。
        nativeInsets && hasWallpaper -> DockBackdropMode.WALLPAPER
        // 预留区生效但壁纸底图还没算好：宁可先铺纯色，也不能露出原车栏。
        nativeInsets -> DockBackdropMode.OPAQUE
        // 没有预留区：面板不压原车栏，保持原来的真透明（透过去是桌面自己的画面）。
        else -> DockBackdropMode.TRANSPARENT
    }
}

/**
 * 全局 Dock 面板的「壁纸底」：把 [Glass.backdrop] 里**屏幕最底部那一条**
 * 不透明地铺满整个 Drawable。
 *
 * 矩阵与 `Glass.featheredBlur` 完全一致（壁纸按 `Design` 尺寸铺满整屏，
 * 再把 `y ∈ [1080-112, 1080]` 对到窗口的 `0..112`），所以它和上层那条
 * 羽化模糊是**逐像素对齐**的：底色是什么，模糊就是从同一个地方采的。
 *
 * 拿不到壁纸底图（服务刚起来 / 壁纸正在重算）时铺 [fallbackColor] ——
 * 这个 Drawable 在任何情况下都**不透明**，这是它存在的全部意义。
 */
class DockWallpaperStripDrawable(
    private val fallbackColor: Int,
) : Drawable() {

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val matrix = Matrix()

    /** 与当前 shader 绑定的底图，避免每帧重建 BitmapShader（和 [Glass] 同样的缓存策略）。 */
    private var shaderBitmap: Bitmap? = null
    private var shader: BitmapShader? = null

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        paint.shader = null
        paint.color = fallbackColor
        paint.alpha = 255
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), paint)

        val bmp = Glass.backdrop ?: return
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
        if (bmp !== shaderBitmap || shader == null) {
            shaderBitmap = bmp
            shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        val blurShader = shader ?: return

        // ① 底图 → 设计坐标（壁纸铺满 1920×1080）
        matrix.setScale(Design.W / bmp.width.toFloat(), Design.H / bmp.height.toFloat())
        // ② 取屏幕最底部那一条：设计 y = (1080 - 112) 对到窗口 y = 0
        matrix.postTranslate(0f, -(Design.H - DockBottomProbe.DESIGN_BAR_HEIGHT))
        // ③ 设计坐标 → 窗口真实像素（窗口宽度 / 1920，等比；高度由屏宽推出，同一比例）
        val s = w / Design.W
        matrix.postScale(s, s)
        blurShader.setLocalMatrix(matrix)

        paint.shader = blurShader
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), paint)
        paint.shader = null
    }

    override fun setAlpha(alpha: Int) {
        // 底必须是实心的：上层羽化模糊自己会做透明度，这里不接受整体 alpha。
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        // 同上：不参与调色。
    }

    @Deprecated("Deprecated in Drawable", ReplaceWith("PixelFormat.OPAQUE"))
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
