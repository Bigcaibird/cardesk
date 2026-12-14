package com.cardesk.launcher.core.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * **环形**歌词的排版与逐字摆放（移植自 folia 的 `claddagh/claddaghLayout.ts` +
 * `CladdaghRingLine.tsx` 的几何部分）。
 *
 * 每句歌词铺在一圈**扁椭圆环**上：当前句在环的前沿、下一句在对面（差 180°），
 * 唱到哪个字，环就转到那个字（[lineWordOffset]）；离焦点越远的字越小、越淡、越糊，
 * 背面的字间距还被压扁 —— 用这套纯几何做出伪 3D 的「转盘」。
 *
 * 测量由调用方给（`Paint.measureText`），所以整份是纯计算。
 *
 * 时间单位：**毫秒**；角度单位：**弧度**（folia 原样）。
 */
object FoliaRingLayout {

    /** 一句歌词最多铺多长的弧（弧度），超过就整体压缩。 */
    const val MAX_ARC_SPAN = 4.25f

    /** 字间距（em）。 */
    const val LETTER_SPACING_EM = 0.04f

    /** 基础字距（em）。 */
    const val BASE_TRACKING_EM = 0.18f

    /** 衬句跟当前句转动的比例（只跟一部分，不然衬句会跟着乱转）。 */
    const val BACK_FOLLOW_RATIO = 0.28f

    /** 整圈轨道随播放进度的跟随量（弧度）。 */
    const val BACK_ORBIT_FOLLOW_RATIO = 0.52f

    /** 下一句提前多久入场（秒）。 */
    const val NEXT_LINE_ENTRY_LEAD_SEC = 0.34f

    /** 短轴 = 长轴 × 这个比例（扁环）。 */
    const val MINOR_AXIS_RATIO = 0.09f

    /** 焦点的半宽（相对长轴）。 */
    const val FOCUS_WIDTH_RATIO = 0.48f

    /** 默认倾角（度）：长轴压在屏幕反对角线上。 */
    const val DEFAULT_TILT_DEG = 45f

    /** 默认焦点放大（folia 的 focusScaleRatio）。 */
    const val DEFAULT_FOCUS_SCALE = 0.65f

    /** 逐字倾斜的上限（度）—— 再大就倒着看不清了。 */
    const val MAX_TILT_DEG = 38f

    /** 最远的字糊多少（px，folia 的 8.0）。 */
    const val MAX_BLUR = 8f

    private val CJK_RANGES = listOf(
        '\u4e00'..'\u9fa5',
        '\u3040'..'\u30ff',
        '\uac00'..'\ud7af',
    )

    /** 一个字在环上的名义角度 + 它自己的时间。 */
    class Item(
        val text: String,
        val startMs: Float,
        val endMs: Float,
        /** 相对「这一句中心」的角度（弧度）。 */
        val nominalAngle: Float,
        /** 整句超长时整体压缩的比例（1 = 没压缩）。 */
        val scaleFactor: Float,
    )

    /** 这一刻这个字画成什么样。坐标相对环心。 */
    class Placement(
        val x: Float,
        val y: Float,
        val scale: Float,
        val opacity: Float,
        val tiltDeg: Float,
        val blur: Float,
        /** 焦点系数 0..1（1 = 正在唱的那个字）。 */
        val focus: Float,
        /** 深度 0..1（1 = 环的前沿）。 */
        val depth: Float,
    )

    /** 一句歌词这一帧的转动状态。 */
    class LineState(
        /** 这一句在窗口里的序号（0 = 当前句）。 */
        val lineIndex: Int,
        /** 当前句的序号（folia 的 centerLineIndex）。 */
        val centerLineIndex: Int,
        /** 环已经转到的位置（弧度，弹簧带过来）。 */
        val lineOffset: Float,
        /** 这一句自己按唱到哪个字算出来的转动量。 */
        val wordOffset: Float,
        /** 长轴半径（像素）。 */
        val rx: Float,
        val tiltDeg: Float = DEFAULT_TILT_DEG,
        val focusScaleRatio: Float = DEFAULT_FOCUS_SCALE,
        /** 长句避让：下一句太长时压一点缩放 / 不透明度。 */
        val lengthScale: Float = 1f,
        val lengthFade: Float = 1f,
        /** 下一句的入场进度 0..1。 */
        val upcomingEntry: Float = 1f,
    )

