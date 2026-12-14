package com.cardesk.launcher.core.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * **华彩**（cadenza）歌词的排版与落点（移植自 folia 的
 * `visualizer/cadenza/cadenzaPreparedState.ts` + `cadenzaFragments.ts` + `cadenzaPlacements.ts`）。
 *
 * 一句歌词先按可用宽度折成几行，再切成「词片段」（一个词被折行拆开时会有多个片段），
 * 然后挑出一个**主角词**放大居中，其余词沿「主角 → 自己」的连线方向推开；
 * 仍然相撞的词沿螺旋线一圈圈往外找空位 —— 最后整句是一团有主次、互不遮挡的字。
 *
 * 折行与测量由调用方给的 [measure] 完成，所以整份是纯计算（无 Android 依赖），
 * 可以在 JVM 单测里用假测量覆盖。folia 那边用 pretext 分段测量，
 * 这里用「前缀累加」等价替代（`startX/endX` = 片段左右边界的前缀宽度）。
 *
 * 时间单位：**毫秒**（跟 [FoliaLyricTiming] 一致；folia 原样是秒）；长度单位：像素。
 */
object FoliaCadenzaLayout {

    /** 动效强度（folia: `Theme['animationIntensity']`）。 */
    enum class Intensity { CALM, NORMAL, CHAOTIC }

    /** 间奏占位句：folia 用 `line.fullText === '......'` 判定间奏。 */
    const val INTERLUDE_TEXT = "......"

    /** 字号整体放大（folia: `DEFAULT_CADENZA_TUNING.fontScale`）。 */
    private const val FONT_SCALE = 1.12f

    /** 折行宽度占视口宽度的比例（folia: `DEFAULT_CADENZA_TUNING.widthRatio`）。 */
    private const val WIDTH_RATIO = 0.72f

    private val CJK_RANGES = listOf(
        '\u4e00'..'\u9fa5',
        '\u3040'..'\u30ff',
        '\uac00'..'\ud7af',
    )

    /** 一个词片段；一个词被折行拆开时会有多个片段。 */
    class Fragment(
        val id: Int,
        val text: String,
        val wordIndex: Int,
        val lineIndex: Int,
        val startX: Float,      // 在所属行内的左边缘（相对行左端，px）
        val endX: Float,        // 行内右边缘（px）
        val lineWidth: Float,   // 所属行总宽（px）
        val glyphs: List<FoliaLyricTiming.GraphemeTiming>, // 本片段覆盖的字素（绝对时间，ms）
        val startMs: Float,     // 片段内第一个字素的开始时刻
        val endMs: Float,       // 片段内最后一个字素的结束时刻
        val emphasis: Float,    // 1 = 普通词；> 1 = 主角词
        val isHero: Boolean,
        val isSplit: Boolean,   // 该词被折行拆开
    )

    class Placement(
        val fragment: Fragment,
        val x: Float,           // 片段包围盒中心（相对整句包围盒中心，px，y 向下为正）
        val y: Float,
        val baseWidth: Float,   // 未乘 scale 的宽（px）
        val baseHeight: Float,  // 未乘 scale 的高（px）
        val width: Float,       // 已乘 scale
        val height: Float,
        val scale: Float,
        val rotate: Float,      // 度
        val passedRotate: Float,   // 度
        val passedDriftX: Float,   // px
        val passedDriftY: Float,   // px
        val seed: Float,        // wordSeed
    )

    class Scene(
        val fragments: List<Fragment>,
        val placements: List<Placement>,
        val fontPx: Float,
        val lineHeight: Float,
        val totalHeight: Float,
        val boundsWidth: Float,
        val boundsHeight: Float,
    )

    // ------------------------------------------------------------------ 对外小工具

    fun isCjkText(text: String): Boolean {
        for (ch in text) {
            if (isCjkChar(ch)) return true
        }
        return false
    }

    private fun isCjkChar(ch: Char): Boolean {
        for (range in CJK_RANGES) {
            if (ch in range) return true
        }
        return false
    }

    /** 间奏句（folia: `line.fullText === '......'`）。 */
    fun isInterludeText(text: String): Boolean = text == INTERLUDE_TEXT

