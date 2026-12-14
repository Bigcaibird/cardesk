package com.cardesk.launcher.core.media

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * **花火**歌词文字层的排版（移植自 folia 的 `hanabi/text/layout.ts`，
 * 色块几何取自 `hanabi/text/blocks.ts` 的 `runFrame` / `blockLayoutParams`）。
 *
 * 把一句歌词的逐字（字宽、所属词、词的字号倍率）按 9 种排法排进文字区，
 * 原点 = **文字区中心**；超出文字区时先折行 / 换列，再整体缩小；
 * 竖排时拉丁字母侧转、中日文直立。9 种排法、整组 tilt、fit 缩放、包围盒全部照搬 folia 的数值。
 *
 * 测量函数由调用方给（[measureEm]，以 em 为单位），所以这一整份是纯计算，可以在 JVM 单测里用假测量覆盖。
 *
 * 时间单位：**毫秒**（跟 [FoliaLyricTiming] 一致；folia 原样是秒）；长度单位：像素；
 * 角度单位：[Glyph.rotation] 是**度**（folia 是弧度），其余内部量是弧度。
 */
object FoliaHanabiLayout {

    enum class Layout { CENTER, LEFT, RIGHT, STAGGER, DIAGONAL, ARC, VERTICAL, VERTICAL_SPLIT, SCATTER }

    enum class BlockStyle { NONE, PILL, SLANT }

    /** 排版参数（folia: BlockLayoutParams）。 */
    class BlockParams(
        val tracking: Float,
        val wordGap: Float,
        val lineHeight: Float,
        val minAdvance: Float,
        val stairStep: Float,
        val padding: Float,
    )

    /**
     * 每种色块对排版的要求（folia: blockLayoutParams）。
     *
     * [hardShadow] 默认 true：三个配方都带硬阴影，padding 要多留 0.08 给阴影。
     */
    fun blockParams(style: BlockStyle, hardShadow: Boolean = true): BlockParams {
        val base = when (style) {
            BlockStyle.NONE -> floatArrayOf(0.02f, 0.12f, 1.12f, 0f, 0f, 0.1f)
            BlockStyle.PILL -> floatArrayOf(0.04f, 0.6f, 1.42f, 0f, 0f, 0.4f)
            BlockStyle.SLANT -> floatArrayOf(0.04f, 0.72f, 1.42f, 0f, 0f, 0.36f)
        }
        return BlockParams(
            tracking = base[0],
            wordGap = base[1],
            lineHeight = base[2],
            minAdvance = base[3],
            stairStep = base[4],
            padding = base[5] + if (hardShadow) 0.08f else 0f,
        )
    }

    /** 一个输出字形。坐标相对 region 中心（px，y 向下）。 */
    class Glyph(
        val char: String,
        val wordIndex: Int,
        val unitIndex: Int,
        val x: Float,
        val y: Float,
        val size: Float,
        val rotation: Float,
        val blank: Boolean,
        val upright: Boolean,
        val rank: Float,
        val dirX: Float,
        val dirY: Float,
        val centerX: Float,
        val centerY: Float,
        val startMs: Float,
        val endMs: Float,
        val wordStartMs: Float,
        val wordEndMs: Float,
        val isWordHead: Boolean,
        /** 沿行方向占的长度（像素）：wipe 遮罩与下划线用。 */
        val advance: Float = 0f,
        /** 所在的行 / 列 / 词块下标：下划线按「同一行同一个词」分组用。 */
        val row: Int = 0,
    )

    /** 色块（pill / slant）；none 时为空。坐标同样相对 region 中心。 */
    class Block(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val skew: Float,
        val style: BlockStyle,
        /** 行方向（弧度）。 */
        val angle: Float = 0f,
        /** 几何从起点画到终点（slant 的扫出）；pill 是以中心为锚点缩放。 */
        val fromStart: Boolean = false,
        /** 动作的尺寸单位（像素，≈ 字号）：色块退场时位移 / 缩放用。 */
        val unit: Float = 0f,
        /** 这一块盖住的字下标（[Result.glyphs] 的下标）：入场 / 退场时刻由调用方按它算。 */
        val indices: IntArray = IntArray(0),
    )

    class Result(
        val glyphs: List<Glyph>,
        val width: Float,
        val height: Float,
        val fontPx: Float,
        val blocks: List<Block>,
    )

    /** 一串字的色块框（folia: RunFrame）。 */
    class Frame(
        val cx: Float,
        val cy: Float,
        val angle: Float,
        val length: Float,
        val thickness: Float,
    )

    /** 竖排时即便属于中日文区也要侧转的符号（长音、破折号、省略号、波浪线）。 */
    private const val ROTATE_IN_VERTICAL = "ー—―─～〜…‥－-_=~"

    private val FUNCTION_WORDS: Set<String> =
        "的了在把是我你他她它们和与也就都着过吗呢吧啊呀哦被让给从向到这那之而又很のはがをにでともへやねよかな"
            .map { it.toString() }.toSet()

    private val MINOR_LATIN: Set<String> = setOf(
        "a", "an", "the", "of", "to", "in", "on", "at", "me", "my",
        "with", "and", "or", "is", "i", "you", "it", "by", "for",
    )