    fun isCjk(char: String): Boolean {
        val ch = char.firstOrNull() ?: return false
        return CJK_RANGES.any { ch in it }
    }

    /** 一句歌词的「视觉长度」：中日韩字算 1，半角算 0.5（folia: getVisualLength）。 */
    fun visualLength(text: String): Float {
        if (text.isEmpty()) return 0f
        var score = 0f
        for (ch in text) score += if (isCjk(ch.toString())) 1f else 0.5f
        return score
    }

    /** 把切线方向的角度收进 ±90°，免得字倒过来。 */
    fun normalizeReadableAngle(degrees: Float): Float {
        var normalized = degrees
        while (normalized > 90f) normalized -= 180f
        while (normalized < -90f) normalized += 180f
        return normalized
    }

    /**
     * 按实测字宽把每个字的**中心**映射成角度（folia: buildMeasuredSpacingInfo）。
     *
     * @param measurePrefix 量「前 i 个字素拼起来」的宽度（像素，按 [fontPx] 量）。
     */
    fun buildItems(
        timeline: List<FoliaLyricTiming.GraphemeTiming>,
        fontPx: Float,
        radiusPx: Float,
        measurePrefix: (String) -> Float,
        spacingScale: Float = 1f,
    ): List<Item> {
        if (timeline.isEmpty()) return emptyList()
        val safeSpacingScale = if (spacingScale.isFinite()) max(0.1f, spacingScale) else 1f
        val safeRadius = max(radiusPx, max(fontPx * 2f, 1f))
        val tracking = fontPx * (BASE_TRACKING_EM + LETTER_SPACING_EM)
        val offsets = FloatArray(timeline.size + 1)
        val prefix = StringBuilder()
        for (i in timeline.indices) {
            offsets[i] = measurePrefix(prefix.toString()) + i * tracking
            prefix.append(timeline[i].text)
        }
        offsets[timeline.size] = measurePrefix(prefix.toString()) + timeline.size * tracking
        val totalWidth = offsets[timeline.size] * safeSpacingScale
        val totalSpan = totalWidth / safeRadius
        val scaleFactor = if (totalSpan > MAX_ARC_SPAN) MAX_ARC_SPAN / totalSpan else 1f
        return timeline.mapIndexed { index, glyph ->
            val centerPx = (offsets[index] + offsets[index + 1]) / 2f * safeSpacingScale
            val startAngle = centerPx / safeRadius
            Item(
                text = glyph.text,
                startMs = glyph.startMs,
                endMs = glyph.endMs,
                nominalAngle = (startAngle - totalSpan / 2f) * scaleFactor,
                scaleFactor = scaleFactor,
            )
        }
    }

    /**
     * 当前时间落在第几个字上（带小数，folia: getFractionalActiveIndex）。
     *
     * 唱完最后一个字之后还允许再往外滑一段（最多 1.8 个字），
     * 这样间奏里环不会僵在最后一个字上。
     */
    fun fractionalActiveIndex(items: List<Item>, timeMs: Float, renderEndMs: Float?): Float {
        if (items.isEmpty()) return 0f
        if (items.size == 1) {
            val item = items[0]
            val targetEnd = renderEndMs ?: item.endMs
            val duration = max(200f, targetEnd - item.startMs)
            if (timeMs <= item.startMs) return 0f
            return (timeMs - item.startMs) / duration
        }
        if (timeMs <= items[0].startMs) return 0f

        val lastIdx = items.size - 1
        val lastItem = items[lastIdx]
        if (timeMs >= lastItem.startMs) {
            if (renderEndMs != null && renderEndMs > lastItem.startMs) {
                val progress = ((timeMs - lastItem.startMs) / (renderEndMs - lastItem.startMs))
                    .coerceIn(0f, 1f)
                return lastIdx + progress * 2f
            }
            val prev = items[lastIdx - 1]
            val itemDur = lastItem.endMs - lastItem.startMs
            val gapDur = lastItem.startMs - prev.startMs
            val stepDur = if (itemDur > 0f) itemDur else if (gapDur > 0f) gapDur else 500f
            return lastIdx + min((timeMs - lastItem.startMs) / stepDur, 1.8f)
        }

        for (i in 0 until items.size - 1) {
            val tStart = items[i].startMs
            val tEnd = items[i + 1].startMs
            if (timeMs >= tStart && timeMs < tEnd) {
                if (tEnd == tStart) return i.toFloat()
                return i + (timeMs - tStart) / (tEnd - tStart)
            }
        }
        return (items.size - 1).toFloat()
    }

