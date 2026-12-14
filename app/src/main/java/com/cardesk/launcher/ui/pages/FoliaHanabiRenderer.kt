package com.cardesk.launcher.ui.pages

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import com.cardesk.launcher.core.media.FoliaHanabiFx
import com.cardesk.launcher.core.media.FoliaHanabiLayout
import com.cardesk.launcher.core.media.FoliaLyricCurves
import com.cardesk.launcher.core.media.FoliaLyricTiming
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * **花火**歌词文字层的 Canvas 渲染（移植自 folia 的 `hanabi/text/lyricText.ts`）。
 *
 * 排版（[FoliaHanabiLayout]）与姿态（[FoliaHanabiFx]）都是纯计算；这里只负责把它们画出来：
 * 硬阴影 / 描边 / 光晕 / 特效层（split、rgbSplit、blur 重影）/ 正文 / 光标与下划线，
 * 以及压在文字下层的字底色块。
 *
 * 排版结果、按字 rig、时间表都按「文本 + 行起点 + 文字区尺寸 + 字号」缓存，
 * 每帧只做求值与绘制，不重新排版。
 */
class FoliaHanabiRenderer {

    class Input(
        val canvas: Canvas,
        val text: String,
        val glyphs: List<FoliaLyricTiming.GraphemeTiming>,
        val lineStartMs: Long,
        val lineEndMs: Long,
        val nowMs: Float,
        val clockSec: Float,
        val centerX: Float,
        val centerY: Float,
        val regionWidth: Float,
        val regionHeight: Float,
        val measureEm: (String) -> Float,
        val tintColor: Int,
        val sungColor: Int,
        val flashColor: Int,
        val shadowColor: Int,
        val outlineColor: Int,
        val blockColor: Int,
        val motion: Float,
        val fade: Float = 1f,
        /** 下一句的开始时刻（ms）；用来让这一句留到下一句进场前再退场。 */
        val nextLineStartMs: Long? = null,
    )

    /** 一个配方（folia 的 TextSpec，只取用到的字段）。 */
    private class Recipe(
        val layout: FoliaHanabiLayout.Layout,
        val block: FoliaHanabiLayout.BlockStyle,
        val enter: FoliaHanabiFx.Enter,
        val sing: FoliaHanabiFx.Sing,
        val exit: FoliaHanabiFx.Exit,
        val heroSize: Float,
        val emphasis: Float,
        val tilt: Float,
        val staggerSec: Float,
        val outline: Boolean,
        val hardShadow: Boolean,
    )

    /** 一条下划线（按「同一行同一个词」分组）。 */
    private class Underline(
        val members: IntArray,
        val x: Float,
        val y: Float,
        val angle: Float,
        val length: Float,
        val thick: Float,
        val fromMs: Float,
        val toMs: Float,
    )

    /** 一个色块的入场 / 退场时刻与上下文。 */
    private class BlockTime(
        val enterStartMs: Float,
        val enterDurationMs: Float,
        val exitStartMs: Float,
        val exitEndMs: Float,
        val rig: FoliaHanabiFx.Rig,
    )

    // ─── 固定的 3 个配方（按行种子轮换）───
    private val recipes = arrayOf(
        Recipe(
            layout = FoliaHanabiLayout.Layout.ARC,
            block = FoliaHanabiLayout.BlockStyle.NONE,
            enter = FoliaHanabiFx.Enter.WAVE,
            sing = FoliaHanabiFx.Sing.FLASH,
            exit = FoliaHanabiFx.Exit.ASCEND,
            heroSize = 0.09f,
            emphasis = 0.45f,
            tilt = 0f,
            staggerSec = 0.045f,
            outline = true,
            hardShadow = true,
        ),
        Recipe(
            layout = FoliaHanabiLayout.Layout.STAGGER,
            block = FoliaHanabiLayout.BlockStyle.PILL,
            enter = FoliaHanabiFx.Enter.RISE,
            sing = FoliaHanabiFx.Sing.JUMP,
            exit = FoliaHanabiFx.Exit.ASCEND,
            heroSize = 0.095f,
            emphasis = 0.45f,
            tilt = 0f,
            staggerSec = 0.045f,
            outline = false,
            hardShadow = true,
        ),
        Recipe(
            layout = FoliaHanabiLayout.Layout.DIAGONAL,
            block = FoliaHanabiLayout.BlockStyle.SLANT,
            enter = FoliaHanabiFx.Enter.WIPE,
            sing = FoliaHanabiFx.Sing.UNDERLINE,
            exit = FoliaHanabiFx.Exit.SLIDE,
            heroSize = 0.09f,
            emphasis = 0.4f,
            tilt = -0.14f,
            staggerSec = 0.04f,
            outline = false,
            hardShadow = true,
        ),
    )

    // ─── Paint / 临时对象（复用，不每帧分配）───
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fxPaintA = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fxPaintB = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blockPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val additive = PorterDuffXfermode(PorterDuff.Mode.ADD)
    private val fontMetrics = Paint.FontMetrics()

    private val shadowPose = FoliaHanabiFx.Pose()
    private val shadowSing = FoliaHanabiFx.SingPose()
    private val blockPose = FoliaHanabiFx.Pose()

    private val path = Path()

    // ─── 缓存 ───
    private var cachedText: String? = null
    private var cachedLineStartMs: Long = Long.MIN_VALUE
    private var cachedRegionWidth: Float = -1f
    private var cachedRegionHeight: Float = -1f
    private var cachedFontPx: Float = -1f
    private var cachedRecipe: Recipe? = null

    private var result: FoliaHanabiLayout.Result? = null
    private var rigs: Array<FoliaHanabiFx.Rig> = emptyArray()
    private var glyphOfRig: IntArray = IntArray(0)
    private var poses: Array<FoliaHanabiFx.Pose> = emptyArray()
    private var sings: Array<FoliaHanabiFx.SingPose> = emptyArray()
    private var baseline: FloatArray = FloatArray(0)
    private var schedule: FoliaHanabiFx.Schedule? = null
    private var slideDistance: Float = 7f
    private var shakeAmplitude: Float = 0f
    private var impacts: FloatArray = FloatArray(0)
    private var underlines: Array<Underline> = emptyArray()
    private var blockTimes: Array<BlockTime?> = emptyArray()
    private var halvesLeftRight: Boolean = true
    private var enterAtMs: Float = 0f
    private var enterStartArr: FloatArray = FloatArray(0)
    private var landedArr: FloatArray = FloatArray(0)
    private var lastLandedMs: Float = 0f
    private var exitFromMs: Float = 0f