    /** 竖排时直立（中日韩字、全角符号）；否则侧转 90°（拉丁字母、数字）。folia: isUprightGlyph。 */
    fun isUpright(char: String): Boolean {
        if (char.isEmpty()) return false
        val cp = char.codePointAt(0)
        return when (cp) {
            in 0x1100..0x11FF, in 0x2E80..0x2FFF, in 0x3000..0x303F, in 0x3040..0x30FF,
            in 0x3100..0x31FF, in 0x3200..0x9FFF, in 0xAC00..0xD7AF, in 0xF900..0xFAFF,
            in 0xFE30..0xFE4F, in 0xFF00..0xFFEF, in 0x20000..0x3134F,
            -> true
            else -> false
        }
    }

    /** 是否含中日韩字（乱码字表选片假名还是拉丁字母）。folia: hasCjk。 */
    fun hasCjk(text: String): Boolean = isUpright(text)

    /** 一个词（字区间按字素计）。 */
    private class Word(
        val start: Int,
        val end: Int,
        val text: String,
        /** 不是实词（标点、符号、空白）。 */
        val blank: Boolean,
        /** 全是空白。 */
        val space: Boolean,
    )

    private class GlyphInput(
        val char: String,
        val advance: Float,
        val blank: Boolean,
        val upright: Boolean,
        val word: Int,
    )

    private class LayoutUnit(
        val glyphs: IntArray,
        val space: Boolean,
        val length: Float,
        val thickness: Float,
    )

    private class Work(
        var x: Float = 0f,
        var y: Float = 0f,
        var size: Float = 0f,
        var advance: Float = 0f,
        var angle: Float = 0f,
        var rotation: Float = 0f,
        var boxW: Float = 0f,
        var boxH: Float = 0f,
        var row: Int = 0,
    )

    private class Dim(val w: Float, val h: Float, val aabbW: Float, val aabbH: Float)

    /** 假名、长音、标点开头的块尽量不放在行首。 */
    private fun penaltyStart(char: String): Boolean {
        if (char.isEmpty()) return false
        val cp = char.codePointAt(0)
        return cp in 0x3040..0x30FF || cp == 0x3001 || cp == 0x3002 || cp == 0xFF0C ||
            cp == 0xFF0E || cp == 0xFF01 || cp == 0xFF1F
    }

    private fun isKana(char: String): Boolean {
        if (char.isEmpty()) return false
        return char.codePointAt(0) in 0x3040..0x30FF
    }

    /** 词表：wordIndex >= 0 的连续字素合成一个词；-1 的（空格 / 标点）各自成一个「非实词」。 */
    private fun buildWords(glyphs: List<FoliaLyricTiming.GraphemeTiming>): List<Word> {
        val words = ArrayList<Word>()
        val n = glyphs.size
        var i = 0
        while (i < n) {
            val wordIndex = glyphs[i].wordIndex
            if (wordIndex < 0) {
                val ch = glyphs[i].text
                words.add(Word(i, i + 1, ch, blank = true, space = ch.isBlank()))
                i += 1
                continue
            }
            var j = i + 1
            while (j < n && glyphs[j].wordIndex == wordIndex) j += 1
            val builder = StringBuilder()
            for (k in i until j) builder.append(glyphs[k].text)
            val text = builder.toString()
            val space = text.isBlank()
            words.add(Word(i, j, text, blank = space, space = space))
            i = j
        }
        return words
    }

    private fun lengthOf(text: String): Int = text.codePointCount(0, text.length)

    /**
     * 每个词的字号倍率（folia: wordScales）。
     *
     * 重点词（最长的实词，一样长取靠后的）放大到 `1 + 0.8 × emphasis`，虚词缩小，
     * 标点小一号，其余按种子小幅浮动。
     */
    private fun wordScales(words: List<Word>, emphasis: Float, seed: Float): FloatArray {
        val rng = FoliaHanabiFx.rng("$seed:word-scale")
        val e = emphasis.coerceIn(0f, 1f)
        fun minor(word: Word): Boolean =
            word.blank ||
                (lengthOf(word.text) == 1 && FUNCTION_WORDS.contains(word.text)) ||
                MINOR_LATIN.contains(word.text.lowercase())
        var key = -1
        words.forEachIndexed { index, word ->
            if (minor(word)) return@forEachIndexed
            if (key < 0 || lengthOf(word.text) >= lengthOf(words[key].text)) key = index
        }
        val solid = words.count { !it.blank }
        // rng 按词序各取一次（空格 / 标点也要取），照搬 folia 的 map 顺序。
        return FloatArray(words.size) { index ->
            val word = words[index]
            val jitter = rng()
            when {
                word.space -> 1f
                word.blank -> 1f - 0.2f * e
                solid <= 1 -> 1f
                index == key -> 1f + 0.8f * e
                minor(word) -> max(0.6f, 1f - 0.32f * e)
                else -> 1f + (jitter - 0.5f) * 0.45f * e
            }
        }
    }

