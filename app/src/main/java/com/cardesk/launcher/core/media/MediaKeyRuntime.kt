package com.cardesk.launcher.core.media

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import com.cardesk.launcher.ui.OemKeyReceiver
import java.lang.ref.WeakReference

/**
 * 媒体键**接管运行时**（第 332 轮）。
 *
 * ## 为什么需要它
 *
 * 以前 85（旋钮按下 / 方向盘播放暂停）/ 126 / 127 只在两条路上被看到：
 *
 * 1. `MainActivity.dispatchKeyEvent` —— 只有桌面窗口拿到按键焦点时才有；
 * 2. 清单里的 `OemKeyReceiver` —— 只有车机**额外**发一条 `ACTION_MEDIA_BUTTON`
 *    有序广播时才有。
 *
 * 只要这两条路都不成立（真车实况：媒体键被 `MediaSessionService` 直接路由走），
 * 系统就按「最后一个媒体键接收者」回退 —— 也就是音乐 App。于是：
 *
 * - 没在放歌时按一下旋钮 ⇒ **拉起音乐 App**（BUG-20261203-02）；
 * - 正在放歌时按一下 ⇒ 被别的会话接走 / 没人接 ⇒ **不能暂停**（BUG-20261203-03）。
 *
 * ## 做法
 *
 * 桌面 `onStart` ~ `onStop` 期间持有一个 **active 的 MediaSession**
 * （`FLAG_HANDLES_MEDIA_BUTTONS`），系统就会把媒体键先交给它；
 * 我们把按键交给 [MediaKeyRoute] 决策，再转给 [MusicController] → 真实会话。
 * 桌面退到后台立刻 `isActive = false` 并清掉 `MediaButtonReceiver` ——
 * **后台绝不抢键**，用户在导航 / 音乐里按键仍然归它们。
 *
 * ## 三条硬约束
 *
 * 1. **没有会话 ⇒ 吞掉**（[MediaKeyRoute.Decision.CONSUME]）：返回 true 是让系统
 *    停止回退，绝不调用会拉起播放器的入口；
 * 2. 有会话 ⇒ [MediaKeyRoute.Decision.HANDLE]，由 `MusicController` 决定发不发命令
 *    （网易云的定向按键、车机多媒体的 stop/pause 兜底都在那里）；
 * 3. 我们一旦成为顶层会话，**所有**媒体键都会先到我们手里 —— 所以 87/88/86
 *    必须定向转回真实会话，否则「下一首 / 上一首」会失效。
 *
 * 所有方法都只在主线程调用（Activity 生命周期、`BroadcastReceiver.onReceive`、
 * 绑定主线程 Looper 的 `MediaSession.Callback`）。
 */
object MediaKeyRuntime {

    /** 诊断包里区分「第 332 轮」这条链路。 */
    private const val TAG = "媒体键接管"

    /** `MediaButtonReceiver` 的请求码；固定值，重复激活复用同一个 PendingIntent。 */
    private const val REQUEST_MEDIA_BUTTON = 0x332

    /**
     * 不是 85/126/127、但仍属于「媒体会话键」的键码。
     *
     * 我们持有顶层会话时系统会把它们也送进来；不放回去 = 切歌键全失灵。
     * 只做**定向转发**（`MediaController.dispatchMediaButtonEvent`），
     * 不调用 `AudioManager.dispatchMediaKeyEvent` —— 后者会再次路由到我们自己的会话，
     * 形成「按键 → 处理 → 全局键 → 又到自己」的死循环。
     */
    private val FORWARD_KEYS = intArrayOf(
        KeyEvent.KEYCODE_HEADSETHOOK,      // 79
        KeyEvent.KEYCODE_MEDIA_STOP,       // 86
        KeyEvent.KEYCODE_MEDIA_NEXT,       // 87
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,   // 88
        KeyEvent.KEYCODE_MEDIA_REWIND,     // 89
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, // 90
    )

