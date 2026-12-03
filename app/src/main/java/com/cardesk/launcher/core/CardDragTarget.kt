package com.cardesk.launcher.core

/**
 * 底部卡片拖拽的落位判定（纯逻辑，不依赖 Android，可直接跑 JVM 单测）。
 *
 * 车况卡和普通的底排卡片共用这一套：
 * - 入行只看**手指**是否进入卡行上沿的热区（普通卡/车况卡同一阈值）；
 * - 出行看手指相对**入行时**抬起了多少，留出滞回带，手抖不会来回弹；
 * - 松手时如果自由位置会压到卡行，返回 null，由调用方回退到行内；
 * - 插入下标按各槽中心计算，行内排序和车况卡的槽位共用。
 */
object CardDragTarget {

    /** 手指进入卡行上沿以上多少像素内就并入底部行。 */
    const val ENTER_ABOVE_ROW = 88f

    /** 已经在行内的卡，手指要抬起多少像素才允许拖出（滞回带，防手抖弹回）。 */
    const val EXIT_LIFT = 158f

    /** 出行还要额外高出入行热区的距离，保证「出行点」和「入行点」之间留有死区。 */
    const val EXIT_MARGIN = 24f

    /** 自由摆放卡片的顶部安全区（状态栏下方）。 */
    const val FREE_TOP_MIN = 84f

    /** 自由卡与底部行之间保留的间距。 */
    const val ROW_GAP = 8f

    /** 自由摆放的卡是否已经拖到卡行热区。 */
    fun wantsRow(pointerY: Float, rowTop: Float): Boolean =
        pointerY >= rowTop - ENTER_ABOVE_ROW

    /**
     * 行内的卡是否已经抬得足够高、可以转成自由摆放。
     *
     * 两个条件同时成立才出行：相对入行点抬够 [EXIT_LIFT]，
     * 且高出入行热区 [EXIT_MARGIN] 以上 —— 否则在热区边缘会“出行又立刻入行”。
     */
    fun leavesRow(pointerY: Float, rowAnchorY: Float, rowTop: Float): Boolean =
        pointerY <= rowTop - ENTER_ABOVE_ROW - EXIT_MARGIN &&
            pointerY <= rowAnchorY - EXIT_LIFT

    /** 自由摆放允许的最大 top：再往下就会压到卡行。 */
    fun maxFreeTop(rowTop: Float, cardHeight: Float): Float =
        rowTop - ROW_GAP - cardHeight

    /**
     * 松手时的自由 top。
     *
     * 返回 null 表示这个位置会压到底部行（卡片太高 / 拖得不够高），
     * 调用方应回退到行内，而不是把卡硬塞到 [FREE_TOP_MIN] 造成“弹回上方”。
     */
    fun freeTopOrNull(desiredTop: Float, rowTop: Float, cardHeight: Float): Float? {
        val max = maxFreeTop(rowTop, cardHeight)
        if (desiredTop > max) return null
        return desiredTop.coerceIn(FREE_TOP_MIN, max.coerceAtLeast(FREE_TOP_MIN))
    }

    /** 插入下标 0..bounds.size：落在哪个槽中心之前就插到哪。 */
    fun insertionIndex(x: Float, bounds: List<Pair<Float, Float>>): Int {
        for (i in bounds.indices) {
            val (l, r) = bounds[i]
            if (x < (l + r) / 2f) return i
        }
        return bounds.size
    }

    /** 自由摆放的水平范围。 */
    fun clampX(x: Float, width: Float, left: Float, right: Float): Float =
        x.coerceIn(left, (right - width).coerceAtLeast(left))
}
