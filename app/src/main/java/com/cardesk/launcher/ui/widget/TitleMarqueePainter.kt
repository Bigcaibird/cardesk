package com.cardesk.launcher.ui.widget

import android.graphics.Canvas
import android.graphics.Paint

/**
 * 歌名跑马灯的**绘制**（Canvas 自绘面共用）。
 *
 * 只负责在固定视口里把同一段文字按偏移重复画出来：
 *
 * ```
 * 视口: [left, left + viewportWidth)
 * 第 1 份: left + offset
 * 第 2 份: left + offset + (textWidth + gapPx)
 * ```
 *
 * 文字可能比视口长很多，所以先 `clipRect` 再画 —— 硬裁剪保证文字永远不会
 * 越过固定歌名区域压到收藏 / 播放按钮上。`offset` 由
 * [com.cardesk.launcher.core.media.MusicTitleMarquee] 计算，调用方只在
 * 需要滚动时才用本方法；短歌名直接 `drawText` 即可。
 */
object TitleMarqueePainter {

    /**
     * 在固定视口里画一段循环滚动的文字。
     *
     * @param canvas 画布（调用方可能已经做过 translate，本方法按当前坐标画）
     * @param text 歌名
     * @param paint 画笔（只读：字号 / 颜色 / typeface 由调用方设好）
     * @param left 视口左边缘
     * @param baseline 文字基线
     * @param viewportWidth 视口宽度（固定歌名区域）
     * @param offset 第一份文字的偏移（<= 0）
     * @param gapPx 第一份末尾与第二份开头之间的空白
     * @param clipTop 裁剪上边界
     * @param clipBottom 裁剪下边界
     */
    fun draw(
        canvas: Canvas,
        text: String,
        paint: Paint,
        left: Float,
        baseline: Float,
        viewportWidth: Float,
        offset: Float,
        gapPx: Float,
        clipTop: Float,
        clipBottom: Float,
    ) {
        if (text.isEmpty() || viewportWidth <= 0f) return
        val textWidth = paint.measureText(text)
        if (textWidth <= 0f) return
        val step = textWidth + gapPx.coerceAtLeast(0f)
        if (step <= 0f) return

        val save = canvas.save()
        canvas.clipRect(left, clipTop, left + viewportWidth, clipBottom)
        var x = left + offset
        val right = left + viewportWidth
        // offset ∈ [-step, 0]，正常情况下最多画两份；循环写到视口右侧为止，
        // 兼容调用方给的极端偏移（例如动画首帧 / 卡片宽度变化）。
        var guard = 0
        while (x < right && guard < 4) {
            canvas.drawText(text, x, baseline, paint)
            x += step
            guard++
        }
        canvas.restoreToCount(save)
    }
}