    private var session: MediaSession? = null
    private var receiver: PendingIntent? = null
    private var owner: WeakReference<Activity>? = null

    /** True = 桌面窗口在屏幕上（`onStart` ~ `onStop`）。 */
    var visible: Boolean = false
        private set

    /** 让出媒体键目标后多久内忽略回环的 126。 */
    private const val YIELD_MUTE_MS = 2_000L

    /** 让出窗口：binder + `MediaSessionService` 主线程处理需要时间。 */
    private const val YIELD_MS = 500L

    /** 上一条被接住的键（用于去重与配对抬起）；0 = 没有。 */
    private var lastHandledKeyCode = 0

    /** 上一条被接住按键的 `downTime`：同一次物理按下从多条路到达时它相同。 */
    private var lastHandledDownTimeMs = 0L

    /** 上一条被接住的时间（`uptimeMillis`）：只在拿不到 downTime 时兜底。 */
    private var lastHandledAtMs = 0L

    /** 正在下发命令：兜底路径可能再发全局媒体键，此时不能再切换一次。 */
    private var dispatching = false

    /**
     * 我们主动让出媒体键目标的截止时间。
     *
     * [withSessionYielded] 期间系统会把全局媒体键交给真实会话（而不是我们）；
     * 若服务端处理得慢、在我们重新激活之后才路由，这条 126 会回环到自己，
     * 必须在 [YIELD_MUTE_MS] 内按「自己发的键」丢掉。
     */
    private var mutePlayUntilMs = 0L

    // —— 诊断计数（诊断包直接读 snapshot()）
    private var receivedCount = 0
    private var handledCount = 0
    private var consumedCount = 0
    private var passedCount = 0
    private var forwardedCount = 0
    private var dispatchOkCount = 0
    private var dispatchFailCount = 0
    private var lastKeyCode = 0
    private var lastPath = ""
    private var lastDecision = ""
    private var lastReason = ""
    private var lastAtMs = 0L

    // ------------------------------------------------------------ 主动让出

    /**
     * 我们自己的代码要往系统里打一条**全局**媒体键时，先临时让出媒体键目标。
     *
     * ## 为什么必须让
     *
     * 桌面在前台时我们是 `MediaSessionService` 的媒体键目标；`AudioManager` 的
     * 全局派发也会先进我们的会话。开机唤醒音乐（[MusicSessionTracker.maybeWakeDefaultMusic]）
     * 和车机多媒体播放兜底（`escalateDmtResume`）发的就是这种全局键 ——
     * 不让出的话，键被自己接住：开机叫不醒音乐，兜底还会把播放切换成死循环。
     *
     * 让出窗口 [YIELD_MS] 取 500ms：`dispatchMediaKeyEvent` 先走 binder、再由
     * `MediaSessionService` 的主线程处理，立刻重新激活会抢在它前面。
     */
    fun withSessionYielded(block: () -> Unit) {
        val s = session
        if (s == null || !s.isActive) {
            block()
            return
        }
        mutePlayUntilMs = SystemClock.uptimeMillis() + YIELD_MUTE_MS
        runCatching { s.isActive = false }
            .onFailure { Logx.w(LogTags.MEDIA, "$TAG：让出媒体键目标失败", it) }
        block()
        Handler(Looper.getMainLooper()).postDelayed({
            if (session === s && visible) {
                runCatching { s.isActive = true }
                    .onFailure { Logx.w(LogTags.MEDIA, "$TAG：恢复媒体键目标失败", it) }
            }
        }, YIELD_MS)
    }

    // ------------------------------------------------------------ 生命周期