    /**
     * 选字号（folia: `chooseFontPx` × `tuning.fontScale`）。
     *
     * folia 只看视口宽度；这里多收一个高度只是为了跟调用方的签名对齐，实际不参与计算。
     */
    @Suppress("UNUSED_PARAMETER")
    fun chooseFontPx(viewportWidth: Float, viewportHeight: Float, text: String): Float {
        val graphemeCount = max(FoliaLyricTiming.splitGraphemes(text).size, 1)
        val wordCount = wordCountOf(text)
        val widthBase = clamp(viewportWidth * 0.086f, 34f, 94f)
        val lengthPenalty = if (graphemeCount > 12) min((graphemeCount - 12) * 1.8f, 34f) else 0f
        val densityPenalty = if (wordCount > 7) min((wordCount - 7) * 1.5f, 18f) else 0f
        val base = clamp(widthBase - lengthPenalty - densityPenalty, 28f, 104f)
        return clamp(base * FONT_SCALE, 24f, 132f)
    }

    /** 行高（folia: `Math.round(fontPx * (isCJK ? 1.22 : 1.1))`）。 */
    fun lineHeightFor(fontPx: Float, isCjk: Boolean): Float =
        (fontPx * if (isCjk) 1.22f else 1.1f).roundToInt().toFloat()

    /**
     * 折行宽度（folia: `maxWidth`）。
     *
     * @param availableWidth 歌词区实际可用的宽度（folia 那边是 `max(viewport.width - 48, 120)`）。
     */
    @Suppress("UNUSED_PARAMETER")
    fun maxWidthFor(
        viewportWidth: Float,
        viewportHeight: Float,
        text: String,
        availableWidth: Float,
    ): Float {
        val available = max(availableWidth, 1f)
        val minWidth = min(220f, available)
        val graphemeCount = FoliaLyricTiming.splitGraphemes(text).size
        val wrapCompression = if (graphemeCount > 12) {
            clamp(0.92f - (graphemeCount - 12) * 0.018f, 0.62f, 0.92f)
        } else {
            0.92f
        }
        return clamp(min(viewportWidth * WIDTH_RATIO * wrapCompression, 820f), minWidth, available)
    }

    /** 行种子（folia: `line.startTime * 1000`，即行起点的毫秒数）。 */
    fun seedFor(lineStartMs: Long): Float = lineStartMs.toFloat()

    // ------------------------------------------------------------------ 排版主流程

