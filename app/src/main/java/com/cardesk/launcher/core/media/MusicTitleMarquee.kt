package com.cardesk.launcher.core.media

/**
 * 歌曲名**跑马灯**（超宽时连续循环滚动）。
 *
 * ## 为什么需要它
 *
 * 首页音乐卡的歌名原来按实际文字宽度排版，长歌名会把收藏心形挤到播放键旁边；
 * 导航页 / Dock 则是直接 `ellipsize` 截断，后半句读不到。
 * 现在的规则是：**歌名区域宽度固定**，收藏 / 播放按钮位置不变，
 * 只有歌名本身在固定区域内滚动。
 *
 * ## 和 [LyricMarquee] 的区别
 *
 * 歌词跑马灯是「左端停 → 向左滚 → 右端停 → 滚回来」的**往返式**，
 * 一句歌词来回读两遍。歌名用**连续循环式**：先把开头停留 [START_PAUSE_MS]，
 * 然后整句向左平移；末尾离开后隔 [gapPx] 的空白，下一份从右边无缝接上。
 * 这样长歌名可以一直循环读，不会来回抖动。
 *
 * ## 几何
 *
 * ```
 * 视口宽 = viewportWidth
 * 文字宽 = textWidth
 * 行程   = textWidth + gapPx
 * offset ∈ [-行程, 0]
 * ```
 *
 * `offset = 0` 时文字左边缘贴着视口左边；`offset = -行程` 时下一份的
 * 左边缘正好回到视口左边，所以循环点没有跳变。
 *
 * 纯 Kotlin（不依赖 Android），可在 JVM 单测里覆盖。
 */
object MusicTitleMarquee {

    /** 滚动速度（px / 秒）。 */
    const val SPEED_PX_PER_SEC = 36f

    /** 起始驻留时长（毫秒）—— 先让人看清歌名开头，再开始滚。 */
    const val START_PAUSE_MS = 900L

    /** 判定溢出至少要超出的像素数（避免亚像素抖动导致来回切换）。 */
    const val OVERFLOW_EPS = 1f

    /**
     * 是否需要滚动。
     *
     * @param textWidth 文字实际宽度（px）
     * @param viewportWidth 固定歌名区域宽度（px）
     */
    fun needsScroll(textWidth: Float, viewportWidth: Float): Boolean =
        viewportWidth > 0f && textWidth > viewportWidth + OVERFLOW_EPS

    /**
     * 一个完整循环周期的时长（毫秒）＝ 起始驻留 + 走完「文字 + 间距」。
     *
     * 不需要滚动时返回 0。
     */
    fun cycleMs(
        textWidth: Float,
        viewportWidth: Float,
        gapPx: Float,
        speedPxPerSec: Float = SPEED_PX_PER_SEC,
    ): Long {
        if (!needsScroll(textWidth, viewportWidth) || speedPxPerSec <= 0f) return 0L
        val travelPx = textWidth + gapPx.coerceAtLeast(0f)
        val travelMs = travelPx / speedPxPerSec * 1000.0
        return START_PAUSE_MS + travelMs.toLong()
    }

    /**
     * 给定「从文字换上算起过了多久」算出水平偏移（<= 0）。
     *
     * 前 [START_PAUSE_MS] 停在左端；之后匀速向左，走完
     * `textWidth + gapPx` 立即回到 0 继续下一轮。
     *
     * @param elapsedMs 从文字被换上算起的毫秒数
     * @return 偏移量：0 = 左端；-行程 = 下一份刚好接上
     */
    fun offset(
        textWidth: Float,
        viewportWidth: Float,
        gapPx: Float,
        elapsedMs: Long,
        speedPxPerSec: Float = SPEED_PX_PER_SEC,
    ): Float {
        if (!needsScroll(textWidth, viewportWidth) || speedPxPerSec <= 0f) return 0f
        if (elapsedMs <= START_PAUSE_MS) return 0f
        val travelPx = textWidth + gapPx.coerceAtLeast(0f)
        if (travelPx <= 0f) return 0f
        val travelMs = travelPx / speedPxPerSec * 1000.0
        if (travelMs <= 0.0) return 0f
        val t = (elapsedMs - START_PAUSE_MS).toDouble() % travelMs
        return -(t / 1000.0 * speedPxPerSec).toFloat()
    }
}

/**
 * 歌名跑马灯的**显示状态**（每个歌名绘制面各持一份）。
 *
 * 滚动起点 = **这首歌被换上的那一刻**（不是第一次绘制那一刻），
 * 切歌后从左侧重新开始；页面重新可见时由调用方 [reset]。
 */
class MusicTitleMarqueeState {

    /** 锚点时间戳（毫秒）：当前这首歌被换上的时刻。 */
    private var anchorMs: Long = 0L

    /** 当前文本（变了就重置）。 */
    private var lastText: String = ""

    /**
     * 文本变化 → 重置滚动进度。
     *
     * 同一个字符串重复调用不会重置，避免媒体状态每秒 tick 一次就把歌名拉回开头。
     *
     * @param text 新文本
     * @param nowMs 变化发生的时刻（毫秒）
     */
    fun setText(text: String, nowMs: Long) {
        if (text == lastText) return
        lastText = text
        anchorMs = nowMs
    }

    /**
     * 重置（回到左端起点）。
     *
     * 用于页面从不可见恢复可见：不接着屏外的时间继续跑，而是重新让人读开头。
     *
     * @param nowMs 重新起滚的时刻（毫秒）
     */
    fun reset(nowMs: Long) {
        anchorMs = nowMs
    }

    /**
     * 当前水平偏移（<= 0）。
     *
     * 不需要滚动时返回 0。
     */
    fun offset(
        nowMs: Long,
        textWidth: Float,
        viewportWidth: Float,
        gapPx: Float,
        speedPxPerSec: Float = MusicTitleMarquee.SPEED_PX_PER_SEC,
    ): Float {
        if (!MusicTitleMarquee.needsScroll(textWidth, viewportWidth)) return 0f
        val elapsed = nowMs - anchorMs
        if (elapsed < 0L) return 0f
        return MusicTitleMarquee.offset(textWidth, viewportWidth, gapPx, elapsed, speedPxPerSec)
    }
}