    /** 唱到哪个字，环就转多少（弧度；folia: getLineWordOffset）。 */
    fun lineWordOffset(items: List<Item>, timeMs: Float, renderEndMs: Float?): Float {
        if (items.isEmpty()) return 0f
        val fractionalIndex = fractionalActiveIndex(items, timeMs, renderEndMs)
        val lastIdx = items.size - 1
        if (fractionalIndex <= lastIdx) {
            val intPart = fractionalIndex.toInt()
            val fracPart = fractionalIndex - intPart
            val angleA = items[intPart].nominalAngle
            val angleB = items[min(intPart + 1, lastIdx)].nominalAngle
            return angleA + (angleB - angleA) * fracPart
        }
        val lastAngle = items[lastIdx].nominalAngle
        val prevAngle = items[max(0, lastIdx - 1)].nominalAngle
        val step = lastAngle - prevAngle
        return lastAngle + step * (fractionalIndex - lastIdx)
    }

    /** 这一句唱到哪了（0..1；folia: getLinePlaybackProgress）。 */
    fun linePlaybackProgress(items: List<Item>, timeMs: Float, renderEndMs: Float?): Float {
        if (items.isEmpty()) return 0f
        if (items.size == 1) {
            val item = items[0]
            val targetEnd = renderEndMs ?: item.endMs
            val duration = max(1f, targetEnd - item.startMs)
            return ((timeMs - item.startMs) / duration).coerceIn(0f, 1f)
        }
        val fractionalIndex = fractionalActiveIndex(items, timeMs, renderEndMs)
        return (fractionalIndex / max(1, items.size - 1)).coerceIn(0f, 1f)
    }

    /**
     * 这一刻这个字画成什么样（folia: CladdaghRingLine 的逐字几何）。
     *
     * 坐标是**相对环心**的；调用方自己加环心。
     */
    fun place(item: Item, state: LineState): Placement {
        val rx = state.rx
        val rMinor = rx * MINOR_AXIS_RATIO
        val theta = state.lineIndex * PI.toFloat() + item.nominalAngle
        val psi = theta - state.lineOffset - state.wordOffset
        val deltaDist = psi * rx
        val thetaCurve = deltaDist / rx
        val localCos = cos(thetaCurve)
        val depth = (localCos + 1f) / 2f
        // 背面的字间距压扁（前沿的字才舒展开）。
        val spacingFactor = 0.35f + 0.65f * depth.pow(1.2f)
        val rawX = sin(thetaCurve) * rx * spacingFactor
        val rawY = localCos * rMinor

        val thetaRot = -(state.tiltDeg * PI.toFloat() / 180f)
        val cosTheta = cos(thetaRot)
        val sinTheta = sin(thetaRot)
        val x = rawX * cosTheta - rawY * sinTheta
        val y = rawX * sinTheta + rawY * cosTheta

        val tangentX = cos(thetaCurve) * rx
        val tangentY = -sin(thetaCurve) * rMinor
        val rotatedTangentX = tangentX * cosTheta - tangentY * sinTheta
        val rotatedTangentY = tangentX * sinTheta + tangentY * cosTheta
        val tangentAngle = normalizeReadableAngle(
            atan2(rotatedTangentY, rotatedTangentX) * 180f / PI.toFloat(),
        )

        val lineDiff = abs(state.lineOffset - state.lineIndex * PI.toFloat()) / PI.toFloat()
        val activeLineFactor = max(0f, 1f - lineDiff)
        val maxVisibleDist = rx * FOCUS_WIDTH_RATIO
        val distRatio = min(1f, abs(deltaDist) / maxVisibleDist)
        val focus = activeLineFactor * (1f - distRatio).pow(1.8f)

        var opacity = (0.35f + 0.65f * depth.pow(1.5f) * (0.35f + 0.65f * focus)) *
            (0.68f + 0.32f * depth.pow(1.9f))
        opacity *= (2f - lineDiff).coerceIn(0f, 1f)
        if (state.lineIndex < state.centerLineIndex) {
            opacity *= max(0f, 1f - lineDiff)
        }
        opacity *= state.lengthFade
        if (state.lineIndex > state.centerLineIndex) {
            opacity *= 0.18f + 0.82f * state.upcomingEntry
        }
        if (lineDiff > 0.02f) {
            val progress = ((lineDiff - 0.3f) / 0.6f).coerceIn(0f, 1f)
            val cosThreshold = 1f - 1.2f * progress
            if (localCos > cosThreshold) {
                opacity *= (1f - (localCos - cosThreshold) / 0.15f).coerceIn(0f, 1f)
            }
        }

        val scale = (0.22f + 0.98f * depth.pow(1.5f)) *
            (1f + state.focusScaleRatio * focus) *
            state.lengthScale * item.scaleFactor *
            // 2D 画不出「绕到背面」：位置被压扁的地方字不跟着缩就会真的叠在一起。
            // 按局部压缩率把字也缩小，保住 folia「背面聚拢」的观感又不至于糊成一团。
            (cos(thetaCurve) * spacingFactor).coerceIn(0.4f, 1f)
        val blur = MAX_BLUR * (1f - depth) * (1f - 0.5f * focus)
        val tilt = (tangentAngle * (0.4f + 0.6f * depth)).coerceIn(-MAX_TILT_DEG, MAX_TILT_DEG)
        return Placement(x, y, scale, opacity.coerceIn(0f, 1f), tilt, blur, focus, depth)
    }