    /**
     * 一句歌词 → 片段 + 落点。
     *
     * @param text 整句原文
     * @param glyphs 整句的逐字素时间轴（已 adjustZeroGaps；词内字素 wordIndex >= 0，间隙/尾巴为 -1）
     * @param measure 用给定字号量一段文字的宽度（px）
     */
    fun layout(
        text: String,
        glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        fontPx: Float,
        lineHeight: Float,
        maxWidth: Float,
        measure: (String, Float) -> Float,
        seed: Float,
        intensity: Intensity,
        isInterlude: Boolean,
    ): Scene {
        if (text.isEmpty() || glyphs.isEmpty()) {
            return Scene(emptyList(), emptyList(), fontPx, lineHeight, lineHeight, 0f, 0f)
        }

        val safeMaxWidth = max(maxWidth, 1f)
        val groups = buildWordGroups(glyphs)
        val lines = wrapLines(groups, fontPx, safeMaxWidth, measure)

        // 一个词被折行拆开时会有多个片段：只有第一个是「主片段」，被拆开的词不参与主角词评选。
        val fragmentCountByWord = HashMap<Int, Int>()
        for (line in lines) {
            for (part in line.parts) {
                val key = part.group.wordIndex
                fragmentCountByWord[key] = (fragmentCountByWord[key] ?: 0) + 1
            }
        }
        val seenByWord = HashMap<Int, Int>()

        val drafts = ArrayList<Draft>(lines.size * 4)
        lines.forEachIndexed { lineIndex, line ->
            val prefixWidths = measurePrefixes(line.glyphs, fontPx, measure)
            val lineText = line.glyphs.joinToString("") { it.text }
            // 行尾空格不算进这一行的宽度（否则居中会偏）。
            val lineWidth = measure(lineText.trimEnd(), fontPx)
            for (part in line.parts) {
                val wordIndex = part.group.wordIndex
                val count = fragmentCountByWord[wordIndex] ?: 1
                val indexInWord = seenByWord[wordIndex] ?: 0
                seenByWord[wordIndex] = indexInWord + 1
                drafts.add(
                    Draft(
                        group = part.group,
                        lineIndex = lineIndex,
                        fragmentIndexInLine = part.indexInLine,
                        startX = prefixWidths[part.start],
                        endX = prefixWidths[part.end],
                        lineWidth = lineWidth,
                        text = part.text,
                        glyphs = part.glyphs,
                        isPrimary = indexInWord == 0,
                        isSplit = count > 1,
                    ),
                )
            }
        }

        val primaryDrafts = drafts.filter { it.isPrimary }
        val emphasisMap = buildEmphasisMap(primaryDrafts, isInterlude)
        var heroWordIndex = -1
        var heroEmphasis = 0f
        for (entry in emphasisMap) {
            if (entry.value > heroEmphasis) {
                heroEmphasis = entry.value
                heroWordIndex = entry.key
            }
        }

        var nextId = 0
        val fragments = ArrayList<Fragment>(drafts.size)
        for (draft in drafts) {
            val wordIndex = draft.group.wordIndex
            val emphasis = emphasisMap[wordIndex] ?: 1f
            val glyphList = draft.glyphs
            fragments.add(
                Fragment(
                    id = nextId,
                    text = draft.text,
                    wordIndex = wordIndex,
                    lineIndex = draft.lineIndex,
                    startX = draft.startX,
                    endX = draft.endX,
                    lineWidth = draft.lineWidth,
                    glyphs = glyphList,
                    startMs = glyphList.first().startMs,
                    endMs = glyphList.last().endMs,
                    emphasis = emphasis,
                    isHero = wordIndex >= 0 && wordIndex == heroWordIndex && emphasis > 1f,
                    isSplit = draft.isSplit,
                ),
            )
            nextId += 1
        }

        val placements = buildPlacements(
            fragments = fragments,
            fragmentIndexInLine = IntArray(drafts.size) { drafts[it].fragmentIndexInLine },
            fontPx = fontPx,
            lineHeight = lineHeight,
            maxWidth = safeMaxWidth,
            intensity = intensity,
            seed = seed,
            isInterlude = isInterlude,
            lineCount = lines.size,
            heroWordIndex = heroWordIndex,
        )

        var left = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (placement in placements) {
            left = min(left, placement.x - placement.width / 2f)
            right = max(right, placement.x + placement.width / 2f)
            top = min(top, placement.y - placement.height / 2f)
            bottom = max(bottom, placement.y + placement.height / 2f)
        }
        val boundsWidth = if (placements.isEmpty()) 0f else right - left
        val boundsHeight = if (placements.isEmpty()) 0f else bottom - top

        return Scene(
            fragments = fragments,
            placements = placements,
            fontPx = fontPx,
            lineHeight = lineHeight,
            totalHeight = max(lines.size, 1) * lineHeight,
            boundsWidth = boundsWidth,
            boundsHeight = boundsHeight,
        )
    }

    // ------------------------------------------------------------------ 内部：切词 / 折行

    /** 一个词：词自己的字素 + 粘上来的间隙字素（空格 / 标点）。 */
    private class WordGroup(
        val wordIndex: Int,
        /** 只有 `wordIndex >= 0` 的字素拼出来的词文本（跟 folia 的 `word.text` 对齐）。 */
        val wordText: String,
        val wordGraphemeCount: Int,
        val glyphs: List<FoliaLyricTiming.GraphemeTiming>,
    )

    /** 折行过程中的一行：整行字素 + 这一行里的片段区间。 */
    private class LineDraft {
        val glyphs = ArrayList<FoliaLyricTiming.GraphemeTiming>()
        val parts = ArrayList<Part>()
    }

    private class Part(
        val group: WordGroup,
        val start: Int,
        val end: Int,
        val indexInLine: Int,
        val text: String,
        val glyphs: List<FoliaLyricTiming.GraphemeTiming>,
    )

