package com.cardesk.launcher.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.cardesk.launcher.core.media.CenterLyricPalette
import com.cardesk.launcher.ui.widget.LyricWipeText
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * 擦除高亮的**阴影防重影**回归。
 *
 * 背景：`ScenePage` 给首页大字歌词设了固定 `shadowLayer`，再交给
 * [LyricWipeText.draw] 画「整行暗色 → 已唱段翠绿 → 边缘软过渡」三遍。
 * 旧实现三遍都带着同一个 shadowLayer：
 *
 * - 已唱段的阴影叠了两遍，明显发黑；
 * - 第 2 / 3 遍的 `clipRect` 又把阴影切出一条竖向硬边。
 *
 * 这里用**同一段文字、同一个 paint** 画图，取基线下方的纯阴影带
 * （没有字形墨迹）逐像素比灰度：
 *
 * - `fraction = 0`：只有第 1 遍整行绘制，是「单层阴影」的基准；
 * - `fraction = 0.5`：走完整的三遍擦除；
 * - 同一行画两遍：**人为制造双层阴影**，用来证明这套像素比较真的能抓到重影。
 *
 * 单层 vs 擦除必须几乎无差；单层 vs 人为双层必须明显有差。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LyricWipeShadowTest {

    /** 全大写 U：字底正好落在 baseline，baseline 下方只有阴影、没有字形。 */
    private val text = "UUUUUU"

    @Test
    fun `擦除高亮不会重复叠加阴影或裁出硬边`() {
        val single = render(fraction = 0f)
        val wiped = render(fraction = 0.5f)
        val doubled = render(fraction = 0f, repeat = 2)

        val baseMin = bandMin(single)
        val wipedDiff = bandDiff(single, wiped)
        val doubledDiff = bandDiff(single, doubled)
        println(
            "[wipe-shadow] baseline 下阴影带 min=$baseMin " +
                "擦除差值=$wipedDiff 人为双层差值=$doubledDiff",
        )

        // 先证明「阴影真的画出来了」：否则白底上两张全白图也会 0 差通过。
        assertTrue("阴影带是纯白（min=$baseMin），阴影没渲染，本测试无效", baseMin < 240)
        // 再证明「像素比较有灵敏度」：人为叠两层必须能被抓到。
        assertTrue("测试不敏感：人为叠两层阴影差值只有 $doubledDiff", doubledDiff > 8)
        // 最后才是回归断言：修复后，擦除三遍与只画一遍的阴影必须一致。
        assertTrue("擦除段把阴影叠了两遍或裁出了硬边：最大灰度差 $wipedDiff", wipedDiff <= 4)
    }

    /**
     * 白底上画一行字。
     *
     * @param fraction 0 = 只有整行那一遍（单层阴影）；0.5 = 完整擦除三遍。
     * @param repeat 重复绘制整行的次数；2 = 人为双层阴影（仅用于灵敏度对照）。
     */
    private fun render(fraction: Float, repeat: Int = 1): Bitmap {
        val bmp = Bitmap.createBitmap(600, 220, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 72f
            textAlign = Paint.Align.LEFT
        }
        repeat(repeat) {
            paint.setShadowLayer(
                CenterLyricPalette.SHADOW_RADIUS,
                0f,
                CenterLyricPalette.SHADOW_DY,
                CenterLyricPalette.SHADOW_COLOR,
            )
            LyricWipeText.draw(
                canvas = canvas,
                text = text,
                cx = 300f,
                baseline = 140f,
                paint = paint,
                activeColor = CenterLyricPalette.ACTIVE,
                inactiveColor = CenterLyricPalette.INACTIVE,
                fraction = fraction,
                edgePx = 6f,
                maxWidth = 0f,
            )
        }
        return bmp
    }

    /** 基线下纯阴影带里最深的灰度（255 = 纯白，说明阴影没画出来）。 */
    private fun bandMin(bmp: Bitmap): Int {
        var min = 255
        for (y in 144 until 156) {
            for (x in 0 until 600) {
                min = minOf(min, gray(bmp.getPixel(x, y)))
            }
        }
        return min
    }

    /** 基线下纯阴影带里的最大灰度差。 */
    private fun bandDiff(a: Bitmap, b: Bitmap): Int {
        var worst = 0
        for (y in 144 until 156) {
            for (x in 0 until 600) {
                worst = maxOf(worst, abs(gray(a.getPixel(x, y)) - gray(b.getPixel(x, y))))
            }
        }
        return worst
    }

    private fun gray(c: Int): Int {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }
}
