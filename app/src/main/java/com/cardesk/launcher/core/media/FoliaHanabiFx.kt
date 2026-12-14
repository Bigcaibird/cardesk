package com.cardesk.launcher.core.media

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * **花火**歌词文字层的逐字动画（移植自 folia 的 `hanabi/text/animations.ts`）。
 *
 * 17 种入场、9 种强调、7 种退场，外加入场 / 退场的时间表与 stamp 的整组震动。
 * 位移以字号为单位（dx = 1 即挪一个字号），旋转为**弧度**；幅度统一乘 motion，透明度不乘。
 *
 * 时间单位：对外的接口是**毫秒**（跟 [FoliaLyricTiming] 一致），内部公式照 folia 用**秒**，
 * 换算只在 [evaluate] / [scheduleEnter] / [scheduleExit] / [stampShake] 这几处做。
 */
object FoliaHanabiFx {

    enum class Enter {
        POP, DROP, RISE, SPIN, WIPE, TYPE, SCRAMBLE, STRETCH, ELASTIC,
        SPLIT, SPIRAL, FLIP, GLITCH, STAMP, WAVE, ZOOM, BURST,
    }

    enum class Sing { NONE, BOUNCE, FLASH, SWELL, SHAKE, JUMP, GLOW, UNDERLINE, COLOR }

    enum class Exit { ASCEND, SCATTER, SHRINK, SLIDE, DISSOLVE, FALL, BLINK }

    /**
     * 一个字的姿态。
     *
     * `scramble` 是乱码字表的下标（取模），**-1 = 原字**（folia 原样）；`backside` / `split` / `blur`
     * 用 0..1 的浮点表达（folia 是布尔 / 数值，这里统一成浮点，方便在 Canvas 上判阈值）。
     */
    class Pose(
        var dx: Float = 0f,
        var dy: Float = 0f,
        var scaleX: Float = 1f,
        var scaleY: Float = 1f,
        var rotation: Float = 0f,
        var alpha: Float = 1f,
        var skew: Float = 0f,
        var scramble: Float = 0f,
        var rgbSplit: Float = 0f,
        var blur: Float = 0f,
        var split: Float = 0f,
        var backside: Float = 0f,
        var reveal: Float = 0f,
    )

    /** 被唱到时的强调：在入场 / 退场之上叠加。 */
    class SingPose(
        var dx: Float = 0f,
        var dy: Float = 0f,
        var scale: Float = 1f,
        var scaleX: Float = 1f,
        var scaleY: Float = 1f,
        var rotation: Float = 0f,
        var flash: Float = 0f,
        var glow: Float = 0f,
        var color: Float = 0f,
    )

    /** 每个字形的静态上下文（照 `lyricText.ts` 的 rig）。 */
    class Rig(
        val index: Int,
        val count: Int,
        val rand: FloatArray,
        val toCenterX: Float,
        val toCenterY: Float,
        val dirX: Float,
        val dirY: Float,
        val size: Float,
        val startMs: Float,
        val endMs: Float,
        val wordStartMs: Float,
        val wordEndMs: Float,
        val isWordHead: Boolean,
        val rank: Float,
    )

    /** 整行的时间表：每个字的入场时刻与落定时刻。 */
    class Schedule(
        val enterAtMs: FloatArray,
        val landedMs: FloatArray,
        val exitAtMs: Float,
        val exitDurationMs: Float,
        /** 压缩后的单字入场时长（ms）。 */
        val enterDurationMs: Float = 0f,
        /** 逐字退场开始 / 结束时刻（ms）；空数组 = 整行同时退场。 */
        val exitStartMs: FloatArray = FloatArray(0),
        val exitEndMs: FloatArray = FloatArray(0),
    )

    /** 入场时间表（folia: EnterSchedule）。 */
    class EnterSchedule(val start: FloatArray, val duration: Float, val landed: FloatArray)

    /** 退场时间表（folia: ExitSchedule）。 */
    class ExitSchedule(val start: FloatArray, val end: FloatArray)

    /** 每种入场一个字的时长（秒）。 */
    private val ENTER_DURATION = floatArrayOf(
        0.45f, 0.62f, 0.6f, 0.62f, 0.42f, 0.12f, 0.75f, 0.55f,
        0.85f, 0.5f, 0.85f, 0.55f, 0.6f, 0.5f, 0.75f, 0.6f, 0.75f,
    )

    /** 字「到位」大致在入场的哪个比例（字底色块在这时出现，免得空色块等着字飞来）。 */
    private val ENTER_ARRIVAL = floatArrayOf(
        0f, 0.4f, 0.3f, 0.2f, 0f, 0f, 0f, 0.1f,
        0.1f, 0.3f, 0.45f, 0.15f, 0f, 0.35f, 0.3f, 0.25f, 0.3f,
    )

    /** stamp 砸到位的时刻（占入场时长的比例），整组在这一刻震动。 */
    const val STAMP_IMPACT = 0.5f

    /** 每种入场的 stagger 倍率：burst 几乎同时炸开，stamp 一个一个砸得慢一点。 */
    private val STAGGER_FACTOR = floatArrayOf(
        1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
        1f, 1f, 1f, 1f, 1f, 1.35f, 1f, 0.6f, 0.35f,
    )

