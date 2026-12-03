package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页中央大字歌词**固定白绿配色**的纯 JVM 回归。
 *
 * 锁三件事：
 * 1. 色值本身是钉死的（改一个字节都要有人在这里点头）；
 * 2. 字号档 → 颜色的映射固定；
 * 3. 已唱 / 未唱 / 衬句两两不同 —— 否则「唱到第几个字」看不出来。
 */
class CenterLyricPaletteTest {

    @Test
    fun `色值与设计稿一致`() {
        assertEquals(0xFF35E0A1.toInt(), CenterLyricPalette.ACTIVE)
        assertEquals(0xFFFFFFFF.toInt(), CenterLyricPalette.INACTIVE)
        assertEquals(0xFFEAF6F1.toInt(), CenterLyricPalette.NEAR)
        assertEquals(0xFFD6E7E0.toInt(), CenterLyricPalette.FAR)
        assertEquals(0x99000000.toInt(), CenterLyricPalette.SHADOW_COLOR)
        assertEquals(8f, CenterLyricPalette.SHADOW_RADIUS, 0f)
        assertEquals(2f, CenterLyricPalette.SHADOW_DY, 0f)
    }

    @Test
    fun `字号档映射到固定颜色`() {
        assertEquals(CenterLyricPalette.ACTIVE, CenterLyricPalette.colorOf(LyricSizeTier.MAIN))
        assertEquals(CenterLyricPalette.NEAR, CenterLyricPalette.colorOf(LyricSizeTier.NEAR))
        assertEquals(CenterLyricPalette.FAR, CenterLyricPalette.colorOf(LyricSizeTier.FAR))
        // 未知档位兜底到最远档，不抛异常。
        assertEquals(CenterLyricPalette.FAR, CenterLyricPalette.colorOf(99))
    }

    @Test
    fun `已唱未唱与衬句必须两两可分`() {
        assertNotEquals(CenterLyricPalette.ACTIVE, CenterLyricPalette.INACTIVE)
        assertNotEquals(CenterLyricPalette.ACTIVE, CenterLyricPalette.NEAR)
        assertNotEquals(CenterLyricPalette.INACTIVE, CenterLyricPalette.NEAR)
        assertNotEquals(CenterLyricPalette.NEAR, CenterLyricPalette.FAR)
    }

    @Test
    fun `白绿两色对深色底都有足够对比度`() {
        // 相对亮度 + 无障碍对比度公式；只用来守「别调成灰蒙蒙的一档」。
        fun luma(c: Int): Double {
            fun ch(shift: Int): Double {
                val v = ((c shr shift) and 0xFF) / 255.0
                return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * ch(16) + 0.7152 * ch(8) + 0.0722 * ch(0)
        }
        fun contrast(a: Int, b: Int): Double {
            val la = luma(a)
            val lb = luma(b)
            val hi = maxOf(la, lb)
            val lo = minOf(la, lb)
            return (hi + 0.05) / (lo + 0.05)
        }
        val black = 0xFF000000.toInt()
        assertTrue(contrast(CenterLyricPalette.ACTIVE, black) >= 7.0)
        assertTrue(contrast(CenterLyricPalette.INACTIVE, black) >= 15.0)
        assertTrue(contrast(CenterLyricPalette.NEAR, black) >= 12.0)
    }
}
