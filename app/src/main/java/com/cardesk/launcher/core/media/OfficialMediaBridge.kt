package com.cardesk.launcher.core.media

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.os.SystemClock
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.io.File
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * OEM（Ecarx / IP753）原车 **MediaCenter** 注册桥（从 UNI `OfficialMediaBridge` 移植）。
 *
 * ## 为什么需要它
 *
 * 原车的仪表 / 方向盘方控 / DIM 音源选择**不走 Android `MediaSession`**，
 * 走的是 `ecarx.xsf.mediacenter` 的私有 Binder。我们接管的网易云 / QQ 音乐
 * 如果不注册进去，就会出现：
 * - 仪表上的歌名停在原车自带播放器（甚至空着）；
 * - 方向盘切歌 / 播放暂停没反应（原车把按键给了自己的音源）。
 *
 * 所以我们**冒充一个在线音乐源**注册进去：`registerMusic(IMusicClient)` 拿令牌，
 * 之后 `updateMusicPlaybackState` / `updatePlaylist` / `updateCurrentProgress` 把歌推上去，
 * 同时 `IMusicClient` 的 `onPlay/onPause/onNext/onPrevious` 回调再把方控动作转回 cardesk。
 *
 * ## 三条硬约束（都是真机/ANR 教训）
 *
 * 1. **只接管能桥接的来源**（[MediaBridgePolicy.isBridgeable]）：
 *    三方在线播放器，以及**系统蓝牙音乐** —— 后者在车机上没有独立的 MediaCenter
 *    客户端，仪表和方控本来就收不到它，所以由我们转报成在线音乐源（只声明在线类型）。
 *    但蓝牙是**只转报**（[MediaBridgePolicy.isRelayOnly]）：注册 + 上报歌名/播放态/进度，
 *    **绝不 `requestPlay` / `updateCurrentSourceType`** —— 一旦 claim，原车就把当前音源
 *    切到我们身上，手机那条 A2DP 通路会被原车暂停（用户听到的是「刚连上没声音，还自己暂停」，
 *    BUG-20261203-04）。
 *    原车收音机 / USB / 系统多媒体有它们自己的 owner，我们不碰 —— UNI 注释：
 *    "Never pose as the original radio/BT/USB owner"。
 * 2. **Binder 调用一律走单线程 worker**（[worker]）。
 *    `registerMusic` / `updateMusicPlaybackState` 这些是同步 Binder 调用，在主线程上调过
 *    就会 ANR（UNI 注释里专门写了这条）。
 * 3. **同步 getter 只读不可变缓存 [Sample]**，绝不阻塞 UI 线程等 worker。
 *    原车会**同步**回调 `IMusicClient` / `IMusicPlaybackInfo` 的 getter，
 *    如果在回调里再去等 worker，立刻互锁（原车 Binder 线程 ↔ 我们的 worker）。
 *
 * ## 优雅降级
 *
 * 没有原车 SDK（`com.ecarx.sdk.mediacenter` 类找不到）、没有
 * `ecarx.oem.permission.OPENAPI_MEDIACENTER_PERMISSION` 权限、服务绑不上 ——
 * 全部走 `runCatching` / 记录 [reason] 后返回，**不抛异常、不闪退**。
 * 普通手机上这一路永远 `registered=false`，其它功能不受影响。
 *
 * 设置页开关：`session_bridge_enabled`（默认 **关**，见 `MusicSessionTracker.start`）。
 */
object OfficialMediaBridge {

    /** 原车方控回调 → cardesk 的控制命令。返回是否真的下发了命令。 */
    interface Commands {
        /**
         * @param action `play` / `pause` / `next` / `previous`
         * @param source 目标包名
         * @param origin 命令来源：方向盘按键，还是用户在界面里**主动选源**
         * @param sourceAlive 这个来源**现在是否还活着**（有会话 / 第三方广播样本）。
         *   false 时只有 [MediaKeyPolicy.Origin.SOURCE_SELECTED] 允许拉起播放器。
         */
        fun send(
            action: String,
            source: String,
            origin: MediaKeyPolicy.Origin,
            sourceAlive: Boolean,
        ): Boolean

        /** 语音/原车切播放模式（0=列表循环 1=单曲循环 2=随机播放）。 */
        fun setLoopMode(loopMode: Int, source: String): Boolean = false

        /** 语音/原车收藏或取消收藏（favorited=目标收藏态）。 */
        fun setFavorite(favorited: Boolean, source: String): Boolean = false
    }

    /** 收藏 / 播放模式的不可变快照（供 Binder 线程同步只读，绝不阻塞）。 */
    data class ActionState(
        val supportCollect: Boolean,
        val collected: Boolean,
        val supportLoopMode: Boolean,
        /** OEM 协议码：0=列表循环 1=单曲循环 2=随机播放。 */
        val loopMode: Int,
    ) {
        companion object {
            val EMPTY = ActionState(
                supportCollect = false,
                collected = false,
                supportLoopMode = false,
                loopMode = 0,
            )
        }
    }

    // ---------------------------------------------------------------- 原车常量

    private const val SDK_PACKAGE = "com.ecarx.sdk.mediacenter"
    private const val PLUGIN_PACKAGE = "com.ecarx.systemui.plugin"
    private const val PERMISSION = "ecarx.oem.permission.OPENAPI_MEDIACENTER_PERMISSION"
    private const val SERVICE_ACTION = "ecarx.xsf.MEDIA_CENTER_SERVICE"
    private const val SERVICE_PACKAGE = "ecarx.xsf.mediacenter"
    private const val SERVICE_CLASS = "ecarx.xsf.mediacenter.MediaCenterService"
    private const val SERVICE_INTERFACE = "ecarx.xsf.mediacenter.IMediaCenterSvc"
    private const val AIDL_CLIENT_INTERFACE = "ecarx.xsf.mediacenter.IMusicClient"
    private const val AIDL_PLAYBACK_INTERFACE = "ecarx.xsf.mediacenter.IMusicPlaybackInfo"

    /** 在线音乐源类型 = 6（与 [MediaBridgePolicy.ONLINE_SOURCE_TYPE] 同源）。 */
    private const val ONLINE = MediaBridgePolicy.ONLINE_SOURCE_TYPE

    /** 选中会话消失了，先等 2.5s 再清空来源（防「暂停时会话销毁」把仪表闪一下）。 */
    private const val EMPTY_SOURCE_DELAY_MS = 2_500L

    /** 车机自带音源退出后的重新注册防抖（防爱趣听切歌/缓冲瞬间 150ms 空窗触发误抢占）。 */
    private const val NATIVE_RECOVER_DELAY_MS = 2_500L

    /** 进度上报最短间隔（原车不需要 200ms 那么勤，太密会占满它的 Binder 线程）。 */
    private const val PROGRESS_INTERVAL_MS = 1_000L

