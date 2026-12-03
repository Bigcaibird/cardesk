package com.cardesk.launcher.core.media

/**
 * 媒体键的**纯策略**（无 Android 依赖，JVM 单测直接钉边界）。
 *
 * ## 为什么单独抽一个 object
 *
 * 这一轮修的是「媒体键在没有播放会话时把播放器**拉起来**」：
 * 方向盘 PLAY、旋钮 85、车机方控广播三条路都会走到同一个决策点。
 * 决策散在各处就会再次出现「Activity 这条修了、广播那条没修」，
 * 所以把「键码 → 动作」「无会话能不能下发」「两条路去重」「开机能不能叫醒」
 * 全部收在这里，调用方只做副作用。
 *
 * ## 三个键的语义（不要混）
 *
 * | 键码 | 语义 | 没有会话时 |
 * |---|---|---|
 * | 85 `MEDIA_PLAY_PAUSE` | **切换**（当前在放就暂停，反之播放） | 不拉 App，放行给系统 |
 * | 126 `MEDIA_PLAY` | **绝对播放** | 不拉 App，放行给系统 |
 * | 127 `MEDIA_PAUSE` | **绝对暂停** | 不拉 App，放行给系统 |
 *
 * 「用户主动选源」（[Origin.SOURCE_SELECTED]）是唯一的例外：那是用户在界面上
 * 明确点了「用这个播放器」，允许把它拉起来。
 */
object MediaKeyPolicy {

    /** 播放/暂停切换键。部分车机的旋钮按下 / 方控复用这个码。 */
    const val KEYCODE_MEDIA_PLAY_PAUSE = 85

    /** 绝对「播放」。 */
    const val KEYCODE_MEDIA_PLAY = 126

    /** 绝对「暂停」。 */
    const val KEYCODE_MEDIA_PAUSE = 127

    /**
     * 同一次按下常从两条路到达（Activity 的 `dispatchKeyEvent` + 有序广播），
     * 这个窗口内只认第一次，避免「按一下切两次」。
     */
    const val DEDUP_WINDOW_MS = 600L

    /** 媒体键的动作语义。 */
    enum class Action {
        /** 85：在放就暂停，暂停就播放。 */
        TOGGLE,

        /** 126：表达「播放」这个绝对状态。 */
        PLAY,

        /** 127：表达「暂停」这个绝对状态。 */
        PAUSE,
    }

    /** 命令从哪来 —— 决定「没有会话时能不能拉起播放器」。 */
    enum class Origin {
        /** 方向盘 / 旋钮 / 耳机线控等「用户随手按键」。 */
        MEDIA_KEY,

        /** 用户在车机界面或桌面里**主动选择了媒体源**。 */
        SOURCE_SELECTED,
    }

    /** 键码 → 动作；不是我们接管的媒体键返回 null（放行）。 */
    fun actionFor(keyCode: Int): Action? = when (keyCode) {
        KEYCODE_MEDIA_PLAY_PAUSE -> Action.TOGGLE
        KEYCODE_MEDIA_PLAY -> Action.PLAY
        KEYCODE_MEDIA_PAUSE -> Action.PAUSE
        else -> null
    }

    /**
     * 没有可控制会话时，这条命令还能不能往下发。
     *
     * - [sourceAlive] = 这个来源**确实还活着**（有会话，或第三方音乐应用有广播样本）：
     *   允许发**定向**播放事件把它叫醒，不打开界面；
     * - [Origin.SOURCE_SELECTED]：用户主动选源，允许拉起播放器；
     * - 其余（普通媒体键 + 来源已死）→ **一律不拉**，交还给系统。
     */
    fun shouldDispatchWithoutSession(origin: Origin, sourceAlive: Boolean): Boolean =
        sourceAlive || origin == Origin.SOURCE_SELECTED

    /**
     * 这次按键是不是「同一次按下的第二条路」。
     *
     * @param nowMs 本次到达时间（`SystemClock.uptimeMillis()`）
     * @param lastHandledMs 上一次**真正处理成功**的时间；`<= 0` = 从没处理过
     * @param windowMs 去重窗口，默认 [DEDUP_WINDOW_MS]
     */
    fun isDuplicate(
        nowMs: Long,
        lastHandledMs: Long,
        windowMs: Long = DEDUP_WINDOW_MS,
    ): Boolean {
        if (lastHandledMs <= 0L) return false
        val delta = nowMs - lastHandledMs
        // 时钟回拨（delta < 0）不算重复，宁可多处理一次也不要吞键。
        return delta in 0..windowMs
    }

    /**
     * 开机 / 通知监听重连时，能不能用媒体键叫醒「上次的播放器」。
     *
     * 这是**系统自己发起**的恢复，不是用户按键，所以不受上面那条红线约束；
     * 但仍然不碰车机自带音源（它有自己的 owner）。
     *
     * @param hasSession 已经接管到会话 → 不需要叫
     * @param rememberedPkg 记住的上次音乐包
     * @param isCarAudio 车机自带音源（系统多媒体中心）
     */
    fun shouldWakeOnBoot(
        hasSession: Boolean,
        rememberedPkg: String,
        isCarAudio: Boolean,
    ): Boolean = !hasSession && rememberedPkg.isNotEmpty() && !isCarAudio
}