    /**
     * 桌面可见：创建 / 激活会话，并把 `MEDIA_BUTTON` 广播兜底指向 [OemKeyReceiver]。
     *
     * 为什么保留 `setMediaButtonReceiver`：部分车机的 `MediaSessionService` 在
     * 回调返回 false 后不再回退到别的会话，而是把事件发给这个 PendingIntent。
     * 有它在，未处理的键至少还能回到我们自己的接收器（再走一遍 [MediaKeyRoute]）。
     */
    fun onVisible(activity: Activity) {
        visible = true
        owner = WeakReference(activity)
        val app = activity.applicationContext ?: activity
        val s = ensureSession(app)
        val pi = ensureReceiver(app)
        val alreadyActive = s.isActive
        runCatching {
            s.setMediaButtonReceiver(pi)
            s.isActive = true
        }.onFailure {
            Logx.w(LogTags.MEDIA, "$TAG：激活失败", it)
        }
        if (alreadyActive) {
            Logx.d(LogTags.MEDIA, "$TAG：已处于激活态", "owner" to activity.javaClass.simpleName)
        } else {
            Logx.i(
                LogTags.MEDIA, "$TAG：已激活（前台持有 MediaSession）",
                "owner" to activity.javaClass.simpleName,
                "active" to s.isActive,
                "receiver" to (pi != null),
            )
        }
    }

    /**
     * 桌面不可见：立即失活并摘掉 receiver。
     *
     * 只处理「当前 owner」的调用：Activity 重建时旧实例的 `onStop` 不能把
     * 新实例刚激活的会话关掉。
     */
    fun onHidden(activity: Activity) {
        if (owner?.get() !== activity) return
        visible = false
        owner = null
        resetPairing()
        runCatching {
            session?.setMediaButtonReceiver(null)
            session?.isActive = false
        }.onFailure {
            Logx.w(LogTags.MEDIA, "$TAG：失活失败", it)
        }
        Logx.i(
            LogTags.MEDIA, "$TAG：已失活（桌面不在前台）",
            "active" to (session?.isActive == true),
        )
    }

    /** Activity 销毁：释放会话（`onStop` 通常已经失活，这里只做最终清理）。 */
    fun onDestroy(activity: Activity) {
        if (owner?.get() !== activity) return
        visible = false
        owner = null
        resetPairing()
        runCatching { session?.release() }
            .onFailure { Logx.w(LogTags.MEDIA, "$TAG：释放失败", it) }
        session = null
        receiver = null
        Logx.i(LogTags.MEDIA, "$TAG：会话已释放")
    }