    // ─── 逐帧的中间量（按可见字数分配一次）───
    private var curVisible = BooleanArray(0)
    private var curX = FloatArray(0)
    private var curY = FloatArray(0)
    private var curRotation = FloatArray(0)
    private var curScaleX = FloatArray(0)
    private var curScaleY = FloatArray(0)
    private var curSkew = FloatArray(0)
    private var curAlpha = FloatArray(0)
    private var curTint = IntArray(0)
    private var curText: Array<String> = emptyArray()
    private var wipeActive = BooleanArray(0)
    private var wipeCx = FloatArray(0)
    private var wipeCy = FloatArray(0)
    private var wipeDeg = FloatArray(0)
    private var wipeT0 = FloatArray(0)
    private var wipeT1 = FloatArray(0)
    private var wipeHalf = FloatArray(0)
    private var curSplitting = BooleanArray(0)
    private var curAttach = FloatArray(0)

    init {
        val typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        for (paint in arrayOf(fillPaint, shadowPaint, outlinePaint, haloPaint, fxPaintA, fxPaintB)) {
            paint.typeface = typeface
            paint.textAlign = Paint.Align.CENTER
        }
        blockPaint.style = Paint.Style.FILL
        overlayPaint.style = Paint.Style.FILL
    }

    /** 清掉排版缓存（换行 / 尺寸变化时调用）。 */
    fun reset() {
        cachedText = null
        cachedLineStartMs = Long.MIN_VALUE
        cachedRegionWidth = -1f
        cachedRegionHeight = -1f
        cachedFontPx = -1f
        cachedRecipe = null
        result = null
        rigs = emptyArray()
        glyphOfRig = IntArray(0)
        poses = emptyArray()
        sings = emptyArray()
        baseline = FloatArray(0)
        schedule = null
        impacts = FloatArray(0)
        underlines = emptyArray()
        blockTimes = emptyArray()
        curVisible = BooleanArray(0)
        curX = FloatArray(0)
        curY = FloatArray(0)
        curRotation = FloatArray(0)
        curScaleX = FloatArray(0)
        curScaleY = FloatArray(0)
        curSkew = FloatArray(0)
        curAlpha = FloatArray(0)
        curTint = IntArray(0)
        curText = emptyArray()
        wipeActive = BooleanArray(0)
        wipeCx = FloatArray(0)
        wipeCy = FloatArray(0)
        wipeDeg = FloatArray(0)
        wipeT0 = FloatArray(0)
        wipeT1 = FloatArray(0)
        wipeHalf = FloatArray(0)
        curSplitting = BooleanArray(0)
        curAttach = FloatArray(0)
    }

    /** 画一行歌词。任何异常都吞掉：歌词层出错不该拖垮整帧（但第一条要留痕，否则没法查）。 */
    fun draw(input: Input) {
        try {
            drawInternal(input)
        } catch (error: Throwable) {
            if (!loggedFailure) {
                loggedFailure = true
                android.util.Log.e("FoliaHanabi", "draw failed: ${input.text}", error)
            }
        }
    }

    private var loggedFailure = false

    private fun recipeFor(lineStartMs: Long): Recipe {
        val hash = FoliaLyricCurves.hashString(lineStartMs.toString())
        return recipes[(hash % recipes.size).toInt()]
    }

    private fun drawInternal(input: Input) {
        if (input.text.isEmpty() || input.glyphs.isEmpty()) return
        if (input.regionWidth <= 1f || input.regionHeight <= 1f) return
        if (input.fade <= 0.001f) return
        val recipe = recipeFor(input.lineStartMs)
        val fontPx = recipe.heroSize * min(input.regionWidth, input.regionHeight)
        if (fontPx <= 1f) return
        if (!ensureCache(input, recipe, fontPx)) return
        val layout = result ?: return
        val activeRigs = rigs
        if (activeRigs.isEmpty()) return
        val timing = schedule ?: return

        val canvas = input.canvas
        val timeMs = input.nowMs
        var shakeX = 0f
        var shakeY = 0f
        if (impacts.isNotEmpty()) {
            shakeX = FoliaHanabiFx.stampShake(timeMs, impacts, shakeAmplitude)
            shakeY = FoliaHanabiFx.stampShakeY(timeMs, impacts, shakeAmplitude)
        }

        prepare(input, recipe, layout, timing, timeMs)

        canvas.save()
        canvas.translate(input.centerX + shakeX, input.centerY + shakeY)
        drawBlocks(input, recipe, layout, timeMs)
        drawShadows(input, recipe, layout, timing, timeMs)
        drawOutlines(input, recipe)
        drawHalos(input, recipe)
        drawFx(input)
        drawMains(input)
        drawOverlays(input, recipe, layout, timeMs)
        canvas.restore()
    }

    // ------------------------------------------------------------------ 缓存

