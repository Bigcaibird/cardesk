package com.cardesk.launcher.core.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 小咔语音 → 原车 MediaCenter 的「音乐意图观察者」桥。
 *
 * ## 链路（反编译 + AVD 实测确认）
 *
 * 小咔语音解析出「放首歌 / 播放我喜欢 / 上一首」之后**不直接碰音乐 App**，
 * 而是把意图交给 `ecarx.xsf.mediacenter`：
 *
 * | 语音 | 小咔调用（内部 API） | MediaCenter 内部分发 |
 * |---|---|---|
 * | 播放某首歌/歌手 | `handlePlayMusic(QMusicResult)` | `VRControlMusicManager.f()` |
 * | 搜索 | `handleSearchMusic(QMusicResult)` | `VRControlMusicManager.g()` |
 * | 打开/退出音乐 | `handleCtrlApp(6, 0/3)` | `VRControlMusicManager.b()` |
 * | 暂停/继续/上一首/下一首 | `playCtrlPause/Play/Previous/Next` | 当前顶层媒体客户端（方控同路） |
 *
 * 前三条在原包里被硬编码路由给爱趣听（WeCarFlow）。原车 mediacenter 支持
 * 「第三方音乐 App 声明接管的音源类型」（`IMediaCenterSvc` txn 23
 * `declareMusicCtrlCapability(int[], IMusicIntentObserver)`），但 -2/6 的硬编码
 * 分支根本不会走到声明表 —— 所以配套的 mediacenter 补丁（v1d）先在声明表里找，
 * 没人声明时才回落爱趣听。
 *
 * 本对象就是那个「声明了 {-2, 6} 的第三方观察者」：
 * - txn 1 `k(r.d)`：搜索意图；
 * - txn 2 `n(r.d)`：播放意图（`targetPlayType` 1=我喜欢 2=推荐 其它=按关键词）；
 * - txn 3 `l(int)`：控制命令（0=播放 1=上一首 2=下一首 3=退出，与 MediaOnOff 同源）。
 *
 * 拿到意图后交给 [Sink]（桌面侧转成 QQ 广播 / 会话传输），本对象不直接碰音乐 App。
 *
 * ## 硬约束
 *
 * 1. **观察者回调跑在 mediacenter 的 Binder 线程**：只做 Parcel 解析 + 投递，
 *    立刻回包；真正的动作在桌面主线程做，别在 Binder 线程里等任何东西。
 * 2. **声明跟着 mediacenter 进程走**：它重启后声明表清空，必须重绑 + 重声明
 *    （否则语音又回落到爱趣听）。
 * 3. mediacenter 不可用（没装/没起/未打补丁）时全部静默降级 —— 声明失败不影响其它功能。
 */
object VoiceMediaBridge {

    /** 语音音乐意图（对应 mediacenter 的 `r.d` / QMusicResult Parcelable）。 */
    data class Query(
        /** 字段含义见 mediacenter `r.d.toString()`：`QMusicResult{operation=…}`。 */
        val operation: Int,
        val rawText: String,
        val song: String,
        val artist: String,
        val album: String,
        /** 音源类型：-2=默认在线，6=在线音乐，8=电台/新闻。 */
        val sourceType: Int,
        /** 1=播放我喜欢，2=推荐，其它=-1/0 按关键词搜索播放。 */
        val targetPlayType: Int,
        /** categoryStr（电台/新闻分类，音乐场景一般为空）。 */
        val category: String,
    ) {
        /**
         * 给 QQ 搜索用的关键词。
         *
         * 「周杰伦 晴天」这种「歌手 + 歌名」的组合命中率最高；
         * 只有歌手 / 只有歌名 / 只剩原始文本时按可用字段降级。
         */
        fun keyword(): String {
            val parts = ArrayList<String>(2)
            val a = artist.trim()
            val s = song.trim()
            if (a.isNotEmpty()) parts.add(a)
            if (s.isNotEmpty()) parts.add(s)
            if (parts.isEmpty()) {
                val al = album.trim()
                if (al.isNotEmpty()) parts.add(al)
            }
            if (parts.isEmpty()) {
                val c = category.trim()
                if (c.isNotEmpty()) parts.add(c)
            }
            if (parts.isEmpty()) {
                val raw = rawText.trim()
                if (raw.isNotEmpty() && raw !in GENERIC_PLAY_TEXTS) parts.add(raw)
            }
            return parts.joinToString(" ")
        }

        companion object {
            /** 小咔「打开/播放音乐」等泛指令的 rawText，不应拿去搜歌名。 */
            private val GENERIC_PLAY_TEXTS = setOf(
                "播放音乐", "放首歌", "放歌", "听歌", "听音乐", "打开音乐", "音乐", "来首歌",
            )
        }
    }

