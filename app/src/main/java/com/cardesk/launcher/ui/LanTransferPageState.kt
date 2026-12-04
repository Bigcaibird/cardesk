package com.cardesk.launcher.ui

/**
 * 「局域网传输」页的**一帧渲染状态** —— 纯数据，不碰任何 Android API，可直接 JVM 单测。
 *
 * ## 为什么要有它（2026-12-04 真车诊断包）
 *
 * 一次「进页面 + 点启动」在几秒内触发了近十次重绘，其中连续多帧内容完全相同：
 * 自动热点 `onHint` 与页面自己算出的提示重复、`onReady` **两次**（相隔 660ms，
 * 恰好是一个轮询周期 [LanTransferAutoHotspotPolicy.POLL_MS]）、
 * 启动回调里 `paint()` 与 `ensure()` 的 READY 分支又各画一遍同一个就绪态。
 *
 * 而每一次重绘都会无条件给四个控件 `setText`（状态、按钮、二维码、二维码说明），
 * `TextView.setText` 无论内容变没变都会 `requestLayout() + invalidate()`；
 * 每次重绘还要把网卡枚举两遍（`currentLanIp` 一次、`url()` 内部再一次）。
 * 慢 GPU 的车机上，这就是整块内容连续重排 —— 用户看到的是二维码/按钮上下跳、
 * 页面一闪一闪。
 *
 * 这个类把「这一页应该长什么样」收敛成一份可比较的快照：
 * **快照没变就不碰视图，快照变了才重绘一次**。
 *
 * @property running 传输服务是否在跑
 * @property ipReady 是否已有可给手机扫码的局域网 IPv4
 * @property address 完整访问地址（`http://ip:port/?t=token`），未就绪时为空串
 * @property hint 自动热点的阶段提示（页面本地状态，不在系统里）
 * @property rootPath 共享目录绝对路径（进页面时取一次，运行期不变）
 */
data class LanTransferPageState(
    val running: Boolean,
    val ipReady: Boolean,
    val address: String,
    val hint: String,
    val rootPath: String,
) {

    /** 只有「服务在跑 + 地址就绪」才画二维码；画一个扫不通的码比留白更糟。 */
    val showQr: Boolean get() = running && ipReady && address.isNotEmpty()

    /** 状态行文案（与改造前的 `paint()` 逐字一致）。 */
    val statusText: String
        get() = if (running) {
            buildString {
                when {
                    showQr -> append("运行中 · ").append(address)
                    hint.isNotEmpty() -> append(hint)
                    else -> append("服务已开，等待局域网地址…")
                }
                append("\n目录：").append(rootPath)
            }
        } else {
            buildString {
                append("未启动。端口顺序探测 18765..18775、URL 必须带 token；启动后把地址贴到电脑浏览器即可上传/下载。")
                if (hint.isNotEmpty()) append("\n").append(hint)
            }
        }

    /** 主按钮文案。 */
    val toggleText: String get() = if (running) "停止服务" else "启动局域网传输"

    /** 二维码下方说明。 */
    val qrHintText: String
        get() = when {
            !running -> "启动服务后这里会出现二维码"
            showQr -> "手机扫这个码，直接打开上传 / 下载页面"
            else -> "二维码会在地址就绪后自动出现"
        }
}

/**
 * 渲染闸门：**同状态不重绘 + 抖动去抖**。
 *
 * ## 语义
 *
 * 1. **相同状态**（[LanTransferPageState] 全字段相等）→ 直接丢弃，返回 `false`；
 * 2. **第一次**提交 → 立刻接受；
 * 3. **抖动**：在 [holdMs] 窗口内又回到「上一个已经画出来的状态」
 *    （典型是 就绪 → 未就绪 → 就绪，或者 运行 → 停止 → 运行）→ 先压住，
 *    记成 [pendingState]，等窗口结束再落定；
 * 4. 其它变化 → 立刻接受。
 *
 * 第 3 条是**前沿接受 + 回退抑制**：地址一就绪，二维码该立刻出现（不等去抖窗口）；
 * 但刚出现就抖回去的那一下不能被画出来。压住之后如果状态真的不回来了，
 * 调用方按 [recheckInMs] 在窗口结束时再提交一次，`pendingState` 就会落定 ——
 * 不会被永久吞掉。
 *
 * ## 为什么窗口是 900ms
 *
 * 轮询周期 [LanTransferAutoHotspotPolicy.POLL_MS] 是 700ms。窗口取 900ms
 * 才能盖住「一次轮询的抖动」，又不至于让真实的地址消失迟滞到用户察觉。
 */
class LanTransferRenderGate(private val holdMs: Long = FLAP_HOLD_MS) {

    private var applied: LanTransferPageState? = null
    private var previous: LanTransferPageState? = null
    private var appliedAtMs: Long = 0L
    private var pending: LanTransferPageState? = null

    /** 当前已经画在屏幕上的状态；还没画过就是 `null`。 */
    val current: LanTransferPageState? get() = applied

    /** 被抖动窗口压住、等待复检的状态。 */
    val pendingState: LanTransferPageState? get() = pending

    /**
     * 提交一帧状态。
     *
     * @return `true` = 需要真的重绘；`false` = 同状态或抖动，**不要碰视图**
     */
    fun offer(next: LanTransferPageState, nowMs: Long): Boolean {
        val last = applied
        if (last == null) {
            commit(next, nowMs)
            return true
        }
        if (next == last) {
            // 抖回来了：之前的 pending 也就作废了
            pending = null
            return false
        }
        val prev = previous
        if (prev != null && next == prev && nowMs - appliedAtMs < holdMs) {
            // 刚离开的状态又回来了 —— 多半是轮询/回调的抖动，先不画
            pending = next
            return false
        }
        commit(next, nowMs)
        return true
    }

    /**
     * 被压住的 [pendingState] 还要等多久才能落定（毫秒）。
     *
     * @return `0` = 没有待复检的状态；否则 `> 0`
     */
    fun recheckInMs(nowMs: Long): Long {
        if (pending == null) return 0L
        val left = holdMs - (nowMs - appliedAtMs)
        return if (left > 0L) left else 1L
    }

    /**
     * 强制落定一帧（用户直接操作「启动 / 停止」时用）。
     *
     * 跳过同状态比较与抖动抑制：按钮点下去必须立刻有反馈；
     * 这一帧同时成为后续比较的基准，所以不会把闸门的状态留在旧值上。
     */
    fun force(next: LanTransferPageState, nowMs: Long) {
        commit(next, nowMs)
    }

    /** 页面重建 / 强制刷新时清空历史，避免拿上一页的状态做比较。 */
    fun reset() {
        applied = null
        previous = null
        pending = null
        appliedAtMs = 0L
    }

    private fun commit(next: LanTransferPageState, nowMs: Long) {
        previous = applied
        applied = next
        appliedAtMs = nowMs
        pending = null
    }

    companion object {
        /** 抖动抑制窗口：比一个轮询周期（700ms）略长。 */
        const val FLAP_HOLD_MS = 900L
    }
}