    private fun ensureCache(input: Input, recipe: Recipe, fontPx: Float): Boolean {
        if (cachedText == input.text &&
            cachedLineStartMs == input.lineStartMs &&
            cachedRegionWidth == input.regionWidth &&
            cachedRegionHeight == input.regionHeight &&
            cachedFontPx == fontPx &&
            cachedRecipe === recipe &&
            result != null
        ) {
            return true
        }
        val seed = input.lineStartMs.toFloat()
        val layout = FoliaHanabiLayout.layout(
            text = input.text,
            glyphs = input.glyphs,
            layout = recipe.layout,
            blockStyle = recipe.block,
            regionWidth = input.regionWidth,
            regionHeight = input.regionHeight,
            fontPx = fontPx,
            tilt = recipe.tilt,
            emphasis = recipe.emphasis,
            stagger = recipe.staggerSec,
            seed = seed,
            measureEm = input.measureEm,
        )
        val glyphs = layout.glyphs
        val visible = ArrayList<Int>(glyphs.size)
        for (index in glyphs.indices) if (!glyphs[index].blank) visible.add(index)
        if (visible.isEmpty()) {
            reset()
            return false
        }

        val rng = FoliaHanabiFx.rng("$seed:text")
        val visibleCount = visible.size
        val enterRanks = FloatArray(glyphs.size) { -1f }
        val order = FoliaHanabiFx.enterOrder(recipe.enter, visibleCount, rng)
        visible.forEachIndexed { ordinal, index -> enterRanks[index] = order[ordinal] }

        var firstSung = Float.POSITIVE_INFINITY
        for (index in visible) firstSung = min(firstSung, glyphs[index].startMs)
        if (!firstSung.isFinite()) firstSung = input.lineStartMs.toFloat()
        val enterAt = min(input.lineStartMs.toFloat(), firstSung) - ENTER_LEAD_MS
        val enter = FoliaHanabiFx.enterSchedule(
            recipe.enter,
            enterRanks,
            enterAt,
            recipe.staggerSec * 1000f,
            firstSung,
        )

        val exitRanks = FloatArray(glyphs.size) { -1f }
        val shuffled = if (recipe.exit == FoliaHanabiFx.Exit.SCATTER || recipe.exit == FoliaHanabiFx.Exit.DISSOLVE) {
            FoliaHanabiFx.enterOrder(FoliaHanabiFx.Enter.SCRAMBLE, visibleCount, FoliaHanabiFx.rng("$seed:exit-order"))
        } else {
            FloatArray(visibleCount) { it.toFloat() }
        }
        visible.forEachIndexed { ordinal, index -> exitRanks[index] = shuffled[ordinal] }

        var lastSung = Float.NEGATIVE_INFINITY
        for (index in visible) lastSung = max(lastSung, glyphs[index].endMs)
        if (!lastSung.isFinite()) lastSung = input.lineEndMs.toFloat()
        val sungEnd = input.lineEndMs.toFloat()
        // folia 的文字在烟花场景里唱完就退场；这里没有烟花兜底，句子要留到下一句进场前，
        // 否则两句之间的空档屏幕上什么都没有（间奏会空十几秒）。最多再留 MAX_HOLD_MS。
        val nextStart = input.nextLineStartMs?.toFloat() ?: sungEnd
        val lineEnd = if (nextStart > sungEnd) min(nextStart, sungEnd + MAX_HOLD_MS) else sungEnd
        val duration = max(sungEnd - input.lineStartMs.toFloat(), 50f)
        // folia 用「下一行」的时长定边界前后的上升窗口；这里只有一行，就用本行时长近似。
        val before = min(RISE_BEFORE_MS, 0.45f * duration)
        val after = min(RISE_AFTER_MS, 0.35f * duration)
        // 退场窗口：[行尾 - before, 行尾 - 0.15s]；行太短时退到上界，别把区间压空。
        val exitLow = lineEnd - before
        val exitHigh = lineEnd - EXIT_LEAD_MS
        val exitAt = max(
            if (exitLow <= exitHigh) max(lastSung, exitLow).coerceAtMost(exitHigh) else exitHigh,
            enterAt + 300f,
        )
        val exitDuration = (lineEnd + after - exitAt).coerceIn(350f, 900f)
        val exit = FoliaHanabiFx.exitSchedule(exitRanks, exitAt, exitDuration)

        // 色块在字差不多到位时出现（folia: enterStart + enter.duration * ENTER_ARRIVAL）。
        val arrival = enter.duration * FoliaHanabiFx.enterArrival(recipe.enter)
        val blockEnterStart = FloatArray(enter.start.size) { index ->
            val start = enter.start[index]
            if (start.isFinite()) start + arrival else start
        }

        val newSchedule = FoliaHanabiFx.Schedule(
            enterAtMs = enter.start,
            landedMs = enter.landed,
            exitAtMs = exitAt,
            exitDurationMs = exitDuration,
            enterDurationMs = enter.duration,
            exitStartMs = exit.start,
            exitEndMs = exit.end,
        )

        val newRigs = Array(visibleCount) { ordinal ->
            val index = visible[ordinal]
            val glyph = glyphs[index]
            FoliaHanabiFx.Rig(
                index = index,
                count = visibleCount,
                rand = floatArrayOf(rng(), rng(), rng(), rng()),
                toCenterX = (glyph.centerX - glyph.x) / max(1f, glyph.size),
                toCenterY = (glyph.centerY - glyph.y) / max(1f, glyph.size),
                dirX = glyph.dirX,
                dirY = glyph.dirY,
                size = glyph.size,
                startMs = glyph.startMs,
                endMs = glyph.endMs,
                wordStartMs = glyph.wordStartMs,
                wordEndMs = glyph.wordEndMs,
                isWordHead = glyph.isWordHead,
                rank = enterRanks[index],
            )
        }
        val newPoses = Array(visibleCount) { FoliaHanabiFx.Pose() }
        val newSings = Array(visibleCount) { FoliaHanabiFx.SingPose() }
        val newBaseline = FloatArray(visibleCount) { ordinal ->
            fillPaint.textSize = glyphs[visible[ordinal]].size
            fillPaint.getFontMetrics(fontMetrics)
            -(fontMetrics.ascent + fontMetrics.descent) / 2f
        }

        // stamp：每个词第一个字砸下的时刻整组震动。
        val impactList = ArrayList<Float>()
        if (recipe.enter == FoliaHanabiFx.Enter.STAMP) {
            val seen = HashSet<Int>()
            for (ordinal in newRigs.indices) {
                val word = glyphs[visible[ordinal]].wordIndex
                if (!seen.add(word)) continue
                impactList.add(enter.start[visible[ordinal]] + enter.duration * FoliaHanabiFx.STAMP_IMPACT)
            }
        }

        // underline：同一行同一个词一条粗线。
        val underlineList = ArrayList<Underline>()
        if (recipe.sing == FoliaHanabiFx.Sing.UNDERLINE) {
            val groups = LinkedHashMap<Int, MutableList<Int>>()
            for (ordinal in newRigs.indices) {
                val glyph = glyphs[visible[ordinal]]
                val list = groups.getOrPut(glyph.wordIndex) { ArrayList() }
                if (list.isEmpty() || glyphs[visible[list[0]]].row == glyph.row) list.add(ordinal)
            }
            for (members in groups.values) {
                if (members.isEmpty()) continue
                val indices = IntArray(members.size) { visible[members[it]] }
                val frame = FoliaHanabiLayout.runFrame(glyphs, indices, 0f, 0f) ?: continue
                val tx = cos(frame.angle)
                val ty = sin(frame.angle)
                val nx = -ty
                val ny = tx
                var avgSize = 0f
                for (ordinal in members) avgSize += glyphs[visible[ordinal]].size
                avgSize /= members.size
                val thick = max(3f, avgSize * 0.15f)
                val offset = frame.thickness / 2f + thick * 0.4f
                var from = Float.POSITIVE_INFINITY
                var to = Float.NEGATIVE_INFINITY
                for (ordinal in members) {
                    from = min(from, glyphs[visible[ordinal]].startMs)
                    to = max(to, glyphs[visible[ordinal]].endMs)
                }
                underlineList.add(
                    Underline(
                        members = members.toIntArray(),
                        x = frame.cx - tx * frame.length / 2f + nx * offset,
                        y = frame.cy - ty * frame.length / 2f + ny * offset,
                        angle = frame.angle,
                        length = frame.length,
                        thick = thick,
                        fromMs = from,
                        toMs = to,
                    ),
                )
            }
        }

        // 色块：跟着自己的字入场、退场。
        val blockTimeList = arrayOfNulls<BlockTime>(layout.blocks.size)
        val blockRng = FoliaHanabiFx.rng("$seed:blocks")
        for (blockIndex in layout.blocks.indices) {
            val block = layout.blocks[blockIndex]
            var first = Float.POSITIVE_INFINITY
            var last = Float.NEGATIVE_INFINITY
            var exitStart = Float.POSITIVE_INFINITY
            var exitEnd = Float.NEGATIVE_INFINITY
            for (index in block.indices) {
                val start = blockEnterStart.getOrNull(index) ?: continue
                if (!start.isFinite()) continue
                first = min(first, start)
                last = max(last, start)
                val es = exit.start.getOrNull(index)
                val ee = exit.end.getOrNull(index)
                if (es != null && es.isFinite()) exitStart = min(exitStart, es)
                if (ee != null && ee.isFinite()) exitEnd = max(exitEnd, ee)
            }
            if (!first.isFinite()) continue
            if (!exitStart.isFinite()) exitStart = exitAt
            if (!exitEnd.isFinite()) exitEnd = exitAt + exitDuration
            val sweep = block.style == FoliaHanabiLayout.BlockStyle.SLANT
            // 扫出的色块以行首为锚点（folia: base = frame.cx - tx * L / 2）。
            val anchorX = if (sweep) block.x - cos(block.angle) * block.width / 2f else block.x
            val anchorY = if (sweep) block.y - sin(block.angle) * block.width / 2f else block.y
            blockTimeList[blockIndex] = BlockTime(
                    enterStartMs = first - 80f,
                    enterDurationMs = if (sweep) last - first + 420f else 440f,
                    exitStartMs = exitStart,
                    exitEndMs = exitEnd,
                    rig = FoliaHanabiFx.Rig(
                        index = 0,
                        count = 1,
                        rand = floatArrayOf(blockRng(), blockRng(), blockRng(), blockRng()),
                        // 文字组中心在排版坐标里就是 (0, 0)。
                        toCenterX = -anchorX / max(1f, block.unit),
                        toCenterY = -anchorY / max(1f, block.unit),
                        dirX = cos(block.angle),
                        dirY = sin(block.angle),
                        size = max(1f, block.unit),
                        startMs = 0f,
                        endMs = 0f,
                        wordStartMs = 0f,
                        wordEndMs = 0f,
                        isWordHead = false,
                        rank = 0f,
                    ),
                )
        }

        var verticalVotes = 0
        for (index in visible) if (glyphs[index].dirY > glyphs[index].dirX) verticalVotes += 1

        result = layout
        rigs = newRigs
        glyphOfRig = IntArray(visibleCount) { visible[it] }
        poses = newPoses
        sings = newSings
        baseline = newBaseline
        schedule = newSchedule
        slideDistance = (max(input.regionWidth, input.regionHeight) * 0.8f) / max(1f, layout.fontPx) + 3f
        shakeAmplitude = layout.fontPx * 0.05f * input.motion
        impacts = impactList.toFloatArray()
        underlines = underlineList.toTypedArray()
        blockTimes = blockTimeList
        halvesLeftRight = verticalVotes * 2 <= visibleCount
        enterAtMs = enterAt
        enterStartArr = enter.start
        landedArr = enter.landed
        lastLandedMs = newRigs.maxOf { enter.landed[it.index] }
        exitFromMs = newRigs.minOf { exit.start[it.index] }

        curVisible = BooleanArray(visibleCount)
        curX = FloatArray(visibleCount)
        curY = FloatArray(visibleCount)
        curRotation = FloatArray(visibleCount)
        curScaleX = FloatArray(visibleCount)
        curScaleY = FloatArray(visibleCount)
        curSkew = FloatArray(visibleCount)
        curAlpha = FloatArray(visibleCount)
        curTint = IntArray(visibleCount)
        curText = Array(visibleCount) { "" }
        wipeActive = BooleanArray(visibleCount)
        wipeCx = FloatArray(visibleCount)
        wipeCy = FloatArray(visibleCount)
        wipeDeg = FloatArray(visibleCount)
        wipeT0 = FloatArray(visibleCount)
        wipeT1 = FloatArray(visibleCount)
        wipeHalf = FloatArray(visibleCount)
        curSplitting = BooleanArray(visibleCount)
        curAttach = FloatArray(visibleCount)

        cachedText = input.text
        cachedLineStartMs = input.lineStartMs
        cachedRegionWidth = input.regionWidth
        cachedRegionHeight = input.regionHeight
        cachedFontPx = fontPx
        cachedRecipe = recipe
        return true
    }

