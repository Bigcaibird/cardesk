package com.cardesk.launcher.core.media

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 屋顶广告塔**词板**的排版与逐字点亮（移植自 folia 的 `machi/engine/boardLayout.ts`）。
 *
 * 把一句歌词按字面宽高排成 **1–3 行**（取字最大的那种，行数多了略扣分），
 * 记下每个字的 `[x0, x1]` 与唱起 / 唱完时间；每帧按时间求每一行亮到哪个 x。
 *
 * 测量函数由调用方给（`Paint.measureText`，按 [Box.referencePx] 量），
 * 所以这一整份是纯计算，可以在 JVM 单测里用假测量覆盖。
 *
 * 时间单位：**毫秒**（跟 [FoliaLyricTiming] 一致；folia 原样是秒）。
 */
object FoliaBoardLayout {

    /** 最多排几行。 */
    const val MAX_ROWS = 3

    /** 单行时字高占字面高的上限（字不会顶满）。 */
    const val SINGLE_ROW_FILL = 0.56f

    /** 行距（相对字号）。 */
    const val LINE_GAP = 1.22f

    /** 行数多了略扣分：同样大的字，少一行更好读。 */
    val ROW_PENALTY = floatArrayOf(1f, 0.94f, 0.84f)

    /** 中日韩字（汉字 / 假名 / 谚文）：一个字一个断行单位。 */
    private val CJK_RANGES = listOf(
        '\u4e00'..'\u9fa5',
        '\u3040'..'\u30ff',
        '\uac00'..'\ud7af',
    )

    /** 不该出现在行首的标点：并到前一个单位上。 */
    private const val STICKY_PUNCTUATION = "，。、！？；：,.!?;:」』）)]】〉》…~～ー"

    /** 一个字：字面区间 + 唱起 / 唱完时间。 */
    class Glyph(
        val text: String,
        val x0: Float,
        val x1: Float,
        val startMs: Float,
        val endMs: Float,
    )

    /** 一行字。 */
    class Row(
        val glyphs: List<Glyph>,
        val fontPx: Float,
        /** 这一行的基线中心 y（像素，字面里从上往下）。 */
        val centerY: Float,
        val top: Float,
        val bottom: Float,
    )

    class Layout(
        val fontPx: Float,
        val rows: List<Row>,
        val width: Float,
        val height: Float,
    )

    /** 字面：宽高 + 左右留白比例 + 测量用的参考字号。 */
    class Box(
        val width: Float,
        val height: Float,
        val paddingX: Float,
        val referencePx: Float,
    )

    /** 断行单位：一串不可拆的字素。 */
    private class Token(val glyphs: MutableList<FoliaLyricTiming.GraphemeTiming>)

    private fun isCjk(text: String): Boolean {
        val ch = text.firstOrNull() ?: return false
        return CJK_RANGES.any { ch in it }
    }

    private fun isSpace(text: String): Boolean = text.isNotEmpty() && text.all { it.isWhitespace() }

    private fun isSticky(text: String): Boolean =
        text.isNotEmpty() && text.all { STICKY_PUNCTUATION.indexOf(it) >= 0 }

    /**
     * 一行歌词 → 断行单位：中日韩字一个字一个单位，
     * 拉丁词连同后面的空格一个单位，行首禁则标点并到前面。
     */
    private fun tokenize(timeline: List<FoliaLyricTiming.GraphemeTiming>): List<Token> {
        val tokens = ArrayList<Token>()
        var current: Token? = null
        for (entry in timeline) {
            val glyph = entry
            if (isSticky(glyph.text) && tokens.isNotEmpty() && current == null) {
                tokens[tokens.size - 1].glyphs.add(glyph)
                continue
            }
            if (isCjk(glyph.text)) {
                current?.let { tokens.add(it) }
                current = null
                tokens.add(Token(arrayListOf(glyph)))
                continue
            }
            if (current == null) current = Token(arrayListOf())
            current.glyphs.add(glyph)
            if (isSpace(glyph.text)) {
                tokens.add(current)
                current = null
            }
        }
        current?.let { tokens.add(it) }
        return tokens.filter { it.glyphs.isNotEmpty() }
    }

    private fun tokenText(token: Token): String = token.glyphs.joinToString("") { it.text }

    /** 去掉行尾空格后的宽度（行尾空格不占排版）。 */
    private fun rowWidth(tokens: List<Token>, measure: (String) -> Float): Float =
        measure(tokens.joinToString("") { tokenText(it) }.trimEnd())

