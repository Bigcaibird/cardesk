package com.cardesk.launcher.core.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.KeyEvent
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 媒体通知监听服务。`MusicBridgeService`：只是拿到通知访问权限
 * 真正的会话枚举走 MediaSessionManager.getActiveSessions(component)。
 */
class MediaNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
        MusicSessionTracker.get().onListenerConnected(this)
    }

    override fun onListenerDisconnected() {
        instance = null
        MusicSessionTracker.get().onListenerDisconnected(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // 通知变化常伴随切歌/播放态变化，做一次防抖重扫（periodicRescan）
        MusicSessionTracker.get().requestRescan(debounceMs = 250)
    }

    companion object {
        @Volatile
        var instance: MediaNotificationListener? = null
            private set
    }
}

/**
 * 媒体会话追踪器，沿用 `MusicSessionTracker` 的骨架：
 * - `MediaSessionManager` + `OnActiveSessionsChangedListener`；
 * - 2.5s 周期重扫（`RESCAN_MS`），重连退避 {0,300,800,2000}；
 * - 选择规则见 [SessionChooser]（播放中 > 有元数据 > 锁定包 > 最近更新）；
 * - 锁定包（切来源时 lockToPackage，选完 clear）；
 * - 对外只暴露一个「当前曲目」，并转发播放态回调。
 */
class MusicSessionTracker private constructor() {

    interface Listener {
        fun onTrackChanged(track: TrackInfo?)
        fun onPlaybackChanged(playing: Boolean, positionMs: Long)
    }

    /**
     * 「会话事件歌词」的**可选**监听（第127轮）。
     *
     * ## 为什么单独开一个接口
     *
     * 和 [MusicController.RestoredListener] 同一个理由：[Listener] 已经有实现方了，
     * 加方法会逼着所有实现方一起改。做成**可选接口** ——
     * 实现了它的监听者才会在会话推来歌词时收到回调。
     *
     * ## 这条通道是什么
     *
     * 网易云音乐车机版除了往 `MediaMetadata` 里塞歌词，
     * 还会通过 `MediaController.Callback.onSessionEvent` 推歌词事件
     * （`wt_music_lyric` / `get_lyric_action` / `lyric_loading_action` …）。
     *
     * **哪条通道由车机配置决定**（网易云自己的 `notifyLyricManner`），
     * 我们不知道用户那台车是几 → 两条都得接。协议细节见 [NeteaseSessionLyric]。
     */
    interface SessionLyricListener {
        /**
         * 会话推来了歌词。
         *
         * @param pkg 来源包名
         * @param lrc 整份 LRC（空串 = 这条事件不带整份歌词）
         * @param lines 上一句 / 当前句 / 下一句（**没有时间戳**；空列表 = 不带行）
         * @param cleared 播放器让我们**清空**歌词（加载中 / 提示消息）
         */
        fun onSessionLyric(pkg: String, lrc: String, lines: List<String>, cleared: Boolean)
    }

    /**
     * 「收藏态 / 播放模式」的**可选**监听（第一九五轮）。
     *
     * 和 [SessionLyricListener] 同一个理由：[Listener] 已经有实现方了，
     * 加方法会逼着所有实现方一起改。
     *
     * 什么时候会回调：
     * - 播放器改了收藏态（metadata 的心形评分变了）；
     * - 网易云答了「当前播放模式」（会话事件回来了）。
     */
    interface ActionStateListener {
        /**
         * 收藏态 / 播放模式**变了**。
         *
         * @param favoriteHeart 收藏态（true = 已收藏；false = 未收藏；null = 不知道）
         * @param playModeCode 播放模式编码（网易云口径 1/2/3；null = 不知道）
         * @param pkg 这个状态**来自哪个包**的会话（第一九六轮加的 ——
         *   标准通道的收藏态是「哪个播放器发的」才算数，别把别的 App 的收藏态
         *   记到当前播放器头上）
         */
        fun onActionStateChanged(favoriteHeart: Boolean?, playModeCode: Int?, pkg: String?)

        /**
         * 播放器**回报**了「收藏指令的执行结果」（第一九六轮）。
         *
         * ## 谁会回报
         *
         * 网易云处理完 `star_action` 会回一条**同名 session event**
         * （`yc/s0.java`）：
         *
         * | code | message | 含义 |
         * |---|---|---|
         * | 0 | 操作成功 | 收藏 / 取消收藏**生效** |
         * | -2 | 已经是收藏状态了 / 已经是未收藏状态了 | 状态**本来就是**这样（幂等空操作）|
         * | -1 | （App 里的失败文案） | **失败** |
         *
         * ## 为什么桌面要听它
         *
         * 收藏态的**权威来源**是 metadata 的心形评分，
         * 但网易云有个坑：它进程内缓存的收藏态和它发出来的 metadata
         * **可能不一致**（缓存是 true、metadata 还是 false）→
         * 这时桌面按 metadata 判「未收藏」，再发一次收藏指令，
         * 网易云会回「已经是收藏状态了」→ **什么都不会变**，
         * 界面却停在「未收藏」。
         *
         * → 听到这条回报，桌面就能把状态**校正**成播放器说的那个。
         *
         * @param code 结果码（0 = 成功；-2 = 已经是该状态；-1 = 失败）
         * @param message 播放器给的文案（排障用）
         * @param pkg 来自哪个包的会话
         */
        fun onFavoriteResult(code: Int, message: String, pkg: String?) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<Listener>()
    private val actionStateListeners = LinkedHashSet<ActionStateListener>()
    private var appContext: Context? = null
    private var manager: MediaSessionManager? = null
    private var controller: MediaController? = null

    // ------------------------------------------------- 收藏态 / 播放模式（第一九五轮）

    /**
     * 当前会话的**收藏态**（三态）。
     *
     * ## 从哪来
     *
     * 收藏态放在 **metadata 的心形评分**里
     * （`METADATA_KEY_USER_RATING`），
     * 所以每次 `onMetadataChanged` 都重新读一次。
     *
     * ## 第一九六轮：改成**标准通道通用读法**
     *
     * 网易云（`vc/g.java` 的 `T(boolean star)`）和汽水
     * （`CoreRemoteControlListener.onSetRating`）都用同一套
     * 「心形评分」表达收藏 → 统一按 [StandardMediaActions.favoriteHeart] 读，
     * 不用再按包名分支。
     *
     * QQ 音乐不发布可用会话，它的收藏态走**广播**（`key_is_fav`），
     * 由 [MusicController] 那条路处理 —— 这里只管会话来源的。
     *
     * **null = 不知道**（没有这个评分项 / 不是心形评分 / 还没有会话）。
     */
    private var sessionFavoriteHeart: Boolean? = null

    /**
     * 当前会话的**播放模式编码**（网易云口径 1/2/3；null = 不知道）。
     *
     * 网易云答「我现在什么模式」的方式是**会话事件**：
     * 发 `"get_play_mode_action"` → 它回一条同名 session event，
     * bundle 里是 `play_mode`。见 [NeteaseMediaActions]。
     */
    private var sessionPlayModeCode: Int? = null

    /**
     * 当前会话的**收藏态**（供上层读取）。
     *
     * @return true = 已收藏；false = 未收藏；null = 不知道
     */
    fun currentFavoriteHeart(): Boolean? = sessionFavoriteHeart

    /**
     * 当前会话的**播放模式编码**（供上层读取）。
     *
     * @return 网易云口径的 1 / 2 / 3；null = 不知道
     */
    fun currentPlayModeCode(): Int? = sessionPlayModeCode

    /**
     * 当前绑定的会话控制器（**执行层**要用它下发指令）。
     *
     * 网易云的收藏 / 播放模式走标准会话回调
     * （`onSetRating` / `onCustomAction`），必须拿这个控制器才能发。
     */
    fun boundController(): MediaController? = controller

    private var lockedPkg: String? = null
    private var started = false
    private val rescan = Runnable { rescanNow() }

    /**
     * 当前已连接的通知监听服务（类名集合）。
     *
     * 替换版的 system 变体注册了两个通知监听服务（自己的 + 与同名的别名）
     * 两个都被授权时系统会各绑定一次 —— 这里记下来，免得一个断开就把整体状态清掉。
     */
    private val connectedServices = LinkedHashSet<String>()

    /** 系统绑定过的通知监听组件（同类服务被绑定多次时保持稳定，避免来回换组件重注册）。 */
    private val connectedComponents = LinkedHashSet<ComponentName>()

    /** 是否已经向 MediaSessionManager 注册过会话变化监听（避免重复注册抛异常）。 */
    private var attached = false

    /** 注册会话变化监听时用的组件（组件变了要重新注册）。 */
    private var attachedComponent: ComponentName? = null

    /** 系统真正绑定过的监听服务组件（被绑定 = 该组件已被系统启用）。 */
    private var connectedComponent: ComponentName? = null

    /** 上一次枚举会话是否被系统拒绝（用于只在翻转时记日志，避免刷爆车机磁盘）。 */
    private var enumerationDenied: Boolean? = null

    /** 每 RESCAN_MS 重扫一次。 */
    private val periodicRescan = object : Runnable {
        override fun run() {
            if (!started) return
            rescanNow()
            main.postDelayed(this, RESCAN_MS)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!started) return
            pushProgress()
            main.postDelayed(this, PROGRESS_TICK_MS)
        }
    }

    val track: TrackInfo? get() = current
    private var current: TrackInfo? = null

    /**
     * **会话记录表**（`MusicSessionTracker.Record`）。
     *
     * 用一个 `Map<MediaSession.Token, Record>`保存每个会话的
     * 「当前元数据 / 暂停态元数据 / 播放状态 / 用户是否按过暂停 / 最后 touch 时刻」，
     * 候选选择时用的是 （暂停后会保留上一首的元数据），
     * 而不是会话此刻上报的原始元数据。
     *
     * **必须按会话 token 索引，不能按包名。**
     *
     * 真机（领克 dcy11 / Android 9）实测：同一个音乐 App（`com.tencent.wecarflow`）
     * 会**同时发布两个 **（`会话候选变化 count=3`，两个都叫 wecarflow），
     * 其中**只有一个**带完整 metadata（歌名/歌手/时长/mediaId），另一个是空的。
     *
     * 按包名索引时，「空的那个会话」会先占住坑，后面带 metadata 的会话
     * 因为 `records.containsKey(pkg)` 被跳过 —— **永远拿不到歌名**，
     * 表现就是「音乐模块完全无法获取播放状态」。
     *
     * 按 token 索引，两个会话各自成一条候选，带 metadata 的那个会被选中。
     */
    private val records = LinkedHashMap<String, Record>()

    /**
     * 当前已绑定的会话 token（`MusicSessionTracker.selectedToken`）。
     *
     * 80ms 稳定判定是**会话级**的（比较的是 与候选的 token）
     * 不是包级 —— 同一个包的两个会话之间也要能互相替换。
     */
    private var selectedTokenKey: String? = null

    /** 上次记住的音乐包（MMKV `last_music_package`）：touch 时 +1ms 加权。 */
    private var lastMusicPkg: String = ""

    /**
     * 「用户自己按过播放/暂停」的标记。
     *
     * 在车机多媒体暂停时置 `true`
     * 之后点播放会走 DMT 专用的恢复路径（`tryResumeDmtPlayback`），
     * 而不是普通的。
     */
    private var customPlayFlag = false

    /**
     * 是否处于「用户请求恢复播放」状态。
     *
     * 它是 `tryResumeDmtPlayback` 的闸门
     * 只有用户明确点了播放才允许补发按键。
     */
    private var dmtResumeRequested = false

    // ---------------------------------------------------- 暂停态快照（第六十七轮）

    /**
     * 暂停时保留的元数据（**会话之外**的一份备份）。
     *
     * ## 为什么要在会话之外再存一份
     *
     * `Record` 是按会话 token 存的。车机音乐应用暂停时经常**把会话一起销毁**
     * （我们给车机多媒体的暂停下发的是 `stop()`），于是：
     *
     * - `Record` 被移除 → 它里面的 `pausedMetadata` 一起没了；
     * - 候选清单空了 → 界面清空 → **歌名、歌词全没了**；
     * - 再按播放也没有会话可恢复 → 只能「打开音乐 App」，用户看着像「播放按钮没用」。
     *
     * 所以这里在会话之外再存一份：会话没了，歌名 / 歌词还能继续显示着，
     * 播放按钮也知道该往哪个包恢复。
     */
    private var pausedSnapshot: MediaMetadata? = null

    /** 暂停快照对应的包名（恢复播放时往这个包发指令）。 */
    private var pausedSnapshotPkg: String = ""

    /** 暂停快照的时刻（选候选时当「最近更新」用）。 */
    private var pausedSnapshotAt = 0L

    /**
     * 「唤醒上次音乐包」是否已经做过（`MusicSessionTracker.defaultWakeDone`）。
     *
     * 在监听服务断开重连时会把它复位。
     */
    private var defaultWakeDone = false

    /** 第三十七轮：唤醒音乐应用后仍未接管到会话时的重试次数。 */
    private var wakeRetryCount = 0

    /**
     * 会话记录（`MusicSessionTracker.Record`）。
     */
    private inner class Record(
        /** 会话唯一标识。 */
        val tokenKey: String,
        val pkg: String,
        val controller: MediaController,
    ) {
        /** 最近一次收到的元数据。 */
        var metadata: MediaMetadata? = controller.metadata

        /** 暂停态保留的元数据（`Record.pausedMetadata`）。 */
        var pausedMetadata: MediaMetadata? =
            if (hasMetadata(controller.metadata)) controller.metadata else null

        /** 最近一次收到的播放状态。 */
        var state: PlaybackState? = controller.playbackState

        /** 用户是否主动按过暂停（`Record.userPauseRequested`）。 */
        var userPauseRequested = false

        /** 最后一次 touch 的时刻（`Record.lastTouchElapsed`）。 */
        var lastTouchElapsed: Long = SystemClock.elapsedRealtime()

        /**
         * 「是不是真的在放」的采样（第202轮，见 [SessionAudibility]）。
         *
         * 会话自报 PLAYING、但位置一直不推进的僵尸会话（真车上的 wecarflow）
         * 不能靠「活跃」抢卡片，也不能让 `nativeSourcePlaying` 变 true。
         */
        private var audibility = SessionAudibility.Sample()

        /** 真的在放（位置在推进，或刚恢复播放的宽限期内）。 */
        val audible: Boolean get() = audibility.audible

        /**
         * 这个会话所属 App 的 uid（第203轮，喂 [AudioOutputProbe]）。
         *
         * 查不到就 -1，探测层会把 -1 当「不在出声」，从而只走位置判据。
         */
        private val uid: Int by lazy {
            val ctx = appContext ?: return@lazy -1
            runCatching { ctx.packageManager.getPackageUid(pkg, 0) }.getOrDefault(-1)
        }

        /** 重新采样一次（状态变化时、以及每轮 reconcile 时调）。 */
        fun sampleAudibility(now: Long = SystemClock.elapsedRealtime()) {
            val s = state
            val before = audibility.audible
            // 第203轮：音频输出是地面真相，探测就绪后优先用它；
            // 没就绪（回调还没到 / 反射被拦）时传 null，回落位置判据。
            val outputting = if (uid > 0 && AudioOutputProbe.isReady()) AudioOutputProbe.isOutputting(uid) else null
            audibility = SessionAudibility.next(
                playing = s?.state == PlaybackState.STATE_PLAYING,
                positionMs = s?.position ?: -1L,
                prev = audibility,
                nowMs = now,
                outputting = outputting,
            )
            // 排障场景：「卡片为什么没跟这个会话」时，一眼看出它是不是被判成僵尸会话。
            if (audibility.audible != before) {
                Logx.i(
                    LogTags.MEDIA, "会话可听性变化",
                    "pkg" to pkg,
                    "token" to tokenKey,
                    "audible" to audibility.audible,
                    "state" to (s?.state ?: -1),
                    "positionMs" to (s?.position ?: -1L),
                    "uid" to uid,
                    "outputting" to outputting,
                )
            }
        }

        fun canRetainPause(): Boolean = PauseRetention.canRetainPause(
            pkg = pkg,
            state = state?.state,
            userPauseRequested = userPauseRequested,
        )

        fun effectiveMetadata(): MediaMetadata? {
            if (!hasMetadata(metadata) && canRetainPause()) return pausedMetadata
            return metadata
        }

        /**
         * 元数据变化。
         *
         * ## 第六十七轮改了什么
         *
         * 原来「元数据被撤掉」时会把暂停时留的那份也一起清掉
         * （除非正好处于可保留的暂停态）。
         * 于是「恢复播放时 App 先报状态、后报元数据」的那一瞬，
         * 歌名 / 歌词会空掉。
         *
         * 现在改成：
         * - **有真值** → 覆盖暂停时留的那份，暂停意图解除；
         * - **被撤成 null** → **留着**（只要不是换歌）；
         * - **换歌了** → 那份作废。
         *
         * 什么时候「暂停时留的那份」会被用上，由 [canRetainPause] 把关
         * （真正停下来了就该清屏）。
         */
        fun updateMetadata(m: MediaMetadata?) {
            if (hasMetadata(m)) {
                pausedMetadata = m
                // 有真值了 → 不再需要「暂停态保留」，暂停意图可以解除
                userPauseRequested = false
            } else if (identityChanged(pausedMetadata, m)) {
                // 换歌了 → 暂停时留的那份作废
                pausedMetadata = null
                userPauseRequested = false
            }
            metadata = m
        }

        fun updateState(s: PlaybackState?) {
            state = s
            sampleAudibility()
            val r = PauseRetention.onStateChanged(
                state = s?.state,
                userPauseRequested = userPauseRequested,
                hasMetadata = hasMetadata(metadata),
                hasPausedMetadata = pausedMetadata != null,
            )
            if (!r.keepPausedMetadata) pausedMetadata = null
            userPauseRequested = r.userPauseRequested
        }

        fun touch() {
            lastTouchElapsed = SystemClock.elapsedRealtime()
        }

        /**
         * 这个会话的回调（`MusicSessionTracker.C06122`）。
         *
         * 给**每一个**会话都注册回调（不只是当前选中的那个）
         * 因为候选选择要用各会话自己的 state / effectiveMetadata。
         */
        val callback = object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                //
                val s = controller.playbackState
                if (s != null && !isActiveState(s)) updateState(s)
                updateMetadata(metadata)
                touch()
                selectAndNotify("metadata")
                // 第一九五轮：**收藏态就藏在 metadata 的心形评分里**
                // （网易云 `vc/g.java` 的 `T(boolean star)` → `putRating(METADATA_KEY_USER_RATING, …)`），
                // 播放器收藏 / 取消收藏后都会重发 metadata → 这里顺手读一下。
                //
                // 第一九六轮：这段**不再只对网易云生效** —— 走标准评分通道的播放器
                // （汽水 `onSetRating` → `handleCollectOrUnCollectCommand`）
                // 都用同一套「心形评分」表达收藏态 → 统一按标准通道读。
                if (selectedTokenKey == tokenKey) {
                    updateActionState(
                        StandardMediaActions.favoriteHeart(metadata),
                        sessionPlayModeCode,
                        pkg,
                    )
                }
            }

            override fun onPlaybackStateChanged(state: PlaybackState?) {
                //
                updateState(state)
                touch()
                selectAndNotify("playback")
            }

            override fun onSessionDestroyed() {
                // —— 按 **token** 销记录
                // 不是按包名（同一个包可能有多个会话，销错会连累另一个）。
                records.remove(tokenKey)
                selectAndNotify("session-destroyed")
                requestRescan(debounceMs = 0)
            }

