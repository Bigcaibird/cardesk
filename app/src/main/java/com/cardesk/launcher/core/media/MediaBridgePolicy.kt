package com.cardesk.launcher.core.media

/**
 * OEM MediaCenter 桥的**准入 / 接线规则**（纯逻辑，无 Android 依赖，可 JVM 单测）。
 *
 * ## 为什么要有这个文件（第八十七轮）
 *
 * 原车（IP753 / Ecarx）的仪表与方向盘方控走的是**私有 MediaCenter Binder**，
 * 不看 Android `MediaSession`。想让「仪表显示的歌」和「方控切歌」作用到我们接管的
 * 三方音乐 App，必须把自己注册成原车的一个「在线音乐源」。
 *
 * 接管范围见 [isBridgeable]：**三方在线播放器** + **系统蓝牙音乐**（A2DP / AVRCP 会话）。
 * 蓝牙音乐在车机上没有独立的 MediaCenter 客户端 —— 仪表既看不到它的歌名，
 * 方控也落不到它身上；桌面是唯一在读它会话的地方，所以由我们转报成在线音乐源
 * （只声明 [ONLINE_SOURCE_TYPE]，**不冒充**原车蓝牙 / 收音机 / USB 的 sourceType）。
 *
 * 红线不变：原车的收音机 / 多媒体 / USB / 车机自带音源有它们自己的 owner ——
 * 去抢那些 sourceType，轻则仪表显示错乱，重则原车功能直接失效（UNI 注释：
 * "Never pose as the original radio/BT/USB owner"）。
 *
 * 把「谁能进、什么时候抢播放权、给原车报什么状态」抽成纯对象，是为了：
 * 1. 能在 JVM 单测里把边界钉死（真车上没有原车 SDK 就没法验）；
 * 2. 反射桥（[OfficialMediaBridge]）只剩「搬砖」，读代码时不用同时理解策略。
 */
object MediaBridgePolicy {

    /** 原车 MediaCenter 的 `sourceType`：在线音乐 = 6（UNI `ONLINE`）。 */
    const val ONLINE_SOURCE_TYPE = 6

    /**
     * 允许接管的包名（**只**三方在线播放器）。
     *
     * 与 [MediaSources] 的 `netease` / `qq` / `soda` 来源一致；`com.tencent.qqmusic` 是手机版，
     * 留在列表里是因为部分车机装的是手机版（UNI 也一并接受）。
     *
     * 第127轮新增 `com.luna.music.car`（**汽水音乐车机版**）：
     * 它也是三方在线播放器，**不进白名单原车就不会把方向盘方控交给我们** ——
     * 与 QQ 音乐车机版同一条红线（只抢三方在线播放器的播放权，
     * 原车收音机 / USB / 系统多媒体一律不碰；蓝牙音乐只转报、不抢 owner，
     * 见 [isBluetoothSource]）。
     *
     * 顺序固定，便于日志与单测断言。
     *
     * 注意：蓝牙音乐**不在这个列表里**（它没有固定包名，也不该被当成三方播放器），
     * 但同样可以桥接 —— 见 [isBluetoothSource] / [isBridgeable]。
     */
    private val ELIGIBLE_PACKAGES = listOf(
        "com.netease.cloudmusic.iot",
        "com.tencent.qqmusiccar",
        "com.tencent.qqmusic",
        "com.luna.music.car",
    )

    /** 允许接管的包名（只读视图）。 */
    fun eligiblePackages(): List<String> = ELIGIBLE_PACKAGES

    /**
     * 已知的系统蓝牙音乐包名（各家 ROM 叫法不同，剩下的靠 [isBluetoothSource] 的特征匹配）。
     */
    private val BLUETOOTH_PACKAGES = listOf(
        "com.android.bluetooth",
        "com.ecarx.btmusic",
        "com.ecarx.bluetooth",
    )

    /**
     * 这个包能不能注册给原车（白名单精确匹配，不用 `contains`：避免误伤别的应用）。
     *
     * 只管**三方在线播放器**；蓝牙音乐走 [isBluetoothSource]，
     * 「能不能桥接」的判断统一用 [isBridgeable]。
     */
    fun isEligible(pkg: String?): Boolean {
        val p = pkg?.trim().orEmpty()
        return p.isNotEmpty() && ELIGIBLE_PACKAGES.contains(p)
    }