    /** 把词切成不可拆分的块：标点粘在前一个词上（行首不放标点）。folia: buildUnits。 */
    private fun buildUnits(words: List<Word>, glyphCount: Int): List<Pair<IntArray, Boolean>> {
        val unitWords = ArrayList<MutableList<Int>>()
        val unitSpace = ArrayList<Boolean>()
        words.forEachIndexed { index, word ->
            if (word.end <= word.start) return@forEachIndexed
            val last = unitWords.lastOrNull()
            if (word.blank && !word.space && last != null && !unitSpace[unitWords.size - 1]) {
                last.add(index)
                return@forEachIndexed
            }
            unitWords.add(arrayListOf(index))
            unitSpace.add(word.space)
        }
        // 行首的标点：并进后一个块。
        if (unitWords.size > 1 && !unitSpace[0] && unitWords[0].all { words[it].blank }) {
            val first = unitWords.removeAt(0)
            unitSpace.removeAt(0)
            unitWords[0].addAll(0, first)
            unitSpace[0] = false
        }
        return unitWords.mapIndexed { unitIndex, members ->
            val indices = ArrayList<Int>()
            for (wordIndex in members) {
                val word = words[wordIndex]
                for (g in word.start until word.end) if (g < glyphCount) indices.add(g)
            }
            indices.toIntArray() to unitSpace[unitIndex]
        }
    }

    /**
     * 把一串长度按顺序分成 k 段，使最长的一段最短（动态规划）。
     *
     * gaps[i] = 第 i 块与前一块在同一段里时多出的间隔；空白块在段首段尾不计长度。
     * breakPenalty[i] = 在第 i 块前断开的代价（像素，加在新一段的长度上）。folia: partitionRuns。
     */
    private fun partitionRuns(
        units: List<LayoutUnit>,
        gaps: FloatArray,
        k: Int,
        breakPenalty: FloatArray?,
    ): List<IntArray> {
        val n = units.size
        if (n == 0) return emptyList()
        val solidCount = units.count { !it.space }
        val parts = max(1, min(k, if (solidCount == 0) 1 else solidCount))

        fun spanLength(from: Int, to: Int): Float {
            var a = from
            var b = to
            while (a <= b && units[a].space) a += 1
            while (b >= a && units[b].space) b -= 1
            var total = 0f
            for (i in a..b) total += units[i].length + if (i > a) gaps[i] else 0f
            return total
        }

        val best = Array(parts + 1) { FloatArray(n + 1) { Float.POSITIVE_INFINITY } }
        val cut = Array(parts + 1) { IntArray(n + 1) }
        best[0][0] = 0f
        for (p in 1..parts) {
            for (j in 1..n) {
                for (i in p - 1 until j) {
                    if (best[p - 1][i] == Float.POSITIVE_INFINITY) continue
                    // 一段里至少有一个实块。
                    var solid = false
                    for (u in i until j) if (!units[u].space) solid = true
                    if (!solid) continue
                    val penalty = if (i > 0) breakPenalty?.get(i) ?: 0f else 0f
                    val value = max(best[p - 1][i], spanLength(i, j - 1) + penalty)
                    if (value < best[p][j] - 1e-9f) {
                        best[p][j] = value
                        cut[p][j] = i
                    }
                }
            }
        }
        var p = parts
        while (p > 1 && best[p][n] == Float.POSITIVE_INFINITY) p -= 1
        val runs = ArrayList<IntArray>()
        var j = n
        for (q in p downTo 1) {
            val i = cut[q][j]
            runs.add(0, IntArray(j - i) { offset -> i + offset })
            j = i
        }
        return runs
    }

    /**
     * 一串字的色块框：沿行方向与法向投影所有字框取范围（大小字、阶梯错落都包进去），
     * 两端再各加 padL、上下加 padT。folia: runFrame。
     */
    fun runFrame(glyphs: List<Glyph>, indices: IntArray, padL: Float, padT: Float): Frame? {
        val members = ArrayList<Glyph>(indices.size)
        for (index in indices) {
            val glyph = glyphs.getOrNull(index) ?: continue
            if (!glyph.blank) members.add(glyph)
        }
        if (members.isEmpty()) return null
        var sinSum = 0f
        var cosSum = 0f
        for (glyph in members) {
            sinSum += glyph.dirY
            cosSum += glyph.dirX
        }
        val angle = atan2(sinSum, cosSum)
        val tx = cos(angle)
        val ty = sin(angle)
        val nx = -ty
        val ny = tx
        val origin = members[0]
        var minT = Float.POSITIVE_INFINITY
        var maxT = Float.NEGATIVE_INFINITY
        var minN = Float.POSITIVE_INFINITY
        var maxN = Float.NEGATIVE_INFINITY
        for (glyph in members) {
            val px = glyph.x - origin.x
            val py = glyph.y - origin.y
            val pt = px * tx + py * ty
            val pn = px * nx + py * ny
            minT = min(minT, pt - glyph.advance / 2f)
            maxT = max(maxT, pt + glyph.advance / 2f)
            minN = min(minN, pn - glyph.size * 0.56f)
            maxN = max(maxN, pn + glyph.size * 0.56f)
        }
        val midT = (minT + maxT) / 2f
        val midN = (minN + maxN) / 2f
        return Frame(
            cx = origin.x + tx * midT + nx * midN,
            cy = origin.y + ty * midT + ny * midN,
            angle = angle,
            length = maxT - minT + padL * 2f,
            thickness = maxN - minN + padT * 2f,
        )
    }