    private class Draft(
        val group: WordGroup,
        val lineIndex: Int,
        val fragmentIndexInLine: Int,
        val startX: Float,
        val endX: Float,
        val lineWidth: Float,
        val text: String,
        val glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        val isPrimary: Boolean,
        val isSplit: Boolean,
    )

    /**
     * 按 `wordIndex` 把字素聚成词；`wordIndex == -1` 的字素（空格 / 标点）粘到**前一个词**，
     * 句首的则并入后一个词。整句一个词都没有（间奏的省略号）时兜成一个 `wordIndex = -1` 的组，
     * 否则这行就没有任何片段可画了。
     */
    private fun buildWordGroups(
        glyphs: List<FoliaLyricTiming.GraphemeTiming>,
    ): List<WordGroup> {
        val groups = ArrayList<WordGroup>()
        val lead = ArrayList<FoliaLyricTiming.GraphemeTiming>()
        var buffer = ArrayList<FoliaLyricTiming.GraphemeTiming>()
        var wordText = StringBuilder()
        var wordGlyphCount = 0
        var wordIndex = -1
        var hasWord = false

        for (glyph in glyphs) {
            if (glyph.wordIndex >= 0) {
                if (hasWord) {
                    groups.add(WordGroup(wordIndex, wordText.toString(), max(wordGlyphCount, 1), buffer))
                    buffer = ArrayList()
                } else if (lead.isNotEmpty()) {
                    buffer.addAll(lead)
                    lead.clear()
                }
                wordIndex = glyph.wordIndex
                hasWord = true
                wordText = StringBuilder()
                wordGlyphCount = 0
                buffer.add(glyph)
                wordText.append(glyph.text)
                wordGlyphCount += 1
            } else {
                if (hasWord) buffer.add(glyph) else lead.add(glyph)
            }
        }

        if (hasWord) {
            groups.add(WordGroup(wordIndex, wordText.toString(), max(wordGlyphCount, 1), buffer))
        } else if (lead.isNotEmpty()) {
            groups.add(WordGroup(-1, "", 1, lead))
        }
        return groups
    }

    /** 贪心折行：能放就放，放不下换行；空行都放不下的词按字素拆开（于是产生 `isSplit` 片段）。 */
    private fun wrapLines(
        groups: List<WordGroup>,
        fontPx: Float,
        maxWidth: Float,
        measure: (String, Float) -> Float,
    ): List<LineDraft> {
        val lines = ArrayList<LineDraft>()
        var current = LineDraft()
        var currentText = StringBuilder()

        fun flush() {
            if (current.glyphs.isNotEmpty()) lines.add(current)
            current = LineDraft()
            currentText = StringBuilder()
        }

        for (group in groups) {
            var start = 0
            while (start < group.glyphs.size) {
                val restText = joinTexts(group.glyphs, start, group.glyphs.size)
                val candidate = currentText.toString() + restText
                if (measure(candidate.trimEnd(), fontPx) <= maxWidth) {
                    val partStart = current.glyphs.size
                    current.glyphs.addAll(group.glyphs.subList(start, group.glyphs.size))
                    current.parts.add(
                        Part(group, partStart, current.glyphs.size, current.parts.size, restText,
                            group.glyphs.subList(start, group.glyphs.size).toList()),
                    )
                    currentText.append(restText)
                    start = group.glyphs.size
                    continue
                }
                if (current.glyphs.isNotEmpty()) {
                    flush()
                    continue
                }
                // 空行也放不下：按字素尽量塞，至少塞一个字素（否则会死循环）。
                var end = start + 1
                while (end < group.glyphs.size) {
                    val chunkText = joinTexts(group.glyphs, start, end + 1)
                    if (measure(chunkText.trimEnd(), fontPx) > maxWidth) break
                    end += 1
                }
                val chunkText = joinTexts(group.glyphs, start, end)
                val partStart = current.glyphs.size
                current.glyphs.addAll(group.glyphs.subList(start, end))
                current.parts.add(
                    Part(group, partStart, current.glyphs.size, current.parts.size, chunkText,
                        group.glyphs.subList(start, end).toList()),
                )
                currentText.append(chunkText)
                start = end
                if (start < group.glyphs.size) flush()
            }
        }
        flush()
        return lines
    }

