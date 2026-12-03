package com.cardesk.launcher.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.cardesk.launcher.core.HotspotController
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 「局域网传输」打开时自动开启车机热点（第 19 项 Phase 1）。
 *
 * ## 背景
 *
 * 车机上的传输服务监听 `0.0.0.0`，但手机要扫码连上来，必须有热点（或手机与车机在同一个 Wi-Fi）。
 * 以前用户得先去「网络」里手动开热点，再回来启动传输 —— 多一步，还容易以为坏了。
 *
 * ## 行为（[LanTransferAutoHotspot.ensure]）
 *
 * 1. **热点已开且已有局域网地址**：直接返回 [EntryState.READY]，不发任何开启指令，
 *    页面立刻画二维码 —— 不重启热点、不闪断。
 * 2. **热点已开但地址还没出来**：返回 [EntryState.WAIT_IP]，后台轮询
 *    [LanTransferServer.currentLanIp]，地址一出现就回调 [Listener.onReady]。
 * 3. **热点没开**：返回 [EntryState.AUTO_ENABLING]，后台线程调用项目里已验证的
 *    [HotspotController]（`startSoftAp` → `startTethering` → 旧版 API 三级兜底，见该类注释），
 *    成功后轮询 `ap0` / `wlan` 的 IPv4，拿到地址回调刷新二维码 —— 用户不用再点任何开关。
 * 4. **失败（无系统签名 / ROM 拦截 / 一直没地址）**：回调 [Listener.onDegraded]，
 *    页面显示「请手动开启热点」，**不崩溃、不结束传输服务**；
 *    手机与车机已在同一 Wi-Fi 时原来的地址仍然可用。
 *
 * ## 边界
 *
 * - 关闭页面只调用 [cancel] 取消轮询，**绝不关闭热点**（热点是用户的开关，不替用户做决定）；
 * - 同一时间只允许一个轮询任务（[AutoHotspotGate] 单飞令牌 + generation），连点开始/重进页面
 *   不会重复下发开启指令；旧任务的回调在令牌失效后一律丢弃，不会刷到已关闭的页面；
 * - 轮询线程是 daemon，页面关闭后最多一个 [LanTransferAutoHotspotPolicy.POLL_MS] 周期就退出，
 *   不持有 Context（只持有 `applicationContext`），不会泄漏页面。
 *
 * ## R8
 *
 * 全部走 `HotspotController` 已有的反射通道，没有新增反射入口；`app/proguard-rules.pro`
 * 已 `-keep class com.cardesk.launcher.** { *; }`，本文件的类名/方法名不会被裁掉。
 */
object LanTransferAutoHotspot {

    /** [ensure] 的同步结果：页面据此先画一版提示，后续状态由 [Listener] 回调推进。 */
    enum class EntryState {
        /** 热点已开、地址就绪，二维码可以立刻显示。 */
        READY,

        /** 热点已开，正在等局域网地址。 */
        WAIT_IP,

        /** 热点没开，已在后台自动开启。 */
        AUTO_ENABLING,
    }

    /** 页面回调，全部在主线程触发。 */
    interface Listener {
        /** 阶段提示（如「正在自动开启车机热点…」），页面应显示在二维码区域。 */
        fun onHint(text: String)

        /** 地址就绪（含热点刚被拉起的情况），页面应刷新状态与二维码。 */
        fun onReady(url: String)

        /** 自动开启失败或地址一直没出现，页面应温和降级提示用户手动开启。 */
        fun onDegraded(text: String)
    }

    private val lock = Any()
    private val gate = AutoHotspotGate()

    /** 懒加载：纯 JVM 单测只碰 [LanTransferAutoHotspotPolicy] / [LanTransferAutoHotspotRunner]，不会初始化 Looper。 */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var jobThread: Thread? = null

    /** 防抖：页面刚打开 / 手指连点开始按钮时，先排 350ms，避免一闪而过也去开热点。 */
    @Volatile
    private var pendingStart: Runnable? = null