    /**
     * 系统蓝牙音乐的会话包名特征（A2DP / AVRCP）。
     *
     * ## 为什么要单独认它
     *
     * 车机上的「蓝牙音乐」不是某个三方 App，而是系统蓝牙栈里的 A2DP 会话：
     * 手机连上车机、手机放歌，车机这边只拿到一条**系统会话**。它的包名随 ROM 不同
     * （`com.android.bluetooth`、`com.ecarx.btmusic` 一类），没有固定白名单可枚举，
     * 所以按特征匹配 —— 与 [MusicModel.isLyricTitleSource]、[MediaSources.labelForPackage]
     * 识别蓝牙的口径保持一致。
     *
     * 为什么它可以被桥接：车机上它**没有**自己的 MediaCenter 客户端，
     * 原车仪表既拿不到它的歌名、方控也落不到它身上；桌面是唯一在读它会话的地方。
     * 我们不声明蓝牙 sourceType（只声明 [ONLINE_SOURCE_TYPE]），只是替它把状态转报上去。
     */
    fun isBluetoothSource(pkg: String?): Boolean {
        val p = pkg?.trim()?.lowercase().orEmpty()
        if (p.isEmpty()) return false
        return BLUETOOTH_PACKAGES.contains(p) ||
            p.contains("bluetooth") ||
            p.contains("btmusic") ||
            p.contains(".bt.") ||
            p.contains("a2dp") ||
            p.contains("avrcp")
    }

    /**
     * 这个包的歌名 / 播放态能不能**转报**给原车仪表（[isEligible] 的超集）。
     *
     * 目前 = 三方在线播放器 + 系统蓝牙音乐。放开蓝牙是因为原车没有蓝牙音乐的
     * MediaCenter owner（见 [isBluetoothSource]）；**收音机 / USB / 系统多媒体仍然不碰**，
     * 它们有自己的 owner，抢过来只会让原车功能失效。
     */
    fun isBridgeable(pkg: String?): Boolean = isEligible(pkg) || isBluetoothSource(pkg)

    /**
     * 这个来源是不是**只转报**（转报歌名/播放态给仪表，但绝不抢播放入口）。
     *
     * ## 为什么蓝牙必须是「只转报」（BUG-20261203-04，2.0.16-preview 4377 真车回归）
     *
     * 上一版把蓝牙音乐纳入了「可接管」范围（[isBridgeable]），于是它跟三方在线播放器
     * 走**同一条** claim 路径：`requestPlay` + `updateCurrentSourceType(ONLINE)`。
     * 这两个调用不是「声明我也想放」，而是**把原车 MediaCenter 的当前音源切到我们身上**
     * （见 [shouldYieldToNative] 里实测的那段：一旦 `requestPlay`，原车就把
     * `mCurrentMusicClient` 与当前包名切到 cardesk）。
     *
     * 蓝牙音乐不是 MediaCenter 的客户端，它只是一条 A2DP 音频通路。当前音源一被切走，
     * 原车就会把这条通路**暂停 / 静音**（AVRCP 直接给手机发 pause）—— 用户看到的就是
     * 「手机刚连上，车里没声音，过一会儿还自己暂停了」。
     *
     * 真车诊断包（4377）里的时间线：
     * - `08:47:37.147` 注册成功即 claim（target=三方在线音乐）→ 手机侧一直是暂停态；
     * - `08:48:09.497` 手机开始放歌（playing=true）；
     * - `08:48:10.034` 播放态 0→1 触发**第二次 claim**（`requestPlay` + `updateCurrentSourceType`）；
     * - `08:48:11.3` 播放位置停止前进（`08:48:17.590` 停滞检测 stallMs≈6.3s 反推）；
     * - `08:48:15.904` 会话状态翻成 `playing=false` —— 用户不按播放就一直没声。
     *
     * 所以蓝牙**只能转报**：注册（拿方控）+ `updatePlaylist` / `updateMusicPlaybackState`
     * / `updateCurrentProgress`（喂仪表）都照旧，唯独不 `requestPlay`、不
     * `updateCurrentSourceType` —— 不碰原车的当前音源，就不会动手机那条音频通路。
     */
    fun isRelayOnly(pkg: String?): Boolean = isBluetoothSource(pkg)

