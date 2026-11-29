package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第三百二十四轮：Dock 高亮键的「强调色块状底」。
 *
 * 背景：首页键激活态 / 应用键抽屉打开时，底块原来直接用 `Skin.ACCENT_SOFT`
 * （12~18% 的强调色）当填充色画在玻璃卡上 —— 底色其实是**模糊壁纸**，
 * 深色壁纸下这块高亮会被糊成黑块，与画板里的薄荷实心底不一致。
 * 现在改成 `ACCENT_SOFT` 叠在 `surfaceStrong` 上的合成色。
 */
class AccentSoftTileTest {

    private fun alphaOf(c: Int) = (c ushr 24) and 0xFF
    private fun redOf(c: Int) = (c ushr 16) and 0xFF
    private fun greenOf(c: Int) = (c ushr 8) and 0xFF
    private fun blueOf(c: Int) = c and 0xFF

    @Test
    fun 日间高亮底是浅薄荷实心块() {
        Skin.apply(Palettes.day)
        val tile = Skin.ACCENT_SOFT_TILE
        // 足够实：不能被背后的深色壁纸糊掉
        assertTrue("alpha=${alphaOf(tile)} 偏低", alphaOf(tile) >= 0xC0)
        // 足够浅：观感是画板里那块薄荷底，而不是深色块
        assertTrue("亮度=${redOf(tile)} 偏低", redOf(tile) >= 190)
        // 带青绿倾向：G/B 明显高于 R
        assertTrue(greenOf(tile) - redOf(tile) >= 8)
        assertTrue(blueOf(tile) - redOf(tile) >= 8)
    }

    @Test
    fun 夜间高亮底是深青实心块() {
        Skin.apply(Palettes.night)
        val tile = Skin.ACCENT_SOFT_TILE
        assertTrue("alpha=${alphaOf(tile)} 偏低", alphaOf(tile) >= 0xC0)
        assertTrue("亮度=${greenOf(tile)} 偏高", greenOf(tile) <= 110)
        assertTrue(greenOf(tile) > redOf(tile))
    }

    @Test
    fun 卡片透明度会一起影响高亮底() {
        // 透明度和卡片走同一档：0% 时玻璃面整片退掉，只剩强调色自身那 12% 的淡染
        // （不硬归零 —— 强调色底的 alpha 本身来自主题，不属于「卡面填充」）；
        // 关键是不能再是一块实心亮色。
        Skin.apply(CardStyle.apply(Palettes.day, 0, 0, 24))
        assertTrue("alpha=${alphaOf(Skin.ACCENT_SOFT_TILE)} 仍然太实", alphaOf(Skin.ACCENT_SOFT_TILE) <= 0x30)
        // 100% 时回到「叠了玻璃面的实心底」（不是强调色原值，也不是透明）
        Skin.apply(CardStyle.apply(Palettes.day, 0, 100, 24))
        assertTrue("alpha=${alphaOf(Skin.ACCENT_SOFT_TILE)} 偏低", alphaOf(Skin.ACCENT_SOFT_TILE) >= 0xC0)
        assertTrue("亮度=${redOf(Skin.ACCENT_SOFT_TILE)} 偏低", redOf(Skin.ACCENT_SOFT_TILE) >= 190)
        // 叠加后色相仍偏青绿（不是纯白）
        assertTrue(greenOf(Skin.ACCENT_SOFT_TILE) > redOf(Skin.ACCENT_SOFT_TILE))
    }
}
