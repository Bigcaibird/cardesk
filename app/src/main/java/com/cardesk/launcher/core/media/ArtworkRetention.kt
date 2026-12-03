package com.cardesk.launcher.core.media

/**
 * 卡片封面**粘性**判据（纯逻辑，无 Android 依赖，可 JVM 单测）。
 *
 * ## 为什么要有这个文件
 *
 * 真车诊断包（2.0.16-preview 4377）里，导航页音乐卡的封面在**同一首歌内**
 * 每 0.3~1.5s 跳一次：真封面 → 占位音符 → 真封面。会话元数据本身没换歌，
 * 变的是**车机蓝牙栈的补发节奏** —— A2DP / AVRCP 的元数据是分多次 publish 的，
 * 同一次会话里会交替出现：
 *
 * - 「完整元数据」：`METADATA_KEY_TITLE` + `ARTIST` + `ALBUM_ART`，有图；
 * - 「描述型元数据」：只有 `DISPLAY_DESCRIPTION` / `DISPLAY_SUBTITLE`，**没有图**。
 *
 * 我们的取值链是「一个样本解析一次」（[MusicSessionTracker] 的 `pushMetadata`），
 * 于是这个样本 `artwork = null` → 卡片立刻退回占位图；下个样本又带图 → 再换回来。
 *
 * 歌名早就有「稳定优先」（不稳定标题 / 歌词型来源不会顶掉上一首），
 * **封面没有**，这就是根因。判据放在这里而不是直接写进 tracker，是为了能在
 * JVM 单测里把边界钉死（蓝牙栈的行为在模拟器上复现不了）。
 *
 * ## 判据为什么这么保守
 *
 * 「沿用上一份封面」只在**确定为同一首歌的同一次播放**时才允许：
 * 包名一致、歌名一致，并且调用方已经判定「没换歌」（[trackChanged] 为 false，
 * 里面含时长抖动 >2s、mediaId 变化两重判断）。任一条件不满足就老老实实退回占位图 ——
 * 宁可短暂没有图，也不能把上一首的封面挂在新歌上。
 */
object ArtworkRetention {

    /** 排障日志里「这张图是沿用上一份样本」的标记（[MusicSessionTracker] 的 `artFrom`）。 */
    const val FROM_STICKY = "沿用"

    /**
     * 这次样本能不能沿用上一份封面。
     *
     * @param prevPkg 上一次样本（= 当前 [MusicModel.TrackInfo]）的来源包名
     * @param prevTitle 上一次样本的歌名（已过「稳定优先」）
     * @param pkg 这次样本的来源包名
     * @param title 这次样本的歌名（已过「稳定优先」）
     * @param trackChanged 调用方判定的「换歌」
     */
    fun sameSong(
        prevPkg: String?,
        prevTitle: String?,
        pkg: String?,
        title: String?,
        trackChanged: Boolean,
    ): Boolean {
        if (trackChanged) return false
        val pt = prevTitle?.trim().orEmpty()
        val t = title?.trim().orEmpty()
        // 空歌名 / 「暂无播放」不参与：那是没歌，不是「同一首歌」。
        if (pt.isEmpty() || t.isEmpty() || pt != t) return false
        // 来源必须明确且一致：拿不到包名的样本不允许粘图 ——
        // 「宁可短暂没有图，也不能把上一首的封面挂在新歌上」。
        val pp = prevPkg?.trim().orEmpty()
        val cp = pkg?.trim().orEmpty()
        if (pp.isEmpty() || cp.isEmpty()) return false
        return pp == cp
    }
}