    // ------------------------------------------------------------------ 逐帧求值

    private fun prepare(
        input: Input,
        recipe: Recipe,
        layout: FoliaHanabiLayout.Result,
        timing: FoliaHanabiFx.Schedule,
        timeMs: Float,
    ) {
        val glyphs = layout.glyphs
        val motion = input.motion
        for (i in rigs.indices) {
            val rig = rigs[i]
            val glyph = glyphs[glyphOfRig[i]]
            val pose = poses[i]
            val sing = sings[i]
            val visible = FoliaHanabiFx.evaluate(
                rig, recipe.enter, recipe.sing, recipe.exit, timing,
                timeMs, motion, slideDistance, pose, sing,
            )
            if (!visible) {
                curVisible[i] = false
                continue
            }
            val size = rig.size
            curVisible[i] = true
            curX[i] = glyph.x + (pose.dx + sing.dx) * size
            curY[i] = glyph.y + (pose.dy + sing.dy) * size
            curRotation[i] = glyph.rotation +
                Math.toDegrees((pose.rotation + sing.rotation).toDouble()).toFloat()
            curScaleX[i] = pose.scaleX * sing.scale * sing.scaleX
            curScaleY[i] = pose.scaleY * sing.scale * sing.scaleY
            curSkew[i] = pose.skew
            val splitting = pose.split > 0.001f
            curSplitting[i] = splitting
            curAttach[i] = if (splitting) 1f - FoliaHanabiFx.clamp01(pose.split * 3f) else 1f
            curAlpha[i] = pose.alpha
            var tint = mixColor(input.tintColor, input.sungColor, sing.color)
            tint = mixColor(tint, input.flashColor, sing.flash)
            if (pose.backside > 0.5f) tint = input.flashColor
            curTint[i] = tint
            curText[i] = if (pose.scramble >= 0f) {
                FoliaHanabiFx.scrambleChar(recipe.enter, glyph.char, pose.scramble)
            } else {
                glyph.char
            }

            // wipe：沿行方向逐字擦出的遮罩（只在这一个字入场期间生效）。
            if (pose.reveal < 0.999f) {
                val margin = size * 0.2f
                val along = glyph.advance + margin * 2f
                val t0 = -along / 2f
                val t1 = t0 + along * pose.reveal
                if (t1 <= t0) {
                    curVisible[i] = false
                    continue
                }
                wipeActive[i] = true
                wipeCx[i] = glyph.x + pose.dx * size
                wipeCy[i] = glyph.y + pose.dy * size
                wipeDeg[i] = Math.toDegrees(atan2(glyph.dirY, glyph.dirX).toDouble()).toFloat()
                wipeT0[i] = t0
                wipeT1[i] = t1
                wipeHalf[i] = size * 0.85f
            } else {
                wipeActive[i] = false
            }
        }
    }

