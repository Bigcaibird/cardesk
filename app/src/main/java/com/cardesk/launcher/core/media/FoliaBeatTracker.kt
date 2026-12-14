package com.cardesk.launcher.core.media

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 在线**起拍追踪**（folia 用的是离线 beat_this 模型 + 鼓点分离，本机没有，这里用实时频谱近似）。
 *
 * 输入是 [com.cardesk.launcher.core.audio.SpectrumAnalyzer] 的 10Hz 频谱帧，输出是
 * [FoliaBeatClock.Event]：每帧最多一个拍点，带**多重**（超阈值的相对幅度）、
 * **三段占比**（低 / 中 / 高频各占这一下多少）与**是否小节第一拍**。
 *
 * 判定参数与 `core/ambient/AmbientMotion` 的起拍判定保持一致
 * （低频慢包络 + 自适应阈值 + 绝对下限 + 最短间隔），这样歌词和氛围灯的律动是同一套拍。
 *
 * 采样只有 10Hz，所以：
 * - 最短间隔 240ms 实际会被抬到 300ms（3 帧），八分音符不会被当成两次起拍；
 * - 拍点时间统一回退半个采样间隔（[ONSET_BIAS_SEC]），抵消「帧到得比声音晚」的平均误差。
 *
 * 时间单位：毫秒（曲目时间）。
 */
object FoliaBeatTracker {

    /** 低频取前几段（与 `AmbientPalette.BASS_BANDS` 一致）。 */
    const val BASS_BANDS = 4

    /** 低频之后到这一段算中频，其余算高频。 */
    const val MID_END = 12

    /** 低频慢包络的时间常数（毫秒）。 */
    const val BASS_TAU_MS = 160f

    /** 起拍判定的绝对下限（低于这个不算，避免底噪一直闪）。 */
    const val BEAT_FLOOR = 0.12f

    /**
     * 起拍判定：低频要比慢包络**高出这么多**才算「比刚才更响」。
     *
     * `AmbientMotion` 用的是倍率（1.25 倍），那套在频段被 dB 标定顶到高位时永远达不到
     * —— 实测这首曲子低频一直挂在 0.7~0.95，1.25 倍要求再涨 0.2，等于要求 +11dB。
     * 这里改成**上升量**：dB 标定下 0.08 ≈ 4dB，正好是鼓点相对持续音的量级。
     */
    const val BEAT_RISE_RATIO = 0.1f

    /** 上升量的绝对下限（低频很轻时至少要涨这么多）。 */
    const val BEAT_RISE_MIN = 0.05f

    /** 涨多少算满强度的拍（dB 标定下约 11dB）。 */
    const val BEAT_IMPACT_FULL_RISE = 0.2f

    /** 起拍最短间隔（毫秒）。 */
    const val BEAT_MIN_GAP_MS = 240L

    /** 几拍一个小节。 */
    const val BEATS_PER_BAR = 4

    /** 拍间隔落在这个范围（秒）之外的不进周期估计。 */
    const val MIN_PERIOD_SEC = 0.3f
    const val MAX_PERIOD_SEC = 1.2f

    /** 周期估计用最近几个间隔。 */
    const val MAX_INTERVALS = 8

    /** 至少攒够几个间隔才算「有节奏」（folia: rhythmic=false 的小节不触发效果）。 */
    const val RHYTHM_MIN_INTERVALS = 3

    /** 拍点时间回退半个采样间隔（秒）。 */
    const val ONSET_BIAS_SEC = 0.05f

    class State {
        var bassSlow: Float = 0f
        var lastFrameMs: Long = Long.MIN_VALUE
        var lastOnsetMs: Long = Long.MIN_VALUE
        /** 估计出来的拍周期（秒）；0 = 还不知道。 */
        var periodSec: Float = 0f
        /** 已经过了几拍（漏拍按周期补齐，保证小节相位不乱）。 */
        var beatIndex: Int = 0
        val intervals = ArrayDeque<Float>()
    }