    /**
     * 一句歌词的排版。
     *
     * @param glyphs 逐字素时间轴；`wordIndex >= 0` 是词内字素，`-1` 是空格 / 标点（粘前词，行首并入后块）。
     * @param stagger 入场间隔（秒）。排版本身不用它，只是把配方参数带齐。
     * @param seed 确定性种子（同一 seed 必得同一结果）。
     * @param measureEm 以 em 为单位量一个字素的 advance。
     */
    @Suppress("UNUSED_PARAMETER")
    fun layout(
        text: String,
        glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        layout: Layout,
        blockStyle: BlockStyle,
        regionWidth: Float,
        regionHeight: Float,
        fontPx: Float,
        tilt: Float,
        emphasis: Float,
        stagger: Float,
        seed: Float,
        measureEm: (String) -> Float,
    ): Result {
        if (glyphs.isEmpty()) return Result(emptyList(), 0f, 0f, fontPx, emptyList())
        val params = blockParams(blockStyle)
        val tracking = params.tracking
        val wordGap = params.wordGap
        val lineHeight = params.lineHeight
        val minAdvance = params.minAdvance
        val stairStep = params.stairStep
        val padding = params.padding
        val w = regionWidth
        val h = regionHeight
        val rng = FoliaHanabiFx.rng("$seed:layout")
        val vertical = layout == Layout.VERTICAL || layout == Layout.VERTICAL_SPLIT
        val count = glyphs.size

        // ─── 字、词与字号 ───
        val words = buildWords(glyphs)
        val scales = wordScales(words, emphasis, seed)
        val glyphWord = IntArray(count)
        words.forEachIndexed { index, word ->
            for (g in word.start until word.end) if (g < count) glyphWord[g] = index
        }
        val inputs = Array(count) { index ->
            val char = glyphs[index].text
            GlyphInput(
                char = char,
                advance = measureEm(char),
                blank = char.isBlank(),
                upright = isUpright(char),
                word = glyphWord[index],
            )
        }
        val sizes = FloatArray(count) { index ->
            val scale = if (inputs[index].word in words.indices) scales[inputs[index].word] else 1f
            fontPx * scale
        }
        val turned = BooleanArray(count) { vertical && (!inputs[it].upright || ROTATE_IN_VERTICAL.contains(inputs[it].char)) }
        // 沿行方向的长度。
        val along = FloatArray(count) { index ->
            val glyph = inputs[index]
            val size = sizes[index]
            when {
                glyph.blank -> glyph.advance * size
                vertical && !turned[index] -> size * (1f + tracking * 0.6f)
                else -> (max(glyph.advance, if (vertical) 0f else minAdvance) + tracking) * size
            }
        }
        val work = Array(count) { index -> Work(size = sizes[index], advance = along[index]) }
        val unitList = buildUnits(words, count)
        val units = unitList.map { (indices, space) ->
            var length = 0f
            var thickness = 0f
            for (index in indices) {
                length += along[index]
                if (!inputs[index].blank) thickness = max(thickness, sizes[index])
            }
            LayoutUnit(indices, space, length, if (thickness > 0f) thickness else fontPx)
        }
        val gaps = FloatArray(units.size) { index ->
            if (index > 0 && !units[index].space && !units[index - 1].space) wordGap * fontPx else 0f
        }
        val penalties = FloatArray(units.size) { index ->
            val first = inputs.getOrNull(units[index].glyphs.firstOrNull() ?: 0)?.char ?: ""
            if (penaltyStart(first)) fontPx * 1.2f else 0f
        }

        // ─── 在行坐标系里排一段 ───
        fun flow(unitIndices: IntArray, rowIndex: Int, place: (Int, Float, Float) -> Unit): FloatArray {
            var a = 0
            var b = unitIndices.size - 1
            while (a <= b && units[unitIndices[a]].space) a += 1
            while (b >= a && units[unitIndices[b]].space) b -= 1
            var thick = 0f
            for (u in unitIndices) if (!units[u].space) thick = max(thick, units[u].thickness)
            if (thick <= 0f) thick = fontPx
            var s = 0f
            for (k in unitIndices.indices) {
                val unit = units[unitIndices[k]]
                val outside = k < a || k > b
                if (k > a && k <= b) s += gaps[unitIndices[k]]
                var wordStart = -1
                var stepIndex = 0
                for (glyph in unit.glyphs) {
                    val size = sizes[glyph]
                    val advance = if (outside) 0f else along[glyph]
                    val word = inputs[glyph].word
                    if (word != wordStart) {
                        wordStart = word
                        stepIndex = 0
                    }
                    // 横排按底边对齐（小字往下沉），竖排居中；阶梯在词内逐字抬高。
                    val settle = if (vertical) 0f else (thick - size) * 0.42f
                    val stair = if (inputs[glyph].blank) 0f else -stairStep * size * (stepIndex % 3)
                    if (!inputs[glyph].blank) stepIndex += 1
                    work[glyph].row = rowIndex
                    work[glyph].advance = advance
                    place(glyph, s + advance / 2f, settle + stair)
                    s += advance
                }
            }
            return floatArrayOf(s, thick)
        }

        fun runLength(unitIndices: IntArray): Float {
            var a = 0
            var b = unitIndices.size - 1
            while (a <= b && units[unitIndices[a]].space) a += 1
            while (b >= a && units[unitIndices[b]].space) b -= 1
            var total = 0f
            for (k in a..b) total += units[unitIndices[k]].length + if (k > a) gaps[unitIndices[k]] else 0f
            return total
        }

        fun runThickness(unitIndices: IntArray): Float {
            var thick = 0f
            for (u in unitIndices) if (!units[u].space) thick = max(thick, units[u].thickness)
            return if (thick > 0f) thick else fontPx
        }

        /** 选行数：在 [kMin, kMax] 里取能放得最大（缩得最少）的，差不多时取行少的。folia: chooseRuns。 */
        fun chooseRuns(kMin: Int, kMax: Int, main: Float, cross: Float, pitch: Float): List<IntArray> {
            var bestRuns: List<IntArray> = emptyList()
            var bestFit = -1f
            for (k in kMin..kMax) {
                val runs = partitionRuns(units, gaps, k, penalties)
                if (runs.size < min(k, kMin)) continue
                var longest = 1f
                for (run in runs) longest = max(longest, runLength(run))
                var across = 0f
                for (run in runs) across += runThickness(run) * pitch
                val fit = minOf(1f, main / longest, cross / across)
                if (fit > bestFit * 1.08f || bestRuns.isEmpty()) {
                    bestFit = fit
                    bestRuns = runs
                }
                if (fit >= 1f) break
            }
            return bestRuns
        }

        val solidUnits = units.count { !it.space }

        /** 自由摆放（scatter / vertical-split）的块：单个假名粘到前一块上，块不超过 5 个字。 */
        fun chunkUnits(): List<IntArray> {
            val chunks = ArrayList<MutableList<Int>>()
            units.forEachIndexed { index, unit ->
                if (unit.space) return@forEachIndexed
                val last = chunks.lastOrNull()
                val text = unit.glyphs.joinToString("") { inputs[it].char }
                val kana = unit.glyphs.size == 1 && text.length == 1 && isKana(text)
                var lastLength = 0
                if (last != null) for (u in last) lastLength += units[u].glyphs.size
                if (last != null && kana && lastLength < 5) last.add(index) else chunks.add(arrayListOf(index))
            }
            return chunks.map { it.toIntArray() }
        }

        fun placeStraight(glyph: Int, x: Float, y: Float, rowIndex: Int) {
            val target = work[glyph]
            target.x = x
            target.y = y
            target.row = rowIndex
        }

        // ─── 9 种排法 ───
        when (layout) {
            Layout.CENTER, Layout.LEFT, Layout.RIGHT, Layout.STAGGER, Layout.DIAGONAL -> {
                var kMin = 1
                var kMax = if (layout == Layout.DIAGONAL) 2 else 3
                if (layout == Layout.STAGGER) {
                    kMin = min(solidUnits, if (solidUnits >= 5) 3 else 2)
                    kMax = min(solidUnits, 3)
                    kMin = max(1, kMin)
                    kMax = max(kMin, kMax)
                }
                val slope = if (layout == Layout.DIAGONAL) {
                    -min(0.42f, max(0.2f, atan2(h * 0.7f, w)))
                } else {
                    0f
                }
                val runs = chooseRuns(kMin, kMax, if (layout == Layout.DIAGONAL) w * 0.95f else w, h, lineHeight)
                val pitchFactor = if (layout == Layout.STAGGER) lineHeight * 0.94f else lineHeight
                var cursorY = 0f
                val lengths = runs.map { runLength(it) }
                var longest = 1f
                for (length in lengths) longest = max(longest, length)
                val staggerAmp = fontPx * (0.9f + rng() * 0.6f)
                runs.forEachIndexed { rowIndex, run ->
                    val thick = runThickness(run)
                    if (rowIndex > 0) cursorY += thick * pitchFactor * 0.5f
                    val l = lengths[rowIndex]
                    val x0 = when (layout) {
                        Layout.LEFT -> 0f
                        Layout.RIGHT -> -l
                        Layout.STAGGER -> {
                            val room = max(0f, (longest - l) / 2f)
                            val side = if (rowIndex % 2 == 0) -1f else 1f
                            -l / 2f + side * max(staggerAmp, room * 0.9f) * if (runs.size == 1) 0f else 1f
                        }
                        else -> -l / 2f
                    }
                    val rowY = cursorY
                    flow(run, rowIndex) { glyph, s, n ->
                        if (layout == Layout.DIAGONAL) {
                            val x = x0 + s
                            placeStraight(glyph, x, rowY + n + (x - (x0 + l / 2f)) * tan(slope), rowIndex)
                            val target = work[glyph]
                            // 字直立、水平间距不变，沿斜线的长度要除以 cos。
                            target.advance /= cos(slope)
                            target.angle = slope
                            target.rotation = slope * 0.3f
                        } else {
                            placeStraight(glyph, x0 + s, rowY + n, rowIndex)
                        }
                    }
                    cursorY += thick * pitchFactor * 0.5f
                }
            }

            Layout.ARC -> {
                val runs = chooseRuns(1, 2, w * 0.95f, h, lineHeight)
                val lengths = runs.map { runLength(it) }
                var longest = 1f
                for (length in lengths) longest = max(longest, length)
                val radius0 = max(longest / 1.3f, w * 0.62f)
                var depth = 0f
                runs.forEachIndexed { rowIndex, run ->
                    val thick = runThickness(run)
                    if (rowIndex > 0) depth += thick * lineHeight * 0.5f
                    val r = max(radius0 - depth, longest / 2.6f)
                    val l = lengths[rowIndex]
                    val centerY = radius0
                    flow(run, rowIndex) { glyph, s, n ->
                        val a = (s - l / 2f) / r
                        val radius = r - n
                        val target = work[glyph]
                        target.x = radius * sin(a)
                        target.y = centerY - radius * cos(a)
                        target.angle = a
                        target.rotation = a
                    }
                    depth += thick * lineHeight * 0.5f
                }
            }

            Layout.VERTICAL -> {
                val runs = chooseRuns(1, 4, h, w, lineHeight)
                var cursorX = 0f
                runs.forEachIndexed { colIndex, run ->
                    val thick = runThickness(run)
                    if (colIndex > 0) cursorX -= thick * lineHeight * 0.5f
                    val colX = cursorX
                    flow(run, colIndex) { glyph, s, n ->
                        val target = work[glyph]
                        target.x = colX - n
                        target.y = s
                        target.angle = (Math.PI / 2).toFloat()
                        target.rotation = if (turned[glyph]) (Math.PI / 2).toFloat() else 0f
                    }
                    cursorX -= thick * lineHeight * 0.5f
                }
            }

            Layout.VERTICAL_SPLIT -> {
                // 块交替落在右 / 左两列（右列先），纵向互相咬合；太长时分成几组两列，从右往左排。
                val chunks = chunkUnits()
                val lengths = chunks.map { runLength(it) }
                fun estimate(groups: Int): Float {
                    val per = ceil(chunks.size / groups.toFloat()).toInt()
                    var best = 1f
                    for (g in 0 until groups) {
                        var sum = 0f
                        for (k in g * per until min((g + 1) * per, chunks.size)) sum += lengths[k] * 0.6f
                        best = max(best, sum)
                    }
                    return best
                }
                var groups = 1
                while (groups < 3 && estimate(groups) > h && chunks.size > groups * 2) groups += 1
                val per = max(1, ceil(chunks.size / groups.toFloat()).toInt())
                var cursorX = 0f
                var runIndex = 0
                for (g in 0 until groups) {
                    val members = chunks.subList(g * per, min((g + 1) * per, chunks.size))
                    val memberLengths = lengths.subList(g * per, min((g + 1) * per, chunks.size))
                    if (members.isEmpty()) continue
                    var thick = 0f
                    for (member in members) thick = max(thick, runThickness(member))
                    val pitch = thick * lineHeight
                    if (g > 0) cursorX -= pitch * 1.1f
                    val tops = ArrayList<Float>(members.size)
                    val ends = ArrayList<Float>(members.size)
                    members.forEachIndexed { k, chunk ->
                        val side = if (k % 2 == 0) 0.5f else -0.5f
                        var top = 0f
                        if (k >= 1) top = max(top, tops[k - 1] + memberLengths[k - 1] * 0.5f)
                        if (k >= 2) top = max(top, ends[k - 2] + fontPx * 0.2f)
                        tops.add(top)
                        ends.add(top + memberLengths[k])
                        val colX = cursorX + side * pitch * (if (members.size > 1) 1f else 0f) - pitch * 0.5f
                        flow(chunk, runIndex) { glyph, s, n ->
                            val target = work[glyph]
                            target.x = colX - n
                            target.y = top + s
                            target.angle = (Math.PI / 2).toFloat()
                            target.rotation = if (turned[glyph]) (Math.PI / 2).toFloat() else 0f
                        }
                        runIndex += 1
                    }
                    cursorX -= pitch
                }
            }

            Layout.SCATTER -> {
                // 词块大小不一、散落在文字区里，但保持阅读顺序。
                val chunks = chunkUnits()
                val pad = padding * fontPx
                val extra = FloatArray(chunks.size) { 0.8f + rng() * 0.5f }
                val rotations = FloatArray(chunks.size) { (rng() - 0.5f) * 0.16f }
                val gapsAfter = FloatArray(chunks.size) { fontPx * (0.35f + rng() * 0.8f) }
                val jitterRand = FloatArray(chunks.size) { rng() * 2f - 1f }
                val dims = chunks.mapIndexed { k, chunk ->
                    val cw = runLength(chunk) * extra[k] + pad * 2f
                    val ch = runThickness(chunk) * extra[k] * (1.12f + stairStep * 4f) + pad * 2f
                    val c = abs(cos(rotations[k]))
                    val s = abs(sin(rotations[k]))
                    Dim(cw, ch, cw * c + ch * s, cw * s + ch * c)
                }
                val dimUnits = dims.map { LayoutUnit(IntArray(0), false, it.aabbW, it.aabbH) }
                val dimGaps = FloatArray(dims.size) { k -> if (k > 0) gapsAfter[k - 1] else 0f }
                val n = chunks.size
                var bestRows: List<IntArray> = emptyList()
                var bestScore = Float.NEGATIVE_INFINITY
                for (r in 1..min(4, n)) {
                    val rowsOf = partitionRuns(dimUnits, dimGaps, r, null)
                    val widths = rowsOf.map { row ->
                        var sum = 0f
                        row.forEachIndexed { i, k -> sum += dims[k].aabbW + if (i > 0) gapsAfter[k - 1] else 0f }
                        sum
                    }
                    val heights = rowsOf.map { row ->
                        var maxH = 0f
                        for (k in row) maxH = max(maxH, dims[k].aabbH)
                        maxH * 1.5f
                    }
                    var widest = 1f
                    for (width in widths) widest = max(widest, width)
                    var totalHeight = 0f
                    for (height in heights) totalHeight += height
                    val fit = minOf(1f, w / widest, h / totalHeight)
                    // 至少三块时偏向多行（散开的感觉）。
                    val score = fit +
                        (if (n >= 3 && rowsOf.size >= 2) 0.08f else 0f) +
                        (if (rowsOf.size == min(3, n)) 0.04f else 0f)
                    if (score > bestScore) {
                        bestScore = score
                        bestRows = rowsOf
                    }
                }
                val rowHeights = bestRows.map { row ->
                    var maxH = 0f
                    for (k in row) maxH = max(maxH, dims[k].aabbH)
                    maxH
                }
                val widths = bestRows.map { row ->
                    var sum = 0f
                    row.forEachIndexed { i, k -> sum += dims[k].aabbW + if (i > 0) gapsAfter[k - 1] else 0f }
                    sum
                }
                var widest = 1f
                for (width in widths) widest = max(widest, width)
                var cursorY = 0f
                bestRows.forEachIndexed { r, row ->
                    val rowH = rowHeights[r]
                    val jitter = rowH * 0.22f
                    if (r > 0) {
                        cursorY += rowHeights[r - 1] / 2f + rowH / 2f +
                            (rowHeights[r - 1] * 0.22f + jitter) + fontPx * 0.1f
                    }
                    val slack = max(0f, widest - widths[r])
                    var cursorX = -widths[r] / 2f +
                        (rng() - 0.5f) * (slack + fontPx * 1.2f) * if (bestRows.size > 1) 1f else 0f
                    row.forEachIndexed { i, k ->
                        if (i > 0) cursorX += gapsAfter[k - 1]
                        val d = dims[k]
                        val cx = cursorX + d.aabbW / 2f
                        val cy = cursorY + jitterRand[k] * (jitter + (rowH - d.aabbH) * 0.5f)
                        cursorX += d.aabbW
                        val chunk = chunks[k]
                        val l = runLength(chunk) * extra[k]
                        val angle = rotations[k]
                        flow(chunk, k) { glyph, s, nOffset ->
                            val target = work[glyph]
                            val lx = s * extra[k] - l / 2f
                            val ly = nOffset * extra[k]
                            val c = cos(angle)
                            val sn = sin(angle)
                            target.x = cx + (lx * c - ly * sn)
                            target.y = cy + (lx * sn + ly * c)
                            target.angle = angle
                            target.rotation = angle
                            target.size = sizes[glyph] * extra[k]
                            target.advance *= extra[k]
                        }
                    }
                }
            }
        }

        if (layout == Layout.SCATTER || layout == Layout.VERTICAL_SPLIT) {
            // 空白字（词块之外的空格）落在前一个字的位置，不占地方。
            for (unit in units) {
                if (!unit.space) continue
                for (glyph in unit.glyphs) {
                    val prev = work[max(0, glyph - 1)]
                    val target = work[glyph]
                    target.x = prev.x
                    target.y = prev.y
                    target.angle = prev.angle
                    target.rotation = prev.rotation
                    target.advance = 0f
                    target.row = prev.row
                }
            }
        }

        // 字框（在字自身转角坐标系里）：横向 = 沿行长度，纵向 = 字号。竖排直立字的行方向在纵向。
        for (index in 0 until count) {
            val target = work[index]
            val verticalUpright = vertical && !turned[index]
            target.boxW = if (verticalUpright) target.size * 1.12f else max(target.advance, 0.01f)
            target.boxH = if (verticalUpright) max(target.advance, 0.01f) else target.size * 1.12f
            if (layout == Layout.DIAGONAL) {
                // 斜排的字基本直立：字框取水平宽度。
                target.boxW = max(target.advance * cos(target.angle), 0.01f)
            }
        }

        // 整组倾斜。
        if (tilt != 0f) {
            for (target in work) {
                val c = cos(tilt)
                val s = sin(tilt)
                val x = target.x * c - target.y * s
                val y = target.x * s + target.y * c
                target.x = x
                target.y = y
                target.angle += tilt
                target.rotation += tilt
            }
        }

        fun measure(): FloatArray {
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (index in 0 until count) {
                if (inputs[index].blank) continue
                val target = work[index]
                val pad = padding * target.size
                val hw = target.boxW / 2f + pad
                val hh = target.boxH / 2f + pad
                val c = abs(cos(target.rotation))
                val s = abs(sin(target.rotation))
                val ex = hw * c + hh * s
                val ey = hw * s + hh * c
                minX = min(minX, target.x - ex)
                maxX = max(maxX, target.x + ex)
                minY = min(minY, target.y - ey)
                maxY = max(maxY, target.y + ey)
            }
            if (!minX.isFinite()) return floatArrayOf(0f, 0f, 0f, 0f)
            return floatArrayOf(minX, minY, maxX, maxY)
        }

        var box = measure()
        val fit = minOf(
            1f,
            w / max(1e-6f, box[2] - box[0]),
            h / max(1e-6f, box[3] - box[1]),
        )
        if (fit < 1f) {
            for (target in work) {
                target.x *= fit
                target.y *= fit
                target.size *= fit
                target.advance *= fit
                target.boxW *= fit
                target.boxH *= fit
            }
            box = measure()
        }
        // 对齐：left / right 贴文字区边缘，其余居中。
        val shiftX = when (layout) {
            Layout.LEFT -> -w / 2f - box[0]
            Layout.RIGHT -> w / 2f - box[2]
            else -> -(box[0] + box[2]) / 2f
        }
        val shiftY = -(box[1] + box[3]) / 2f
        for (target in work) {
            target.x += shiftX
            target.y += shiftY
        }
        val boundsMinX = box[0] + shiftX
        val boundsMinY = box[1] + shiftY
        val boundsWidth = box[2] - box[0]
        val boundsHeight = box[3] - box[1]
        val centerX = boundsMinX + boundsWidth / 2f
        val centerY = boundsMinY + boundsHeight / 2f
        val placedFontPx = fontPx * fit

        // ─── 输出字形 ───
        val visibleCount = inputs.count { !it.blank }
        val rankDenominator = max(1, visibleCount - 1)
        val wordStart = FloatArray(words.size)
        val wordEnd = FloatArray(words.size)
        val wordHead = IntArray(words.size) { -1 }
        val wordSeen = BooleanArray(words.size)
        for (index in 0 until count) {
            if (inputs[index].blank) continue
            val word = inputs[index].word
            if (word !in words.indices) continue
            if (wordHead[word] < 0) wordHead[word] = index
            if (!wordSeen[word]) {
                wordSeen[word] = true
                wordStart[word] = glyphs[index].startMs
                wordEnd[word] = glyphs[index].endMs
            } else {
                wordStart[word] = min(wordStart[word], glyphs[index].startMs)
                wordEnd[word] = max(wordEnd[word], glyphs[index].endMs)
            }
        }
        var ordinal = 0
        val out = ArrayList<Glyph>(count)
        for (index in 0 until count) {
            val target = work[index]
            val word = inputs[index].word
            val hasWord = word in words.indices && wordSeen[word]
            val rank = if (inputs[index].blank) {
                -1f
            } else {
                val value = ordinal.toFloat() / rankDenominator
                ordinal += 1
                value
            }
            out.add(
                Glyph(
                    char = inputs[index].char,
                    wordIndex = word,
                    unitIndex = index,
                    x = target.x,
                    y = target.y,
                    size = target.size,
                    rotation = Math.toDegrees(target.rotation.toDouble()).toFloat(),
                    blank = inputs[index].blank,
                    upright = inputs[index].upright,
                    rank = rank,
                    dirX = cos(target.angle),
                    dirY = sin(target.angle),
                    centerX = centerX,
                    centerY = centerY,
                    startMs = glyphs[index].startMs,
                    endMs = glyphs[index].endMs,
                    wordStartMs = if (hasWord) wordStart[word] else glyphs[index].startMs,
                    wordEndMs = if (hasWord) wordEnd[word] else glyphs[index].endMs,
                    isWordHead = wordHead[word] == index,
                    advance = target.advance,
                    row = target.row,
                ),
            )
        }

        // ─── 色块（pill / slant）───
        val blocks = ArrayList<Block>()
        if (blockStyle != BlockStyle.NONE) {
            val groups = ArrayList<MutableList<Int>>()
            val groupWords = ArrayList<Int>()
            for (index in 0 until count) {
                if (inputs[index].blank) continue
                val punct = words[inputs[index].word].blank
                val last = groups.lastOrNull()
                val lastGlyph = if (last != null && last.isNotEmpty()) work[last[last.size - 1]] else null
                if (last != null && lastGlyph != null && lastGlyph.row == work[index].row &&
                    (groupWords[groups.size - 1] == inputs[index].word || punct)
                ) {
                    last.add(index)
                } else {
                    groups.add(arrayListOf(index))
                    groupWords.add(inputs[index].word)
                }
            }
            val padL = placedFontPx * if (blockStyle == BlockStyle.PILL) 0.26f else 0.2f
            val padT = placedFontPx * 0.1f
            for (group in groups) {
                val indices = group.toIntArray()
                val frame = runFrame(out, indices, padL, padT) ?: continue
                val thickness = frame.thickness
                blocks.add(
                    Block(
                        x = frame.cx,
                        y = frame.cy,
                        width = frame.length,
                        height = thickness,
                        skew = if (blockStyle == BlockStyle.SLANT) thickness * 0.36f else 0f,
                        style = blockStyle,
                        angle = frame.angle,
                        fromStart = blockStyle == BlockStyle.SLANT,
                        unit = thickness / 1.3f,
                        indices = indices,
                    ),
                )
            }
        }

        return Result(
            glyphs = out,
            width = boundsWidth,
            height = boundsHeight,
            fontPx = placedFontPx,
            blocks = blocks,
        )
    }
}
