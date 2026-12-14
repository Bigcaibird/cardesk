package com.cardesk.launcher.ui.pages

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.cardesk.launcher.core.media.FoliaCadenzaLayout
import com.cardesk.launcher.core.media.FoliaLyricCurves
import com.cardesk.launcher.core.media.FoliaLyricTiming
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * **华彩**（cadenza）歌词的 Canvas 渲染器（移植自 folia 的 `VisualizerCadenza.tsx` 逐帧合成）。
 *
 * 排版（[FoliaCadenzaLayout]）按句缓存，不每帧重算；每个落点各有一份平滑状态
 * （位置 / 旋转 / 缩放 / 正文不透明度 / 模糊 / 着色混合 / 发光），按 `waiting → passed → active`
 * 的顺序绘制，正在唱的那个词永远压在最上面。
 *
 * 时间单位：入参 **毫秒**，内部调用 [FoliaLyricCurves] 时换成秒（那边是 folia 原样）。
 */
class FoliaCadenzaRenderer {

    class Input(
        val canvas: Canvas,
        val text: String,
        val glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        val lineStartMs: Long,
        val lineEndMs: Long,
        val nowMs: Float,            // 当前播放时刻（ms，相对歌曲开头）
        val dtSec: Float,            // 本帧时长（秒）
        val clockSec: Float,         // 单调时钟（秒），用于呼吸 / 漂浮
        val centerX: Float,          // 歌词区中心（px）
        val centerY: Float,
        val viewportWidth: Float,
        val viewportHeight: Float,
        val availableWidth: Float,
        val measure: (String, Float) -> Float,  // 用给定字号量宽（px）
        val primaryColor: Int,       // 未唱 / 常态色（ARGB）
        val accentColor: Int,        // 唱到时的强调色（ARGB）
        val passedColor: Int,        // 唱完后的颜色（ARGB）
        val isChorus: Boolean,
        val audioPower: Float,       // 0..1
        val motion: Float,           // 动效强度 0..2
        val intensity: FoliaCadenzaLayout.Intensity,
        val fade: Float = 1f,        // 整体不透明度 0..1
        val exitProgress: Float = 0f, // 0..1，离场进度（按 lineExitEnd 插值 scale/blur/opacity）
    )

    /** 一个落点的平滑状态（folia: `AnimatedPlacementState`）。 */
    private class AnimatedState {
        var x: Float = 0f
        var y: Float = 0f
        var rotation: Float = 0f
        var scale: Float = 1f
        var bodyAlpha: Float = 0f
        var blur: Float = 0f
        var activeMix: Float = 0f
        var glowAlpha: Float = 0f
        var initialized: Boolean = false
    }