    private fun joinTexts(
        glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        start: Int,
        end: Int,
    ): String {
        val builder = StringBuilder()
        for (i in start until end) builder.append(glyphs[i].text)
        return builder.toString()
    }

    /** 每个字素边界的前缀宽度（`prefixWidths[i]` = 前 i 个字素的宽度）。 */
    private fun measurePrefixes(
        glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        fontPx: Float,
        measure: (String, Float) -> Float,
    ): FloatArray {
        val widths = FloatArray(glyphs.size + 1)
        val builder = StringBuilder()
        for (i in glyphs.indices) {
            widths[i] = measure(builder.toString(), fontPx)
            builder.append(glyphs[i].text)
        }
        widths[glyphs.size] = measure(builder.toString(), fontPx)
        return widths
    }

    // ------------------------------------------------------------------ 内部：主角词

    /**
     * 主角词评选（folia: `buildEmphasisMap`）。
     *
     * 候选 = 未跨行拆开的主片段、非空白；语义权重（CJK 固定 0.18，西文按字素数）+ 居中偏置，
     * 最高分者放大 `1.46 * (1 + clamp(score - 0.48, 0, 0.52))`；间奏返回空表。
     */
    private fun buildEmphasisMap(primaryDrafts: List<Draft>, isInterlude: Boolean): Map<Int, Float> {
        if (isInterlude) return emptyMap()
        val primaryCount = primaryDrafts.size
        if (primaryCount == 0) return emptyMap()

        var bestWordIndex = -1
        var bestScore = -1f
        for (draft in primaryDrafts) {
            val group = draft.group
            if (group.wordIndex < 0) continue
            if (draft.isSplit) continue
            if (draft.text.trim().isEmpty()) continue
            val graphemeCount = max(group.wordGraphemeCount, 1)
            val semanticWeight = if (isCjkText(group.wordText)) 0.18f else min(graphemeCount * 0.08f, 0.36f)
            val centerBias = 1f - abs(group.wordIndex - (primaryCount - 1) / 2f) / max(primaryCount, 1)
            val score = semanticWeight + centerBias * 0.18f
            // folia 是稳定排序后取第一个：分数相同时先出现的赢。
            if (score > bestScore) {
                bestScore = score
                bestWordIndex = group.wordIndex
            }
        }
        if (bestWordIndex < 0) return emptyMap()

        val scoreBoost = 1f + clamp(bestScore - 0.48f, 0f, 0.52f)
        return mapOf(bestWordIndex to 1.46f * scoreBoost)
    }

    // ------------------------------------------------------------------ 内部：落点

    private class Plan(
        val fragment: Fragment,
        val lineIndex: Int,
        val fragmentIndex: Int,
        val baseX: Float,
        val baseY: Float,
        val emphasis: Float,
        val width: Float,
        val height: Float,
        val scale: Float,
        val collisionWidth: Float,
        val collisionHeight: Float,
        val padding: Float,
    )

