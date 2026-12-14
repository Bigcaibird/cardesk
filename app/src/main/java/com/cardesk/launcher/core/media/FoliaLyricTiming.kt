package com.cardesk.launcher.core.media

import java.text.BreakIterator
import kotlin.math.max
import kotlin.math.min

/**
 * 歌词的**时序地基**（移植自 folia 的 renderHints / graphemeTiming / claddaghTimeline / estimatedLineTiming）。
 *
 * 只放纯计算：行时长分级、词级时间摊到字素、零时长间隙借时间、无逐字时间时的兜底估算。
 * 绘制在 `ui/pages/ScenePage.kt`，数值照搬 folia，改之前先确认原实现为什么这么取。
 *
 * 时间单位统一用**毫秒**（本项目的歌词模型是 ms），folia 那边是秒。
 */
object FoliaLyricTiming {

    // ------------------------------------------------------------------ 行时长分级

    /** 行时长低于它算「极短行」（folia: MICRO_LINE_DURATION_THRESHOLD = 0.10s）。 */
    const val MICRO_LINE_DURATION_MS = 100f

    /** 行时长低于它算「短行」（folia: SHORT_LINE_DURATION_THRESHOLD = 0.18s）。 */
    const val SHORT_LINE_DURATION_MS = 180f

    /** 极短行至少给这么久的渲染窗口（folia: MICRO_LINE_RENDER_FLOOR = 0.067s）。 */
    const val MICRO_LINE_RENDER_FLOOR_MS = 67f

    enum class LineTimingClass { MICRO, SHORT, NORMAL }

    /** 整行的入场 / 离场方式。 */
    enum class LineTransitionMode { NONE, FAST, NORMAL }

    /** 逐字揭示方式。 */
    enum class WordRevealMode { NORMAL, FAST, INSTANT }

    /**
     * 整行过渡的三个时长（folia: LineTransitionTiming）。
     *
     * @param passHoldMs 最后一个字唱完后，整行还要「停在当前态」多久才开始离场。
     */
    data class LineTransitionTiming(
        val enterMs: Float,
        val exitMs: Float,
        val passHoldMs: Float,
    )

    data class RenderHints(
        val rawDurationMs: Float,
        val timingClass: LineTimingClass,
        val enterMs: Float,
        val exitMs: Float,
        val passHoldMs: Float,
        val renderEndMs: Float,
        val transitionMode: LineTransitionMode,
        val revealMode: WordRevealMode,
    )

    /** 极短行不过渡、短行快进、其余走正常过渡（folia: getTimingClass + 两个 mode 映射）。 */
    fun timingClass(rawDurationMs: Float): LineTimingClass = when {
        rawDurationMs < MICRO_LINE_DURATION_MS -> LineTimingClass.MICRO
        rawDurationMs < SHORT_LINE_DURATION_MS -> LineTimingClass.SHORT
        else -> LineTimingClass.NORMAL
    }

    fun transitionModeOf(cls: LineTimingClass): LineTransitionMode = when (cls) {
        LineTimingClass.MICRO -> LineTransitionMode.NONE
        LineTimingClass.SHORT -> LineTransitionMode.FAST
        LineTimingClass.NORMAL -> LineTransitionMode.NORMAL
    }

    fun revealModeOf(cls: LineTimingClass): WordRevealMode = when (cls) {
        LineTimingClass.MICRO -> WordRevealMode.INSTANT
        LineTimingClass.SHORT -> WordRevealMode.FAST
        LineTimingClass.NORMAL -> WordRevealMode.NORMAL
    }

    /** 过渡时长（folia: getLineTransitionTiming）。 */
    fun transitionTiming(
        rawDurationMs: Float,
        mode: LineTransitionMode,
        revealMode: WordRevealMode,
    ): LineTransitionTiming {
        if (mode == LineTransitionMode.NONE) return LineTransitionTiming(0f, 0f, 0f)
        val d = max(rawDurationMs, 120f)
        if (mode == LineTransitionMode.FAST) {
            return LineTransitionTiming(
                enterMs = (d * 0.45f).coerceIn(45f, 60f),
                exitMs = (d * 0.22f).coerceIn(30f, 40f),
                passHoldMs = if (revealMode == WordRevealMode.INSTANT) 0f else 30f,
            )
        }
        return LineTransitionTiming(
            enterMs = min(420f, max(220f, d * 0.34f)),
            exitMs = min(320f, max(180f, d * 0.18f)),
            passHoldMs = if (revealMode == WordRevealMode.INSTANT) 0f else 60f,
        )
    }