    /** 桌面侧落点：把语音意图转成具体播放器动作。 */
    interface Sink {
        fun onSearch(query: Query)
        fun onPlay(query: Query)
        fun onCtrl(cmd: Int)

        /** 语音「收藏」：favorited 为原车期望的目标收藏态。 */
        fun onCollect(favorited: Boolean)
    }

    /** mediacenter 补丁约定的哨兵音源号（据此识别桌面观察者）。 */
    private const val SENTINEL_SOURCE = 4399

    /**
     * 声明接管的音源类型：-2（默认在线音乐）与 6（在线音乐）。
     *
     * 额外带一个哨兵 [SENTINEL_SOURCE]：爱趣听（WeCarFlow）自己也声明了 {-2,6}，
     * 而 mediacenter 补丁派发时「命中首个成功者即返回」，HashMap 顺序下我们会被
     * 爱趣听截走。补丁（v1e）只派发给带哨兵的观察者，没人才回落原车行为。
     */
    private val DECLARED_SOURCES = intArrayOf(-2, 6, SENTINEL_SOURCE)

    private const val SVC_PACKAGE = "ecarx.xsf.mediacenter"
    private const val SVC_CLASS = "ecarx.xsf.mediacenter.MediaCenterService"
    private const val SVC_ACTION = "ecarx.xsf.MEDIA_CENTER_SERVICE"
    private const val DESC_SVC = "ecarx.xsf.mediacenter.IMediaCenterSvc"
    private const val DESC_OBS = "ecarx.xsf.mediacenter.vr.IMusicIntentObserver"
    private const val DESC_CLIENT = "ecarx.xsf.mediacenter.IMusicClient"

    private const val TXN_DECLARE = 23
    private const val TXN_CANCEL = 24

    /** IMediaCenterSvc txn19 `m0(String, IMusicClient)`：注册音乐客户端，回 ClientToken。 */
    private const val TXN_REGISTER_IN_MUSIC = 19

    /** IMediaCenterSvc txn15 `Z(ClientToken, int[])`：声明可收藏的类型。 */
    private const val TXN_DECLARE_COLLECT = 15

    /**
     * 注册收藏客户端用的包名：**空串**。
     *
     * 必须与 legacy SDK 的 `registerMusic` 口径一致（它就是用空串注册的），
     * 这样 mediacenter 的「当前音源包名」(`manager.d.j`) 与我们 token 的包名对齐，
     * 收藏派发时 `VRControlCollectManager.b()` 的包名匹配才会命中我们。
     * 换别的名字会永远匹配不到（收藏落到别家死 token 上）。
     */
    private const val REGISTER_NAME = ""

    /**
     * declareSupportCollectTypes 的调用次数。
     *
     * mediacenter 每次声明只清理**一个**同包名旧 token，而桌面进程重启会在
     * mediacenter 里留下若干死 token（绑定对象已死，被匹配到就 DeadObjectException）。
     * 重复声明若干次把历史遗留逐个剥离，最终只剩本次注册的活 token。
     */
    private const val DECLARE_REPEAT = 8

    /** 音乐类型（对应 VRControlCollectManager 的 type 0 = music）。 */
    private const val COLLECT_TYPE_MUSIC = 0

    /** 重连节流：mediacenter 被 kill 后别立刻打爆它。 */
    private const val RECONNECT_DELAY_MS = 3_000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    @Volatile private var binder: IBinder? = null
    private var appContext: Context? = null
    private var sink: Sink? = null
    private var declared = false

    @Volatile private var collectToken: IBinder? = null
    private var collectDeclared = false