    private const val START_DELAY_MS = 350L

    /**
     * 确保热点与局域网地址可用。
     *
     * 可在主线程调用（只做一次热点状态读取 + 网卡枚举）；真正的等待/开启都在后台线程。
     * 重复调用是安全的：已有任务在跑时只替换回调，不会再下发一次开启指令。
     */
    fun ensure(context: Context, listener: Listener): EntryState {
        val app = context.applicationContext ?: context
        val hotspotActive = HotspotController.isEnablingOrEnabled(app)
        val ready = hotspotActive &&
            LanTransferAutoHotspotPolicy.isLanIpReady(LanTransferServer.currentLanIp(app))
        if (ready) {
            this.listener = listener
            val url = LanTransferServer.url(app)
            // 地址已就绪：同步回调，页面不用等一个 Handler 周期
            listener.onReady(url)
            Logx.i(LogTags.LAN, "自动热点：热点已开且地址就绪，跳过开启", "hotspot" to true)
            return EntryState.READY
        }

        synchronized(lock) {
            this.listener = listener
            val token = gate.begin()
            if (token != null) {
                val task = Runnable {
                    pendingStart = null
                    if (!gate.isCurrent(token)) return@Runnable
                    startWorker(app, token, hotspotActive)
                }
                pendingStart = task
                mainHandler.postDelayed(task, START_DELAY_MS)
                Logx.i(
                    LogTags.LAN,
                    "自动热点：已排队准备",
                    "hotspot" to hotspotActive,
                    "reason" to if (hotspotActive) "等待局域网地址" else "热点未开，自动开启",
                )
            } else {
                // 页面重建 / 连点开始 / 防抖窗口内重复调用：沿用已有任务，只换回调
                Logx.d(LogTags.LAN, "自动热点：任务已在跑或排队中，沿用")
            }
        }
        return if (hotspotActive) EntryState.WAIT_IP else EntryState.AUTO_ENABLING
    }

    /** 防抖时间到：真正起后台线程。调用方已持有 gate token。 */
    private fun startWorker(app: Context, token: Int, hotspotActive: Boolean) {
        val thread = Thread {
            try {
                val deps = AndroidDeps(
                    app = app,
                    token = token,
                    gate = gate,
                    handler = mainHandler,
                    listenerProvider = { listener },
                )
                LanTransferAutoHotspotRunner(deps).run()
            } catch (t: Throwable) {
                Logx.w(LogTags.LAN, "自动热点：后台任务异常", t)
            } finally {
                gate.finish(token)
            }
        }.apply {
            name = "lan-auto-hotspot"
            isDaemon = true
        }
        synchronized(lock) {
            if (!gate.isCurrent(token)) return
            jobThread = thread
            thread.start()
        }
    }

    /**
     * 取消等待（关闭传输页 / 停止服务时调用）。
     *
     * 只是让后台任务的后续回调失效，**不会关闭热点**，也不会中断已经下发的开启指令。
     */
    fun cancel() {
        synchronized(lock) {
            pendingStart?.let { mainHandler.removeCallbacks(it) }
            pendingStart = null
            listener = null
            jobThread = null
            gate.cancel()
        }
        Logx.d(LogTags.LAN, "自动热点：取消等待（热点保持原状）")
    }

    /** 供页面画初始状态：热点是否已经是开着的（不触发任何操作）。 */
    fun isHotspotOn(context: Context): Boolean =
        HotspotController.isEnablingOrEnabled(context.applicationContext ?: context)