    /**
     * 片段 → 屏幕落点（folia: `buildWordPlacements`）。
     *
     * 主角词居中放大；其余词先沿连线方向推开到最小间距，再走螺旋搜索找第一个不相交的位置，
     * 找不到就退到「重叠面积最小 + 位移最短」的那个候选。
     */
    private fun buildPlacements(
        fragments: List<Fragment>,
        fragmentIndexInLine: IntArray,
        fontPx: Float,
        lineHeight: Float,
        maxWidth: Float,
        intensity: Intensity,
        seed: Float,
        isInterlude: Boolean,
        lineCount: Int,
        heroWordIndex: Int,
    ): List<Placement> {
        if (fragments.isEmpty()) return emptyList()

        val totalHeight = max(lineCount, 1) * lineHeight
        val baseMargin = if (intensity == Intensity.CALM) 4f else 6f
        val baseScale = when (intensity) {
            Intensity.CHAOTIC -> 1.02f
            Intensity.CALM -> 1f
            Intensity.NORMAL -> 1.01f
        }
        val collisionBandSize = max(24f, (lineHeight * 0.9f).roundToInt().toFloat())

        val plans = ArrayList<Plan>(fragments.size)
        for (i in fragments.indices) {
            val fragment = fragments[i]
            val lineIndex = fragment.lineIndex
            val lineLeft = -fragment.lineWidth / 2f
            val baselineY = -totalHeight / 2f + fontPx + lineIndex * lineHeight
            val emphasis = fragment.emphasis
            val width = max(fragment.endX - fragment.startX, fontPx * 0.18f)
            val scale = if (emphasis > 1f) baseScale * emphasis else baseScale
            val height = fontPx * scale * 0.95f
            plans.add(
                Plan(
                    fragment = fragment,
                    lineIndex = lineIndex,
                    fragmentIndex = if (i < fragmentIndexInLine.size) fragmentIndexInLine[i] else 0,
                    baseX = lineLeft + fragment.startX,
                    baseY = baselineY,
                    emphasis = emphasis,
                    width = width,
                    height = height,
                    scale = scale,
                    collisionWidth = width * scale * (if (emphasis > 1f) 1.48f else 1.26f),
                    collisionHeight = height * (if (emphasis > 1f) 1.36f else 1.24f),
                    padding = baseMargin + (if (emphasis > 1f) 10f else 2f),
                ),
            )
        }

        val comparator = object : Comparator<Plan> {
            override fun compare(a: Plan, b: Plan): Int {
                val emphasisDelta = b.emphasis - a.emphasis
                if (abs(emphasisDelta) > 0.001f) {
                    return if (emphasisDelta > 0f) 1 else -1
                }
                if (a.lineIndex != b.lineIndex) {
                    return a.lineIndex - b.lineIndex
                }
                return a.fragment.startX.compareTo(b.fragment.startX)
            }
        }
        plans.sortWith(comparator)

        val primaryPlanByWordIndex = HashMap<Int, Plan>()
        for (plan in plans) {
            if (!primaryPlanByWordIndex.containsKey(plan.fragment.wordIndex)) {
                primaryPlanByWordIndex[plan.fragment.wordIndex] = plan
            }
        }
        val heroPlan = if (heroWordIndex < 0) null else primaryPlanByWordIndex[heroWordIndex]
        val heroCenterX = if (heroPlan == null) 0f else heroPlan.width * heroPlan.scale / 2f
        val heroCenterY = if (heroPlan == null) 0f else -heroPlan.height * 0.46f
        val heroWidth = if (heroPlan == null) 0f else heroPlan.width * heroPlan.scale
        val hasHero = heroPlan != null

        val collisions = CollisionIndex(collisionBandSize, plans.size)
        val placements = ArrayList<Placement>(plans.size)

        for (plan in plans) {
            val fragment = plan.fragment
            val lineIndex = plan.lineIndex
            val emphasis = plan.emphasis
            val width = plan.width
            val height = plan.height
            val scale = plan.scale
            val collisionWidth = plan.collisionWidth
            val collisionHeight = plan.collisionHeight
            val padding = plan.padding

            val wordSeed = seed + fragment.wordIndex * 17f + lineIndex * 31f + plan.fragmentIndex * 13f
            val rotate = 0f
            val passedRotate = (randomOf(wordSeed, 3f) - 0.5f) *
                (if (intensity == Intensity.CHAOTIC) 20f else 12f)
            val step = max(10f, (fontPx * 0.14f).roundToInt().toFloat())
            val maxRadius = if (emphasis > 1f) {
                max(20f, lineHeight * 0.5f)
            } else {
                max(max(lineHeight * 2.2f, collisionWidth * 0.75f), 56f)
            }
            var preferredX = if (emphasis > 1f) -width / 2f else plan.baseX
            var preferredY = if (emphasis > 1f) 0f else plan.baseY

            if (!isInterlude && emphasis <= 1f && hasHero) {
                val wordCenterX = preferredX + width / 2f
                val wordCenterY = preferredY - height * 0.46f
                var dx = wordCenterX - heroCenterX
                var dy = wordCenterY - heroCenterY
                val distance = hypot(dx, dy)
                if (distance < 1f) {
                    dx = if (preferredX >= 0f) 1f else -1f
                    dy = if (lineIndex % 2 == 0) -0.65f else 0.65f
                }
                val minHeroSeparation = heroWidth * 0.34f + width * 0.52f + padding * 2f
                if (distance < minHeroSeparation) {
                    val normalizedDistance = max(hypot(dx, dy), 1f)
                    val ux = dx / normalizedDistance
                    val uy = dy / normalizedDistance
                    val push = minHeroSeparation - distance
                    preferredX += ux * push
                    preferredY += uy * push * 0.92f
                }
            }

            val horizontalMin = -maxWidth / 2f - 72f
            val horizontalMax = maxWidth / 2f + 72f
            val verticalMin = -max(totalHeight * 0.9f, lineHeight * 1.6f)
            val verticalMax = max(totalHeight * 0.9f, lineHeight * 1.45f)
            var chosenX = preferredX
            var chosenY = preferredY
            var found = false
            var bestX = preferredX
            var bestY = preferredY
            var bestScore = Float.MAX_VALUE
            val baseAngle = if (hasHero && emphasis <= 1f) {
                atan2(preferredY, preferredX + width / 2f)
            } else {
                0f
            }

            var radius = 0f
            while (radius <= maxRadius && !found) {
                val sampleCount = when {
                    radius == 0f -> 1
                    emphasis > 1f -> 8
                    else -> max(
                        12,
                        (PI * 2.0 * radius.toDouble() / max(step * 1.1f, 10f).toDouble()).roundToInt(),
                    )
                }
                val ellipseY = radius * (if (emphasis > 1f) 0.8f else 0.92f)
                var sampleIndex = 0
                while (sampleIndex < sampleCount) {
                    val dx: Float
                    val dy: Float
                    if (radius == 0f) {
                        dx = 0f
                        dy = 0f
                    } else {
                        val angle = baseAngle + (sampleIndex.toFloat() / sampleCount.toFloat()) *
                            (PI * 2.0).toFloat()
                        dx = cos(angle) * radius
                        dy = sin(angle) * ellipseY
                    }
                    sampleIndex += 1

                    val left = preferredX + dx - padding
                    val top = preferredY + dy - collisionHeight - padding
                    val right = left + collisionWidth + padding * 2f
                    val bottom = top + collisionHeight + padding * 2f
                    val withinBounds = left >= horizontalMin &&
                        right <= horizontalMax &&
                        top >= verticalMin &&
                        bottom <= verticalMax
                    if (!withinBounds) continue

                    collisions.evaluate(left, top, right, bottom)
                    val travel = hypot(dx, dy)
                    val score = collisions.overlapArea * 2.2f + travel
                    if (score < bestScore) {
                        bestScore = score
                        bestX = preferredX + dx
                        bestY = preferredY + dy
                    }

                    if (!collisions.intersects) {
                        chosenX = preferredX + dx
                        chosenY = preferredY + dy
                        collisions.register(
                            chosenX - padding,
                            chosenY - collisionHeight - padding,
                            chosenX + collisionWidth + padding,
                            chosenY + padding,
                        )
                        found = true
                        break
                    }
                }
                radius += step
            }

            if (!found) {
                chosenX = bestX
                chosenY = bestY
                collisions.register(
                    chosenX - padding,
                    chosenY - collisionHeight - padding,
                    chosenX + collisionWidth + padding,
                    chosenY + padding,
                )
            }

            val outwardX = chosenX + width / 2f
            val outwardY = chosenY - height * 0.46f
            val outwardLength = max(hypot(outwardX, outwardY), 1f)
            val outwardUnitX = outwardX / outwardLength
            val outwardUnitY = outwardY / outwardLength
            val driftAmount = when {
                isInterlude -> 3f + randomOf(wordSeed, 6f) * 3f
                emphasis > 1f -> 4f + randomOf(wordSeed, 6f) * 4f
                intensity == Intensity.CHAOTIC -> 8f + randomOf(wordSeed, 6f) * 9f
                else -> 5f + randomOf(wordSeed, 6f) * 6f
            }
            val passedDriftX = outwardUnitX * driftAmount + (randomOf(wordSeed, 7f) - 0.5f) * 2.4f
            val passedDriftY = outwardUnitY * driftAmount * 0.72f + (randomOf(wordSeed, 8f) - 0.5f) * 2f

            placements.add(
                Placement(
                    fragment = fragment,
                    // folia 的 x 是未缩放包围盒的**左边缘**、y 是**基线**；这里换算成包围盒中心，
                    // 渲染器再按 baseWidth / height*0.46 换回去（round-trip 精确）。
                    x = chosenX + width / 2f,
                    y = chosenY - height * 0.46f,
                    baseWidth = width,
                    baseHeight = fontPx * 0.95f,
                    width = width * scale,
                    height = height,
                    scale = scale,
                    rotate = rotate,
                    passedRotate = passedRotate,
                    passedDriftX = passedDriftX,
                    passedDriftY = passedDriftY,
                    seed = wordSeed,
                ),
            )
        }
        return placements
    }

