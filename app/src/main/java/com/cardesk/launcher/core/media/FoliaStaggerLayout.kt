package com.cardesk.launcher.core.media

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * **云阶**歌词的切分与错落（移植自 folia 的 `partita/partitaLayout.ts`）。
 *
 * 不是词云，是把一句歌词切成**故意不等长**的几段（chunk），竖着堆起来，
 * 每一段左右交错（stagger）、缩放与倾角各不相同 —— 像一级一级错开的台阶。
 *
 * 切分 / 错落 / 抖动全是纯计算；随机数走 [FoliaLyricCurves.seeded]（同一句每次算出来一样，不会闪）。
 *
 * 时间单位：**毫秒**；长度单位：像素（调用方自己按字号换算）。
 */
object FoliaStaggerLayout {

    /** 行高基准（folia 的 baseRowHeight）。 */
    const val BASE_ROW_HEIGHT = 100f

    /** 歌词区能用多高（相对窗口高度）。 */
    const val HEIGHT_FRACTION = 0.65f

    /** 左右错落的范围（像素）。 */
    const val STAGGER_MIN = 20f
    const val STAGGER_MAX = 100f

    /** 每行额外的上下抖动（像素，folia 的 rowBias × 2.5）。 */
    const val ROW_BIAS_PX = 2.5f

    /** 段与段之间的额外间距（em）。 */
    const val CHUNK_MARGIN_EM = 0.6f

    /** 词间距（em）。 */
    const val WORD_GAP_EM = 0.8f

    /** 整段的倾角上限（度）。 */
    const val MAX_ROTATE_DEG = 3f

    /** 段内逐字的位移 / 倾角抖动（像素 / 度）。 */
    const val WORD_SPREAD_PX = 6f
    const val WORD_ROTATE_DEG = 3f

    /** 唱完的字再多歪一点（度）。 */
    const val PASSED_ROTATE_DEG = 6f

    /** 每段的缩放范围。 */
    const val MIN_SCALE = 0.8f
    const val MAX_SCALE = 1.7f

    /** 最多排几段。 */
    const val MAX_ROWS = 3

    /** 一段字。 */
    class Chunk(
        val glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        val row: Int,
        /** 相对居中位置的左右错落（像素，奇数行与偶数行反向）。 */
        val staggerX: Float,
        val scale: Float,
        val rotateDeg: Float,
        val biasY: Float,
        /** 这一段自己的随机种子（逐字抖动用）。 */
        val seed: String,
    )

    /** 能排几段：按可用高度算，再受字数限制。 */
    fun rowCount(glyphCount: Int, availableHeight: Float, rowHeight: Float): Int {
        if (glyphCount <= 1) return 1
        val byHeight = floor(availableHeight / max(1f, rowHeight)).toInt()
        val byGlyphs = ceil(glyphCount / 2f).toInt()
        return byHeight.coerceIn(1, max(1, min(MAX_ROWS, byGlyphs)))
    }

    /**
     * 把一句歌词切成 [rows] 段，每段长度故意不均。
     *
     * 长度 = `round(avg + (rand - 0.5) * avg)`，夹在 `1..ceil(avg * 1.5)`；
     * 剩下的字全给最后一段。
     */
    fun split(
        timeline: List<FoliaLyricTiming.GraphemeTiming>,
        rows: Int,
        seed: String,
    ): List<Chunk> {
        if (timeline.isEmpty()) return emptyList()
        val safeRows = rows.coerceIn(1, max(1, timeline.size))
        val avg = timeline.size.toFloat() / safeRows
        val maxLen = max(1, ceil(avg * 1.5f).toInt())
        // 一段只剩一个字就成了一根孤零零的竖条，读不出来；句子够长时至少两个字一段。
        val minLen = if (timeline.size >= 6) 2 else 1
        val out = ArrayList<Chunk>(safeRows)
        var cursor = 0
        for (row in 0 until safeRows) {
            val remaining = timeline.size - cursor
            if (remaining <= 0) break
            val last = row == safeRows - 1
            val rand = FoliaLyricCurves.seeded("partita|$seed|len|$row")
            val wanted = if (last) {
                remaining
            } else {
                (avg + (rand - 0.5f) * avg).roundToInt()
                    .coerceIn(minLen, maxLen)
                    .coerceAtMost(max(1, remaining - (safeRows - row - 1) * minLen))
            }
            val glyphs = timeline.subList(cursor, cursor + wanted)
            cursor += wanted
            val staggerRand = FoliaLyricCurves.seeded("partita|$seed|stagger|$row")
            val stagger = STAGGER_MIN + staggerRand * (STAGGER_MAX - STAGGER_MIN)
            val scaleRand = FoliaLyricCurves.seeded("partita|$seed|scale|$row")
            val rotateRand = FoliaLyricCurves.seeded("partita|$seed|rotate|$row")
            val biasRand = FoliaLyricCurves.seeded("partita|$seed|bias|$row")
            out.add(
                Chunk(
                    glyphs = glyphs,
                    row = row,
                    staggerX = if (row % 2 == 0) -stagger else stagger,
                    scale = (MIN_SCALE + scaleRand * (MAX_SCALE - MIN_SCALE)),
                    rotateDeg = (rotateRand * 2f - 1f) * MAX_ROTATE_DEG,
                    biasY = (biasRand * 2f - 1f) * ROW_BIAS_PX,
                    seed = "partita|$seed|chunk|$row",
                ),
            )
        }
        return out
    }

    /** 段内第 [index] 个字的抖动（dx, dy, 旋转角），同一句每次算出来一样。 */
    fun glyphJitter(chunk: Chunk, index: Int, passed: Boolean): Triple<Float, Float, Float> {
        val dx = (FoliaLyricCurves.seeded("${chunk.seed}|dx|$index") * 2f - 1f) * WORD_SPREAD_PX
        val dy = (FoliaLyricCurves.seeded("${chunk.seed}|dy|$index") * 2f - 1f) * WORD_SPREAD_PX
        val base = (FoliaLyricCurves.seeded("${chunk.seed}|rot|$index") * 2f - 1f) * WORD_ROTATE_DEG
        val extra = if (passed) {
            (FoliaLyricCurves.seeded("${chunk.seed}|passed|$index") * 2f - 1f) * PASSED_ROTATE_DEG
        } else {
            0f
        }
        return Triple(dx, dy, base + extra)
    }

    /** 整块要不要再缩一点才放得下（返回 0.5..1 的系数）。 */
    fun fitScale(neededWidth: Float, availableWidth: Float): Float {
        if (neededWidth <= 0f || neededWidth <= availableWidth) return 1f
        return (availableWidth / neededWidth).coerceIn(0.5f, 1f)
    }

    /** 这一段的「唱完」程度（0..1）：最后一个字唱完就是 1。 */
    fun chunkProgress(chunk: Chunk, timeMs: Float): Float {
        val first = chunk.glyphs.firstOrNull() ?: return 0f
        val last = chunk.glyphs.last()
        val span = max(1f, last.endMs - first.startMs)
        return ((timeMs - first.startMs) / span).coerceIn(0f, 1f)
    }

    /** 两段之间要不要再让开一点（相邻两段的错落方向相反时更挤）。 */
    fun staggerOverlap(a: Chunk, b: Chunk): Float = abs(a.staggerX - b.staggerX)
}
