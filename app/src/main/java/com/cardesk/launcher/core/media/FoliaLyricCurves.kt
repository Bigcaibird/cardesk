package com.cardesk.launcher.core.media

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * 歌词动效的**曲线层**（移植自 folia 的 cadenzaEnvelopes / glowWordTiming / wordGlow / fumeMath / sonnetMotion / tilt）。
 *
 * 与 [FoliaLyricTiming] 的分工：那边管**什么时候**（时间轴），这边管**多强**（包络与缓动）。
 * 全部是纯计算，绘制在 `ui/pages/ScenePage.kt`。
 *
 * 时间单位统一用**秒**（folia 原样），调用方自己从 ms 换算。
 */
object FoliaLyricCurves {

    fun clamp01(value: Float): Float = value.coerceIn(0f, 1f)

    fun mix(from: Float, to: Float, amount: Float): Float = from + (to - from) * amount

    fun easeOutCubic(value: Float): Float {
        val n = clamp01(value)
        return 1f - (1f - n).pow(3)
    }

    fun easeInCubic(value: Float): Float = clamp01(value).pow(3)

    fun easeInOutQuad(value: Float): Float {
        val n = clamp01(value)
        return if (n < 0.5f) 2f * n * n else 1f - (-2f * n + 2f).pow(2) / 2f
    }

    fun easeInOutCubic(value: Float): Float {
        val n = clamp01(value)
        return if (n < 0.5f) 4f * n * n * n else 1f - (-2f * n + 2f).pow(3) / 2f
    }

    // ------------------------------------------------------------------ 逐词揭示档位

    /** 词在开口前多久就算「激活」（folia: resolveGlowWordRenderProfile 的 wordLookahead）。 */
    fun wordLookaheadSec(mode: FoliaLyricTiming.WordRevealMode): Float = when (mode) {
        FoliaLyricTiming.WordRevealMode.INSTANT -> 0.03f
        FoliaLyricTiming.WordRevealMode.FAST -> 0.08f
        FoliaLyricTiming.WordRevealMode.NORMAL -> 0.15f
    }

    /** 发光半径（folia: wordGlow 的 glowRadii，text-shadow 的内 / 外半径，px）。 */
    fun glowRadii(mode: FoliaLyricTiming.WordRevealMode): Pair<Float, Float> = when (mode) {
        FoliaLyricTiming.WordRevealMode.INSTANT -> 14f to 24f
        FoliaLyricTiming.WordRevealMode.FAST -> 18f to 32f
        FoliaLyricTiming.WordRevealMode.NORMAL -> 20f to 40f
    }

    /**
     * 发光半径相对「正常档」的缩放。
     *
     * folia 的半径是绝对 px；我们是相对字号的两层 sigma，
     * 所以只取**比例**（14/20、18/20、24/40），保住已调好的观感。
     */
    fun glowSigmaScale(mode: FoliaLyricTiming.WordRevealMode): Pair<Float, Float> = when (mode) {
        FoliaLyricTiming.WordRevealMode.INSTANT -> 0.7f to 0.6f
        FoliaLyricTiming.WordRevealMode.FAST -> 0.9f to 0.8f
        FoliaLyricTiming.WordRevealMode.NORMAL -> 1f to 1f
    }

    // ------------------------------------------------------------------ cadenza：逐词 / 逐字

    enum class WordStatus { WAITING, ACTIVE, PASSED }

    /** 词的三态（folia: getWordStatus）。极短行整行一口气算激活到行渲染结束。 */
    fun wordStatus(
        timeSec: Float,
        mode: FoliaLyricTiming.WordRevealMode,
        wordStartSec: Float,
        wordEndSec: Float,
        lineRenderEndSec: Float,
    ): WordStatus {
        val activeEnd = if (mode == FoliaLyricTiming.WordRevealMode.INSTANT) {
            lineRenderEndSec
        } else {
            wordEndSec
        }
        val lookahead = when (mode) {
            FoliaLyricTiming.WordRevealMode.FAST -> 0.045f
            FoliaLyricTiming.WordRevealMode.INSTANT -> 0f
            FoliaLyricTiming.WordRevealMode.NORMAL -> 0.18f
        }
        return when {
            timeSec >= wordStartSec - lookahead && timeSec <= activeEnd -> WordStatus.ACTIVE
            timeSec > activeEnd -> WordStatus.PASSED
            else -> WordStatus.WAITING
        }
    }

    /** 词内进度（folia: getWordProgress）；极短行只有 0 / 1。 */
    fun wordProgress(
        timeSec: Float,
        mode: FoliaLyricTiming.WordRevealMode,
        wordStartSec: Float,
        wordEndSec: Float,
    ): Float {
        if (mode == FoliaLyricTiming.WordRevealMode.INSTANT) {
            return if (timeSec < wordStartSec) 0f else 1f
        }
        val minDuration = if (mode == FoliaLyricTiming.WordRevealMode.FAST) 0.045f else 0.01f
        val duration = max(wordEndSec - wordStartSec, minDuration)
        return clamp01((timeSec - wordStartSec) / duration)
    }

