package com.cardesk.launcher.core.media

/**
 * 媒体键的**纯策略**（无 Android 依赖，JVM 单测直接钉边界）。
 *
 * ## 为什么单独抽一个 object
 *
 * 这一轮修的是「媒体键在没有播放会话时把播放器**拉起来**」：
 * 方向盘 PLAY、旋钮 85、车机方控广播三条路都会走到同一个决策点。
 * 决策散在各处就会再次出现「Activity 这条修了、广播那条没修」，
 * 所以把「键码 → 动作」「两条路去重」「开机能不能叫醒」全部收在这里，
 * 调用方只做副作用；「没有会话就吞掉、不拉起播放器」由 `MediaKeyRoute` 钉死。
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
 * 明确点了「用这个播放器」，允许把它拉起来；**普通媒体键没有这个例外**，
 * 没有会话就一律不转发（第 333 轮返工）。
 */
object MediaKeyPolicy {

    /** 播放/暂停切换键。部分车机的旋钮按下 / 方控复用这个码。 */
    const val KEYCODE_MEDIA_PLAY_PAUSE = 85

    /** 绝对「播放」。 */
    const val KEYCODE_MEDIA_PLAY = 126

    /** 绝对「暂停」。 */
    const val KEYCODE_MEDIA_PAUSE = 127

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
     * 这两条按键事件是不是**同一次物理按下**。
     *
     * ## 为什么用 `downTime` 而不是时间窗口（第 333 轮返工）
     *
     * 同一个 `KeyEvent` 从 Activity / MediaSession / 有序广播几条路到达时，
     * `KeyEvent.downTime` 是系统在**驱动层**打上的，几条路原样保留；
     * 而用户两次独立按下，哪怕只隔 201ms，`downTime` 也必然不同。
     *
     * 旧实现用 600ms 时间窗口去重，把 201ms 的第二次按键也当成「同一次按下」
     * 吞掉 —— 用户快速按两下只切换一次（验收明确判 FAIL）。
     * 去重只认 `(keyCode, downTime)`，连按两次就是两次独立意图。
     *
     * @param downTimeMs 本条的 `KeyEvent.downTime`；`<= 0` = 调用方拿不到（不去重）
     * @param lastDownTimeMs 上一条被接住的 `downTime`；`<= 0` = 没有
     */
    fun isSamePhysicalEvent(
        keyCode: Int,
        downTimeMs: Long,
        lastKeyCode: Int,
        lastDownTimeMs: Long,
    ): Boolean = downTimeMs > 0L &&
        lastDownTimeMs > 0L &&
        downTimeMs == lastDownTimeMs &&
        keyCode == lastKeyCode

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