    // ------------------------------------------------------------------ 绘制

    private fun beginWipeClip(canvas: Canvas, i: Int): Boolean {
        if (!wipeActive[i]) return false
        canvas.save()
        canvas.translate(wipeCx[i], wipeCy[i])
        canvas.rotate(wipeDeg[i])
        canvas.clipRect(wipeT0[i], -wipeHalf[i], wipeT1[i], wipeHalf[i])
        canvas.translate(-wipeCx[i], -wipeCy[i])
        return true
    }

    private fun applyTransform(canvas: Canvas, i: Int) {
        canvas.save()
        canvas.translate(curX[i], curY[i])
        canvas.rotate(curRotation[i])
        if (curSkew[i] != 0f) canvas.skew(tan(curSkew[i]), 0f)
        canvas.scale(curScaleX[i], curScaleY[i])
    }

    /** 硬阴影：晚一点跟上（运动时拖出错位），位置固定朝右下。 */
    private fun drawShadows(
        input: Input,
        recipe: Recipe,
        layout: FoliaHanabiLayout.Result,
        timing: FoliaHanabiFx.Schedule,
        timeMs: Float,
    ) {
        if (!recipe.hardShadow) return
        val canvas = input.canvas
        val glyphs = layout.glyphs
        for (i in rigs.indices) {
            if (!curVisible[i]) continue
            val rig = rigs[i]
            val glyph = glyphs[glyphOfRig[i]]
            val sing = sings[i]
            val laggedVisible = FoliaHanabiFx.evaluate(
                rig, recipe.enter, recipe.sing, recipe.exit, timing,
                timeMs, input.motion, slideDistance, shadowPose, shadowSing, SHADOW_LAG_MS,
            )
            val lagged = if (laggedVisible) shadowPose else poses[i]
            val size = rig.size
            val alpha = min(curAlpha[i], lagged.alpha) * curAttach[i] * input.fade
            if (alpha <= 0.002f) continue
            val clipped = beginWipeClip(canvas, i)
            canvas.save()
            canvas.translate(
                glyph.x + (lagged.dx + sing.dx) * size + SHADOW_OFFSET_X * size,
                glyph.y + (lagged.dy + sing.dy) * size + SHADOW_OFFSET_Y * size,
            )
            canvas.rotate(
                glyph.rotation + Math.toDegrees((lagged.rotation + sing.rotation).toDouble()).toFloat(),
            )
            if (lagged.skew != 0f) canvas.skew(tan(lagged.skew), 0f)
            canvas.scale(lagged.scaleX * sing.scale * sing.scaleX, lagged.scaleY * sing.scale * sing.scaleY)
            drawGlyphText(canvas, shadowPaint, curText[i], size, baseline[i], input.shadowColor, alpha, recipe.outline)
            canvas.restore()
            if (clipped) canvas.restore()
        }
    }