    /** 真实环境依赖：真线程 sleep、反射开关热点、主线程回调。 */
    private class AndroidDeps(
        private val app: Context,
        private val token: Int,
        private val gate: AutoHotspotGate,
        private val handler: Handler,
        private val listenerProvider: () -> Listener?,
    ) : LanTransferAutoHotspotRunner.Deps {

        override fun isCancelled(): Boolean = !gate.isCurrent(token)

        override fun isHotspotActive(): Boolean = HotspotController.isEnablingOrEnabled(app)

        override fun enableHotspot(): Boolean = runCatching {
            HotspotController.setEnabled(app, enable = true, trigger = "局域网传输")
        }.getOrElse {
            Logx.w(LogTags.LAN, "自动热点：开启指令异常", it)
            HotspotController.Result(false, "exception", "开启热点异常：${it.message}")
        }.ok

        override fun lanIp(): String = LanTransferServer.currentLanIp(app)

        override fun url(): String = LanTransferServer.url(app)

        override fun sleep(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (e: InterruptedException) {
                // 页面关闭走令牌而不是 interrupt；这里只把中断标志还回去，让循环尽快退出
                Thread.currentThread().interrupt()
            }
        }

        override fun onHint(text: String) = post { it.onHint(text) }

        override fun onReady(url: String) = post { it.onReady(url) }

        override fun onDegraded(text: String) = post { it.onDegraded(text) }

        private fun post(block: (Listener) -> Unit) {
            if (!gate.isCurrent(token)) return
            handler.post {
                // 回调入队后页面可能已经关了：再校验一次令牌，避免刷到已销毁的页面
                if (gate.isCurrent(token)) listenerProvider()?.let(block)
            }
        }
    }
}

/**
 * 自动热点的纯策略常量与判据 —— 不依赖任何 Android API，可直接 JVM 单测。
 */
object LanTransferAutoHotspotPolicy {

    /** 轮询周期：热点状态通常 1~3s 变化，IP 再晚 1~2s。 */
    const val POLL_MS = 700L

    /** 下发开启指令后，等热点状态变成「已开启」的上限。 */
    const val HOTSPOT_WAIT_MS = 12_000L

    /** 热点开了以后，等局域网 IPv4 出现的上限（DHCP 比热点状态慢）。 */
    const val IP_WAIT_MS = 25_000L

    /** 开启指令返回失败时额外等 IP 的宽限：部分 ROM 的 `getWifiApState` 回读不可靠，热点其实已开。 */
    const val FAIL_GRACE_MS = 6_000L

    /** 自动开启中。 */
    const val HINT_ENABLING = "正在自动开启车机热点…"

    /** 热点已开、地址未就绪。 */
    const val HINT_WAITING_IP = "热点已开启，正在等待局域网地址…"

    /** 指令失败 / 超时的降级提示：告诉用户手动开，同 Wi-Fi 传输不受影响。 */
    const val HINT_DEGRADED =
        "自动开启热点失败（可能缺少系统权限），请手动开启车机热点；手机与车机已在同一 Wi-Fi 时，仍可用当前地址传输。"

    /** 热点开着但一直没地址。 */
    const val HINT_NO_IP = "热点已开启，但一直没拿到局域网地址；请把热点关掉再打开，或让手机连上车机热点后重试。"

    /** 是否是可以给手机扫码的局域网 IPv4（排除空值、回环、未分配）。 */
    fun isLanIpReady(ip: String?): Boolean {
        val value = ip?.trim().orEmpty()
        return value.isNotEmpty() && value != "127.0.0.1" && value != "0.0.0.0"
    }
}

/**
 * 自动热点状态机（可注入依赖，纯 JVM 单测覆盖四种场景）。
 *
 * 顺序：`判断热点 → (按需)开启 → 等热点状态 → 等 IP → 就绪`；
 * 任一步失败都只走降级回调，不抛异常、不重试关闭。
 */
internal class LanTransferAutoHotspotRunner(private val deps: Deps) {

    interface Deps {
        /** 页面是否已关闭 / 任务是否被新任务取代。 */
        fun isCancelled(): Boolean

        /** 热点是否已开启或正在开启。 */
        fun isHotspotActive(): Boolean

        /** 下发开启指令；返回是否确认已开启。 */
        fun enableHotspot(): Boolean

