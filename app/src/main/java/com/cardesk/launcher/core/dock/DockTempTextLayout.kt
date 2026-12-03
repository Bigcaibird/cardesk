package com.cardesk.launcher.core.dock

/**
 * Dock 温区胶囊里「温度数字 + °」这一组文字的纯几何排版。
 *
 * 之前这里画三行内容：数字、度数符号、下方 14px 的「主驾 / 副驾」。
 * 第 20 项要求去掉分区文字、把温度放大并严格居中，因此把排版规则单独抽出来：
 *
 * - 水平：整组（数字宽 + 度数符号宽）以胶囊中心 [centerX] 为轴左右对称；
 * - 垂直：数字按 **ascent / descent 的字体盒**居中（不是按基线拍脑袋减一个常数），
 *   这样换字体、换字号都不会再出现「看着偏上/偏下」；
 * - 放不下时整组等比缩小，保证 24.5 / HI / LO / -- 这类文案都不越过两端的 ± 命中区。
 *
 * 纯逻辑不碰 Android，方便 JVM 单测逐条钉住几何结果。
 */
object DockTempTextLayout {

    /**
     * 温度数字字号（设计 px）。
     *
     * 画板旧值是 26；去掉下方分区文字后胶囊里只剩「− 数字° +」，
     * 放大到 36（约 1.38 倍），仍与 72 高的胶囊、两端的 ± 保持呼吸感。
     */
    const val NUMBER_TEXT_SIZE = 36f

    /** 度数符号字号：跟着数字一起放大（旧值 13 → 17），保持上标比例。 */
    const val DEGREE_TEXT_SIZE = 17f

    /**
     * 度数符号相对数字基线的抬升，按数字字号的倍数表示。
     *
     * 0.40 × 36 ≈ 14.4px，度数符号的视觉中心正好落在数字字顶附近，
     * 既不会顶出数字的字体盒，也不会掉到数字腰上。
     */
    const val DEGREE_RISE_RATIO = 0.40f

    /** 胶囊左右两端各留给 − / + 的命中区宽度（与 DockBarView.HIT_MIN 同口径）。 */
    const val HIT_INSET = 56f

    /** 文字组与命中区之间至少保留的呼吸位。 */
    const val GROUP_BREATHING = 8f

    /** 一组温度文字的最终落点（单位均为设计 px）。 */
    data class Placement(
        /** 数字的左起点；度数符号从 `left + numberWidth` 接着画。 */
        val left: Float,
        /** 数字基线。 */
        val numberBaseline: Float,
        /** 度数符号基线。 */
        val degreeBaseline: Float,
        /** 数字 + 度数符号的总宽度。 */
        val groupWidth: Float,
    )

    /**
     * 胶囊内文字组允许占用的最大宽度。
     *
     * = 胶囊宽 − 两端 ± 命中区 − 8px 呼吸位。
     * 205 宽的主驾胶囊 → 85；207 宽的副驾胶囊 → 87。
     */
    fun maxTextWidth(pillWidth: Float): Float =
        (pillWidth - 2f * HIT_INSET - GROUP_BREATHING).coerceAtLeast(1f)

    /**
     * 文字组放不下时的等比缩放系数；放得下返回 1。
     *
     * 传入的 [naturalWidth] 必须是在原始字号下量出来的总宽。
     */
    fun scaleFor(naturalWidth: Float, maxWidth: Float): Float {
        if (naturalWidth <= 0f || maxWidth <= 0f) return 1f
        return if (naturalWidth > maxWidth) maxWidth / naturalWidth else 1f
    }

    /**
     * 计算温度文字组在胶囊里的落点。
     *
     * @param centerX 胶囊水平中心
     * @param centerY 胶囊垂直中心（= Dock 的 cy）
     * @param numberWidth 数字在**最终字号**下的测量宽度
     * @param degreeWidth 度数符号在**最终字号**下的测量宽度
     * @param ascent 数字字体在最终字号下的 ascent（负数）
     * @param descent 数字字体在最终字号下的 descent（正数）
     * @param numberTextSize 数字的最终字号（用于按比例抬升度数符号）
     */
    fun place(
        centerX: Float,
        centerY: Float,
        numberWidth: Float,
        degreeWidth: Float,
        ascent: Float,
        descent: Float,
        numberTextSize: Float,
    ): Placement {
        val groupWidth = numberWidth + degreeWidth
        // 字体盒居中：盒顶 = baseline + ascent，盒底 = baseline + descent。
        // 两者到 centerY 的距离相等 ⇒ baseline = centerY − (ascent + descent) / 2。
        val baseline = centerY - (ascent + descent) / 2f
        return Placement(
            left = centerX - groupWidth / 2f,
            numberBaseline = baseline,
            degreeBaseline = baseline - numberTextSize * DEGREE_RISE_RATIO,
            groupWidth = groupWidth,
        )
    }
}