    /**
     * 一行的渲染提示（folia: buildLineRenderHints）。
     *
     * @param lastWordEndMs 最后一个词的结束时刻；没有逐字时间时传 [lineEndMs]。
     */
    fun buildHints(lineStartMs: Long, lineEndMs: Long, lastWordEndMs: Long): RenderHints {
        val raw = max((lineEndMs - lineStartMs).toFloat(), 0f)
        val cls = timingClass(raw)
        val mode = transitionModeOf(cls)
        val reveal = revealModeOf(cls)
        val timing = transitionTiming(raw, mode, reveal)
        val passStart = max(lastWordEndMs.toFloat(), lineStartMs.toFloat()) + timing.passHoldMs
        val end = lineEndMs.toFloat()
        val renderEnd = if (mode == LineTransitionMode.NONE) {
            max(end, lineStartMs + MICRO_LINE_RENDER_FLOOR_MS)
        } else {
            val exitStart = if (mode == LineTransitionMode.FAST) {
                maxOf(lineStartMs + timing.enterMs + 10f, passStart, end - timing.exitMs)
            } else {
                max(passStart, end - timing.exitMs)
            }
            max(end, exitStart + timing.exitMs)
        }
        return RenderHints(
            rawDurationMs = raw,
            timingClass = cls,
            enterMs = timing.enterMs,
            exitMs = timing.exitMs,
            passHoldMs = timing.passHoldMs,
            renderEndMs = renderEnd,
            transitionMode = mode,
            revealMode = reveal,
        )
    }

    // ------------------------------------------------------------------ 逐字素时间轴

    /** 一个字素的起止时刻（毫秒，绝对时间）。 */
    data class GraphemeTiming(
        val text: String,
        val startMs: Float,
        val endMs: Float,
        val wordIndex: Int = -1,
    )

    /**
     * 按**字素簇**切分（folia: splitLyricGraphemes）。
     *
     * folia 用 `Intl.Segmenter`，Android 上没有；`BreakIterator` 的 character 实例是等价的
     * —— 组合字符（带音标的字母、emoji ZWJ 序列）不会被劈成两半。
     */
    fun splitGraphemes(text: String): List<String> = segment(text).first

    /** 切字素，同时给出每个字素在原文里的**起始字符下标**（`LyricWord.charStart` 用的是字符下标）。 */
    private fun segment(text: String): Pair<List<String>, IntArray> {
        if (text.isEmpty()) return emptyList<String>() to IntArray(0)
        val out = ArrayList<String>(text.length)
        val starts = ArrayList<Int>(text.length)
        val it = BreakIterator.getCharacterInstance()
        it.setText(text)
        var start = it.first()
        var end = it.next()
        while (end != BreakIterator.DONE) {
            out.add(text.substring(start, end))
            starts.add(start)
            start = end
            end = it.next()
        }
        return out to starts.toIntArray()
    }

    private fun isCjk(ch: Char): Boolean =
        (ch in '\u4e00'..'\u9fa5') || (ch in '\u3040'..'\u30ff') || (ch in '\uac00'..'\ud7af')

    /** 视觉长度：CJK 记 1.0，半角记 0.5（folia: claddagh getVisualLength）。 */
    fun visualLength(text: String): Float {
        var score = 0f
        for (ch in text) score += if (isCjk(ch)) 1f else 0.5f
        return score
    }

    /**
     * 把**词级**时间摊到整行的每个字素（folia: buildLineGraphemeTimeline）。
     *
     * 词之间的空格 / 标点没有自己的时间，给一个零长窗口（起点 = 下一个词的起点）——
     * 零长窗口由 [adjustZeroGaps] 统一补时长，否则逐字填充会在这些位置「卡一下」。
     *
     * @param words 逐词时间；空 = 整行按字素均分。
     */
    fun buildGraphemeTimeline(
        text: String,
        words: List<LyricWord>,
        lineStartMs: Long,
        lineEndMs: Long,
    ): List<GraphemeTiming> {
        val (graphemes, starts) = segment(text)
        if (graphemes.isEmpty()) return emptyList()
        if (words.isEmpty()) return evenTimings(graphemes, lineStartMs.toFloat(), lineEndMs.toFloat())

        // 字符下标 → 字素下标（`charStart`/`charEnd` 是字符下标，组合字符会让两者不等长）。
        fun graphemeAt(charIndex: Int): Int {
            var lo = 0
            var hi = starts.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (starts[mid] <= charIndex) lo = mid else hi = mid - 1
            }
            return lo
        }

