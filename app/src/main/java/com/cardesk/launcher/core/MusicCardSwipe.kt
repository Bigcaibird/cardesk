package com.cardesk.launcher.core

import kotlin.math.abs

/**
 * 音乐卡「单指左右滑动切歌」的纯逻辑判定。
 *
 * 第三百二十六轮：用户要求首页音乐卡片和 Dock 音乐控件都能**单指左右滑**切上下曲。
 *
 * 口径（与 Dock 媒体卡既有的滑动口径保持一致）：
 * - **左滑（dx < 0）= 下一首，右滑（dx > 0）= 上一首**；
 * - 触发阈值 [TRIGGER_PX] 比翻页（[PageGesture.SINGLE_FINGER_PX] = 160）小得多 ——
 *   卡片本身就是个小目标，手指挪一点就该有反应；桌面单指翻页已经在第 206 轮关掉了，
 *   卡片上的单指横滑不会跟翻页抢手势；
 * - 必须明显偏横（[AXIS_RATIO]）才认：卡片上还有播放键、收藏、来源行的点击，
 *   以及「长按卡片拖动」的纵向/斜向移动，这条路不能误触发；
 * - 跟手位移取 |dx| 的一部分并夹到 [MAX_OFFSET_PX] —— 有阻尼感，
 *   内容不会被手指拖出卡片。
 *
 * 纯 Kotlin（不依赖 Android），可在 JVM 单测里覆盖「阈值 / 方向 / 阻尼 / 提示文案」。
 */
object MusicCardSwipe {

    /**
     * 触发阈值（设计坐标 px）。
     *
     * 24 是「手指明显动了一下」的量级：比系统 `touchSlop`（约 8~16）大一档，
     * 轻点时的抖动不会误判；又远小于翻页阈值，滑起来不用划很远。
     */
    const val TRIGGER_PX = 24f

    /**
     * 横向位移必须大于纵向位移的倍数。
     *
     * 卡片上还有纵向的拖拽路径（长按卡片拖动），1.5 倍能保证「斜着划」不算切歌。
     */
    const val AXIS_RATIO = 1.5f

    /** 跟手位移的上限（设计坐标 px）：再滑也最多挪这么远。 */
    const val MAX_OFFSET_PX = 40f

    /** 跟手位移相对水平位移的比例（0.4 = 有阻尼感）。 */
    const val OFFSET_RATIO = 0.4f

    /**
     * 滑动步进。
     *
     * @param dx 水平位移（设计坐标 px）：**左滑为负、右滑为正**
     * @param dy 纵向位移（设计坐标 px）
     * @param threshold 触发阈值（设计坐标 px）
     * @param axisRatio 横向必须大于纵向的倍数
     * @return `1` = 下一首，`-1` = 上一首，`0` = 不触发（位移不够 / 不够横）
     */
    fun step(
        dx: Float,
        dy: Float,
        threshold: Float = TRIGGER_PX,
        axisRatio: Float = AXIS_RATIO,
    ): Int {
        if (abs(dx) < threshold) return 0
        if (abs(dx) <= abs(dy) * axisRatio) return 0
        return if (dx < 0f) 1 else -1
    }

    /** 是否已经构成一次横滑（松手时是否该切歌）。 */
    fun isSwiping(
        dx: Float,
        dy: Float,
        threshold: Float = TRIGGER_PX,
        axisRatio: Float = AXIS_RATIO,
    ): Boolean = step(dx, dy, threshold, axisRatio) != 0

    /**
     * 跟手位移（内容横向挪多少）。
     *
     * @param dx 水平位移（设计坐标 px）
     * @param maxOffset 位移上限（设计坐标 px）
     */
    fun offset(dx: Float, maxOffset: Float = MAX_OFFSET_PX): Float {
        val raw = dx * OFFSET_RATIO
        return raw.coerceIn(-maxOffset, maxOffset)
    }

    /** 滑动方向提示文案：左滑 → 下一首，右滑 → 上一首。 */
    fun hintText(dx: Float): String = if (dx < 0f) "下一首" else "上一首"

    /** 滑动方向提示对应的键名（落盘 / 单测用）：`next` / `prev` / 空。 */
    fun directionName(step: Int): String = when (step) {
        1 -> "next"
        -1 -> "prev"
        else -> ""
    }
}
