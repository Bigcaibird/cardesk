package com.cardesk.launcher.core.media

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 首页大字歌词的动效算法（移植自 folia-major 的 Monet / Lattice）。
 *
 * 只放**纯计算**，不碰 Android：弹簧积分、三态色调、逐字发光包络、
 * 软边填充前沿、入场缓动。绘制在 `ui/pages/ScenePage.kt`。
 *
 * 数值全部照搬 folia 的 `monetLyricMotion.ts` 与 `latticeLyricTimeline.ts`，
 * 改这些数之前先确认原实现为什么这么取。
 */
object FoliaLyricMotion {

    data class Spring(val stiffness: Float, val damping: Float, val mass: Float)

    /** 行位移弹簧（folia: MONET_SCROLL_SPRING）。 */
    val SCROLL_SPRING = Spring(142f, 28f, 0.82f)

    /** 行缩放弹簧（folia: MONET_SCALE_SPRING）。 */
    val SCALE_SPRING = Spring(150f, 30f, 0.78f)

    class SpringState(var value: Float, var velocity: Float = 0f)

    /**
     * 推进一步弹簧。
     *
     * 固定 120Hz 子步积分 —— 帧来得再晚也不会发散（folia: stepLatticeSpring）。
     *
     * @return true = 已收敛到目标
     */
    fun stepSpring(state: SpringState, target: Float, deltaSec: Float, spring: Spring): Boolean {
        val delta = deltaSec.coerceIn(0f, 0.05f)
        if (delta <= 0f) return abs(state.value - target) < 0.01f && abs(state.velocity) < 0.01f
        val steps = max(1, ceil(delta * 120f).toInt())
        val dt = delta / steps
        var x = state.value
        var v = state.velocity
        repeat(steps) {
            v += ((target - x) * spring.stiffness - v * spring.damping) / spring.mass * dt
            x += v * dt
        }
        val settled = abs(x - target) < 0.01f && abs(v) < 0.01f
        state.value = if (settled) target else x
        state.velocity = if (settled) 0f else v
        return settled
    }

    enum class LineStatus { ACTIVE, WAITING, PASSED }

    data class Tone(val alpha: Float, val scale: Float, val blur: Float, val baseAlpha: Float)

    /**
     * 三态色调（folia: resolveMonetTone）。
     *
     * @param offset 这一行相对当前行的行距（-1 = 上一句，+1 = 下一句）
     */
    fun tone(status: LineStatus, offset: Int): Tone {
        if (status == LineStatus.ACTIVE) return Tone(1f, 1f, 0f, 0.34f)
        val distance = max(abs(offset), 1)
        val waiting = status == LineStatus.WAITING
        return Tone(
            alpha = if (waiting) {
                max(0.36f, 0.72f - (distance - 1) * 0.18f)
            } else {
                max(0.28f, 0.52f - (distance - 1) * 0.12f)
            },
            scale = max(0.68f, 0.72f * 0.9f.pow(distance - 1)),
            blur = if (waiting) {
                if (distance == 1) 0.7f else 1.8f + (distance - 2) * 0.8f
            } else {
                1.1f + (distance - 1) * 0.7f
            },
            baseAlpha = if (waiting) 0.46f else 0.36f,
        )
    }

    /**
     * 逐字发光包络（folia: resolveMonetGlow）。
     *
     * 上升段与衰减段都是 smoothstep —— 起步和收尾都平滑，不会闪一下。
     *
     * @param timeSec 播放位置（秒）
     * @param startSec 这个字的起点
     * @param endSec 这个字的终点
     * @param lineEndSec 整行唱完的时刻
     */
    fun glow(timeSec: Float, startSec: Float, endSec: Float, lineEndSec: Float): Float {
        if (timeSec <= startSec) return 0f
        val rise = max(0.001f, endSec - startSec) * 1.18f
        val peak = startSec + rise
        val tail = max(lineEndSec, endSec + 1.05f)
        if (timeSec <= peak) {
            val p = ((timeSec - startSec) / rise).coerceIn(0f, 1f)
            return p * p * (3f - 2f * p)
        }
        val remaining = 1f - ((timeSec - peak) / max(0.18f, tail - peak)).coerceIn(0f, 1f)
        return remaining * remaining * (3f - 2f * remaining)
    }

    /** 软边宽度（folia: resolveMonetSweepEdgeSoftness）—— 窄到短词之间也能连续交接。 */
    fun sweepEdgeSoftness(fontPx: Float): Float = max(min(fontPx * 0.45f, 16f), 6f)

    /**
     * 填充前沿位置（folia: resolveMonetSweepEnd）。
     *
     * 前沿比已唱宽度再往前推一点，好让软边的尾巴在这个字结束时刚好走完。
     */
    fun sweepEnd(filledPx: Float, fullPx: Float, softnessPx: Float): Float {
        if (fullPx <= 0f) return 0f
        val progress = (filledPx / fullPx).coerceIn(0f, 1f)
        return filledPx + softnessPx * progress
    }

    /**
     * 已唱宽度（folia: resolveMonetFillWidth）。
     *
     * @param offsets 各字起点的 x 偏移，`offsets.last()` = 整行宽度
     * @param timings 各字的 [起, 止]（秒）；null = 没有逐字时间，按字均分
     */
    fun fillWidth(
        timeSec: Float,
        startSec: Float,
        endSec: Float,
        offsets: FloatArray,
        timings: List<FloatArray>?,
    ): Float {
        val width = offsets.lastOrNull() ?: return 0f
        if (timeSec <= startSec) return 0f
        if (timeSec >= endSec) return width
        if (timings != null) {
            val count = min(timings.size, offsets.size - 1)
            if (count > 0) {
                for (i in 0 until count) {
                    val timingStart = max(startSec, timings[i][0])
                    val timingEnd = max(timingStart, timings[i][1])
                    if (timeSec < timingStart) return offsets[i]
                    if (timeSec <= timingEnd) {
                        val progress = (timeSec - timingStart) / max(0.001f, timingEnd - timingStart)
                        return offsets[i] + (offsets[i + 1] - offsets[i]) * progress
                    }
                }
                return offsets[count]
            }
        }
        val index = ((timeSec - startSec) / max(0.001f, endSec - startSec)).coerceIn(0f, 1f) * (offsets.size - 1)
        val whole = index.toInt()
        val next = offsets.getOrElse(whole + 1) { width }
        return offsets.getOrElse(whole) { width } + (next - offsets.getOrElse(whole) { width }) * (index - whole)
    }

    /** 入场缓动（folia: cubicBezier(0.32, 0.72, 0, 1)）。 */
    fun ease(t: Float): Float = cubicBezier(t.coerceIn(0f, 1f), 0.32f, 0.72f, 0f, 1f)

    private fun cubicBezier(t: Float, p1x: Float, p1y: Float, p2x: Float, p2y: Float): Float {
        var lo = 0f
        var hi = 1f
        repeat(24) {
            val s = (lo + hi) / 2f
            if (bezierAxis(s, p1x, p2x) < t) lo = s else hi = s
        }
        return bezierAxis((lo + hi) / 2f, p1y, p2y)
    }

    private fun bezierAxis(s: Float, a: Float, b: Float): Float {
        val inv = 1f - s
        return 3f * inv * inv * s * a + 3f * inv * s * s * b + s * s * s
    }
}