    /** 描边层与字同姿态；拼合（split）途中两半还没合上时先隐去。 */
    private fun drawOutlines(input: Input, recipe: Recipe) {
        if (!recipe.outline) return
        val canvas = input.canvas
        for (i in rigs.indices) {
            if (!curVisible[i]) continue
            val alpha = curAlpha[i] * curAttach[i] * input.fade
            if (alpha <= 0.002f) continue
            val size = rigs[i].size
            val clipped = beginWipeClip(canvas, i)
            applyTransform(canvas, i)
            drawGlyphText(
                canvas, outlinePaint, curText[i], size, baseline[i], input.outlineColor, alpha, true,
            )
            canvas.restore()
            if (clipped) canvas.restore()
        }
    }

    /** glow 强调的柔边光晕层。 */
    private fun drawHalos(input: Input, recipe: Recipe) {
        if (recipe.sing != FoliaHanabiFx.Sing.GLOW) return
        val canvas = input.canvas
        for (i in rigs.indices) {
            if (!curVisible[i]) continue
            val glow = sings[i].glow
            if (glow <= 0.002f) continue
            val alpha = curAlpha[i] * glow * 0.95f * input.fade
            if (alpha <= 0.002f) continue
            val size = rigs[i].size
            haloPaint.color = input.flashColor
            haloPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            haloPaint.xfermode = additive
            haloPaint.maskFilter = BlurMaskFilter(size * 0.22f, BlurMaskFilter.Blur.NORMAL)
            haloPaint.textSize = size
            val clipped = beginWipeClip(canvas, i)
            canvas.save()
            canvas.translate(curX[i], curY[i])
            canvas.rotate(curRotation[i])
            val k = 1f + 0.14f * glow
            canvas.scale(curScaleX[i] * k, curScaleY[i] * k)
            canvas.drawText(curText[i], 0f, baseline[i], haloPaint)
            canvas.restore()
            if (clipped) canvas.restore()
            haloPaint.maskFilter = null
            haloPaint.xfermode = null
        }
    }

    /** split / rgbSplit / blur 重影三层特效。 */
    private fun drawFx(input: Input) {
        val canvas = input.canvas
        for (i in rigs.indices) {
            if (!curVisible[i]) continue
            val pose = poses[i]
            val size = rigs[i].size
            val clipped = beginWipeClip(canvas, i)
            if (curSplitting[i]) {
                // 两半从两侧拼合：各画半个字（clipRect），再按分离量错开。
                val sep = pose.split
                val rad = Math.toRadians(curRotation[i].toDouble())
                val c = cos(rad).toFloat()
                val s = sin(rad).toFloat()
                val ax = if (halvesLeftRight) -1.3f * sep else -0.45f * sep
                val ay = if (halvesLeftRight) -0.45f * sep else -1.3f * sep
                val ox = (ax * c - ay * s) * size
                val oy = (ax * s + ay * c) * size
                val half = size * 0.75f
                val tall = size * 0.9f
                fillPaint.textSize = size
                fillPaint.color = curTint[i]
                fillPaint.alpha = (curAlpha[i] * input.fade * 255f).toInt().coerceIn(0, 255)
                for (halfIndex in 0..1) {
                    val sign = if (halfIndex == 0) 1f else -1f
                    canvas.save()
                    canvas.translate(curX[i] + ox * sign, curY[i] + oy * sign)
                    canvas.rotate(curRotation[i])
                    if (curSkew[i] != 0f) canvas.skew(tan(curSkew[i]), 0f)
                    canvas.scale(curScaleX[i], curScaleY[i])
                    if (halvesLeftRight) {
                        if (halfIndex == 0) canvas.clipRect(-half, -tall, 0f, tall) else canvas.clipRect(0f, -tall, half, tall)
                    } else {
                        if (halfIndex == 0) canvas.clipRect(-half, -tall, half, 0f) else canvas.clipRect(-half, 0f, half, tall)
                    }
                    canvas.drawText(curText[i], 0f, baseline[i], fillPaint)
                    canvas.restore()
                }
            } else if (pose.rgbSplit > 0.001f) {
                // 红 / 青两层分色错开（加色混合）。
                val d = pose.rgbSplit * size
                val alpha = (curAlpha[i] * 0.9f * input.fade * 255f).toInt().coerceIn(0, 255)
                drawTintLayer(canvas, fxPaintA, i, curText[i], size, RGB_RED, alpha, -d, 0f)
                drawTintLayer(canvas, fxPaintB, i, curText[i], size, RGB_CYAN, alpha, d, d * 0.2f)
            } else if (pose.blur > 0.01f) {
                // 模糊近似：两层放大的半透明重影。
                val k1 = 1f + 0.16f * pose.blur
                val k2 = 1f + 0.38f * pose.blur
                val a1 = (curAlpha[i] * 0.4f * pose.blur * input.fade * 255f).toInt().coerceIn(0, 255)
                val a2 = (curAlpha[i] * 0.22f * pose.blur * input.fade * 255f).toInt().coerceIn(0, 255)
                drawTintLayer(canvas, fxPaintA, i, curText[i], size, curTint[i], a1, 0f, 0f, k1)
                drawTintLayer(canvas, fxPaintB, i, curText[i], size, curTint[i], a2, 0f, 0f, k2)
            }
            if (clipped) canvas.restore()
        }
    }

    private fun drawTintLayer(
        canvas: Canvas,
        paint: Paint,
        i: Int,
        text: String,
        size: Float,
        color: Int,
        alpha: Int,
        offsetX: Float,
        offsetY: Float,
        scale: Float = 1f,
    ) {
        if (alpha <= 0) return
        paint.textSize = size
        paint.color = color
        paint.alpha = alpha
        paint.xfermode = additive
        canvas.save()
        canvas.translate(curX[i] + offsetX, curY[i] + offsetY)
        canvas.rotate(curRotation[i])
        if (curSkew[i] != 0f) canvas.skew(tan(curSkew[i]), 0f)
        canvas.scale(curScaleX[i] * scale, curScaleY[i] * scale)
        canvas.drawText(text, 0f, baseline[i], paint)
        canvas.restore()
        paint.xfermode = null
    }

