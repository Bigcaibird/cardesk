package com.cardesk.launcher.core.media

/**
 * 播放态「给界面的口径」：会话报 PLAYING 时，界面什么时候算「在放」。
 *
 * ## 为什么需要这一层（第九十七轮）
 *
 * 车机音乐 App（com.tencent.wecarflow）在切流量/缓冲时，PlaybackState 一直是
 * PLAYING，但 `position` 会卡住好几秒不动。老的实现把「进度 2.5s 不动」直接当成
 * 暂停推给界面 —— 于是播放键图标在「播放/暂停」之间来回跳，用户看到的就是
 * 「播放暂停状态不断跳动」，实际歌一直在放。
 *
 * 现在的口径：
 * - 会话说 PLAYING → 界面就算在放；
 * - 只有在「PLAYING 且进度**长时间**（[STALL_UI_MS]）不动」时才改判成暂停
 *   （那是真的卡死 / 假播放，见第三十三轮的「显示播放却没声音」）；
 * - 进度短暂卡顿（缓冲、切码率）不再影响播放键。
 *
 * ## 第三百三十四轮：位置是地面真相，会话自报的播放态只是参考
 *
 * 真车（领克 dcy11，Android 9）连蓝牙音乐时，会话是系统蓝牙栈
 * （`com.android.bluetooth` / AVRCP）发的，**它自报的播放态会自己翻**
 * （诊断包 `cardesk-logs-20261205`：PLAYING / PAUSED 来回翻），
 * 但**位置一直在往前走**。
 *
 * 只信会话自报的状态 ⇒ 播放键跟着它一起翻（用户反馈：
 * 「连接蓝牙音乐，音乐卡片播放按钮一直在播放和暂停跳动」）。
 *
 * 所以现在多看一条：**位置还在不在推进**。
 * - 位置在推进 → 歌确实在放（哪怕会话说暂停）；
 * - 位置长时间不动 → 歌确实没在放（哪怕会话说在放）。
 */
object PlaybackUiPolicy {

    /** 进度停滞多久才把界面改判成「暂停」。 */
    const val STALL_UI_MS = 6_000L

    /**
     * @param observedPlaying 会话 PlaybackState 是否为 PLAYING
     * @param advancing 位置是否还在往前走（跟得上真实时间）
     * @param stalledMs 已停滞的时长（毫秒；0 = 没有停滞）
     */
    fun uiPlaying(observedPlaying: Boolean, advancing: Boolean, stalledMs: Long): Boolean {
        // 位置不动超过 [STALL_UI_MS] ⇒ 两种说法都不采信，判成暂停。
        if (stalledMs >= STALL_UI_MS) return false
        // 位置在推进 ⇒ 在放（蓝牙会话自报的状态会自己翻，不能只信它）。
        if (advancing) return true
        // 位置没在推进，只能信会话自报的状态。
        return observedPlaying
    }
}
