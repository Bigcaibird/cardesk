package com.cardesk.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.cardesk.launcher.core.HomeForeground
import com.cardesk.launcher.core.StartupTrace
import com.cardesk.launcher.core.dock.GlobalDockService
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import com.cardesk.launcher.core.media.MediaKeyPolicy
import com.cardesk.launcher.core.media.MusicController
import com.cardesk.launcher.core.media.NotificationAccess
import com.cardesk.launcher.ui.LaunchSplashView
import com.cardesk.launcher.ui.LauncherView

/** 按下被消费后，UP 在这么久之内也一并吃掉（防止系统把一对键再解释一次）。 */
private const val MEDIA_KEY_CONSUME_MS = 1_500L

/**
 * 唯一的 Activity：承载整个桌面。
 *
 * 作为 HOME 应用被系统拉起（Manifest 里声明了 MAIN/LAUNCHER/HOME），
 * 不主动 finish，返回键交给 [LauncherView] 处理。
 *
 * ## 冷启动：先出画面，再建桌面（第九十三轮）
 *
 * 旧流程是 `LauncherView(this)` 直接在 `onCreate` 里同步构造 —— 车控绑定、
 * 天气/定位、媒体会话、广播注册、整棵树 build() 全压在主线程，
 * 首帧要等这些做完才出。系统 starting window 又是近黑色，
 * 用户看到的就是「车机开机黑屏一段时间才加载到桌面」。
 *
 * 现在的顺序（每一段都有 [StartupTrace] 计时）：
 *
 * 1. `onCreate`：只初始化日志/崩溃兜底/全屏，然后 **`setContentView(启动页)`**；
 * 2. 启动页画出第一帧（`splashFirstFrame`）后，才 `post` 去构造 `LauncherView`；
 * 3. 桌面自己画出第一帧（`launcherFirstFrame`）后，**立刻淡出启动页**
 *    （[SPLASH_FADE_MS]）—— 用户从这一刻起就看到桌面了；
 * 4. 启动页淡完之后才做重活（[startHeavyStartup]）：天气 / 定时刷新 / 导航引导，
 *    再启动媒体、氛围灯、任务调度与权限延迟检查；
 * 5. 最后调 `startDeferredAmapActions()` 拉起画中画承载，并向高德索要区域信息。
 *
 * ## 第191轮：把「重活」整体挪到启动页淡出之后
 *
 * 旧顺序是 `首帧 → 重活 → 淡出启动页`，而重活里全是跨进程调用
 * （车机光感、天气联网、导航广播、媒体会话、氛围灯、AppOps 权限检查），
 * 真机上要 **8.1 秒**（诊断包 11-16 11:17 的冷启动：
 * `launcherReady=10720` → `launchServicesStarted=16054` → `desktopReady=19252`）。
 *
 * 结果是：**桌面 7.6 秒就画好了，用户却要盯启动页盯到 19.2 秒。**
 * 桌面早就绪了，只是被启动页盖着 —— 那是纯粹的观感损失。
 *
 * 现在改成 `首帧 → 淡出 → 重活`：用户在 7.8 秒左右就看到桌面，
 * 数据随后慢慢补齐（天气、歌词、车况本来就是慢慢来的）。
 *
 * 期间 `onResume` / `onNewIntent` / 返回键等回调可能早于桌面就绪，
 * 统一走 [whenLauncherReady] 排队，绝不 NPE。
 */
class MainActivity : Activity() {

    /** 根容器：启动页与桌面都挂在它上面（启动页在上层）。 */
    private var root: FrameLayout? = null

    /** 启动页（桌面首帧后淡出移除）。 */
    private var splash: LaunchSplashView? = null

    /**
     * 主线程 Handler。
     *
     * ## 为什么不能拿视图来 post（第116轮踩过的坑）
     *
     * 启动页淡出那一步以前写的是：
     *
     * ```kotlin
     * (current.parent as? ViewGroup)?.removeView(current)
     * current.post { onDesktopReady() }
     * ```
     *
     * `View.post(Runnable)` 在视图**没有 attach 到窗口**时，
     * 会把 Runnable 塞进这个视图自己的 `HandlerActionQueue`；
     * 而那个队列只在视图**重新 attach 到窗口**时才会被执行
     * （`View.dispatchAttachedToWindow` 里才会 `executeActions`）。
     *
     * 启动页刚被 `removeView` 摘掉 → 已经脱离窗口 → 永远不会重新 attach →
     * **那个 Runnable 永远不会跑**。
     *
     * 后果（用户报「导航页画中画不显示应用」）：
     * `onDesktopReady()` 永不执行 → 第112轮把画中画承载挂在它后面 →
     * 画中画永远停在占位图。而且它**一声不响**：没有异常、没有日志，
     * 只有 `StartupTrace` 里少了 `desktopReady` 一个分段。
     *
     * 用 Activity 自己的主线程 Handler：跟视图的 attach 状态无关，一定跑得到。
     */
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 「桌面完全就绪」这件事是否已经做过（第116轮）。
     *
     * 幂等：启动页淡出的动画 end action 与「没有启动页」的兜底分支
     * 都可能走到 [onDesktopReady]，承载只该做一次。
     */
    private var desktopReadyDone = false

    /**
     * 「重活」是否已经做过（第191轮）。
     *
     * 幂等：启动页淡出正常路径与「没有启动页」的兜底分支都会走到
     * [startHeavyStartup]，天气 / 媒体 / 权限这些只该起一次。
     */
    private var heavyStartupStarted = false

    /**
     * 桌面。第九十三轮改成可空：
     * 启动页先出第一帧，[LauncherView] 是之后才构造的。
     */
    private var launcher: LauncherView? = null

    /**
     * 桌面还没就绪时排队的动作（全局 Dock 带回的 Intent、onResume 里的重排等）。
     *
     * 桌面首帧后由 [runPendingReadyActions] 按顺序执行；每个都用 `runCatching` 包住，
     * 一个失败不影响后面的。
     */
    private val pendingReadyActions = ArrayList<(LauncherView) -> Unit>()

    /**
     * 已经因为「没通知使用权」跳过一次系统设置页。
     *
     * 防止从设置页返回后又跳一次（用户明明点了拒绝）。
     */
    private var notificationGuideShown = false