    private val SCRAMBLE_KANA = "アイウエオカキクケコサシスセソタチツテトナニヌネハヒフヘホマミムメモヤユヨラリルレロワヲン＃％＆＊？！◆※"
        .map { it.toString() }

    private val SCRAMBLE_LATIN = "ABCDEFGHJKLMNPQRSTUVWXYZ0123456789#%&*?!<>/+="
        .map { it.toString() }

    private val scratchEnter = Pose()
    private val scratchExit = Pose()
    private val scratchSing = SingPose()

    // ------------------------------------------------------------------ 缓动

    fun clamp01(value: Float): Float = if (value <= 0f) 0f else if (value >= 1f) 1f else value

    fun easeOutCubic(t: Float): Float {
        val n = 1f - t
        return 1f - n * n * n
    }

    fun easeInCubic(t: Float): Float = t * t * t

    fun easeInQuad(t: Float): Float = t * t

    fun easeOutQuad(t: Float): Float {
        val n = 1f - t
        return 1f - n * n
    }

    fun easeOutExpo(t: Float): Float = if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)

    fun easeOutBack(t: Float, s: Float = 1.70158f): Float {
        val n = t - 1f
        return 1f + (s + 1f) * n * n * n + s * n * n
    }

    fun easeInBack(t: Float, s: Float = 1.70158f): Float = (s + 1f) * t * t * t - s * t * t

    fun easeInOutCubic(t: Float): Float = if (t < 0.5f) {
        4f * t * t * t
    } else {
        val n = -2f * t + 2f
        1f - n * n * n / 2f
    }

    /** 衰减余弦 / 正弦：乘 (1 - q) 保证 q = 1 时正好归零。 */
    fun dampedCos(q: Float, freq: Float, decay: Float): Float =
        exp(-decay * q) * cos(freq * q) * (1f - q)

    fun dampedSin(q: Float, freq: Float, decay: Float): Float =
        exp(-decay * q) * sin(freq * q) * (1f - q)

    private fun imul(a: Int, b: Int): Int = a * b

    /** 整数哈希 → 0..1（乱码、故障逐帧取值用；纯函数）。folia: hash01。 */
    fun hash01(a: Int, b: Int = 0): Float {
        var h = imul(a xor 0x9e3779b9.toInt(), 0x85ebca6b.toInt()) xor
            imul(b + 0x632be5ab.toInt(), 0xc2b2ae35.toInt())
        h = h xor (h ushr 15)
        h = imul(h, 0x2c1b3c6d)
        h = h xor (h ushr 12)
        h = imul(h, 0x297a2d39)
        h = h xor (h ushr 15)
        return (h.toLong() and 0xFFFFFFFFL).toFloat() / 4294967296f
    }

    /** 按 key 播种的随机流（mulberry32，folia: createVisualizerRng）。同一个 key 每次得到同一条流。 */
    fun rng(seed: String): () -> Float {
        var state = FoliaLyricCurves.hashString(seed).toInt()
        return {
            state += 0x6d2b79f5
            var t = imul(state xor (state ushr 15), 1 or state)
            t = (t + imul(t xor (t ushr 7), 61 or t)) xor t
            ((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL).toFloat() / 4294967296f
        }
    }

    // ------------------------------------------------------------------ 时间表

    /** 每种入场一个字的时长（秒）。 */
    fun enterDuration(fx: Enter): Float = ENTER_DURATION[fx.ordinal]

    /** 字「到位」大致在入场的哪个比例（秒表里是比例，这里照 folia 返回同一个比例值）。 */
    fun enterArrival(fx: Enter): Float = ENTER_ARRIVAL[fx.ordinal]

    /** 入场的先后次序：阅读顺序；scramble / glitch 打乱；zoom / burst 从中间往两边。 */
    fun enterOrder(fx: Enter, count: Int, rand: () -> Float): FloatArray {
        val order = IntArray(count) { it }
        if (fx == Enter.SCRAMBLE || fx == Enter.GLITCH) {
            for (i in count - 1 downTo 1) {
                val j = floor(rand() * (i + 1)).toInt().coerceIn(0, i)
                val tmp = order[i]
                order[i] = order[j]
                order[j] = tmp
            }
            // order[k] = 第 k 个出场的字 → 转成「第 i 个字排第几」。
            val rank = FloatArray(count)
            order.forEachIndexed { glyph, k -> rank[glyph] = k.toFloat() }
            return rank
        }
        if (fx == Enter.ZOOM || fx == Enter.BURST) {
            val mid = (count - 1) / 2f
            return FloatArray(count) { (abs(it - mid) * 2f).roundToInt() / 2f }
        }
        return FloatArray(count) { it.toFloat() }
    }

    /**
     * 入场时间表。ranks[i] = 第 i 个字的出场名次（空白字为 -1，名次可以并列）。
     *
     * 最后一个字入场完成不晚于 deadline：先压缩 stagger，还不够再压缩单字时长（不短于 0.1 秒）。
     * [stagger] / [enterAtMs] / [deadlineMs] 同单位（毫秒）；返回值里的 duration 也是毫秒。
     */
    fun enterSchedule(
        fx: Enter,
        ranks: FloatArray,
        enterAtMs: Float,
        stagger: Float,
        deadlineMs: Float,
    ): EnterSchedule {
        var maxRank = 0f
        for (rank in ranks) maxRank = max(maxRank, rank)
        var step = max(0f, stagger) * STAGGER_FACTOR[fx.ordinal]
        var duration = enterDuration(fx) * 1000f
        val available = deadlineMs - enterAtMs
        if (step * maxRank + duration > available) {
            step = if (maxRank > 0f) max(0f, min(step, (available - duration) / maxRank)) else 0f
            if (step * maxRank + duration > available) {
                // stagger 也压到能压的程度：单字时长与间隔按比例一起缩。
                val ratio = max(0f, available) / (step * maxRank + duration)
                step *= ratio
                duration = max(100f, duration * ratio)
                if (step * maxRank + duration > available) {
                    step = if (maxRank > 0f) max(0f, (available - duration) / maxRank) else 0f
                }
            }
        }
        val start = FloatArray(ranks.size) { index ->
            val rank = ranks[index]
            if (rank < 0f) Float.NaN else enterAtMs + rank * step
        }
        val landed = FloatArray(start.size) { index -> start[index] + duration }
        return EnterSchedule(start, duration, landed)
    }

    /** 入场时间表（只给开始时刻；完整版见 [enterSchedule]）。 */
    fun scheduleEnter(
        fx: Enter,
        ranks: FloatArray,
        enterAtMs: Float,
        stagger: Float,
        deadlineMs: Float,
    ): FloatArray = enterSchedule(fx, ranks, enterAtMs, stagger, deadlineMs).start

    /** 退场时间表：逐字错开，全部在 exitAt + exitDuration 前走完（单位：毫秒）。 */
    fun exitSchedule(ranks: FloatArray, exitAtMs: Float, exitDurationMs: Float): ExitSchedule {
        var maxRank = 0f
        for (rank in ranks) maxRank = max(maxRank, rank)
        val total = max(1f, exitDurationMs)
        // folia: min(0.05 秒, total * 0.4 / maxRank)。
        val step = if (maxRank > 0f) min(50f, total * 0.4f / maxRank) else 0f
        val each = total - step * maxRank
        val start = FloatArray(ranks.size) { index ->
            val rank = ranks[index]
            if (rank < 0f) Float.NaN else exitAtMs + rank * step
        }
        val end = FloatArray(start.size) { index -> start[index] + each }
        return ExitSchedule(start, end)
    }

    /** 退场时间表（只给开始时刻；完整版见 [exitSchedule]）。 */
    fun scheduleExit(ranks: FloatArray, exitAtMs: Float, exitDurationMs: Float): FloatArray =
        exitSchedule(ranks, exitAtMs, exitDurationMs).start

    /**
     * stamp 落定时整组的震动（像素，x 分量）。
     *
     * impacts = 各次砸落的时刻（毫秒）；amplitude = 振幅（像素）。y 分量见 [stampShakeY]。
     */
    fun stampShake(timeMs: Float, impactsMs: FloatArray, amplitude: Float): Float {
        var x = 0f
        for (i in impactsMs.indices) {
            val tau = (timeMs - impactsMs[i]) / 1000f
            if (tau < 0f || tau > 0.45f) continue
            val k = amplitude * exp(-tau / 0.085f)
            x += k * sin(tau * 96f + i * 1.7f)
        }
        return x
    }

    /** [stampShake] 的 y 分量。 */
    fun stampShakeY(timeMs: Float, impactsMs: FloatArray, amplitude: Float): Float {
        var y = 0f
        for (i in impactsMs.indices) {
            val tau = (timeMs - impactsMs[i]) / 1000f
            if (tau < 0f || tau > 0.45f) continue
            val k = amplitude * exp(-tau / 0.085f)
            y += k * 0.8f * sin(tau * 77f + i * 2.3f + 1f)
        }
        return y
    }

    /**
     * 乱码字：只有 scramble 入场才换字，别的入场原样返回。
     *
     * [rand] 取 0..1（folia 那边是 `hash01(...) * 1e6` 的整数，这里换算成同一条流的 0..1）。
     */
    fun scrambleChar(fx: Enter, char: String, rand: Float): String {
        if (fx != Enter.SCRAMBLE) return char
        val table = if (FoliaHanabiLayout.hasCjk(char)) SCRAMBLE_KANA else SCRAMBLE_LATIN
        if (table.isEmpty()) return char
        val index = floor(rand * 1e6f).toInt()
        val safe = ((index % table.size) + table.size) % table.size
        return table[safe].toString()
    }

    // ------------------------------------------------------------------ 姿态

    fun restPose(out: Pose) {
        out.dx = 0f
        out.dy = 0f
        out.scaleX = 1f
        out.scaleY = 1f
        out.rotation = 0f
        out.alpha = 1f
        out.skew = 0f
        out.scramble = -1f
        out.rgbSplit = 0f
        out.blur = 0f
        out.split = 0f
        out.backside = 0f
        out.reveal = 1f
    }

    fun restSing(out: SingPose) {
        out.dx = 0f
        out.dy = 0f
        out.scale = 1f
        out.scaleX = 1f
        out.scaleY = 1f
        out.rotation = 0f
        out.flash = 0f
        out.glow = 0f
        out.color = 0f
    }

    /** 按 motion 缩放动作幅度（位移、旋转、缩放偏离 1 的部分、错切、分色）。 */
    private fun applyMotion(pose: Pose, motion: Float) {
        if (motion == 1f) return
        pose.dx *= motion
        pose.dy *= motion
        pose.rotation *= motion
        pose.skew *= motion
        pose.rgbSplit *= motion
        pose.scaleX = 1f + (pose.scaleX - 1f) * motion
        pose.scaleY = 1f + (pose.scaleY - 1f) * motion
    }

    private fun scaled(pose: Pose, scale: Float) {
        pose.scaleX = scale
        pose.scaleY = scale
    }

    /**
     * 入场：p = 这个字的入场进度 0..1；p = 1 时一定回到静止姿态。
     * timeSec = 这一段动画开始后过了多少秒（乱码翻动、故障抖动按它取帧）。
     */
    private fun enterPose(fx: Enter, p: Float, rig: Rig, timeSec: Float, motion: Float): Pose {
        val pose = scratchEnter
        restPose(pose)
        if (p >= 1f) return pose
        val q = clamp01(p)
        val r0 = rig.rand.getOrElse(0) { 0f }
        val r1 = rig.rand.getOrElse(1) { 0f }
        val r2 = rig.rand.getOrElse(2) { 0f }
        when (fx) {
            Enter.POP -> {
                // 从 0 弹到 1.2 左右再回落，压扁拉伸交替。
                val s = easeOutBack(q, 2.4f)
                scaled(pose, s)
                pose.scaleY = s * (1f + 0.14f * dampedSin(q, 14f, 3f))
                pose.scaleX = s * (1f - 0.1f * dampedSin(q, 14f, 3f))
                pose.rotation = (r0 - 0.5f) * 0.7f * (1f - easeOutCubic(q))
                pose.dy = 0.25f * (1f - easeOutCubic(q))
                pose.alpha = clamp01(q * 6f)
            }
            Enter.DROP -> {
                // 自由落体（下落时纵向拉长），着地压扁，再弹两下。
                if (q < 0.48f) {
                    val f = q / 0.48f
                    pose.dy = -2.4f * (1f - f * f)
                    pose.scaleY = 1f + 0.3f * f
                    pose.scaleX = 1f - 0.12f * f
                } else {
                    val f = (q - 0.48f) / 0.52f
                    pose.dy = -0.32f * abs(sin(f * Math.PI.toFloat() * 2f)) * exp(-3f * f) * (1f - f)
                    pose.scaleY = 1f - 0.3f * dampedCos(f, 16f, 4f)
                    pose.scaleX = 1f + 0.22f * dampedCos(f, 16f, 4f)
                }
                pose.alpha = clamp01(q * 7f)
            }
            Enter.RISE -> {
                // 从下方升起，途中纵向拉伸，到位时压扁回弹。
                val f = clamp01(q / 0.58f)
                val e = easeOutCubic(f)
                pose.dy = 1.7f * (1f - e)
                if (q < 0.58f) {
                    pose.scaleY = 1f + 0.55f * (1f - e)
                    pose.scaleX = 1f - 0.28f * (1f - e)
                } else {
                    val g = (q - 0.58f) / 0.42f
                    pose.scaleY = 1f - 0.2f * dampedSin(g, 11f, 2.5f)
                    pose.scaleX = 1f + 0.16f * dampedSin(g, 11f, 2.5f)
                    pose.dy += 0.08f * dampedSin(g, 11f, 2.5f)
                }
                pose.alpha = clamp01(q * 4f)
            }
            Enter.SPIN -> {
                val e = easeOutBack(q, 1.9f)
                pose.rotation = -2.6f * (1f - e) * if (r0 < 0.5f) 1f else -1f
                scaled(pose, 0.15f + 0.85f * e)
                pose.dx = -0.7f * (1f - easeOutCubic(q)) * rig.dirX
                pose.dy = -0.7f * (1f - easeOutCubic(q)) * rig.dirY -
                    0.3f * sin(Math.PI.toFloat() * q) * (1f - q)
                pose.alpha = clamp01(q * 4f)
            }
            Enter.WIPE -> {
                // 遮罩擦出（reveal），字本身带一点顺行方向的滑入与错切。
                val e = easeOutCubic(q)
                pose.reveal = easeOutCubic(clamp01(q / 0.8f))
                pose.dx = -0.35f * (1f - e) * rig.dirX
                pose.dy = -0.35f * (1f - e) * rig.dirY
                pose.skew = -0.3f * (1f - e)
                pose.alpha = clamp01(q * 8f)
            }
            Enter.TYPE -> {
                // 一下子出现，带一个很短的放大回落。
                pose.alpha = if (q > 0f) 1f else 0f
                val k = 1f - clamp01(q / 0.6f)
                scaled(pose, 1f + 0.3f * k * k)
            }
            Enter.SCRAMBLE -> {
                // 前 72% 乱码翻动（约每秒 22 次），定格那一下轻轻放大。
                pose.alpha = clamp01(q * 8f)
                if (q < 0.72f) {
                    val frame = floor(timeSec * 22f).toInt()
                    pose.scramble = hash01(frame, floor(r0 * 1e6f).toInt())
                    pose.dy = (hash01(frame + 7, floor(r1 * 1e6f).toInt()) - 0.5f) * 0.12f
                    pose.alpha *= 0.75f + 0.25f * hash01(frame + 13, 1)
                } else {
                    val k = 1f - (q - 0.72f) / 0.28f
                    scaled(pose, 1f + 0.16f * k * k)
                }
            }
            Enter.STRETCH -> {
                // 横向拉长到 3 倍、扁成一条，再收回并来回颤两下。
                val n = 1f - q
                val k = n * n * n
                pose.scaleX = 1f + 2f * k - 0.16f * dampedSin(q, 13f, 3f)
                pose.scaleY = 1f - 0.72f * k + 0.12f * dampedSin(q, 13f, 3f)
                pose.dx = -1.4f * k * rig.dirX
                pose.dy = -1.4f * k * rig.dirY
                pose.alpha = clamp01(q * 5f)
            }
            Enter.ELASTIC -> {
                // 从随机方向的偏移处弹簧式回位，沿运动方向轻微拉伸。
                val angle = r0 * Math.PI.toFloat() * 2f
                val spring = exp(-4.2f * q) * cos(q * Math.PI.toFloat() * 4.5f) * (1f - q)
                pose.dx = cos(angle) * 1.6f * spring
                pose.dy = sin(angle) * 1.6f * spring
                pose.rotation = (r1 - 0.5f) * 0.8f * spring
                pose.scaleX = 1f + 0.18f * abs(spring)
                pose.scaleY = 1f - 0.12f * abs(spring)
                pose.alpha = clamp01(q * 5f)
            }
            Enter.SPLIT -> {
                // 两半从两侧拼合（split 为分离量），拼上时轻轻一震。
                pose.split = 1f - easeOutExpo(clamp01(q / 0.8f))
                if (q > 0.8f) {
                    val g = (q - 0.8f) / 0.2f
                    pose.scaleX = 1f + 0.1f * dampedSin(g, 10f, 2f)
                    pose.scaleY = 1f - 0.08f * dampedSin(g, 10f, 2f)
                }
                pose.alpha = clamp01(q * 5f)
            }
            Enter.SPIRAL -> {
                val e = easeOutCubic(q)
                val radius = 3.4f * (1f - e)
                val angle = r0 * Math.PI.toFloat() * 2f + Math.PI.toFloat() * 2.5f * (1f - e)
                pose.dx = cos(angle) * radius
                pose.dy = sin(angle) * radius * 0.8f
                pose.rotation = -Math.PI.toFloat() * 2f * (1f - e) * if (r1 < 0.5f) 1f else -1f
                scaled(pose, 0.25f + 0.75f * easeOutBack(q, 1.5f))
                pose.alpha = clamp01(q * 3f)
            }
            Enter.FLIP -> {
                // 绕纵轴翻牌：从侧立（scaleX = 0）翻过背面再落到正面，翻起时略微抬高。
                val phi = Math.PI.toFloat() * 2.5f * (1f - easeOutCubic(q))
                pose.scaleX = cos(phi)
                pose.backside = if (pose.scaleX < 0f) 1f else 0f
                pose.scaleY = 1f + 0.08f * sin(phi)
                pose.dy = -0.3f * sin(Math.PI.toFloat() * q) * (1f - q)
                pose.alpha = clamp01(q * 6f)
            }
            Enter.GLITCH -> {
                // 前 80% 逐帧跳动：横向错位、RGB 分色、错切、偶尔闪没；之后稳定。
                if (q < 0.8f) {
                    val frame = floor(timeSec * 24f).toInt()
                    val seed = floor(r0 * 1e6f).toInt()
                    val intensity = 1f - q / 0.8f
                    val h1 = hash01(frame, seed)
                    val h2 = hash01(frame, seed + 1)
                    val h3 = hash01(frame, seed + 2)
                    val h4 = hash01(frame, seed + 3)
                    pose.dx = if (h2 > 0.35f) (h1 - 0.5f) * 0.9f * intensity else 0f
                    pose.rgbSplit = (0.05f + 0.13f * h3) * intensity
                    pose.skew = if (h4 > 0.7f) (h1 - 0.5f) * 0.9f * intensity else 0f
                    pose.scaleX = if (h2 > 0.82f) 1f + 0.4f * intensity else 1f
                    pose.alpha = clamp01(q * 10f) * if (hash01(frame, seed + 4) > 0.18f) 1f else 0.25f
                }
            }
            Enter.STAMP -> {
                // 从 2.6 倍加速砸下，落定瞬间压扁、回弹（整组震动由 stampShake 给）。
                if (q < STAMP_IMPACT) {
                    val f = q / STAMP_IMPACT
                    scaled(pose, 2.6f - 1.6f * easeInQuad(f))
                    pose.rotation = (r0 - 0.5f) * 0.35f * (1f - f)
                    pose.alpha = clamp01(f * 2.2f)
                } else {
                    val f = (q - STAMP_IMPACT) / (1f - STAMP_IMPACT)
                    pose.scaleX = 1f + 0.22f * dampedCos(f, 17f, 4f)
                    pose.scaleY = 1f - 0.22f * dampedCos(f, 17f, 4f)
                }
            }
            Enter.WAVE -> {
                val n = 1f - q
                val k = n.pow(1.5f)
                pose.dy = 1.1f * k * cos(q * Math.PI.toFloat() * 3f)
                pose.rotation = 0.4f * k * sin(q * Math.PI.toFloat() * 3f)
                pose.scaleY = 1f + 0.18f * k * sin(q * Math.PI.toFloat() * 3f + 0.6f)
                pose.alpha = clamp01(q * 4f)
            }
            Enter.ZOOM -> {
                // 从镜头前（大、糊）拉回原位：离中心越远的字放大时甩得越远。
                val e = easeOutExpo(q)
                val k = 1.8f * (1f - e)
                scaled(pose, 1f + k * 1.5f)
                pose.dx = -rig.toCenterX * k
                pose.dy = -rig.toCenterY * k
                pose.blur = (1f - q).pow(1.4f)
                pose.alpha = clamp01(q * 3.5f)
            }
            Enter.BURST -> {
                // 从文字组中心炸开：冲过原位再回来，边飞边转。
                val e = easeOutBack(q, 1.8f)
                pose.dx = rig.toCenterX * (1f - e)
                pose.dy = rig.toCenterY * (1f - e)
                scaled(pose, 0.2f + 0.8f * easeOutBack(clamp01(q * 1.3f), 1.6f))
                pose.rotation = (r2 - 0.5f) * 4f * (1f - easeOutCubic(q))
                pose.alpha = clamp01(q * 6f)
            }
        }
        applyMotion(pose, motion)
        return pose
    }

    /** 退场：p = 这个字的退场进度 0..1；p = 0 为静止姿态，p = 1 时 alpha 一定为 0。 */
    private fun exitPose(
        fx: Exit,
        p: Float,
        rig: Rig,
        timeSec: Float,
        motion: Float,
        slideDistance: Float,
    ): Pose {
        val pose = scratchExit
        restPose(pose)
        if (p <= 0f) return pose
        val q = clamp01(p)
        val r0 = rig.rand.getOrElse(0) { 0f }
        val r1 = rig.rand.getOrElse(1) { 0f }
        val r2 = rig.rand.getOrElse(2) { 0f }
        when (fx) {
            Exit.ASCEND -> {
                // 先轻轻下沉蓄力，再加速向上飞，纵向拉长。
                val e = easeInCubic(q)
                val dip = if (q < 0.22f) sin((q / 0.22f) * Math.PI.toFloat()) * 0.12f else 0f
                pose.dy = dip - 2.8f * e
                pose.dx = (r0 - 0.5f) * 0.7f * e
                pose.rotation = (r1 - 0.5f) * 0.5f * e
                pose.scaleY = 1f + 0.45f * e
                pose.scaleX = 1f - 0.22f * e
                pose.alpha = 1f - easeInQuad(q)
            }
            Exit.SCATTER -> {
                // 以文字组中心向外散开，带随机偏转、旋转、缩小。
                var ox = -rig.toCenterX + (r0 - 0.5f) * 2f
                var oy = -rig.toCenterY + (r1 - 0.5f) * 2f
                val len = kotlin.math.hypot(ox, oy)
                if (len == 0f) {
                    ox = 1f
                    oy = 0f
                } else {
                    ox /= len
                    oy /= len
                }
                val e = easeOutCubic(q)
                val dist = 2.4f + r2 * 1.8f
                pose.dx = ox * dist * e
                pose.dy = oy * dist * e
                pose.rotation = (r1 - 0.5f) * 3.2f * e
                scaled(pose, 1f - 0.65f * e)
                pose.alpha = 1f - q.pow(1.6f)
            }
            Exit.SHRINK -> {
                // 先鼓一下，再加速缩成点。
                val s = if (q < 0.2f) {
                    1f + 0.16f * sin((q / 0.2f) * Math.PI.toFloat() / 2f)
                } else {
                    1.16f * (1f - easeInBack((q - 0.2f) / 0.8f, 1.4f))
                }
                scaled(pose, max(0f, s))
                pose.rotation = (r0 - 0.5f) * 0.9f * q
                pose.alpha = if (q > 0.8f) (1f - q) / 0.2f else 1f
            }
            Exit.SLIDE -> {
                // 沿排版方向先回拉再甩出，越快拉得越长、越斜。
                val e = easeInBack(q, 1.6f)
                pose.dx = rig.dirX * slideDistance * e
                pose.dy = rig.dirY * slideDistance * e
                pose.scaleX = 1f + 0.45f * easeInQuad(q) * abs(rig.dirX)
                pose.scaleY = 1f + 0.45f * easeInQuad(q) * abs(rig.dirY)
                pose.skew = -0.45f * easeInQuad(q) * (if (rig.dirX < 0f) -1f else 1f)
                pose.alpha = 1f - clamp01((q - 0.45f) / 0.55f).pow(1.5f)
            }
            Exit.DISSOLVE -> {
                // 碎成火花：闪着淡出、略胀大上浮，重影发散。
                val frame = floor(timeSec * 20f).toInt()
                val flicker = hash01(frame, floor(r0 * 1e6f).toInt())
                pose.alpha = (1f - q).pow(1.3f) * (1f - 0.45f * q * flicker)
                scaled(pose, 1f + 0.14f * easeOutQuad(q))
                pose.dy = -0.35f * easeOutQuad(q)
                pose.blur = q
            }
            Exit.FALL -> {
                // 像柳火一样垂落：加速下坠、左右轻摆、拉长、慢慢淡掉。
                val e = easeInQuad(q)
                pose.dy = 3f * e
                pose.dx = 0.28f * sin(q * Math.PI.toFloat() * 2f + r0 * 6f) * q
                pose.rotation = (r1 - 0.5f) * 1.2f * e
                pose.scaleY = 1f + 0.4f * e
                pose.scaleX = 1f - 0.25f * e
                pose.alpha = 1f - q.pow(1.6f)
            }
            Exit.BLINK -> {
                // 亮—灭—亮—灭，亮的时间越来越短，最后熄灭。
                val on = q < 0.14f || (q >= 0.24f && q < 0.4f) || (q >= 0.5f && q < 0.6f) ||
                    (q >= 0.7f && q < 0.76f) || (q >= 0.82f && q < 0.85f)
                pose.alpha = if (on && q < 1f) 1f else 0f
                scaled(pose, 1f + if (on) 0.05f * q else 0f)
            }
        }
        if (q >= 1f) pose.alpha = 0f
        applyMotion(pose, motion)
        return pose
    }

    /** 色块退场用：把退场进度 p 的姿态写进 out（不共用内部 scratch，可与主渲染并发求值）。 */
    fun exitPoseInto(
        fx: Exit,
        p: Float,
        rig: Rig,
        timeSec: Float,
        motion: Float,
        slideDistance: Float,
        out: Pose,
    ) {
        copyPose(exitPose(fx, p, rig, timeSec, motion, slideDistance), out)
    }

    private fun copyPose(from: Pose, to: Pose) {
        to.dx = from.dx
        to.dy = from.dy
        to.scaleX = from.scaleX
        to.scaleY = from.scaleY
        to.rotation = from.rotation
        to.alpha = from.alpha
        to.skew = from.skew
        to.scramble = from.scramble
        to.rgbSplit = from.rgbSplit
        to.blur = from.blur
        to.split = from.split
        to.backside = from.backside
        to.reveal = from.reveal
    }

    /** 强调：u = 被唱到后过了多少秒（< 0 为还没唱到），duration = 这个字被唱的时长。 */
    private fun singPoseOf(fx: Sing, u: Float, duration: Float, rand: Float, motion: Float): SingPose {
        val pose = scratchSing
        restSing(pose)
        if (u < 0f || fx == Sing.NONE) return pose
        val hold = max(duration, 0.12f)
        // 唱的时候保持、唱完 0.35 秒内收起的包络。
        val envelope = clamp01(u / 0.08f) * (1f - clamp01((u - hold) / 0.35f))
        when (fx) {
            Sing.BOUNCE -> {
                val t = 0.3f
                if (u < t) {
                    pose.dy = -0.26f * sin((u / t) * Math.PI.toFloat())
                } else if (u < t + 0.16f) {
                    pose.dy = -0.06f * sin(((u - t) / 0.16f) * Math.PI.toFloat())
                }
                val land = u - t
                if (land >= 0f && land < 0.3f) {
                    val f = land / 0.3f
                    pose.scaleY = 1f - 0.14f * dampedCos(f, 14f, 3f)
                    pose.scaleX = 1f + 0.1f * dampedCos(f, 14f, 3f)
                } else if (u < t) {
                    pose.scaleY = 1f + 0.08f * sin((u / t) * Math.PI.toFloat())
                }
            }
            Sing.FLASH -> {
                pose.flash = exp(-u / 0.16f)
                pose.scale = 1f + 0.2f * exp(-u / 0.1f) * clamp01(u / 0.03f)
            }
            Sing.SWELL -> {
                pose.scale = 1f + 0.24f * easeOutBack(clamp01(u / 0.18f), 2f) * (1f - clamp01((u - hold) / 0.35f))
            }
            Sing.SHAKE -> {
                val decay = exp(-max(0f, u - hold) / 0.08f)
                val k = clamp01(u / 0.04f) * decay * if (u < hold + 0.4f) 1f else 0f
                pose.dx = 0.06f * sin(u * 61f + rand * 9f) * k
                pose.dy = 0.04f * sin(u * 47f + rand * 5f) * k
                pose.rotation = 0.08f * sin(u * 53f + rand * 7f) * k
            }
            Sing.JUMP -> {
                val t = 0.42f
                if (u < t) {
                    val f = u / t
                    pose.dy = -0.5f * sin(f * Math.PI.toFloat())
                    pose.rotation = (if (rand < 0.5f) 1f else -1f) * 0.22f * sin(f * Math.PI.toFloat() * 2f) * (1f - f)
                    pose.scaleY = 1f + 0.2f * sin(f * Math.PI.toFloat()) * (1f - f)
                    pose.scaleX = 1f - 0.12f * sin(f * Math.PI.toFloat()) * (1f - f)
                } else if (u < t + 0.35f) {
                    val f = (u - t) / 0.35f
                    pose.scaleY = 1f - 0.2f * dampedCos(f, 13f, 3f)
                    pose.scaleX = 1f + 0.16f * dampedCos(f, 13f, 3f)
                }
            }
            Sing.GLOW -> {
                pose.glow = envelope
                pose.flash = 0.35f * envelope
                pose.scale = 1f + 0.07f * envelope
            }
            Sing.UNDERLINE -> {
                // 下划线由文字引擎单独画；字本身只轻轻抬起。
                pose.dy = -0.05f * envelope
            }
            Sing.COLOR -> {
                pose.color = clamp01(u / 0.1f)
                pose.scale = 1f + 0.14f * exp(-u / 0.12f) * clamp01(u / 0.03f)
            }
            Sing.NONE -> Unit
        }
        if (motion != 1f) {
            pose.dx *= motion
            pose.dy *= motion
            pose.rotation *= motion
            pose.scale = 1f + (pose.scale - 1f) * motion
            pose.scaleX = 1f + (pose.scaleX - 1f) * motion
            pose.scaleY = 1f + (pose.scaleY - 1f) * motion
        }
        return pose
    }

    /**
     * 叠加：enter ∘ exit（位移相加、缩放相乘、透明度相乘，特殊字段取非静止的一方）。结果写进 out。
     */
    fun combinePoses(a: Pose, b: Pose, out: Pose) {
        val dx = a.dx + b.dx
        val dy = a.dy + b.dy
        val scaleX = a.scaleX * b.scaleX
        val scaleY = a.scaleY * b.scaleY
        val rotation = a.rotation + b.rotation
        val alpha = a.alpha * b.alpha
        val skew = a.skew + b.skew
        val scramble = if (a.scramble >= 0f) a.scramble else b.scramble
        val rgbSplit = a.rgbSplit + b.rgbSplit
        val blur = max(a.blur, b.blur)
        val split = max(a.split, b.split)
        val backside = max(a.backside, b.backside)
        val reveal = min(a.reveal, b.reveal)
        out.dx = dx
        out.dy = dy
        out.scaleX = scaleX
        out.scaleY = scaleY
        out.rotation = rotation
        out.alpha = alpha
        out.skew = skew
        out.scramble = scramble
        out.rgbSplit = rgbSplit
        out.blur = blur
        out.split = split
        out.backside = backside
        out.reveal = reveal
    }

    /**
     * 求某个字在 timeMs 的姿态：enterPose ∘ exitPose（combinePoses）+ singPose（仅当已落定）。
     *
     * @param lagMs 硬阴影用：往后错开一点时间求姿态（阴影跟随后再到位）。
     * @return 这个字此刻是否可见。
     */
    fun evaluate(
        rig: Rig,
        enter: Enter,
        sing: Sing,
        exit: Exit,
        schedule: Schedule,
        timeMs: Float,
        motion: Float,
        slideDistance: Float,
        pose: Pose,
        singPose: SingPose,
        lagMs: Float = 0f,
    ): Boolean {
        val t = timeMs - lagMs
        val enterStart = if (rig.index in schedule.enterAtMs.indices) {
            schedule.enterAtMs[rig.index]
        } else {
            Float.NaN
        }
        val exitStart = if (rig.index in schedule.exitStartMs.indices) {
            schedule.exitStartMs[rig.index]
        } else {
            schedule.exitAtMs
        }
        val exitEnd = if (rig.index in schedule.exitEndMs.indices) {
            schedule.exitEndMs[rig.index]
        } else {
            schedule.exitAtMs + schedule.exitDurationMs
        }
        if (!(t >= enterStart) || t >= exitEnd) {
            // 不可见时也回到确定的状态（不能带着上一次求值的残留）。
            restPose(pose)
            pose.alpha = 0f
            restSing(singPose)
            return false
        }
        val landed = if (rig.index in schedule.landedMs.indices) schedule.landedMs[rig.index] else enterStart
        val enterDurationMs = if (schedule.enterDurationMs > 0f) schedule.enterDurationMs else 1f
        val a = enterPose(enter, (t - enterStart) / max(1e-3f, enterDurationMs), rig, (t - enterStart) / 1000f, motion)
        val span = exitEnd - exitStart
        val b = exitPose(
            exit,
            if (span > 0f) (t - exitStart) / span else 0f,
            rig,
            (t - exitStart) / 1000f,
            motion,
            slideDistance,
        )
        combinePoses(a, b, pose)
        if (t >= landed) {
            val sp = singPoseOf(
                sing,
                (t - rig.startMs) / 1000f,
                (rig.endMs - rig.startMs) / 1000f,
                rig.rand.getOrElse(3) { 0f },
                motion,
            )
            singPose.dx = sp.dx
            singPose.dy = sp.dy
            singPose.scale = sp.scale
            singPose.scaleX = sp.scaleX
            singPose.scaleY = sp.scaleY
            singPose.rotation = sp.rotation
            singPose.flash = sp.flash
            singPose.glow = sp.glow
            singPose.color = sp.color
        } else {
            restSing(singPose)
        }
        return pose.alpha > 0.002f
    }
}
