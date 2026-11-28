package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 卡片风格（第五十八轮）的纯逻辑回归。
 *
 * 这一组是 **JVM 单测**（不碰 Android），钉住四件事：
 * 1. 透明度只缩放 alpha，RGB 不动；
 * 2. 自选卡片色后，卡内两层按明度差**派生**（层级关系还在）；
 * 3. 圆角改动时内嵌块 / 图标底**等比缩放**；
 * 4. 越界输入被夹回合法区间。
 */
class CardStyleTest {

    @Test
    fun 默认值是原样不透明() {
        assertEquals(100, CardStyle.DEFAULT_OPACITY)
        assertEquals(24, CardStyle.DEFAULT_RADIUS)
        assertEquals("卡片风格默认不该改主题", Palettes.night, CardStyle.apply(Palettes.night, 0, 100, 28))
    }

    @Test
    fun 透明度只缩放alpha不动rgb() {
        // 第242轮设计改造：卡片底改为 62% 白（夜间 66%），`surface` 本身就带 alpha，
        // 所以透明度的口径是「在底色自带的 alpha 上再乘一档」，不再是固定 0xFF×50%。
        fun halfAlpha(c: Int) = (((c ushr 24) and 0xFF) * 50 + 50) / 100
        val out = CardStyle.apply(Palettes.night, 0, 50, 28)
        assertEquals(halfAlpha(Palettes.night.surface), (out.surface ushr 24) and 0xFF)
        assertEquals(Palettes.night.surface and 0x00FFFFFF, out.surface and 0x00FFFFFF)
        // 卡内两层也要跟着一起透明（各自的底色 alpha 不同，各乘各的）
        assertEquals(halfAlpha(Palettes.night.surfaceStrong), (out.surfaceStrong ushr 24) and 0xFF)
        assertEquals(halfAlpha(Palettes.night.surfaceSoft), (out.surfaceSoft ushr 24) and 0xFF)
    }

    @Test
    fun 自选颜色后卡面就是自选色() {
        val custom = 0xFF3A6EA5.toInt()
        val out = CardStyle.apply(Palettes.night, custom, 100, 28)
        assertEquals(custom, out.surface)
        // 两层内嵌面必须和卡面**不同**（否则层级没了）
        assertNotEquals(out.surface, out.surfaceStrong)
        assertNotEquals(out.surface, out.surfaceSoft)
        // 夜间：强面比卡面亮、弱面比卡面暗
        assertTrue(
            "夜间强面应该更亮",
            (out.surfaceStrong and 0xFFFFFF) > (out.surface and 0xFFFFFF),
        )
        assertTrue(
            "夜间弱面应该更暗",
            (out.surfaceSoft and 0xFFFFFF) < (out.surface and 0xFFFFFF),
        )
    }

    @Test
    fun 日间自选颜色的层级方向相反() {
        val custom = 0xFFE8D7B0.toInt()
        val out = CardStyle.apply(Palettes.day, custom, 100, 28)
        assertEquals(custom, out.surface)
        assertTrue(
            "日间强面应该更暗",
            (out.surfaceStrong and 0xFFFFFF) < (out.surface and 0xFFFFFF),
        )
    }

    @Test
    fun 透明度与颜色可以叠加() {
        val custom = 0xFF3A6EA5.toInt()
        val out = CardStyle.apply(Palettes.night, custom, 40, 28)
        assertEquals(0x66, (out.surface ushr 24) and 0xFF)
        assertEquals(custom and 0x00FFFFFF, out.surface and 0x00FFFFFF)
    }

