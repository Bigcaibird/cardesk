package com.cardesk.launcher.core.media

/**
 * 媒体键**接管路径**的纯策略（无 Android 依赖，JVM 单测直接钉边界）。
 *
 * ## 为什么还要一层（在 [MediaKeyPolicy] 之外）
 *
 * [MediaKeyPolicy] 回答的是「**没有会话时能不能拉起播放器**」；
 * 这一轮真车还暴露出另一个问题：**按键根本没到我们手里**。
 *
 * 车机把旋钮按下 / 方向盘播放做成标准的 `KEYCODE_MEDIA_PLAY_PAUSE(85)`，
 * 交给系统的 `MediaSessionService` 去路由。以前 cardesk 不是 MediaSession 的
 * 持有者，只在「窗口拿到按键焦点」或「原车额外发一条有序广播」时才碰得到 ——
 * 两条路都不成立时：
 *
 * - 系统按「最后一个媒体键接收者」回退，把 85 交给音乐 App ⇒ **首次按键拉起音乐 App**；
 * - 音乐正在放时，85 被别的会话接走 / 没人接 ⇒ **旋钮按了不能暂停**。
 *
 * 所以现在桌面在前台时会持有一个 **active 的 MediaSession**，把 85/126/127
 * 先接到自己手里，再转给真实会话。这个 object 只决定「接住 / 放行 / 交给会话」，
 * 不碰任何 Android API。
 *
 * ## 决策表
 *
 * | 条件 | 决策 | 理由 |
 * |---|---|---|
 * | 不是 85/126/127 | [Decision.PASS] | 上一曲/下一曲、音量键等不归这里管 |
 * | 桌面不在前台 | [Decision.PASS] | **绝不**在后台抢键（用户在用别的 App 听歌） |
 * | 有可下发的目标 | [Decision.HANDLE] | 转给 `MusicController` → `MusicSessionTracker`（或第三方广播） |
 * | 没有目标 | [Decision.CONSUME] | 吞掉但**不拉起播放器**，也不再交给系统回退 |
 * | 同一次**物理**按下的第二条路 | [Decision.CONSUME] | 按 `downTime` 去重，避免「按一下切两次」 |
 * | 已处理按下的抬起 | [Decision.CONSUME] | 半对键不能再被系统解释一次 |
 *
 * 注意「没有目标」和「有会话但控制失败」是两回事：后者仍然 [Decision.HANDLE]，
 * 由 `MusicController` 去决定发不发命令 —— 只要会话在，这条键就归我们，
 * 否则系统可能把它转给另一个播放器。
 */
object MediaKeyRoute {

    /**
     * 没有 `downTime` 的合成事件，配对抬起用的兜底窗口。
     *
     * 正常路径按 `KeyEvent.downTime` 精确配对（见
     * [MediaKeyPolicy.isSamePhysicalEvent]）；只有调用方拿不到 downTime
     * （0）时才退回这个窗口。长按可能超过 600ms，所以取 1.5s。
     */
    const val CONSUME_WINDOW_MS = 1_500L

    /** 按键从哪条路来（只用于日志与「只发抬起」的兼容处理）。 */
    enum class Path {
        /** `Activity.dispatchKeyEvent`：窗口有按键焦点。 */
        ACTIVITY,

        /** 我们自己的 `MediaSession.Callback.onMediaButtonEvent`。 */
        SESSION,

        /** 清单里的 `OemKeyReceiver` 收到的 `ACTION_MEDIA_BUTTON` 有序广播。 */
        BROADCAST,
    }

    /** 只区分按下/抬起，避免纯逻辑层依赖 `android.view.KeyEvent`。 */
    enum class KeyAction { DOWN, UP }

    /** 接住之后做什么。 */
    enum class Decision {
        /** 转给真实会话（`MusicController`）。 */
        HANDLE,

        /** 归我们，但不下发命令（无会话 / 去重 / 配对的抬起）。 */
        CONSUME,

        /** 不归我们，交还给系统。 */
        PASS,
    }