    /** `frac(sin(wordSeed + offset) * 10000)`（folia 的 `random`，用 Double 算，跟 JS 一致）。 */
    private fun randomOf(wordSeed: Float, offset: Float): Float {
        val x = sin((wordSeed + offset).toDouble()) * 10000.0
        return (x - floor(x)).toFloat()
    }

    private fun clamp(value: Float, minValue: Float, maxValue: Float): Float =
        max(minValue, min(maxValue, value))

    /**
     * 按 y 分桶的碰撞索引（folia: `occupiedRects` + `occupiedBands` + `occupiedMarks`）。
     *
     * 分桶是为了只查「纵向有可能相交」的那几条已占矩形；跨多个桶的矩形用戳记去重，
     * 否则同一块重叠会被重复累加。
     */
    private class CollisionIndex(bandSizePx: Float, capacity: Int) {
        private val bandSize: Float = if (bandSizePx > 0f) bandSizePx else 1f
        private val rects = ArrayList<FloatArray>(max(capacity, 1))
        private val bands = HashMap<Int, MutableList<Int>>()
        private val marks = IntArray(max(capacity, 1))
        private var stamp = 0

        var intersects: Boolean = false
            private set
        var overlapArea: Float = 0f
            private set

        private fun bandOf(value: Float): Int = floor(value / bandSize).toInt()