    private val deathRecipient = IBinder.DeathRecipient {
        Logx.w(LogTags.MEDIA, "语音媒体桥：mediacenter 进程退出，准备重连")
        binder = null
        declared = false
        collectToken = null
        collectDeclared = false
        if (running) main.postDelayed({ bind() }, RECONNECT_DELAY_MS)
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!running || service == null) return
            binder = service
            runCatching { service.linkToDeath(deathRecipient, 0) }
            declare(service)
            registerCollect(service)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            declared = false
            collectToken = null
            collectDeclared = false
            if (running) main.postDelayed({ bind() }, RECONNECT_DELAY_MS)
        }
    }

    /** 观察者回调（mediacenter Binder 线程）：解析 → 回包 → 投递主线程。 */
    private val observer = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return when (code) {
                1, 2 -> {
                    data.enforceInterface(DESC_OBS)
                    val present = data.readInt()
                    val query = if (present != 0) readQuery(data, code) else null
                    runCatching {
                        reply?.writeNoException()
                        reply?.writeInt(1)
                    }
                    if (query != null) {
                        val isSearch = code == 1
                        main.post {
                            val s = sink
                            if (isSearch) s?.onSearch(query) else s?.onPlay(query)
                        }
                    }
                    true
                }
                3 -> {
                    data.enforceInterface(DESC_OBS)
                    val cmd = data.readInt()
                    runCatching {
                        reply?.writeNoException()
                        reply?.writeInt(1)
                    }
                    main.post { sink?.onCtrl(cmd) }
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    /**
     * 收藏中继客户端（AIDL `ecarx.xsf.mediacenter.IMusicClient` 的手写实现）。
     *
     * 为什么单开一路：legacy SDK 接口（com.ecarx.sdk.mediacenter.IMusicClient）
     * 没有 onCollect，MusicClientWrapper 对收藏一律打 "old interface not support"
     * 并返回 false；而 VRControlCollectManager 的收藏只会派发给 ClientToken 上的
     * AIDL 客户端。所以这里用 txn19 另注册一个纯 Binder 客户端，仅接管
     * txn15 onCollect，其余方法全部良性默认回复（不声明音源、不抢焦点）。
     */
    private val collectClient = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface(DESC_CLIENT)
            if (code == 15) { // onCollect(int type, boolean z)
                val type = data.readInt()
                val favorited = data.readInt() != 0
                runCatching {
                    reply?.writeNoException()
                    reply?.writeInt(1)
                }
                Logx.i(LogTags.MEDIA, "语音媒体桥：收到收藏回调",
                    "type" to type, "favorited" to favorited)
                main.post { sink?.onCollect(favorited) }
                return true
            }
            runCatching { reply?.writeNoException() }
            when (code) {
                10 -> runCatching { reply?.writeStrongBinder(null) } // getMusicPlaybackInfo
                11 -> runCatching { reply?.writeIntArray(IntArray(0)) } // getMediaSourceTypeList
                12 -> runCatching { reply?.writeInt(0) } // getCurrentSourceType
                13 -> runCatching { reply?.writeLong(0L) } // getCurrentProgress
                14 -> runCatching { reply?.writeTypedList(ArrayList<Parcelable>()) } // getPlaylist
                25 -> Unit // onMediaCenterFocusChanged(void)
                else -> runCatching { reply?.writeInt(0) } // 其余 boolean 型回调回 false
            }
            return true
        }
    }

    /** txn19：以 AIDL IMusicClient（通用 Binder）注册，再对返回的 token 声明可收藏类型。 */
    private fun registerCollect(service: IBinder) {
        val token = runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESC_SVC)
                data.writeString(REGISTER_NAME)
                data.writeStrongBinder(collectClient)
                val transacted = service.transact(TXN_REGISTER_IN_MUSIC, data, reply, 0)
                reply.readException()
                if (transacted) reply.readStrongBinder() else null
            } finally {
                data.recycle()
                reply.recycle()
            }
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "语音媒体桥：注册收藏客户端失败", it)
            null
        }
        if (token == null) {
            collectToken = null
            collectDeclared = false
            return
        }
        collectToken = token
        var ok = false
        repeat(DECLARE_REPEAT) {
            if (declareCollect(service, token)) ok = true
        }
        collectDeclared = ok
        Logx.i(LogTags.MEDIA, "语音媒体桥：收藏客户端注册", "ok" to ok)
    }

    /** txn15 `Z(ClientToken, int[])`：对本客户端 token 声明音乐（0）可收藏。 */
    private fun declareCollect(service: IBinder, token: IBinder): Boolean = runCatching {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESC_SVC)
            data.writeStrongBinder(token)
            data.writeIntArray(intArrayOf(COLLECT_TYPE_MUSIC))
            val transacted = service.transact(TXN_DECLARE_COLLECT, data, reply, 0)
            reply.readException()
            transacted && reply.readInt() != 0
        } finally {
            data.recycle()
            reply.recycle()
        }
    }.getOrElse {
        Logx.w(LogTags.MEDIA, "语音媒体桥：声明可收藏类型失败", it)
        false
    }

    fun isRunning(): Boolean = running

    /** 启动（幂等）：绑 mediacenter 并声明 {-2, 6}。 */
    fun start(context: Context, sink: Sink) {
        if (running) return
        val app = context.applicationContext ?: context
        this.appContext = app
        this.sink = sink
        running = true
        Logx.i(LogTags.MEDIA, "语音媒体桥启动：向 mediacenter 声明音源 {-2,6}")
        bind()
    }

    /** 停止（幂等）：撤声明 + 解绑。 */
    fun stop() {
        if (!running) return
        running = false
        val b = binder
        if (b != null && declared) {
            cancel(b)
            runCatching { b.unlinkToDeath(deathRecipient, 0) }
        }
        binder = null
        declared = false
        collectToken = null
        collectDeclared = false
        val ctx = appContext
        if (ctx != null) runCatching { ctx.unbindService(conn) }
        appContext = null
        sink = null
        main.removeCallbacksAndMessages(null)
        Logx.i(LogTags.MEDIA, "语音媒体桥停止")
    }

    private fun bind() {
        val ctx = appContext ?: return
        if (!running || binder != null) return
        runCatching {
            val intent = Intent(SVC_ACTION)
                .setComponent(ComponentName(SVC_PACKAGE, SVC_CLASS))
            ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.onFailure {
            Logx.w(LogTags.MEDIA, "语音媒体桥：绑定 mediacenter 失败", it)
        }
    }

    /** txn 23：`X(int[], IMusicIntentObserver)` 声明音乐控制能力。 */
    private fun declare(b: IBinder) {
        val ok = runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESC_SVC)
                data.writeIntArray(DECLARED_SOURCES)
                data.writeStrongBinder(observer)
                val transacted = b.transact(TXN_DECLARE, data, reply, 0)
                reply.readException()
                transacted && reply.readInt() != 0
            } finally {
                data.recycle()
                reply.recycle()
            }
        }.getOrElse {
            Logx.w(LogTags.MEDIA, "语音媒体桥：声明失败", it)
            false
        }
        declared = ok
        if (ok) {
            Logx.i(LogTags.MEDIA, "语音媒体桥：声明成功（语音搜索/点播将路由到桌面）")
        } else {
            Logx.w(LogTags.MEDIA, "语音媒体桥：声明被拒绝（mediacenter 未打补丁或不支持）")
        }
    }

    /** txn 24：`u(IMusicIntentObserver)` 撤销声明。 */
    private fun cancel(b: IBinder) {
        runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESC_SVC)
                data.writeStrongBinder(observer)
                b.transact(TXN_CANCEL, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /**
     * 按 mediacenter `r.d.writeToParcel` 的字段顺序手工解析。
     *
     * 不反射 mediacenter 的类：一是没有必要（字段顺序固定），二是绕开
     * 「加载别的包的类」在车机上可能遇到的 ClassLoader 限制。
     * 字段语义对照 `r.d.toString()`：
     * `QMusicResult{operation, rawText, song, weakmatch, sourceType, artist, album, …}`。
     */
    private fun readQuery(data: Parcel, code: Int): Query? = runCatching {
        val operation = data.readInt()
        val rawText = data.readString().orEmpty()
        val song = data.readString().orEmpty()
        data.readString() // weakmatch
        val sourceType = data.readInt()
        val artist = data.readString().orEmpty()
        val album = data.readString().orEmpty()
        data.readString() // author
        data.readString() // composer
        data.readString() // description
        data.readString() // subtitle
        data.readString() // rating
        data.readString() // year
        data.readInt() // albumIndex
        val category = data.readString().orEmpty()
        data.readString() // subCategoryStr
        data.readInt() // mediaType
        data.readString() // mediaId
        data.readString() // mediaCp
        data.readString() // targetType
        data.readInt() // qualityType
        val targetPlayType = data.readInt()
        data.readString() // items
        Query(
            operation = operation,
            rawText = rawText,
            song = song,
            artist = artist,
            album = album,
            sourceType = sourceType,
            targetPlayType = targetPlayType,
            category = category,
        )
    }.getOrElse {
        Logx.w(LogTags.MEDIA, "语音媒体桥：解析 r.d 失败", it, "txn" to code)
        null
    }
}
