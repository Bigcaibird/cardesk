package com.cardesk.launcher.core.media

/**
 * 首页中央大字歌词的**固定白绿配色**。
 *
 * ## 为什么固定
 *
 * 这块字直接压在壁纸上。之前的取色方式有两处会「猜错」：
 * - 衬句按壁纸中部亮度取墨色（见 [com.cardesk.launcher.core.WallpaperContrast]）：
 *   壁纸是照片时，整块区域的平均亮度代表不了字形背后那一小块底色，
 *   于是同一句歌词会在换壁纸 / 划到另一张图后忽深忽浅；
 * - 当前句已唱部分用主题强调色：换主题、换封面、切日夜，颜色都会跟着漂。
 *
 * 用户要的是**稳定的白绿**：哪句在唱、唱到第几个字，一眼能认出来，
 * 不该因为壁纸、封面、主题或日夜变化。所以这里把颜色钉死，
 * 桌面绘制和设置页预览都只读这一份，避免两处各写一套后再次漂移。
 *
 * ## 色值（ARGB）
 *
 * | 用途 | ARGB | 说明 |
 * | --- | --- | --- |
 * | 已唱 / 当前句逐字 | `0xFF35E0A1` | 薄荷翠绿；在深色底上对比度约 12.3:1 |
 * | 当前句未唱 | `0xFFFFFFFF` | 纯白，和绿色形成「唱到 / 没唱到」的分界 |
 * | 相邻衬句（[LyricSizeTier.NEAR]） | `0xFFEAF6F1` | 高对比柔白，带一点绿调，不抢当前句 |
 * | 更远衬句（[LyricSizeTier.FAR]） | `0xFFD6E7E0` | 再压一档的柔白（当前布局未用到，留给更长的布局） |
 *
 * 白 / 亮绿在浅色壁纸上本身对比度有限，所以正文统一加一层柔和的暗影：
 * `0x99000000`、半径 8px、下移 2px。只做「托底」，不做发光 ——
 * 夜里不会刺眼，浅色壁纸上字缘也不会糊掉。
 */
object CenterLyricPalette {

    /** 已唱到 / 当前句的逐字高亮色（薄荷翠绿）。 */
    const val ACTIVE: Int = 0xFF35E0A1.toInt()

    /** 当前句还没唱到的部分（纯白）。 */
    const val INACTIVE: Int = 0xFFFFFFFF.toInt()

    /** 相邻衬句（上一句 / 下一句）的柔白。 */
    const val NEAR: Int = 0xFFEAF6F1.toInt()

    /** 更远衬句的柔白（当前布局未使用，保留给更长布局）。 */
    const val FAR: Int = 0xFFD6E7E0.toInt()

    /** 正文阴影色（约 60% 黑），用来把白 / 绿字从浅色壁纸上「托」出来。 */
    const val SHADOW_COLOR: Int = 0x99000000.toInt()

    /** 正文阴影模糊半径（设计 px）。 */
    const val SHADOW_RADIUS: Float = 8f

    /** 正文阴影向下偏移（设计 px），模拟自然光从上方来。 */
    const val SHADOW_DY: Float = 2f

    /**
     * 设置页预览条的**固定深色底板**。
     *
     * 预览条不能跟着主题底板走：日间主题的 `Skin.surface` 是半透明白，
     * 白字 / 柔白字压上去等于白底白字；夜间虽然能看，但颜色仍会随主题漂。
     * 这里用一块不透明的近黑底，观感对齐桌面夜间壁纸，
     * 白 / 绿字在日夜两种主题下都有足够对比度。
     *
     * 只给预览条用，不影响桌面壁纸和桌面歌词的实际绘制。
     */
    const val PREVIEW_BACKDROP: Int = 0xFF12171E.toInt()

    /** 预览条描边色（固定 20% 白，压在深色底板上仍有轮廓）。 */
    const val PREVIEW_STROKE: Int = 0x33FFFFFF.toInt()

    /**
     * 衬句字号档 → 固定颜色。
     *
     * 当前句不走这里：它要按擦除比例分「已唱 / 未唱」两色，
     * 见 [ACTIVE] 与 [INACTIVE]。
     */
    fun colorOf(tier: Int): Int = when (tier) {
        LyricSizeTier.MAIN -> ACTIVE
        LyricSizeTier.NEAR -> NEAR
        else -> FAR
    }
}