            /**
             * 会话事件（第127轮）：网易云的歌词就靠这条通道。
             *
             * 网易云车机版把歌词塞进 `MediaMetadata`（`android.media.metadata.LYRIC`）
             * **或**用会话事件推（`wt_music_lyric`）—— 走哪条由车机配置决定，
             * 所以两条都得接（协议见 [NeteaseSessionLyric]）。
             */
            override fun onSessionEvent(event: String, extras: Bundle?) {
                handleSessionEvent(tokenKey, pkg, event, extras)
            }
        }
    }

    /** 乐观 UI 的播放意图窗口。 */
    private var userTransportIntentPlaying: Boolean? = null
    private var userTransportIntentUntil = 0L

    /**
     * 上一次**真正下发**播放/暂停指令的时刻（第八十七轮）。
     *
     * 连点仲裁的锚点，见 [TransportIntent.nextToggleTarget]：
     * 只有真正下发过，才存在「命令还在路上、会话状态还没跟上」的时间窗；
     * 没下发的重复点击不应该延长窗口（否则连续轻点会让播放键失效）。
     */
    private var userTransportIntentAt = 0L

    /** 进度外推用的锚点（`MusicManager.lastPlaybackPosition/lastPositionUpdateTime`）。 */
    private var lastObservedPosition = 0L
    private var lastObservedPlaying = false
    private var lastPositionAt = 0L

    /**
     * 播放位置解析器（第三十三轮：抽成纯逻辑 `PlaybackPositionTracker`）。
     *
     * 之前这段是内联在 [pushProgress] 里的，会话**没给位置**（`position == -1`）时会算错。
     */
    private val positionTracker = PlaybackPositionTracker()

    /**
     * 播放停滞检测的锚点（`MusicManager.lastObservedMediaPos/lastObservedMediaPosAt`）。
     *
     * 播放状态报的是 PLAYING、但进度 2.5 秒内没前进超过 200ms，就当成「其实没在放」。
     */
    private var lastObservedMediaPos = -1L
    private var lastObservedMediaPosAt = 0L

    /** 2.5s 周期重扫的累计次数（只用于日志，便于判断「会话是不是一直没被发现」）。 */
    private var rescanCount = 0L

    /** 上一次的会话候选清单签名：只在清单变化时打 INFO，避免 2.5s 一次刷屏。 */
    private var lastCandidateSig = ""

    /** 用户主动点了「下一首」：用来把「用户切歌」和「自动切到下一曲」区分开。 */
    private var userSkipPending = false

    /** 停滞是否已经报过（避免每 200ms 重复打同一条 INFO）。 */
    private var stallReported = false

    /**
     * 最近一拍「位置还在不在往前走」（第三百三十四轮）。
     *
     * 蓝牙会话（AVRCP）自报的播放态会自己翻，但位置一直在走 ——
     * 所以「位置有没有推进」才是地面真相，这个结论喂给
     * [PlaybackUiPolicy.uiPlaying] 和会话自报的状态合起来判。
     */
    private var positionAdvancing = false

    /** 上一次对外播报的播放态（用于只在播放/暂停切换时打日志）。 */
    private var lastReportedPlaying: Boolean? = null

    /**
     * 播放态「暂停迟滞」（第201轮）：会话自己每 ~4s 在 PLAYING/PAUSED 之间翻时，
     * 界面上的播放键不再跟着一跳一跳（见 [PlaybackStateHold]）。
     */
    private val playingHold = PlaybackStateHold()

    fun addListener(l: Listener) {
        listeners.add(l)
        l.onTrackChanged(current)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    // ---------------------------------------------- 收藏态 / 播放模式（第一九五轮）

    /** 注册「收藏态 / 播放模式」监听（可选，见 [ActionStateListener]）。 */
    fun addActionStateListener(l: ActionStateListener) {
        actionStateListeners.add(l)
        l.onActionStateChanged(sessionFavoriteHeart, sessionPlayModeCode, controller?.packageName)
    }

    /** 注销「收藏态 / 播放模式」监听。 */
    fun removeActionStateListener(l: ActionStateListener) {
        actionStateListeners.remove(l)
    }

    /**
     * 更新收藏态 / 播放模式，**变了才通知**（第一九五轮）。
     *
     * @param heart 新的收藏态（null = 不知道）
     * @param code 新的播放模式编码（null = 不知道）
     * @param pkg 这个状态来自哪个包的会话（第一九六轮：收藏态要分清是谁的）
     */
    private fun updateActionState(heart: Boolean?, code: Int?, pkg: String?) {
        val heartChanged = heart != sessionFavoriteHeart
        val codeChanged = code != sessionPlayModeCode
        if (!heartChanged && !codeChanged) return
        sessionFavoriteHeart = heart
        sessionPlayModeCode = code
        if (heartChanged) {
            Logx.i(
                LogTags.MEDIA, "收藏态变化",
                "favorited" to heart, "pkg" to (pkg ?: controller?.packageName ?: ""),
            )
        }
        if (codeChanged) {
            Logx.i(
                LogTags.MEDIA, "播放模式变化",
                "code" to code, "pkg" to (pkg ?: controller?.packageName ?: ""),
            )
        }
        actionStateListeners.forEach { it.onActionStateChanged(sessionFavoriteHeart, sessionPlayModeCode, pkg) }
    }

    fun start(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        // 第203轮：注册音频输出探测（uid 级「谁真的在出声」），失败会自己降级。
        AudioOutputProbe.ensure(context.applicationContext)
        manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        val ctx = appContext
        val granted = ctx != null && NotificationAccess.isGranted(ctx)
        val mcc = ctx != null && NotificationAccess.hasMediaContentControl(ctx)
        val enumerable = ctx != null && NotificationAccess.sessionEnumerationAvailable(ctx)
        // 排障场景：车机上音乐接管不到时，先确认追踪器本身有没有正常起来
        Logx.i(
            LogTags.MEDIA, "媒体会话追踪启动",
            "rescanMs" to RESCAN_MS, "tickMs" to PROGRESS_TICK_MS,
            "manager" to (manager != null),
            "notifyAccess" to granted,
            "mediaContentControl" to mcc,
            "enumeration" to (if (enumerable) "可用" else "不可用"),
            "notifyComponents" to (ctx?.let { NotificationAccess.candidateComponents(it) } ?: emptyList<String>()),
        )
        if (!enumerable) {
            // 排障场景：两条通路都没有时，系统会拒绝 getActiveSessions()
            // （我们兜成空列表），光看「扫不到会话」完全分不清是没授权还是没音乐在播。
            Logx.w(
                LogTags.MEDIA, "媒体会话枚举不可用：既无通知使用权也无 MEDIA_CONTENT_CONTROL（音乐区将显示占位）",
                "pkg" to (ctx?.packageName ?: ""),
            )
        } else if (!granted) {
            // 有 MEDIA_CONTENT_CONTROL 兜底，枚举不受影响；但通知监听器没绑上，
            // 少了「通知变化即刻刷新」这条路（靠 2.5s 周期重扫顶）。
            Logx.i(
                LogTags.MEDIA, "未授予通知使用权，但已持有 MEDIA_CONTENT_CONTROL：会话枚举不受影响",
                "pkg" to (ctx?.packageName ?: ""),
            )
        }
        // 第128轮：**启动时就同步一次**兜底方控目标。
        //
        // 周期重扫是 2.5s 一次，而桥是在重扫之前就起来了 ——
        // 这 2.5 秒里兜底目标是空的，原车若此时回调方控会被
        // 「没有可用的三方目标」挡掉。启动即同步可以消掉这个窗口。
        ctx?.let { syncControlTarget(it) }
        main.postDelayed(this::tryAttach, 0)
        main.postDelayed(ticker, PROGRESS_TICK_MS)
        // MusicSessionTracker:461-462 —— 2.5s 周期重扫
        main.removeCallbacks(periodicRescan)
        main.postDelayed(periodicRescan, RESCAN_MS)
        // 第八十七轮：按设置页开关决定要不要接原车 MediaCenter（默认关）
        startBridgeIfEnabled()
    }

    fun stop() {
        // 第八十七轮：桥必须跟着 tracker 一起停 —— 否则后台线程还在拿 Binder 回调，
        // 用户关了「桥接」却仍被原车方控驱动（且会一直持有服务绑定）。
        if (bridgeEnabled) {
            bridgeEnabled = false
            OfficialMediaBridge.stop()
            VoiceMediaBridge.stop()
        }
        started = false
        attached = false
        attachedComponent = null
        connectedComponent = null
        connectedServices.clear()
        connectedComponents.clear()
        Logx.i(LogTags.MEDIA, "媒体会话追踪停止", "rescanCount" to rescanCount)
        main.removeCallbacksAndMessages(null)
        runCatching {
            manager?.removeOnActiveSessionsChangedListener(sessionsListener)
        }
        // 会话记录一起清掉
        for (rec in records.values) {
            runCatching { rec.controller.unregisterCallback(rec.callback) }
        }
        records.clear()
        releaseController()
    }

    // ---------------------------------------------------------------- attach

    private fun tryAttach(retryIndex: Int = 0) {
        if (!started) return
        val msm = manager ?: return
        val component = componentName() ?: return
        if (attached) {
            // 已经注册过、而且用的还是同一个组件 → 什么都不用做
            if (attachedComponent == component) return
            // 组件变了（通常是「刚启动时还没绑定上来」→ 后来系统绑定了真正被授权的那个）：
            // 先摘掉旧注册，再按新组件重新注册。
            // 注意 AOSP 的 addOnActiveSessionsChangedListener 对同一个 listener
            // 重复 add 是「打条 warn 就忽略」，不是抛异常 —— 不摘干净的话新组件不会生效。
            runCatching { msm.removeOnActiveSessionsChangedListener(sessionsListener) }
            attached = false
            Logx.i(
                LogTags.MEDIA, "会话监听换用新组件重新注册",
                "from" to (attachedComponent?.flattenToString() ?: ""),
                "to" to component.flattenToString(),
            )
        }
        val ok = runCatching {
            msm.addOnActiveSessionsChangedListener(sessionsListener, component, main)
            true
        }.getOrDefault(false)
        if (!ok) {
            // 排障场景：会话监听挂不上 → 永远扫不到音乐 App 的会话
            Logx.w(LogTags.MEDIA, "会话监听注册失败（将退避重试）", "retry" to retryIndex)
            val backoff = longArrayOf(0, 300, 800, 2000)
            if (retryIndex < backoff.size) {
                main.postDelayed({ tryAttach(retryIndex + 1) }, backoff[retryIndex])
            }
            return
        }
        attached = true
        attachedComponent = component
        val granted = appContext?.let { NotificationAccess.isGranted(it) } ?: false
        Logx.i(
            LogTags.MEDIA, "会话监听注册成功",
            "component" to component.flattenToString(),
            "notifyAccess" to granted,
        )
        rescanNow()
    }

    /**
     * 通知监听服务被系统绑定 = 系统确实把通知使用权给了我们。
     *
     * AOSP 只有把本应用写进 `enabled_notification_listeners` 才会绑定这个服务，
     * 所以「服务连上了」比「白名单串里有我们的组件」更权威 ——
     * 有些车机 ROM 是按**包级**授权的，白名单串里根本没有我们的组件名。
     */
    fun onListenerConnected(service: NotificationListenerService) {
        connectedServices.add(service.javaClass.name)
        // 系统绑定了哪个服务，就说明那个组件是被系统启用的监听器 ——
        // 枚举会话时必须传它（见 componentName() 的说明）
        val component = ComponentName(service.packageName, service.javaClass.name)
        connectedComponents.add(component)
        connectedComponent = component
        NotificationAccess.markListenerConnected(true)
        // 第九十七轮：**不再**在每次连接时把唤醒重试计数清零。
        //
        // 诊断包（4183）里两个通知监听组件（自己的 MediaNotificationListener +
        // 旧包名别名 MusicBridgeService）交替连接，每次连接都把 wakeRetryCount 归零，
        // 于是「唤醒上次音乐应用」的 PLAY 键被无休止地重发（16:38~16:39 每 2s 一次），
        // 音乐 App 被反复叫醒/暂停，界面播放态跟着跳。
        // 重试计数只在真的绑定到会话时清零（见 pushProgress 里 lastReportedPlaying 分支）。
        Logx.i(
            LogTags.MEDIA, "通知监听服务已连接（系统已授予通知使用权）",
            "service" to service.javaClass.name,
            "services" to connectedServices.size,
            "useComponent" to connectedComponent?.flattenToString(),
        )
        if (started) {
            tryAttach()
            main.removeCallbacks(periodicRescan)
            main.postDelayed(periodicRescan, RESCAN_MS)
            requestRescan(debounceMs = 0)
        }
        // 第三十七轮：**唤醒不再被 `started` 挡住**。
        //
        // 在监听服务连上后
        // 是**无条件**走一遍 `maybeWakeDefaultMusic` 的
        // （还带 0/300/800/2000ms 四次重试）。
        // 之前我们把唤醒整段放在 `if (started)` 里 ——
        // 真机「开机自启播放」恰好就是这个时序：系统绑定通知监听服务发生在
        //  之前，于是唤醒指令**一次都没发出去**，
        // 车机多媒体那个会话既没有 metadata 也不是 active（诊断包里
        // `meta=false active=false play=false`，桌面就一直「暂无播放」。
        maybeWakeDefaultMusic("listener-connected")
    }

    /**
     * 唤醒上次播过的音乐应用。
     *
     * 逻辑
     * - 只做一次（`defaultWakeDone`）；
     * - 已经选中了会话就不做；
     * - 记住的包是 mediacenter 就不做（那是车机媒体中心，不是真正的音乐 app）；
     * - 否则发一路**定向** `MEDIA_BUTTON`（126 = KEYCODE_MEDIA_PLAY），
     *   音乐应用收到后会重新发布，桌面就能接管到。
     */
    private fun maybeWakeDefaultMusic(reason: String) {
        if (defaultWakeDone) return
        if (controller != null) {
            defaultWakeDone = true
            return
        }
        val pkg = rememberedMusicPkg()
        // 只有「开机 / 通知监听重连」这种**系统发起的恢复**才允许用媒体键叫醒播放器。
        // 用户按媒体键走的是 [MainActivity] / [OemKeyReceiver] / 原车桥，
        // 它们在没有会话时必须放行，不能借这条路把 App 拉起来（见 [MediaKeyPolicy]）。
        if (!MediaKeyPolicy.shouldWakeOnBoot(
                hasSession = controller != null,
                rememberedPkg = pkg,
                isCarAudio = SessionChooser.isMediaCenter(pkg),
            )
        ) {
            return
        }
        defaultWakeDone = true
        Logx.i(LogTags.MEDIA, "唤醒上次播放的音乐应用", "pkg" to pkg, "reason" to reason)
        sendOrderedMediaButton(pkg, KeyEvent.KEYCODE_MEDIA_PLAY)
        // 第三十七轮：再补一路**通用**媒体键。
        //
        // 定向广播只送到目标包的 MediaButtonReceiver；这台车机上 `com.tencent.wecarflow`
        // 不一定收那路广播（诊断包里唤醒后依然 meta=false）。
        // 通用按键由系统路由给**当前活跃会话** —— 开机那一刻唯一的会话就是它，
        // 比定向广播更可能真的把音乐叫醒（我们自己的 `tryResumeDmtPlayback`
        // 在恢复播放时也是两路一起发。
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY, "唤醒上次音乐应用")
        // 在 +400ms / +1200ms 各刷一次；这里多刷几轮
        // 覆盖「车机多媒体比桌面晚起来」的自启播放场景。
        for (delay in WAKE_REFRESH_DELAYS_MS) {
            main.postDelayed({ requestRescan(debounceMs = 0) }, delay)
        }
        // 唤醒后还没接管到会话 → 隔一会儿再叫一次（最多 WAKE_RETRY_MAX 次）。
        main.postDelayed({
            if (controller == null && wakeRetryCount < WAKE_RETRY_MAX) {
                wakeRetryCount++
                defaultWakeDone = false
                Logx.i(
                    LogTags.MEDIA, "唤醒音乐应用后仍未接管到会话，再叫一次",
                    "pkg" to pkg, "retry" to wakeRetryCount,
                )
                maybeWakeDefaultMusic("wake-retry-$wakeRetryCount")
            }
        }, WAKE_RETRY_MS)
    }

    /** 记住的「上次音乐包」（MMKV）。 */
    private fun rememberedMusicPkg(): String {
        if (lastMusicPkg.isNotEmpty()) return lastMusicPkg
        val ctx = appContext ?: return ""
        return runCatching {
            LastTrackStore(ctx).load().packageName
        }.getOrDefault("")
    }


    fun onListenerDisconnected(service: NotificationListenerService?) {
        val name = service?.javaClass?.name
        if (name != null) connectedServices.remove(name) else connectedServices.clear()
        if (name != null) {
            service?.let { connectedComponents.remove(ComponentName(it.packageName, it.javaClass.name)) }
        } else {
            connectedComponents.clear()
        }
        NotificationAccess.markListenerConnected(connectedServices.isNotEmpty())
        if (connectedServices.isEmpty()) {
            // 全部断开：那个组件不再算「被启用」，枚举要换回白名单里命中的组件
            connectedComponent = null
        }
        Logx.w(
            LogTags.MEDIA, "通知监听服务已断开（通知使用权可能被撤销）",
            "service" to (name ?: ""),
            "remaining" to connectedServices.size,
        )
        // 第九十七轮：**不再**在监听断开时重置「唤醒上次音乐应用」。
        //
        // 4183 诊断包：两个通知监听组件交替连接/断开，每次断开都把 defaultWakeDone
        // 置 false，下一次连接又发一轮 PLAY（还带 3 次重试），音乐 App 被反复
        // 叫醒/暂停 —— 界面播放态跟着来回跳。唤醒是「开机叫醒一次」的行为，
        // 整进程只该做一轮；真要再来一轮由下一次 process 启动负责。
        // 还有别的服务连着就不清空当前会话
        if (connectedServices.isEmpty()) releaseController()
    }

    fun requestRescan(debounceMs: Long) {
        main.removeCallbacks(rescan)
        main.postDelayed(rescan, debounceMs)
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        reconcile(controllers ?: emptyList())
    }

    // ---------------------------------------------------------------- state

    fun lockToPackage(pkg: String) {
        lockedPkg = pkg
        Logx.d(LogTags.MEDIA, "锁定来源包", "pkg" to pkg)
        // `refreshInternal("source-lock")`
        // 而 是**同步**调 `reconcile(getActiveSessions(...))` 的。
        // 这里之前用的是 `requestRescan(0)`（postDelayed 异步）——
        // 调用方紧接着就 两次 rescan 都在锁被清掉之后才跑，
        // **锁定完全没生效**：切来源时那次「按锁定包选中」的 reconcile 从来没发生过，
        // 只能等目标 App 自己发布带元数据的会话（车机上实测 45 秒）。
        // 改成同步扫描，时序。
        rescanNow()
    }

    fun clearPackageLock() {
        lockedPkg = null
        Logx.d(LogTags.MEDIA, "释放来源包锁定")
        // `refreshInternal("source-auto")`（同步）
        rescanNow()
    }

    fun isLockedTo(pkg: String?): Boolean = !pkg.isNullOrEmpty() && pkg == lockedPkg

    /** 通知访问权限是否已授予（MusicBridgeService 的启用判断）。 */
    fun hasNotificationAccess(context: Context): Boolean = NotificationAccess.isGranted(context)

    // ---------------------------------------------------------------- scanning

    /**
     * 要传给 的组件。
     *
     * AOSP 的 `MediaSessionManager.getActiveSessions()` 文档写明
     * 「you must pass the ComponentName of your **enabled** listener」——
     * 权限校验是按组件**精确判定**的：传一个没被授权的组件进去，
     * 服务端会抛 `SecurityException("Missing permission to control media.")`。
     *
     * 所以这里不能固定用自己的主服务：车机出厂预置的白名单指向的是
     * **与同名的那个组件**（`com.ecarx.qq.tool.service.MusicBridgeService`）
     * 那个条目才是真正被系统启用的监听器。优先级：
     *
     * 1. 系统**实际绑定过**的监听服务（最权威：被绑定 = 已被启用）；
     * 2. 系统白名单里命中的候选组件；
     * 3. 自己的主服务（兜底）。
     */
    private fun componentName(): ComponentName? {
        val ctx = appContext ?: return null
        // 第九十七轮：组件选择要**稳定**。
        //
        // 真机上两个监听组件交替连接时，原来会把「最近连接的那个」当组件，
        // 每 2.5s 换一次 → remove/add 监听 → 触发一轮 rescan 与唤醒。
        // 现在：已注册组件只要还在线就继续用；否则优先自己的监听服务。
        val attachedNow = attachedComponent
        if (attachedNow != null && connectedComponents.contains(attachedNow)) return attachedNow
        val own = ComponentName(ctx, MediaNotificationListener::class.java)
        if (connectedComponents.contains(own)) return own
        // 其它组件（旧包名别名）在线也用，但只在没有自己的组件时
        connectedComponents.firstOrNull()?.let { return it }
        connectedComponent?.let { return it }
        NotificationAccess.grantedComponent(ctx)?.let { return it }
        return own
    }

    private fun rescanNow() {
        val ctx = appContext ?: return
        val msm = manager ?: return
        val component = componentName() ?: return
        val result = runCatching { msm.getActiveSessions(component) ?: emptyList() }
        val controllers = result.getOrDefault(emptyList())
        rescanCount++
        // 排障场景：会话枚举被系统拒绝（SecurityException）和「当前确实没音乐在播」
        // 表现都是空列表，必须分开 —— 否则根本看不出是没授权还是没歌。
        // AOSP MediaSessionService.enforceMediaPermissions() 在拿不到
        // MEDIA_CONTENT_CONTROL、且传入组件不是已启用的通知监听器时会抛这个异常。
        // 只在「翻转」时记一次：WARN 是落盘的，2.5s 一次会把车机磁盘刷爆。
        // 注意首次扫描不算「翻转」—— 否则一启动就会打一条「恢复正常」。
        val denied = result.exceptionOrNull() is SecurityException
        val prev = enumerationDenied
        enumerationDenied = denied
        if (denied && prev != true) {
            Logx.w(
                LogTags.MEDIA, "会话枚举被系统拒绝（组件未获通知使用权或缺 MEDIA_CONTENT_CONTROL）",
                "component" to component.flattenToString(),
                "error" to (result.exceptionOrNull()?.message ?: "SecurityException"),
            )
        } else if (!denied && prev == true) {
            Logx.i(LogTags.MEDIA, "会话枚举恢复正常")
        }
        // 排障场景：确认 2.5s 周期重扫确实在跑（若计数不涨，说明扫描线程被卡住）
        Logx.d(LogTags.MEDIA, "周期重扫", "count" to rescanCount, "sessions" to controllers.size)
        reconcile(controllers)
        syncControlTarget(ctx)
    }

    /**
     * 把「用户当前选的媒体源」翻译成包名，交给原车媒体桥当**兜底方控目标**（第128轮）。
     *
     * ## 为什么需要
     *
     * QQ 音乐车机版**不发布会话**，歌名只能靠它的三方广播；
     * 而广播要等 QQ 音乐自己开口才有（而且要先发 `action=100` 开门）。
     * 在那之前，**方控不能空等**：原车媒体桥注册上之后就会把方向盘按键交给我们，
     * 这时候我们得知道「按下去发给谁」—— 答案就是用户选的媒体源。
     *
     * 只认 [MediaSources.PRIMARY_PACKAGES] 里**固定的**三方播放器
     * （QQ 音乐车机版 / 网易云车机版 / 汽水车机版 …），
     * 「通用音乐 / 蓝牙 / USB」这些**拿不到固定包名** → 不设兜底目标；
     * 蓝牙音乐靠会话采样到的来源包名（`com.android.bluetooth` 一类）当目标，
     * 由桥转报给仪表（见 [MediaBridgePolicy.isBridgeable]）。
     */
    private fun syncControlTarget(ctx: Context) {
        val id = runCatching { Prefs(ctx).musicSource }.getOrNull().orEmpty()
        val pkg = MediaSources.PRIMARY_PACKAGES[id].orEmpty()
        OfficialMediaBridge.setControlTarget(pkg)
        // 第135轮：把「车机自带音源（爱趣听一类）正在放」告诉桥。
        //
        // `SessionBridge.pushToMediaCenter` 开头就是
        // `else if (isNativeSystemMediaSource(pkg)) { ...skip... }` ——
        // 车机自带音源在放的时候**不 claim**（对标 App 走的是同一条路）。我们照做：
        // 用户正在听电台时不去抢播放入口，别把声音切走。
        OfficialMediaBridge.setNativeSourcePlaying(nativeSourcePlaying())
    }

    /**
     * 系统里有没有**车机自带音源**（爱趣听一类）正在放（第一百三十五轮）。
     *
     * 判据：有一个会话处于 `PLAYING`，而它的包名**不在**三方在线播放器白名单里
     * （[MediaBridgePolicy.hasNativeSourcePlaying]）。
     *
     * 为什么能看见：`records` 收的是**所有可用会话**
     * （[SessionChooser.isUsablePackage] 只过滤自己 / systemui / launcher），
     * 爱趣听的会话在里面 —— 真车诊断包里就看到过
     * `candidatePkgs: com.android.bluetooth(meta=false)` 这种非三方来源。
     *
     * **系统蓝牙音乐是例外**：它不是原车自带音源，而是我们要转报给仪表的那一路
     * （[MediaBridgePolicy.isBluetoothSource]）。把它算进来会让桥一看到手机连上就
     * 注销让出方控 —— 仪表就再也看不到蓝牙歌名、方控也永远落不到它身上。
     */
    private fun nativeSourcePlaying(): Boolean {
        // 第202轮：只看**真的在放**的会话（位置在推进）。
        // 僵尸会话（自报 PLAYING、位置不动）不该让我们放弃 claim。
        // 修复：除了正在出声的车机自带音源外，当前已绑定会话或用户显式锁定包为车机自带音源
        // （例如爱趣听正在播或刚暂停、或选择了「多媒体」）时，同样应让出 MediaCenter 控制权。
        val playing = records.values
            .filter { it.audible }
            .map { it.pkg }
        return MediaBridgePolicy.shouldYieldToNative(
            playingPackages = playing,
            activeSessionPkg = controller?.packageName,
            lockedPkg = lockedPkg,
        )
    }

    private fun reconcile(controllers: List<MediaController>) {
        val now = SystemClock.elapsedRealtime()
        val selfPkg = appContext?.packageName
        // MusicSessionTracker.reconcile:509-523 —— 过滤不可用包名
        val usable = controllers.filter { SessionChooser.isUsablePackage(it.packageName, selfPkg) }
        // 排障场景：车机上「音乐没接管」时，要看出系统里到底有哪些会话、哪些被过滤掉了
        logCandidates(controllers, usable, selfPkg)
        // ——reconcile:515-537：见不到的会话建记录，消失的会话销记录 ——
        // **按会话 token 存活判定**（用 `HashSet<MediaSession.Token>`）
        // 不能按包名 —— 同一个包的多个会话要各自活着。
        val live = LinkedHashSet<String>()
        for (c in usable) {
            val pkg = c.packageName ?: continue
            val tokenKey = c.tokenKey()
            live.add(tokenKey)
            if (records.containsKey(tokenKey)) continue
            val rec = Record(tokenKey, pkg, c)
            rec.touch()
            records[tokenKey] = rec
            runCatching { c.registerCallback(rec.callback, main) }
                .onFailure { Logx.w(LogTags.MEDIA, "注册会话回调失败", it, "pkg" to pkg) }
            // 排障关键行：真车上同一个 App 会发两个会话，其中一个 metadata 是空的。
            // 把会话标识 + metadata 关键字段一起打出来，才能一眼看出「到底哪个会话有歌」。
            Logx.i(
                LogTags.MEDIA, "新增会话记录",
                "pkg" to pkg, "token" to tokenKey,
                "hasMeta" to hasMetadata(c.metadata),
                "state" to (c.playbackState?.state ?: -1),
                "title" to metaSnapshot(c.metadata).title,
                "displayTitle" to metaSnapshot(c.metadata).displayTitle,
                "artist" to metaSnapshot(c.metadata).artist,
                "mediaId" to metaSnapshot(c.metadata).mediaId,
                "durationMs" to metaSnapshot(c.metadata).durationMs,
            )
        }
        // 第202轮：每轮重扫都重新采样「是不是真的在放」——
        // 位置推进可能不伴随回调（有些播放器只更新 position 不重发 state）。
        for (rec in records.values) rec.sampleAudibility(now)
        val gone = records.keys.filter { it !in live }
        for (tokenKey in gone) {
            val rec = records.remove(tokenKey) ?: continue
            runCatching { rec.controller.unregisterCallback(rec.callback) }
            Logx.i(LogTags.MEDIA, "会话消失，移除记录", "pkg" to rec.pkg, "token" to tokenKey)
        }
        selectAndNotify("reconcile")
    }

    /**
     * 选出当前会话并把状态推给上层。
     *
     * 关键点：候选的「有没有元数据」用的是 ——
     * 暂停后即使会话把元数据撤了，也仍然算有歌（保留暂停时的那一份），
     * 所以暂停不会导致界面被清空。
     */
    private fun selectAndNotify(reason: String) {
        val now = SystemClock.elapsedRealtime()
        val candidates = buildCandidates()
        // —— 候选是**会话级**的
        // 已选中会话用 **token** 比对（用）。
        // 第202轮：不再把「设置里的来源」当**持久**优先项。
        //
        // 曾经的做法是把它当锁传给 chooser，想压住「谁活跃跟谁」——真机上代价是：
        // 设置里选的是 QQ、实际出声的是网易云，卡片却一直追 QQ（还会把网易云的歌
        // 标成 QQ 音乐）。现在只保留切来源那一瞬的临时锁（lockedPkg），之后完全按
        // 「谁真的在放」（候选里的 audible）选；设置里的来源只在没有播放时当默认。
        val best = SessionChooser.choose(
            candidates, lockedPkg, now, selectedTokenKey, lastMusicPkg,
        )
        if (best == null) {
            // —— 暂停态保留（第六十七轮）：会话没了，但歌名 / 歌词要留着
            //
            // 真机现象：车机音乐应用暂停时会把会话一起销毁 → 候选清单空了 →
            // 这里原来直接 `onTrackChanged(null)` → 界面清空 → 歌名、歌词全没，
            // 再按播放也没得恢复。
            //
            // 现在有「用户按过暂停」的快照时**不清屏**：把歌名 / 歌词继续显示着，
            // 播放按钮也知道往哪个包恢复。
            val snap = pausedSnapshot
            if (snap != null && current != null) {
                Logx.i(
                    LogTags.MEDIA,
                    "会话没了，保留暂停态的歌名与歌词",
                    "reason" to reason,
                    "pkg" to pausedSnapshotPkg,
                    "title" to current?.title,
                )
                // 播放态按「暂停」处理（本来就停着）
                applyPlayingUi(false)
                return
            }
            // 排障场景：没有选中任何会话 → 界面会显示「暂无播放」，这里要能看到候选清单
            Logx.w(
                LogTags.MEDIA,
                "没有选中任何会话（界面将清空）",
                "reason" to reason,
                "candidates" to candidates.size,
                "locked" to (lockedPkg ?: ""),
                "detail" to candidates.joinToString("; ") {
                    "${it.pkg}/${it.tokenKey} meta=${it.hasMetadata} active=${it.active}" +
                        " play=${it.playing} audible=${it.audible}"
                },
            )
            // notifyListeners(null,...) —— 上层据此清空「暂无播放」界面
            releaseController()
            current = null
            listeners.forEach { it.onTrackChanged(null) }
            return
        }
        val rec = records[best.tokenKey]
        if (rec == null) {
            releaseController()
            current = null
            listeners.forEach { it.onTrackChanged(null) }
            return
        }
        if (selectedTokenKey != best.tokenKey) bindController(rec) else pushMetadata(best)
    }

    /**
     * 候选清单（里对每个会话取的 state / effectiveMetadata）。
     *
     * **一个会话一条候选**（传的是 `List<MediaController>`）
     * 同一个包的多个会话会各自成为候选 —— 这正是真机上「两个 wecarflow 会话」的关键。
     */
    private fun buildCandidates(): List<SessionCandidate> = records.values.map { rec ->
        val snapshot = metaSnapshot(rec.effectiveMetadata())
        SessionCandidate(
            pkg = rec.pkg,
            tokenKey = rec.tokenKey,
            playing = rec.state?.state == PlaybackState.STATE_PLAYING,
            hasMetadata = MediaText.hasMetadata(snapshot),
            updatedAt = rec.lastTouchElapsed,
            title = snapshot.title,
            artist = snapshot.artist,
            active = isActiveState(rec.state),
            mediaCenter = SessionChooser.isMediaCenter(rec.pkg),
            audible = rec.audible,
        )
    }

    /**
     * 记录会话候选清单（每个包的可用性与被过滤的原因）。
     *
     * 排障场景：车机上「点了音乐没反应 / 没接管到 QQ 音乐」时，
     * 要能一眼看出系统里有哪些、哪个被当成系统进程过滤掉了。
     *
     * 清单**变化**时才打 INFO（落盘），没变化只打 DEBUG，避免 2.5s 一次把磁盘刷爆。
     */
    private fun logCandidates(
        all: List<MediaController>,
        usable: List<MediaController>,
        selfPkg: String?,
    ) {
        val usablePkgs = usable.mapNotNull { it.packageName }.toSet()
        val detail = all.joinToString("; ") { c ->
            val pkg = c.packageName.orEmpty()
            "pkg=$pkg usable=${pkg in usablePkgs} reason=${candidateReason(pkg, selfPkg)}"
        }
        val sig = detail
        if (sig != lastCandidateSig) {
            lastCandidateSig = sig
            if (all.isEmpty()) {
                Logx.w(LogTags.MEDIA, "系统里没有任何媒体会话", "selfPkg" to selfPkg)
            } else {
                Logx.i(
                    LogTags.MEDIA, "会话候选变化",
                    "count" to all.size, "usable" to usablePkgs.size, "detail" to detail,
                )
            }
        } else {
            Logx.d(
                LogTags.MEDIA, "会话候选未变化",
                "count" to all.size, "usable" to usablePkgs.size,
            )
        }
    }

    /** 候选被过滤掉的原因（对应 [SessionChooser.isUsablePackage] 的规则）。 */
    private fun candidateReason(pkg: String, selfPkg: String?): String {
        if (pkg.isEmpty()) return "包名为空"
        if (selfPkg != null && pkg == selfPkg) return "本应用自身"
        if (pkg == "android") return "系统进程"
        val lower = pkg.lowercase()
        if (lower.contains("launcher")) return "桌面/启动器"
        if (lower.contains("systemui")) return "系统 UI"
        return "可用"
    }

    private fun bindController(rec: Record) {
        releaseController()
        controller = rec.controller
        selectedTokenKey = rec.tokenKey
        // 排障场景：确认到底接管到了哪个 App、映射成了哪个来源
        val pkg = rec.pkg
        Logx.i(
            LogTags.MEDIA, "选中并绑定会话",
            "pkg" to pkg,
            "token" to rec.tokenKey,
            "sourceId" to sourceIdForPackage(pkg),
            "label" to sourceLabelForPackage(pkg),
            "locked" to (lockedPkg ?: ""),
        )
        pushMetadata(null)
        // 第八十七轮：换选中会话 = 仪表该换歌，立刻推一次（不等 200ms tick 的节流）
        syncBridge(force = true)
        // 第一九五轮：换了会话 → 收藏态重新读（心形评分就在 metadata 里），
        // 播放模式**复位成不知道**（新会话的模式我们还没问过）。
        //
        // 第一九六轮：收藏态改成**标准通道通用读法**（任何把收藏态放在
        // `METADATA_KEY_USER_RATING` 心形评分里的播放器都算）。
        updateActionState(
            StandardMediaActions.favoriteHeart(runCatching { rec.controller.metadata }.getOrNull()),
            null,
            pkg,
        )
    }

    /**
     * 解绑当前会话。
     *
     * 注意：**这里不再清「暂停态元数据」**。
     * `Record` 是按会话 token 存的，解绑并不会丢掉 `pausedMetadata`
     * 之前我们在解绑时清空，暂停一下就会把歌名和歌词一起清掉。
     */
    private fun releaseController() {
        // 第八十七轮：解绑时通知原车媒体桥。注意桥内部有 2.5s 防误清空延迟，
        // 暂停时车机 App 销毁会话不会让仪表立刻闪成空。
        if (bridgeEnabled) OfficialMediaBridge.update(null)
        controller = null
        // —— 解绑时清 selectedToken。
        selectedTokenKey = null
        // 第三十三轮：换会话要把位置锚点一起复位，否则新会话的位置会接着旧会话外推。
        positionTracker.reset()
        // 第201轮：换会话后播放态重新按第一拍采纳，别把上一个 App 的迟滞带过来。
        playingHold.reset()
        lastObservedPosition = 0L
        lastObservedPlaying = false
        lastPositionAt = 0L
    }

    // ---------------------------------------------------------------- metadata

    private fun metaSnapshot(meta: MediaMetadata?): MediaText.Meta {
        if (meta == null) return MediaText.Meta()
        val desc = meta.description
        return MediaText.Meta(
            title = meta.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            displayTitle = meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).orEmpty(),
            artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            albumArtist = meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty(),
            album = meta.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
            subtitle = desc?.subtitle?.toString().orEmpty(),
            descriptionTitle = desc?.title?.toString().orEmpty(),
            mediaId = meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty(),
            durationMs = meta.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            // 封面 URI：DISPLAY_ICON_URI → ART_URI
            artworkUri = meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI).orEmpty()
                .ifEmpty { meta.getString(MediaMetadata.METADATA_KEY_ART_URI).orEmpty() },
            // 播放器自带的歌词（第四十一轮新增）：metadata 自定义 key / description extras
            playerLyric = playerLyricOf(meta, desc),
        )
    }

    /**
     * 播放器自己带的歌词（第四十一轮新增）。
     *
     * 两个来源：
     * - `MediaMetadata` 的自定义 key（`lyric` / `lyrics` / `lrc` / `caption` …）；
     * - `MediaDescription.extras` 里 key 名带 `lyric` / `lrc` / `caption` 的字符串值。
     *
     * **没有**这条通道（读 `MediaDescription` 只取
     * `title` / `subtitle`，不看 `extras`，这里作为增强补上。
     *
     * 只有能解析出带时间戳的 LRC 才认（见 [PlayerLyric.findLrc]），
     * 免得把歌名里的方括号、描述里的 `[1]` 之类误当成歌词。
     */
    private fun playerLyricOf(meta: MediaMetadata, desc: MediaDescription?): String {
        val candidates = ArrayList<String?>(12)
        for (key in PlayerLyric.METADATA_LYRIC_KEYS) {
            runCatching { candidates.add(meta.getText(key)?.toString()) }
        }
        val extras = runCatching { desc?.extras }.getOrNull()
        if (extras != null) {
            runCatching {
                for (key in extras.keySet()) {
                    val lower = key.lowercase()
                    if (PlayerLyric.EXTRAS_KEY_HINTS.any { lower.contains(it) }) {
                        candidates.add(extras.get(key)?.toString())
                    }
                }
            }
        }
        return PlayerLyric.findLrc(candidates).orEmpty()
    }

    /**
     * 处理一条会话事件（第127轮）。
     *
     * ## 只认**当前选中**会话的事件
     *
     * 我们给**每个**会话都注册了回调（候选选择要用各自的 state / metadata），
     * 所以别的 App 的会话事件也会到这里 —— 必须按 **token** 过滤。
     *
     * 还没选中任何会话时（`selectedTokenKey == null`）：同一个包只有一个会话才认 ——
     * 网易云就只发一个会话（`SessionTag`），不会误伤。
     *
     * ## 过期事件要丢
     *
     * 网易云切歌时会先把上一首的歌词事件补发一遍（网络回来得慢）。
     * 事件里带了 `METADATA_KEY_MEDIA_ID`，和当前会话的歌 id 对不上就是过期。
     */
    private fun handleSessionEvent(
        tokenKey: String,
        pkg: String,
        event: String?,
        extras: Bundle?,
    ) {
        // ——第一九五轮：网易云的**播放模式**也是走会话事件回来的 ——
        //
        // 桌面发 `"get_play_mode_action"` → 网易云用同名 session event 回一条
        // （`yc/i.java`：`mediaSession.sendSessionEvent(action, bundle)`），
        // bundle 里是 `play_mode`（1/2/3）。
        //
        // 注意这段**必须放在歌词解析之前** —— 歌词解析对不认识的 event 直接 return，
        // 放到后面就永远收不到播放模式了。
        if (event == NeteaseMediaActions.ACTION_GET_PLAY_MODE ||
            event == NeteaseMediaActions.ACTION_PLAY_MODE
        ) {
            if (selectedTokenKey == tokenKey || selectedTokenKey == null) {
                val code = extras?.getInt(NeteaseMediaActions.EXTRA_PLAY_MODE, -1) ?: -1
                if (code > 0) {
                    updateActionState(sessionFavoriteHeart, code, pkg)
                }
            }
            // 播放模式事件**不是**歌词事件 → 到此为止
            return
        }
        // ——第一九六轮：网易云的**收藏结果**也是会话事件 ——
        //
        // 网易云处理完 `star_action` 会回一条同名 session event，
        // bundle 里是 `code` + `message`（0=成功 / -2=已经是该状态 / -1=失败）。
        // 桌面靠它把收藏态**校正**成播放器说的那个（见 [ActionStateListener]）。
        if (event == NeteaseMediaActions.ACTION_STAR) {
            if (selectedTokenKey == tokenKey || selectedTokenKey == null) {
                val code = extras?.getInt("code", -99) ?: -99
                val message = extras?.getString("message").orEmpty()
                Logx.i(
                    LogTags.MEDIA, "收到网易云收藏结果",
                    "pkg" to pkg,
                    "code" to code,
                    "message" to message,
                )
                actionStateListeners.forEach { it.onFavoriteResult(code, message, pkg) }
            }
            return
        }
        val parsed = NeteaseSessionLyric.parse(event, bundleToMap(extras)) ?: return
        if (!parsed.hasContent) return
        if (!acceptSessionEvent(tokenKey, pkg)) {
            Logx.d(
                LogTags.MEDIA, "忽略非选中会话的歌词事件",
                "pkg" to pkg, "event" to (event ?: ""),
            )
            return
        }
        // 过期判定：事件里的歌 id 与当前会话的歌 id 不一致 → 丢
        val record = records[tokenKey]
        val currentMediaId = record?.metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val eventMediaId = NeteaseSessionLyric.mediaIdOf(bundleToMap(extras))
        if (NeteaseSessionLyric.isStale(eventMediaId, currentMediaId)) {
            Logx.d(
                LogTags.MEDIA, "丢弃过期歌词事件（歌 id 不一致）",
                "pkg" to pkg, "event" to (event ?: ""),
                "eventMediaId" to eventMediaId, "currentMediaId" to (currentMediaId ?: ""),
            )
            return
        }
        Logx.i(
            LogTags.MEDIA, "收到会话歌词事件",
            "pkg" to pkg, "event" to (event ?: ""),
            "lrcLen" to parsed.lrc.length, "lines" to parsed.lines.size,
            "cleared" to parsed.cleared,
        )
        listeners.forEach {
            (it as? SessionLyricListener)?.onSessionLyric(pkg, parsed.lrc, parsed.lines, parsed.cleared)
        }
    }

    /**
     * 这条会话事件要不要认（按 token 过滤；详见 [handleSessionEvent]）。
     */
    private fun acceptSessionEvent(tokenKey: String, pkg: String): Boolean {
        val sel = selectedTokenKey
        if (sel != null) return sel == tokenKey
        return records.count { it.value.pkg == pkg } <= 1
    }

    /** `Bundle` → `Map`（会话事件载荷转成纯 Kotlin，方便复用 [NeteaseSessionLyric]）。 */
    private fun bundleToMap(bundle: Bundle?): Map<String, Any?> {
        if (bundle == null) return emptyMap()
        val out = HashMap<String, Any?>(bundle.size())
        runCatching {
            for (k in bundle.keySet()) out[k] = bundle.get(k)
        }
        return out
    }

    /** TITLE 或 DISPLAY_TITLE 任一非空。 */
    private fun hasMetadata(meta: MediaMetadata?): Boolean =
        MediaText.hasMetadata(metaSnapshot(meta))

    /** PLAYING(3) / BUFFERING(6) / CONNECTING(8)。 */
    private fun isActiveState(state: PlaybackState?): Boolean =
        PauseRetention.isActive(state?.state)

    /**
     * 换歌判定：暂停态保留的元数据与新元数据是不是同一首。
     *
     *
     * 比 MEDIA_ID / MEDIA_URI / ARTIST，外加时长。
     */
    private fun identityChanged(old: MediaMetadata?, new: MediaMetadata?): Boolean {
        if (old == null || new == null) return false
        for (key in arrayOf(
            MediaMetadata.METADATA_KEY_MEDIA_ID,
            MediaMetadata.METADATA_KEY_MEDIA_URI,
            MediaMetadata.METADATA_KEY_ARTIST,
        )) {
            val v = new.getString(key)
            if (!v.isNullOrEmpty() && v != old.getString(key)) return true
        }
        val dNew = new.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val dOld = old.getLong(MediaMetadata.METADATA_KEY_DURATION)
        return dNew > 0 && dOld > 0 && dNew != dOld
    }

    /**
     * 取值链
     * 歌名（resolveTrackName + 不稳定标题过滤）与歌手（resolveArtistName）。
     */
    private fun pushMetadata(ignored: SessionCandidate?) {
        val c = controller ?: return
        val state = c.playbackState
        // —— 暂停后仍然用保留的那份元数据
        val rec = records[c.tokenKey()]
        val meta = rec?.effectiveMetadata() ?: c.metadata
        val snapshot = metaSnapshot(meta)
        val pkg = c.packageName.orEmpty()
        val lyricSource = LyricMatch.isLyricTitleSource(pkg)

        val last = current
        val lastTitle = last?.title.orEmpty()
        val lastArtist = last?.artist.orEmpty()
        val lastDuration = last?.durationMs ?: 0L
        val lastMediaId = last?.mediaId.orEmpty()

        val artist = MediaText.resolveArtistName(snapshot, lyricSource).orEmpty()
        val newDuration = snapshot.durationMs
        val durationChanged = newDuration > 0 && lastDuration > 0 &&
            kotlin.math.abs(newDuration - lastDuration) > 2000
        val artistChanged = artist.isNotEmpty() && lastArtist.isNotEmpty() && artist != lastArtist
        val mediaIdChanged = snapshot.mediaId.isNotEmpty() && lastMediaId.isNotEmpty() &&
            snapshot.mediaId != lastMediaId
        val trackChanged = when {
            durationChanged -> true
            lyricSource -> artistChanged
            else -> mediaIdChanged
        }
        val allowFallback = !lyricSource || trackChanged || lastTitle.isEmpty()

        var title = MediaText.resolveTrackName(snapshot, lastTitle, lyricSource, allowFallback).orEmpty()
        // 取值链的第一手结果（后面可能被「稳定优先」规则替换，这里留一份用于日志）
        val resolvedTitle = title
        // —— 播放器自报的「当前歌词行」（第七十八轮新增）
        //
        // 原始 `METADATA_KEY_TITLE`（snapshot.title）在「歌词型来源」里装的是
        // **正在唱的那一句**，而不是歌名。这句话是「现在唱到哪」的权威答案，
        // 丢了它就只能靠联网查来的 LRC 时间轴去猜 —— 猜错就整句错位。
        val playerCurrentLine = MediaText.playerCurrentLine(
            rawTitle = snapshot.title,
            resolvedTitle = resolvedTitle,
            artist = artist,
            pkg = pkg,
        )
        // —— 稳定优先，别让「不稳定标题」顶掉上一首
        if (lyricSource && lastTitle.isNotEmpty() && !trackChanged && title != lastTitle) {
            Logx.d(
                LogTags.MEDIA, "歌名被上一首覆盖（稳定优先）",
                "resolved" to title, "use" to lastTitle, "pkg" to pkg,
            )
            title = lastTitle
        }
        if (lyricSource && MediaText.unstableTitle(title) && lastTitle.isNotEmpty()) {
            // 排障场景：歌名显示成了一句歌词（多见于蓝牙 / USB 这类「歌词型来源」）
            Logx.i(
                LogTags.MEDIA, "不稳定标题被过滤",
                "raw" to title, "use" to lastTitle, "pkg" to pkg,
            )
            title = lastTitle
        }
        if (title.isEmpty()) title = lastTitle

        // —— ALBUM_ART → ART → DISPLAY_ICON
        val artAlbum = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
        val artArt = meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        val artIcon = meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val sampleArtwork = artAlbum ?: artArt ?: artIcon
        val sampleArtUri = snapshot.artworkUri
        // —— 同一首歌内**封面粘性**（BUG-20261203-05）
        //
        // 蓝牙音乐的元数据是**分多次补发**的：车机蓝牙栈会交替发布「带 ALBUM_ART 的
        // 完整元数据」和「只有描述文本、没有图的元数据」。按样本各自解析封面，
        // 卡片就会在「真封面 ↔ 占位音符」之间来回跳 —— 真车诊断包实测 0.3~1.5s 一跳。
        // 歌名本来就有「稳定优先」，封面也必须一样：**没换歌 → 沿用上一份**。
        val sameSong = ArtworkRetention.sameSong(last?.pkg, lastTitle, pkg, title, trackChanged)
        val artwork = sampleArtwork ?: if (sameSong) last?.artwork else null
        val artworkUri = sampleArtUri.ifEmpty {
            if (sameSong) last?.artworkUri.orEmpty() else ""
        }
        // 排障场景：封面出不来看，是走了哪一级回退、还是退到了占位图
        val artFrom = when {
            artAlbum != null -> "ALBUM_ART"
            artArt != null -> "ART"
            artIcon != null -> "DISPLAY_ICON"
            // 会话只给了 URI→ 交给 CoverLoader 按 URI 加载
            sampleArtUri.isNotEmpty() -> "URI"
            // 这一样本没带封面，但同一首歌的上一份还有 → 沿用，别退回占位图
            artwork != null -> ArtworkRetention.FROM_STICKY
            else -> "占位"
        }

        // 第三百三十四轮：播放态**只认进度路径已经定好的那个结论**。
        //
        // 原来这里自己判（会话原始状态），而 [pushProgress]（200ms 一拍）判的是
        // 「迟滞 + 停滞判据」之后的结论 —— 两条路**口径不同、结论可以相反**：
        // 蓝牙会话（`com.android.bluetooth`）每 0.3~1s 推一次 metadata，
        // 两条路一交替，音乐卡上的播放/暂停键就一直跳
        // （真车 2026-12-05 反馈：「连接蓝牙音乐，音乐卡片播放按钮一直在播放和暂停跳动」）。
        val playing = decidedPlaying(state)

        // 位置同理：只认进度路径算好的那个（外推过的）。
        //
        // 原来这里推的是会话**原始**位置，而进度路径推的是**外推**位置 ——
        // 蓝牙会话每 0.3~1s 推一次 metadata，两条路一交替，
        // 进度条 / 歌词的位置就会来回跳。
        //
        // 换歌时例外：新歌的位置要回到会话给的值，不能沿用上一首的外推位置。
        val position = when {
            trackChanged -> state?.position ?: 0L
            else -> last?.positionMs ?: (state?.position ?: 0L)
        }
        val next = TrackInfo(
            pkg = pkg,
            title = title.ifEmpty { NO_PLAYBACK },
            artist = artist,
            album = snapshot.album,
            durationMs = newDuration,
            positionMs = position,
            playing = playing,
            artwork = artwork,
            sourceId = sourceIdForPackage(pkg),
            mediaId = snapshot.mediaId,
            // 封面 URI（会话没给 bitmap 时按 URI 加载；两个都没有才走网络搜索）
            artworkUri = artworkUri,
            // 播放器自带的歌词（第四十一轮新增）：有就用它，不联网
            playerLyric = snapshot.playerLyric,
            // 播放器自报的「当前歌词行」（第七十八轮新增）
            playerCurrentLine = playerCurrentLine,
        )
        lastMusicPkg = next.pkg
        // 换歌判定：用来区分「用户点的下一首」和「自动切到下一曲」
        //
        // 注意：上一状态是「暂无播放」时不算换歌 —— 那是**第一次真正开始播放**，
        // 不是「自动切到下一曲」。之前没区分，日志里会出现一堆假的「自动切到下一曲」。
        val wasIdle = lastTitle.isEmpty() || lastTitle == NO_PLAYBACK
        val firstRealPlay = last != null && wasIdle && title.isNotEmpty() && title != NO_PLAYBACK
        val songSwitched = last != null && !wasIdle &&
            (lastTitle != title || lastMediaId != snapshot.mediaId)
        if (songSwitched) {
            if (userSkipPending) {
                Logx.i(
                    LogTags.MEDIA, "切歌（用户指令）",
                    "pkg" to pkg, "from" to lastTitle, "to" to title, "mediaId" to snapshot.mediaId,
                )
                userSkipPending = false
            } else {
                // 排障场景：没有用户操作却换歌了 → 来源 App 自己切歌 / 会话被抢占
                Logx.i(
                    LogTags.MEDIA, "自动切到下一曲",
                    "pkg" to pkg, "from" to lastTitle, "to" to title, "mediaId" to snapshot.mediaId,
                )
            }
        } else if (firstRealPlay) {
            // 排障场景：从「暂无播放」第一次进入真实播放 —— 单独记一条，
            // 免得被误读成「来源 App 自己切了歌」。
            if (userSkipPending) {
                Logx.i(
                    LogTags.MEDIA, "首次进入真实播放（用户指令）",
                    "pkg" to pkg, "to" to title, "mediaId" to snapshot.mediaId,
                )
                userSkipPending = false
            } else {
                Logx.i(
                    LogTags.MEDIA, "首次进入真实播放",
                    "pkg" to pkg, "to" to title, "mediaId" to snapshot.mediaId,
                )
            }
        }
        // 取值链快照（歌名 / 歌手 / 时长 / 封面来源）：换歌时落盘，平时只进 Logcat
        logMetadataChain(
            snapshot, title, resolvedTitle, artist, newDuration, pkg, lyricSource, artFrom, songSwitched,
        )
        // 换歌 → 重置停滞检测锚点（在 transport 变化时重置
        // lastObservedMediaPos/lastObservedMediaPosAt，否则新歌会被误判成「卡住」
        if (last?.mediaId != next.mediaId || last?.title != next.title) {
            lastObservedMediaPos = -1L
            lastObservedMediaPosAt = SystemClock.uptimeMillis()
        }
        current = next
        // —— 真的放起来了 → 暂停态快照作废（它只是「暂停时的备份」）
        if (playing && hasMetadata(meta)) {
            pausedSnapshot = null
            pausedSnapshotPkg = ""
        }
        listeners.forEach { it.onTrackChanged(next) }
        listeners.forEach { it.onPlaybackChanged(playing, position) }
    }

    /**
     * 记录元数据取值链的结果。
     *
     * 排障场景：车机上「歌名不对 / 歌手不对 / 封面不出来」时，
     * 要能看到最终值是从 ART、ALBUM_ARTIST、DISPLAY_TITLE 还是描述里的副标题取来的。
     */
    private fun logMetadataChain(
        snapshot: MediaText.Meta,
        title: String,
        resolvedTitle: String,
        artist: String,
        durationMs: Long,
        pkg: String,
        lyricSource: Boolean,
        artFrom: String,
        songSwitched: Boolean,
    ) {
        val fields: Array<Pair<String, Any?>> = arrayOf(
            "pkg" to pkg,
            "title" to title,
            "titleFrom" to titleSourceOf(snapshot, lyricSource, title),
            "resolvedTitle" to resolvedTitle,
            "rawTitle" to snapshot.title,
            "displayTitle" to snapshot.displayTitle,
            "descTitle" to snapshot.descriptionTitle,
            "artist" to artist,
            "artistFrom" to artistSourceOf(snapshot, lyricSource, artist),
            "rawArtist" to snapshot.artist,
            "albumArtist" to snapshot.albumArtist,
            "subtitle" to snapshot.subtitle,
            "durationMs" to durationMs,
            "mediaId" to snapshot.mediaId,
            "artFrom" to artFrom,
            "artUri" to snapshot.artworkUri,
            "lyricSource" to lyricSource,
        )
        if (songSwitched) {
            Logx.i(LogTags.MEDIA, "元数据取值链（换歌）", *fields)
        } else {
            Logx.d(LogTags.MEDIA, "元数据取值链", *fields)
        }
    }

    /** 歌名最终取自哪个字段（仅用于日志定位「歌名不对」）。 */
    private fun titleSourceOf(snapshot: MediaText.Meta, lyricSource: Boolean, resolved: String): String {
        if (resolved.isEmpty()) return "NONE"
        if (!lyricSource) {
            return when {
                snapshot.descriptionTitle.isNotEmpty() && snapshot.descriptionTitle == resolved -> "DESCRIPTION_TITLE"
                snapshot.title.isNotEmpty() && snapshot.title == resolved -> "TITLE"
                else -> "FALLBACK"
            }
        }
        return when {
            snapshot.displayTitle.isNotEmpty() && snapshot.displayTitle == resolved -> "DISPLAY_TITLE"
            snapshot.title.isNotEmpty() && snapshot.title == resolved -> "TITLE"
            else -> "FALLBACK"
        }
    }

    /** 歌手最终取自哪个字段（仅用于日志定位「歌手不对」）。 */
    private fun artistSourceOf(snapshot: MediaText.Meta, lyricSource: Boolean, resolved: String): String {
        if (resolved.isEmpty()) return "NONE"
        if (lyricSource) {
            return when {
                snapshot.artist.isNotEmpty() && snapshot.artist == resolved -> "ARTIST"
                snapshot.albumArtist.isNotEmpty() && snapshot.albumArtist == resolved -> "ALBUM_ARTIST"
                else -> "COMBO"
            }
        }
        return when {
            snapshot.subtitle.isNotEmpty() && snapshot.subtitle == resolved -> "SUBTITLE"
            snapshot.artist.isNotEmpty() && snapshot.artist == resolved -> "ARTIST"
            snapshot.albumArtist.isNotEmpty() && snapshot.albumArtist == resolved -> "ALBUM_ARTIST"
            else -> "COMBO"
        }
    }

    // ---------------------------------------------------------------- progress

    /**
     * 播放停滞检测。
     *
     * 播放状态报 PLAYING、但进度在 [PLAYBACK_STALL_MS] 内**跟不上真实时间**，
     * 就认为实际没在播放，UI 要显示成暂停。
     *
     * ## 第三百三十四轮：位置是地面真相
     *
     * 旧判据是「比上一次**有推进**的位置多走 [STALL_ADVANCE_MS]（200ms）才算推进」。
     * 蓝牙会话（AVRCP）的位置**正好按真实时间 1:1 往前走**（每拍 ~200ms），
     * 正好卡在 `> 200` 的**严格大于**边界上：这一拍常常只走了 199ms →
     * 判成「没推进」→ 锚点不刷新 → 2.5s 后误判成「卡住」→
     * 界面被改判成暂停，而歌其实在放。
     *
     * 现在改成：位置相对**窗口起点**的推进量要**跟得上真实时间走过的那段**
     * （至少一半），才算「还在推进」。位置完全不动、或者只抖几毫秒，
     * 仍然判成「卡住」（那条判据是「显示播放却没声音」的头号原因，不能丢）。
     *
     * 另外：**推进与否与会话自报的播放态无关** ——
     * 蓝牙会话会在 PLAYING / PAUSED 之间自己翻，可位置一直在往前走。
     * 所以这里不管会话说什么都照常算推进，结果写进 [positionAdvancing]，
     * 由 [PlaybackUiPolicy] 拿去和会话自报的状态合起来判。
     *
     * @return true 表示「卡住了」
     */
    private fun isStalled(statePlaying: Boolean, positionMs: Long, nowMs: Long): Boolean {
        if (lastObservedMediaPos < 0) {
            // 还没锚过点：先记下窗口起点。
            lastObservedMediaPos = positionMs
            lastObservedMediaPosAt = nowMs
            stallReported = false
            positionAdvancing = false
            return false
        }
        val advanced = positionMs - lastObservedMediaPos
        val elapsed = nowMs - lastObservedMediaPosAt
        // 跟得上真实时间（至少走了一半）⇒ 还在推进。
        val keepingUp = advanced >= STALL_ADVANCE_MS || (elapsed > 0L && advanced * 2L >= elapsed)
        positionAdvancing = keepingUp
        if (keepingUp) {
            lastObservedMediaPos = positionMs
            lastObservedMediaPosAt = nowMs
            stallReported = false
            return false
        }
        val stalled = elapsed >= PLAYBACK_STALL_MS
        if (stalled && statePlaying && !stallReported) {
            stallReported = true
            // 排障场景：状态报「在放」但进度不动 —— 真机「显示播放却没声音」的头号原因
            Logx.i(
                LogTags.MEDIA, "播放停滞检测触发",
                "pkg" to controller?.packageName,
                "positionMs" to positionMs,
                "lastAdvanceAt" to lastObservedMediaPosAt,
                "stallMs" to elapsed,
            )
        }
        return stalled
    }

    /**
     * 界面播放态：**只认 [playingHold] 已经定好的结论**（第三百三十四轮）。
     *
     * 会话推 metadata 这条路**不再自己判**播放态 ——
     * 它推得比进度路径频繁得多（蓝牙会话 0.3~1s 一次），
     * 一旦在这里绕过迟滞与停滞判据，播放键就会在
     * 「会话原始态」和「迟滞后的态」之间来回跳。
     *
     * 还没采过样（刚绑定会话、进度路径还没跑第一拍）时，先按会话原始态起手。
     */
    private fun decidedPlaying(state: PlaybackState?): Boolean {
        playingHold.peek()?.let { return it }
        val observedPlaying = state?.state == PlaybackState.STATE_PLAYING
        val observedPaused = state?.state == PlaybackState.STATE_PAUSED ||
            state?.state == PlaybackState.STATE_STOPPED ||
            state?.state == PlaybackState.STATE_NONE
        return resolvePlaying(observedPlaying, observedPaused)
    }

    private fun pushProgress() {
        val c = controller ?: return
        val state = c.playbackState ?: return
        val now = SystemClock.uptimeMillis()
        val observed = state.position
        val observedPlaying = state.state == PlaybackState.STATE_PLAYING
        val observedPaused = state.state == PlaybackState.STATE_PAUSED ||
            state.state == PlaybackState.STATE_STOPPED ||
            state.state == PlaybackState.STATE_NONE

        val duration = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        // 位置解析（第三十三轮抽成纯逻辑 `PlaybackPositionTracker`）：
        // 「会话上报的位置 + 从锚点经过的时间」，并处理**会话没给位置**（-1）的情况。
        val position = positionTracker.resolve(observed, now, observedPlaying, duration)
        if (observed != lastObservedPosition || observedPlaying != lastObservedPlaying) {
            lastObservedPosition = observed
            lastObservedPlaying = observedPlaying
            lastPositionAt = now
        }
        // 排障场景：进度条上的位置是「外推」出来的，和会话上报的真实位置可能对不上。
        // 第三十三轮多带一个 `unknown`：会话没给位置时（position = -1）能一眼看出来。
        // 第三百三十四轮再带两个：`stalledMs`（停滞了多久）与 `held`（迟滞后的结论）——
        // 「会话说在放、界面却说暂停」时，这一行就能把两条判据的输入全带出来。
        if (observedPlaying) {
            Logx.d(
                LogTags.MEDIA, "进度外推",
                "pkg" to c.packageName,
                "observedMs" to observed,
                "positionMs" to position,
                "deltaMs" to (now - lastPositionAt),
                "unknown" to positionTracker.positionUnknown,
                "durationMs" to duration,
                "stalledMs" to (now - lastObservedMediaPosAt),
                "advancing" to positionAdvancing,
                "held" to playingHold.peek(),
            )
        }
        // —— 状态说在放、但进度不前进 = 停滞
        //
        // 第九十七轮：短暂卡顿（缓冲/切码率）不再直接把界面改判成「暂停」——
        // 真机诊断包里 wecarflow 缓冲时 PLAYING + position 卡 2.5s，
        // 老逻辑会让播放键在播放/暂停之间来回跳。
        val stalled = isStalled(observedPlaying, observed, now)
        val stalledMs = if (stalled) now - lastObservedMediaPosAt else 0L
        // 第201轮：先算「用户刚操作过吗」——
        // 用户意图必须立刻生效，不能被下面的暂停迟滞拖住（resolvePlaying 会消费意图）。
        val hadIntent = hasUserTransportIntent()
        val playing = playingHold.hold(
            resolvePlaying(
                PlaybackUiPolicy.uiPlaying(observedPlaying, positionAdvancing, stalledMs),
                observedPaused,
            ),
            now,
            immediate = hadIntent,
        )
        // 播放 / 暂停切换：只在切换时落盘（200ms 一次 tick 不打 INFO）
        if (lastReportedPlaying != playing) {
            lastReportedPlaying = playing
            Logx.i(
                LogTags.MEDIA, "播放状态变化",
                "pkg" to c.packageName,
                "playing" to playing,
                "positionMs" to position,
                "stalled" to stalled,
            )
        }
        listeners.forEach { it.onPlaybackChanged(playing, position) }
        current = current?.copy(
            positionMs = position,
            playing = playing,
        )
        // 第八十七轮：把播放态/元数据同步给原车媒体桥（内部 1s 节流，见 syncBridge）
        syncBridge()
    }

    // ---------------------------------------------------------------- OEM 媒体桥（第八十七轮）

    /** 上一次把采样推给原车媒体桥的时刻（`syncBridge` 节流用）。 */
    private var bridgeLastPushAt = 0L

    /** 上一次推给桥的播放态：播放/暂停一变就**绕过节流**立刻推。 */
    private var bridgeLastPushPlaying = false

    /** 第203轮：无会话切歌去重 —— 上一条动作 / 目标 / 时刻。 */
    private var bridgeLastSkipAction = ""
    private var bridgeLastSkipTarget = ""
    private var bridgeLastSkipAt = 0L

    /** 桥是否启用（对应设置页 `session_bridge_enabled`，默认关）。 */
    private var bridgeEnabled = false

    /**
     * 原车方控 / 仪表动作的落点（第八十七轮）。
     *
     * 为什么先校验包名：原车的回调是**异步**的，从「原车发回调」到「我们收到」之间
     * 用户可能已经切到别的音乐 App。若直接 `setPlaying`，就会把暂停/切歌打到新会话上。
     * 校验 `packageName == source` 正好把「这条回调是不是还属于当前会话」钉死。
     *
     * 为什么走 [setPlaying] 而不是直接 transport：原车方控连按两下时，
     * 幂等决策保证「最终状态 = 最后一次意图」，不会来回翻转。
     */
    private val mediaBridgeCommands = object : OfficialMediaBridge.Commands {
        override fun send(
            action: String,
            source: String,
            origin: MediaKeyPolicy.Origin,
            sourceAlive: Boolean,
        ): Boolean {
            // 第 333 轮返工：先做会话**活性**校验。缓存 controller 可能是播放器
            // force-stop 后留下的死会话；拿它当「有会话」下发，系统会回退到
            // 「最后一个媒体键接收者」，反而把播放器拉起来（BUG-20261203-02）。
            val c = controllableController()
            if (c != null && c.packageName == source) {
                return when (action) {
                    MediaButtonTransport.ACTION_PLAY -> setPlaying(true)
                    MediaButtonTransport.ACTION_PAUSE, "stop" -> setPlaying(false)
                    MediaButtonTransport.ACTION_NEXT -> {
                        next(); true
                    }
                    MediaButtonTransport.ACTION_PREVIOUS -> {
                        previous(); true
                    }
                    QqBroadcast.ACTION_REPLAY -> replaySession(c)
                    QqBroadcast.ACTION_FORWARD -> seekSessionRelative(c, VOICE_SEEK_STEP_MS)
                    QqBroadcast.ACTION_REWIND -> seekSessionRelative(c, -VOICE_SEEK_STEP_MS)
                    else -> false
                }
            }
            // QQ 车机版无可用 MediaSession，但它已在运行且有广播样本（sourceAlive=true）时，
            // 走定向广播 `ACTION_VIEW` + `qqmusiccar://?action=20&m0=…` 可在后台直接控制播放，
            // 不会把 QQ 界面拉到前台（不违背 BUG-20261203-02）。
            if (sourceAlive && PlayTarget.isQqTarget(source)) {
                val ctx = appContext
                if (ctx != null) {
                    val ok = QqBroadcast.sendControlBroadcast(ctx, action)
                    Logx.i(
                        LogTags.MEDIA, "OEM 回调 → QQ 后台广播控制",
                        "action" to action, "source" to source, "ok" to ok,
                    )
                    if (ok) return true
                }
            }
            // —— 没有可控制的会话 ——
            //
            // 第 333 轮：普通媒体键在没有**可用**会话时不再转发、也不再拉起播放器
            // （BUG-20261203-02：方向盘第一次按键就把音乐应用拉到台前）。
            //
            // 但上一首/下一首是例外（第203轮 / BUG-20261202-04）：蓝牙音乐在后台时
            // controller 会短暂为空，若把切歌也当「过期回调」丢掉，仪表切歌就要先
            // 进入音乐应用才生效。这里只做包名定向或通用媒体键，不打开任何界面。
            if (
                action == MediaButtonTransport.ACTION_NEXT ||
                action == MediaButtonTransport.ACTION_PREVIOUS
            ) {
                return routeSkipWithoutSession(action, source)
            }
            // 放开「播放」冷启动：App 尚未打开（无活跃会话）时，收到小咔「继续播放/播放」或选源播放，
            // 直接冷启动目标音乐 App 并在会话就绪后自动起播（暂停/停止/切歌仍不弹起界面）。
            if (action == MediaButtonTransport.ACTION_PLAY || origin == MediaKeyPolicy.Origin.SOURCE_SELECTED) {
                val ctx = appContext
                if (ctx != null) {
                    val target = source.takeIf { it.isNotBlank() && MediaBridgePolicy.isBridgeable(it) }
                        ?: voiceDefaultTarget(ctx)
                    if (PlayTarget.isQqTarget(target) ||
                        PlayTarget.noSessionAction(target) == PlayTarget.NoSessionAction.SELECTED_SOURCE
                    ) {
                        val ok = coldStartAndPlay(ctx, target, "OEM 回调(${origin.name})")
                        Logx.i(
                            LogTags.MEDIA, "OEM 播放回调：无会话，冷启动目标播放器并自动起播",
                            "action" to action, "target" to target, "origin" to origin.name, "ok" to ok,
                        )
                        return ok
                    }
                }
            }
            // 非播放类媒体键（暂停/停止等）在没有可用会话时不做任何动作，不弹起播放器。
            Logx.i(
                LogTags.MEDIA, "OEM 方控回调：没有可用会话，忽略（不转发、不拉起播放器）",
                "action" to action, "source" to source, "origin" to origin.name,
                "sourceAlive" to sourceAlive, "current" to (c?.packageName ?: ""),
            )
            return false
        }

        override fun setLoopMode(loopMode: Int, source: String): Boolean {
            val ctx = appContext ?: return false
            val target = source.ifBlank { voiceDefaultTarget(ctx) }
            return MusicController.get().setPlayModeFromVoice(loopMode, target)
        }

        override fun setFavorite(favorited: Boolean, source: String): Boolean {
            val ctx = appContext ?: return false
            if (MusicController.get().setFavoriteFromVoice(favorited)) return true
            val target = source.ifBlank { voiceDefaultTarget(ctx) }
            return PlayTarget.isQqTarget(target) && QqBroadcast.sendFavorite(ctx, favorited)
        }
    }

    /**
     * **广播来源**的方控落点（第126轮）。
     *
     * QQ 音乐车机版不发布可用的 MediaSession，所以原车把方控交给我们之后，
     * 不能再走 `MediaController.transportControls`（那是给「有会话的来源」用的），
     * 得改走 QQ 音乐自己的三方广播协议。
     *
     * 由 [MusicController] 注入（它才是收 QQ 广播的那个）。
     *
     * @param action `play` / `pause` / `next` / `previous`
     * @return 是否真的把命令发出去了
     */
    var broadcastControl: ((String) -> Boolean)? = null

    /**
     * 小咔语音音乐意图的落点（[VoiceMediaBridge] 的回调实现）。
     *
     * 语音→mediacenter 的链路见 [VoiceMediaBridge] 的类注释；
     * 这里只负责把意图翻成 QQ 广播 / 会话传输：
     *
     * | 意图 | QQ 音乐落点 |
     * |---|---|
     * | 搜索（关键词） | 广播 `action=8` + Base64(search_key)，停在搜索结果页 |
     * | 播放 + 关键词 | 广播 `action=8` + `m1=true`，直接起播首条结果 |
     * | 播放我喜欢（w=1） | 广播 `action=4`（我喜欢页）+ `m1=true` |
     * | 推荐（w=2） | 广播 `action=5`（音乐馆页）+ `m1=true` |
     * | 播放/暂停/上/下一首 | URI 通道 `action=20&m0=…`（[QqBroadcast.sendControl]） |
     *
     * 目标不是 QQ 音乐时（默认媒体源选了网易云/汽水等）：搜索类接口没有，
     * 退化为「把目标拉起来 + 播放」；传输控制走目标自己的会话。
     */
    private val voiceSink = object : VoiceMediaBridge.Sink {
        override fun onSearch(query: VoiceMediaBridge.Query) {
            val ctx = appContext ?: return
            val kw = query.keyword()
            val target = voiceDefaultTarget(ctx)
            Logx.i(
                LogTags.MEDIA, "语音搜索意图",
                "kw" to kw, "target" to target, "src" to query.sourceType,
            )
            if (PlayTarget.isQqTarget(target) && kw.isNotBlank()) {
                QqBroadcast.sendSearch(ctx, kw, directPlay = false)
            } else {
                // 其它播放器没有对外搜索接口：至少把 App 拉起来（用户可在里面搜）。
                launchMusicApp(target)
            }
        }

        override fun onPlay(query: VoiceMediaBridge.Query) {
            val ctx = appContext ?: return
            val kw = query.keyword()
            val target = voiceDefaultTarget(ctx)
            Logx.i(
                LogTags.MEDIA, "语音播放意图",
                "kw" to kw, "w" to query.targetPlayType, "target" to target,
            )
            if (PlayTarget.isQqTarget(target)) {
                when (query.targetPlayType) {
                    1 -> QqBroadcast.sendPage(ctx, PAGE_MY_FAVORITE, directPlay = true)
                    2 -> QqBroadcast.sendPage(ctx, PAGE_MUSIC_HALL, directPlay = true)
                    else -> if (kw.isNotBlank()) {
                        QqBroadcast.sendSearch(ctx, kw, directPlay = true)
                    } else {
                        voiceTransport(MediaButtonTransport.ACTION_PLAY, target)
                    }
                }
            } else {
                coldStartAndPlay(ctx, target, "语音播放意图")
            }
        }

        override fun onCtrl(cmd: Int) {
            val action = when (cmd) {
                0 -> MediaButtonTransport.ACTION_PLAY
                1 -> MediaButtonTransport.ACTION_PREVIOUS
                2 -> MediaButtonTransport.ACTION_NEXT
                3 -> "stop"
                else -> return
            }
            val ctx = appContext ?: return
            val target = controllableController()?.packageName?.takeIf { it.isNotBlank() }
                ?: voiceDefaultTarget(ctx)
            Logx.i(LogTags.MEDIA, "语音媒体控制", "cmd" to cmd, "action" to action, "target" to target)
            voiceTransport(action, target)
        }

        override fun onCollect(favorited: Boolean) {
            val ctx = appContext ?: return
            // 优先走桌面媒体控制器：它知道当前收藏态，能按**目标态**下发
            // （QQ 的三方通道只有 toggle，直接发会把已收藏的歌取消掉）。
            if (MusicController.get().setFavoriteFromVoice(favorited)) {
                Logx.i(LogTags.MEDIA, "语音收藏", "favorited" to favorited, "via" to "controller")
                return
            }
            // 控制器没起来时的兜底：按默认媒体源直接下发（QQ 通道是 toggle）。
            val target = controllableController()?.packageName?.takeIf { it.isNotBlank() }
                ?: voiceDefaultTarget(ctx)
            val ok = PlayTarget.isQqTarget(target) &&
                QqBroadcast.sendFavorite(ctx, favorited)
            Logx.i(
                LogTags.MEDIA, "语音收藏",
                "favorited" to favorited, "target" to target, "ok" to ok, "via" to "fallback",
            )
        }
    }

    /** QQ 音乐 `dispatcherThirdAction` 的页面索引：4=我喜欢，5=音乐馆。 */
    private val PAGE_MY_FAVORITE = 4
    private val PAGE_MUSIC_HALL = 5

    /**
     * 语音点播/搜索的目标包：设置页的「默认媒体源」。
     *
     * 没设置、没装或选的是蓝牙/USB/多媒体这类通路时，回落到 QQ 音乐
     * （本功能的默认接管对象）。
     */
    private fun voiceDefaultTarget(ctx: Context): String {
        val id = runCatching { Prefs(ctx).musicSource }.getOrNull().orEmpty()
        val pkg = MediaSources.PRIMARY_PACKAGES[id]
        return if (pkg.isNullOrBlank() || !isPackageInstalled(pkg)) QqBroadcast.PACKAGE else pkg
    }

    /**
     * 语音传输控制（播放/暂停/上一首/下一首/停止）。
     *
     * 目标有可用会话 → 走会话传输；QQ 音乐（无会话）→ 走广播协议；
     * 其它没会话的 → 切歌走定向媒体键，播放则拉起 App。
     */
    private fun voiceTransport(action: String, target: String): Boolean {
        val c = controllableController()
        if (c != null && c.packageName == target) {
            return when (action) {
                MediaButtonTransport.ACTION_PLAY -> setPlaying(true)
                MediaButtonTransport.ACTION_PAUSE, "stop" -> setPlaying(false)
                MediaButtonTransport.ACTION_NEXT -> {
                    next(); true
                }
                MediaButtonTransport.ACTION_PREVIOUS -> {
                    previous(); true
                }
                QqBroadcast.ACTION_REPLAY -> replaySession(c)
                QqBroadcast.ACTION_FORWARD -> seekSessionRelative(c, VOICE_SEEK_STEP_MS)
                QqBroadcast.ACTION_REWIND -> seekSessionRelative(c, -VOICE_SEEK_STEP_MS)
                else -> false
            }
        }
        if (PlayTarget.isQqTarget(target)) {
            val ctx = appContext
            if (action == MediaButtonTransport.ACTION_PLAY && ctx != null && !isQqWarm()) {
                return coldStartAndPlay(ctx, target, "语音播放冷启动")
            }
            val ok = broadcastControl?.invoke(action) ?: false
            Logx.i(LogTags.MEDIA, "语音媒体控制 → QQ 广播", "action" to action, "ok" to ok)
            return ok
        }
        if (action == MediaButtonTransport.ACTION_PLAY) {
            val ctx = appContext ?: return launchMusicApp(target)
            return coldStartAndPlay(ctx, target, "语音控制冷启动")
        }
        return routeSkipWithoutSession(action, target)
    }

    /** QQ 音乐当前是否已有热态（活跃会话或最近收到过广播曲目）。 */
    private fun isQqWarm(): Boolean {
        val c = controllableController()
        if (c != null && PlayTarget.isQqTarget(c.packageName)) return true
        return PlayTarget.isQqTarget(MusicController.get().track?.pkg)
    }

    /** 冷启动自动起播的代数号（新指令会作废旧轮询）。 */
    private var coldPlayGen = 0

    /**
     * 冷启动目标音乐 App 并自动起播：
     * - QQ 音乐：走 `DispacherActivityForThird(action=5, m1=true)` 直接拉起并起播 + 开门广播 + 兜底轮询；
     * - 网易云 / 汽水等：`launchMusicApp` 后在 6.5s 内短轮询等待 `MediaSession` 就绪并补发 `PLAY`。
     */
    private fun coldStartAndPlay(ctx: Context, target: String, reason: String): Boolean {
        val c = controllableController()
        if (c != null && c.packageName == target) {
            return setPlaying(true)
        }
        if (PlayTarget.isQqTarget(target)) {
            val ok = QqBroadcast.sendPage(ctx, PAGE_MUSIC_HALL, directPlay = true)
            QqBroadcast.openSendDoor(ctx)
            Logx.i(LogTags.MEDIA, "冷启动起播 → QQ 音乐馆直播", "reason" to reason, "ok" to ok)
            if (ok) scheduleColdAutoPlay(target)
            return ok
        }
        val launched = launchMusicApp(target)
        Logx.i(LogTags.MEDIA, "冷启动起播 → 拉起第三方 App", "reason" to reason, "target" to target, "launched" to launched)
        if (launched) scheduleColdAutoPlay(target)
        return launched
    }

    /** 拉起后短轮询等待目标会话就绪并自动起播（已起播则提前结束）。 */
    private fun scheduleColdAutoPlay(target: String) {
        val gen = ++coldPlayGen
        val delays = longArrayOf(1_200L, 2_600L, 4_500L, 6_500L)
        delays.forEachIndexed { idx, delayMs ->
            main.postDelayed({
                if (gen != coldPlayGen) return@postDelayed
                val c = controllableController()
                if (c != null && c.packageName == target) {
                    val state = runCatching { c.playbackState?.state }.getOrNull()
                    if (state == PlaybackState.STATE_PLAYING) {
                        coldPlayGen++
                        Logx.i(LogTags.MEDIA, "冷启动自动起播：已在播放，结束轮询", "target" to target)
                        return@postDelayed
                    }
                    val ok = setPlaying(true)
                    if (!ok && PlayTarget.isQqTarget(target)) {
                        val ctx = appContext
                        if (ctx != null) {
                            val bOk = QqBroadcast.sendControlBroadcast(ctx, MediaButtonTransport.ACTION_PLAY)
                            Logx.i(LogTags.MEDIA, "冷启动自动起播：QQ 会话未接，改走后台广播 PLAY", "ok" to bOk)
                            if (bOk) coldPlayGen++
                            return@postDelayed
                        }
                    }
                    Logx.i(LogTags.MEDIA, "冷启动自动起播：会话就绪，已下发 PLAY", "target" to target, "ok" to ok)
                    if (ok) coldPlayGen++
                    return@postDelayed
                }
                if (PlayTarget.isQqTarget(target)) {
                    val ctx = appContext
                    if (ctx != null) {
                        QqBroadcast.openSendDoor(ctx)
                        if (MusicController.get().track?.pkg == target && MusicController.get().track?.playing == true) {
                            coldPlayGen++
                            Logx.i(LogTags.MEDIA, "冷启动自动起播：QQ 广播已在播放", "target" to target)
                            return@postDelayed
                        }
                        if (idx >= 1) QqBroadcast.sendControlBroadcast(ctx, MediaButtonTransport.ACTION_PLAY)
                    }
                } else if (idx == delays.lastIndex) {
                    // 末次兜底：若目标仍未暴露 MediaSession，定向发一次媒体播放键
                    sendOrderedMediaButton(target, KeyEvent.KEYCODE_MEDIA_PLAY)
                    Logx.i(LogTags.MEDIA, "冷启动自动起播：末次兜底定向播放键", "target" to target)
                }
            }, delayMs)
        }
    }

    /** 语音「重播 / 再听一遍」：把当前会话进度拉回 0 并确保起播。 */
    private fun replaySession(c: MediaController): Boolean {
        val ok = runCatching {
            c.transportControls.seekTo(0L)
            c.transportControls.play()
            true
        }.getOrDefault(false)
        Logx.i(LogTags.MEDIA, "语音媒体控制：会话重播", "pkg" to c.packageName, "ok" to ok)
        return ok
    }

    /** 语音「快进 / 快退」：按当前进度相对跳转（无进度时回落 fastForward/rewind）。 */
    private fun seekSessionRelative(c: MediaController, deltaMs: Long): Boolean {
        val ok = runCatching {
            val state = c.playbackState
            val pos = state?.position ?: -1L
            if (pos >= 0L) {
                val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                val target = (pos + deltaMs).let { t ->
                    when {
                        t < 0L -> 0L
                        dur > 0L && t > dur -> (dur - 1_000L).coerceAtLeast(0L)
                        else -> t
                    }
                }
                c.transportControls.seekTo(target)
            } else if (deltaMs >= 0L) {
                c.transportControls.fastForward()
            } else {
                c.transportControls.rewind()
            }
            true
        }.getOrDefault(false)
        Logx.i(
            LogTags.MEDIA, "语音媒体控制：会话快进/快退",
            "pkg" to c.packageName, "deltaMs" to deltaMs, "ok" to ok,
        )
        return ok
    }

    private val VOICE_SEEK_STEP_MS = 15_000L

    /** 按设置页开关启动 OEM 媒体桥（`session_bridge_enabled`，默认 false）。 */
    private fun startBridgeIfEnabled() {
        val ctx = appContext ?: return
        bridgeEnabled = runCatching { Prefs(ctx).flag(BRIDGE_PREF_KEY) }.getOrDefault(false)
        if (!bridgeEnabled) {
            // 默认关：普通手机 / 没开开关的用户走到这里就结束，什么都不碰
            Logx.i(LogTags.MEDIA, "OEM 媒体桥未启用（session_bridge_enabled=false）")
            return
        }
        Logx.i(LogTags.MEDIA, "OEM 媒体桥启用，开始注册到原车媒体中心")
        OfficialMediaBridge.setNativeSourcePlaying(nativeSourcePlaying())
        OfficialMediaBridge.setControlTarget(voiceDefaultTarget(ctx))
        OfficialMediaBridge.start(ctx, mediaBridgeCommands) { onBridgeChanged() }
        // 语音通道与方控桥同开关：向 mediacenter 声明 {-2,6}，
        // 让小咔的「播放某某 / 搜索」越过爱趣听落到桌面（见 VoiceMediaBridge）。
        VoiceMediaBridge.start(ctx, voiceSink)
    }

    /**
     * 设置页切「桥接开关」后**立即**生效（第八十七轮）。
     *
     * 为什么需要：桥只在 [start] 里按开关判一次（见 [startBridgeIfEnabled]）。
     * 用户在设置页打开开关时桌面前台还在跑、[start] 早就过去了，不补这一下
     * 就会「开了没反应，得重启桌面」。启动 / 停止本身是幂等的
     * （[OfficialMediaBridge.start] / [OfficialMediaBridge.stop] 各有 running 判断），
     * 重复调用安全；开着的时候再调一次什么都不做。
     */
    fun syncBridgePreference() {
        val ctx = appContext ?: return
        val enabled = runCatching { Prefs(ctx).flag(BRIDGE_PREF_KEY) }.getOrDefault(false)
        if (enabled == bridgeEnabled) return
        if (!enabled) {
            bridgeEnabled = false
            Logx.i(LogTags.MEDIA, "OEM 媒体桥关闭（设置页切换，即时生效）")
            OfficialMediaBridge.stop()
            VoiceMediaBridge.stop()
            return
        }
        bridgeEnabled = true
        Logx.i(LogTags.MEDIA, "OEM 媒体桥启用（设置页切换，即时生效），开始注册到原车媒体中心")
        OfficialMediaBridge.setNativeSourcePlaying(nativeSourcePlaying())
        OfficialMediaBridge.setControlTarget(voiceDefaultTarget(ctx))
        OfficialMediaBridge.start(ctx, mediaBridgeCommands) { onBridgeChanged() }
        VoiceMediaBridge.start(ctx, voiceSink)
        // 新注册的桥手上还没有任何播放信息，先推一帧当前会话，仪表不用等下一个 tick
        main.post { syncBridge(force = true) }
    }

    /**
     * 原车回调之后的刷新（第八十七轮）。
     *
     * 原车方控把动作转给我们之后，会话状态要过一会儿才变；主动推一次进度，
     * 让 UI / 仪表尽快对齐（不用等 200ms tick）。
     */
    private fun onBridgeChanged() {
        main.post { pushProgress() }
    }

    /**
     * 把当前会话采样给原车媒体桥（第八十七轮）。
     *
     * 节流 1s：`pushProgress` 是 200ms 一次 tick，而原车 MediaCenter 的 Binder
     * 不需要这么勤（而且 `worker` 是单线程，堆太多任务反而把方控回调堵在后面）。
     * 播放态一变、或换会话（[force]）时绕过节流立即推。
     *
     * @param force 忽略节流，立刻采样（换会话 / 用户刚按下播放暂停）
     */
    private fun syncBridge(force: Boolean = false) {
        if (!bridgeEnabled) return
        OfficialMediaBridge.setNativeSourcePlaying(nativeSourcePlaying())
        val now = SystemClock.uptimeMillis()
        val playing = controller?.playbackState?.state == PlaybackState.STATE_PLAYING
        if (!force && playing == bridgeLastPushPlaying && now - bridgeLastPushAt < BRIDGE_PUSH_MS) return
        bridgeLastPushAt = now
        bridgeLastPushPlaying = playing
        OfficialMediaBridge.update(controller)
    }

    /**
     * 媒体链路诊断快照（第八十七轮）。
     *
     * 为什么需要：OEM 桥这条链（权限 → SDK 类 → 服务绑定 → 注册 → 原车接受）
     * 在真车上任何一环断了都只是「仪表不亮」，光看日志很难定位。这里把
     * **`String -> 基础类型` 的扁平 map** 暴露出来，设置页 / emu-verify 报告可以直接展示。
     *
     * 键分两组：
     * - `session*`：cardesk 自己看到的会话状态；
     * - `bridge.*`：原车桥的状态（键名与 [MediaBridgePolicy.snapshotKeywords] 一致，
     *   加前缀是为了不与会话字段撞名；`bridgeEnabled=false` 时这一组只有 `registered=false`）。
     */
    fun snapshot(): Map<String, Any?> {
        val c = controller
        val state = c?.playbackState?.state ?: PlaybackState.STATE_NONE
        val out = LinkedHashMap<String, Any?>()
        out["sessionPkg"] = c?.packageName.orEmpty()
        out["sessionState"] = state
        out["sessionPlaying"] = state == PlaybackState.STATE_PLAYING
        out["sessionTitle"] = current?.title.orEmpty()
        // 第126轮：把「锁到哪个包」和「候选清单」也带出来 ——
        // 真车排查「为什么没接管到 QQ 音乐」时，光看当前会话不够，
        // 要能看到**系统里到底有哪些会话**、我们**锁了谁**。
        out["lockedPkg"] = lockedPkg.orEmpty()
        out["candidateCount"] = buildCandidates().size
        out["candidatePkgs"] = buildCandidates().joinToString(",") { "${it.pkg}(meta=${it.hasMetadata})" }
        out["bridgeEnabled"] = bridgeEnabled
        for ((key, value) in OfficialMediaBridge.snapshot()) {
            out["bridge.$key"] = value
        }
        return out
    }

    // ---------------------------------------------------------------- transport

    private fun applyOptimisticTransport(playing: Boolean) {
        userTransportIntentPlaying = playing
        userTransportIntentUntil = System.currentTimeMillis() + USER_TRANSPORT_INTENT_MS
        // 第八十七轮：连点仲裁的锚点只在下发时更新（见 TransportIntent.nextToggleTarget）。
        userTransportIntentAt = System.currentTimeMillis()
        // 暂停意图记在**会话记录**上（`Record.userPauseRequested`）
        // 有了它，播放状态变成 STOPPED 时也不会把暂停态元数据丢掉。
        if (!playing) currentRecord()?.userPauseRequested = true
        // —— 乐观操作后重置停滞检测的窗口
        //
        // 第三百三十四轮：原来这里把锚点写成 `0L`（= 1970 年），
        // 于是**下一拍**只要位置没前进 200ms，停滞判据立刻报「卡了几小时」→
        // 界面被改判成暂停。现在统一走「重新锚点」：位置记成未知（-1），
        // 下一拍由 [isStalled] 自己重新开窗口。
        lastObservedMediaPos = -1L
        lastObservedMediaPosAt = SystemClock.uptimeMillis()
        stallReported = false
        applyPlayingUi(playing)
        // 第八十七轮：方控按下的瞬间就把新状态报给仪表，不要等下一次采样
        syncBridge(force = true)
    }

    /** 当前绑定会话的记录。 */
    private fun currentRecord(): Record? {
        val c = controller ?: return null
        return records[c.tokenKey()]
    }

    /**
     * 记下「用户主动按了暂停」。
     *
     * 必须在**下发暂停之前**调用：暂停态元数据要在这刻先存下来，
     * 否则会话把元数据撤掉之后就再也找不回来了（真机现象：暂停后歌名消失）。
     *
     * ## 第六十七轮：不按包拦了
     *
     * 原来这里有一道包白名单（只有车机多媒体才记），
     * 于是拿 QQ音乐车机版 / 网易云 / 酷狗 / 酷我 / 汽水 播歌时，
     * **暂停一下就掉元数据** → 歌名、歌词一起没。
     *
     * 现在任何包都记 —— 「用户自己按了暂停」本身就是最强的信号。
     */
    fun prepareUserPause() {
        val rec = currentRecord() ?: return
        rec.userPauseRequested = true
        if (hasMetadata(rec.metadata)) {
            rec.pausedMetadata = rec.metadata
            // —— 会话之外的备份：会话被销毁也留着（见字段注释）
            pausedSnapshot = rec.metadata
            pausedSnapshotPkg = rec.pkg
            pausedSnapshotAt = SystemClock.elapsedRealtime()
        }
        Logx.i(
            LogTags.MEDIA,
            "记录用户暂停意图（保留暂停态元数据）",
            "pkg" to rec.pkg,
            "hasMeta" to hasMetadata(rec.metadata),
        )
    }

    private fun applyPlayingUi(playing: Boolean) {
        val cur = current ?: return
        // 第九十七轮：状态没变就别再推 —— 没有会话时每次 reconcile（2.5s）
        // 都会走「保留暂停态」分支，重复推 false 会让界面反复重绘播放键。
        if (cur.playing == playing) return
        current = cur.copy(playing = playing)
        // 乐观 UI 一旦展示出去，迟滞器的内部态必须对齐，否则下一拍采样会把它翻回去。
        playingHold.force(playing)
        listeners.forEach { it.onPlaybackChanged(playing, cur.positionMs) }
    }

    private fun hasUserTransportIntent(): Boolean {
        if (userTransportIntentPlaying == null) return false
        if (System.currentTimeMillis() <= userTransportIntentUntil) return true
        clearUserTransportIntent()
        return false
    }

    private fun clearUserTransportIntent() {
        userTransportIntentPlaying = null
        userTransportIntentUntil = 0L
    }

    /**
     *
     * 意图与实际状态一致 → 采纳实际状态；不一致 → 保留乐观 UI，只同步位置。
     */
    private fun resolvePlaying(observedPlaying: Boolean, observedPaused: Boolean): Boolean {
        if (!hasUserTransportIntent()) return observedPlaying
        val intentPlaying = userTransportIntentPlaying == true
        if ((intentPlaying && observedPlaying) || (!intentPlaying && observedPaused)) {
            clearUserTransportIntent()
            return observedPlaying
        }
        return intentPlaying
    }

    /** 当前可直接控制的会话包名；`null` = 没有会话，或缓存的 controller 已被系统回收。 */
    fun controllablePackage(): String? = controllableController()?.packageName

    /**
     * 当前可下发命令的会话控制器。
     *
     * 第 333 轮：不能直接读 `controller` —— 播放器被 force-stop 后，系统已经
     * 销毁会话，但 tracker 在 2.5s 重扫之前还握着旧 controller。把它当成
     * 「有会话」会让 85 下发给死会话，系统再回退到「最后一个媒体键接收者」，
     * 反而把播放器**拉起**（BUG-20261203-02，AVD 已复现）。
     *
     * 这里在下发前做一次活性校验：播放态有效（非 NONE / STOPPED）且 token
     * 仍在系统 active 列表里才算可用；失效就清记录、解绑，按无会话处理。
     *
     * @return 可用的 controller；缓存已失效时为 null（调用方必须按无会话吞键）
     */
    fun controllableController(): MediaController? {
        val c = controller ?: return null
        val state = runCatching { c.playbackState }.getOrNull()?.state
        // 播放态已经说明没有目标时不做枚举（省一次 binder，也避免无谓惊动系统服务）。
        val listed = if (MediaTargetLiveness.hasPlayableState(state)) isSessionListed(c) else false
        if (MediaTargetLiveness.isUsable(state, listed)) return c

        Logx.w(
            LogTags.MEDIA, "缓存的会话已失效，清除且不再下发",
            "pkg" to c.packageName,
            "state" to (state ?: -1),
            "listed" to listed,
        )
        dropDeadController(c)
        // 这一条按无会话处理：宁可吞掉，也绝不把键发给死会话把 App 拉起来。
        return null
    }

    /** 当前 controller 的 token 是否仍在系统的 active 会话列表里。 */
    private fun isSessionListed(c: MediaController): Boolean {
        val msm = manager ?: return true
        val component = componentName() ?: return true
        return runCatching {
            msm.getActiveSessions(component).orEmpty().any { it.tokenKey() == c.tokenKey() }
        }.getOrElse {
            // 枚举失败（权限被收回 / 系统服务异常）不能把正常会话判死。
            Logx.w(LogTags.MEDIA, "会话活性校验失败，按存活处理", it, "pkg" to c.packageName)
            true
        }
    }

    /** 把已经死掉的缓存 controller 从 records / 选中态里摘掉，并立刻触发一次重扫。 */
    private fun dropDeadController(c: MediaController) {
        val rec = records.remove(c.tokenKey())
        if (rec != null) {
            runCatching { rec.controller.unregisterCallback(rec.callback) }
        }
        if (controller === c) releaseController()
        selectAndNotify("stale-controller")
        requestRescan(debounceMs = 0)
    }

    /**
     * 把一条**原始媒体键**定向转给当前会话（第 332 轮，媒体键接管运行时用）。
     *
     * ## 为什么需要
     *
     * 桌面在前台时 `MediaKeyRuntime` 持有顶层 `MediaSession`，系统会把**所有**
     * 媒体键（85/126/127 以及 87 下一首 / 88 上一首 / 86 停止）先送到我们这里。
     * 前三者归 `MusicController` 管；其余必须原样还给真实会话，否则「方控切歌」
     * 会在桌面可见时整体失灵。
     *
     * 这里**不能**用 `AudioManager.dispatchMediaKeyEvent` 做回退 —— 那是全局派发，
     * 会再次路由到我们自己的顶层会话，形成死循环。
     *
     * @return 会话是否接收了这条键（没有会话 / 会话不带 `FLAG_HANDLES_MEDIA_BUTTONS` 时为 false）
     */
    fun forwardMediaButton(event: KeyEvent): Boolean {
        // 同样要过活性校验：缓存的死 controller 会把键转给已销毁的会话，
        // 系统回退派发时反而把播放器拉起来。
        val c = controllableController() ?: return false
        val delivered = runCatching { c.dispatchMediaButtonEvent(event) }
            .onFailure {
                Logx.w(
                    LogTags.MEDIA, "定向媒体键转发失败", it,
                    "pkg" to c.packageName, "key" to event.keyCode, "action" to event.action,
                )
            }
            .getOrDefault(false)
        if (delivered) return true
        // 会话没声明「处理媒体键」时，`dispatchMediaButtonEvent` 会直接返回 false。
        // 此时退化为 transport（切歌/停止）——否则我们持有顶层会话期间方控切歌会失灵。
        // 只在**按下**做一次：抬起也做就会切两首。
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val sent = runCatching {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> c.transportControls.skipToNext()
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> c.transportControls.skipToPrevious()
                KeyEvent.KEYCODE_MEDIA_STOP -> c.transportControls.stop()
                else -> return false
            }
            true
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "transport 兜底失败", it, "pkg" to c.packageName, "key" to event.keyCode)
            false
        }
        if (sent) {
            Logx.i(
                LogTags.MEDIA, "媒体键未收，改用 transport",
                "pkg" to c.packageName, "key" to event.keyCode,
            )
        }
        return sent
    }

    fun playPause(source: String = "界面") {
        val c = controller
        // 同一个按键会从「Activity / 有序广播 / 原车桥」几条路到达，
        // 日志里必须能看出是谁发起的，否则真车排障只能靠猜。
        Logx.i(
            LogTags.MEDIA, "播放/暂停：收到",
            "source" to source, "pkg" to (c?.packageName ?: ""), "hasSession" to (c != null),
        )
        if (c == null) {
            playWithoutSession()
            return
        }
        val state = c.playbackState?.state ?: PlaybackState.STATE_NONE
        //
        // `isPlaying || state == PLAYING(3) || state == BUFFERING(6)` 都算「在放」→ 按下就是暂停。
        // 之前只看 PLAYING，缓冲中(6)会被误判成「暂停中」→ 按下反而是继续播放。
        val observedPlaying = TransportIntent.isObservedPlaying(state)
        // 第八十八轮：切换基准是**界面显示态**，不是会话实测态。
        // 真车回归：暂停下发的是 stop()，界面立刻变暂停，但会话 PlaybackState 可能长时间
        // 仍报 PLAYING；以实测为基准会把「按播放」算成「再暂停一次」，于是永远恢复不了。
        val displayed = current?.playing ?: observedPlaying
        val toggle = TransportIntent.toggleFromDisplayed(
            displayedPlaying = displayed,
            observedPlaying = observedPlaying,
            userIntentAtMs = userTransportIntentAt,
            nowMs = System.currentTimeMillis(),
        )
        if (toggle.coalesced) {
            Logx.i(
                LogTags.MEDIA, "播放/暂停指令（连点仲裁）：不下发",
                "pkg" to c.packageName, "state" to state,
                "displayed" to displayed, "observed" to observedPlaying,
            )
            return
        }
        Logx.i(
            LogTags.MEDIA, "播放/暂停指令（切换）",
            "pkg" to c.packageName, "state" to state,
            "displayed" to displayed, "observed" to observedPlaying,
            "desired" to toggle.desiredPlaying, "force" to toggle.force,
        )
        setPlaying(toggle.desiredPlaying, toggle.force)
    }

    /**
     * 媒体键（85）的切换：**不参与连点仲裁**。
     *
     * [playPause] 里有 800ms 的「连点当成手抖」仲裁（见 [TransportIntent.toggleFromDisplayed]），
     * 那是给界面按钮防抖的；媒体键的连按是用户明确的两下，201ms 内也必须切换两次
     * （第 333 轮验收：旧 600ms 去重 + 800ms 仲裁把第二下吞了）。
     *
     * 这里只做「以界面显示态取反」，并且**绝不**在 controller 为空时走
     * [playWithoutSession] —— 媒体键没有拉起播放器的语义。
     */
    fun playPauseFromMediaKey(source: String) {
        val c = controller
        if (c == null) {
            // 调用方已经校验过 controllablePackage()，走到这里只可能是并发失效；
            // 按无会话处理：什么都不做，绝不拉起播放器。
            Logx.i(
                LogTags.MEDIA, "播放/暂停（媒体键）：没有活动会话，忽略",
                "source" to source,
            )
            return
        }
        val state = c.playbackState?.state ?: PlaybackState.STATE_NONE
        val observedPlaying = TransportIntent.isObservedPlaying(state)
        val displayed = current?.playing ?: observedPlaying
        val desired = !displayed
        // 实测已经等于目标态、界面却说不是 ⇒ 会话状态滞后，必须强推。
        val force = observedPlaying == desired
        Logx.i(
            LogTags.MEDIA, "播放/暂停指令（媒体键，不参与连点仲裁）",
            "pkg" to c.packageName, "source" to source, "state" to state,
            "displayed" to displayed, "observed" to observedPlaying,
            "desired" to desired, "force" to force,
        )
        setPlaying(desired, force)
    }

    /**
     * 媒体键（126 / 127）的绝对播放/暂停：只对**已绑定会话**下发。
     *
     * 与 [setPlaying] 的区别只有一条：controller 为空时直接返回 false，
     * 不走 [playWithoutSession] 的「叫醒 / 拉起播放器」分支。
     */
    fun setPlayingFromMediaKey(desired: Boolean): Boolean {
        if (controller == null) {
            Logx.i(
                LogTags.MEDIA, "播放/暂停（媒体键）：没有活动会话，忽略",
                "desired" to desired,
            )
            return false
        }
        return setPlaying(desired)
    }

    /**
     * 幂等设置播放态（第八十七轮，对齐 UNI `MediaAdapter.setPlaying(boolean)`）。
     *
     * ## 为什么（第八十七轮）
     *
     * 以前 [playPause] 是「按当前快照无条件翻转」。这在三个场景翻车：
     * 1. Dock 连点两次：第一次暂停，会话状态还没上报，第二次又读到「在放」→ 再暂停一次，
     *    部分播放器把第二次当「切换」→ 歌反而播起来；
     * 2. 全局 Dock 与仪表盘各调一次 = 发了两次指令；
     * 3. 界面/会话都说「在放」，此时「设成在放」根本不需要下发。
     *
     * 改成「表达期望状态」后，[TransportIntent.decide] 只在「期望 ≠ 实测」且播放器
     * 声明了对应 action 位时下发**一次**，其余静默返回 —— 这就是幂等。
     *
     * 网易云单独一条通道：它不 `setActions()`，走 [dispatchNeteaseButton]（DOWN+UP），
     * 见 [MediaButtonTransport] 的说明。
     *
     * @param desired true = 播放，false = 暂停
     * @param force 仅用于「界面态与会话实测态冲突」：
     *   此时只信实测值会把这次翻转吞掉（见下方 [TransportIntent.REASON_ALREADY_SATISFIED] 说明），
     *   故允许越过「已满足」判定。第八十八轮起**不再**用 action 位当闸门（见 [TransportIntent.shouldDispatch]）。
     * @return 是否真的下发了控制命令；false = 已满足 / 没有会话且无需动作
     */
    fun setPlaying(desired: Boolean, force: Boolean = false): Boolean {
        val c = controller
        if (c == null) {
            if (!desired) {
                // 没有会话时「暂停」没有任何对象可以暂停，静默即可（不要误发全局键，
                // 全局 MEDIA_PAUSE 会打到「当前正在出声的 App」身上，可能不是用户想暂停的那个）。
                Logx.i(LogTags.MEDIA, "暂停指令（幂等）：没有活动会话，忽略")
                return false
            }
            // 没有会话时「播放」仍然有意义：从暂停态恢复 / 叫醒上次的音乐包（第六十八轮路径）。
            playWithoutSession()
            return true
        }
        val pkg = c.packageName
        val playbackState = c.playbackState
        val state = playbackState?.state ?: PlaybackState.STATE_NONE
        val rawActions = playbackState?.actions ?: 0L
        val flags = controllerFlags(c)
        // 两条通道分开算：按键通道（dispatchMediaButtonEvent）看 MEDIA_BUTTONS，
        // transport 通道（transportControls.*）看 TRANSPORT_CONTROLS。
        // 网易云 / 车机自带音源常把 actions 留成 0，只有这两位上能看出它们收不收指令。
        val buttons = MediaButtonTransport.canMediaButtons(flags)
        val transport = MediaButtonTransport.canTransport(flags)
        // actions 为 0 时按 flags 补「有效 action 位」，否则幂等决策会一直判 no-action
        val actions = MediaButtonTransport.effectiveActions(pkg, rawActions, flags)
        val decision = TransportIntent.decide(state, desired, actions)
        // 第八十八轮 · 意图窗口内的「方向翻转」不能被实测值吞掉：
        // 按下暂停后会话上报有延迟（实测仍是 PLAYING），此刻用户再按播放，若只信实测
        // 就会判 already-satisfied 不下发；可那条 pause 其实已经在路上 → 最终停在暂停，
        // 与用户最后一次操作相反（pause/pause/play 三次连点最容易复现）。
        //
        // 第八十八轮同时移除了「no-action 一律不下发」这条闸门：车机音乐
        // （com.tencent.wecarflow）的 PlaybackState 经常不声明 ACTION_PLAY、甚至 actions==0，
        // 老闸门会把用户明确按下的播放整条吞掉（真车日志里只剩一条「不下发」）。
        // 现在缺 action 位只记一条 W 日志，命令照发 —— 发的是定向通道，最多被对方忽略。
        val send = TransportIntent.shouldDispatch(decision, force)
        if (!send) {
            Logx.i(
                LogTags.MEDIA, "播放/暂停指令（幂等）：不下发",
                "pkg" to pkg, "desired" to desired, "state" to state, "force" to force,
                "actions" to rawActions, "buttons" to buttons, "transport" to transport,
                "reason" to decision.reason,
            )
            return false
        }
        if (decision.reason == TransportIntent.REASON_NO_ACTION) {
            Logx.w(
                LogTags.MEDIA, "播放/暂停指令：播放器未声明动作位，仍按用户意图下发",
                "pkg" to pkg, "desired" to desired, "state" to state,
                "actions" to rawActions, "buttons" to buttons, "transport" to transport,
            )
        }
        Logx.i(
            LogTags.MEDIA, "播放/暂停指令（幂等）",
            "pkg" to pkg, "desired" to desired, "state" to state,
            "from" to !desired, "reason" to decision.reason, "force" to force,
            "actions" to rawActions, "buttons" to buttons, "transport" to transport,
            "netease" to MediaButtonTransport.isNetease(pkg),
        )
        if (!desired) {
            // 暂停前先把「暂停态元数据」存好（第六十七轮：会话被销毁后还能恢复歌名）
            prepareUserPause()
            applyOptimisticTransport(false)
            if (isDmtPkg(pkg)) {
                // 车机多媒体暂停：记下「用户自己按过」
                // 下次点播放会走 DMT 专用恢复路径，而不是普通 play()。
                customPlayFlag = true
                dmtResumeRequested = false
            }
            if (MediaButtonTransport.shouldDispatchMediaButton(pkg, buttons)) {
                dispatchNeteaseButton(c, MediaButtonTransport.ACTION_PAUSE, false)
            } else {
                pauseTransport(c)
            }
            return true
        }
        applyOptimisticTransport(true)
        if (isDmtPkg(pkg)) dmtResumeRequested = true
        // 第127轮：网易云的「开始播放」要走 `transportControls.play()`，不能走定向按键 ——
        // 它的按键接收方在**没有音频焦点**时会直接丢弃事件，
        // 而「从没在放到开始播」恰恰就是没有焦点的时候（按了没反应）。
        // 详见 [MediaButtonTransport.shouldUseTransportControl]。
        val playViaTransport = MediaButtonTransport.shouldUseTransportControl(
            pkg, MediaButtonTransport.ACTION_PLAY,
        ) || !MediaButtonTransport.shouldDispatchMediaButton(pkg, buttons)
        if (playViaTransport) {
            playTransport(c)
        } else {
            dispatchNeteaseButton(c, MediaButtonTransport.ACTION_PLAY, true)
        }
        return true
    }

    /**
     * 读会话的 `MediaSession.flags`（第八十七轮）。
     *
     * 为什么需要它：很多播放器（网易云、原厂多媒体、DMT）**实现了 transport 回调却
     * 没给 `PlaybackState` 调 `setActions()`**，`actions` 恒为 0。这种会话能不能收指令，
     * 只能看 flags：
     * - `FLAG_HANDLES_MEDIA_BUTTONS` → 能收 `dispatchMediaButtonEvent`（定向按键通道）；
     * - `FLAG_HANDLES_TRANSPORT_CONTROLS` → 能收 `transportControls.*` 调用。
     *
     * 拿不到（会话已销毁 / 系统抛 SecurityException）时按 0 处理：不补位、走老路径兜底。
     */
    private fun controllerFlags(c: MediaController): Long =
        runCatching { c.flags }.getOrDefault(0L)

    /**
     * 网易云定向按键（第八十七轮，对齐 UNI `NeteaseMediaAdapter.command`）。
     *
     * ## 为什么（第八十七轮）
     *
     * 网易云实现了 transport 回调，但 `getActions()` 返回 0；旧路径「看 action 位再决定发不发」
     * 对它永远不发，而全局 `MEDIA_BUTTON` 广播又会被别的播放器接走 → 「按了没反应 / 按了乱跳」。
     * 所以给它单独一条：`dispatchMediaButtonEvent(DOWN)` + `(UP)`。
     *
     * ## 两个真机教训（UNI 注释）
     *
     * - **DOWN + UP 都要发**，网易云的接收方只消费 `ACTION_UP`；
     * - 返回值只代表「有没有派发成功」，**不是播放态已确认**；
     *   失败也**不要**补发全局广播重试（会打到别的 App 身上）。
     *
     * 本类所有 transport 都在主线程（main Handler）上调用，这里不再切线程。
     */
    private fun dispatchNeteaseButton(c: MediaController, action: String, playing: Boolean): Boolean {
        val key = MediaButtonTransport.keyFor(action, playing)
        if (key == MediaButtonTransport.KEYCODE_UNKNOWN) return false
        return runCatching {
            val now = SystemClock.uptimeMillis()
            // 坑：dispatchMediaButtonEvent 在 **MediaController** 上（不是 TransportControls 上），
            // UNI 也是 `controller.dispatchMediaButtonEvent(...)`。
            val down = c.dispatchMediaButtonEvent(
                KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0),
            )
            val up = c.dispatchMediaButtonEvent(
                KeyEvent(now, now + 1, KeyEvent.ACTION_UP, key, 0),
            )
            Logx.i(
                LogTags.MEDIA, "网易云定向按键",
                "pkg" to c.packageName, "action" to action, "key" to keyName(key),
                "down" to down, "up" to up,
            )
            up || down
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "网易云定向按键失败", it, "pkg" to c.packageName, "action" to action)
            false
        }
    }


    /**
     * 没有绑定会话时的播放。
     *
     * 分支
     * - 不是「用户自己按过播放」且记住的包也不是爱趣听类（打开默认音乐 App）；
     * - 否则 → 乐观 UI + `dmtResumeRequested = true` +
     *   两次兜底重试。
     *
     * 之前我们只发了一个**全局** `KEYCODE_MEDIA_PLAY_PAUSE`：
     * 车机音乐应用（爱趣听）收不到按键 → 会话被 stop 掉之后就再也播不回来
     * （真机现象：暂停后点播放没反应）。
     *
     * ## 第六十八轮：所有分支都补上「定向播放事件」
     *
     * 两条路都先给**上一次使用的播放器**发一个定向 `MEDIA_BUTTON(PLAY)`：
     * - 暂停态恢复 → 由 [tryResumeDmtPlayback] 在「没有绑定会话」时发；
     * - 普通无会话 → 在打开 App 之前先发（[sendTargetedPlayEvent]）。
     *
     * 全局键只有「当前正在出声的 App」会接，App 把会话销毁之后全局键就是空放；
     * 定向广播才是「明确叫醒那一个 App」。
     */
    private fun playWithoutSession() {
        val pkg = rememberedMusicPkg()
        // —— 暂停态恢复（第六十七轮）
        //
        // 会话没了（车机 App 暂停时把会话一起销毁）但**歌还在**：
        // 先试着恢复，而不是直接「打开音乐 App」。
        // 「打开 App」的现象是「按了播放没反应」——只是把 App 拉到前台，歌不接着放。
        val resumePkg = pausedSnapshotPkg.ifEmpty { pkg }
        if (pausedSnapshot != null) {
            Logx.i(
                LogTags.MEDIA,
                "播放指令（无会话）：从暂停态恢复",
                "pkg" to resumePkg,
                "title" to metaSnapshot(pausedSnapshot).title,
            )
            applyOptimisticTransport(true)
            dmtResumeRequested = true
            // —— 重新扫一遍会话，把目标包重新绑上
            rescanNow()
            tryResumeDmtPlayback(resumePkg)
            main.postDelayed({ tryResumeDmtPlayback(resumePkg) }, DMT_RESUME_RETRY_MS)
            main.postDelayed({ tryResumeDmtPlayback(resumePkg) }, DMT_RESUME_RETRY_MS * 2)
            // —— 兜底：上面这些都没能把会话拉回来 → 把音乐 App 拉起来（总比毫无反应强）
            main.postDelayed({ fallbackLaunchMusicApp(resumePkg) }, RESUME_LAUNCH_FALLBACK_MS)
            return
        }
        // —— 第131轮：目标优先用「桌面选定的媒体源」 ——
        //
        // 用户诉求：「没打开任何播放器时按播放，让方控控制桌面默认选定的播放器，
        // 而不是打开爱趣听」。
        //
        // 以前这里的目标是「记住的上次播放器」—— 那是**历史**。
        // 真车诊断包实测就是这种错位：用户选了 QQ 音乐，
        // 上次播的却是车机自带音源 → 按播放打开的是车机自带音源。
        //
        // 现在目标按 [PlayTarget.resolve] 的优先级来（卡片来源行 → 设置页默认源 →
        // 记住的播放器 → 默认音乐应用列表），而且**车机自带音源不由我们接管**。
        val selected = selectedSourcePkg()
        val target = PlayTarget.resolve(
            currentSourcePkg = selected.first,
            defaultSourcePkg = selected.second,
            rememberedPkg = pkg,
            defaultPackages = MediaSources.DEFAULT_MUSIC_PACKAGES,
            isInstalled = ::isPackageInstalled,
        )
        if (PlayTarget.noSessionAction(target) == PlayTarget.NoSessionAction.SELECTED_SOURCE) {
            Logx.i(
                LogTags.MEDIA, "播放指令（无会话）：走桌面选定的媒体源",
                "pkg" to target, "remembered" to pkg,
            )
            // —— QQ 音乐车机版走它自己的三方协议 ——
            //
            // `qqmusiccar://?action=20&m0=N` 才会**真的开始播**
            // （广播通道的 action=0/2/3 只会把界面打开，不会播），
            // 而且 QQ 音乐没在运行时它会自己把 App 拉起来 ——
            // 这正是「按播放」该有的样子。
            val viaQq = PlayTarget.isQqTarget(target) &&
                broadcastControl?.invoke(MediaButtonTransport.ACTION_PLAY) == true
            if (!viaQq) {
                // 其它播放器：先给目标发一路**定向**播放事件（有些 App 收到就会接着放），
                // 再把它拉起来 —— 没运行时只有拉起来才谈得上「控制」。
                sendTargetedPlayEvent(target, "无会话：桌面选定的媒体源")
                launchMusicApp(target)
            }
            applyOptimisticTransport(true)
            rescanNow()
            return
        }
        if (!customPlayFlag && !isAiqutingPkg(pkg)) {
            Logx.i(LogTags.MEDIA, "播放指令（无会话）：打开默认音乐应用", "pkg" to pkg)
            // —— 第六十八轮：先给「上一次使用的播放器」发一个**定向**播放事件。
            // 有些 App 收到 MEDIA_BUTTON(PLAY) 就会接着放，比把它拉到前台更贴近「按播放」的意思。
            sendTargetedPlayEvent(pkg, "无会话：上次播放器")
            openDefaultMusicApp()
            return
        }
        Logx.i(
            LogTags.MEDIA, "播放指令（无会话，走 DMT 恢复路径）",
            "pkg" to pkg, "customPlay" to customPlayFlag,
        )
        applyOptimisticTransport(true)
        dmtResumeRequested = true
        // —— 重新扫一遍会话，把目标包重新绑上
        rescanNow()
        tryResumeDmtPlayback(pkg)
        main.postDelayed({ tryResumeDmtPlayback(pkg) }, DMT_RESUME_RETRY_MS)
        main.postDelayed({ tryResumeDmtPlayback(pkg) }, DMT_RESUME_RETRY_MS * 2)
    }

    /**
     * DMT 恢复播放。
     *
     * 语义：`dmtResumeRequested` 为真时
     * `dispatchMediaKey(126)` → 若目标是爱趣听类，再补一路**定向** MEDIA_BUTTON(126)。
     *
     * 目标包优先用当前绑定的会话，否则用「上次记住的音乐包」。
     *
     * ## 第六十八轮：没找到活动会话 → 定向发给「上一次使用的播放器」
     *
     * 原来「定向 MEDIA_BUTTON」只发给爱趣听类（`isAiqutingPkg`），
     * 于是 QQ音乐车机版这类 App 在「暂停 → 会话被销毁 → 按播放」时收不到任何事件 → **按播放没反应**。
     *
     * 现在：**没有绑定会话**时一律给目标包（= 上一次使用的播放器）补一路定向播放事件；
     * **有绑定会话**时保持原语义（只对爱趣听类补），避免给正在正常播放的 App 塞多余广播。
     */
    private fun tryResumeDmtPlayback(fallbackPkg: String) {
        if (!dmtResumeRequested) return
        val bound = controller?.packageName?.takeIf { it.isNotEmpty() }
        val target = MediaResume.targetPackage(bound, fallbackPkg, rememberedMusicPkg())
        controller?.let { c ->
            runCatching { c.transportControls.play() }
                .onFailure { Logx.w(LogTags.MEDIA, "DMT 恢复播放失败", it, "pkg" to target) }
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY, "DMT 恢复播放")
        if (MediaResume.shouldSendTargetedPlay(bound, target, isAiqutingPkg(target))) {
            sendTargetedPlayEvent(target, if (bound == null) "无会话：上次播放器" else "爱趣听类")
        }
        Logx.i(
            LogTags.MEDIA, "DMT 恢复播放已下发",
            "pkg" to target, "bound" to (bound != null),
        )
    }

    /**
     * 给目标包发一路**定向**播放事件（`MEDIA_BUTTON` + `setPackage`）。
     *
     * 广播只送到目标 App 的 `MediaButtonReceiver`，别的 App 收不到 ——
     * 这就是「没找到活动会话时，明确叫醒上一次使用的播放器」那条路。
     *
     * 目标包为空就**不发**（空包名广播没有意义，还白耗一次广播）。
     *
     * @param reason 为什么发（落进日志，排障时一眼看出走的是哪条路）
     */
    private fun sendTargetedPlayEvent(pkg: String, reason: String) {
        if (pkg.isEmpty()) return
        Logx.i(LogTags.MEDIA, "定向播放事件", "pkg" to pkg, "reason" to reason)
        sendOrderedMediaButton(pkg, KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    /**
     * 桌面**选定的媒体源** → 包名（第131轮）。
     *
     * 两个来源：
     * - 卡片上当前选定的来源（`design_music_source_v1` / [Prefs.musicSource]）
     *   —— 用户在音乐卡的来源行里选的那个，桌面上一眼能看见；
     * - 设置页的「默认媒体源」（`default_music_source_v1` / [Prefs.defaultMusicSource]）
     *   —— 桌面启动时锁定的那个（第 1 条是「通用音乐」时用它）。
     *
     * 「通用音乐 / 蓝牙 / USB」这些**没有对应 App** → 返回空
     * （交给 [PlayTarget.resolve] 的后面几级兜底）。
     *
     * @return `(卡片来源的包, 设置页默认源的包)`，没有的用空串
     */
    private fun selectedSourcePkg(): Pair<String, String> {
        val ctx = appContext ?: return "" to ""
        val prefs = runCatching { Prefs(ctx) }.getOrNull() ?: return "" to ""
        val currentId = runCatching { prefs.musicSource }.getOrDefault("")
        val defaultId = runCatching { prefs.defaultMusicSource }.getOrDefault("")
        val current = resolveSourcePkg(currentId)
        val default = resolveSourcePkg(defaultId)
        return current to default
    }

    /** 来源 id → 包名（没装 / 通用音乐 / 蓝牙 / USB → 空串）。 */
    private fun resolveSourcePkg(sourceId: String): String {
        if (sourceId.isEmpty()) return ""
        return MediaSources.resolveDefaultPackage(sourceId, ::isPackageInstalled).orEmpty()
    }

    /** 这个包装了没（且有启动入口）。 */
    private fun isPackageInstalled(pkg: String): Boolean {
        val ctx = appContext ?: return false
        return runCatching {
            ctx.packageManager.getLaunchIntentForPackage(pkg) != null
        }.getOrDefault(false)
    }

    /**
     * 把某个音乐 App 拉起来（第131轮）。
     *
     * @param pkg 目标包名
     * @return 是否真的拉起来了
     */
    private fun launchMusicApp(pkg: String): Boolean {
        val ctx = appContext ?: return false
        val target = pkg.trim()
        if (target.isEmpty()) return false
        return runCatching {
            // appContext 是 Application 上下文 —— 从它启动 Activity 必须带 NEW_TASK，
            // 否则系统抛「Calling startActivity() from outside of an Activity context」。
            val intent = ctx.packageManager.getLaunchIntentForPackage(target) ?: return false
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "音乐应用启动失败", it, "pkg" to target)
            false
        }
    }

    /**
     * 打开默认音乐应用。
     *
     * 包候选顺序：`com.tencent.qqmusiccar` → `com.tencent.wecarflow`
     * `cn.kuwo.kwmusiccar` → `cn.kuwo.kwmusiccarclone` → `com.netease.cloudmusic.iot`，
     * 取第一个**装了且有启动入口**的。
     *
     * @param hint 优先使用的包（暂停态恢复时就是刚才那个包）
     */
    private fun openDefaultMusicApp(hint: String = "") {
        val ctx = appContext ?: return
        var pkg = controller?.packageName?.takeIf { it.isNotEmpty() }
            ?: hint.takeIf { it.isNotEmpty() }
            ?: rememberedMusicPkg()
        if (pkg.isEmpty()) {
            pkg = MediaSources.DEFAULT_MUSIC_PACKAGES.firstOrNull { candidate ->
                runCatching { ctx.packageManager.getLaunchIntentForPackage(candidate) != null }
                    .getOrDefault(false)
            } ?: ""
        }
        if (pkg.isEmpty()) {
            Logx.w(LogTags.MEDIA, "没有可用的默认音乐应用")
            return
        }
        // 第131轮：实际拉起走 [launchMusicApp]（和方控那条路同一套动作）
        val ok = launchMusicApp(pkg)
        Logx.i(LogTags.MEDIA, "已打开默认音乐应用", "pkg" to pkg, "ok" to ok)
    }

    /**
     * 暂停态恢复的兜底：恢复没成功就把音乐 App 拉到前台。
     *
     * 判据：
     * - 会话已经回来了 → 不用管；
     * - 不是暂停态恢复 → 不用管。
     */
    private fun fallbackLaunchMusicApp(pkg: String) {
        if (controller != null) return
        if (pausedSnapshot == null) return
        Logx.i(LogTags.MEDIA, "暂停态恢复没成功，拉起音乐应用", "pkg" to pkg)
        openDefaultMusicApp(pkg)
    }

    /**
     * 播放下发。
     *
     * 播放分支与
     *
     *
     * - 车机多媒体（`com.tencent.wecarflow` 一类）**不认 transportControls**，
     *   只认媒体按键 → 之后还要补 `dispatchMediaKey(126)`，
     *   并且**只对 `isAiqutingPkg` 的包**再补一路定向 `MEDIA_BUTTON` 广播；
     * -还会在 400ms / 1000ms 后各兜底一次（`RunnableC0766q4(this, 3/4)`）
     *   防止第一次按键没被车机应用接住。
     */
    private fun playTransport(c: MediaController) {
        val pkg = c.packageName
        runCatching { c.transportControls.play() }
            .onFailure { Logx.w(LogTags.MEDIA, "播放下发失败", it, "pkg" to pkg) }
        if (!isDmtPkg(pkg)) return
        // 只有先走唯一一条正常通道，状态没起来才升级（见 KDoc）
        Logx.i(LogTags.MEDIA, "车机多媒体播放：transport 已下发，等待状态确认", "pkg" to pkg)
        main.postDelayed({ escalateDmtResume(c, 1) }, DMT_RESUME_RETRY_MS)
        main.postDelayed({ escalateDmtResume(c, 2) }, DMT_RESUME_RETRY_MS * 2)
    }

    /**
     * 播放兜底（第八十八轮：阶梯升级，取代旧的 `retryDmtResume` 全量重发）。
     *
     * ## 为什么改（真车会话消失）
     *
     * 第八十七轮对车机多媒体是一次性齐发「transport.play() + 全局 MEDIA_PLAY 键 +
     * 定向 MEDIA_BUTTON 广播 + 400ms/1000ms 两轮全量重试」。真车日志
     * （`cardesk-logs-20261024-150545`）里 `com.tencent.wecarflow` 报 playing=true 之后
     * 1 秒内会话整体消失（候选只剩 bluetooth），与代码注释记录过的「多发一路定向广播
     * 把会话搞没」事故同型。UNI 的 `MediaAdapter.command` 只有 `transportControls`
     * 一条通道（只有网易云才走 `dispatchMediaButtonEvent`），这也是本轮要向它对齐的地方。
     *
     * 于是改成：+400ms 仍未 PLAYING → 补一路全局幂等 PLAY 键；
     * +1000ms 仍未 PLAYING → 再补一路，`isAiqutingPkg`（wecarflow 一类）才追加定向广播。
     *
     * @param step 1 = 第一级兜底，2 = 第二级兜底
     */
    private fun escalateDmtResume(c: MediaController, step: Int) {
        if (controller?.packageName != c.packageName) return
        val state = c.playbackState?.state ?: PlaybackState.STATE_NONE
        if (TransportIntent.isObservedPlaying(state)) {
            Logx.i(LogTags.MEDIA, "车机多媒体播放：状态已恢复，不再升级", "pkg" to c.packageName)
            return
        }
        Logx.i(
            LogTags.MEDIA, "车机多媒体播放兜底（$step/2）",
            "pkg" to c.packageName, "state" to state,
        )
        runCatching { c.transportControls.play() }
            .onFailure { Logx.w(LogTags.MEDIA, "播放兜底下发失败", it, "pkg" to c.packageName) }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY, "车机多媒体兜底($step/2)")
        if (step >= 2 && isAiqutingPkg(c.packageName)) {
            sendOrderedMediaButton(c.packageName, KeyEvent.KEYCODE_MEDIA_PLAY)
        }
    }

    /**
     * 暂停下发。
     *
     *
     * - 普通来源：`transportControls.pause()`，失败再 `dispatchMediaKey(127)`；
     * - **车机多媒体： 优先、 兜底**，
     *   而且**不发**定向 广播。
     *
     * 之前我们改成了「pause() 优先 + 额外补一路定向 MEDIA_PAUSE」，
     * 真机上那一路额外广播把车机音乐应用的会话搞没了
     * （诊断包：暂停 → 播放 → 会话列表里 `com.tencent.wecarflow` 消失 → 界面全清）。
     * 这里改回语义。
     */
    private fun pauseTransport(c: MediaController) {
        val pkg = c.packageName
        if (isDmtPkg(pkg)) {
            Logx.i(LogTags.MEDIA, "车机多媒体暂停：stop 优先、pause 兜底", "pkg" to pkg)
            val stopped = runCatching {
                c.transportControls.stop()
                true
            }.getOrElse {
                Logx.w(LogTags.MEDIA, "车机多媒体 stop 下发失败，改用 pause()", it, "pkg" to pkg)
                runCatching { c.transportControls.pause(); true }.getOrDefault(false)
            }
            if (!stopped) {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "transportControls 失败回退")
            }
            return
        }
        val ok = runCatching {
            c.transportControls.pause()
            true
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "暂停下发失败", it, "pkg" to pkg)
            false
        }
        if (!ok) {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "transportControls 失败回退")
        }
    }

    /**
     * 车机多媒体类 app。
     *
     * = `DMT_MUSIC_CLASS` 精确匹配 **或** [isAiqutingPkg]。
     */
    private fun isDmtPkg(pkg: String?): Boolean {
        val p = pkg?.lowercase() ?: return false
        return p == DMT_MUSIC_CLASS || isAiqutingPkg(pkg)
    }

    /**
     * 「爱趣听」类 app。
     *
     * 只有这些包在恢复播放时才会额外收到一路**定向** `MEDIA_BUTTON` 广播
     *
     */
    private fun isAiqutingPkg(pkg: String?): Boolean {
        val p = pkg?.lowercase() ?: return false
        return p.contains("wecarflow") || p.contains("aiquting") || p.contains("qqmusictv")
    }

    /**
     * 定向 MEDIA_BUTTON 广播。
     *
     * `setPackage(pkg)` 让广播只发给目标 app 的 MediaButtonReceiver。
     */
    private fun sendOrderedMediaButton(pkg: String?, keyCode: Int) {
        if (pkg.isNullOrEmpty()) return
        val ctx = appContext ?: return
        runCatching {
            val up = SystemClock.uptimeMillis()
            val down = Intent("android.intent.action.MEDIA_BUTTON")
                .setPackage(pkg)
                .putExtra(
                    "android.intent.extra.KEY_EVENT",
                    KeyEvent(up, up, KeyEvent.ACTION_DOWN, keyCode, 0),
                )
            ctx.sendOrderedBroadcast(down, null)
            val release = Intent("android.intent.action.MEDIA_BUTTON")
                .setPackage(pkg)
                .putExtra(
                    "android.intent.extra.KEY_EVENT",
                    KeyEvent(up, up + 1, KeyEvent.ACTION_UP, keyCode, 0),
                )
            ctx.sendOrderedBroadcast(release, null)
            Logx.i(LogTags.MEDIA, "定向 MEDIA_BUTTON 已发送", "pkg" to pkg, "key" to keyName(keyCode))
        }.onFailure {
            Logx.w(LogTags.MEDIA, "定向 MEDIA_BUTTON 发送失败", it, "pkg" to pkg, "key" to keyName(keyCode))
        }
    }

    fun next() {
        // —— 切歌前丢弃「暂停态元数据」
        discardPausedMetadata()
        val c = controller
        if (c == null) {
            Logx.i(LogTags.MEDIA, "切歌指令：下一首（无会话，走按键回退）", "pkg" to "")
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            return
        }
        // 标记成「用户主动切歌」，后面元数据变化时就能和「自动切歌」区分开
        userSkipPending = true
        Logx.i(LogTags.MEDIA, "切歌指令：下一首", "pkg" to c.packageName)
        stopDmtIfPaused(c)
        // 第八十七轮：网易云没有 action 位，只能走定向按键（否则 skipToNext 根本不生效）
        if (MediaButtonTransport.shouldDispatchMediaButton(
                c.packageName, MediaButtonTransport.canMediaButtons(controllerFlags(c)),
            )
        ) {
            dispatchNeteaseButton(c, MediaButtonTransport.ACTION_NEXT, false)
            return
        }
        runCatching { c.transportControls.skipToNext() }
            .onFailure { Logx.w(LogTags.MEDIA, "下一首下发失败", it, "pkg" to c.packageName) }
    }

    fun previous() {
        // —— 切歌前丢弃「暂停态元数据」
        discardPausedMetadata()
        val c = controller
        if (c == null) {
            Logx.i(LogTags.MEDIA, "切歌指令：上一首（无会话，走按键回退）", "pkg" to "")
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            return
        }
        userSkipPending = true
        Logx.i(LogTags.MEDIA, "切歌指令：上一首", "pkg" to c.packageName)
        stopDmtIfPaused(c)
        // 第八十七轮：网易云同上，走定向按键
        if (MediaButtonTransport.shouldDispatchMediaButton(
                c.packageName, MediaButtonTransport.canMediaButtons(controllerFlags(c)),
            )
        ) {
            dispatchNeteaseButton(c, MediaButtonTransport.ACTION_PREVIOUS, false)
            return
        }
        runCatching { c.transportControls.skipToPrevious() }
            .onFailure { Logx.w(LogTags.MEDIA, "上一首下发失败", it, "pkg" to c.packageName) }
    }

    /**
     * 车机多媒体在「暂停态」切歌前先 stop 一下。
     *
     *
     * `if (playbackState.state == PAUSED(2) && isDmtBound()) transportControls.stop();`
     * —— 车机多媒体在暂停态下 不生效，得先把会话「停」掉。
     */
    private fun stopDmtIfPaused(c: MediaController) {
        if (!isDmtPkg(c.packageName)) return
        if (c.playbackState?.state != PlaybackState.STATE_PAUSED) return
        Logx.i(LogTags.MEDIA, "车机多媒体暂停态切歌：先 stop 再切", "pkg" to c.packageName)
        runCatching { c.transportControls.stop() }
            .onFailure { Logx.w(LogTags.MEDIA, "stop 下发失败", it, "pkg" to c.packageName) }
    }

    fun seekTo(positionMs: Long) {
        val c = controller
        if (c == null) {
            Logx.w(LogTags.MEDIA, "seek 失败（没有会话）", "positionMs" to positionMs)
            return
        }
        Logx.i(LogTags.MEDIA, "seek 指令", "pkg" to c.packageName, "positionMs" to positionMs)
        runCatching { c.transportControls.seekTo(positionMs) }
            .onFailure { Logx.w(LogTags.MEDIA, "seek 下发失败", it, "pkg" to c.packageName) }
    }

    /**
     * 丢弃暂停态元数据（`MusicSessionTracker.discardPausedMetadata`）。
     *
     * 切歌前调用：上一首的暂停态元数据不能带到下一首上。
     */
    fun discardPausedMetadata() {
        val rec = currentRecord() ?: return
        rec.pausedMetadata = null
        rec.userPauseRequested = false
    }

    /** 无会话时走 AudioManager。 */
    /**
     * 第203轮：没有可控制会话时的切歌落点（上一首 / 下一首）。
     *
     * 真车（BUG-20261202-04）上蓝牙音乐在放，但 controller 在屏幕熄灭 / 会话重建后
     * 会短暂为空；旧逻辑把这类回调当「过期」直接丢掉，于是仪表显示着歌、切歌没反应。
     * 现在：
     * 1. 目标 = 当前来源包名，空则用最后已知会话包名；
     * 2. 目标可桥接且有启动入口 → 包名定向媒体键（只叫醒它，不打开界面）；
     * 3. 否则 → 通用媒体键（蓝牙经系统 AVRCP 回到手机）；
     * 4. 同动作同目标 300ms 内去重。
     *
     * 只处理上一首/下一首：无会话时的播放/暂停仍交给原逻辑（不拉起播放器）。
     *
     * @return true = 这条命令已经被处理（含去重丢弃）
     */
    private fun routeSkipWithoutSession(action: String, source: String): Boolean {
        val rawTarget = MediaBridgeRoute.target(source, lastMusicPkg)
        // lastMusicPkg 可能是上一次绑定过的车机自带音源；只对它认识的桥接来源下命令。
        val target = if (MediaBridgePolicy.isBridgeable(rawTarget)) rawTarget else ""
        val installed = target.isNotEmpty() && isPackageInstalled(target)
        val route = MediaBridgeRoute.route(false, target, installed)
        val now = SystemClock.uptimeMillis()
        if (
            !MediaBridgeRoute.shouldAccept(
                action, target, now,
                bridgeLastSkipAction, bridgeLastSkipTarget, bridgeLastSkipAt,
            )
        ) {
            Logx.i(
                LogTags.MEDIA, "OEM 方控切歌：重复命令，忽略",
                "action" to action, "target" to target, "at" to now,
            )
            return true
        }
        bridgeLastSkipAction = action
        bridgeLastSkipTarget = target
        bridgeLastSkipAt = now
        val key = MediaButtonTransport.keyFor(action, playing = false)
        if (key == KeyEvent.KEYCODE_UNKNOWN) return false
        return when (route) {
            MediaBridgeRoute.Route.TARGETED -> {
                sendOrderedMediaButton(target, key)
                Logx.i(
                    LogTags.MEDIA, "OEM 方控切歌：包名定向",
                    "action" to action, "target" to target, "lastKnown" to lastMusicPkg,
                )
                true
            }
            MediaBridgeRoute.Route.GENERIC -> {
                dispatchMediaKey(key, "OEM 方控无会话回退")
                Logx.i(
                    LogTags.MEDIA, "OEM 方控切歌：通用媒体键",
                    "action" to action, "target" to target, "lastKnown" to lastMusicPkg,
                )
                true
            }
            MediaBridgeRoute.Route.SESSION -> false
        }
    }

    private fun dispatchMediaKey(keyCode: Int, reason: String = "无会话回退") {
        // 排障场景：车机上按了没反应 —— 这里能看到是不是走了「按键接管」这条路
        Logx.i(
            LogTags.MEDIA, "按键接管（AudioManager）",
            "key" to keyName(keyCode), "reason" to reason,
        )
        // 桌面在前台时我们是系统的媒体键目标：不让出的话，这条全局键会被自己接住，
        // 开机唤醒叫不醒音乐、车机多媒体兜底还会形成切换死循环。
        MediaKeyRuntime.withSessionYielded {
            runCatching {
                val ctx = appContext ?: return@withSessionYielded
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return@withSessionYielded
                val up = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(up, up, KeyEvent.ACTION_DOWN, keyCode, 0))
                am.dispatchMediaKeyEvent(KeyEvent(up, up + 1, KeyEvent.ACTION_UP, keyCode, 0))
            }.onFailure { Logx.w(LogTags.MEDIA, "按键接管失败", it, "key" to keyName(keyCode)) }
        }
    }

    /** 按键名（便于在真机日志里直接看出按了哪个键）。 */
    private fun keyName(keyCode: Int): String = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "PLAY_PAUSE"
        KeyEvent.KEYCODE_MEDIA_NEXT -> "NEXT"
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "PREVIOUS"
        KeyEvent.KEYCODE_MEDIA_STOP -> "STOP"
        KeyEvent.KEYCODE_MEDIA_PLAY -> "PLAY"
        KeyEvent.KEYCODE_MEDIA_PAUSE -> "PAUSE"
        else -> keyCode.toString()
    }

    companion object {
        const val RESCAN_MS = 2_500L

        /**
         * 播放位置的夹取（纯函数，可单测）。
         *
         * `max(0, min(position, duration))`。
         *
         * 为什么要夹：会话卡住不动（上报位置不再前进）而状态还报「在放」时，
         * 进度是按时间**外推**的，会一直往上涨 —— 进度条会走出总时长
         * （实测显示 6:12 / 总长 3:59）。
         *
         * @param durationMs 总时长；≤0 表示不知道，此时只做下限保护。
         */
        fun clampPosition(positionMs: Long, durationMs: Long): Long =
            PlaybackPositionTracker.clamp(positionMs, durationMs)

        const val DMT_MUSIC_CLASS = "com.tencent.wecarflow"

        /** 进度刷新 200ms 一次。 */
        const val PROGRESS_TICK_MS = 200L

        const val USER_TRANSPORT_INTENT_MS = 4_000L

        /**
         * 第八十七轮：原车 MediaCenter 桥的开关键（设置页 `session_bridge_enabled`，默认关）。
         *
         * 这里直接写字面量、不依赖 `SettingsOverlay`：media 包不该反向依赖 UI 层，
         * 而 `Prefs` 的键本来就是跨模块约定（值必须与 SettingsOverlay 里的一致）。
         */
        const val BRIDGE_PREF_KEY = "session_bridge_enabled"

        /** 第八十七轮：把采样推给原车桥的最小间隔（播放态变化时绕过节流）。 */
        const val BRIDGE_PUSH_MS = 1_000L

        /**
         * 车机多媒体恢复播放的兜底重试间隔（400L / 1000L 两个兜底）。
         */
        const val DMT_RESUME_RETRY_MS = 400L

    /**
     * 暂停态恢复的兜底延迟（毫秒）：这么长时间还没把会话拉回来，就把音乐 App 拉起来。
     */
    const val RESUME_LAUNCH_FALLBACK_MS = 2_000L

        /**
         * 唤醒上次音乐包之后的刷新间隔（`MusicSessionTracker` 的 400L / 1200L 两次刷新）。
         */
        const val WAKE_REFRESH_MS = 400L

        /**
         * 第三十七轮：唤醒后的刷新节奏。
         *
         * 只刷两次（+400ms / +1200ms）；自启播放场景里车机多媒体起得慢
         * 这里多刷几轮（400 / 1200 / 2500 / 5000 / 8000ms）。
         */
        val WAKE_REFRESH_DELAYS_MS = longArrayOf(400L, 1200L, 2500L, 5000L, 8000L)

        /** 唤醒后仍未接管到会话时的重发间隔。 */
        const val WAKE_RETRY_MS = 8000L

        /** 最多重发几次（避免无限循环）。 */
        const val WAKE_RETRY_MAX = 3

        /**
         * 播放停滞判定窗口。
         */
        const val PLAYBACK_STALL_MS = 2_500L

        /**
         * 判定「进度有前进」的阈值
         * 里的 `max > lastObserved + 200`。
         */
        const val STALL_ADVANCE_MS = 200L

        const val NO_PLAYBACK = "暂无播放"

        private val instance = MusicSessionTracker()

        fun get(): MusicSessionTracker = instance

        /**
         * 9 个固定来源的包名映射。
         * 统一由 [MediaSources] 提供，避免多处各写一份导致文案/包名漂移。
         */
        val SOURCE_PACKAGES: LinkedHashMap<String, String> =
            LinkedHashMap(MediaSources.PRIMARY_PACKAGES)

        /**  9 个固定来源及菜单文案（顺序即菜单顺序）。 */
        val SOURCE_LABELS: LinkedHashMap<String, String> =
            LinkedHashMap(MediaSources.LIST.associate { it.id to it.label })

        fun sourceLabel(sourceId: String): String = SOURCE_LABELS[sourceId] ?: sourceId

        /** 包名 → 来源 id（映射规则）。 */
        fun sourceIdForPackage(pkg: String): String = MediaSources.idForPackage(pkg)

        /** 包名 → 来源文案。 */
        fun sourceLabelForPackage(pkg: String): String = MediaSources.labelForPackage(pkg)

        fun packageForSource(sourceId: String): String? = SOURCE_PACKAGES[sourceId]
    }
}

/**
 * 会话唯一标识。
 *
 * AOSP 的 的 `equals` / `hashCode` 都基于
 * `serviceName.hashCode() ^ serviceId.hashCode()`， 把它渲染成
 * `MediaSession.Token {hashCode=…}` —— 所以用 当 map key
 * 与用 Token 本身做 key **等价**，而且能让纯逻辑层（[SessionChooser]）
 * 不依赖 Android 类型、可直接单测。
 */
fun MediaController.tokenKey(): String = sessionToken.toString()