    /**
     * 要不要向原车「抢占播放权」（`requestPlay` + `updateCurrentSourceType`）。
     *
     * 口径与 UNI 一致：**只有真的开始播放、且是刚刚开始播 / 换了来源**时才抢。
     * 为什么要收紧：
     * - 每 200ms 一 tick 都抢一次会把原车的播放权来回甩；
     * - 暂停状态下抢播放权，原车可能据此把「当前音频源」切到我们身上，
     *   于是用户看到的仪表来源变成「在线音乐」，但他其实在听收音机。
     *
     * @param playing 下一刻采样到的播放态
     * @param stateChanged 播放态与上一次采样相比变了（`playing != lastPlaying`）
     * @param sourceChanged 来源包名与上一次采样相比变了
     * @param source 下一刻采样到的来源包名（**蓝牙要排除**，见 [isRelayOnly]）
     */
    fun shouldAcquire(
        playing: Boolean,
        stateChanged: Boolean,
        sourceChanged: Boolean,
        source: String? = null,
    ): Boolean = !isRelayOnly(source) && playing && (stateChanged || sourceChanged)

    /**
     * 原车 `IMusicPlaybackInfo.getPlaybackStatus` 的取值：**1 = 播放中，0 = 非播放**。
     *
     * 这是原车 SDK 的协议常量（不是布尔），`publish()` 里直接喂给 `updateMusicPlaybackState`。
     * 单独抽出来是为了在单测里把「暂停必须上报 0」这件事钉住 ——
     * 如果这里偷懒返回 -1 / 不更新，仪表上的播放图标就会一直亮着。
     */
    fun wirePlayback(playing: Boolean): Int = if (playing) 1 else 0

    /**
     * 原车媒体桥的**来源合并**结果（第126轮）。
     */
    enum class BridgeSource {
        /** 用会话来源。 */
        SESSION,

        /** 用广播来源（QQ 音乐那种没有可用会话的）。 */
        BROADCAST,

        /** 都没有 → 不给原车任何来源。 */
        NONE,
    }

    /**
     * 会话与广播两个来源里，谁喂给原车（纯逻辑，可单测）。
     *
     * ## 为什么第126轮起桥有了两个来源
     *
     * - **会话**：网易云 / QQ 音乐手机版这种正常发布会话的；
     * - **广播**：QQ 音乐车机版这种**不发布可用会话**的 ——
     *   第126轮在模拟器上装了真包，`dumpsys media_session` 实测
     *   `metadata: null` + `state=0` + 没有 `setCallback`，
     *   它只能靠自己的三方广播把曲目告诉我们（[QqBroadcast]）。
     *
     * ## 规则：**会话优先**
     *
     * - 真的有别的 App 接管了会话 → 广播那份**让位**
     *   （否则仪表上会一直挂着上一首 QQ 音乐的歌）；
     * - 没有会话 → 才用广播那份 ——
     *   不然桥拿不到样本 → 不注册到原车 → 原车不把**方向盘方控**交给我们
     *   （真车现象：方控按下去还是在控制爱趣听）。
     */
    fun pickSource(sessionAvailable: Boolean, broadcastAvailable: Boolean): BridgeSource = when {
        sessionAvailable -> BridgeSource.SESSION
        broadcastAvailable -> BridgeSource.BROADCAST
        else -> BridgeSource.NONE
    }

    // ---------------------------------------------------------------- 第128轮：解耦「方控」与「歌名」

    /**
     * 要不要现在就去原车媒体中心**注册**（第128轮，纯逻辑，可单测）。
     *
     * ## 第128轮修的真 bug
     *
     * 老实现里注册的前提是「**有样本**（拿到歌名了）」：
     *
     * ```kotlin
     * private fun register() {
     *     if (!running || !sample.available || registered || api == null) return
     * ```
     *
     * 真车诊断包（1.0.1130 / 4226）实测：
     *
     * ```
     * bridge.bound: true          <- 原车服务**连上了**
     * bridge.registered: false    <- 但注册**一次都没成功**
     * bridge.reason: 正在连接原车媒体中心
     * bridge.callbackCount: 0     <- 原车一次方控回调都没给过我们
     * ```
     *
     * `reason` 停在「正在连接原车媒体中心」说明：`registerMusic()` 这个
     * 原车 API **根本没被调用过**（调用过的话 reason 会变成
     * 「原车媒体注册未返回令牌」或某个异常名）。
     * 卡住它的就是 `!sample.available` —— 而 QQ 音乐车机版
     * **不发布会话**，歌名只能靠它的三方广播，拿不到就永远注册不上。
     *
     * ## 现在的规则
     *
     * **有没有歌名与能不能注册是两件事**：
     * - 注册 = 「我是一个在线音乐源」，原车因此把**方向盘方控**交给我们；
     * - 歌名 = 「我在放什么」，只影响仪表显示与桌面卡片。
     *
     * 把两者解耦之后，**即使还没拿到歌名也能先注册上**，
     * 方控回调就能进来，命令可以直接发给 QQ 音乐
     * （`qqmusiccar://?action=20&m0=N`），**根本不需要先知道歌名**。
     *
     * 抢播放权（`requestPlay` + `updateCurrentSourceType`）**仍然要求样本**，
     * 原车的收音机 / USB / 多媒体一律不碰；蓝牙音乐由我们转报（见 [isBridgeable]）。
     */
    fun shouldRegister(
        running: Boolean,
        apiReady: Boolean,
        registered: Boolean,
        nativeSourcePlaying: Boolean = false,
    ): Boolean = running && apiReady && !registered && !nativeSourcePlaying