    /** 把单位分成 rows 行，尽量等宽（贪心：每行装到接近总宽 / 行数）。 */
    private fun splitRows(
        tokens: List<Token>,
        rows: Int,
        measure: (String) -> Float,
    ): List<List<Token>> {
        if (rows <= 1 || tokens.size <= 1) return listOf(tokens)
        val total = rowWidth(tokens, measure)
        val target = total / rows
        val result = ArrayList<List<Token>>()
        var current = ArrayList<Token>()
        for ((index, token) in tokens.withIndex()) {
            val remainingRows = rows - result.size
            val remainingTokens = tokens.size - index
            val next = ArrayList(current).apply { add(token) }
            if (current.isNotEmpty() &&
                remainingRows > 1 &&
                rowWidth(next, measure) > target * 1.04f &&
                remainingTokens >= remainingRows - 1
            ) {
                // 放进去超了：看放不放这一个更接近目标。
                val without = rowWidth(current, measure)
                val withIt = rowWidth(next, measure)
                if (abs(withIt - target) < abs(without - target) && remainingTokens > remainingRows - 1) {
                    result.add(next)
                    current = ArrayList()
                } else {
                    result.add(current)
                    current = arrayListOf(token)
                }
                continue
            }
            current = next
        }
        if (current.isNotEmpty()) result.add(current)
        return result
    }

    /**
     * 一句歌词在字面上的排版：1–3 行里挑字最大的（行数多扣分）。
     */
    fun layoutLine(
        timeline: List<FoliaLyricTiming.GraphemeTiming>,
        box: Box,
        measure: (String) -> Float,
    ): Layout {
        val tokens = tokenize(timeline)
        val usableWidth = box.width * (1f - box.paddingX * 2f)
        var bestRows: List<List<Token>>? = null
        var bestFont = 0f
        var bestScore = -1f
        for (rows in 1..MAX_ROWS) {
            if (rows > tokens.size) break
            val split = splitRows(tokens, rows, measure)
            var widest = 1f
            for (row in split) widest = max(widest, rowWidth(row, measure))
            val byWidth = (usableWidth / widest) * box.referencePx
            val byHeight = if (rows == 1) {
                box.height * SINGLE_ROW_FILL
            } else {
                box.height * 0.86f / (split.size * LINE_GAP)
            }
            val fontPx = min(byWidth, byHeight)
            val score = fontPx * ROW_PENALTY[split.size - 1]
            if (score > bestScore) {
                bestScore = score
                bestRows = split
                bestFont = fontPx
            }
        }
        val chosen = bestRows ?: return Layout(box.height * 0.4f, emptyList(), box.width, box.height)
        return placeRows(chosen, bestFont, box, measure)
    }

    /** 按字号把各行居中摆好，量出每个字的 x 区间。 */
    private fun placeRows(
        rows: List<List<Token>>,
        fontPx: Float,
        box: Box,
        measure: (String) -> Float,
    ): Layout {
        val scale = fontPx / box.referencePx
        val lineHeight = fontPx * LINE_GAP
        val blockHeight = lineHeight * rows.size
        val firstCenter = box.height / 2f - blockHeight / 2f + lineHeight / 2f
        return Layout(
            fontPx = fontPx,
            width = box.width,
            height = box.height,
            rows = rows.mapIndexed { rowIndex, tokens ->
                val glyphs = tokens.flatMap { it.glyphs }
                val text = glyphs.joinToString("") { it.text }
                val width = measure(text.trimEnd()) * scale
                val left = (box.width - width) / 2f
                val prefix = StringBuilder()
                val placed = glyphs.map { glyph ->
                    val x0 = left + measure(prefix.toString()) * scale
                    prefix.append(glyph.text)
                    val x1 = left + measure(prefix.toString()) * scale
                    Glyph(glyph.text, x0, x1, glyph.startMs, glyph.endMs)
                }
                val centerY = firstCenter + rowIndex * lineHeight
                Row(
                    glyphs = placed,
                    fontPx = fontPx,
                    centerY = centerY,
                    top = centerY - lineHeight / 2f,
                    bottom = centerY + lineHeight / 2f,
                )
            },
        )
    }

    /**
     * 时刻 [timeMs] 每一行亮到的 x（像素）。
     *
     * 字在 `[startMs, endMs]` 里从左往右扫亮，唱完的字全亮；
     * 一行里按字的顺序走，遇到还没开始的字就停。结果对时间单调不减。
     */
    fun reveal(layout: Layout, timeMs: Float): FloatArray = FloatArray(layout.rows.size) { r ->
        val row = layout.rows[r]
        var lit = row.glyphs.firstOrNull()?.x0 ?: 0f
        for (glyph in row.glyphs) {
            if (timeMs >= glyph.endMs) {
                lit = glyph.x1
                continue
            }
            if (timeMs > glyph.startMs) {
                val span = max(1e-3f, glyph.endMs - glyph.startMs)
                lit = glyph.x0 + (glyph.x1 - glyph.x0) * min(1f, (timeMs - glyph.startMs) / span)
            }
            break
        }
        lit
    }
}