    @Test
    fun 圆角改动时内嵌块等比缩放() {
        CardStyle.applyRadius(40)
        assertEquals(40f, Shape.CARD, 0.01f)
        assertEquals(40f * 18f / 28f, Shape.INNER, 0.01f)
        assertEquals(40f * 16f / 28f, Shape.TILE, 0.01f)
        // 胶囊永远是胶囊
        assertEquals(999f, Shape.PILL, 0.01f)
        // 复位回默认值，后面的用例不受影响
        // 第242轮设计改造：卡片圆角 28 → 24，内嵌块按同一比例派生。
        CardStyle.applyRadius(CardStyle.DEFAULT_RADIUS)
        assertEquals(24f, Shape.CARD, 0.01f)
        assertEquals(24f * 18f / 28f, Shape.INNER, 0.01f)
        assertEquals(24f * 16f / 28f, Shape.TILE, 0.01f)
    }

    @Test
    fun 越界输入被夹回() {
        // 第三百二十二轮：下限从 20 放到 0 —— 0 是合法值，负数才夹回 0。
        assertEquals(0, CardStyle.clampOpacity(0))
        assertEquals(CardStyle.MIN_OPACITY, CardStyle.clampOpacity(-10))
        assertEquals(0, CardStyle.MIN_OPACITY)
        assertEquals(CardStyle.MAX_OPACITY, CardStyle.clampOpacity(180))
        assertEquals(CardStyle.MIN_RADIUS, CardStyle.clampRadius(-5))
        assertEquals(CardStyle.MAX_RADIUS, CardStyle.clampRadius(999))
        // 夹过之后套用也不能出意外。
        // 第242轮设计改造：卡片底改为 62% 白（夜间 66%），100% 透明度 =
        // 不再额外压 alpha ⇒ 卡面保持底色自带的 alpha，而不是 0xFF。
        val out = CardStyle.apply(Palettes.night, 0, 999, -3)
        assertEquals(
            (Palettes.night.surface ushr 24) and 0xFF,
            (out.surface ushr 24) and 0xFF,
        )
    }

    @Test
    fun 颜色混合与alpha缩放() {
        assertEquals(0xFFFFFFFF.toInt(), CardStyle.mix(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0f))
        assertEquals(0xFF000000.toInt(), CardStyle.mix(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 1f))
        assertEquals(0xFF808080.toInt(), CardStyle.mix(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0.5f))
        assertEquals(0x80102030.toInt(), CardStyle.scaleAlpha(0xFF102030.toInt(), 0.5f))
        assertEquals(0x00102030, CardStyle.scaleAlpha(0xFF102030.toInt(), 0f))
    }

    /** 第三百二十三轮：底栏（Dock / 槽位条背板 = `Skin.NAV_BG` ← `Palette.dock`）也吃这档透明度。 */
    @Test
    fun 底栏也随透明度缩放() {
        fun alphaOf(c: Int) = (c ushr 24) and 0xFF

        // 100%：底栏一个像素都不动（还是主题自带的那档 alpha）
        val full = CardStyle.apply(Palettes.night, 0, 100, 24)
        assertEquals(Palettes.night.dock, full.dock)

        // 50%：alpha 减半，RGB 不动
        val half = CardStyle.apply(Palettes.night, 0, 50, 24)
        assertEquals((alphaOf(Palettes.night.dock) + 1) / 2, alphaOf(half.dock))
        assertEquals(Palettes.night.dock and 0x00FFFFFF, half.dock and 0x00FFFFFF)

        // 0%：底栏完全透明，只剩绘制层的 1px 描边（描边不归这个滑杆管）
        val zero = CardStyle.apply(Palettes.night, 0, 0, 24)
        assertEquals(0, alphaOf(zero.dock))
        assertEquals(Palettes.night.dock and 0x00FFFFFF, zero.dock and 0x00FFFFFF)

        // 自选卡片色只染卡面，**不染底栏**（底栏色相仍跟主题）
        val custom = CardStyle.apply(Palettes.night, 0xFF3A6EA5.toInt(), 50, 24)
        assertEquals(Palettes.night.dock and 0x00FFFFFF, custom.dock and 0x00FFFFFF)
        // 日间同理
        val dayZero = CardStyle.apply(Palettes.day, 0, 0, 24)
        assertEquals(0, alphaOf(dayZero.dock))
    }
}