    /**
     * 方控按键要发给谁（第128轮，纯逻辑，可单测）。
     *
     * 优先级：
     * 1. **样本的来源包名**（有歌名时最准 —— 正在放的就是它）；
     * 2. **兜底目标**（用户选的媒体源对应的包名）——
     *    没有歌名时用它（例如 QQ 音乐车机版：只有方控目标，没有歌名）。
     *
     * @param sampleSource 样本来源包名（空 / null = 没有样本）
     * @param fallbackTarget 兜底目标包名（空 / null = 没有）
     */
    fun controlTargetFor(sampleSource: String?, fallbackTarget: String?): String {
        val s = sampleSource?.trim().orEmpty()
        if (s.isNotEmpty()) return s
        return fallbackTarget?.trim().orEmpty()
    }

    /**
     * 这个方控目标**能不能**接我们的命令（第128轮，纯逻辑，可单测）。
     *
     * 只认能桥接的来源（[isBridgeable]：三方在线播放器 + 系统蓝牙音乐）——
     * 原车收音机 / USB / 系统多媒体不碰，目标为空也不认
     * （没有目标就发不出去，总比发给原车音源强）。
     */
    fun acceptsControl(target: String?): Boolean = isBridgeable(target)

    // ---------------------------------------------------------------- 第135轮：主动 claim

    /**
     * 要不要**主动 claim**（`requestPlay` + `updateCurrentSourceType`）——
     * 第135轮，纯逻辑，可单测。
     *
     * ## 为什么需要「主动 claim」
     *
     * 证据来自**对标 App** —— 它是同款车机上跑通的另一个桌面，
     * 用的是同一套原车 MediaCenter SDK（`com.ecarx.sdk.mediacenter`）。
     *
     * 它的 `SessionBridge.setBridgeEnabled(true)` 做的正是：
     *
     * ```
     * registerMediaCenterSource(); start(); refresh(); pushToMediaCenter(true);
     * ```
     *
     * 而 `pushToMediaCenter(true)` 里的 `t.a()` 就是 claim
     * —— 也就是这条路上「**启用即 claim**」。
     *
     * 反过来更直白：`setBridgeEnabled(false)` 的日志原文是
     * 「bridge disabled → MediaCenter unregistered, **OEM source can take over**」
     * —— **不 claim，音源就归原车**。
     *
     * ## 出处要说准（别把它当成「厂商口径」）
     *
     * 对标 App 是**第三方**桌面（平台签名预装）。
     * 反编译产物里 `DesignSettings` / `MusicManager` / `DriveModeController`
     * 这些类都在**同一个 APK 内部**，只是 Java 包前缀与它自己的 `package` 不同；
     * 两个反编译产物的 manifest `package` 也完全一样（其中一个只是加固壳版本）。
     *
     * 所以这里的证据性质是「**另一个第三方桌面在同款车机上就是这么干的**」，
     * 不是「厂商规定的口径」。我们跟它对齐是因为它跑通过；
     * **能不能成，最终看真车复验**。
     *
     * 我们以前只在「有样本**且正在播**」时才 claim（[shouldAcquire]），
     * 于是「**没打开播放器**」时整条链是断的：
     *
     * 1. 没有样本 → 不 claim → 原车认为当前音源还是爱趣听；
     * 2. 原车不把方向盘方控交给我们 → **我们连回调都收不到**
     *    （真车诊断包 4231：`bridge.callbackCount=0`、`bridge.playClaimed=false`）；
     * 3. 按键落进空里 → 原车只好自己把爱趣听拉起来。
     *
     * 这正是用户报的「没打开播放器时方控默认唤起的还是原车爱趣听」。
     *
     * ## 四条前置条件
     *
     * | 条件 | 为什么 |
     * | --- | --- |
     * | 已注册到原车 | 没注册就没有令牌，claim 无从谈起 |
     * | 目标能桥接（三方在线播放器 / 系统蓝牙音乐） | **红线**：原车收音机 / USB / 系统多媒体一律不碰 |
     * | **目标不是「只转报」来源** | 蓝牙音乐只转报（[isRelayOnly]）：claim 会把原车当前音源切走，手机那条 A2DP 通路随即被暂停 —— 用户听到的就是「刚连上没声音，还自己暂停」（BUG-20261203-04） |
     * | 目标不是车机自带音源在放 | 对标 App 的 `SessionBridge.pushToMediaCenter` 遇到 `isNativeSystemMediaSource(pkg)` 直接 skip —— 它那么谨慎，我们照做，别去打断用户正在听的电台 |
     * | 还没 claim 过这个目标 | 只 claim 一次，不跟用户在车机里手动切源来回打架 |
     */
    fun shouldClaim(
        registered: Boolean,
        target: String?,
        claimedTarget: String?,
        nativeSourcePlaying: Boolean,
    ): Boolean = registered &&
        acceptsControl(target) &&
        // 蓝牙只转报，绝不抢播放入口（[isRelayOnly]）。
        !isRelayOnly(target) &&
        target != claimedTarget &&
        !nativeSourcePlaying