    /** 这个字唱到哪了（0..1）。 */
    fun charProgress(item: Item, timeMs: Float): Float = when {
        timeMs >= item.endMs -> 1f
        timeMs > item.startMs -> {
            val duration = item.endMs - item.startMs
            if (duration > 0f) (timeMs - item.startMs) / duration else 1f
        }
        else -> 0f
    }

    /** 发光半径（px；folia: 副歌 `(36 + power*24) * F^1.5`，普通 `24 * F^2`）。 */
    fun glowRadius(focus: Float, power: Float, chorus: Boolean): Float =
        if (chorus) (36f + power * 24f) * focus.pow(1.5f) else 24f * focus * focus

    /** 长句避让：下一句太长时，把它的缩放 / 不透明度压一点（folia 的 lengthFade / lengthScale）。 */
    fun lengthMitigation(
        currentText: String,
        targetText: String,
        lineDiff: Float,
    ): Pair<Float, Float> {
        val currentLen = visualLength(currentText)
        if (currentLen <= 10f) return 1f to 1f
        val fadeStrength = ((currentLen - 10f) / 8f).coerceIn(0f, 1f)
        val targetStrength = ((visualLength(targetText) - 5f) / 5f).coerceIn(0.4f, 1f)
        val combined = fadeStrength * targetStrength
        val transition = ((lineDiff - 0.4f) / 0.5f).coerceIn(0f, 1f)
        val fade = 1f - combined * transition
        val scale = 1f - combined * 0.25f * transition
        return fade to scale
    }

    /** 环要转到的目标位置（弧度）：当前句在 0、下一句差 180°。 */
    fun targetLineOffset(centerLineIndex: Int): Float = centerLineIndex * PI.toFloat()

    /** 下一句的入场进度（0..1）。 */
    fun upcomingEntry(timeMs: Float, lineStartMs: Float): Float {
        val lead = NEXT_LINE_ENTRY_LEAD_SEC * 1000f
        return ((timeMs - (lineStartMs - lead)) / lead).coerceIn(0f, 1f)
    }

    /** 唱完的字在环上「多转一格」的量化（诊断用）。 */
    fun roundedIndex(items: List<Item>, timeMs: Float): Int =
        fractionalActiveIndex(items, timeMs, null).roundToInt()
}