    /**
     * 主线程 Handler —— **延迟初始化**。
     *
     * 为什么不用 `Handler(Looper.getMainLooper())` 直接初始化：`object` 的初始化块在任何
     * 首次访问时执行（包括 `snapshot()` / `stop()`），而 JVM 单测里没有 Looper 时
     * `Looper.getMainLooper()`/`Handler` 会抛 Stub 异常，进而变成 `ExceptionInInitializerError`
     * 把整个类废掉。真实运行路径（[start]/[update]/[dispatch]）一定会先有主线程，
     * 延迟到那时再建，`stop()`/`snapshot()` 在从未 bind 过时纯读 volatile 字段，不碰它。
     */
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 单线程 worker：**所有** Binder 调用都在这里串行执行。
     *
     * 用 `lazy` 常驻（不随 start/stop 创建销毁）：UNI 也是构造时建一个、
     * 永不 shutdown。线程设 daemon，车机上 App 被杀时不至于拖着进程。
     */
    private val worker: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "cardesk-oem-media").apply { isDaemon = true }
        }
    }

    // ---------------------------------------------------------------- 运行态

    @Volatile
    private var context: Context? = null

    @Volatile
    private var commands: Commands? = null

    @Volatile
    private var changed: (() -> Unit)? = null

    @Volatile
    private var running = false

    /**
     * **兜底的方控目标包名**。
     *
     * 没有样本（没拿到歌名）时，方控要发给谁 —— 由「用户选的媒体源」决定
     * （例如用户选了 QQ 音乐 → `com.tencent.qqmusiccar`）。
     *
     * 为什么要有它：QQ 音乐车机版**不发布会话**，歌名只能靠它的三方广播；
     * 而广播要等 QQ 音乐自己开口才有 → 在那之前方控不能空等，
     * 先按用户的选择把按键发给它（`qqmusiccar://?action=20&m0=N`）。
     */
    @Volatile
    private var controlTarget: String = ""

    /**
     * 最后见过的**可桥接**来源包名。
     *
     * 样本会随屏幕熄灭 / 会话重建被清空，方控回调这时不能因此把目标也丢掉；
     * 只记录真正可桥接的来源（三方在线播放器 / 系统蓝牙音乐），
     * 不会把车机自带音源记进来。
     */
    @Volatile
    private var lastBridgeableSource: String = ""

    @Volatile
    private var registered = false

    @Volatile
    private var playbackAccepted = false

    @Volatile
    private var playClaimed = false

    @Volatile
    private var apiReady = false

    @Volatile
    private var bound = false

    @Volatile
    private var reason = "未连接原车媒体中心"

    @Volatile
    private var callbackCount = 0

    @Volatile
    private var lastCallback = ""

    /**
     * 已经**主动 claim 过**的目标包名。
     *
     * 空 = 还没 claim 过。
     *
     * 为什么要记它：claim 是「抢占原车的播放入口」，每 200ms 一次 tick 都抢会把
     * 原车的播放权来回甩（参考工程 UNI 的注释里专门提醒过）。所以**同一个目标只 claim 一次**；
     * 目标换了（用户改了桌面上的媒体源）才再 claim 一次。
     */
    @Volatile
    private var claimTarget: String = ""

    /**
     * **车机自带音源**（爱趣听一类）是不是正在放。
     *
     * 由 [MusicSessionTracker] 每轮重扫时同步。
     *
     * 为什么要它：`SessionBridge.pushToMediaCenter` 开头就是
     * `else if (isNativeSystemMediaSource(pkg)) { ...skip... }` ——
     * **车机自带音源在放的时候不 claim**（对标 App 用的就是这套 SDK）。
     * 我们照做：用户正在听电台时不去抢播放入口，免得把声音切走。
     */
    @Volatile
    private var nativeSourcePlaying: Boolean = false

    /** 代数号：`stop()` 时 +1，让在飞的旧回调 / 旧代理全部失效。 */
    @Volatile
    private var generation = 0

    /** 不可变采样缓存：同步 getter 只读它（绝不等 worker）。 */
    @Volatile
    private var sample = Sample.EMPTY

    /** 收藏态 / 播放模式缓存：同步 getter 只读它（供小咔查询当前模式与收藏态）。 */
    @Volatile
    private var actionState = ActionState.EMPTY

    /**
     * **会话**来源的采样（桥有两个来源了）。
     *
     * 以前只有一个 [sample]，会话没了就 2.5s 后清空。
     * 现在拆成两个：**会话** 与 **广播**（QQ 音乐那种不发布会话的），
     * 谁有内容谁上 —— 见 [applySample]。
     */
    @Volatile
    private var sessionSample = Sample.EMPTY

    /**
     * **广播**来源的采样。
     *
     * QQ 音乐车机版不发布可用的 MediaSession（`metadata: null` + `state=0`），
     * 它只能靠自己的三方广播把歌名 / 歌手 / 进度告诉我们。
     * 没有这条，桥就拿不到 QQ 音乐的曲目 → 原车不会把方控交给我们 →
     * **方向盘按下去还是在控制爱趣听**（真车实测的现象）。
     */
    @Volatile
    private var broadcastSample = Sample.EMPTY

    /**
     * **我们自己拿到的封面**：仪表要的封面 Uri（`content://` 字符串）。
     *
     * 什么时候才用得上：
     * - 会话**只给位图、不给 Uri**（拿不到 Uri）；
     * - 或者**根本没有会话** —— QQ 音乐车机版不发布会话，它的广播里也没有图
     *   （实测 apk：广播字段只有 `key_title` / `key_artist` / `key_album` / `key_is_fav`）。
     *
     * 这两种情况下唯一的图就是我们自己搜/取到的那张。
     *
     * ## 为什么是「按歌缓存」而不是「一个当前值」
     *
     * 封面是**异步**到手的，顺序不固定：
     * - 歌名先到（会话 / 广播），封面几百毫秒后才到（下载 + 解码）；
     * - 甚至**封面先到、歌名后到**（会话刷新慢一步）。
     *
     * 用「一个当前值」的话，迟到的旧封面会把新歌的图顶掉，
     * 而先到的封面又会因为「当前歌还对不上」被丢掉。
     * 按 key 存就两种顺序都稳：[withExternalArtwork] 只取**当前这首歌**的那张。
     */
    private val artworkCache: MutableMap<String, ArtworkEntry> =
        Collections.synchronizedMap(LinkedHashMap(8, 0.75f, true))

    /**
     * 缓存里的一条封面：Uri + 烘焙时那张图的尺寸。
     *
     * 尺寸要记，是因为**同一首歌可能先给小图标、后给大图**：
     * 小图先到时先烘焙一张，之后来了大图要**再烘焙一次**（仪表上要的是大图）；
     * 反过来（图没变大）就不再折腾 —— 会话每 200ms~2.5s 推一次 metadata，
     * 不去重的话日志会被刷爆（限频规矩：判定类逻辑只在**变化时**记）。
     */
    private data class ArtworkEntry(val uri: String, val width: Int, val height: Int)

    /**
     * 待烘焙的封面（Bitmap → JPEG 文件 → `content://` Uri）。
     *
     * 压 JPEG + 落盘是**文件 IO**，不能占主线程 —— 丢给 worker 做。
     */
    @Volatile
    private var pendingArtwork: Pair<String, Bitmap>? = null

    // ---------------------------------------------------------------- 以下只在 worker 线程访问

    private var api: Any? = null
    private var apiType: Class<*>? = null
    private var client: Any? = null
    private var playback: Any? = null
    private var mediaInfo: Any? = null
    private var wireClient: Any? = null
    private var wirePlayback: Any? = null
    private var mediaInfoType: Class<*>? = null
    private var clientType: Class<*>? = null
    private var playbackType: Class<*>? = null
    private var token: Any? = null
    private var connection: ServiceConnection? = null
    private var initialized = false
    private var lastSource = ""
    private var lastPlaying = false
    private var lastTrack = ""
    private var lastProgressAt = 0L

    // ---------------------------------------------------------------- 主线程侧

    @Volatile
    private var waitingForSource = false

    /** 原生音源刚退出时的重新注册冷却截止时间（elapsedRealtime）；三方真实开播时可提前结束。 */
    @Volatile
    private var nativeYieldCooldownUntil = 0L

    /** 防误清空：选中会话消失后延迟清来源（暂停时车机 App 会销毁会话）。 */
    private val emptySource = Runnable {
        waitingForSource = false
        sessionSample = Sample.EMPTY
        broadcastSample = Sample.EMPTY
        sample = Sample.EMPTY
        if (running) worker.execute { publish(Sample.EMPTY) }
    }

    /** 车机自带音源稳定退出 2.5s 后再恢复注册，避免爱趣听切歌缓冲瞬间误抢占。 */
    private val recoverFromNative = Runnable {
        nativeYieldCooldownUntil = 0L
        if (running && !nativeSourcePlaying) {
            worker.execute {
                if (running && !nativeSourcePlaying && !registered && apiReady) {
                    register()
                    publish(sample)
                }
            }
        }
    }

    /** 桥是否在运行（tracker 用它决定要不要每 tick 采样）。 */
    val isRunning: Boolean get() = running

    /**
     * 启动桥（幂等）。
     *
     * @param context 任意 Context（内部取 applicationContext）
     * @param commands 原车方控回调的落点（tracker 提供）
     * @param changed 原车回调之后的通知（让 UI 刷新播放态）
     */
    fun start(context: Context, commands: Commands, changed: () -> Unit) {
        if (running) return
        val app = context.applicationContext ?: context
        this.context = app
        this.commands = commands
        this.changed = changed
        this.reason = "正在连接原车媒体中心"
        this.running = true
        Logx.i(LogTags.MEDIA, "OEM 媒体桥启动", "sdk" to SDK_PACKAGE)
        worker.execute {
            // 兜底：initialize()/publish() 内部已各有一层 catch(Exception|LinkageError)，
            // 这里再包一层 runCatching 是防「SDK 的 Error 子类 / 反射抛 VerifyError」之类的漏网，
            // 让 worker 线程永远不会带着未捕获异常死掉（线程池会重开线程，但会丢任务）。
            runCatching {
                initialize()
                publish(sample)
            }.onFailure { onInitFailed(it) }
        }
    }

    /** 停止桥（幂等）：解绑服务、注销注册、清空来源。 */
    fun stop() {
        if (!running) return
        running = false
        generation++
        cancelEmptySource()
        runCatching { main.removeCallbacks(recoverFromNative) }
        nativeYieldCooldownUntil = 0L
        waitingForSource = false
        sample = Sample.EMPTY
        sessionSample = Sample.EMPTY
        broadcastSample = Sample.EMPTY
        artworkCache.clear()
        pendingArtwork = null
        worker.execute {
            release()
            val conn = connection
            if (bound && conn != null) {
                runCatching { context?.unbindService(conn) }
                    .onFailure { Logx.w(LogTags.MEDIA, "OEM 媒体桥解绑失败", it) }
            }
            bound = false
            apiReady = false
            initialized = false
            api = null
            connection = null
            registered = false
            playbackAccepted = false
            playClaimed = false
            claimTarget = ""
            token = null
            reason = "已停止"
        }
        Logx.i(LogTags.MEDIA, "OEM 媒体桥停止")
    }

    /**
     * 把「当前选中的三方会话」同步给原车（在会话/播放态变化时调）。
     *
     * `controller == null` 且之前有可用来源时不立刻清空，而是 2.5s 后清 ——
     * 车机音乐 App 暂停时常把会话销毁，立刻清空会让仪表上的歌名闪一下变空。
     */
    fun update(controller: MediaController?) {
        val ctx = context ?: return
        sessionSample = Sample.from(ctx, controller)
        applySample()
    }

    /**
     * 设置**兜底的方控目标**。
     *
     * 由 [MusicSessionTracker] 定期同步：把「用户当前选的媒体源」
     * 翻译成包名交给桥。这样**没有歌名时**方控也有地方可去。
     *
     * @param pkg 目标包名（空 / null = 取消兜底目标）
     */
    fun setControlTarget(pkg: String?) {
        val next = pkg?.trim().orEmpty()
        if (next == controlTarget) return
        controlTarget = next
        Logx.i(LogTags.MEDIA, "OEM 媒体桥兜底方控目标已更新", "target" to next)
        // 目标换成一个**三方在线播放器**时，主动 claim 一次
        // （「启用即 claim」的同款动作 —— 见 [claimIfNeeded]）。
        //
        // 必须在 worker 上做：claim 是同步 Binder 调用。
        if (running) worker.execute { claimIfNeeded("目标变更") }
    }

    /**
     * 同步「车机自带音源（爱趣听一类）是不是活跃」（；修复：活跃时主动注销让出方控）。
     *
     * 由 [MusicSessionTracker] 在会话绑定/重扫时同步。
     * - 变为 `true` 时：**主动 `unregister`**，让原车 `MediaCenterServiceManager` 把
     *   `mCurrentMusicClient` 恢复回默认客户端（爱趣听 `com.tencent.wecarflow`）并恢复栈顶包名；
     * - 变为 `false` 时：若桥仍在运行且 Binder 就绪，重新注册并在需要时 claim 三方在线播放器。
     */
    fun setNativeSourcePlaying(playing: Boolean) {
        if (playing == nativeSourcePlaying) return
        nativeSourcePlaying = playing
        Logx.i(LogTags.MEDIA, "OEM 媒体桥车机自带音源播放态已更新", "playing" to playing)
        if (!running) return
        if (playing) {
            runCatching { main.removeCallbacks(recoverFromNative) }
            nativeYieldCooldownUntil = 0L
            worker.execute {
                if (!running || !nativeSourcePlaying) return@execute
                if (registered) {
                    Logx.i(LogTags.MEDIA, "OEM 媒体桥：车机自带音源活跃，主动注销并让出方控")
                    release()
                }
                reason = "车机自带音源使用中，已让出方控"
                notifyChanged()
            }
        } else {
            nativeYieldCooldownUntil = SystemClock.elapsedRealtime() + NATIVE_RECOVER_DELAY_MS
            runCatching {
                main.removeCallbacks(recoverFromNative)
                main.postDelayed(recoverFromNative, NATIVE_RECOVER_DELAY_MS)
            }
        }
    }

    /**
     * 用**广播**同步给原车。
     *
     * ## 为什么要多这一条路
     *
     * QQ 音乐车机版**不发布可用的 MediaSession**（模拟器上 `dumpsys media_session`
     * 实测：`metadata: null`、`state=0`、`actions=631`、没有 `setCallback`），
     * 所以 [update] 拿不到它的任何东西 —— 桥拿不到样本就不会注册，
     * 原车也就不会把**方向盘方控**交给我们，方控一直还在原车音源（爱趣听）上。
     *
     * QQ 音乐只能靠它自己的三方广播把曲目告诉我们（[QqBroadcast]），
     * 于是这里给广播一条独立的入口。
     *
     * @param source 来源包名（必须是 [MediaBridgePolicy.isEligible] 的三方播放器）
     * @param playing 是否在放（决定要不要向原车抢播放权）
     */
    fun updateBroadcast(
        source: String,
        title: String,
        artist: String,
        album: String,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
    ) {
        if (!MediaBridgePolicy.isEligible(source)) {
            // 不是三方在线播放器 —— 我们不冒充它的 owner（见 MediaBridgePolicy 的红线）。
            broadcastSample = Sample.EMPTY
            applySample()
            return
        }
        if (title.isEmpty() && artist.isEmpty()) {
            broadcastSample = Sample.EMPTY
            applySample()
            return
        }
        val ctx = context
        broadcastSample = Sample(
            available = true,
            playing = playing,
            source = source,
            title = title,
            artist = artist,
            album = album,
            position = positionMs.coerceAtLeast(0L),
            duration = durationMs.coerceAtLeast(0L),
            launch = launchIntentFor(ctx, source),
            // 广播来源没有自己的封面字段，封面由 [updateArtwork] 补
            // （我们自己的封面搜索结果）。songKey 要和 [MusicController] 推过来的一致，
            // 否则迟到的封面会被当成「不是这一首的」丢掉。
            artwork = "",
            songKey = BridgeArtwork.songKey(source, title, artist),
        )
        applySample()
    }

    /**
     * 上报「我们自己拿到的封面」。
     *
     * ## 为什么要这条
     *
     * 仪表的封面走 `IMediaInfo#getArtwork()`（返回 `android.net.Uri`）。
     * 我们能拿到两种「图」：
     * 1. **会话 metadata 里的 URI 字符串** —— 桥自己就能取（见 [Sample.from]）；
     * 2. **我们自己拿到的 Bitmap** —— 会话只给位图时，或者**根本没有会话**时
     *    （QQ 音乐车机版），只能靠 [CoverLoader] 搜出来的那张。
     *
     * 第 2 种是 Bitmap，不是 Uri —— 得先落盘再换成仪表读得到的 `content://` Uri。
     * 压 JPEG + 写文件是**文件 IO**，丢给 worker 做（主线程不能被一张图卡住）。
     *
     * @param bitmap 封面位图（空 = 没有）
     * @param key 这首歌的 key（[BridgeArtwork.songKey]）
     */
    fun updateArtwork(bitmap: Bitmap?, key: String) {
        if (bitmap == null || bitmap.isRecycled) return
        val k = key.trim()
        if (k.isEmpty()) return
        // 去重：同一首歌、且新图**不比已烘焙的更大** → 不重复烘焙。
        // （会话每 200ms~2.5s 推一次 metadata，不去重日志会被刷爆。）
        val cached = artworkCache[k]
        if (cached != null && bitmap.width <= cached.width && bitmap.height <= cached.height) {
            return
        }
        pendingArtwork = k to bitmap
        if (running) worker.execute { bakeArtwork() }
    }

    /** 把待处理的封面压成 JPEG 落盘，换成 `content://` Uri（worker 线程）。 */
    private fun bakeArtwork() {
        val pending = pendingArtwork ?: return
        pendingArtwork = null
        val (key, bitmap) = pending
        val ctx = context ?: return
        // 只给**我们接管/转报**的来源写封面文件（别的 App 的歌跟我们没关系，
        // 也不该在我们的磁盘上留下它们的图）。蓝牙音乐的封面也走这里 ——
        // 手机侧通过 AVRCP 传来的图同样只有仪表用得上。
        val pkg = key.substringBefore('|')
        if (!MediaBridgePolicy.isBridgeable(pkg)) return
        val uri = ArtworkStore.put(ctx, key, bitmap)
        if (uri.isEmpty()) return
        val prev = artworkCache[key]
        artworkCache[key] = ArtworkEntry(uri, bitmap.width, bitmap.height)
        // 只在**真的变了**的时候记（限频：会话每 200ms~2.5s 推一次 metadata）
        if (prev == null || prev.uri != uri) {
            Logx.i(
                LogTags.MEDIA, "封面已转成仪表可读的 Uri",
                "key" to key, "uri" to uri,
                "w" to bitmap.width, "h" to bitmap.height,
                "current" to sample.songKey, "命中" to (key == sample.songKey),
            )
        }
        applySample()
    }

    /**
     * 补上「我们自己拿到的封面」。
     *
     * 优先级：**会话自己给的 Uri 优先**（那是播放器的权威口径，与原车一致），
     * 会话没给 Uri 才用我们自己的。
     */
    private fun withExternalArtwork(s: Sample): Sample {
        if (!s.available) return s
        if (s.artwork.isNotEmpty()) return s
        val ext = artworkCache[s.songKey]?.uri ?: return s
        if (ext.isEmpty()) return s
        return s.copy(artwork = ext)
    }

    /**
     * 清掉广播来源的采样。
     *
     * 场景：QQ 音乐已经停了 / 切走了，但广播样本还留着 → 仪表上一直显示
     * 上一首 QQ 音乐的歌名，而且原车的播放权可能还被我们占着。
     */
    fun clearBroadcast() {
        if (!broadcastSample.available) return
        broadcastSample = Sample.EMPTY
        applySample()
    }

    /**
     * 合并两个来源的采样，推给原车。
     *
     * **会话优先**：有会话就以会话为准；会话没有才用广播（QQ 音乐）。
     * 两个都没有时，才走「2.5s 后清空」那条防闪的延迟路径。
     */
    private fun applySample() {
        val picked = when (
            MediaBridgePolicy.pickSource(sessionSample.available, broadcastSample.available)
        ) {
            MediaBridgePolicy.BridgeSource.SESSION -> sessionSample
            MediaBridgePolicy.BridgeSource.BROADCAST -> broadcastSample
            MediaBridgePolicy.BridgeSource.NONE -> Sample.EMPTY
        }
        val next = withExternalArtwork(picked)
        if (!next.available && running && sample.available) {
            if (!waitingForSource) {
                waitingForSource = true
                runCatching { main.postDelayed(emptySource, EMPTY_SOURCE_DELAY_MS) }
            }
            return
        }
        cancelEmptySource()
        waitingForSource = false
        sample = next
        // 记住最后可桥接的来源。样本被清空后，方控仍能把切歌转给它。
        if (next.available && MediaBridgePolicy.isBridgeable(next.source)) {
            lastBridgeableSource = next.source
        }
        if (running) worker.execute { publish(next) }
    }

    /** 启动 Intent 的 PendingIntent（拿不到就 null）。 */
    private fun launchIntentFor(ctx: Context?, pkg: String): PendingIntent? {
        if (ctx == null) return null
        return runCatching {
            val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return null
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            PendingIntent.getActivity(ctx, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT)
        }.getOrNull()
    }

    /**
     * 取消「延时清空来源」。
     *
     * 单独抽出来 + runCatching：`main` 是 lazy 的，一旦在没有 Looper 的环境（JVM 单测）
     * 被意外碰到，这里吞掉异常即可 —— 诊断路径不该因为一个 Runnable 而崩。
     */
    private fun cancelEmptySource() {
        runCatching { main.removeCallbacks(emptySource) }
    }

    /**
     * 诊断快照：`String -> 基础类型` 的**扁平** map（设置页 / emu-verify 报告用）。
     *
     * 键名见 [MediaBridgePolicy.snapshotKeywords]。全部是 Boolean/Int/String，
     * 可以直接 `toString()` 或塞进 JSON。
     */
    fun snapshot(): Map<String, Any?> = linkedMapOf(
        "registered" to registered,
        "playbackAccepted" to playbackAccepted,
        "playClaimed" to playClaimed,
        "bound" to bound,
        "sourceType" to if (sample.available) ONLINE else -1,
        // 原车现在看到的到底是**哪个来源**的曲目。
        // 「方控控不到 QQ 音乐」时，这一行能一眼看出是广播来源还是会话来源。
        "controlTarget" to controlTarget,
        // 样本清空后，方控回退用的最后已知来源。
        "lastBridgeableSource" to lastBridgeableSource,
        "sourceKind" to when (
            MediaBridgePolicy.pickSource(sessionSample.available, broadcastSample.available)
        ) {
            MediaBridgePolicy.BridgeSource.SESSION -> "session"
            MediaBridgePolicy.BridgeSource.BROADCAST -> "broadcast"
            MediaBridgePolicy.BridgeSource.NONE -> "none"
        },
        "source" to sample.source,
        "title" to sample.title,
        // 封面（仪表有没有图）—— 真车排障第一眼要看的就是这两行。
        "artwork" to sample.artwork.take(96),
        "artworkSource" to artworkSourceOf(),
        // 方控有没有真的被我们接管 —— 真车排障第一眼要看的就是这两行。
        //
        // `claimTarget` 空 = 从来没接管过（方控还在原车爱趣听那边）；
        // `callbackCount=0` = 原车一次按键都没给我们（接管没成功）。
        "claimTarget" to claimTarget,
        "nativeSourcePlaying" to nativeSourcePlaying,
        "callbackCount" to callbackCount,
        "lastCallback" to lastCallback,
        "reason" to reason,
    )

    /** 封面是哪来的（排障用）：会话 / 广播 / 我们自己搜的 / 没有。 */
    private fun artworkSourceOf(): String {
        if (sample.artwork.isEmpty()) return "none"
        if (artworkCache[sample.songKey]?.uri == sample.artwork) return "external"
        return when (
            MediaBridgePolicy.pickSource(sessionSample.available, broadcastSample.available)
        ) {
            MediaBridgePolicy.BridgeSource.SESSION -> "session"
            MediaBridgePolicy.BridgeSource.BROADCAST -> "broadcast"
            MediaBridgePolicy.BridgeSource.NONE -> "none"
        }
    }

    // ---------------------------------------------------------------- 初始化（worker）

    private fun initialize() {
        if (initialized || !running) return
        initialized = true
        val ctx = context ?: run {
            reason = "没有上下文"
            return
        }
        // 权限检查本身也可能被某些魔改 ROM 抛 SecurityException，包在 runCatching 里：
        // 拿不到权限只是「桥不工作」，绝不能变成闪退。
        val granted = runCatching {
            ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            reason = "原车媒体中心权限未授予"
            Logx.w(LogTags.MEDIA, "OEM 媒体桥：权限未授予，跳过注册", "permission" to PERMISSION)
            return
        }
        try {
            var loader: ClassLoader = ctx.classLoader
            var apiClass: Class<*>? = null
            try {
                apiClass = Class.forName("$SDK_PACKAGE.MediaCenterAPI", true, loader)
            } catch (e: ClassNotFoundException) {
                // 车机上 SDK 不是装在我们进程里，而是挂在原车 SystemUI 插件包里
                loader = ctx.createPackageContext(
                    PLUGIN_PACKAGE,
                    Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY,
                ).classLoader
                apiClass = Class.forName("$SDK_PACKAGE.MediaCenterAPI", true, loader)
            }
            apiType = apiClass
            // apiClass 是 nullable（catch 分支里重新赋值过），必须显式兜底到插件 loader
            val sdkLoader: ClassLoader = apiClass?.classLoader ?: loader
            clientType = Class.forName("$SDK_PACKAGE.IMusicClient", true, sdkLoader)
            playbackType = Class.forName("$SDK_PACKAGE.IMusicPlaybackInfo", true, sdkLoader)
            mediaInfoType = Class.forName("$SDK_PACKAGE.IMediaInfo", true, sdkLoader)

            val session = generation
            val pType = playbackType ?: return
            val iType = mediaInfoType ?: return
            val cType = clientType ?: return
            // 三个动态代理：原车会**同步**回调它们的 getter，只读 sample（约束 3）
            playback = Proxy.newProxyInstance(sdkLoader, arrayOf(pType), InvocationHandler { p, m, a ->
                if (session == generation) playbackValue(p, m, a) else defaultValue(m.returnType)
            })
            mediaInfo = Proxy.newProxyInstance(sdkLoader, arrayOf(iType), InvocationHandler { p, m, a ->
                if (session == generation) playbackValue(p, m, a) else defaultValue(m.returnType)
            })
            client = Proxy.newProxyInstance(sdkLoader, arrayOf(cType), InvocationHandler { p, m, a ->
                if (session == generation) clientValue(p, m, a) else defaultValue(m.returnType)
            })
            // 优先直接以 AIDL Binder 实现 IMusicClient / IMusicPlaybackInfo：
            // legacy MusicClientWrapper(IMusicClient) / PlaybackInfoWrapper(IMusicPlaybackInfo)
            // 会把 onReplay / onExit / onCollect / onMediaCenterFocusChanged / isSupportCollect /
            // isCollected 全部拦成 "old interface not support" 返回 false。
            // 直走 AIDL Stub.asInterface(binder) 可完整响应全部 26+29 个原车事务。
            val aidlReady = runCatching {
                val aidlPlaybackBinder = createAidlPlaybackBinder(session)
                val aidlClientBinder = createAidlClientBinder(session, aidlPlaybackBinder)
                wirePlayback = Class.forName("$AIDL_PLAYBACK_INTERFACE\$Stub", true, sdkLoader)
                    .getMethod("asInterface", IBinder::class.java)
                    .invoke(null, aidlPlaybackBinder)
                wireClient = Class.forName("$AIDL_CLIENT_INTERFACE\$Stub", true, sdkLoader)
                    .getMethod("asInterface", IBinder::class.java)
                    .invoke(null, aidlClientBinder)
                wireClient != null && wirePlayback != null
            }.getOrDefault(false)
            if (!aidlReady) {
                // 兜底回退旧包装类
                val wrapClient = Class.forName("$SDK_PACKAGE.MusicClientWrapper", true, sdkLoader)
                    .getDeclaredConstructor(cType)
                wrapClient.isAccessible = true
                wireClient = wrapClient.newInstance(client)
                wirePlayback = Class.forName("$SDK_PACKAGE.PlaybackInfoWrapper", true, sdkLoader)
                    .getConstructor(pType)
                    .newInstance(playback)
            }

            val serviceLoader = sdkLoader
            // 先落到局部 val：`connection` 是可变属性，直接当参数用 Kotlin 不允许智能转换
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    worker.execute {
                        if (!running || session != generation) return@execute
                        fun fail(prefix: String, t: Throwable) {
                            reason = "$prefix：" + root(t).javaClass.simpleName
                            Logx.w(LogTags.MEDIA, reason, t)
                            notifyChanged()
                        }
                        try {
                            apiType = Class.forName(SERVICE_INTERFACE, true, serviceLoader)
                            api = Class.forName("$SERVICE_INTERFACE\$Stub", true, serviceLoader)
                                .getMethod("asInterface", IBinder::class.java)
                                .invoke(null, binder)
                            apiReady = api != null
                            register()
                            publish(sample)
                        } catch (e: Exception) {
                            fail("原车媒体Binder连接失败", e)
                        } catch (e: LinkageError) {
                            fail("原车媒体Binder连接失败", e)
                        }
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (session != generation) return
                    apiReady = false
                    registered = false
                    playbackAccepted = false
                    playClaimed = false
                    token = null
                    reason = "原车媒体服务已断开"
                    notifyChanged()
                }
            }
            connection = conn
            reason = "正在连接原车媒体中心"
            bound = ctx.bindService(
                Intent(SERVICE_ACTION).setComponent(ComponentName(SERVICE_PACKAGE, SERVICE_CLASS)),
                conn,
                Context.BIND_AUTO_CREATE,
            )
            if (!bound) {
                reason = "原车媒体中心未接受服务绑定"
                Logx.w(LogTags.MEDIA, "OEM 媒体桥：服务绑定失败", "component" to "$SERVICE_PACKAGE/$SERVICE_CLASS")
                notifyChanged()
            } else {
                Logx.i(LogTags.MEDIA, "OEM 媒体桥：已请求绑定", "component" to "$SERVICE_PACKAGE/$SERVICE_CLASS")
            }
        } catch (e: Exception) {
            onInitFailed(e)
        } catch (e: LinkageError) {
            onInitFailed(e)
        }
    }

    private fun onInitFailed(t: Throwable) {
        reason = "原车媒体接入失败：" + root(t).javaClass.simpleName
        Logx.w(LogTags.MEDIA, reason, t)
        notifyChanged()
    }

    /** 注册成在线音乐源（幂等）。 */
    private fun register() {
        if (nativeSourcePlaying) {
            reason = "车机自带音源使用中，已让出方控"
            return
        }
        // **不再要求有样本**。
        // 「有没有歌名」与「能不能注册」是两件事 —— 卡住注册就等于
        // 原车永远不把方向盘方控交给我们（真车诊断包：bound=true 但
        // registered=false，callbackCount=0，registerMusic 一次都没被调用过）。
        if (!MediaBridgePolicy.shouldRegister(running, apiReady, registered, nativeSourcePlaying) || api == null) return
        try {
            token = invoke("registerMusic", wireClient)
            registered = token != null
            reason = if (registered) "" else "原车媒体注册未返回令牌"
            if (registered) {
                invoke("updateMediaSourceTypeList", token, intArrayOf(ONLINE))
                // 注册成功就**主动 claim 一次**（对齐「启用即 claim」）。
                //
                // 没有这一步，「没打开播放器」时原车认为当前音源还是爱趣听 →
                // 方控不交给我们 → 按键落进空里 → 原车自己把爱趣听拉起来
                // （真车诊断包 4231：callbackCount=0、playClaimed=false）。
                claimIfNeeded("注册成功")
            }
            Logx.i(LogTags.MEDIA, "OEM 媒体桥注册结果", "registered" to registered)
        } catch (e: Exception) {
            onPublishFailed("原车媒体注册失败", e)
        } catch (e: LinkageError) {
            onPublishFailed("原车媒体注册失败", e)
        }
        notifyChanged()
    }

    /**
     * **主动 claim 一次**：`requestPlay` + `updateCurrentSourceType`。
     *
     * ## 这一步在原车那边意味着什么
     *
     * 原车的 MediaCenter 里同时只有**一个**「当前音源」。
     * 我们注册成在线音乐源（type 6）只是「**有资格**当音源」；
     * 不 claim 的话，原车仍然认为当前音源是爱趣听，
     * 方向盘按键也就仍然送给爱趣听。
     *
     * `requestPlay(令牌)` = 「这个源请求播放」→ 原车把当前音源切到我们；
     * `updateCurrentSourceType(令牌, 6)` = 「当前音源类型是在线音乐」。
     *
     * ## 与对标 App 那条路的一致性
     *
     * 对标 App 的 `SessionBridge.setBridgeEnabled(true)` →
     * `pushToMediaCenter(true)` → `t.a()`（claim）+ `t.b()`（声明音源类型）。
     * 我们现在也是「注册成功就 claim」。
     *
     * **出处要说准**：对标 App 是**另一个第三方桌面**（平台签名预装）；
     * 反编译产物里 `DesignSettings` / `MusicManager` / `BootMediaCompetitorKiller`
     * 这些类都在**同一个 APK 内部**，只是 Java 包前缀与它自己的 `package` 不同；
     * 两个反编译产物的 manifest `package` 也完全一样（其中一个只是加固壳版本）。
     *
     * 所以这条证据的性质是「**另一个第三方桌面在同款车机上就是这么干的**」，
     * 不是「厂商规定的口径」。我们跟它对齐是因为它跑通过；
     * **能不能成，最终看真车复验**。
     *
     * ## 什么时候**不**claim
     *
     * - 目标不能桥接（空 / 收音机 / USB / 系统多媒体）→ 红线，绝不碰；
     * - 目标是**只转报**来源（系统蓝牙音乐，见 [MediaBridgePolicy.isRelayOnly]）→
     *   **绝不 claim**：claim 会把原车当前音源切到我们身上，手机那条 A2DP 通路随即被
     *   暂停（BUG-20261203-04）。注册 + 转报歌名/播放态照旧，方控和仪表都不受影响；
     * - 车机自带音源正在放 → 对标 App 也是 skip 的，别打断用户正在听的电台；
     * - 这个目标已经 claim 过 → 只 claim 一次，不跟用户手动切源打架。
     */
    private fun claimIfNeeded(reason: String) {
        if (!registered || api == null || token == null) return
        // 目标口径与方控回调**完全一致**（见 [dispatch]）：
        // 有歌名时用歌名的来源，没有歌名时用「用户选的媒体源」。
        val target = MediaBridgePolicy.controlTargetFor(sample.source, controlTarget)
        if (!MediaBridgePolicy.shouldClaim(registered, target, claimTarget, nativeSourcePlaying)) {
            Logx.d(
                LogTags.MEDIA,
                "OEM 媒体桥不主动接管播放入口",
                "reason" to reason,
                "target" to target,
                "claimedTarget" to claimTarget,
                "nativeSourcePlaying" to nativeSourcePlaying,
            )
            return
        }
        val ok = runCatching { (invoke("requestPlay", token) as? Boolean) == true }.getOrDefault(false)
        if (ok) {
            runCatching { invoke("updateCurrentSourceType", token, ONLINE) }
            playClaimed = true
            claimTarget = target
        }
        Logx.i(
            LogTags.MEDIA,
            "OEM 媒体桥主动接管播放入口",
            "reason" to reason,
            "target" to target,
            "claimed" to ok,
            "nativeSourcePlaying" to nativeSourcePlaying,
        )
    }

    // ---------------------------------------------------------------- 同步（worker）

    private fun publish(next: Sample) {
        if (!running) return
        if (!initialized) initialize()
        if (nativeSourcePlaying) {
            if (registered) {
                Logx.i(LogTags.MEDIA, "OEM 媒体桥：同步时检测到车机自带音源活跃，主动注销让出方控")
                release()
            }
            reason = "车机自带音源使用中，已让出方控"
            return
        }
        // 注册**不依赖样本**：先把「我是一个在线音乐源」这件事告诉原车，
        // 原车才把方向盘方控交给我们。
        // 若刚从车机自带音源切出且三方并未实际开播，等待防抖窗口结束再注册（防爱趣听切歌瞬间误抢占）。
        if (!registered && apiReady) {
            if (next.playing) {
                nativeYieldCooldownUntil = 0L
                runCatching { main.removeCallbacks(recoverFromNative) }
                register()
            } else if (SystemClock.elapsedRealtime() >= nativeYieldCooldownUntil) {
                register()
            }
        }
        if (!registered) return
        if (!next.available) {
            // 没有样本：**不注销**。
            // 老实现在这里 `release()` —— 一注销，原车就把方控收回去了，
            // 于是「注册上了但按键不来」，比没注册更难查。
            // 现在只把播放态报成「没在放」，歌名/仪表等拿到广播再说。
            if (lastPlaying || playbackAccepted) {
                runCatching {
                    playbackAccepted = (invoke("updateMusicPlaybackState", token, wirePlayback) as? Boolean) == true
                }
                lastPlaying = false
                lastTrack = ""
            }
            reason = if (playbackAccepted) "已注册，等待曲目" else "已注册，等待原车接受播放信息"
            return
        }
        try {
            val stateChanged = next.playing != lastPlaying
            val sourceChanged = next.source != lastSource
            val acquire = MediaBridgePolicy.shouldAcquire(
                next.playing, stateChanged, sourceChanged, next.source,
            )
            lastSource = next.source
            lastPlaying = next.playing
            if (!acquire && (stateChanged || sourceChanged) &&
                MediaBridgePolicy.isRelayOnly(next.source)
            ) {
                // 蓝牙音乐只转报：注册已经拿到方控，歌名/播放态/进度也照常喂给仪表，
                // 唯独不 requestPlay / updateCurrentSourceType —— 那会把原车当前音源
                // 切走，进而把手机那条 A2DP 通路暂停掉（BUG-20261203-04）。
                Logx.i(
                    LogTags.MEDIA, "OEM 媒体桥：蓝牙音乐只转报，不抢播放入口",
                    "playing" to next.playing, "title" to next.title,
                    "stateChanged" to stateChanged, "sourceChanged" to sourceChanged,
                )
            }
            if (acquire) {
                // `playClaimed` 的语义改成「**曾经成功接管过**」，
                // 失败时**不清零** —— 之前一次成功的接管不该被后面一次
                // 失败的重试抹掉（真车排障要看的是「接管过没有」）。
                val claimed = runCatching { (invoke("requestPlay", token) as? Boolean) == true }
                    .getOrDefault(false)
                if (claimed) {
                    playClaimed = true
                    claimTarget = next.source
                    invoke("updateCurrentSourceType", token, ONLINE)
                }
            }
            // 指纹里**必须含封面**：封面是异步到手的（先有歌名，几百毫秒后图才下载完），
            // 不含封面的话 `trackChanged` 一直是 false，那张图永远推不出去。
            val track = next.source + "\n" + next.title + "\n" + next.artist + "\n" +
                next.duration + "\n" + next.artwork
            val trackChanged = track != lastTrack
            if (trackChanged) {
                // MediaBeanHelper 也是 package-private 静态工具（同 IP753 的老 API）
                val cType = clientType
                if (cType != null) {
                    val wrap = Class.forName("$SDK_PACKAGE.MediaBeanHelper", true, cType.classLoader)
                        .getDeclaredMethod("getIMediaList", List::class.java)
                    wrap.isAccessible = true
                    val queue = wrap.invoke(null, Collections.singletonList(mediaInfo))
                    invoke("updatePlaylist", token, ONLINE, queue)
                    lastTrack = track
                }
            }
            if (trackChanged || stateChanged || acquire) {
                playbackAccepted = (invoke("updateMusicPlaybackState", token, wirePlayback) as? Boolean) == true
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastProgressAt >= PROGRESS_INTERVAL_MS) {
                lastProgressAt = now
                invoke("updateCurrentProgress", token, next.position)
            }
            reason = if (playbackAccepted) "" else "原车媒体未接受播放信息"
            Logx.d(
                LogTags.MEDIA, "OEM 媒体桥同步",
                "accepted" to playbackAccepted, "claimed" to playClaimed,
                "playing" to next.playing, "title" to next.title,
            )
        } catch (e: Exception) {
            onPublishFailed("原车媒体同步失败", e)
        } catch (e: LinkageError) {
            onPublishFailed("原车媒体同步失败", e)
        }
    }

    private fun onPublishFailed(prefix: String, t: Throwable) {
        reason = "$prefix：" + root(t).javaClass.simpleName
        Logx.w(LogTags.MEDIA, reason, t)
    }

    // ---------------------------------------------------------------- 原车回调（读缓存）

    /** `IMusicClient` 的 getter / 方控回调（原车会**同步**调进来，只读 [sample]）。 */
    private fun clientValue(proxy: Any, method: Method, args: Array<Any?>?): Any? {
        objectMethod(proxy, method, args)?.let { return it }
        val current = sample
        return when (method.name) {
            "getCurrentProgress" -> current.position
            // **已注册就是在线音乐源**。
            // 老实现在没样本时返回 -1，等于告诉原车「这个源不可用」——
            // 原车就不会把方向盘方控交给我们。
            "getCurrentSourceType" -> if (current.available || registered) ONLINE else -1
            "getMediaSourceTypeList" -> intArrayOf(ONLINE)
            "getMusicPlaybackInfo" -> playback
            // 标准 MediaSession 只暴露「当前这一条」，不是播放器的完整队列 ——
            // 只给原车这一条，别假装我们知道整个列表（UNI 注释同款理由）。
            "getPlaylist" -> if (
                current.available && args != null && args.isNotEmpty() &&
                (args[0] as? Number)?.toInt() == ONLINE
            ) {
                Collections.singletonList(mediaInfo)
            } else {
                Collections.emptyList<Any>()
            }
            "onNext" -> dispatch("next")
            "onPrevious" -> dispatch("previous")
            "onPlay" -> dispatch("play")
            "onPause" -> dispatch("pause")
            "onForward" -> dispatch("forward")
            "onRewind" -> dispatch("rewind")
            "onLoopModeChange" -> dispatchLoopMode((args?.getOrNull(0) as? Number)?.toInt() ?: 0)
            "onReplay" -> dispatch("replay")
            "onExit" -> dispatch("stop")
            // 语音/媒体卡片的「收藏」也走当前音乐客户端（IMusicClient.onCollect(type, isCollect)）。
            "onCollect" -> dispatchFavorite((args?.getOrNull(1) as? Boolean) ?: true)
            "onMediaCenterFocusChanged" -> {
                handleFocusChanged(args?.firstOrNull() as? String)
                null
            }
            "onSourceSelected" -> (args != null && args.isNotEmpty() &&
                (args[0] as? Number)?.toInt() == ONLINE &&
                dispatch("play", MediaKeyPolicy.Origin.SOURCE_SELECTED))
            else -> defaultValue(method.returnType)
        }
    }

    /** `IMusicPlaybackInfo` / `IMediaInfo` 的 getter（同样是同步、只读缓存）。 */
    private fun playbackValue(proxy: Any, method: Method, args: Array<Any?>?): Any? {
        objectMethod(proxy, method, args)?.let { return it }
        val s = sample
        // **先看是不是取封面的 getter**。
        //
        // 原车 SDK：`IMediaInfo#getArtwork()` / `IMusicPlaybackInfo#getArtwork()`
        // 都返回 `android.net.Uri`；我们以前压根没实现 → defaultValue → null
        // → 仪表上只有歌名和歌手、没有图片。
        //
        // 没有图时给 **`Uri.parse("")`**（空 Uri）而不是 null ——
        // 与原车 `MediaCenterHelper.D()` 的口径一致（它没图时就是 `Uri.parse("")`）。
        val art = BridgeArtwork.artworkGetter(method.name)
        if (art != BridgeArtwork.ArtworkGetter.NONE) {
            return when (art) {
                BridgeArtwork.ArtworkGetter.CURRENT -> artworkUri(s.artwork)
                // 原车自己的 `getNextArtwork` / `getPreviousArtwork` 也返回 null
                // （反编译 `MusicPlaybackInfo` 实测），我们只有一首，照原样返回。
                else -> null
            }
        }
        return when (method.name) {
            "getTitle" -> s.title
            "getArtist" -> s.artist
            "getAlbum" -> s.album
            "getDuration" -> s.duration
            "getPlayingItemPositionInQueue" -> 0
            "getSourceType" -> ONLINE
            "getPlaybackStatus" -> MediaBridgePolicy.wirePlayback(s.playing)
            "getLoopMode" -> actionState.loopMode
            "isSupportCollect" -> actionState.supportCollect
            "isCollected" -> actionState.collected
            "isSupportLoopModeSwitch" -> actionState.supportLoopMode
            "isSupportVrCtrlPlayStatus" -> true
            "getLaunchIntent" -> s.launch
            "getCurrentLyricSentence", "getLyricContent", "getRadioFrequency", "getRadioStationName" -> ""
            else -> defaultValue(method.returnType)
        }
    }

    /**
     * 原车方控 / 仪表动作 → cardesk。
     *
     * 回主线程再执行：`setPlaying` / `next` 会摸 `MediaController`、打日志、
     * 甚至重排 Handler —— 这些都在主线程的状态机上，原车 Binder 线程直接调会踩竞态。
     * 派发时再校验一次 running / 代数 / 来源，防止「已经切走的会话」被旧回调误伤。
     */
    private fun dispatch(
        action: String,
        origin: MediaKeyPolicy.Origin = MediaKeyPolicy.Origin.MEDIA_KEY,
    ): Boolean {
        if (!running) return false
        if (nativeSourcePlaying) {
            Logx.i(
                LogTags.MEDIA, "OEM 方控回调：车机自带音源活跃，忽略并让出方控",
                "action" to action, "controlTarget" to controlTarget,
            )
            worker.execute {
                if (running && registered) {
                    release()
                    reason = "车机自带音源使用中，已让出方控"
                    notifyChanged()
                }
            }
            return false
        }
        // 目标不再要求「有样本」。
        // 有歌名时用歌名的来源；没有歌名时用「用户选的媒体源」当兜底目标。
        // 两者都没有时，退回最后见过的可桥接来源 —— 屏幕熄灭后
        // 样本会被清空，但用户刚才在放的歌不该因此切不动。
        val source = MediaBridgePolicy.controlTargetFor(
            sample.source,
            controlTarget.ifEmpty { lastBridgeableSource },
        )
        if (!MediaBridgePolicy.acceptsControl(source)) {
            // 目标不能桥接（空 / 收音机 / USB / 系统多媒体）→ 不发，
            // 宁可不动也不碰原车音源（本文件顶部的红线）。
            // 蓝牙音乐能桥接（见 [MediaBridgePolicy.isBridgeable]），按键会转给它。
            Logx.i(
                LogTags.MEDIA, "OEM 方控回调：没有可桥接的目标，忽略",
                "action" to action, "target" to source, "origin" to origin.name,
                "sampleSource" to sample.source, "controlTarget" to controlTarget,
            )
            return false
        }
        callbackCount++
        lastCallback = action
        Logx.i(
            LogTags.MEDIA, "OEM 方控回调",
            "action" to action, "source" to source, "origin" to origin.name,
        )
        val session = generation
        main.post {
            // 目标没变才发 —— 老实现校验的是 `source == sample.source`，
            // 现在目标是「歌名来源 **或** 兜底目标」，所以要按**新口径**重算一次，
            // 防止「已经切走的会话 / 已经改掉的媒体源」被旧回调误伤。
            //
            // 重算必须和上面**完全同一个表达式**（含 lastBridgeableSource 兜底）。
            // 之前这里漏了兜底：样本和 controlTarget 都为空、只有 lastBridgeableSource
            // 有值时，上面算出 luna 并通过了 acceptsControl / callbackCount++，
            // 到了这里却重算成 ""，命令被静默丢掉（BUG-20261204-01）。
            val currentTarget = MediaBridgePolicy.controlTargetFor(
                sample.source,
                controlTarget.ifEmpty { lastBridgeableSource },
            )
            if (running && session == generation && source == currentTarget) {
                // 目标此刻还活着吗？—— 决定「没有会话时能不能拉起播放器」。
                // `sample` 是原车拿到的**当前**样本；目标已经切走 / 已经死掉时它是别的来源（或空）。
                val alive = sample.available && sample.source == source
                commands?.send(action, source, origin, alive)
                changed?.invoke()
            } else {
                // 丢弃也要留痕：否则「回调计数涨了、命令没下发」在日志里是个黑洞。
                Logx.i(
                    LogTags.MEDIA, "OEM 方控回调：目标已变化，丢弃",
                    "action" to action, "source" to source, "currentTarget" to currentTarget,
                    "sampleSource" to sample.source, "controlTarget" to controlTarget,
                    "lastBridgeable" to lastBridgeableSource,
                    "running" to running, "sameSession" to (session == generation),
                )
            }
        }
        return true
    }

    /** 更新收藏 / 播放模式缓存，供小咔查询（主线程/任意线程均可调用）。 */
    fun updateActionState(
        supportCollect: Boolean,
        collected: Boolean,
        supportLoopMode: Boolean,
        loopMode: Int,
    ) {
        val next = ActionState(
            supportCollect = supportCollect,
            collected = collected,
            supportLoopMode = supportLoopMode,
            loopMode = loopMode.coerceIn(0, 2),
        )
        if (next == actionState) return
        actionState = next
        if (!running || !registered || api == null || token == null || wirePlayback == null) return
        val session = generation
        worker.execute {
            if (!running || session != generation || !registered || api == null || token == null) return@execute
            runCatching {
                playbackAccepted = (invoke("updateMusicPlaybackState", token, wirePlayback) as? Boolean) == true
            }
        }
    }

    private fun handleFocusChanged(owner: String?) {
        val selfPkg = context?.packageName
        if (!owner.isNullOrBlank() && owner != selfPkg) {
            Logx.i(LogTags.MEDIA, "OEM 媒体桥：焦点被其他音源接管", "owner" to owner)
            claimTarget = ""
            playClaimed = false
            if (MediaBridgePolicy.isForeignFocusOwner(owner)) {
                worker.execute {
                    if (running && registered) {
                        Logx.i(LogTags.MEDIA, "OEM 媒体桥：原车自带音源接管焦点，主动注销让出方控", "owner" to owner)
                        release()
                        reason = "车机自带音源使用中，已让出方控"
                        notifyChanged()
                    }
                }
            }
        }
    }

    private fun dispatchLoopMode(loopMode: Int): Boolean {
        if (!running || nativeSourcePlaying) return false
        val source = MediaBridgePolicy.controlTargetFor(
            sample.source,
            controlTarget.ifEmpty { lastBridgeableSource },
        )
        if (!MediaBridgePolicy.acceptsControl(source)) return false
        callbackCount++
        lastCallback = "loopMode:$loopMode"
        Logx.i(LogTags.MEDIA, "OEM 播放模式回调", "loopMode" to loopMode, "source" to source)
        val session = generation
        main.post {
            if (running && session == generation) {
                commands?.setLoopMode(loopMode, source)
                changed?.invoke()
            }
        }
        return true
    }

    private fun dispatchFavorite(favorited: Boolean): Boolean {
        if (!running || nativeSourcePlaying) return false
        val source = MediaBridgePolicy.controlTargetFor(
            sample.source,
            controlTarget.ifEmpty { lastBridgeableSource },
        )
        callbackCount++
        lastCallback = "collect:$favorited"
        Logx.i(LogTags.MEDIA, "OEM 收藏回调", "favorited" to favorited, "source" to source)
        val session = generation
        main.post {
            if (running && session == generation) {
                commands?.setFavorite(favorited, source)
                changed?.invoke()
            }
        }
        return true
    }

    /** 直通 AIDL `ecarx.xsf.mediacenter.IMusicPlaybackInfo` Binder（完整 29 项事务，绕开旧包装类）。 */
    private fun createAidlPlaybackBinder(session: Int): Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(AIDL_PLAYBACK_INTERFACE)
                return true
            }
            if (code !in 1..29) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(AIDL_PLAYBACK_INTERFACE)
            val active = session == generation
            val s = if (active) sample else Sample.EMPTY
            val a = if (active) actionState else ActionState.EMPTY
            reply?.writeNoException()
            when (code) {
                1 -> { // getLaunchIntent
                    val pi = s.launch
                    if (pi != null) {
                        reply?.writeInt(1)
                        pi.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                    } else {
                        reply?.writeInt(0)
                    }
                }
                2 -> reply?.writeString(s.title)
                3 -> reply?.writeString(s.artist)
                4 -> reply?.writeString(s.album)
                5, 6, 12, 14, 24, 25, 26 -> reply?.writeString("")
                7 -> reply?.writeLong(s.duration)
                8 -> reply?.writeInt(0)
                9 -> reply?.writeInt(ONLINE)
                10, 13, 15, 17 -> reply?.writeInt(0) // Uri = null
                11 -> reply?.writeInt(MediaBridgePolicy.wirePlayback(s.playing))
                16 -> { // getArtwork
                    val uri = artworkUri(s.artwork)
                    reply?.writeInt(1)
                    uri.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                }
                18 -> reply?.writeInt(a.loopMode)
                19 -> reply?.writeInt(0)
                20 -> reply?.writeInt(if (a.supportCollect) 1 else 0)
                21 -> reply?.writeInt(if (a.collected) 1 else 0)
                22, 23 -> reply?.writeInt(0) // download not supported
                27 -> reply?.writeString(s.source)
                28 -> reply?.writeInt(if (a.supportLoopMode) 1 else 0)
                29 -> reply?.writeInt(1) // isSupportVrCtrlPlayStatus
            }
            return true
        }
    }

    /** 直通 AIDL `ecarx.xsf.mediacenter.IMusicClient` Binder（完整 26 项事务，含 onReplay/onExit/onCollect）。 */
    private fun createAidlClientBinder(session: Int, playbackBinder: IBinder): Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(AIDL_CLIENT_INTERFACE)
                return true
            }
            if (code !in 1..26) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(AIDL_CLIENT_INTERFACE)
            val active = session == generation
            when (code) {
                1 -> {
                    val ok = active && dispatch("play")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                2 -> {
                    val ok = active && dispatch("pause")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                3 -> {
                    val ok = active && dispatch("next")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                4 -> {
                    val ok = active && dispatch("previous")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                5 -> {
                    val ok = active && dispatch("forward")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                6 -> {
                    val ok = active && dispatch("rewind")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                7 -> {
                    val mode = data.readInt()
                    val ok = active && dispatchLoopMode(mode)
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                8 -> {
                    val src = data.readInt()
                    val ok = active && src == ONLINE && dispatch("play", MediaKeyPolicy.Origin.SOURCE_SELECTED)
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                10 -> {
                    reply?.writeNoException()
                    reply?.writeStrongBinder(if (active) playbackBinder else null)
                }
                11 -> {
                    reply?.writeNoException()
                    reply?.writeIntArray(intArrayOf(ONLINE))
                }
                12 -> {
                    val src = if (active && (sample.available || registered)) ONLINE else -1
                    reply?.writeNoException(); reply?.writeInt(src)
                }
                13 -> {
                    val pos = if (active) sample.position else 0L
                    reply?.writeNoException(); reply?.writeLong(pos)
                }
                14 -> {
                    reply?.writeNoException()
                    reply?.writeTypedList(emptyList<Parcelable>())
                }
                15 -> {
                    data.readInt() // type
                    val fav = data.readInt() != 0
                    val ok = active && dispatchFavorite(fav)
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                18 -> {
                    val ok = active && dispatch("replay")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                25 -> {
                    val owner = data.readString()
                    if (active) handleFocusChanged(owner)
                    reply?.writeNoException()
                }
                26 -> {
                    val ok = active && dispatch("stop")
                    reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
                }
                else -> {
                    reply?.writeNoException()
                    reply?.writeInt(0)
                }
            }
            return true
        }
    }

    // ---------------------------------------------------------------- 收尾

    private fun release() {
        try {
            if (api != null && token != null) invoke("unregister", token)
        } catch (e: Exception) {
            Logx.d(LogTags.MEDIA, "OEM 媒体桥注销失败（忽略）", "err" to root(e).javaClass.simpleName)
        } catch (e: LinkageError) {
            Logx.d(LogTags.MEDIA, "OEM 媒体桥注销失败（忽略）", "err" to root(e).javaClass.simpleName)
        }
        token = null
        registered = false
        playbackAccepted = false
        playClaimed = false
        claimTarget = ""
        lastSource = ""
        lastTrack = ""
        lastPlaying = false
    }

    private fun notifyChanged() {
        val cb = changed ?: return
        main.post { cb() }
    }

    // ---------------------------------------------------------------- 反射小工具

    /**
     * 按「方法名 + 参数个数 + 参数类型」在 [apiType] 上找方法并调用。
     *
     * 为什么不用 `getMethod` 固定签名：不同 IP753 固件的 `IMediaCenterSvc` 参数顺序 /
     * 数组类型有出入，UNI 用这套模糊匹配活得很好。基本类型的装箱要单独放过
     * （反射拿到的是 `int.class`，传进来的是 `Integer`）。
     */
    private fun invoke(name: String, vararg args: Any?): Any? {
        val type = apiType ?: throw NoSuchMethodException(name)
        for (method in type.methods) {
            if (method.name != name || method.parameterTypes.size != args.size) continue
            val types = method.parameterTypes
            var match = true
            for (i in types.indices) {
                val arg = args[i] ?: continue
                if (types[i] == Int::class.javaPrimitiveType && arg is Int) continue
                if (types[i] == Long::class.javaPrimitiveType && arg is Long) continue
                if (!types[i].isInstance(arg)) {
                    match = false
                    break
                }
            }
            if (match) return method.invoke(api, *args)
        }
        throw NoSuchMethodException(name)
    }

    /**
     * 给原车的封面 Uri。
     *
     * 没有图时给 **`Uri.parse("")`**（空 Uri）而不是 null ——
     * 与原车 `MediaCenterHelper.D()` 的口径一致。
     */
    private fun artworkUri(value: String): Uri =
        if (value.isEmpty()) Uri.parse("") else Uri.parse(value)

    /** 反射调用的返回值兜底（代理方法必须返回一个合法值，否则原车侧会 NPE）。 */
    private fun defaultValue(type: Class<*>): Any? = when {
        type == Boolean::class.javaPrimitiveType -> false
        type == Int::class.javaPrimitiveType -> 0
        type == Long::class.javaPrimitiveType -> 0L
        type == Float::class.javaPrimitiveType -> 0f
        type == Double::class.javaPrimitiveType -> 0.0
        else -> null
    }

    /** 代理的 Object 方法（原车偶尔会拿它做 map key / 判重）。 */
    private fun objectMethod(proxy: Any, method: Method, args: Array<Any?>?): Any? = when (method.name) {
        "hashCode" -> System.identityHashCode(proxy)
        "equals" -> args != null && args.isNotEmpty() && proxy === args[0]
        "toString" -> "CarDesk official media client"
        else -> null
    }

    private fun root(t: Throwable): Throwable {
        var e = t
        while (e.cause != null && e.cause !== e) e = e.cause!!
        return e
    }

    /**
     * 给原车看的**不可变**采样（一次采样 = 一个快照，读到一半不会被改）。
     *
     * 只接受能桥接的来源（[MediaBridgePolicy.isBridgeable]）：三方在线播放器 + 系统蓝牙音乐。
     * 其它来源（收音机 / USB / 系统多媒体）一律 [EMPTY] —— 我们不冒充它们的 owner。
     *
     * 蓝牙音乐也进这里，是因为车机上它没有自己的 MediaCenter 客户端：仪表看不到它，
     * 方控也落不到它身上；桌面是唯一在读它会话的地方，由我们转报成在线音乐源。
     */
    private data class Sample(
        val available: Boolean,
        val playing: Boolean,
        val source: String,
        val title: String,
        val artist: String,
        val album: String,
        val position: Long,
        val duration: Long,
        val launch: PendingIntent?,
        /**
         * 给仪表的封面 Uri 字符串（**空串 = 没有图**）。
         *
         * 原车 SDK 里 `IMediaInfo#getArtwork()` 返回 `android.net.Uri`，
         * 以前我们没实现这个 getter → `defaultValue()` → **null** →
         * 仪表上只有歌名和歌手、没有图片。
         */
        val artwork: String,
        /** 这首歌的 key（来源 + 歌名 + 歌手）：用来判断迟到的封面是不是这一首的。 */
        val songKey: String,
    ) {
        companion object {
            val EMPTY = Sample(false, false, "", "", "", "", 0L, 0L, null, "", "")

            fun from(context: Context?, controller: MediaController?): Sample {
                val ctx = context ?: return EMPTY
                val c = controller ?: return EMPTY
                val pkg = c.packageName
                if (!MediaBridgePolicy.isBridgeable(pkg)) return EMPTY
                // 蓝牙音乐没有自己的桌面入口：`getLaunchIntentForPackage("com.android.bluetooth")`
                // 会翻出系统蓝牙设置页，原车点「打开来源」时跳到设置里很怪 —— 只给三方播放器。
                val launch = if (MediaBridgePolicy.isEligible(pkg)) launchIntentFor(ctx, pkg) else null
                return runCatching {
                    val meta = c.metadata
                    val state = c.playbackState
                    val title = text(meta, MediaMetadata.METADATA_KEY_TITLE)
                    val artist = text(meta, MediaMetadata.METADATA_KEY_ARTIST)
                    Sample(
                        available = state != null,
                        playing = state?.state == PlaybackState.STATE_PLAYING,
                        source = pkg,
                        title = title,
                        artist = artist,
                        album = text(meta, MediaMetadata.METADATA_KEY_ALBUM),
                        position = maxOf(0L, state?.position ?: 0L),
                        duration = maxOf(0L, meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L),
                        launch = launch,
                        // 封面：**与原车同一套口径**从会话 metadata 取
                        artwork = artworkFromMeta(meta),
                        songKey = BridgeArtwork.songKey(pkg, title, artist),
                    )
                }.getOrElse {
                    // 采样失败不能把桥打挂：退回 EMPTY，下一 tick 再来
                    EMPTY
                }
            }

            private fun text(meta: MediaMetadata?, key: String): String =
                meta?.getString(key).orEmpty()

            /**
             * 从会话 metadata 里取封面 Uri。
             *
             * **与原车 `MediaCenterHelper.D(MediaMetadataCompat, String)` 完全同一套口径**
             * （反编译自 `carmedia/MultiMedia.apk`）：
             *
             * ```
             * DISPLAY_ICON_URI → ART_URI → ALBUM_ART_URI
             * ```
             *
             * 其中 `ART_URI` 若是**本地裸路径**：
             * 原车的口径是「文件存在就 `Uri.fromFile(file)`，否则原样 `Uri.parse`」。
             * 这里照抄（本地路径文件不存在时当没有图 —— 给了也读不出来）。
             */
            private fun artworkFromMeta(meta: MediaMetadata?): String {
                val candidate = BridgeArtwork.pickUri(
                    mapOf(
                        MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI to
                            meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI),
                        MediaMetadata.METADATA_KEY_ART_URI to
                            meta?.getString(MediaMetadata.METADATA_KEY_ART_URI),
                        MediaMetadata.METADATA_KEY_ALBUM_ART_URI to
                            meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
                    ),
                )
                if (!BridgeArtwork.isLocalPath(candidate)) {
                    return BridgeArtwork.resolveUri(candidate, false)
                }
                val exists = runCatching { File(candidate).exists() }.getOrDefault(false)
                return BridgeArtwork.resolveUri(candidate, exists)
            }
        }
    }
}