    /** 画字用的字体；调用方要跟 [Input.measure] 用同一套，否则量出来的宽和画出来的不一致。 */
    var typeface: Typeface? = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)

    /**
     * 正文的托底阴影（跟其它布局同一套 `CenterLyricPalette.SHADOW_*`）。
     *
     * folia 的 cadenza 压在深色背景上，不加阴影；这里压在壁纸上，
     * 白字遇到浅色壁纸会糊成一片，所以要有一层柔和的暗影托底。
     */
    var shadowRadius: Float = 0f
    var shadowDy: Float = 0f
    var shadowColor: Int = 0

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // 模糊滤镜按整像素半径缓存：一帧里同半径的词共用一份，避免反复建离屏缓冲。
    private val blurFilters = arrayOfNulls<BlurMaskFilter>(MAX_BLUR_STEPS)

    private var scene: FoliaCadenzaLayout.Scene? = null
    private var states: Array<AnimatedState>? = null
    private var glyphOffsets: Array<FloatArray>? = null
    private var fragmentIsCjk: BooleanArray? = null

    private var cachedText: String? = null
    private var cachedLineStartMs: Long = Long.MIN_VALUE
    private var cachedLineEndMs: Long = Long.MIN_VALUE
    private var cachedGlyphCount: Int = -1
    private var cachedFirstGlyphMs: Float = Float.NaN
    private var cachedLastGlyphMs: Float = Float.NaN
    private var cachedViewportWidth: Float = 0f
    private var cachedViewportHeight: Float = 0f
    private var cachedAvailableWidth: Float = 0f
    private var cachedIntensity: FoliaCadenzaLayout.Intensity? = null

    private var hints: FoliaLyricTiming.RenderHints? = null
    private var hintsLineStartMs: Long = Long.MIN_VALUE
    private var hintsLineEndMs: Long = Long.MIN_VALUE
    private var hintsLastWordEndMs: Long = Long.MIN_VALUE
    private var lastWordEndMs: Long = 0L

    private var waitingBucket = IntArray(0)
    private var passedBucket = IntArray(0)
    private var activeBucket = IntArray(0)

    init {
        bodyPaint.style = Paint.Style.FILL
        glowPaint.style = Paint.Style.FILL
        ripplePaint.style = Paint.Style.STROKE
        ripplePaint.strokeWidth = RIPPLE_STROKE_WIDTH
    }

    /** 换歌 / 布局切换时清缓存。 */
    fun reset() {
        scene = null
        states = null
        glyphOffsets = null
        fragmentIsCjk = null
        cachedText = null
        cachedLineStartMs = Long.MIN_VALUE
        cachedLineEndMs = Long.MIN_VALUE
        cachedGlyphCount = -1
        cachedFirstGlyphMs = Float.NaN
        cachedLastGlyphMs = Float.NaN
        cachedViewportWidth = 0f
        cachedViewportHeight = 0f
        cachedAvailableWidth = 0f
        cachedIntensity = null
        hints = null
        hintsLineStartMs = Long.MIN_VALUE
        hintsLineEndMs = Long.MIN_VALUE
        hintsLastWordEndMs = Long.MIN_VALUE
        lastWordEndMs = 0L
    }

    fun draw(input: Input) {
        val canvas = input.canvas
        val baseSaveCount = canvas.saveCount
        try {
            drawFrame(input)
        } catch (error: Throwable) {
            // 绘制失败不能把帧循环带崩：这一帧直接放弃，并把没退干净的 canvas 状态退回去。
            try {
                if (canvas.saveCount > baseSaveCount) canvas.restoreToCount(baseSaveCount)
            } catch (ignored: Throwable) {
                // 连回滚都失败了就没救了，交给调用方的帧循环。
            }
        }
    }

    // ------------------------------------------------------------------ 帧

    private fun drawFrame(input: Input) {
        if (input.text.isEmpty() || input.glyphs.isEmpty()) return
        if (input.viewportWidth <= 0f || input.viewportHeight <= 0f) return

        val sceneCache = ensureScene(input) ?: return
        val placements = sceneCache.placements
        val count = placements.size
        if (count == 0) return
        val stateArray = states ?: return
        val offsetArray = glyphOffsets ?: return
        val cjkFlags = fragmentIsCjk ?: return
        if (stateArray.size != count || offsetArray.size != count || cjkFlags.size != count) return

        val renderHints = ensureHints(input)
        val mode = renderHints.revealMode
        val isInstant = mode == FoliaLyricTiming.WordRevealMode.INSTANT
        val renderEndSec = renderHints.renderEndMs / 1000f
        val nowSec = input.nowMs / 1000f
        val lineStartSec = input.lineStartMs / 1000f
        val floatTime = input.clockSec

        val dt = if (input.dtSec.isFinite()) input.dtSec.coerceIn(MIN_DT, MAX_DT) else FALLBACK_DT
        val transformK = 1f - exp(-TRANSFORM_RATE * dt)
        val visualK = 1f - exp(-VISUAL_RATE * dt)
        val glowK = 1f - exp(-GLOW_RATE * dt)

        val energy = FoliaLyricCurves.clamp01(input.audioPower)
        val motionEnergy = energy * input.motion
        val isChaotic = input.intensity == FoliaCadenzaLayout.Intensity.CHAOTIC
        val passedAlpha = if (isInstant) 0f else if (isChaotic) PASSED_ALPHA_CHAOTIC else PASSED_ALPHA
        val isInterlude = FoliaCadenzaLayout.isInterludeText(input.text)

        // 整行包络：入场按 folia 的端点值插值，离场用调用方给的 exitProgress。
        val enterStart = FoliaLyricCurves.lineEnterStart(renderHints)
        val exitEnd = FoliaLyricCurves.lineExitEnd(renderHints)
        val enterSec = max(renderHints.enterMs, 1f) / 1000f
        val preEnter = min(0.1f, enterSec * 0.35f)
        val enterProgress = FoliaLyricCurves.easeOutCubic(
            FoliaLyricCurves.clamp01(
                (nowSec - (lineStartSec - preEnter)) / max(0.001f, enterSec + preEnter),
            ),
        )
        var envOpacity = FoliaLyricCurves.mix(enterStart.opacity, 1f, enterProgress)
        var envScale = FoliaLyricCurves.mix(enterStart.scale, 1f, enterProgress)
        var envBlur = FoliaLyricCurves.mix(enterStart.blur, 0f, enterProgress)
        val exitProgress = FoliaLyricCurves.clamp01(input.exitProgress)
        if (exitProgress > 0f) {
            envOpacity = FoliaLyricCurves.mix(envOpacity, exitEnd.opacity, exitProgress)
            envScale = FoliaLyricCurves.mix(envScale, exitEnd.scale, exitProgress)
            envBlur = max(envBlur, FoliaLyricCurves.mix(0f, exitEnd.blur, exitProgress))
        }
        envOpacity = FoliaLyricCurves.clamp01(envOpacity) * FoliaLyricCurves.clamp01(input.fade)
        if (envOpacity <= 0.002f) return

        // folia 的 focusY = height * 0.42；调用方给了歌词区中心就用它，没给（<= 0）按原样取 42%。
        val focusBase = if (input.centerY > 0f) input.centerY else input.viewportHeight * FOCUS_LINE
        val focusY = focusBase + sin(floatTime * 2.3f) * (3f + motionEnergy * 8f)

        if (waitingBucket.size < count) {
            waitingBucket = IntArray(count)
            passedBucket = IntArray(count)
            activeBucket = IntArray(count)
        }
        var waitingCount = 0
        var passedCount = 0
        var activeCount = 0
        for (i in 0 until count) {
            val fragment = placements[i].fragment
            val status = FoliaLyricCurves.wordStatus(
                nowSec,
                mode,
                fragment.startMs / 1000f,
                fragment.endMs / 1000f,
                renderEndSec,
            )
            when (status) {
                FoliaLyricCurves.WordStatus.WAITING -> {
                    waitingBucket[waitingCount] = i
                    waitingCount += 1
                }
                FoliaLyricCurves.WordStatus.PASSED -> {
                    passedBucket[passedCount] = i
                    passedCount += 1
                }
                FoliaLyricCurves.WordStatus.ACTIVE -> {
                    activeBucket[activeCount] = i
                    activeCount += 1
                }
            }
        }

        bodyPaint.typeface = typeface
        glowPaint.typeface = typeface
        bodyPaint.textSize = sceneCache.fontPx
        glowPaint.textSize = sceneCache.fontPx

        val canvas = input.canvas
        canvas.save()
        // 整行的缩放绕「焦点线」转（folia: transformOrigin 50% 42%）。
        canvas.translate(input.centerX, focusY)
        canvas.scale(envScale, envScale)
        canvas.translate(-input.centerX, -focusY)

        var placementIndex = -1
        for (order in 0..2) {
            val bucket: IntArray
            val bucketCount: Int
            val status: FoliaLyricCurves.WordStatus
            when (order) {
                0 -> {
                    bucket = waitingBucket
                    bucketCount = waitingCount
                    status = FoliaLyricCurves.WordStatus.WAITING
                }
                1 -> {
                    bucket = passedBucket
                    bucketCount = passedCount
                    status = FoliaLyricCurves.WordStatus.PASSED
                }
                else -> {
                    bucket = activeBucket
                    bucketCount = activeCount
                    status = FoliaLyricCurves.WordStatus.ACTIVE
                }
            }

            for (k in 0 until bucketCount) {
                placementIndex += 1
                val index = bucket[k]
                val placement = placements[index]
                val fragment = placement.fragment
                val state = stateArray[index]
                val wordStartSec = fragment.startMs / 1000f
                val wordEndSec = fragment.endMs / 1000f

                val progress = FoliaLyricCurves.wordProgress(nowSec, mode, wordStartSec, wordEndSec)
                val pulse = if (status == FoliaLyricCurves.WordStatus.ACTIVE && !isInstant) {
                    1f + sin(floatTime * PULSE_FREQUENCY + wordStartSec * 5f) * 0.04f * input.motion
                } else {
                    1f
                }
                val driftProgress = if (isInstant) {
                    0f
                } else {
                    FoliaLyricCurves.passedDrift(nowSec, wordEndSec)
                }
                val targetScale = when (status) {
                    FoliaLyricCurves.WordStatus.WAITING ->
                        if (isInstant) placement.scale else max(placement.scale * 0.5f, 0.5f)
                    FoliaLyricCurves.WordStatus.ACTIVE ->
                        if (isInstant) placement.scale else placement.scale * 1.3f * pulse
                    FoliaLyricCurves.WordStatus.PASSED -> placement.scale
                }
                val targetRotation = when (status) {
                    FoliaLyricCurves.WordStatus.WAITING ->
                        if (isInstant) placement.rotate else placement.rotate + 20f
                    FoliaLyricCurves.WordStatus.PASSED ->
                        if (isInstant) {
                            placement.rotate
                        } else {
                            placement.rotate + placement.passedRotate * driftProgress
                        }
                    FoliaLyricCurves.WordStatus.ACTIVE -> placement.rotate
                }
                val localFloatX = sin(floatTime * 1.2f + placementIndex * 0.6f) * motionEnergy * 4f
                val localFloatY = cos(floatTime * 1.5f + placementIndex * 0.4f) * motionEnergy * 2.5f
                val passedDriftX = if (status == FoliaLyricCurves.WordStatus.PASSED) {
                    placement.passedDriftX * driftProgress
                } else {
                    0f
                }
                val passedDriftY = if (status == FoliaLyricCurves.WordStatus.PASSED) {
                    placement.passedDriftY * driftProgress
                } else {
                    0f
                }
                // Placement 的 x / y 是包围盒中心；folia 的 drawX 是左边缘、drawY 是基线。
                val leftOfCenter = placement.x - placement.baseWidth / 2f
                val baselineOfCenter = placement.y + placement.height * 0.46f
                val targetX = input.centerX + leftOfCenter + localFloatX + passedDriftX
                val targetY = focusY + baselineOfCenter + localFloatY + passedDriftY
                val targetBodyAlpha = when (status) {
                    FoliaLyricCurves.WordStatus.WAITING -> 0f
                    FoliaLyricCurves.WordStatus.ACTIVE -> 1f
                    FoliaLyricCurves.WordStatus.PASSED -> passedAlpha
                }
                val targetBlur = if (status == FoliaLyricCurves.WordStatus.WAITING && !isInstant) {
                    WAITING_BLUR
                } else {
                    0f
                }
                val targetActiveMix = FoliaLyricCurves.bodyMix(
                    nowSec,
                    mode,
                    wordStartSec,
                    wordEndSec,
                    renderEndSec,
                )
                val targetGlowAlpha = FoliaLyricCurves.glowEnvelope(
                    nowSec,
                    mode,
                    wordStartSec,
                    wordEndSec,
                    renderEndSec,
                )

                if (!state.initialized) {
                    state.initialized = true
                    val asActive = isInstant && nowSec >= wordStartSec
                    state.x = input.centerX + leftOfCenter
                    state.y = focusY + baselineOfCenter
                    state.rotation = if (asActive) targetRotation else targetRotation + 16f
                    state.scale = if (asActive) targetScale else max(placement.scale * 0.5f, 0.5f)
                    state.bodyAlpha = if (asActive) targetBodyAlpha else 0f
                    state.blur = if (asActive) targetBlur else WAITING_BLUR
                    state.activeMix = if (asActive) targetActiveMix else 0f
                    state.glowAlpha = if (asActive) targetGlowAlpha else 0f
                }

                state.x = FoliaLyricCurves.mix(state.x, targetX, transformK)
                state.y = FoliaLyricCurves.mix(state.y, targetY, transformK)
                state.rotation = FoliaLyricCurves.mix(state.rotation, targetRotation, transformK)
                state.scale = FoliaLyricCurves.mix(state.scale, targetScale, transformK)
                state.bodyAlpha = FoliaLyricCurves.mix(state.bodyAlpha, targetBodyAlpha, visualK)
                state.blur = FoliaLyricCurves.mix(state.blur, targetBlur, visualK)
                state.activeMix = FoliaLyricCurves.mix(state.activeMix, targetActiveMix, visualK)
                state.glowAlpha = FoliaLyricCurves.mix(state.glowAlpha, targetGlowAlpha, glowK)

                if (state.bodyAlpha < 0.015f && state.glowAlpha < 0.015f) continue
                if (state.scale <= 0.001f) continue

                val drawX = state.x
                val drawBaselineY = state.y
                val textWidth = placement.baseWidth
                val boxHeight = placement.height
                val visualWidth = textWidth * state.scale
                val visualHeight = boxHeight * state.scale
                val highlightHeight = if (status == FoliaLyricCurves.WordStatus.ACTIVE) {
                    visualHeight * 1.08f
                } else {
                    visualHeight
                }
                val scaledLeft = drawX - (visualWidth - textWidth) / 2f

                if (status == FoliaLyricCurves.WordStatus.ACTIVE && !isInterlude && input.isChorus) {
                    val rippleRadius = max(visualWidth, highlightHeight) * (0.55f + progress * 0.45f)
                    ripplePaint.color = input.accentColor
                    ripplePaint.alpha = toAlpha(0.45f * (1f - progress) * state.bodyAlpha * envOpacity)
                    canvas.drawCircle(
                        scaledLeft + visualWidth / 2f,
                        drawBaselineY - visualHeight * 0.42f,
                        rippleRadius,
                        ripplePaint,
                    )
                }

                val anchorX = drawX + textWidth / 2f
                val anchorY = drawBaselineY - boxHeight * 0.42f
                val textX = -textWidth / 2f
                val textY = boxHeight * 0.42f

                val bodyColor = if (status == FoliaLyricCurves.WordStatus.PASSED) {
                    input.passedColor
                } else {
                    mixColors(input.primaryColor, input.accentColor, state.activeMix)
                }
                val bodyBlur = blurFilter(state.blur + envBlur)

                canvas.save()
                canvas.translate(anchorX, anchorY)
                canvas.rotate(state.rotation)
                canvas.scale(state.scale, state.scale)

                // 发光：folia 用三层 40px 的 text-shadow 叠出来，这里合并成一次模糊绘制
                // （三层同半径，叠起来等价于 alpha 1-(1-a1)(1-a2)(1-a3)），省掉两次离屏模糊。
                val glowScale = 1f + energy * 0.22f
                val glowBlur = blurFilter(GLOW_RADIUS * glowScale + state.blur + envBlur)
                val splitGlow = mode == FoliaLyricTiming.WordRevealMode.NORMAL &&
                    !cjkFlags[index] &&
                    fragment.glyphs.size > 1
                if (splitGlow) {
                    val offsets = offsetArray[index]
                    for (glyphIndex in fragment.glyphs.indices) {
                        val glyph = fragment.glyphs[glyphIndex]
                        val intensity = FoliaLyricCurves.charGlow(
                            nowSec,
                            glyph.startMs / 1000f,
                            glyph.endMs / 1000f,
                            wordEndSec,
                        ) * FoliaLyricCurves.clamp01(state.glowAlpha) * GLOW_INTENSITY
                        if (intensity <= 0.01f) continue
                        glowPaint.color = input.accentColor
                        glowPaint.maskFilter = glowBlur
                        glowPaint.alpha = toAlpha(glowAlphaOf(intensity) * envOpacity)
                        val offsetX = if (glyphIndex < offsets.size) offsets[glyphIndex] else 0f
                        canvas.drawText(glyph.text, textX + offsetX, textY, glowPaint)
                    }
                } else {
                    val intensity = targetGlowAlpha *
                        FoliaLyricCurves.clamp01(state.glowAlpha) * GLOW_INTENSITY
                    if (intensity > 0.01f) {
                        glowPaint.color = input.accentColor
                        glowPaint.maskFilter = glowBlur
                        glowPaint.alpha = toAlpha(glowAlphaOf(intensity) * envOpacity)
                        canvas.drawText(fragment.text, textX, textY, glowPaint)
                    }
                }

                bodyPaint.color = bodyColor
                bodyPaint.maskFilter = bodyBlur
                bodyPaint.alpha = toAlpha(state.bodyAlpha * envOpacity)
                if (shadowRadius > 0f) {
                    bodyPaint.setShadowLayer(shadowRadius, 0f, shadowDy, shadowColor)
                } else {
                    bodyPaint.clearShadowLayer()
                }
                canvas.drawText(fragment.text, textX, textY, bodyPaint)

                canvas.restore()
            }
        }

        canvas.restore()
    }

    // ------------------------------------------------------------------ 缓存

    private fun ensureScene(input: Input): FoliaCadenzaLayout.Scene? {
        val cached = scene
        if (cached != null && !needsRebuild(input)) return cached

        val fontPx = FoliaCadenzaLayout.chooseFontPx(input.viewportWidth, input.viewportHeight, input.text)
        val isCjk = FoliaCadenzaLayout.isCjkText(input.text)
        val lineHeight = FoliaCadenzaLayout.lineHeightFor(fontPx, isCjk)
        val maxWidth = FoliaCadenzaLayout.maxWidthFor(
            input.viewportWidth,
            input.viewportHeight,
            input.text,
            input.availableWidth,
        )
        val built = FoliaCadenzaLayout.layout(
            text = input.text,
            glyphs = input.glyphs,
            fontPx = fontPx,
            lineHeight = lineHeight,
            maxWidth = maxWidth,
            measure = input.measure,
            seed = FoliaCadenzaLayout.seedFor(input.lineStartMs),
            intensity = input.intensity,
            isInterlude = FoliaCadenzaLayout.isInterludeText(input.text),
        )

        val placements = built.placements
        val offsets = Array(placements.size) { index ->
            measureGlyphOffsets(placements[index], fontPx, input.measure)
        }
        val cjkFlags = BooleanArray(placements.size) { index ->
            FoliaCadenzaLayout.isCjkText(placements[index].fragment.text)
        }

        scene = built
        states = Array(placements.size) { AnimatedState() }
        glyphOffsets = offsets
        fragmentIsCjk = cjkFlags

        cachedText = input.text
        cachedLineStartMs = input.lineStartMs
        cachedLineEndMs = input.lineEndMs
        cachedGlyphCount = input.glyphs.size
        cachedFirstGlyphMs = input.glyphs.first().startMs
        cachedLastGlyphMs = input.glyphs.last().endMs
        cachedViewportWidth = input.viewportWidth
        cachedViewportHeight = input.viewportHeight
        cachedAvailableWidth = input.availableWidth
        cachedIntensity = input.intensity

        var lastWordEnd = Float.NEGATIVE_INFINITY
        for (glyph in input.glyphs) {
            if (glyph.wordIndex >= 0 && glyph.endMs > lastWordEnd) lastWordEnd = glyph.endMs
        }
        lastWordEndMs = if (lastWordEnd.isFinite()) lastWordEnd.toLong() else input.lineEndMs

        hints = null
        return built
    }

    private fun needsRebuild(input: Input): Boolean {
        if (cachedText != input.text) return true
        if (cachedLineStartMs != input.lineStartMs) return true
        if (cachedLineEndMs != input.lineEndMs) return true
        if (cachedGlyphCount != input.glyphs.size) return true
        if (cachedFirstGlyphMs != input.glyphs.first().startMs) return true
        if (cachedLastGlyphMs != input.glyphs.last().endMs) return true
        if (cachedViewportWidth != input.viewportWidth) return true
        if (cachedViewportHeight != input.viewportHeight) return true
        if (cachedAvailableWidth != input.availableWidth) return true
        if (cachedIntensity != input.intensity) return true
        return false
    }

    private fun ensureHints(input: Input): FoliaLyricTiming.RenderHints {
        val cached = hints
        if (cached != null &&
            hintsLineStartMs == input.lineStartMs &&
            hintsLineEndMs == input.lineEndMs &&
            hintsLastWordEndMs == lastWordEndMs
        ) {
            return cached
        }
        val next = FoliaLyricTiming.buildHints(input.lineStartMs, input.lineEndMs, lastWordEndMs)
        hints = next
        hintsLineStartMs = input.lineStartMs
        hintsLineEndMs = input.lineEndMs
        hintsLastWordEndMs = lastWordEndMs
        return next
    }

    /** 逐字发光要用：片段内每个字素相对片段左端的 x（按前缀累加量一次，不每帧量）。 */
    private fun measureGlyphOffsets(
        placement: FoliaCadenzaLayout.Placement,
        fontPx: Float,
        measure: (String, Float) -> Float,
    ): FloatArray {
        val glyphs = placement.fragment.glyphs
        val offsets = FloatArray(glyphs.size)
        val builder = StringBuilder()
        for (i in glyphs.indices) {
            offsets[i] = measure(builder.toString(), fontPx)
            builder.append(glyphs[i].text)
        }
        return offsets
    }

    // ------------------------------------------------------------------ 绘制辅助

    /** 模糊滤镜（按整像素半径缓存；半径 <= 0 返回 null，即不模糊）。 */
    private fun blurFilter(radius: Float): BlurMaskFilter? {
        val quantized = FoliaLyricTiming.quantizeBlur(radius).toInt()
        if (quantized <= 0) return null
        val index = quantized.coerceAtMost(MAX_BLUR_STEPS - 1)
        var filter = blurFilters[index]
        if (filter == null) {
            filter = BlurMaskFilter(index.toFloat(), BlurMaskFilter.Blur.NORMAL)
            blurFilters[index] = filter
        }
        return filter
    }

    /** folia 的三层 text-shadow 叠起来的等效不透明度。 */
    private fun glowAlphaOf(intensity: Float): Float {
        val glow = intensity.coerceIn(0f, 1.6f)
        val a1 = min(0.98f, glow)
        val a2 = min(0.92f, glow * 0.92f)
        val a3 = min(0.35f, glow * 0.26f)
        return 1f - (1f - a1) * (1f - a2) * (1f - a3)
    }

    private fun toAlpha(value: Float): Int =
        (FoliaLyricCurves.clamp01(value) * 255f).roundToInt()

    private fun mixColors(from: Int, to: Int, amount: Float): Int {
        val t = FoliaLyricCurves.clamp01(amount)
        val a = mixChannel(Color.alpha(from), Color.alpha(to), t)
        val r = mixChannel(Color.red(from), Color.red(to), t)
        val g = mixChannel(Color.green(from), Color.green(to), t)
        val b = mixChannel(Color.blue(from), Color.blue(to), t)
        return Color.argb(a, r, g, b)
    }

    private fun mixChannel(from: Int, to: Int, amount: Float): Int =
        (from + (to - from) * amount).roundToInt().coerceIn(0, 255)

    private companion object {
        /** folia: `dt` 夹在 1/240 ~ 0.05 秒之间。 */
        const val MIN_DT = 1f / 240f
        const val MAX_DT = 0.05f

        /** dtSec 非法（NaN / 无穷）时的兜底帧时长（folia 首帧也是 1/60）。 */
        const val FALLBACK_DT = 1f / 60f

        /** 指数平滑的三档速率（folia: transform / visual / glow）。 */
        const val TRANSFORM_RATE = 11f
        const val VISUAL_RATE = 14f
        const val GLOW_RATE = 16f

        /** 唱完的词留多少（folia: 0.82，chaotic 0.9）。 */
        const val PASSED_ALPHA = 0.82f
        const val PASSED_ALPHA_CHAOTIC = 0.9f

        /** 没唱到的词糊多少（folia: 10px）。 */
        const val WAITING_BLUR = 10f

        /** active 脉冲频率（folia: ACTIVE_PULSE_FREQUENCY）。 */
        const val PULSE_FREQUENCY = 10f

        /** 焦点线（folia: `focusY = height * 0.42`）。 */
        const val FOCUS_LINE = 0.42f

        /** 发光半径（folia: text-shadow 的 40px 模糊）。 */
        const val GLOW_RADIUS = 40f

        /** 发光强度（folia: `DEFAULT_CADENZA_TUNING.glowIntensity`）。 */
        const val GLOW_INTENSITY = 1f

        const val RIPPLE_STROKE_WIDTH = 1.2f

        /** 模糊滤镜缓存的档位数（40px 发光 + 10px waiting + 20px 离场，量化后够用）。 */
        const val MAX_BLUR_STEPS = 96
    }
}
