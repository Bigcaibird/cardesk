package com.cardesk.launcher.core.media

/**
 * 首页中央大字歌词块的**排版规则**（纯 Kotlin，可在 JVM 单测里覆盖）。
 *
 * 桌面正中那块大字歌词（`ScenePage`）和设置页里的**预览条**
 * 走的是同一份规则 —— 如果两边各写一套，预览跟实际画出来的东西对不上，
 * 用户就白调滑杆了。
 *
 * ## 行数不再写死
 *
 * 第117轮起有两种布局（[LyricLayout.THREE] 三行 / [LyricLayout.KTV] 两行），
 * 行数、当前行在哪都由布局清单给，这里只管**按给定的行数算基线**。
 *
 * ## 行序约定
 *
 * 行序 = **最上 → 最下**。当前行**不固定在中间**：
 * 三行布局的当前行在中间（下标 1），
 * KTV 两行布局的当前行在**最上面**（下标 0）——
 * 唱过的那句往上走掉，屏幕上留「正在唱的大字 + 马上要唱的小字」。
 */
object LyricBlockLayout {

    /**
     * 算各行的基线（**相对当前行**，当前行 = 0）。
     *
     * 相邻两行的基线间距 = 下行的 ascent + 行距 + 上行的 descent。
     *
     * **为什么基线要算**：ascent / descent 是「基线往上 / 往下」的字形留白，
     * 随字号和字体变。写死基线一改字号就会「两行粘在一起」或「中间裂开一大段」。
     *
     * @param asc 每行的 ascent（**正值**）
     * @param desc 每行的 descent（**正值**）
     * @param gap 行距（像素）
     * @param rows 行数
     * @param current 当前行在行序里的下标
     * @return 长度 [rows] 的数组，下标 = 行序（0 = 最上一行）
     */
    fun baselines(
        asc: FloatArray,
        desc: FloatArray,
        gap: Float,
        rows: Int,
        current: Int,
    ): FloatArray {
        require(asc.size >= rows && desc.size >= rows) { "每行都要有 ascent / descent" }
        require(rows >= 1) { "至少要一行" }
        require(current in 0 until rows) { "当前行下标越界：current=$current rows=$rows" }
        val base = FloatArray(rows)
        base[current] = 0f
        // 往上：每一行都离当前行更近一点
        for (i in current - 1 downTo 0) {
            base[i] = base[i + 1] - (asc[i + 1] + gap + desc[i])
        }
        // 往下：同理
        for (i in current + 1 until rows) {
            base[i] = base[i - 1] + (desc[i - 1] + gap + asc[i])
        }
        return base
    }

    /**
     * **锚定布局**的基线：每行一个固定位置，不用算。
     *
     * 第119轮：KTV 式两行是「错落阶梯」——
     * 当前句贴左边距、下一句往右下错开，位置是**定死**的，
     * 不能像居中块那样「先算相对基线、再整体平移」。
     *
     * @param anchors 每行的锚点（按行序）
     * @return 长度与 [anchors] 相同、每项就是那行锚点里的基线 y
     */
    fun anchoredBaselines(anchors: Array<LyricAnchor>): FloatArray =
        FloatArray(anchors.size) { anchors[it].baselineY }

    /**
     * 位置调整：**锚定布局**的锚点整体平移（设计 px）。
     *
     * 第138轮：用户在设置里能调歌词的**水平 / 垂直位置**。
     * KTV 式两行的位置是**定死**的（见 [LyricAnchor]），
     * 所以这里把两个锚点一起平移 —— 两行保持原来的错落关系，整块挪到别处。
     *
     * @param dx 水平偏移（往右为正）
     * @param dy 垂直偏移（往下为正）
     */
    fun shiftAnchors(
        anchors: Array<LyricAnchor>,
        dx: Float,
        dy: Float,
    ): Array<LyricAnchor> = Array(anchors.size) { i ->
        val a = anchors[i]
        LyricAnchor(leftX = a.leftX + dx, baselineY = a.baselineY + dy)
    }

    /**
     * 位置调整：**居中块**的目标中心（设计 px）。
     *
     * 三行布局的整块是**居中**的（[centerShift]），所以位置调整就是
     * 把「块中心」从 [centerY] 挪到 [centerY] + [dy] ——
     * 整块跟着挪，字号、行距、块内相对位置全都不变。
     *
     * @param dy 垂直偏移（往下为正）
     */
    fun shiftedCenter(centerY: Float, dy: Float): Float = centerY + dy

    /**
     * 一行歌词能占多宽（设计 px）。
     *
     * - **居中布局**（三行）：固定 [maxWidth] ——
     *   歌词居中在 x=960，再宽就伸到右边的车况卡底下。
     * - **锚定布局**（KTV 两行）：这一行从自己的左边缘起排，
     *   右边的**安全线**是车况卡的左沿（[safeRight]），
     *   再留 [margin] 的呼吸位 —— 否则长句会钻到车况卡底下。
     *
     * ## 为什么放在这里
     *
     * 桌面（`ScenePage`）和设置页的**预览条**都得用这条规则，
     * 否则预览里「一句能显示多少字」跟桌面上的对不上。
     * 所以它是**共用**的排版规则，不是某个 View 的私有逻辑。
     *
     * @param leftX 这一行的左边缘 x；`null` = 居中布局
     * @param maxWidth 居中布局下的最大宽度
     * @param safeRight 锚定布局下的右边界安全线
     * @param margin 离安全线的余量
     */
    fun rowMaxWidth(
        leftX: Float?,
        maxWidth: Float,
        safeRight: Float,
        margin: Float = 24f,
    ): Float {
        if (leftX == null) return maxWidth
        return minOf(maxWidth, safeRight - leftX - margin)
    }

    /**
     * 整块的平移量：让块的中心落在 [target]。
     *
     * 块的范围：从**最上一行**的字顶（`base[0] - ascent[0]`）
     * 到**最下一行**的字底（`base[rows-1] + descent[rows-1]`）。
     *
     * **为什么要锚块中心而不是当前行**：字号可调之后整块高度会变；
     * 锚在当前行基线上，放大时整块往上顶、缩小时往下坠，位置跟着字号漂。
     * 锚在块中心上，字号怎么调，块都在同一个中心。
     *
     * @param asc 每行的 ascent（正值）
     * @param desc 每行的 descent（正值）
     * @param base [baselines] 算出来的基线（相对当前行）
     * @param target 目标中心 y
     * @param rows 行数
     * @return 所有行都要加上的平移量
     */
    fun centerShift(
        asc: FloatArray,
        desc: FloatArray,
        base: FloatArray,
        target: Float,
        rows: Int,
    ): Float {
        require(base.size >= rows) { "基线数组长度不够" }
        require(rows >= 1) { "至少要一行" }
        val top = base[0] - asc[0]
        val bottom = base[rows - 1] + desc[rows - 1]
        return target - (top + bottom) / 2f
    }
}