    fun reset(state: State) {
        state.bassSlow = 0f
        state.lastFrameMs = Long.MIN_VALUE
        state.lastOnsetMs = Long.MIN_VALUE
        state.periodSec = 0f
        state.beatIndex = 0
        state.intervals.clear()
    }

    /**
     * 喂一帧频谱，返回这一帧新起的拍点（没有就 null）。
     *
     * @param bands 0..1 的频段能量（24 段）。
     * @param heardMs 这一帧对应的曲目时间。
     */
    fun onFrame(state: State, bands: FloatArray, heardMs: Long): FoliaBeatClock.Event? {
        if (bands.isEmpty()) return null
        val dtMs = if (state.lastFrameMs == Long.MIN_VALUE) {
            0f
        } else {
            (heardMs - state.lastFrameMs).coerceIn(1L, 400L).toFloat()
        }
        state.lastFrameMs = heardMs

        val bass = max(0f, min(1f, peak(bands, 0, BASS_BANDS)))
        val bassSlow = state.bassSlow + (bass - state.bassSlow) * (1f - exp(-dtMs / BASS_TAU_MS))
        state.bassSlow = bassSlow

        val rise = bass - bassSlow
        if (bass <= BEAT_FLOOR || rise <= max(BEAT_RISE_MIN, bassSlow * BEAT_RISE_RATIO)) return null
        val previous = state.lastOnsetMs
        if (previous != Long.MIN_VALUE && heardMs - previous <= BEAT_MIN_GAP_MS) return null
        state.lastOnsetMs = heardMs

        // 多重：比慢包络高出多少 —— dB 标定下涨 0.2（约 11dB）算满强度，
        // 稳态低音不会被一直当成重拍。
        val impact = ((bass - bassSlow) / BEAT_IMPACT_FULL_RISE).coerceIn(0f, 1f)

        var missed = 0
        if (previous != Long.MIN_VALUE) {
            val interval = (heardMs - previous) / 1000f
            if (interval in MIN_PERIOD_SEC..(MAX_PERIOD_SEC * 2f)) {
                state.intervals.addLast(interval)
                while (state.intervals.size > MAX_INTERVALS) state.intervals.removeFirst()
                state.periodSec = median(state.intervals)
            }
            if (state.periodSec > 0f) {
                missed = (interval / state.periodSec).roundToInt().minus(1).coerceIn(0, 3)
            }
        }
        state.beatIndex += 1 + missed

        return FoliaBeatClock.Event(
            tSec = heardMs / 1000f - ONSET_BIAS_SEC,
            kind = if (state.beatIndex % BEATS_PER_BAR == 0) {
                FoliaBeatClock.Kind.DOWNBEAT
            } else {
                FoliaBeatClock.Kind.BEAT
            },
            impact = impact,
            low = share(bands, 0, BASS_BANDS),
            mid = share(bands, BASS_BANDS, MID_END),
            high = share(bands, MID_END, bands.size),
            rhythmic = state.intervals.size >= RHYTHM_MIN_INTERVALS,
        )
    }

    private fun peak(bands: FloatArray, from: Int, to: Int): Float {
        val end = min(to, bands.size)
        var out = 0f
        for (i in from until end) if (bands[i] > out) out = bands[i]
        return out
    }

    private fun mean(bands: FloatArray, from: Int, to: Int): Float {
        val end = min(to, bands.size)
        if (end <= from) return 0f
        var sum = 0f
        for (i in from until end) sum += bands[i]
        return sum / (end - from)
    }

    /** 这一段在整帧里的占比（三段各自按均值算，和为 1）。 */
    private fun share(bands: FloatArray, from: Int, to: Int): Float {
        val low = mean(bands, 0, BASS_BANDS)
        val mid = mean(bands, BASS_BANDS, MID_END)
        val high = mean(bands, MID_END, bands.size)
        val sum = low + mid + high
        if (sum <= 1e-6f) return 0f
        return mean(bands, from, to) / sum
    }

    private fun median(values: Collection<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
    }
}