        val timeline = arrayOfNulls<GraphemeTiming>(graphemes.size)
        var cursor = 0
        var lastResolved = lineStartMs.toFloat()
        words.forEachIndexed { wordIndex, word ->
            val start = graphemeAt(word.charStart.coerceIn(0, text.length))
            val endChar = (word.charEnd - 1).coerceIn(word.charStart, (text.length - 1).coerceAtLeast(0))
            val end = if (text.isEmpty()) 0 else graphemeAt(endChar) + 1
            if (end <= start) return@forEachIndexed
            // 词前的间隙：零长窗口，等下一个词开口。
            for (g in cursor until start) {
                if (timeline[g] == null) {
                    timeline[g] = GraphemeTiming(graphemes[g], word.startMs.toFloat(), word.startMs.toFloat())
                }
            }
            val wordTimings = evenTimings(
                graphemes.subList(start, end),
                word.startMs.toFloat(),
                word.endMs.toFloat(),
                wordIndex,
            )
            for (i in wordTimings.indices) {
                timeline[start + i] = wordTimings[i]
                lastResolved = max(lastResolved, wordTimings[i].endMs)
            }
            cursor = max(cursor, end)
        }
        // 词没覆盖到的尾巴（行尾标点之类）跟着最后一个已解析时刻走。
        for (i in timeline.indices) {
            if (timeline[i] == null) {
                timeline[i] = GraphemeTiming(graphemes[i], lastResolved, lastResolved)
            }
        }
        return timeline.map { it!! }
    }

    private fun evenTimings(
        graphemes: List<String>,
        startMs: Float,
        endMs: Float,
        wordIndex: Int = -1,
    ): List<GraphemeTiming> {
        if (graphemes.isEmpty()) return emptyList()
        val duration = max(endMs - startMs, 0f)
        val unit = duration / graphemes.size
        return graphemes.mapIndexed { i, g ->
            GraphemeTiming(
                text = g,
                startMs = startMs + unit * i,
                endMs = if (i == graphemes.size - 1) endMs else startMs + unit * (i + 1),
                wordIndex = wordIndex,
            )
        }
    }

    /**
     * 零时长间隙补时长（folia: claddagh adjustCladdaghTimeline）。
     *
     * 连续一段零时长字素（空格 / 标点）按每字 60ms 补足；不够就从**两侧的字**各偷一半，
     * 但每个邻字至少保留 40ms —— 偷过头会让正文那一字一闪而过。
     */
    fun adjustZeroGaps(
        timeline: List<GraphemeTiming>,
        lineStartMs: Long,
        lineEndMs: Long,
    ): List<GraphemeTiming> {
        if (timeline.isEmpty()) return timeline
        val out = timeline.toMutableList()
        val n = out.size
        var i = 0
        while (i < n) {
            if (out[i].startMs != out[i].endMs) {
                i++
                continue
            }
            var j = i
            while (j < n && out[j].startMs == out[j].endMs) j++
            val gapCount = j - i
            var gapStart = if (i > 0) out[i - 1].endMs else lineStartMs.toFloat()
            var gapEnd = if (j < n) out[j].startMs else lineEndMs.toFloat()

            val minNeeded = gapCount * 60f
            var duration = gapEnd - gapStart
            if (duration < minNeeded) {
                val deficit = minNeeded - duration
                val prevSteal = if (i > 0) {
                    val prevDuration = out[i - 1].endMs - out[i - 1].startMs
                    min(deficit / 2f, max(0f, prevDuration - 40f))
                } else {
                    0f
                }
                val nextSteal = if (j < n) {
                    val nextDuration = out[j].endMs - out[j].startMs
                    min(deficit - prevSteal, max(0f, nextDuration - 40f))
                } else {
                    0f
                }
                gapStart -= prevSteal
                gapEnd += nextSteal
                if (i > 0) out[i - 1] = out[i - 1].copy(endMs = gapStart)
                if (j < n) out[j] = out[j].copy(startMs = gapEnd)
                duration = gapEnd - gapStart
            }

            val unit = if (duration > 0f) duration / gapCount else 0f
            for (k in i until j) {
                val idx = k - i
                out[k] = out[k].copy(
                    startMs = gapStart + unit * idx,
                    endMs = gapStart + unit * (idx + 1),
                )
            }
            i = j
        }
        return out
    }

    // ------------------------------------------------------------------ 无逐字时间时的兜底

    private val PUNCTUATION = charArrayOf('，', '。', '！', '？', '、', '：', '；', '"', '\'', '）')

    /**
     * 没有逐字时间时，按**权重**把一行均分给各 token（folia: buildTimedWords）。
     *
     * CJK 按字素拆（标点权重 0，只占 50ms），西文按空格拆（权重 `1 + 字数 × 0.15`）；
     * 真正唱的部分只占行时长的 90%，留 10% 给句尾。
     */
    fun estimateWordTimings(text: String, lineStartMs: Long, lineEndMs: Long): List<LyricWord> {
        val duration = max((lineEndMs - lineStartMs).toFloat(), 100f)
        data class Token(val text: String, val weight: Float, val charStart: Int, val charEnd: Int)

        val tokens = ArrayList<Token>()
        var totalWeight = 0f
        var cursor = 0
        for (part in text.split(' ', '\t', '\u3000').filter { it.isNotEmpty() }) {
            val at = text.indexOf(part, cursor)
            if (at < 0) continue
            cursor = at + part.length
            if (part.any { isCjk(it) }) {
                var offset = at
                for (g in splitGraphemes(part)) {
                    val weight = if (g.length == 1 && PUNCTUATION.contains(g[0])) 0f else 1f
                    tokens.add(Token(g, weight, offset, offset + g.length))
                    totalWeight += weight
                    offset += g.length
                }
            } else {
                val weight = 1f + part.length * 0.15f
                tokens.add(Token(part, weight, at, at + part.length))
                totalWeight += weight
            }
        }
        if (tokens.isEmpty()) return emptyList()
        if (totalWeight <= 0f) totalWeight = 1f

        val timePerWeight = duration * 0.9f / totalWeight
        var start = lineStartMs.toFloat()
        val words = tokens.map { token ->
            val wordDuration = token.weight * timePerWeight
            val finalDuration = max(wordDuration, 50f)
            val word = LyricWord(
                startMs = start.toLong(),
                endMs = (start + finalDuration).toLong(),
                charStart = token.charStart,
                charEnd = token.charEnd,
            )
            start += if (token.weight > 0f) wordDuration else 50f
            word
        }
        // 每 token 的 50ms 下限会把总时长撑爆，这时整体按比例缩回去。
        val last = words.last()
        if (last.endMs > lineEndMs && last.endMs > lineStartMs) {
            val scale = (lineEndMs - lineStartMs).toFloat() / (last.endMs - lineStartMs).toFloat()
            return words.map {
                it.copy(
                    startMs = lineStartMs + ((it.startMs - lineStartMs) * scale).toLong(),
                    endMs = lineStartMs + ((it.endMs - lineStartMs) * scale).toLong(),
                )
            }
        }
        return words
    }

    /**
     * 只有行时间戳（LRC）时，这一行该「唱到什么时候」（folia: estimateLrcLineEndTime）。
     *
     * 正常取下一行起点；但下一行隔得很远时（间奏），按阅读速度收尾，
     * 否则逐字填充会在间奏里慢悠悠地爬完一整句。
     */
    fun estimateLineEndMs(text: String, lineStartMs: Long, nextStartMs: Long?): Long {
        var duration = if (nextStartMs != null) (nextStartMs - lineStartMs).toFloat() else 5000f
        val readingMs = text.length * 500f
        if (duration > readingMs + 2000f && duration > 5000f) {
            duration = min(duration, readingMs + 2000f)
        }
        return lineStartMs + duration.toLong()
    }

    // ------------------------------------------------------------------ 绘制辅助

    /**
     * 模糊半径量化到整像素（folia: quantizeShadowBlur）。
     *
     * folia 那边是为了绕开 Chromium 字形缓存的 fd 泄漏；Android 没有那个泄漏，
     * 但 `BlurMaskFilter` 每换一次半径就要重建离屏缓冲 —— 量化后一帧里能复用同一份。
     */
    fun quantizeBlur(px: Float): Float =
        if (px.isFinite()) max(0f, Math.round(px).toFloat()) else 0f
}