    private fun drawMains(input: Input) {
        val canvas = input.canvas
        for (i in rigs.indices) {
            if (!curVisible[i]) continue
            val alpha = if (curSplitting[i]) 0f else curAlpha[i] * input.fade
            if (alpha <= 0.002f) continue
            val clipped = beginWipeClip(canvas, i)
            applyTransform(canvas, i)
            drawGlyphText(canvas, fillPaint, curText[i], rigs[i].size, baseline[i], curTint[i], alpha, false)
            canvas.restore()
            if (clipped) canvas.restore()
        }
    }

    /** 画一个字：`fat` 时先描边再填充（folia 的「描边胖字」）。 */
    private fun drawGlyphText(
        canvas: Canvas,
        paint: Paint,
        text: String,
        size: Float,
        baselineOffset: Float,
        color: Int,
        alpha: Float,
        fat: Boolean,
    ) {
        paint.textSize = size
        paint.color = color
        paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        if (fat) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = OUTLINE_WIDTH * size * 2f
            paint.strokeJoin = Paint.Join.ROUND
            canvas.drawText(text, 0f, baselineOffset, paint)
            paint.style = Paint.Style.FILL
        }
        canvas.drawText(text, 0f, baselineOffset, paint)
    }

    /** 字底色块：压在文字下层，跟着自己的字入场、退场。 */
    private fun drawBlocks(
        input: Input,
        recipe: Recipe,
        layout: FoliaHanabiLayout.Result,
        timeMs: Float,
    ) {
        val blocks = layout.blocks
        if (blocks.isEmpty() || blockTimes.isEmpty()) return
        val canvas = input.canvas
        for (k in blocks.indices) {
            val block = blocks[k]
            val time = blockTimes.getOrNull(k) ?: continue
            if (timeMs < time.enterStartMs || timeMs >= time.exitEndMs) continue
            val q = FoliaHanabiFx.clamp01(
                (timeMs - time.enterStartMs) / max(1e-3f, time.enterDurationMs),
            )
            val xq = if (time.exitEndMs > time.exitStartMs) {
                FoliaHanabiFx.clamp01((timeMs - time.exitStartMs) / (time.exitEndMs - time.exitStartMs))
            } else {
                0f
            }
            var sx = 1f
            var sy = 1f
            var rot = 0f
            var alpha = 1f
            var dx = 0f
            var dy = 0f
            var a = 0f
            var b = 1f
            when (block.style) {
                FoliaHanabiLayout.BlockStyle.PILL -> {
                    sx = 0.2f + 0.8f * FoliaHanabiFx.easeOutBack(q, 1.4f)
                    sy = max(0f, FoliaHanabiFx.easeOutBack(FoliaHanabiFx.clamp01(q * 1.5f), 2.2f))
                    alpha = FoliaHanabiFx.clamp01(q * 4f)
                }
                FoliaHanabiLayout.BlockStyle.SLANT -> {
                    b = FoliaHanabiFx.easeOutExpo(q)
                }
                FoliaHanabiLayout.BlockStyle.NONE -> Unit
            }
            if (xq > 0f) {
                if (block.fromStart) {
                    // 扫出来的色块：跟着字从行首收起；blink / dissolve 同步闪灭。
                    a = max(a, FoliaHanabiFx.easeInOutCubic(xq))
                    alpha *= if (recipe.exit == FoliaHanabiFx.Exit.BLINK ||
                        recipe.exit == FoliaHanabiFx.Exit.DISSOLVE
                    ) {
                        FoliaHanabiFx.exitPoseInto(
                            recipe.exit, xq, time.rig, (timeMs - time.exitStartMs) / 1000f,
                            input.motion, 7f, blockPose,
                        )
                        blockPose.alpha
                    } else {
                        1f - FoliaHanabiFx.clamp01((xq - 0.85f) / 0.15f)
                    }
                } else {
                    FoliaHanabiFx.exitPoseInto(
                        recipe.exit, xq, time.rig, (timeMs - time.exitStartMs) / 1000f,
                        input.motion, 7f, blockPose,
                    )
                    dx += blockPose.dx * block.unit
                    dy += blockPose.dy * block.unit
                    rot += blockPose.rotation * 0.4f
                    sx *= blockPose.scaleX
                    sy *= blockPose.scaleY
                    alpha *= blockPose.alpha
                }
            }
            if (b <= a || alpha <= 0.001f) continue

            val tx = cos(block.angle)
            val ty = sin(block.angle)
            var px = block.x + dx
            var py = block.y + dy
            if (block.fromStart) {
                // 锚点先挪到行首；几何从 0 画到 length：可见区间 [a, b] → 平移 a、横向缩放 b − a。
                px -= tx * block.width / 2f
                py -= ty * block.width / 2f
                px += tx * block.width * a
                py += ty * block.width * a
                sx *= b - a
            }
            val finalAlpha = (alpha * input.fade * 255f).toInt().coerceIn(0, 255)
            if (finalAlpha <= 0) continue
            blockPaint.color = input.blockColor
            blockPaint.alpha = finalAlpha
            canvas.save()
            canvas.translate(px, py)
            canvas.rotate(Math.toDegrees(block.angle.toDouble()).toFloat() + Math.toDegrees(rot.toDouble()).toFloat())
            canvas.scale(sx, sy)
            when (block.style) {
                FoliaHanabiLayout.BlockStyle.PILL -> {
                    val length = block.width
                    val thickness = block.height
                    canvas.drawRoundRect(
                        -length / 2f, -thickness / 2f, length / 2f, thickness / 2f,
                        thickness / 2f, thickness / 2f, blockPaint,
                    )
                }
                FoliaHanabiLayout.BlockStyle.SLANT -> {
                    val length = block.width
                    val thickness = block.height
                    val skew = block.skew
                    path.reset()
                    path.moveTo(skew / 2f, -thickness / 2f)
                    path.lineTo(length + skew / 2f, -thickness / 2f)
                    path.lineTo(length - skew / 2f, thickness / 2f)
                    path.lineTo(-skew / 2f, thickness / 2f)
                    path.close()
                    canvas.drawPath(path, blockPaint)
                }
                FoliaHanabiLayout.BlockStyle.NONE -> Unit
            }
            canvas.restore()
        }
    }

    /** type 的闪烁光标、underline 的词下粗线。 */
    private fun drawOverlays(
        input: Input,
        recipe: Recipe,
        layout: FoliaHanabiLayout.Result,
        timeMs: Float,
    ) {
        val canvas = input.canvas
        val glyphs = layout.glyphs
        if (recipe.enter == FoliaHanabiFx.Enter.TYPE && rigs.isNotEmpty()) {
            var current = -1
            for (i in rigs.indices) {
                val start = enterStartArr.getOrNull(rigs[i].index) ?: continue
                if (!start.isFinite()) continue
                if (timeMs >= start && (current < 0 || start >= (enterStartArr.getOrNull(rigs[current].index) ?: 0f))) {
                    current = i
                }
            }
            val typing = timeMs < lastLandedMs
            val visibleFrom = enterAtMs - 250f
            val hideAt = min(lastLandedMs + 1200f, exitFromMs)
            val blinkOn = typing || (Math.floor(((timeMs - lastLandedMs) / 280f).toDouble()).toInt() % 2 == 0)
            val target = if (current >= 0) current else 0
            if (timeMs >= visibleFrom && timeMs < hideAt && blinkOn) {
                val glyph = glyphs[glyphOfRig[target]]
                val side = if (current >= 0) 1f else -1f
                val offset = (glyph.advance / 2f + glyph.size * 0.1f) * side
                val width = max(2f, glyph.size * 0.09f)
                val height = glyph.size * 0.95f
                overlayPaint.color = input.flashColor
                overlayPaint.alpha = (input.fade * 255f).toInt().coerceIn(0, 255)
                canvas.save()
                canvas.translate(glyph.x + glyph.dirX * offset, glyph.y + glyph.dirY * offset)
                canvas.rotate(Math.toDegrees(atan2(glyph.dirY, glyph.dirX).toDouble()).toFloat())
                canvas.drawRect(-width / 2f, -height / 2f, width / 2f, height / 2f, overlayPaint)
                canvas.restore()
            }
        }
        if (recipe.sing == FoliaHanabiFx.Sing.UNDERLINE) {
            for (line in underlines) {
                var landed = true
                var alpha = 1f
                for (ordinal in line.members) {
                    val rig = rigs.getOrNull(ordinal) ?: continue
                    val landedAt = landedArr.getOrNull(rig.index) ?: 0f
                    if (timeMs < landedAt) landed = false
                    alpha = min(alpha, if (curVisible[ordinal]) curAlpha[ordinal] else 0f)
                }
                val grow = FoliaHanabiFx.clamp01(
                    (timeMs - line.fromMs) / max(120f, line.toMs - line.fromMs),
                )
                val retract = FoliaHanabiFx.clamp01((timeMs - line.toMs - 120f) / 280f)
                val head = 1f - (1f - grow) * (1f - grow) * (1f - grow)
                val tail = retract * retract * retract
                if (!landed || timeMs < line.fromMs || head <= tail || alpha <= 0.002f) continue
                val tx = cos(line.angle)
                val ty = sin(line.angle)
                val thickness = line.thick *
                    (1f + 0.5f * (1f - FoliaHanabiFx.clamp01((timeMs - line.fromMs) / 120f)))
                val finalAlpha = (alpha * input.fade * 255f).toInt().coerceIn(0, 255)
                if (finalAlpha <= 0) continue
                overlayPaint.color = input.sungColor
                overlayPaint.alpha = finalAlpha
                canvas.save()
                canvas.translate(line.x + tx * line.length * tail, line.y + ty * line.length * tail)
                canvas.rotate(Math.toDegrees(line.angle.toDouble()).toFloat())
                canvas.drawRect(
                    0f, -thickness / 2f, line.length * (head - tail), thickness / 2f, overlayPaint,
                )
                canvas.restore()
            }
        }
    }

    private fun mixColor(a: Int, b: Int, t: Float): Int {
        if (t <= 0f) return a
        if (t >= 1f) return b
        val al = ((a ushr 24) and 0xff) + (((b ushr 24) and 0xff) - ((a ushr 24) and 0xff)) * t
        val r = ((a ushr 16) and 0xff) + (((b ushr 16) and 0xff) - ((a ushr 16) and 0xff)) * t
        val g = ((a ushr 8) and 0xff) + (((b ushr 8) and 0xff) - ((a ushr 8) and 0xff)) * t
        val bl = (a and 0xff) + ((b and 0xff) - (a and 0xff)) * t
        return (Math.round(al).toInt() shl 24) or
            (Math.round(r).toInt() shl 16) or
            (Math.round(g).toInt() shl 8) or
            Math.round(bl).toInt()
    }

    private companion object {
        /** 文字入场比第一个字被唱到提前多久（folia: ENTER_LEAD = 0.4s）。 */
        const val ENTER_LEAD_MS = 400f

        /** 退场至少在行结束前多久开始（folia: boundary - 0.15s）。 */
        const val EXIT_LEAD_MS = 150f

        /** 边界前上升窗口的时长上限（folia: RISE_BEFORE = 0.6s）。 */
        const val RISE_BEFORE_MS = 600f

        /** 边界后上升窗口的时长上限（folia: RISE_AFTER = 0.6s）。 */
        const val RISE_AFTER_MS = 600f

        /** 唱完后最多再留多久（没有烟花兜底，句子要留到下一句进场前）。 */
        const val MAX_HOLD_MS = 6000f

        /** 描边宽度（字号的倍数，每侧）。 */
        const val OUTLINE_WIDTH = 0.085f

        /** 硬阴影的错位（字号的倍数）与相对字的滞后（秒）。 */
        const val SHADOW_OFFSET_X = 0.07f
        const val SHADOW_OFFSET_Y = 0.085f
        const val SHADOW_LAG_MS = 45f

        /** rgbSplit 两层的颜色（folia: 0xff2850 / 0x20e8ff，不透明）。 */
        val RGB_RED: Int = 0xffff2850.toInt()
        val RGB_CYAN: Int = 0xff20e8ff.toInt()
    }
}