    /** 0 → 1 → 0 的关键帧发光：前 30% 冲到峰值，之后线性回落到 0（folia: getClassicKeyframedGlow）。 */
    fun keyframedGlow(progress: Float): Float {
        if (progress <= 0f || progress >= 1f) return 0f
        if (progress < 0.3f) return easeOutCubic(progress / 0.3f)
        return 1f - clamp01((progress - 0.3f) / 0.7f)
    }

    /** 词级发光包络（folia: getClassicGlowEnvelope）。 */
    fun glowEnvelope(
        timeSec: Float,
        mode: FoliaLyricTiming.WordRevealMode,
        wordStartSec: Float,
        wordEndSec: Float,
        lineRenderEndSec: Float,
    ): Float {
        if (mode == FoliaLyricTiming.WordRevealMode.INSTANT) {
            if (timeSec < wordStartSec || timeSec > lineRenderEndSec) return 0f
            return keyframedGlow(clamp01((timeSec - wordStartSec) / 0.067f))
        }
        if (mode == FoliaLyricTiming.WordRevealMode.FAST) {
            val duration = max(wordEndSec - wordStartSec, 0.045f)
            if (timeSec < wordStartSec) return 0f
            if (timeSec <= wordEndSec) {
                val progress = clamp01((timeSec - wordStartSec) / duration)
                return when {
                    progress < 0.14f -> easeOutCubic(progress / 0.14f)
                    progress < 0.82f -> 1f
                    else -> mix(1f, 0.92f, (progress - 0.82f) / 0.18f)
                }
            }
            val fadeOut = clamp01((timeSec - wordEndSec) / 0.14f)
            return (1f - fadeOut).pow(2)
        }
        val duration = max(wordEndSec - wordStartSec, 0.1f)
        if (timeSec < wordStartSec) return 0f
        if (timeSec <= wordEndSec) {
            val progress = clamp01((timeSec - wordStartSec) / duration)
            return when {
                progress < 0.18f -> easeOutCubic(progress / 0.18f)
                progress < 0.9f -> 1f
                else -> mix(1f, 0.9f, (progress - 0.9f) / 0.1f)
            }
        }
        val fadeOut = clamp01((timeSec - wordEndSec) / 0.9f)
        return 0.9f * (1f - fadeOut).pow(2)
    }

    /**
     * 逐**字**发光包络（folia: getClassicCharGlow）。
     *
     * 每个字的发光拉长到「自己时长的 6 倍」—— 峰值来得早、拖得久，
     * 整句唱下来是一片扫过去的光，而不是每个字闪一下。
     * 词唱完后按 0.9s 平方衰减收掉。
     */
    fun charGlow(
        timeSec: Float,
        charStartSec: Float,
        charEndSec: Float,
        wordEndSec: Float,
    ): Float {
        val charDuration = max(charEndSec - charStartSec, 0.001f)
        val elapsed = timeSec - charStartSec
        val active = if (elapsed <= 0f) 0f else keyframedGlow(elapsed / (charDuration * 6f))
        if (timeSec <= wordEndSec) return active
        val fadeOut = (1f - clamp01((timeSec - wordEndSec) / 0.9f)).pow(2)
        return active * fadeOut
    }

    /** 正文的着色混合（folia: getClassicBodyMix）：词内 = 进度，词后按档位淡回。 */
    fun bodyMix(
        timeSec: Float,
        mode: FoliaLyricTiming.WordRevealMode,
        wordStartSec: Float,
        wordEndSec: Float,
        lineRenderEndSec: Float,
    ): Float {
        if (mode == FoliaLyricTiming.WordRevealMode.INSTANT) {
            if (timeSec < wordStartSec) return 0f
            return if (timeSec <= lineRenderEndSec) 1f else 0f
        }
        if (timeSec < wordStartSec) return 0f
        if (timeSec <= wordEndSec) return wordProgress(timeSec, mode, wordStartSec, wordEndSec)
        val fadeOut = clamp01(
            (timeSec - wordEndSec) / if (mode == FoliaLyricTiming.WordRevealMode.FAST) 0.12f else 0.8f,
        )
        return 1f - fadeOut
    }

    /** 唱完后的缓慢漂移（folia: getClassicPassedDrift）：5 秒内从 0 走到 1。 */
    fun passedDrift(timeSec: Float, wordEndSec: Float): Float {
        if (timeSec <= wordEndSec) return 0f
        return easeInOutQuad(clamp01((timeSec - wordEndSec) / 5f))
    }

    // ------------------------------------------------------------------ cadenza：整行包络

    data class LineEnvelope(val opacity: Float, val scale: Float, val blur: Float)