    /** 原车 MediaCenter 自身挂的壳会话包名（并非真实播放器，不触发让出）。 */
    private const val MEDIA_CENTER_PACKAGE = "ecarx.xsf.mediacenter"

    /**
     * 是否属于**车机自带音源**（系统多媒体 / 收音机 / 车机自带播放器这类非三方白名单包，
     * 排除 `ecarx.xsf.mediacenter` 自身壳会话与系统蓝牙音乐）。
     *
     * **蓝牙音乐是刻意的例外**（本次修复）：车机上它没有自己的 MediaCenter 客户端，
     * 仪表/方控本来就收不到它；把它算成「车机自带音源」会让桥一看到手机连上就
     * `unregister` 让出方控 —— 用户看到的就是「蓝牙音乐在桌面能放，仪表不显示、切歌没反应」。
     * 现在蓝牙由我们自己转报（[isBridgeable]），仍然不碰收音机 / USB / 系统多媒体。
     */
    fun isNativeSource(pkg: String?): Boolean {
        val p = pkg?.trim().orEmpty()
        if (p.isEmpty() || p == MEDIA_CENTER_PACKAGE) return false
        if (isBluetoothSource(p)) return false
        return !isEligible(p)
    }

    /**
     * 系统里有没有**车机自带音源**（爱趣听一类）正在放（第135轮，纯逻辑，可单测）。
     *
     * 判据：有一个会话处于播放中，而它的包名**不在**三方在线播放器白名单里
     * （系统蓝牙音乐除外 —— 它由我们转报，见 [isBluetoothSource]）。
     *
     * 依据：对标 App 的 `SessionBridge.pushToMediaCenter` 遇到
     * `isNativeSystemMediaSource(pkg)` 直接 skip —— **车机自带音源在放的时候不 claim**。
     * 它是另一个第三方桌面（对标 App），我们照做，别去打断用户正在听的电台。
     *
     * @param playingPackages 处于播放中的会话包名（可以多几个）
     */
    fun hasNativeSourcePlaying(playingPackages: Collection<String>): Boolean =
        playingPackages.any { isNativeSource(it) }

    /**
     * 有没有**我们能桥接的来源**正在出声（第203轮，纯逻辑，可单测）。
     *
     * 用于修正「用户锁了车机自带音源」和「实际在放的是别的来源」打架的情况：
     * 只要当前真正在出声的是三方在线播放器或系统蓝牙音乐，就不该因为一个
     * **偏好锁**而让出方控 —— 那样手机会被暂停、仪表也切不了歌。
     */
    fun hasBridgeablePlaying(playingPackages: Collection<String>): Boolean =
        playingPackages.any { isBridgeable(it) }

