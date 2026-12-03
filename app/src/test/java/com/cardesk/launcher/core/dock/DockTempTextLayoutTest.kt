package com.cardesk.launcher.core.dock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dock 温区胶囊「温度 + °」排版（第 20 项）。
 *
 * 用户要求：去掉分区文字、温度放大、在栏位里严格居中。
 * 这里不依赖 Android，只钉纯几何：
 * - 字号确实比旧版（26 / 13）大；
 * - 24.5 / HI / LO / -- / 32.0 在 205、207 两种胶囊宽度下都不越过 ± 命中区；
 * - 水平中心 = 胶囊中心，垂直按 ascent/descent 字体盒对称；
 * - 放不下时整组等比缩小，而不是溢出。
 */
class DockTempTextLayoutTest {

    private val oldNumberSize = 26f
    private val oldDegreeSize = 13f

    @Test
    fun `温度字号比旧版大且度数符号仍是更小的上标`() {
        assertTrue(
            "数字字号必须大于旧版 26（实际 ${DockTempTextLayout.NUMBER_TEXT_SIZE}）",
            DockTempTextLayout.NUMBER_TEXT_SIZE > oldNumberSize,
        )
        // 「放大一点」而不是翻倍：36 左右，既明显又不顶到 72 高的胶囊边。
        assertTrue(
            "数字字号应在 34..38 之间（实际 ${DockTempTextLayout.NUMBER_TEXT_SIZE}）",
            DockTempTextLayout.NUMBER_TEXT_SIZE in 34f..38f,
        )
        assertTrue(
            "度数符号也要跟着放大（旧版 $oldDegreeSize，实际 ${DockTempTextLayout.DEGREE_TEXT_SIZE}）",
            DockTempTextLayout.DEGREE_TEXT_SIZE > oldDegreeSize,
        )
        assertTrue(
            "度数符号必须比数字小，保持上标关系",
            DockTempTextLayout.DEGREE_TEXT_SIZE < DockTempTextLayout.NUMBER_TEXT_SIZE,
        )
    }

    @Test
    fun `两种胶囊的可用文字宽度都由两端命中区推出`() {
        // 205 − 56×2 − 8 = 85；207 − 56×2 − 8 = 87
        assertEquals(85f, DockTempTextLayout.maxTextWidth(205f), 0.001f)
        assertEquals(87f, DockTempTextLayout.maxTextWidth(207f), 0.001f)
        // 极端窄胶囊也不能算出 0 或负数（后续除法会炸）。
        assertTrue(DockTempTextLayout.maxTextWidth(60f) > 0f)
    }

    @Test
    fun `24点5 在 36 号字下无需缩小就能放进主驾胶囊`() {
        // Roboto Bold 36px 下「24.5」约 70.4、° 约 6.1，合计约 76.5；
        // 这里用略保守的 78 验证仍有呼吸位。
        val natural = 78f
        val max = DockTempTextLayout.maxTextWidth(205f)
        assertEquals(1f, DockTempTextLayout.scaleFor(natural, max), 0.001f)
        assertTrue("24.5 不应贴着命中区（$natural / $max）", natural <= max - 4f)
    }

    @Test
    fun `常见温度文案在两种胶囊里都水平严格居中且不溢出`() {
        // 按 36 号粗体量出来的近似宽度：24.5 / 32.0、HI、LO、--。
        val widths = linkedMapOf(
            "24.5" to 76.5f,
            "32.0" to 76.5f,
            "HI" to 45f,
            "LO" to 42f,
            "--" to 24f,
        )
        for (pillW in listOf(205f, 207f)) {
            val cx = 1000f
            val max = DockTempTextLayout.maxTextWidth(pillW)
            for ((text, natural) in widths) {
                val k = DockTempTextLayout.scaleFor(natural, max)
                val numW = natural * k
                val degW = 6.1f * k
                val place = DockTempTextLayout.place(
                    centerX = cx,
                    centerY = 56f,
                    numberWidth = numW,
                    degreeWidth = degW,
                    ascent = -34.2f * k,
                    descent = 8.9f * k,
                    numberTextSize = 36f * k,
                )
                val groupW = numW + degW
                assertTrue(
                    "「$text」在 ${pillW}px 胶囊里放不下：$groupW > $max",
                    groupW <= max + 0.001f,
                )
                assertEquals(
                    "「$text」没有水平居中",
                    cx,
                    place.left + place.groupWidth / 2f,
                    0.001f,
                )
                // 左右都不越过两端 56 的命中区。
                assertTrue(
                    "「$text」左边压到减号命中区",
                    place.left >= cx - pillW / 2f + DockTempTextLayout.HIT_INSET,
                )
                assertTrue(
                    "「$text」右边压到加号命中区",
                    place.left + place.groupWidth <= cx + pillW / 2f - DockTempTextLayout.HIT_INSET,
                )
            }
        }
    }

    @Test
    fun `垂直按 ascent 与 descent 的字体盒严格居中`() {
        val cy = 56f
        val ascent = -34.2f
        val descent = 8.9f
        val place = DockTempTextLayout.place(
            centerX = 1000f,
            centerY = cy,
            numberWidth = 76.5f,
            degreeWidth = 6.1f,
            ascent = ascent,
            descent = descent,
            numberTextSize = 36f,
        )
        val top = place.numberBaseline + ascent
        val bottom = place.numberBaseline + descent
        assertEquals("字体盒中心应落在胶囊中心", cy, (top + bottom) / 2f, 0.001f)
        assertEquals("盒顶到中心的距离", cy - top, bottom - cy, 0.001f)
    }

    @Test
    fun `度数符号基线按数字字号比例抬升`() {
        val place = DockTempTextLayout.place(
            centerX = 1000f,
            centerY = 56f,
            numberWidth = 76.5f,
            degreeWidth = 6.1f,
            ascent = -34.2f,
            descent = 8.9f,
            numberTextSize = 36f,
        )
        assertEquals(
            place.numberBaseline - 36f * DockTempTextLayout.DEGREE_RISE_RATIO,
            place.degreeBaseline,
            0.001f,
        )
        assertTrue("度数符号必须高于数字基线", place.degreeBaseline < place.numberBaseline)
    }

    @Test
    fun `放不下时整组等比缩小而不是溢出`() {
        assertEquals(0.5f, DockTempTextLayout.scaleFor(170f, 85f), 0.001f)
        assertEquals(1f, DockTempTextLayout.scaleFor(85f, 85f), 0.001f)
        assertEquals(1f, DockTempTextLayout.scaleFor(10f, 85f), 0.001f)
        // 非法输入不参与除法。
        assertEquals(1f, DockTempTextLayout.scaleFor(0f, 85f), 0.001f)
        assertEquals(1f, DockTempTextLayout.scaleFor(80f, 0f), 0.001f)
    }
}