        /** 当前局域网 IPv4，没有地址时为空串。 */
        fun lanIp(): String

        /** 当前可扫码地址。 */
        fun url(): String

        fun sleep(ms: Long)

        fun onHint(text: String)

        fun onReady(url: String)

        fun onDegraded(text: String)
    }

    fun run() {
        if (deps.isCancelled()) return

        if (!deps.isHotspotActive()) {
            deps.onHint(LanTransferAutoHotspotPolicy.HINT_ENABLING)
            val enabled = deps.enableHotspot()
            if (deps.isCancelled()) return
            if (!enabled) {
                // 指令失败也再给 IP 一点宽限：有些车机状态回读不准，但热点实际已经起来了
                if (pollIp(LanTransferAutoHotspotPolicy.FAIL_GRACE_MS)) {
                    deps.onReady(deps.url())
                } else if (!deps.isCancelled()) {
                    deps.onDegraded(LanTransferAutoHotspotPolicy.HINT_DEGRADED)
                }
                return
            }
            if (!awaitHotspotActive()) {
                if (deps.isCancelled()) return
                if (pollIp(LanTransferAutoHotspotPolicy.FAIL_GRACE_MS)) {
                    deps.onReady(deps.url())
                } else if (!deps.isCancelled()) {
                    deps.onDegraded(LanTransferAutoHotspotPolicy.HINT_DEGRADED)
                }
                return
            }
        }

        if (deps.isCancelled()) return
        if (LanTransferAutoHotspotPolicy.isLanIpReady(deps.lanIp())) {
            deps.onReady(deps.url())
            return
        }

        deps.onHint(LanTransferAutoHotspotPolicy.HINT_WAITING_IP)
        if (pollIp(LanTransferAutoHotspotPolicy.IP_WAIT_MS)) {
            deps.onReady(deps.url())
        } else if (!deps.isCancelled()) {
            deps.onDegraded(LanTransferAutoHotspotPolicy.HINT_NO_IP)
        }
    }

    /** 等热点状态变成活跃（真实实现里 `setEnabled` 已回读确认，这里主要防 ROM 状态延迟）。 */
    private fun awaitHotspotActive(): Boolean {
        var waited = 0L
        while (waited < LanTransferAutoHotspotPolicy.HOTSPOT_WAIT_MS) {
            if (deps.isCancelled()) return false
            deps.sleep(LanTransferAutoHotspotPolicy.POLL_MS)
            waited += LanTransferAutoHotspotPolicy.POLL_MS
            if (deps.isHotspotActive()) return true
        }
        return deps.isHotspotActive()
    }

    /** 轮询局域网地址，拿到即返回 true；取消 / 服务停止 / 超时返回 false。 */
    private fun pollIp(timeoutMs: Long): Boolean {
        var waited = 0L
        while (waited < timeoutMs) {
            if (deps.isCancelled()) return false
            deps.sleep(LanTransferAutoHotspotPolicy.POLL_MS)
            waited += LanTransferAutoHotspotPolicy.POLL_MS
            if (LanTransferAutoHotspotPolicy.isLanIpReady(deps.lanIp())) return true
        }
        return false
    }
}

/**
 * 单飞令牌：同一时间只允许一个自动热点任务，并让旧任务的回调立即失效。
 *
 * `begin()` 返回 null 表示已有任务在跑（调用方只更新回调，不重复下发开启指令）；
 * `cancel()` 让所有在途任务失效；`finish()` 只清理自己那一代，不会误伤后来者。
 */
internal class AutoHotspotGate {

    private var generation = 0
    private var running = false

    @Synchronized
    fun begin(): Int? {
        if (running) return null
        running = true
        return ++generation
    }

    @Synchronized
    fun finish(token: Int) {
        if (token == generation) running = false
    }

    @Synchronized
    fun cancel() {
        generation++
        running = false
    }

    @Synchronized
    fun isCurrent(token: Int): Boolean = token == generation
}
