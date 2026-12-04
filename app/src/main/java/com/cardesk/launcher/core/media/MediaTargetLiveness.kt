package com.cardesk.launcher.core.media

/**
 * 「缓存的媒体会话还能不能当下发目标」的纯判定。
 *
 * ## 为什么需要
 *
 * `MusicSessionTracker.controller` 是**缓存**下来的 `MediaController`：
 * 它由 2.5s 周期重扫 / 会话回调维护，不是每次按键都重新枚举。
 * 播放器被 force-stop（或进程被杀）后，系统立刻销毁会话，但 tracker 在
 * 下一次 reconcile 之前仍然握着旧 controller —— 这时把它当成「有会话」，
 * 85 会被下发给死会话，系统再回退到「最后一个媒体键接收者」，**反而把播放器
 * 拉起来**（BUG-20261203-02，AVD 已复现）。
 *
 * 所以下发前要过两道闸：
 *
 * 1. **播放态有效**：`playbackState` 为 null / `STATE_NONE` / `STATE_STOPPED`
 *    都说明这个会话没有可控制的东西（继续按只会惊醒对方）；
 * 2. **token 仍在系统 active 列表里**：`getActiveSessions()` 是系统侧的事实，
 *    能兜住「controller 缓存还在、会话已经被回收」的窗口。
 *
 * 纯逻辑（只吃 int + boolean）方便 JVM 单测直接钉边界，见
 * `MediaTargetLivenessTest`。
 */
object MediaTargetLiveness {

    /**
     * 播放态是否代表「有东西可控」。
     *
     * 暂停（`STATE_PAUSED`）算有效 —— 按 85 本来就该把它切回播放；
     * 只有 NONE / STOPPED 才是「没有目标」。
     */
    fun hasPlayableState(state: Int?): Boolean =
        state != null &&
            state != PauseRetention.STATE_NONE &&
            state != PauseRetention.STATE_STOPPED

    /**
     * 缓存 controller 是否还能当下发目标。
     *
     * @param playbackState controller 上最后一次播放态（null = 从未收到）
     * @param listedInActiveSessions token 是否仍在 `getActiveSessions()` 结果里。
     *        枚举失败（权限 / 系统异常）时调用方应传 `true` —— 不能因为查不到
     *        就把正常会话判死。
     */
    fun isUsable(playbackState: Int?, listedInActiveSessions: Boolean): Boolean =
        listedInActiveSessions && hasPlayableState(playbackState)
}