    /**
     * 当前是否应向车机自带音源（爱趣听等）**让出**原车 MediaCenter 控制权（主动 `unregister`）。
     *
     * 实测原车 `ecarx.xsf.mediacenter`（`MediaCenterServiceManager`）：
     * - 一旦 cardesk 调用 `requestPlay`，原车就会把 `mCurrentMusicClient` 和当前包名切到 cardesk；
     * - 之后方向盘切歌/播放暂停按键只回调 cardesk，即便返回 `false` 也**不会**回退给爱趣听；
     * - 只有调用 `unregister(token)`，原车才会把 `mCurrentMusicClient` 恢复为默认客户端（爱趣听）并恢复栈顶包名。
     *
     * 任一条件成立即应让出：
     * 1. 有车机自带音源正在出声（[playingPackages] 含非白名单包，系统蓝牙音乐除外）；
     * 2. 当前桌面绑定的会话就是车机自带音源（例如车机自带播放器正在播或刚暂停）；
     * 3. 用户显式锁定了车机自带音源，**且当前没有任何可桥接来源在放**（第203轮收紧）。
     *
     * 第 3 条的 `&&` 很关键：锁只是「优先用哪个 App」的偏好，不是「永远把方控交给它」。
     * 真车诊断包（4381）里默认媒体源=蓝牙，却因为蓝牙/USB 被解析成了车机自带
     * App 的包名而锁上它 → 明明在放蓝牙，桥仍永久让出（registered=false、
     * callbackCount=0）→ 仪表切歌完全没反应。现在只要蓝牙/三方在出声就不让。
     *
     * 蓝牙音乐三条都不算 —— 它由我们转报，让出反而会让仪表彻底没有它
     * （原车没有它的 MediaCenter 客户端）。
     */
    fun shouldYieldToNative(
        playingPackages: Collection<String>,
        activeSessionPkg: String?,
        lockedPkg: String?,
    ): Boolean = hasNativeSourcePlaying(playingPackages) ||
        isNativeSource(activeSessionPkg) ||
        (isNativeSource(lockedPkg) && !hasBridgeablePlaying(playingPackages))

    /**
     * 原车焦点被**别的来源**拿走了没有（`onMediaCenterFocusChanged` 用）。
     *
     * 与 [isNativeSource] 的差别：这里**蓝牙也算「别人」**。
     * 蓝牙音乐平时不走 MediaCenter（所以我们替它转报，见 [isBridgeable]），
     * 但个别 ROM 自带蓝牙客户端、会以 owner 身份抢焦点 —— 那时我们既已不是 owner，
     * 就必须注销让位（[isNativeSource] 为蓝牙留的例外只用来判断「要不要主动让出」，
     * 不能用来判断「焦点还在不在我们手里」）。
     */
    fun isForeignFocusOwner(pkg: String?): Boolean =
        isNativeSource(pkg) || isBluetoothSource(pkg)

    /**
     * 设置页诊断要展示的字段名（顺序即展示顺序）。
     *
     * Lead 会把这些塞进设置页说明与 emu-verify 报告；字段必须来自
     * [OfficialMediaBridge.snapshot]，是 `String -> 基础类型` 的扁平结构。
     */
    fun snapshotKeywords(): List<String> = listOf(
        "registered",
        "playbackAccepted",
        "playClaimed",
        "bound",
        "sourceType",
        "sourceKind",
        "source",
        "controlTarget",
        // 第203轮：样本清空后，方控回退用的最后已知来源。
        "lastBridgeableSource",
        "title",
        // 第134轮：仪表有没有图 —— 真车排障第一眼就要看这两行。
        "artwork",
        "artworkSource",
        // 第135轮：我们主动接管了播放入口没有？接管的是谁？
        "claimTarget",
        "nativeSourcePlaying",
        "callbackCount",
        "lastCallback",
        "reason",
    )

    /** 诊断字段的中文标签（设置页直接显示，避免 UI 层再抄一遍映射）。 */
    fun labelFor(key: String): String = when (key) {
        "registered" -> "已注册到原车媒体中心"
        "playbackAccepted" -> "原车已接受播放信息"
        "playClaimed" -> "已接管播放入口"
        "bound" -> "服务已绑定"
        "sourceType" -> "在线音乐源类型"
        "sourceKind" -> "当前来源类型"
        "source" -> "当前来源包名"
        "controlTarget" -> "兜底方控目标"
        "lastBridgeableSource" -> "最后已知可桥接来源"
        "title" -> "当前歌名"
        "artwork" -> "仪表封面 Uri"
        "artworkSource" -> "封面来源"
        "claimTarget" -> "已接管的播放入口"
        "nativeSourcePlaying" -> "车机自带音源正在放"
        "callbackCount" -> "方控/仪表回调次数"
        "lastCallback" -> "最近一次回调"
        "reason" -> "当前状态说明"
        else -> key
    }
}