    private fun ensureSession(context: Context): MediaSession {
        session?.let { return it }
        val s = MediaSession(context, "CarDeskMediaKey")
        s.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS)
        s.setCallback(callback, Handler(Looper.getMainLooper()))
        Logx.i(LogTags.MEDIA, "$TAG：创建 MediaSession", "flags" to "MEDIA_BUTTONS")
        session = s
        return s
    }

    /**
     * 注意：**不能**加 `FLAG_IMMUTABLE`。
     *
     * 系统会往这个 PendingIntent 里 `fillIn` 一条带 `EXTRA_KEY_EVENT` 的 Intent；
     * 不可变 PendingIntent 会忽略填充内容，接收器就拿不到按键了。
     * 本项目 `targetSdk=29`，不受 Android 12 的 mutability 强制要求影响。
     */
    private fun ensureReceiver(context: Context): PendingIntent {
        receiver?.let { return it }
        val intent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            setComponent(ComponentName(context, OemKeyReceiver::class.java))
        }
        val pi = PendingIntent.getBroadcast(context, REQUEST_MEDIA_BUTTON, intent, PendingIntent.FLAG_UPDATE_CURRENT)
        receiver = pi
        return pi
    }

    // ------------------------------------------------------------ 按键入口

    /**
     * 处理一条媒体键。
     *
     * @param path 从哪条路来（Activity / 我们的 MediaSession / 方控广播）
     * @return true = 这条键归我们（调用方应吞掉：Activity 返回 true、广播 `abortBroadcast()`、
     *         Session 回调返回 true）；false = 放行给系统
     */
    fun handleKeyEvent(event: KeyEvent, path: MediaKeyRoute.Path): Boolean {
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> MediaKeyRoute.KeyAction.DOWN
            KeyEvent.ACTION_UP -> MediaKeyRoute.KeyAction.UP
            else -> return false
        }

        // 87/88/86 等：只从会话回调里定向还给真实会话。
        // 不走 Activity 路径 —— 同一条键可能既进窗口又进会话，转两次会切两首。
        if (MediaKeyPolicy.actionFor(event.keyCode) == null) {
            if (path != MediaKeyRoute.Path.SESSION) return false
            if (event.keyCode !in FORWARD_KEYS) return false
            return forwardOther(event)
        }

        val now = SystemClock.uptimeMillis()
        // 自己刚通过全局通道补发的 126 回环：不是用户按键，直接丢。
        if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY &&
            path == MediaKeyRoute.Path.SESSION &&
            now <= mutePlayUntilMs
        ) {
            receivedCount++
            lastKeyCode = event.keyCode
            lastPath = path.name
            lastDecision = MediaKeyRoute.Decision.CONSUME.name
            lastReason = "自己补发的全局播放键回环"
            lastAtMs = now
            Logx.d(LogTags.MEDIA, "$TAG：忽略回环的全局播放键", "path" to path.name)
            return true
        }
        val hasSession = runCatching {
            MusicSessionTracker.get().controllablePackage() != null
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "$TAG：读取会话失败", it)
            false
        }
        // 第 333 轮返工：没有会话就**一律吞掉**，不再给 QQ 车机版开「广播样本还在」
        // 的例外 —— 那条通道最后会 startActivity 把播放器拉起来（验收 FAIL）。
        val canDispatch = hasSession

        val verdict = MediaKeyRoute.decide(
            MediaKeyRoute.Input(
                keyCode = event.keyCode,
                action = action,
                repeatCount = event.repeatCount,
                path = path,
                foreground = visible,
                canDispatch = canDispatch,
                lastHandledKeyCode = lastHandledKeyCode,
                downTimeMs = event.downTime,
                lastHandledDownTimeMs = lastHandledDownTimeMs,
                lastHandledAtMs = lastHandledAtMs,
                nowMs = now,
            ),
        )

        receivedCount++
        lastKeyCode = event.keyCode
        lastPath = path.name
        lastDecision = verdict.decision.name
        lastReason = verdict.reason
        lastAtMs = now

        val owned = verdict.decision != MediaKeyRoute.Decision.PASS
        if (owned) {
            lastHandledKeyCode = event.keyCode
            lastHandledDownTimeMs = event.downTime
            lastHandledAtMs = now
        }

        when (verdict.decision) {
            MediaKeyRoute.Decision.HANDLE -> {
                handledCount++
                dispatch(event, path)
            }
            MediaKeyRoute.Decision.CONSUME -> consumedCount++
            MediaKeyRoute.Decision.PASS -> passedCount++
        }

        // 长按重复只记 debug，避免一条长按刷十几行 info。
        val repeat = event.repeatCount > 0
        if (repeat) {
            Logx.d(
                LogTags.MEDIA, "$TAG：按键（重复）",
                "key" to event.keyCode, "path" to path.name,
                "decision" to verdict.decision.name, "reason" to verdict.reason,
            )
        } else {
            Logx.i(
                LogTags.MEDIA, "$TAG：按键",
                "key" to event.keyCode,
                "action" to action.name,
                "path" to path.name,
                "foreground" to visible,
                "hasSession" to hasSession,
                "canDispatch" to canDispatch,
                "decision" to verdict.decision.name,
                "reason" to verdict.reason,
            )
        }
        return owned
    }

    /**
     * 把「不是 85/126/127」的媒体键定向转给当前会话。
     *
     * @return true = 已经转交；false = 没有会话 / 对方不收，交给系统
     */
    private fun forwardOther(event: KeyEvent): Boolean {
        if (!visible) return false
        val ok = runCatching { MusicSessionTracker.get().forwardMediaButton(event) }
            .getOrElse {
                Logx.w(LogTags.MEDIA, "$TAG：定向转发失败", it, "key" to event.keyCode)
                false
            }
        if (ok) forwardedCount++
        if (event.repeatCount == 0) {
            Logx.d(
                LogTags.MEDIA, "$TAG：非接管媒体键已转发",
                "key" to event.keyCode, "action" to event.action, "ok" to ok,
            )
        }
        return ok
    }

    /** 真正下发 85/126/127。 */
    private fun dispatch(event: KeyEvent, path: MediaKeyRoute.Path) {
        val keyCode = event.keyCode
        val source = sourceLabel(keyCode, path)
        // 下发过程中兜底路径可能再发一条全局媒体键（DMT 的 play 升级）：
        // 此时不能再 toggle 一次，直接当作「不是新的用户按键」放行。
        if (dispatching) {
            Logx.d(LogTags.MEDIA, "$TAG：下发中收到回环键，忽略", "key" to keyCode, "path" to path.name)
            return
        }
        dispatching = true
        val ok = runCatching {
            when (MediaKeyPolicy.actionFor(keyCode)) {
                MediaKeyPolicy.Action.TOGGLE ->
                    MusicController.get().toggleFromMediaKey(source, event.downTime)
                MediaKeyPolicy.Action.PLAY ->
                    MusicController.get().setPlayingFromMediaKey(true, event.downTime)
                MediaKeyPolicy.Action.PAUSE ->
                    MusicController.get().setPlayingFromMediaKey(false, event.downTime)
                null -> false
            }
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "$TAG：下发失败", it, "key" to keyCode, "source" to source)
            false
        }
        dispatching = false
        if (ok) dispatchOkCount++ else dispatchFailCount++
    }

    private fun sourceLabel(keyCode: Int, path: MediaKeyRoute.Path): String {
        val where = when (path) {
            MediaKeyRoute.Path.ACTIVITY -> "窗口按键"
            MediaKeyRoute.Path.SESSION -> "MediaSession"
            MediaKeyRoute.Path.BROADCAST -> "方控广播"
        }
        return "$where($keyCode)"
    }

    private fun resetPairing() {
        lastHandledKeyCode = 0
        lastHandledDownTimeMs = 0L
        lastHandledAtMs = 0L
        dispatching = false
    }

    // ------------------------------------------------------------ 诊断

    /** 诊断包用的扁平快照（键名统一 `mediaKey.` 前缀，避免与会话字段撞名）。 */
    fun snapshot(): Map<String, Any?> {
        val s = session
        val controllerPkg = runCatching {
            MusicSessionTracker.get().controllablePackage().orEmpty()
        }.getOrDefault("")
        return linkedMapOf(
            "mediaKey.visible" to visible,
            "mediaKey.active" to (s?.isActive == true),
            "mediaKey.owner" to (owner?.get()?.javaClass?.simpleName ?: ""),
            "mediaKey.hasSession" to controllerPkg.isNotEmpty(),
            "mediaKey.sessionPkg" to controllerPkg,
            "mediaKey.received" to receivedCount,
            "mediaKey.handled" to handledCount,
            "mediaKey.consumed" to consumedCount,
            "mediaKey.passed" to passedCount,
            "mediaKey.forwarded" to forwardedCount,
            "mediaKey.dispatchOk" to dispatchOkCount,
            "mediaKey.dispatchFail" to dispatchFailCount,
            "mediaKey.lastKey" to lastKeyCode,
            "mediaKey.lastPath" to lastPath,
            "mediaKey.lastDecision" to lastDecision,
            "mediaKey.lastReason" to lastReason,
            "mediaKey.lastAtMs" to lastAtMs,
            "mediaKey.consumeWindowMs" to MediaKeyRoute.CONSUME_WINDOW_MS,
        )
    }

    // ------------------------------------------------------------ 会话回调

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            @Suppress("DEPRECATION")
            val event = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) as? KeyEvent
                ?: return false
            return handleKeyEvent(event, MediaKeyRoute.Path.SESSION)
        }
    }
}