    private val notificationCheck = Runnable { checkNotificationPermission() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 日志系统要先于一切初始化（后面的每一步埋点都依赖它）
        Logx.init(applicationContext)
        // 启动分段计时从这里开始（total 从进程启动算，不依赖这里）；
        // install 让它能把「上次冷启动」持久化，诊断包 summary.txt 里直接能看。
        StartupTrace.install(applicationContext)
        StartupTrace.mark("onCreate")
        // 崩溃捕获（第七十九轮 P0）：**必须在日志系统之后、其它初始化之前**装上，
        // 否则「一进某个页就崩」时我们自己的文件日志里一条线索都没有。
        installCrashHandler()
        Logx.i(
            LogTags.APP,
            "桌面启动",
            "sdk" to Build.VERSION.SDK_INT,
            "pid" to Process.myPid(),
            "restored" to (savedInstanceState != null),
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        // 第227轮：窗口 format **必须在窗口创建之前**定下来。
        //
        // ## 为什么
        //
        // `SurfaceView` 的 surface 是**跟着窗口 surface 走**的：
        // 窗口 format 一变（`OPAQUE` ⇄ `TRANSLUCENT`），窗口 surface 重建，
        // `SurfaceView` 的 surface 跟着销毁重建 ⇒ 一轮
        // `surfaceDestroyed` → `surfaceCreated` ⇒ 播放器被放掉再起一次
        // ⇒ 视频**从第一帧重新开始**（用户看到的是「开机后视频跳回开头」）。
        //
        // 实测（第227轮验收）：`SurfaceView` 后端下视频壁纸**每次冷启动起播两次**，
        // 两次间隔 652ms，中间系统侧有一条
        // `BufferQueueProducer: [SurfaceView - …] detachBuffer: BufferQueue has no connected producer`。
        //
        // ## 修法
        //
        // 窗口**创建前**就把 format 设好 ⇒ 窗口一次建对 ⇒ **永远不需要改 format**
        // ⇒ 没有 surface 重建 ⇒ 只起播一次。
        // （`setContentView` 之前调用 ⇒ 窗口的 surface 还没分配。）
        applyWindowFormatBeforeCreate()

        // 隐藏 API 豁免：车机的天气 SDK / TBox 都是 ROM 私有类，
        // 没有豁免就反射不到（走的是 targetSdk 29 的口径，我们已对齐）。
        // 只影响本进程，失败也不影响任何功能 —— 见 `core/HiddenApiCompat`。
        com.cardesk.launcher.core.HiddenApiCompat.applyOnStart(applicationContext)

        // 第九十三轮：先只挂启动页。**不要**在这里构造 LauncherView ——
        // 那是整条启动链里最重的一步，必须等启动页画出第一帧之后再做。
        showSplash()

        // 全局 Dock（第八十七轮）：服务本身很轻（只是 ensureStarted），
        // 不占首帧；带动作的 Intent 由 whenLauncherReady 排队到桌面就绪后执行。
        ensureGlobalDockStarted()
        handleGlobalDockIntent(intent)
    }

    // ------------------------------------------------------------------
    // 冷启动分段（第九十三轮）
    // ------------------------------------------------------------------

    /**
     * 第227轮：**窗口创建之前**把窗口 format 定下来。
     *
     * ## 为什么必须提前
     *
     * 桌面窗口的 format 只有两种：
     *
     * - `PixelFormat.OPAQUE`（默认）：视频壁纸走 `TextureView` 时用 ——
     *   帧画进窗口自己的 buffer，窗口不透明即可；
     * - `PixelFormat.TRANSLUCENT`：视频壁纸走 `SurfaceView` 时用 ——
     *   视频是**硬件图层**、压在窗口**之下**，窗口那块区域必须透明才能透出视频。
     *
     * 关键：**format 只能在窗口创建前定**。
     * 窗口建好之后再改 format ⇒ 窗口 surface 重建 ⇒
     * `SurfaceView` 的 surface 跟着销毁重建 ⇒ 播放器被放掉再起一次
     * ⇒ 视频从第一帧重新开始（实测每次冷启动起播两次，间隔 652ms）。
     *
     * 所以这里在 `setContentView` 之前（窗口 surface 还没分配）就把 format 设好，
     * 窗口**一次建对**，后面再也不用改。
     *
     * ## 不透明时什么都不做
     *
     * 窗口默认就是 `OPAQUE`，不需要调 `setFormat` ——
     * 多调一次也可能触发一次无谓的窗口 surface 重建。
     */
    private fun applyWindowFormatBeforeCreate() {
        val prefs = com.cardesk.launcher.core.Prefs(this)
        val target = com.cardesk.launcher.core.VideoWallpaper.targetWindowFormat(
            prefs.videoWallpaper,
            prefs.videoWallpaperEnabled,
            prefs.videoWallpaperBackend,
        )
        if (target != android.graphics.PixelFormat.TRANSLUCENT) {
            // 默认就是 OPAQUE —— 不动窗口，避免多余的 surface 重建。
            Logx.i(
                LogTags.APP,
                "窗口 format：OPAQUE（默认，不动）",
                "backend" to prefs.videoWallpaperBackend,
            )
            return
        }
        runCatching {
            window.setFormat(target)
            // 半透明窗口不能有窗口级的背景色，否则整屏都是那块底色。
            window.setBackgroundDrawable(null)
        }
        Logx.i(
            LogTags.APP,
            "窗口 format：TRANSLUCENT（建窗前定好）",
            "backend" to prefs.videoWallpaperBackend,
        )
    }

    /**
     * 挂上启动页（纯 Canvas 视图，第一帧毫秒级）。
     *
     * 为什么用 `addOnPreDrawListener` 而不是 `postDelayed`：
     * preDraw 是**这一帧真正要画之前**的回调，用它可以精确知道启动页已经上屏；
     * 固定延时在不同车机上快慢不一，快的白等、慢的提前开始卡主线程。
     */
    private fun showSplash() {
        val container = FrameLayout(this)
        val splashView = LaunchSplashView(this)
        // 第二百五十六轮：启动页有日/夜两版，根容器底色跟着走 ——
        // 淡出时如果还有一帧露出来，见到的应该是同一套配色，而不是夜里的深蓝。
        container.setBackgroundColor(LaunchSplashView.backdropColor(splashView.night))
        container.addView(
            splashView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root = container
        splash = splashView
        // 全局 Dock 是**独立窗口**（`CarDesk 全局 Dock`），会盖在启动页上面 ——
        // 实测不抑制时「启动中」的画面底部会露出一条已经就绪的 Dock，像画错了。
        // 启动页淡完再放开（见 [fadeOutSplash]）。
        //
        // 第三百零五轮：让位只让**内容**（预留区生效时窗口还要继续盖住原车导航栏），
        // 所以把启动页的底色一起传下去，底部那条才会跟启动页连成一片。
        GlobalDockService.setSuppressed(true, LaunchSplashView.backdropColor(splashView.night))
        setContentView(container)
        StartupTrace.mark("window")

        container.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    // 还没量出尺寸的 preDraw 不算：继续等下一帧。
                    if (container.width == 0 || container.height == 0) return false
                    container.viewTreeObserver.removeOnPreDrawListener(this)
                    StartupTrace.mark("splashFirstFrame")
                    container.post { createLauncher() }
                    return true
                }
            },
        )
    }

    /**
     * 构造桌面并加入根容器（此刻启动页还在上面盖着，用户看不到它）。
     *
     * `LauncherView` 的构造里仍有 `build()`（整棵 UI 树），会在主线程上跑一会儿；
     * 但此时屏幕上已经有启动页，观感是「启动中」而不是黑屏。
     */
    private fun createLauncher() {
        if (isFinishing || isDestroyed) return
        val container = root ?: return
        val view = LauncherView(this)
        launcher = view
        instance = this
        // 加在最底层：启动页（后加的那个）盖在它上面。
        container.addView(
            view,
            0,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        StartupTrace.mark("launcherCreated")
        // 第218轮：桌面建好 ⇒ 按键增强的执行端可以就绪了
        setupKeyActionExecutor()

        view.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    view.viewTreeObserver.removeOnPreDrawListener(this)
                    StartupTrace.mark("launcherFirstFrame")
                    view.post { onLauncherFirstFrame() }
                    return true
                }
            },
        )
    }

    /**
     * 桌面画出第一帧：现在才做「重活」，然后淡出启动页。
     */
    private fun onLauncherFirstFrame() {
        if (isFinishing || isDestroyed) return
        val view = launcher ?: return
        StartupTrace.mark("launcherReady")

        // 桌面首帧已经上屏 —— 通知桌面自己：画中画承载的兜底看门狗从此刻起算。
        //
        // 第116轮：承载本来只等 `onDesktopReady()`，那条链一旦断掉就静默失效；
        // 这里给桌面一个「我第一帧画出来了」的信号，好让它自己能兜底启动承载。
        runCatching { view.notifyFirstFrame() }
            .onFailure { Logx.w(LogTags.APP, "通知桌面首帧失败", it) }

        // 第191轮：**启动页立刻淡出**，重活挪到淡出**之后**。
        //
        // ## 为什么改这里
        //
        // 旧顺序是：
        //
        // ```
        // 首帧 → startServices() → startLaunchServices() → 淡出启动页
        // ```
        //
        // 而 `startServices()` / `startLaunchServices()` 里全是**跨进程调用**
        // （车机光感通道、天气联网、导航引导广播、媒体会话、氛围灯、
        // AppOps 权限检查）—— 真机（领克 dcy11，Android 9）上这两段加起来
        // **8.1 秒**（诊断包 11-16 11:17 那次冷启动：`launcherReady=10720` →
        // `launchServicesStarted=16054` → `desktopReady=19252`）。
        //
        // 也就是说：**桌面第一帧 7.6 秒就画好了，用户却要盯启动页盯到 19.2 秒。**
        // 桌面早就绪了，只是被启动页盖着。
        //
        // 现在改成：
        //
        // ```
        // 首帧 → 淡出启动页（220ms）→ 重活
        // ```
        //
        // 用户在 7.8 秒左右就看到桌面，重活在**桌面已经可见**之后才做 ——
        // 数据慢慢补齐，但画面不再被人为挡住。
        fadeOutSplash()

        // 桌面就绪前排队下来的动作（全局 Dock Intent 等）。
        runPendingReadyActions()
    }

    /**
     * 启动页淡出**之后**才做的重活（第191轮）。
     *
     * 幂等：重复调用直接返回。
     */
    private fun startHeavyStartup(view: LauncherView) {
        if (heavyStartupStarted) return
        heavyStartupStarted = true
        StartupTrace.mark("heavyBegin")

        // 天气 / 定时刷新 / 导航引导（见 LauncherView.startServices）。
        runCatching { view.startServices() }
            .onFailure { Logx.w(LogTags.APP, "启动桌面服务失败", it) }
        StartupTrace.mark("servicesStarted")

        // 媒体 / 氛围灯 / 任务调度 / 权限延迟检查。
        startLaunchServices(view)
        StartupTrace.mark("launchServicesStarted")
    }

    /**
     * 媒体、氛围灯、任务调度、权限检查这些可以在桌面首帧之后再做。
     *
     * 以前它们都在 `onCreate` 里同步/半同步启动；现在统一收在这里，
     * 延迟检查仍是原来的时间点（从桌面首帧算起，而不是从 `onCreate` 算起）。
     */
    private fun startLaunchServices(view: LauncherView) {
        runCatching {
            com.cardesk.launcher.core.TaskScheduler.scheduleLaunchTasks(
                applicationContext,
                com.cardesk.launcher.core.Prefs(applicationContext),
            )
        }.onFailure { Logx.w(LogTags.TASK, "桌面内任务调度失败", it) }

        runCatching { com.cardesk.launcher.core.media.MusicController.get().retain(applicationContext, "MainActivity") }
            .onFailure { Logx.w(LogTags.MEDIA, "媒体会话启动失败", it) }

        // 仪表歌词投射（第一百三十三轮）：桌面起来了就把投射服务拉起来。
        //
        // ## 为什么放在这里而不是「设置页勾开关时才起」
        //
        // 用户勾一次开关之后，下次开机总得还有词投出去 ——
        // 而设置页是**启动后**才打开的，靠它拉服务意味着「开机不打开设置页 = 永远不投」。
        // 桌面本身是开机就会起来的（HOME 应用），所以这里是最可靠的兜底点。
        //
        // 顺序放在 `MusicController.start` 之后：投射服务从 `MusicController` 取歌词，
        // 媒体会话先起来，第一帧就能拿到歌名而不是「等待播放」。
        //
        // `apply` 内部只在开关开着时才起服务；开关关着时它等于空操作。
        runCatching { com.cardesk.launcher.cluster.ClusterLyricsService.apply(applicationContext) }
            .onFailure { Logx.w(LogTags.CLUSTER, "启动仪表歌词投射失败", it) }

        // 第125轮：**默认媒体源** —— 桌面启动时自动锁定用户在设置里指定的来源。
        //
        // 默认值是「通用音乐」（不锁包、跟随系统当前会话），所以默认状态下
        // 这段**什么都不做**，原来的行为一个字节都不变；
        // 只有用户在设置页显式选了别的来源，才开始自动锁定。
        //
        // 注意只**锁定**，不拉起 App —— 桌面起来自己弹出音乐应用不合适。
        runCatching {
            val prefs = com.cardesk.launcher.core.Prefs(applicationContext)
            val id = prefs.defaultMusicSource
            if (id != com.cardesk.launcher.core.media.MediaSources.GENERIC_ID) {
                view.applyDefaultMediaSource(id)
                // 「当前生效的来源」也跟着走 → 卡片上启动即显示默认源。
                // 用户在卡片上临时切别的，**下次启动仍回到默认源**。
                prefs.musicSource = id
            }
        }.onFailure { Logx.w(LogTags.MEDIA, "默认媒体源应用失败", it) }

        // 第149轮：**启动后唤起默认媒体源 App 并让它播放**（可选，默认关）。
        //
        // ## 和上面那段「只锁定、不拉起」的区别
        //
        // 上面那段是**无条件**的「锁定默认源」—— 桌面起来就知道该听谁的，
        // 但**不打扰用户**（不弹 App）。
        //
        // 这一段是**用户显式打开开关**后才会发生的「拉起 App + 下播放指令」——
        // 属于「开机就直接开始听歌」的需求。
        //
        // 开关默认关：开机弹出一个音乐 App 挺打扰，而且默认源是「通用音乐」时
        // 根本没有对应的 App 可拉（`MediaAppLauncher.shouldLaunch` 会挡住）。
        runCatching {
            val prefs = com.cardesk.launcher.core.Prefs(applicationContext)
            com.cardesk.launcher.core.media.MediaAppLauncher.launchAndPlay(
                context = applicationContext,
                autoLaunchEnabled = prefs.autoLaunchMediaApp,
                sourceId = prefs.defaultMusicSource,
            )
        }.onFailure { Logx.w(LogTags.MEDIA, "启动后唤起媒体 App 失败", it) }

        // 氛围灯（第七十轮）：绑上下文；上次是开着的就把频谱采集拉起来。
        // 第七十一轮接上了真实通道：车机端 AdaptAPI 的
        // `SETTING_FUNC_AMBIENCE_LIGHT_*` 一组设置类功能号
        // （颜色 / 亮度 / 互动效果=音乐律动）。
        runCatching {
            val ambient = com.cardesk.launcher.core.ambient.AmbientLightController
            ambient.attach(applicationContext)
            ambient.setApi(com.cardesk.launcher.core.ambient.AdaptapiAmbientLightApi())
            if (ambient.isEnabled(applicationContext)) ambient.start(applicationContext)
        }.onFailure { Logx.w(LogTags.AMBIENT, "氛围灯启动失败", it) }

        // MainActivity.checkNotificationPermission():1297-1305 —— 没通知使用权就跳系统设置页。
        // 这里延后一点再判：通知监听服务是**异步绑定**的，立刻判会把「还没绑上」误判成「没授权」，
        // 白白把用户弹到系统设置页。
        view.removeCallbacks(notificationCheck)
        view.postDelayed(notificationCheck, NOTIFICATION_CHECK_DELAY_MS)
        // 定位权限（天气要用）。真机上「权限显示已授予但一个位置都拿不到」——
        // 根因是 AppOps 没打开（pm grant 只写 permission grant）。
        // 这里走一次正常授权流程：system app 直接写 AppOps，普通安装走系统弹窗。
        view.postDelayed(locationCheck, LOCATION_CHECK_DELAY_MS)
        // 录音权限（氛围灯频谱要用）。
        //
        // ## 为什么启动时**不弹窗**
        //
        // 弹窗会打断首屏观感，而频谱是「氛围灯」这个可选功能的附属品。
        // 所以启动时只走**不打扰用户**的特权路径（system app 直接开 AppOps）；
        // 系统弹窗留到用户进「氛围灯」设置页时再要 —— 那时用户正要开这个功能，
        // 弹窗最自然（见 `ui/SettingsOverlay.pageAmbient`）。
        view.postDelayed(recordAudioCheck, RECORD_AUDIO_CHECK_DELAY_MS)
        // 恢复上次开着的氛围灯（排在录音权限检查之后 —— 采集要权限）。
        view.removeCallbacks(ambientRestore)
        view.postDelayed(ambientRestore, AMBIENT_RESTORE_DELAY_MS)
    }

    /** 启动页淡出，随后移除自己（桌面已经完整可交互）。 */
    private fun fadeOutSplash() {
        val current = splash
        if (current == null) {
            // 没有启动页（异常路径）也照样做「桌面完全启动后」的动作，
            // 否则画中画永远不会承载。
            GlobalDockService.setSuppressed(false)
            onDesktopReady()
            launcher?.let { startHeavyStartup(it) }
            return
        }
        splash = null
        current.animate()
            .alpha(0f)
            .setDuration(SPLASH_FADE_MS)
            .withEndAction {
                (current.parent as? ViewGroup)?.removeView(current)
                // 第191轮：**启动页真正消失**的时刻 ——
                // 这才是用户「能看到桌面了」的那个点。
                //
                // 以前只能拿 `desktopReady` 近似（它在那之前还夹着 8 秒重活），
                // 数字对不上「用户盯了多久启动页」。
                StartupTrace.mark("splashGone")
                // 启动页已经不在屏幕上，全局 Dock 可以出来了。
                GlobalDockService.setSuppressed(false)
                // 关键：不能写 `current.post { ... }` ——
                // 启动页刚被摘掉，已经脱离窗口，那个 Runnable 永远不会执行
                // （见 [mainHandler] 的注释）。
                mainHandler.post {
                    // 第191轮：重活挪到这里 —— 启动页**已经淡完**，
                    // 桌面完全可见了，才开始做天气 / 媒体 / 权限这些跨进程调用。
                    //
                    // 顺序与旧版一致（服务 → 媒体/氛围灯 → 唤起高德），
                    // 只是整体搬到了启动页淡出之后。
                    launcher?.let { startHeavyStartup(it) }
                    onDesktopReady()
                }
            }
            .start()
    }

    /**
     * 桌面**完全可见**（启动页已淡出）——这时才做「会唤起高德」的动作。
     *
     * 第112轮：画中画承载（= 启动高德 Activity）与「向高德索要区域信息」
     * （那个广播带 `FLAG_INCLUDE_STOPPED_PACKAGES`）以前都在桌面还没画完时做，
     * 结果开机时高德先跳出来、跟桌面首帧抢 CPU。
     * 现在统一推迟到这里。
     *
     * 第116轮：幂等（[desktopReadyDone]）。
     * 这条链的第112轮版本靠「启动页脱离窗口后 post」触发，
     * 那个 Runnable 永远不会执行 —— 画中画因此永远停在占位图。
     * 现在既换了可靠的 post 目标，又加了幂等 + [LauncherView] 侧的兜底看门狗，
     * 三道保险，任何一道单独生效都能把承载启动起来。
     */
    private fun onDesktopReady() {
        if (desktopReadyDone) return
        desktopReadyDone = true
        StartupTrace.mark("desktopReady")
        StartupTrace.summary()
        // 桌面就绪 → 开始「会唤起高德」的动作（画中画承载 + 向高德索要区域信息）。
        //
        // 用 [whenLauncherReady] 而不是 `launcher?`：桌面万一还没造出来，
        // 就先排队等它，别把这个情况悄悄吞掉。
        whenLauncherReady { view ->
            runCatching { view.startDeferredAmapActions() }
                .onFailure { Logx.w(LogTags.APP, "桌面就绪后的动作失败", it) }
        }
        // 桌面已经在的话，把排队里的动作也一并清掉（正常路径此时是空的）。
        //
        // 注意：桌面**不在**时不能清 —— `runPendingReadyActions` 会把队列清空，
        // 而队列里的动作要求桌面存在，清了就等于把动作丢了。
        if (launcher != null) runPendingReadyActions()
    }

    /**
     * 桌面就绪前执行 [action]，就绪后立即执行。
     *
     * 为什么需要：`onCreate` 里可能已经收到 `onNewIntent` 的动作、
     * `onResume` 也可能先于桌面首帧到达 —— 那时 [launcher] 还是 null。
     */
    private fun whenLauncherReady(action: (LauncherView) -> Unit) {
        val view = launcher
        if (view != null) action(view) else pendingReadyActions.add(action)
    }

    private fun runPendingReadyActions() {
        if (pendingReadyActions.isEmpty()) return
        val actions = ArrayList(pendingReadyActions)
        pendingReadyActions.clear()
        for (action in actions) {
            runCatching { action(launcher ?: return@runCatching) }
                .onFailure { Logx.w(LogTags.APP, "启动就绪动作失败", it) }
        }
    }

    // ------------------------------------------------------------------
    // 生命周期 / 输入
    // ------------------------------------------------------------------

    /**
     * 装上**未捕获异常**的兜底（第七十九轮 P0）。
     *
     * ## 为什么必须有
     *
     * 以前本项目**没有**自定义 `UncaughtExceptionHandler`：
     * 未捕获异常走系统默认流程 → FATAL 只进 logcat →
     * 我们导出的诊断包里**只有我们自己的 `Logx` 输出**，崩溃栈一条都没有。
     *
     * 第七十八轮「氛围灯一打开就黑屏、过一会儿闪退」就是这么变成一笔糊涂账的：
     * 诊断包里没有任何异常记录，只能靠代码审查反推。
     *
     * ## 现在
     *
     * 崩溃时先把**线程名 + 完整堆栈**落进文件日志，再交给系统原来的处理流程
     * （系统该弹框还是弹框、该杀进程还是杀进程 —— 我们不改变系统的行为，
     * 只是**在进程消失之前把证据留下来**）。
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = error.stackTraceToString().replace("\n", " <- ")
                Logx.e(
                    LogTags.APP,
                    "未捕获异常（进程即将退出）",
                    error,
                    "thread" to thread.name,
                    "stack" to trace,
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * 录音权限的**静默**检查（不弹窗）。
     *
     * system app 有 `SET_APPOP` 时直接把自己的录音 AppOps 打开；
     * 拿不到也不影响任何功能（真正弹窗的时机在设置页）。
     */
    private val recordAudioCheck = Runnable {
        // 第191轮：AppOps 查询/写入是**跨进程调用**，真机上开机那几秒要几百毫秒到几秒。
        // 放主线程上会卡住启动页淡出动画和桌面首帧 → 挪到后台线程。
        Thread {
            runCatching {
                val granted = com.cardesk.launcher.core.Permissions.hasRecordAudioAppOp(applicationContext)
                if (!granted) {
                    com.cardesk.launcher.core.Permissions.tryGrantRecordAudioAppOps(applicationContext)
                }
                Logx.i(
                    LogTags.AMBIENT,
                    "录音权限检查（不弹窗）",
                    "granted" to granted,
                    "state" to com.cardesk.launcher.core.Permissions.describeRecordAudioState(this@MainActivity),
                )
            }.onFailure { Logx.w(LogTags.AMBIENT, "录音权限检查失败", it) }
        }.apply { name = "cardesk-perm-audio" }.start()
    }

    /**
     * 恢复**上次开着的氛围灯**（第八十五轮新增）。
     *
     * ## 为什么要有这一步
     *
     * 以前 `ambient_enabled` 这个开关只写不读：
     * 没有任何地方在进程启动时把它读回来 ⇒
     * 用户开了氛围灯，桌面一重启（或车机重启），
     * 设置页里的开关**还显示「开」**，但采集与写灯**根本没启动** ——
     * 灯就是再也不亮了，而界面上看不出任何异常。
     *
     * ## 为什么延后一点
     *
     * 排在录音权限检查之后：频谱采集要 `RECORD_AUDIO`，
     * 权限还没到位就起采集只会拿到「不可用」状态。
     */
    private val ambientRestore = Runnable {
        runCatching {
            if (!com.cardesk.launcher.core.ambient.AmbientLightController.isEnabled(applicationContext)) return@runCatching
            Logx.i(LogTags.AMBIENT, "恢复上次开着的氛围灯")
            com.cardesk.launcher.core.ambient.AmbientLightController.syncPolicy(applicationContext)
        }.onFailure { Logx.w(LogTags.AMBIENT, "恢复氛围灯失败", it) }
    }

    /**
     * 申请定位权限（延后一点，别和桌面首帧抢）。
     *
     * ## 第191轮：静默判定挪到后台线程
     *
     * 判定要查 PackageManagerService 和 AppOpsService（**跨进程调用**），
     * 真车开机那几秒系统自己也在忙 —— 这段在主线程上要几百毫秒到几秒。
     *
     * 以前它跑在主线程，而且 `LOCATION_CHECK_DELAY_MS = 3500` 正好卡在
     * 启动页淡出动画（220ms）中间 → 启动页被多压 **3.7 秒**。
     *
     * 现在：静默判定在后台线程做，只有「真的要弹系统授权框」才回主线程
     * （弹框必须在主线程）。
     */
    private val locationCheck = Runnable {
        Thread {
            val granted = runCatching {
                com.cardesk.launcher.core.Permissions.ensureLocationSilently(applicationContext)
            }.getOrDefault(false)
            if (granted) return@Thread
            // 需要系统授权框 → 回主线程弹。
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                runCatching {
                    com.cardesk.launcher.core.Permissions.requestLocationDialog(this@MainActivity)
                }.onFailure { Logx.w(LogTags.WEATHER, "定位权限处理失败", it) }
            }
        }.apply { name = "cardesk-perm-location" }.start()
    }

    /**
     * 第219轮：**存储权限**是否已具备（应用内视频库要读共享存储）。
     *
     * 车机上本包是 uid 1000 系统应用 ⇒ 天然具备；
     * 普通安装（AVD / 侧载）才需要运行时申请。
     */
    fun hasStoragePermission(): Boolean =
        com.cardesk.launcher.core.Permissions.hasStoragePermission(applicationContext)

    /**
     * 第219轮：申请存储权限。
     *
     * 用户批准后 [onRequestPermissionsResult] 会继续把视频选择器打开。
     */
    fun requestStoragePermission() {
        com.cardesk.launcher.core.Permissions.ensureStoragePermission(this)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 第219轮：存储权限批下来了 ⇒ 把**应用内视频选择器**接着打开。
        if (requestCode == com.cardesk.launcher.core.Permissions.REQUEST_STORAGE) {
            val granted = grantResults.isNotEmpty() &&
                grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED }
            Logx.i(
                LogTags.SETTING,
                "存储权限申请结果",
                "granted" to granted,
            )
            if (granted) {
                launcher?.openVideoPicker()
            } else {
                android.widget.Toast.makeText(
                    this,
                    "没有存储权限就列不出视频；可以用「用系统选择器导入」",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
            return
        }
        // 录音权限（频谱采集用）。批下来了就立刻重启采集 ——
        // 采集器停在「缺 RECORD_AUDIO」的死状态里，不重启就永远起不来。
        if (requestCode == com.cardesk.launcher.core.Permissions.REQUEST_RECORD_AUDIO) {
            val granted = grantResults.isNotEmpty() &&
                grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED }
            Logx.i(
                LogTags.AMBIENT,
                "录音权限申请结果",
                "granted" to granted,
                "state" to com.cardesk.launcher.core.Permissions.describeRecordAudioState(this),
            )
            if (granted) {
                runCatching {
                    com.cardesk.launcher.core.ambient.AmbientLightController.restartSpectrum(applicationContext)
                }.onFailure { Logx.w(LogTags.AMBIENT, "录音授权后重启频谱失败", it) }
            }
            return
        }
        if (requestCode != com.cardesk.launcher.core.Permissions.REQUEST_LOCATION) return
        val granted = grantResults.isNotEmpty() &&
            grantResults.any { it == android.content.pm.PackageManager.PERMISSION_GRANTED }
        Logx.i(
            LogTags.WEATHER,
            "定位权限申请结果",
            "granted" to granted,
            "state" to com.cardesk.launcher.core.Permissions.describeLocationState(this),
        )
        // 授权完成后立刻重跑一轮天气取数。
        if (granted) {
            runCatching { launcher?.refreshWeather() }
                .onFailure { Logx.w(LogTags.WEATHER, "定位授权后刷新天气失败", it) }
        }
    }

    /**
     * 第144轮：桌面窗口**回到屏幕上**（`onStart`）。
     *
     * 为什么不能只用 `onResume`/`onPause`：桌面把画中画承载面（`ActivityView`
     * + `VirtualDisplay`）里的高德启动起来时，系统会把焦点抢走 → 桌面走
     * `onPause`，**但桌面窗口还亮在屏幕上**，用户眼前就是桌面。
     * 用焦点口径判「用户眼前是不是桌面」会误判，
     * 于是全局 Dock 的风量键又变回「风量 +1」（第142~143轮真机没生效的原因）。
     *
     * `onStart`/`onStop` 才是「窗口还在不在屏幕上」的口径。
     */
    override fun onStart() {
        super.onStart()
        Logx.i(LogTags.APP, "onStart")
        HomeForeground.isOnScreen = true
        GlobalDockService.onHomeOnScreen(true)
        // 回到前台：恢复视频壁纸与桌面 1Hz UI/轮播/状态栏采样刷新（后台时暂停以节省 CPU/电量）。
        whenLauncherReady { view -> view.onActivityStarted() }
    }

    /**
     * 第144轮：桌面窗口**离开屏幕**（`onStop`）——别的应用全屏盖上来了。
     *
     * 这时全局 Dock 的风量键应当直调车控（风量 +1），不打断当前应用。
     */
    override fun onStop() {
        Logx.i(LogTags.APP, "onStop")
        HomeForeground.isOnScreen = false
        GlobalDockService.onHomeOnScreen(false)
        // 窗口离开屏幕：暂停视频壁纸、1Hz 桌面 UI 刷新、壁纸轮播与状态栏采样（车控后台采样仍保留以触发自动任务）。
        whenLauncherReady { view -> view.onActivityStopped() }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        Logx.i(LogTags.APP, "onResume")
        logTopTasks("onResume")
        hideSystemUi()
        // 从系统「通知使用权」页返回时再判一次：授权成功就不该再跳
        // 从系统「应用权限」页返回时也再判一次定位。
        whenLauncherReady { view ->
            view.removeCallbacks(notificationCheck)
            view.postDelayed(notificationCheck, NOTIFICATION_CHECK_DELAY_MS)
            view.removeCallbacks(locationCheck)
            view.postDelayed(locationCheck, LOCATION_CHECK_DELAY_MS)
            // 授权 / 开关状态可能变了：重算「其它应用的沉浸策略」。
            runCatching { view.syncGlobalDockPolicy() }
                .onFailure { Logx.w(LogTags.DOCK, "同步全局 Dock 策略失败", it) }
        }
        // 全局 Dock（第八十七轮）：桌面在前台 → 全局窗口隐身。
        // 用自家 Activity 的生命周期做前台判定，**不申请** REAL_GET_TASKS
        // （那要多一个系统权限，而且车机上拿不到）。
        GlobalDockService.onHomeForeground(true)
        // 第130轮：画中画黑屏自愈只在**桌面在前台**时做 ——
        // 用户把应用全屏拉出去时，画中画那边的 task 确实不在我们的
        // VirtualDisplay 上了，那时候自愈会把应用抢回画中画。
        HomeForeground.isForeground = true
        // 用户可能刚在系统设置里授了悬浮窗权限（pageDock 引导跳转），
        // 回到桌面时补一次启动；没有开关 / 没授权时 ensureStarted 自己会退。
        ensureGlobalDockStarted()
    }

    /**
     * 第三百零五轮：把当前栈顶任务打进日志（闪屏排查用）。
     *
     * 桌面是 `uid 1000` 系统应用，`getRunningTasks` 在车机上可用；拿不到就只记一条 W，
     * 不影响任何行为。读到的形如 `21:com.autonavi.amapauto/.MainActivity`，
     * 下次有闪屏时的诊断包里就能直接看到「那一刻最上面是谁」。
     */
    private fun logTopTasks(reason: String) {
        runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            @Suppress("DEPRECATION")
            val tasks = am.getRunningTasks(3)
            val top = tasks.joinToString(" | ") { t ->
                val a = t.topActivity
                "${t.id}:${a?.packageName}/${a?.className}"
            }
            Logx.i(
                LogTags.APP,
                "前台任务快照",
                "when" to reason,
                "top" to top,
                "hasFocus" to hasWindowFocus(),
            )
        }.onFailure { Logx.w(LogTags.APP, "前台任务快照失败", it) }
    }

    override fun onPause() {
        Logx.i(LogTags.APP, "onPause")
        // 第三百零五轮：闪屏排查 —— 记下「谁把焦点抢走了」。
        // 实车 m01073 的日志里，切页 / 双指横滑时会出现成对的 onPause→onResume
        // （82ms ~ 1.5s），窗口却一直亮着；光看 onPause 分不清是
        // 画中画承载面抢焦点（第144轮已知）还是别的 App 真的盖上来了。
        logTopTasks("onPause")
        // 画中画冷启动守护：如果正处于承载应用启动搬移期，立刻拦截跳到主屏的 Activity，
        // 避免高德跳板（UsbFillActivity → MainMapActivity）在主屏盖出一帧全屏黑窗。
        com.cardesk.launcher.ui.embed.HostTaskMigration.onHostActivityPaused()
        // 桌面退到后台 → 全局窗口该出来了（别的应用现在是前台）。
        GlobalDockService.onHomeForeground(false)
        // 第130轮：桌面不在前台 → 画中画不做黑屏自愈（别把用户的应用抢回画中画）。
        HomeForeground.isForeground = false
        super.onPause()
    }

    /**
     * `singleTask` 的桌面已经活着时，从全局 Dock / 通知栏带动作拉起来走这里。
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleGlobalDockIntent(intent)
    }

    /**
     * 把 [EXTRA_ACTION] 转给 [LauncherView.handleGlobalDockAction]。
     *
     * 为什么要 `post`：`onNewIntent` 可能在 `onPause→onResume` 之前到达，
     * 那时抽屉 / 空调浮层的容器状态还没稳；排到消息队列末尾保证
     * 「桌面已经在前台且完成一帧」后再动页面，动画才不会跳。
     *
     * 第九十三轮：桌面可能还没构造（启动页阶段），此时先排队，首帧后执行。
     */
    private fun handleGlobalDockIntent(intent: Intent?) {
        val action = intent?.getStringExtra(EXTRA_ACTION)
        if (action == null) {
            // 没有 EXTRA_ACTION、但带 CATEGORY_HOME → 全局 Dock 的主页键 / 系统 HOME 键。
            //
            // 这条路以前什么都不做：HOME intent 只是把桌面拉到前台。
            // 画中画全屏时全屏层盖住整个屏幕，**不还原用户眼前就没变化** ——
            // 真机表现就是「全屏下 home 键没反应」。
            // 非全屏时保持老行为（只拉前台、不动页号）。
            val isHome = intent?.categories?.contains(Intent.CATEGORY_HOME) == true
            if (isHome) {
                // 第三百一十七轮：先过一次 Home 手势判定（双击 → 本项目最近任务）。
                // 这条是兜底路径：车机 Input 通道拦不到 Home 时，系统每次按压都会把
                // 桌面拉起来并给一条 CATEGORY_HOME 的 intent，就在这里数按压次数。
                val homeAction = runCatching {
                    com.cardesk.launcher.core.HomeKeyRuntime.onHomeIntent(
                        applicationContext,
                        com.cardesk.launcher.core.Prefs(applicationContext),
                    )
                }.getOrElse {
                    Logx.w(LogTags.HOME, "Home 手势判定失败", it)
                    com.cardesk.launcher.core.HomeKeyPolicy.Action.NONE
                }
                Logx.event(LogTags.DOCK, "外部 HOME intent", "homeAction" to homeAction.name)
                if (homeAction == com.cardesk.launcher.core.HomeKeyPolicy.Action.SHOW_RECENTS) {
                    runExternalHomeDouble()
                } else {
                    runExternalHome()
                }
            }
            return
        }
        // 动作是一次性的：同一个 Intent 再被系统复用时不该重复执行。
        runCatching { intent.removeExtra(EXTRA_ACTION) }
        runDockAction(action, fromIntent = true)
    }

    /**
     * 执行全局 Dock 带回的动作（intent 路径与进程内路径共用）。
     *
     * 第三百零五轮：桌面已经在前台时，全局 Dock 走**进程内直调**（[dispatchDockAction]），
     * 不再 `startActivity` —— 那会让桌面白走一轮 `onPause→onResume`，
     * 实车上表现为「按一下 Dock 闪一下」。
     */
    private fun runDockAction(action: String, fromIntent: Boolean) {
        Logx.event(
            LogTags.DOCK,
            "全局 Dock 带回桌面动作",
            "action" to action,
            "inProcess" to !fromIntent,
        )
        whenLauncherReady { view ->
            view.post {
                runCatching { view.handleGlobalDockAction(action) }
                    .onFailure { Logx.w(LogTags.DOCK, "全局 Dock 动作执行失败", it, "action" to action) }
            }
        }
    }

    /** 外部 HOME 键双击（第317轮）：把动作转给桌面，打开本项目最近任务。 */
    private fun runExternalHomeDouble() {
        whenLauncherReady { view ->
            view.post {
                runCatching { view.handleExternalHomeDouble() }
                    .onFailure { Logx.w(LogTags.HOME, "外部双击 Home 处理失败", it) }
            }
        }
    }

    /** 外部 HOME（系统 HOME intent / 全局 Dock 主页键）：画中画全屏时先还原。 */
    private fun runExternalHome() {
        whenLauncherReady { view ->
            view.post {
                runCatching { view.handleExternalHome() }
                    .onFailure { Logx.w(LogTags.DOCK, "外部 HOME 处理失败", it) }
            }
        }
    }

    private fun ensureGlobalDockStarted() {
        runCatching { GlobalDockService.ensureStarted(applicationContext) }
            .onFailure { Logx.w(LogTags.DOCK, "拉起全局 Dock 失败", it) }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { com.cardesk.launcher.ui.LanTransferServer.stop() }
        runCatching { com.cardesk.launcher.core.dock.GlobalDockService.setSuppressed(false) }
        runCatching { com.cardesk.launcher.core.media.MusicController.get().release("MainActivity") }
            .onFailure { Logx.w(LogTags.MEDIA, "媒体会话释放失败", it) }
        pendingReadyActions.clear()
        keyActionExecutor?.let { com.cardesk.launcher.ui.OemKeyRuntime.detach(it) }
        keyActionExecutor = null
        launcher = null
        if (instance === this) instance = null
        splash = null
        root = null
        Logx.i(LogTags.APP, "onDestroy")
        super.onDestroy()
    }

    /**
     * 通知使用权检查 + 引导。
     *
     * **判定条件一致**：系统白名单里没有我们的通知监听组件 → 跳
     * `android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`。
     *
     * 只有这一条通路（只看
     * `enabled_notification_listeners` 白名单串，所以它**总是弹**。
     * 之前我们把条件放宽成「会话枚举有没有通路」（`MEDIA_CONTENT_CONTROL`
     * 也算，于是平台签名的 system 包（自带该权限）在真机上永远不弹 ——
     * 与行为不符，用户反馈「版是会弹的」。
     *
     * 与差异只有一处：**本次进程内只引导一次**
     * 用户拒绝后不会被反复弹走（每次 onCreate 都会弹）。
     */
    private fun checkNotificationPermission() {
        // 第191轮：查询通知监听服务白名单是**跨进程调用**，
        // 真机上开机那几秒要几百毫秒 —— 放主线程上会卡住启动页淡出动画。
        // 判定放后台线程；只有「要跳系统设置页」才回主线程。
        Thread {
            val granted = runCatching { NotificationAccess.isReferenceGranted(this@MainActivity) }
                .getOrDefault(false)
            mainHandler.post { handleNotificationPermissionResult(granted) }
        }.apply { name = "cardesk-perm-notification" }.start()
    }

    /**
     * 通知使用权判定的结果处理（**主线程**）。
     *
     * 「跳系统设置页」必须在主线程做（要起 Activity）。
     */
    private fun handleNotificationPermissionResult(granted: Boolean) {
        if (isFinishing || isDestroyed) return
        if (granted) {
            if (notificationGuideShown) {
                Logx.i(LogTags.APP, "通知使用权已授予", "state" to NotificationAccess.describeEnumeration(this))
            }
            notificationGuideShown = false
            return
        }
        if (notificationGuideShown) return
        notificationGuideShown = true
        Logx.event(
            LogTags.APP,
            "未授予通知使用权，跳系统设置页引导",
            "component" to NotificationAccess.referenceListenerComponent(this),
        )
        val opened = NotificationAccess.openSettings(this)
        if (opened) {
            // 没有这一步；只是给用户一个「为什么要跳」的提示，不改变任何行为
            Toast.makeText(
                this,
                "请在系统设置中授予「通知使用权」，否则桌面无法读取音乐信息",
                Toast.LENGTH_LONG,
            ).show()
        }
        Logx.i(
            LogTags.APP, "通知使用权引导结束",
            "opened" to opened,
            "state" to NotificationAccess.describeEnumeration(this),
        )
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 返回键永远不退出桌面：先关浮层，再回首页，最后停在首页。
        // 作为 HOME 应用不调用 super.onBackPressed()，否则会把桌面自己 finish 掉。
        // 第九十三轮：桌面可能还在构造中（启动页阶段），此时按键应当无效而不是崩。
        launcher?.onBack()
    }

    /**
     * 画中画全屏时**拦下返回键**。
     *
     * ## 为什么必须在这里拦
     *
     * AOSP 的 `ActivityView` 会把 key event **转发给 VirtualDisplay 里的应用**
     * （`ActivityView.dispatchKeyEvent`），所以全屏时按返回键，
     * 事件被承载应用（高德）吃掉 —— 桌面这边根本收不到，
     * 结果「画中画全屏」变成**单向门**：进得去、出不来。
     *
     * `Activity.dispatchKeyEvent` 比 View 树的派发更早，
     * 在这里吃掉 BACK，全屏就能用返回键还原。
     *
     * 做法是全屏时露出 `navSplit` 玻璃条当还原按钮
     * ——
     * 我们画中画全屏时是提到根容器上的，`navSplit` 被盖住，
     * 所以这里用返回键兜底。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 媒体键（85 旋钮 / 126 播放 / 127 暂停）先走**媒体键语义**：
        // 没有可控制会话时返回 false 放行给系统，绝不拉起播放器。
        // 放在按键增强之前：85 不是语音键，两边不会抢。
        if (handleMediaKey(event)) return true
        // 第218轮：**按键增强**（语音键单击/双击/长按、媒体键长按）。
        //
        // 为什么放在 `dispatchKeyEvent` 而不是 View 的 `onKeyDown`：
        // 这里比 View 树的派发**更早**，能拿到所有按键事件（包括没有焦点的小控件）。
        if (keyActionExecutor?.onKeyEvent(event, android.os.SystemClock.uptimeMillis()) == true) {
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            val view = launcher
            if (view != null && view.isPipFullscreen()) {
                Logx.event(LogTags.NAV_UI, "画中画全屏：返回键还原")
                view.exitPipFullscreen()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** 本次按下已被媒体键逻辑消费的键码 / 时间：UP 也要吃掉，否则系统会再动作一次。 */
    private var consumedMediaKeyCode = 0
    private var consumedMediaKeyAt = 0L

    /**
     * 媒体键：85 = 切换，126 = 绝对播放，127 = 绝对暂停。
     *
     * 三条规则：
     * 1. **没有可控制会话 → 返回 false 放行**，绝不在按键路径上拉起播放器；
     *    第三方音乐应用没有会话但有广播样本，走它自己的协议切换；
     * 2. 按下时消费了，抬起（ACTION_UP）也要消费 —— 否则系统收到半个键，
     *    可能把这次按键解释成别的动作；
     * 3. 只认第一次按下（`repeatCount == 0`），长按不连续切换。
     */
    private fun handleMediaKey(event: KeyEvent): Boolean {
        val action = MediaKeyPolicy.actionFor(event.keyCode) ?: return false
        val now = android.os.SystemClock.uptimeMillis()
        if (event.action == KeyEvent.ACTION_UP) {
            if (consumedMediaKeyCode == event.keyCode &&
                now - consumedMediaKeyAt <= MEDIA_KEY_CONSUME_MS
            ) {
                consumedMediaKeyCode = 0
                consumedMediaKeyAt = 0L
                return true
            }
            return false
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val label = "Activity 媒体键(${event.keyCode})"
        val handled = when (action) {
            MediaKeyPolicy.Action.TOGGLE -> MusicController.get().toggleFromMediaKey(label)
            MediaKeyPolicy.Action.PLAY -> MusicController.get().setPlayingFromMediaKey(true)
            MediaKeyPolicy.Action.PAUSE -> MusicController.get().setPlayingFromMediaKey(false)
        }
        if (handled) {
            consumedMediaKeyCode = event.keyCode
            consumedMediaKeyAt = now
        }
        return handled
    }

    /** 按键增强的执行端（第218轮）。桌面的 `launcher` 就绪后才建。 */
    private var keyActionExecutor: com.cardesk.launcher.ui.KeyActionExecutor? = null

    /**
     * 装好按键增强的执行端。
     *
     * 要等 `launcher` 建好 —— 360 环影、导航投屏都要靠它。
     */
    private fun setupKeyActionExecutor() {
        if (keyActionExecutor != null) return
        val view = launcher ?: return
        val appPrefs = com.cardesk.launcher.core.Prefs(applicationContext)
        val executor = com.cardesk.launcher.ui.KeyActionExecutor(
            context = this,
            prefs = appPrefs,
            onToggle360 = { view.toggleCam360() },
        )
        keyActionExecutor = executor
        // 第三百一十五轮：把执行端挂到全局总机上 —— 方控广播（OemKeyReceiver）
        // 在导航/音乐里也会来，那时桌面可能已不可见，靠总机把事件转过来。
        com.cardesk.launcher.ui.OemKeyRuntime.attach(applicationContext, appPrefs, executor)
        Logx.i(
            LogTags.KEYS,
            "按键增强：执行端就绪",
            "enabled" to appPrefs.keysEnhanced,
            "oemReceiver" to true,
        )
    }

    /**
     * 打开系统相册选壁纸（第 105 轮：自定义壁纸；第230轮补降级链）。
     *
     * ## 第230轮：车机上「没有可用的图片选择器」
     *
     * 用户反馈真机上点导入只弹这一句。根因与视频壁纸第218轮一样：
     * 车机没有相册 / DocumentsUI 接管 `ACTION_OPEN_DOCUMENT`，
     * 原来只发一次意图、抛异常就弹提示，用户完全没法导入。
     *
     * ⇒ 改成三层：
     * 1. 按 [com.cardesk.launcher.core.ImagePicker.strategies] 逐个
     *    `resolveActivity` 预检，第一个能解析的就用它；
     * 2. 全都不行 ⇒ 打开**应用内图片列表**（`LauncherView.openImagePicker()`），
     *    车机里有图片文件就能选；
     * 3. 结果在 [onActivityResult] 里带回 [LauncherView.onWallpaperPicked]。
     */
    fun startWallpaperImport(night: Boolean = false) {
        val reqCode = if (night) REQ_WALLPAPER_NIGHT else REQ_WALLPAPER
        val strategies = com.cardesk.launcher.core.ImagePicker.strategies()
        for (strategy in strategies) {
            val intent = com.cardesk.launcher.core.ImagePicker.buildIntent(strategy)
            val resolved = runCatching {
                packageManager.resolveActivity(intent, 0)
            }.getOrNull()
            if (resolved == null) {
                com.cardesk.launcher.core.log.Logx.d(
                    com.cardesk.launcher.core.log.LogTags.SETTING,
                    "静态壁纸：图片选择器不可用，换下一个",
                    "strategy" to strategy.describe(),
                )
                continue
            }
            val ok = runCatching {
                startActivityForResult(intent, reqCode)
            }.isSuccess
            if (ok) {
                com.cardesk.launcher.core.log.Logx.i(
                    com.cardesk.launcher.core.log.LogTags.SETTING,
                    "静态壁纸：已拉起系统图片选择器",
                    "night" to night,
                    "strategy" to strategy.describe(),
                    "handler" to (resolved.activityInfo?.packageName ?: "?"),
                )
                return
            }
            com.cardesk.launcher.core.log.Logx.w(
                com.cardesk.launcher.core.log.LogTags.SETTING,
                "静态壁纸：拉起选择器失败，换下一个",
                "strategy" to strategy.describe(),
            )
        }
        // 全都不行 ⇒ 打开应用内图片列表（车机真正可用的那条路）。
        com.cardesk.launcher.core.log.Logx.w(
            com.cardesk.launcher.core.log.LogTags.SETTING,
            "静态壁纸：车机没有系统图片选择器，改用应用内列表",
            "tried" to strategies.size,
        )
        android.widget.Toast.makeText(
            this,
            "车机没有系统图片选择器，已打开车机里的图片列表",
            android.widget.Toast.LENGTH_SHORT,
        ).show()
        launcher?.openImagePicker(night = night)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_WALLPAPER || requestCode == REQ_WALLPAPER_NIGHT) {
            val night = requestCode == REQ_WALLPAPER_NIGHT
            // 第230轮：与视频壁纸同样的多级兜底 ——
            // 车机文件管理器返回的 Intent 常常没有 `data`。
            val uri = if (resultCode == RESULT_OK) {
                com.cardesk.launcher.core.ImagePicker.extractUri(data)
            } else {
                null
            }
            com.cardesk.launcher.core.log.Logx.i(
                com.cardesk.launcher.core.log.LogTags.SETTING,
                "静态壁纸：收到选图结果",
                "night" to night,
                "resultCode" to resultCode,
                "uri" to (uri?.toString() ?: "null"),
                "hasData" to (data != null),
                "hasClip" to (data?.clipData?.itemCount ?: 0),
            )
            if (resultCode == RESULT_OK && uri == null) {
                android.widget.Toast.makeText(
                    this,
                    "没取到图片文件，请重新选择",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            launcher?.onWallpaperPicked(uri, night = night)
            return
        }
        if (requestCode == REQ_VIDEO_WALLPAPER || requestCode == REQ_VIDEO_WALLPAPER_NIGHT) {
            val nightVideo = requestCode == REQ_VIDEO_WALLPAPER_NIGHT
            // 第218轮：uri **多级兜底**。
            //
            // 实车诊断包实测（领克 AAOS 820A）：
            //   `视频壁纸：收到选视频结果 resultCode=0 uri=null`
            // ⇒ 车机文件管理器返回的 Intent **没有 `data`**，
            // 只靠 `data?.data` 永远拿不到 ⇒ 补 `clipData` / `EXTRA_STREAM` 两级兜底。
            val uri = if (resultCode == RESULT_OK) {
                com.cardesk.launcher.core.VideoPicker.extractUri(data)
            } else {
                null
            }
            com.cardesk.launcher.core.log.Logx.i(
                com.cardesk.launcher.core.log.LogTags.SETTING,
                "视频壁纸：收到选视频结果",
                "resultCode" to resultCode,
                "uri" to (uri?.toString() ?: "null"),
                "hasData" to (data != null),
                "hasClip" to (data?.clipData?.itemCount ?: 0),
            )
            if (resultCode == RESULT_OK && uri == null) {
                // 选了但没取到 uri ⇒ 明确告诉用户，别让他以为「没反应」。
                android.widget.Toast.makeText(
                    this,
                    "没取到视频文件，请重新选择",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            launcher?.onVideoWallpaperPicked(uri, nightVideo)
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    /**
     * 打开系统相册选**视频**（第207轮：视频壁纸）。
     *
     * 用 `ACTION_OPEN_DOCUMENT` + 视频类型（不需要存储权限），
     * 结果在 [onActivityResult] 里回到 [LauncherView.onVideoWallpaperPicked]。
     */
    fun startVideoWallpaperImport(night: Boolean = false) {
        // 第218轮：**降级链**。
        //
        // 实车诊断包实测：领克车机上 `ACTION_OPEN_DOCUMENT` + 「视频通配类型」
        // **没有 app 接管** ⇒ 直接抛 `ActivityNotFoundException`
        // ⇒ 弹「没有可用的视频选择器」，用户根本没法导入视频。
        //
        // ⇒ 按 `VideoPicker.strategies()` 逐个试（先精确后宽泛），
        // 用 `resolveActivity` 预检，别等抛异常。
        val strategies = com.cardesk.launcher.core.VideoPicker.strategies()
        for (strategy in strategies) {
            val intent = com.cardesk.launcher.core.VideoPicker.buildIntent(strategy)
            val resolved = runCatching {
                packageManager.resolveActivity(intent, 0)
            }.getOrNull()
            if (resolved == null) {
                com.cardesk.launcher.core.log.Logx.d(
                    com.cardesk.launcher.core.log.LogTags.SETTING,
                    "视频壁纸：选择器不可用，换下一个",
                    "strategy" to strategy.describe(),
                )
                continue
            }
            try {
                startActivityForResult(
                    intent,
                    if (night) REQ_VIDEO_WALLPAPER_NIGHT else REQ_VIDEO_WALLPAPER,
                )
                com.cardesk.launcher.core.log.Logx.i(
                    com.cardesk.launcher.core.log.LogTags.SETTING,
                    "视频壁纸：已拉起选择器",
                    "strategy" to strategy.describe(),
                    "handler" to (resolved.activityInfo?.packageName ?: "?"),
                )
                return
            } catch (e: Exception) {
                com.cardesk.launcher.core.log.Logx.w(
                    com.cardesk.launcher.core.log.LogTags.SETTING,
                    "视频壁纸：拉起选择器失败，换下一个",
                    "strategy" to strategy.describe(),
                )
            }
        }
        // 全都不行 ⇒ 明确告诉用户，并给出**替代路径**（车机上有文件管理器）。
        com.cardesk.launcher.core.log.Logx.w(
            com.cardesk.launcher.core.log.LogTags.SETTING,
            "视频壁纸：车机没有可用的视频选择器",
            "tried" to strategies.size,
        )
        android.widget.Toast.makeText(
            this,
            "车机没有视频选择器，请用文件管理器把视频放到「我的车机」里再试",
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    companion object {
        /** 系统相册选壁纸的请求码（第 105 轮）。 */
        private const val REQ_WALLPAPER = 0x5101

        /** 系统相册选视频壁纸的请求码（第207轮）。 */
        private const val REQ_VIDEO_WALLPAPER = 0x5102

        /** 第三百一十八轮：夜间版视频的请求码。 */
        private const val REQ_VIDEO_WALLPAPER_NIGHT = 0x5103

        /** 夜间版静态壁纸的请求码。 */
        private const val REQ_WALLPAPER_NIGHT = 0x5104

        /**
         * 当前活着的桌面 Activity（全局 Dock 要把动作递进来时用）。
         *
         * ## 为什么需要静态引用
         *
         * 全局 Dock 的主页键发的是 **HOME intent**。桌面已经在前台时，
         * Android **不一定**把这个 intent 重新送进 `onNewIntent` ——
         * 系统可能只把已有的 task 挪到前面（模拟器 API 28 实测就是如此），
         * 于是「画中画全屏时按主页键」这条命令**根本到不了桌面**。
         *
         * 所以全局 Dock 多带一条路：窗口还在屏幕上时**直接调用**
         * [onExternalHome]，不指望 intent。
         */
        @Volatile
        private var instance: MainActivity? = null

        /**
         * 全局 Dock 主页键 / 系统 HOME：桌面窗口还在屏幕上时，
         * 直接让桌面处理 —— 画中画全屏时它必须先还原，
         * 否则全屏层盖住整个屏幕，用户眼前什么都没变。
         *
         * 非全屏时是空操作（[LauncherView.handleExternalHome] 里有闸口）。
         */
        @JvmStatic
        fun onExternalHome() {
            val act = instance ?: return
            act.launcher?.handleExternalHome()
        }

        /** 全局 Dock 点击「返回」键且桌面在前台/画中画全屏态时，交由桌面自身处理返回栈。 */
        @JvmStatic
        fun onExternalBack(): Boolean {
            val act = instance ?: return false
            if (act.isFinishing) return false
            act.runOnUiThread {
                runCatching { act.launcher?.onBack() }
                    .onFailure { Logx.w(LogTags.DOCK, "外部 BACK 处理失败", it) }
            }
            return true
        }

        /**
         * 第三百零五轮：全局 Dock 的「回桌面执行动作」——**进程内直调**。
         *
         * 桌面本来就在前台时，再 `startActivity(MainActivity)` 会让系统把桌面
         * 走一轮 `onPause → onResume`（实车 m01073 日志里成对出现，每次按键一对），
         * 窗口重排一帧，用户看到的就是闪一下。这里直接回到桌面自己的消息队列里执行。
         *
         * @return true 表示已经交给桌面；false 表示桌面不在（调用方退回 `startActivity`）。
         */
        @JvmStatic
        fun dispatchDockAction(action: String): Boolean {
            val act = instance ?: return false
            if (act.isFinishing) return false
            act.runOnUiThread {
                runCatching { act.runDockAction(action, fromIntent = false) }
                    .onFailure { Logx.w(LogTags.DOCK, "全局 Dock 进程内分发失败", it, "action" to action) }
            }
            return true
        }

        /**
         * 同 [onExternalHome]，但**回 boolean** —— 全局 Dock 的 `goHome()`
         * 在桌面已经在前台时用它替代 HOME intent（同样是为了少一轮 pause/resume）。
         */
        @JvmStatic
        fun onExternalHomeInProcess(): Boolean {
            val act = instance ?: return false
            if (act.isFinishing) return false
            act.runOnUiThread {
                runCatching { act.runExternalHome() }
                    .onFailure { Logx.w(LogTags.DOCK, "外部 HOME 进程内分发失败", it) }
            }
            return true
        }

        /**
         * 全局 Dock 的「回桌面后要做什么」（第八十七轮）。
         *
         * 全局窗口没有 `LauncherView` 的页面上下文：抽屉、分屏、空调浮层、
         * 360 环影这些都得回到桌面再执行。于是用 Intent extra 把动作带过来，
         * 由 [handleGlobalDockIntent] 转发给 [LauncherView.handleGlobalDockAction]。
         */
        const val EXTRA_ACTION = "com.cardesk.launcher.extra.GLOBAL_DOCK_ACTION"

        /** 回桌面并打开应用抽屉（`onApps` / `onAppsDrawer`）。 */
        const val ACTION_DRAWER = "drawer"

        /** 回桌面并打开应用抽屉（契约里的 `apps` 别名，语义与 [ACTION_DRAWER] 相同）。 */
        const val ACTION_APPS = "apps"

        /**
         * 回桌面并打开空调浮层（契约 `climate`）。
         *
         * 第142轮起全局 Dock 的风量键在**桌面在前台**时也走这条链路（与桌面自己的
         * Dock 语义一致）；在别的应用前台时仍然直调车控加风量，不打断当前应用。
         */
        const val ACTION_CLIMATE = "climate"

        /** 回桌面并切到下一页（`onSplit`）。 */
        const val ACTION_SPLIT = "split"

        /** 回桌面并切单/双画中画（`onSplitLongPress`）。 */
        const val ACTION_SPLIT_LONG = "split_long"

        /** 回桌面并打开 360 环影（`on360`）。 */
        const val ACTION_CAMERA360 = "camera360"

        /** 回桌面并打开媒体页（Dock 媒体卡**长按** `onMediaLongPress`）。 */
        const val ACTION_MEDIA = "media"

        /** 回桌面并打开最近任务（Dock 主页键长按 / 导航栏「最近任务」槽）。 */
        const val ACTION_RECENTS = "recents"

        /** 回桌面并直接打开指定 Dock 快捷应用槽位的应用选择器（`quick_app_pick:<index>`）。 */
        const val ACTION_QUICK_APP_PICK = "quick_app_pick"

        /** 回桌面并打开指定 Dock 快捷应用槽位的配置面板（`quick_app_config:<index>`）。 */
        const val ACTION_QUICK_APP_CONFIG = "quick_app_config"

        /** 回桌面并打开设置页（导航栏「设置」槽）。 */
        const val ACTION_SETTINGS = "settings"

        /** 回桌面并在主画中画启动应用（`pip1:<pkg>`）。 */
        const val ACTION_PIP1 = "pip1"

        /** 回桌面并在副画中画启动应用（`pip2:<pkg>`）。 */
        const val ACTION_PIP2 = "pip2"

        /** 启动页淡出时长（毫秒）。要短到不挡操作，长到不闪。 */
        const val SPLASH_FADE_MS = 220L

        /**
         * 延迟多久再判通知使用权。
         *
         * 通知监听服务是系统异步绑定的，刚启动时通常还没绑上；
         * 太早判会把「还没绑上」误判成「没授权」，白把用户弹到系统设置页。
         */
        const val NOTIFICATION_CHECK_DELAY_MS = 2000L

        /**
         * 延迟多久再申请定位权限。
         *
         * 定位权限是天气的前提，但弹窗会打断首屏观感 —— 延后一点再问。
         * 用户拒绝后不会重复弹（系统行为），只在 `onResume` 再判一次状态。
         */
        const val LOCATION_CHECK_DELAY_MS = 3500L

        /**
         * 延迟多久做**录音权限的静默检查**（只开 AppOps，不弹窗）。
         *
         * 跟定位一样延后一点，别和桌面首帧抢；
         * 真正的系统弹窗在用户进「氛围灯」设置页时才发起。
         */
        const val RECORD_AUDIO_CHECK_DELAY_MS = 4000L

        /**
         * 延迟多久恢复上次开着的氛围灯。
         *
         * 要**晚于** [RECORD_AUDIO_CHECK_DELAY_MS]：
         * 频谱采集需要 `RECORD_AUDIO`，权限还没到位就起采集只会拿到「不可用」。
         */
        const val AMBIENT_RESTORE_DELAY_MS = 5200L
    }
}