    /**
     * 整行入场 / 离场的三个量（folia: getClassicLineEnvelope）。
     *
     * 注意 folia 这套是**按播放时间**算的（要每句自己的 startTime / lastWordEnd）。
     * 我们的 track 是「换行驱动」的（句子离开窗口才开始淡出），所以只取它的**端点值**，
     * 动态交给弹簧与淡入淡出 —— 三个档位的起止姿态照搬。
     */
    fun lineEnterStart(hints: FoliaLyricTiming.RenderHints): LineEnvelope = when (hints.transitionMode) {
        FoliaLyricTiming.LineTransitionMode.NONE -> LineEnvelope(1f, 1f, 0f)
        FoliaLyricTiming.LineTransitionMode.FAST -> LineEnvelope(0.65f, 0.96f, 4f)
        FoliaLyricTiming.LineTransitionMode.NORMAL -> LineEnvelope(0f, 0.9f, 10f)
    }

    fun lineExitEnd(hints: FoliaLyricTiming.RenderHints): LineEnvelope = when (hints.transitionMode) {
        FoliaLyricTiming.LineTransitionMode.NONE -> LineEnvelope(0f, 1.02f, 6f)
        FoliaLyricTiming.LineTransitionMode.FAST -> LineEnvelope(0f, 1.04f, 10f)
        FoliaLyricTiming.LineTransitionMode.NORMAL -> LineEnvelope(0f, 1.1f, 20f)
    }

    // ------------------------------------------------------------------ fume：延迟发光与确定性随机

    /** 延迟发光包络（folia: resolveDelayedGlowEnvelope）：峰值在 [peakProgress]，之前缓出、之后缓入。 */
    fun delayedGlowEnvelope(progress: Float, peakProgress: Float = 0.8f): Float {
        val normalized = clamp01(progress)
        val peak = peakProgress.coerceIn(0.05f, 0.95f)
        return if (normalized <= peak) {
            easeOutCubic(normalized / peak)
        } else {
            1f - easeInCubic((normalized - peak) / (1f - peak))
        }
    }

    /** FNV-1a（folia: hashString）。同一句歌词每次算出同一个抖动值，不会闪。 */
    fun hashString(input: String): Long {
        var hash = -2128831035 // 2166136261 的有符号形式
        for (ch in input) {
            hash = hash xor ch.code
            hash *= 16777619
        }
        return hash.toLong() and 0xFFFFFFFFL
    }

    /** 0..1 的确定性随机（folia: seeded）。 */
    fun seeded(seed: String): Float = (hashString(seed) % 10000L) / 10000f

    // ------------------------------------------------------------------ sonnet：高张力缓动

    private fun cubicCoordinate(p1: Float, p2: Float, t: Float): Float {
        val inverse = 1f - t
        return 3f * inverse * inverse * t * p1 + 3f * inverse * t * t * p2 + t * t * t
    }

    /** CSS 风格的 cubic-bezier：先解 x 曲线再取 y（folia: resolveCubicBezier，12 次二分）。 */
    fun cubicBezier(x1: Float, y1: Float, x2: Float, y2: Float, value: Float): Float {
        val target = clamp01(value)
        if (target == 0f || target == 1f) return target
        var low = 0f
        var high = 1f
        var parameter = target
        repeat(12) {
            if (cubicCoordinate(x1, x2, parameter) < target) low = parameter else high = parameter
            parameter = (low + high) / 2f
        }
        return cubicCoordinate(y1, y2, parameter)
    }

    fun easeSonnetInOut(value: Float): Float = cubicBezier(0.65f, 0f, 0.35f, 1f, value)

    fun easeSonnetEnter(value: Float): Float = cubicBezier(0.22f, 1f, 0.36f, 1f, value)

    fun easeSonnetExpoOut(value: Float): Float =
        if (value == 1f) 1f else 1f - 2f.pow(-10f * value)

    fun easeSonnetElasticOut(value: Float): Float {
        val p = 0.3f
        return 2f.pow(-10f * value) * sin((value - p / 4f) * (2f * Math.PI.toFloat()) / p) + 1f
    }

    // ------------------------------------------------------------------ tilt：逐字脉冲

    /**
     * 逐字脉冲强度（folia: getCharPulseIntensity）。
     *
     * 演唱中走一个 sin 包络（0 → 1 → 0），唱完后慢慢爬到 0.25 的余温并停在那里 ——
     * 已唱的字不会「啪」地回到 0，整句会有一点点余震。
     */
    fun charPulseIntensity(timeSec: Float, startSec: Float, endSec: Float): Float {
        val rawDuration = max(endSec - startSec, 0.05f)
        val duration = min(max(rawDuration, 0.2f), 0.9f)
        val elapsed = timeSec - startSec
        if (elapsed < 0f) return 0f
        if (elapsed <= duration) return sin(elapsed / duration * Math.PI.toFloat())
        val afterElapsed = elapsed - duration
        val afterglowRamp = duration * 1.2f
        if (afterElapsed >= afterglowRamp) return 0.25f
        return 0.25f * (afterElapsed / afterglowRamp)
    }
}
