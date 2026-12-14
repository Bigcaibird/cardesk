package com.cardesk.launcher.core.media

import kotlin.math.max
import kotlin.math.min

/**
 * 节拍的**画面**算法（移植自 folia 的 dioramaBeatRipples / machi/engine/beatFx）。
 *
 * 与 [FoliaBeatClock] 的分工：那边管**什么时候、多重**（包络），这边管**画成什么样**。
 * 全部是纯计算，绘制在 `ui/pages/ScenePage.kt`。
 *
 * 时间单位统一用**秒**。
 */
object FoliaBeatMotion {

    // ------------------------------------------------------------------ 逐字跳拍

    /** 正在唱的字每拍往上跳多少（单位：行高；folia: DIORAMA_LYRIC_HOP_BEAT）。 */
    const val HOP_BEAT = 0.25f

    /** 小节第一拍跳多少（folia: DIORAMA_LYRIC_HOP_DOWNBEAT）。 */
    const val HOP_DOWNBEAT = 0.4f

    /** 跳的上限（folia: DIORAMA_LYRIC_HOP_MAX）—— 强度调大时也只是一跳，不会飞出画面。 */
    const val HOP_MAX = 0.8f

    /**
     * 正在唱的字随拍跳多少行高（folia: resolveDioramaLyricHop）。
     *
     * 包络衰减时自然落回，所以不需要额外的弹簧。
     */
    fun lyricHop(beat: Float, downbeat: Float): Float = min(
        HOP_MAX,
        max(0f, beat) * HOP_BEAT + max(0f, downbeat) * HOP_DOWNBEAT,
    )

    // ------------------------------------------------------------------ 分组轮流亮起

    /** 分几组轮流（folia: MACHI_NEON_GROUPS）。 */
    const val GROUPS = 3

    /** 每组亮起多久、暗下多久（秒；folia: MACHI_BEAT.neon.attack / fall）。 */
    const val SWELL_ATTACK_SEC = 0.4f
    const val SWELL_FALL_SEC = 1.5f

    /** 一组的寿命（秒）—— 超过它的拍点不再参与。 */
    const val SWELL_LIFE_SEC = SWELL_ATTACK_SEC + SWELL_FALL_SEC

    /** 亮起时涨多少、别的组跟着暗多少（folia: MACHI_BEAT.neon.lift / contrast）。 */
    const val SWELL_LIFT = 0.2f
    const val SWELL_CONTRAST = 0.2f

    /**
     * 慢慢亮起、再慢慢暗下的一下（0..1；folia: machiSwell）。
     *
     * 前 attack 秒升上去、后 fall 秒落回来，两头都是缓的 —— 整条街的亮度不会跟着一跳一跳。
     */
    fun swell(ageSec: Float, attack: Float = SWELL_ATTACK_SEC, fall: Float = SWELL_FALL_SEC): Float {
        if (ageSec < 0f || ageSec >= attack + fall) return 0f
        if (ageSec < attack) {
            val u = ageSec / attack
            return u * u * (3f - 2f * u)
        }
        val u = (ageSec - attack) / fall
        return 1f - u * u * (3f - 2f * u)
    }

    /**
     * 每组这一刻有多亮（0..），写成倍数（1 是常态；folia: writeNeonFrame）。
     *
     * 每组倍数 = 1 + 强度 ×（lift × 这组 + contrast ×（这组 − 平均））：
     * 三组一样亮时 contrast 那项为零，所以只是**轮流**，整体不会变暗。
     */
    fun groupMultiplier(swells: FloatArray, strength: Float): FloatArray {
        var mean = 0f
        for (v in swells) mean += v
        mean /= swells.size.coerceAtLeast(1)
        return FloatArray(swells.size) { i ->
            max(0f, 1f + strength * (SWELL_LIFT * swells[i] + SWELL_CONTRAST * (swells[i] - mean)))
        }
    }
}