    /** 决策所需的最小状态。 */
    data class Input(
        val keyCode: Int,
        val action: KeyAction,
        val repeatCount: Int = 0,
        val path: Path,
        /** 桌面窗口是否在屏幕上（`onStart` ~ `onStop`），不是「有没有焦点」。 */
        val foreground: Boolean,
        /**
         * 当前有没有**可下发的目标**。
         *
         * 第 333 轮返工后只有一条判据：`MusicSessionTracker.controllablePackage() != null`
         * （会话存在、已列出、且状态不是 NONE/STOPPED）。没有它 → CONSUME，
         * 不转发、不拉起播放器。
         */
        val canDispatch: Boolean,
        /** 上一条被接住的键码；0 = 没有。 */
        val lastHandledKeyCode: Int = 0,
        /** 本条的 `KeyEvent.downTime`（同一次物理按下的唯一身份）；0 = 调用方拿不到。 */
        val downTimeMs: Long = 0L,
        /** 上一条被接住的按下的 `downTime`；0 = 没有 / 旧路径。 */
        val lastHandledDownTimeMs: Long = 0L,
        /**
         * 上一条被接住的时间（`SystemClock.uptimeMillis()`）；0 = 没有。
         *
         * 只在 [downTimeMs] 不可用时，给配对抬起做兜底判断。
         */
        val lastHandledAtMs: Long = 0L,
        val nowMs: Long,
    )

    /** 决策 + 可读理由（理由会原样进日志 / 诊断包）。 */
    data class Verdict(val decision: Decision, val reason: String)

    fun decide(input: Input): Verdict {
        // 1. 只接管三个键：85 切换 / 126 播放 / 127 暂停。
        if (MediaKeyPolicy.actionFor(input.keyCode) == null) {
            return Verdict(Decision.PASS, "不是接管的媒体键")
        }

        // 2. 后台一律放行 —— 这是红线：用户在别的 App 里听歌时，桌面不能抢键。
        if (!input.foreground) {
            return Verdict(Decision.PASS, "桌面不在前台")
        }

        if (input.action == KeyAction.UP) {
            // 抬起与按下的 downTime 相同 = 同一次物理按键，必须吞掉。
            // downTime 不可用（合成事件）时才退回时间窗口。
            val paired = isSamePhysicalEvent(input) || isPaired(input, CONSUME_WINDOW_MS)
            if (paired) {
                return Verdict(Decision.CONSUME, "配对的抬起（按下时已接住）")
            }
            // 部分车机的 MEDIA_BUTTON 只发 UP（上一轮的实车结论）。
            // 没有配对的按下时，把这条抬起当成一次完整点击。
            if (input.path == Path.BROADCAST) {
                return click(input, "广播只发抬起")
            }
            return Verdict(Decision.PASS, "抬起没有配对的按下")
        }

        // 3. 长按重复：不重复执行，但既然第一次已经接住，就把重复也吞掉，
        //    避免漏给系统后变成「长按切换好几次」。
        if (input.repeatCount > 0) {
            return if (input.canDispatch) {
                Verdict(Decision.CONSUME, "长按重复（第一次已接住）")
            } else {
                Verdict(Decision.CONSUME, "长按重复（无会话，吞掉）")
            }
        }

        // 4. 同一次**物理**按下可能从 Activity + MediaSession + 广播同时到达。
        //    只按 `(keyCode, downTime)` 去重：两次独立按下即使只隔 201ms，
        //    downTime 也不同，必须各自切换一次（旧 600ms 窗口会吞掉第二下）。
        if (isSamePhysicalEvent(input)) {
            return Verdict(Decision.CONSUME, "同一次物理按下的另一条路")
        }

        return click(input, "按下")
    }

    private fun click(input: Input, whenLabel: String): Verdict =
        if (input.canDispatch) {
            Verdict(Decision.HANDLE, "$whenLabel：有可下发的目标")
        } else {
            Verdict(Decision.CONSUME, "$whenLabel：没有可下发的目标，吞掉且不拉起播放器")
        }

    /** 本条与上一条被接住的键是不是同一次物理按下（按 `downTime`）。 */
    private fun isSamePhysicalEvent(input: Input): Boolean =
        MediaKeyPolicy.isSamePhysicalEvent(
            keyCode = input.keyCode,
            downTimeMs = input.downTimeMs,
            lastKeyCode = input.lastHandledKeyCode,
            lastDownTimeMs = input.lastHandledDownTimeMs,
        )

    /**
     * 时间窗口兜底（只有拿不到 `downTime` 时才用）。
     *
     * 时钟回拨（`delta < 0`）不算，宁可多接一次也不要吞掉用户的按键。
     */
    private fun isPaired(input: Input, windowMs: Long): Boolean {
        if (input.lastHandledKeyCode != input.keyCode || input.lastHandledAtMs <= 0L) return false
        val delta = input.nowMs - input.lastHandledAtMs
        return delta in 0..windowMs
    }
}
