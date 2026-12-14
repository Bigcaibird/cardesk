package com.cardesk.launcher.core.media

import kotlin.math.exp
import kotlin.math.max

/**
 * 节拍**时钟**（移植自 folia 的 services/beatFx/clock.ts）。
 *
 * 走一张升序的拍点表，按「听到的播放时间」把跨过的拍点变成两个衰减包络：
 * [State.beatImpact] 每拍都涨、[State.downbeatImpact] 只在小节第一拍涨。
 * 纯计算，不碰 Android；调用方自己推进（每帧一次 [step]），再把包络写到画面上。
 *
 * 衰减按**墙上时间**算，所以暂停时这一拍的冲击会自己落下去，而不是冻在半空。
 *
 * 时间单位统一用**秒**（folia 原样）。
 */
object FoliaBeatClock {

    enum class Kind { BEAT, DOWNBEAT }

    /** 一个拍点。 */
    data class Event(
        /** 距曲目开头的秒数。 */
        val tSec: Float,
        val kind: Kind,
        /** 这一拍有多重（0..1）；null = 没有重音数据，一律按满强度。 */
        val impact: Float? = null,
        /** 这一拍的低 / 中 / 高频占比（三者之和为 1）；null = 没有。 */
        val low: Float? = null,
        val mid: Float? = null,
        val high: Float? = null,
        /** false = 这一小节没有节奏（只有长音），这一拍不触发效果；null = 没有数据。 */
        val rhythmic: Boolean? = null,
    )

    /** 弱拍也至少涨到这么高：看得见，只是弱一点（folia: BEAT_FX_WEAK_BEAT_FLOOR）。 */
    const val WEAK_BEAT_FLOOR = 0.35f

    /**
     * 包络形状（folia: BEAT_FX_BEAT_DECAY_MS / DOWNBEAT_DECAY_MS）。
     *
     * 160ms 是把 mockup 的 300ms 收短后的值 —— 160 BPM 下每一拍都能单独落地，
     * 不会和下一拍糊成一片。
     */
    const val BEAT_DECAY_MS = 160f
    const val DOWNBEAT_DECAY_MS = 200f

    /** 听到的时间一次跳超过这么久（或倒退）就算 seek（folia: BEAT_FX_SEEK_THRESHOLD_SEC）。 */
    const val SEEK_THRESHOLD_SEC = 0.3f

    /** 衰减指数上的常数（folia 里写死的 2.3）。 */
    private const val DECAY_RATE = 2.3f

    class State(
        events: List<Event> = emptyList(),
        /** 整首曲子的动态缩放（0.45..1）；没有重音数据时为 1。 */
        var trackScale: Float = 1f,
    ) {
        var events: List<Event> = events
        /** 下一个还没触发的拍点下标。 */
        var cursor: Int = 0
        /** 上一步听到的时间；第一步之前 / 重置之后为 null。 */
        var lastTime: Float? = null
        var beatImpact: Float = 0f
        var downbeatImpact: Float = 0f
        /** 每触发一个拍点翻一次号，镜头/位移靠它左右摆。 */
        var rotationSign: Float = 1f
        var firedBeats: Int = 0
        var firedDownbeats: Int = 0
        /** 最近一次触发的拍点时间（诊断用）。 */
        var lastFiredT: Float? = null
        var lastBeat: Event? = null
        var lastDownbeat: Event? = null

        /** 换歌：拍点表与计数清零。 */
        fun reset(events: List<Event> = emptyList()) {
            this.events = events
            cursor = 0
            lastTime = null
            beatImpact = 0f
            downbeatImpact = 0f
            rotationSign = 1f
            firedBeats = 0
            firedDownbeats = 0
            lastFiredT = null
            lastBeat = null
            lastDownbeat = null
        }
    }

    /** 这一拍的包络峰值（folia: resolveBeatFxAccentGain）。 */
    fun accentGain(event: Event?, trackScale: Float): Float {
        if (event?.rhythmic == false) return 0f
        val impact = event?.impact ?: return trackScale
        return (WEAK_BEAT_FLOOR + (1f - WEAK_BEAT_FLOOR) * impact) * trackScale
    }

    /** 第一个时间**严格晚于** time 的拍点下标（二分，folia: findNextBeatFxEvent）。 */
    fun findNextEvent(events: List<Event>, time: Float): Int {
        var low = 0
        var high = events.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (events[mid].tSec <= time) low = mid + 1 else high = mid
        }
        return low
    }

    /** 触发一个拍点：[heardSec] 相对拍点越晚，包络起点越低（folia stepBeatFxClock 的循环体）。 */
    fun fire(state: State, event: Event, heardSec: Float) {
        val lateMs = max(0f, heardSec - event.tSec) * 1000f
        val gain = accentGain(event, state.trackScale)
        state.beatImpact = max(
            state.beatImpact,
            gain * exp(-lateMs / BEAT_DECAY_MS * DECAY_RATE),
        )
        state.rotationSign = -state.rotationSign
        state.lastFiredT = event.tSec
        if (event.kind == Kind.DOWNBEAT) {
            state.downbeatImpact = max(
                state.downbeatImpact,
                gain * exp(-lateMs / DOWNBEAT_DECAY_MS * DECAY_RATE),
            )
            state.firedDownbeats += 1
            state.lastDownbeat = event
        } else {
            state.lastBeat = event
        }
        // 小节第一拍也算一拍，两个计数都加。
        state.firedBeats += 1
    }

    /**
     * 推进一帧（folia: stepBeatFxClock）。
     *
     * @param heardSec 现在听到的曲目时间；null = 没在播（包络继续衰减，位置忘掉，恢复播放时重新对齐）。
     * @param dtSec 距上一帧的墙上时间。
     */
    fun step(state: State, heardSec: Float?, dtSec: Float) {
        val dtMs = max(0f, dtSec) * 1000f
        state.beatImpact *= exp(-dtMs / BEAT_DECAY_MS * DECAY_RATE)
        state.downbeatImpact *= exp(-dtMs / DOWNBEAT_DECAY_MS * DECAY_RATE)
        if (state.beatImpact < 1e-4f) state.beatImpact = 0f
        if (state.downbeatImpact < 1e-4f) state.downbeatImpact = 0f

        if (heardSec == null || !heardSec.isFinite()) {
            state.lastTime = null
            return
        }

        val previous = state.lastTime
        state.lastTime = heardSec
        if (previous == null || heardSec - previous < 0f || heardSec - previous > SEEK_THRESHOLD_SEC) {
            // seek 只挪游标、不触发 —— 跳到歌中间不会一口气爆出一串拍。
            state.cursor = findNextEvent(state.events, heardSec)
            return
        }

        while (state.cursor < state.events.size && state.events[state.cursor].tSec <= heardSec) {
            fire(state, state.events[state.cursor], heardSec)
            state.cursor += 1
        }
    }
}