        fun register(left: Float, top: Float, right: Float, bottom: Float) {
            val index = rects.size
            rects.add(floatArrayOf(left, top, right, bottom))
            val startBand = bandOf(top)
            val endBand = bandOf(bottom)
            var band = startBand
            while (band <= endBand) {
                val bucket = bands.getOrPut(band) { ArrayList<Int>() }
                bucket.add(index)
                band += 1
            }
        }

        fun evaluate(left: Float, top: Float, right: Float, bottom: Float) {
            intersects = false
            overlapArea = 0f
            if (rects.isEmpty()) return

            stamp += 1
            val currentStamp = stamp
            val startBand = bandOf(top)
            val endBand = bandOf(bottom)
            var band = startBand
            while (band <= endBand) {
                val bucket = bands[band]
                if (bucket != null) {
                    for (i in bucket.indices) {
                        val rectIndex = bucket[i]
                        if (rectIndex < marks.size) {
                            if (marks[rectIndex] == currentStamp) continue
                            marks[rectIndex] = currentStamp
                        }
                        val rect = rects[rectIndex]
                        val overlapWidth = max(0f, min(right, rect[2]) - max(left, rect[0]))
                        val overlapHeight = max(0f, min(bottom, rect[3]) - max(top, rect[1]))
                        if (overlapWidth <= 0f || overlapHeight <= 0f) continue
                        intersects = true
                        overlapArea += overlapWidth * overlapHeight
                    }
                }
                band += 1
            }
        }
    }

    // ------------------------------------------------------------------ 内部：词数估算

    /**
     * 估这一句有几个「词」。
     *
     * folia 的 `chooseFontPx` 用的是 `line.words.length`，但对外签名只给了原文，
     * 所以按 [FoliaLyricTiming.estimateWordTimings] 的切法估：中日韩一个字一个词，西文按空格分。
     */
    private fun wordCountOf(text: String): Int {
        if (text.isEmpty()) return 1
        var count = 0
        var inLatinRun = false
        for (ch in text) {
            if (isCjkChar(ch)) {
                count += 1
                inLatinRun = false
            } else if (ch.isWhitespace()) {
                inLatinRun = false
            } else if (!inLatinRun) {
                count += 1
                inLatinRun = true
            }
        }
        return max(count, 1)
    }
}
