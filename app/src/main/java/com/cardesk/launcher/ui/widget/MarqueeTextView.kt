package com.cardesk.launcher.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.widget.TextView
import com.cardesk.launcher.core.media.MusicTitleMarquee
import com.cardesk.launcher.core.media.MusicTitleMarqueeState

/**
 * 单行、**固定宽度**的歌曲名 TextView：文字超宽时在自身宽度内循环滚动。
 *
 * 导航页的专辑卡用它替换原来的「`maxLines=1` + `ellipsize=END`」——
 * 歌名不再被省略号截断，卡片右列的收藏 / 播放模式按钮也不会被文字推着走
 * （它们的坐标本来就是固定值）。
 *
 * ## 绘制方式
 *
 * - 文字不超宽：完全交给 [TextView.onDraw]，保持系统排版 / 字体特性；
 * - 文字超宽：用 [TitleMarqueePainter] 在 `padding` 以内自绘，
 *   每帧调用 `postInvalidateOnAnimation()`，直到不可见或文字变短。
 *
 * 可见性判断用 `isShown && isAttachedToWindow`（`isShown` 会沿父链检查，
 * 页面被 `View.GONE` 或脱离窗口时立即停帧）；从不可见恢复时回到歌名开头。
 */
class MarqueeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs) {

    private val marquee = MusicTitleMarqueeState()
    private var lastVisible = false
    private var lastOffset = 0f
    private var scrolling = false

    /** 单测可替换的单调时钟（默认 [SystemClock.uptimeMillis]）。 */
    var marqueeClockForTest: (() -> Long)? = null

    /** 当前帧的水平偏移（<= 0）。 */
    fun marqueeOffsetForTest(): Float = lastOffset

    /** 当前文字是否超宽、正在滚动。 */
    fun isMarqueeScrollingForTest(): Boolean = scrolling

    init {
        maxLines = 1
        ellipsize = null
        includeFontPadding = false
        // 不让 TextView 自己横向滚动 —— 超宽部分由本类接管。
        setHorizontallyScrolling(false)
    }

    private fun now(): Long = marqueeClockForTest?.invoke() ?: SystemClock.uptimeMillis()

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // GONE 期间不会走 onDraw；这里清掉“上一帧可见”的标记，
        // 重新出现时 onDraw 会把歌名重置到开头。
        if (visibility != View.VISIBLE) lastVisible = false
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != View.VISIBLE) lastVisible = false
    }

    override fun onDraw(canvas: Canvas) {
        val content = text?.toString().orEmpty()
        if (content.isEmpty()) {
            scrolling = false
            lastOffset = 0f
            super.onDraw(canvas)
            return
        }

        val paint = paint
        val viewport = (width - compoundPaddingLeft - compoundPaddingRight).toFloat()
        val textWidth = paint.measureText(content)
        val needsScroll = MusicTitleMarquee.needsScroll(textWidth, viewport)
        scrolling = needsScroll

        // 短文字：系统排版（含字体回退 / 连字等）最稳，直接交给 TextView。
        if (!needsScroll) {
            lastOffset = 0f
            super.onDraw(canvas)
            return
        }

        val t = now()
        marquee.setText(content, t)
        val visible = isShown && isAttachedToWindow
        if (visible && !lastVisible) {
            // 重新可见：从歌名开头播。
            marquee.reset(t)
        }
        lastVisible = visible

        val offset = if (visible) {
            marquee.offset(
                nowMs = t,
                textWidth = textWidth,
                viewportWidth = viewport,
                gapPx = 48f,
                speedPxPerSec = MusicTitleMarquee.SPEED_PX_PER_SEC,
            )
        } else {
            0f
        }
        lastOffset = offset
        if (visible) postInvalidateOnAnimation()

        val oldAlign = paint.textAlign
        paint.textAlign = Paint.Align.LEFT
        val baseline = compoundPaddingTop - paint.fontMetrics.top
        TitleMarqueePainter.draw(
            canvas = canvas,
            text = content,
            paint = paint,
            left = compoundPaddingLeft.toFloat(),
            baseline = baseline,
            viewportWidth = viewport,
            offset = offset,
            gapPx = 48f,
            clipTop = compoundPaddingTop.toFloat(),
            clipBottom = (height - compoundPaddingBottom).toFloat(),
        )
        paint.textAlign = oldAlign
    }
}
