package com.cardesk.launcher.vehicle

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 「开机自动关闭启停」的执行端（BUG-20261130-01，第二次修复）。
 *
 * ## 第一次修复（11-30）解决了什么
 *
 * 以前只有 [com.cardesk.launcher.BootReceiver] 监听 `BOOT_COMPLETED`，而这台车机
 * 冷启动时**不发**开机广播（诊断包里一条「收到开机广播」都没有），
 * 于是补了「桌面启动」这个入口，两个入口统一走 [shouldRun] + 10 分钟冷却。
 *
 * ## 第二次修复（12-02）解决了什么
 *
 * 真车复测（2026-12-02 18:29）用户反馈「启停不会自动关闭」依然存在。
 * 诊断包 `summary.txt` 把时间线钉死了：
 *
 * ```
 * enabled:    true
 * lastAt:     1796207418156   → 2026-12-02 18:30:18（上一次点火循环）
 * lastResult: 已自动关闭启停
 * 本次启动:   boot=1984480ms  → 设备 18:30:52 开机
 * 当前进程:   total=1963283ms → 桌面 18:31:13 起来
 * ```
 *
 * 桌面 18:31:13 触发时，`now - lastAt` 只有 **55 秒** < 10 分钟冷却，
 * 于是 [apply] **在读车况之前**就 `return` 了 —— 这一整个点火循环
 * （发动机重启后 ISS 会自己回到「开」）再没有第二次机会。
 *
 * 三个根因，缺一不可：
 *
 * 1. **冷却跨重启存活**。原来只用墙上时钟判冷却，隐含假设「重启后墙上时钟会跳到当前时间」，
 *    实际重启不开机也在走时。现在记录一组**开机标记** [BootMark]（开机次数 + 开机内单调时钟 +
 *    推算出的开机时刻），重启过就直接作废冷却。
 * 2. **写成功 ≠ 生效**。车机收下指令但没执行时 `writeFunction` 也返回 true，
 *    上一版只信返回值。现在交给 [IssApplyLoop]：写完**回读确认**，没确认就退避重试。
 * 3. **一次读数就下结论**。冷启动时 `PaSsActivation` 信号还没上来，厂商返回默认值 1，
 *    此时写下去大概率被丢。现在先等信号**明确可读**，读完再判；等不到也照写
 *    （宁可补一刀，不能什么都不做）。
 *
 * 另外补了一个**低频兜底**（[guard]）：桌面在的时候每 20 秒顺手看一眼，
 * 发现启停又开着（发动机重启等场景会重置它）就再关一次。
 * 没有它，冷启动那一次失败就要等下一次开机 —— 用户看到的就是「整个行程都没关」。
 *
 * ## 触发入口
 *
 * | 入口 | 时机 |
 * | --- | --- |
 * | `BootReceiver` | 收到 `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` |
 * | `LauncherView` | 桌面冷启动（这台车机的主路径） |
 * | [guard] | 桌面存活期间每 20 秒一次的低频兜底 |
 */
object IssAutoStart {

    /** 等车控通道就绪的最长时间（毫秒）。 */
    const val WAIT_TIMEOUT_MS = 30_000L

    /** 轮询间隔（毫秒）。 */
    const val WAIT_POLL_MS = 500L

    /**
     * 等「启停状态明确可读」的最长时间（毫秒）。
     *
     * 冷启动时功能号在、信号还没上来，厂商返回默认值 1；
     * 这段时间的写入基本会被车机丢掉，所以值得等一等。
     * 等不到也照写 —— 只是别把「等」当成「不做」。
     */
    const val SIGNAL_READY_TIMEOUT_MS = 10_000L

    /** 已经确认关闭之后的冷却时间（10 分钟）：别反复戳车机。 */
    const val COOLDOWN_MS = 10 * 60 * 1000L

    /** 「上次没确认」时的第一档退避（60 秒），后面按 [backoffMs] 翻倍。 */
    const val RETRY_COOLDOWN_MS = 60_000L

    /** 兜底巡检的最小间隔（毫秒）。 */
    const val GUARD_INTERVAL_MS = 20_000L

    /**
     * 判定「换了一次开机」的容差（毫秒）。
     *
     * 开机时刻是按 `墙上时钟 - 开机内时长` 推算的，会因为 NTP 校时/时钟精度有小幅抖动，
     * 所以只认「**后移超过 15 秒**」这种不可能在一次开机内出现的漂移；
     * 真车从关机到桌面起来至少要几十秒，够区分。
     */
    const val BOOT_TOLERANCE_MS = 15_000L

    /** 触发来源：开机广播。 */
    const val TRIGGER_BOOT = "开机广播"

    /** 触发来源：桌面启动。 */
    const val TRIGGER_DESKTOP = "桌面启动"

    /** 触发来源：桌面存活期间的低频巡检。 */
    const val TRIGGER_GUARD = "车控轮询"

    /** 开机次数读不到时的哨兵值。 */
    const val UNKNOWN_BOOT_COUNT = -1

    /** 同一时刻只允许一个实例在跑（开机广播和桌面启动可能前后脚到）。 */
    private val running = AtomicBoolean(false)

    /** 上一次巡检的时刻（`elapsedRealtime`）。 */
    private val lastGuardAt = AtomicLong(0L)

    /**
     * 「这是哪一次开机」的三重证据。
     *
     * 为什么不能只用其中一个：
     *
     * - 只用 `elapsedRealtime`：**会漏**。上一轮记录在开机后第 5 秒，
     *   重启后新进程在第 21 秒启动，`21s > 5s`，单调时钟倒退这个判据不成立 ——
     *   恰好就是 BUG-20261130-01 的真实时序（18:30:18 记 + 18:31:13 触发）。
     * - 只用墙上时钟：重启后时钟几乎不变，判不出来（这正是老版本的错）。
     * - 只用 `BOOT_COUNT`：个别固件/权限收紧时读不到。
     *
     * 三个一起看，任一能证明「换了一次开机」就作废冷却。
     *
     * @param bootCount `Settings.Global.BOOT_COUNT`；[UNKNOWN_BOOT_COUNT] = 读不到
     * @param uptimeMs 记录时的 `SystemClock.elapsedRealtime()`
     * @param bootAtMs 推算的开机**墙上时钟**（`now - uptimeMs`）；0 = 判不了
     */
    data class BootMark(
        val bootCount: Int,
        val uptimeMs: Long,
        val bootAtMs: Long,
    ) {
        companion object {
            /** 从系统当前值构造。 */
            fun now(context: Context?): BootMark {
                val uptime = SystemClock.elapsedRealtime()
                val wall = System.currentTimeMillis()
                val count = context?.let {
                    runCatching {
                        Settings.Global.getInt(it.contentResolver, Settings.Global.BOOT_COUNT, UNKNOWN_BOOT_COUNT)
                    }.getOrDefault(UNKNOWN_BOOT_COUNT)
                } ?: UNKNOWN_BOOT_COUNT
                return BootMark(count, uptime, wall - uptime)
            }
        }
    }

    // ------------------------------------------------------------------ 纯逻辑（单测直接调）

    /**
     * 冷却窗口过没过（**只看墙上时钟**，兼容旧口径）。
     *
     * 新代码请用 [cooldownElapsed] 的 [BootMark] 重载 —— 这个重载判不了「中间重启过」。
     */
    fun cooldownElapsed(lastAt: Long, now: Long): Boolean =
        lastAt <= 0L || now - lastAt >= COOLDOWN_MS

    /**
     * 上次执行之后是不是**换过一次开机**。
     *
     * 三条判据任一成立即可（见 [BootMark] 的注释）。
     */
    fun rebootedSince(last: BootMark, now: BootMark, toleranceMs: Long = BOOT_TOLERANCE_MS): Boolean {
        // 1. 开机次数变了：最硬的证据
        if (last.bootCount != UNKNOWN_BOOT_COUNT && now.bootCount != UNKNOWN_BOOT_COUNT &&
            last.bootCount != now.bootCount
        ) {
            return true
        }
        // 2. 开机内单调时钟倒退：只可能是重启（或时钟被复位）
        if (last.uptimeMs > 0L && now.uptimeMs + toleranceMs < last.uptimeMs) return true
        // 3. 推算出的开机时刻明显后移：中间隔了一次关机
        if (last.bootAtMs > 0L && now.bootAtMs > last.bootAtMs + toleranceMs) return true
        return false
    }

    /**
     * 这次的冷却窗口有多长（毫秒）。
     *
     * 三档，按「我们对上一次执行有多确定」降级：
     *
     * 1. 上一次没回读确认（`unconfirmed > 0`）→ 指数退避 60s/120s/240s/… 封顶 10 分钟；
     * 2. 回读明确显示**还开着**（发动机重启把它重置了）→ 60 秒后重试，别等十分钟；
     * 3. 其它（读不到 / 上次已确认关闭）→ 正常 10 分钟。
     */
    fun effectiveCooldownMs(state: IssControl.State?, unconfirmed: Int): Long = when {
        unconfirmed > 0 -> backoffMs(unconfirmed)
        state?.isOn == true -> RETRY_COOLDOWN_MS
        else -> COOLDOWN_MS
    }

    /**
     * 连续失败 [unconfirmed] 次后的退避时长：60s × 2^(n-1)，封顶 [COOLDOWN_MS]。
     *
     * `unconfirmed <= 0` 时返回 0（表示没有退避这回事）。
     */
    fun backoffMs(unconfirmed: Int): Long {
        if (unconfirmed <= 0) return 0L
        val shift = (unconfirmed - 1).coerceIn(0, 10)
        return (RETRY_COOLDOWN_MS shl shift).coerceAtMost(COOLDOWN_MS)
    }

    /**
     * 距冷却结束还剩多久（毫秒）；`<= 0` = 已经可以执行。
     *
     * @param lastAt 上次尝试的墙上时钟
     * @param last 上次尝试时的开机标记
     * @param now 当前开机标记
     * @param cooldownMs 冷却窗口长度（见 [effectiveCooldownMs]）
     */
    fun cooldownRemainingMs(
        lastAt: Long,
        last: BootMark,
        now: BootMark,
        cooldownMs: Long = COOLDOWN_MS,
    ): Long {
        if (lastAt <= 0L) return 0L
        // 上一次记录属于上一次开机 → 冷却作废（BUG-20261130-01 的根因）
        if (rebootedSince(last, now)) return 0L
        // 夹在 [0, cooldownMs]：老版本留下的记录没有开机标记，
        // 万一撞上 RTC 复位（墙上时钟比 lastAt 还早），差值会是负数、
        // 剩余时间反而算成好几天 —— 封顶一个窗口，最多再等十分钟。
        return (cooldownMs - (now.bootAtMs + now.uptimeMs - lastAt)).coerceIn(0L, cooldownMs)
    }

    /** 冷却窗口过没过（带开机标记判定）。 */
    fun cooldownElapsed(
        lastAt: Long,
        last: BootMark,
        now: BootMark,
        cooldownMs: Long = COOLDOWN_MS,
    ): Boolean = cooldownRemainingMs(lastAt, last, now, cooldownMs) <= 0L

    /**
     * 当前是否**确凿**已处于关闭状态。
     *
     * 只有读出确凿已关闭（`isOn == false`）才认为无需重复下发；
     * `isOn == null`（读不到 / 信号缺失被默认成 1）或 `true`（开着）都需要执行写入。
     */
    fun alreadyClosed(state: IssControl.State?): Boolean = state?.isOn == false

    /**
     * 启停状态是不是**明确可读**。
     *
     * `isOn != null` 才算 —— 也就是「读到 0」或「读到 1 且固件确认有这条信号」。
     * 冷启动那几秒通常都是 `null`，值得等信号上来再写。
     */
    fun isReadable(state: IssControl.State?): Boolean = state?.isOn != null

    /**
     * 这次要不要执行自动关闭启停。
     *
     * @param enabled 开关（`iss_keep_enabled`）
     * @param currentState 当前读到的状态（null = 尚未读到或通道未就绪）
     * @param lastAt 上次尝试的墙上时钟
     * @param last 上次尝试时的开机标记
     * @param now 当前开机标记
     * @param unconfirmed 连续「下发但没确认」的次数
     */
    fun shouldRun(
        enabled: Boolean,
        currentState: IssControl.State?,
        lastAt: Long,
        last: BootMark,
        now: BootMark,
        unconfirmed: Int = 0,
    ): Boolean = enabled &&
        !alreadyClosed(currentState) &&
        cooldownElapsed(lastAt, last, now, effectiveCooldownMs(currentState, unconfirmed))

    /**
     * 这次要不要执行（旧签名，只按 10 分钟冷却判）。
     *
     * 保留给老调用点与老单测；新代码用带 [BootMark] 的那个。
     */
    fun shouldRun(
        enabled: Boolean,
        currentState: IssControl.State?,
        lastAt: Long,
        now: Long,
    ): Boolean = enabled && !alreadyClosed(currentState) && cooldownElapsed(lastAt, now)

    /**
     * 跳过执行的原因（排障与日志用）。
     */
    fun skipReason(
        enabled: Boolean,
        currentState: IssControl.State?,
        lastAt: Long,
        last: BootMark,
        now: BootMark,
        unconfirmed: Int = 0,
    ): String {
        if (!enabled) return "开关关闭"
        if (alreadyClosed(currentState)) return "启停已确凿关闭"
        val cooldown = effectiveCooldownMs(currentState, unconfirmed)
        val remain = cooldownRemainingMs(lastAt, last, now, cooldown)
        return if (remain > 0L) {
            "冷却中（还剩 ${remain}ms，窗口 ${cooldown}ms，未确认 ${unconfirmed} 次）"
        } else {
            ""
        }
    }

    /** [skipReason] 的旧签名（只按 10 分钟冷却判）。 */
    fun skipReason(
        enabled: Boolean,
        currentState: IssControl.State?,
        lastAt: Long,
        now: Long,
    ): String = when {
        !enabled -> "开关关闭"
        alreadyClosed(currentState) -> "启停已确凿关闭"
        !cooldownElapsed(lastAt, now) -> "冷却中（距上次 ${now - lastAt}ms）"
        else -> ""
    }

    /**
     * 点火状态算不算「可以下发了」。
     *
     * 未通电 / 已熄火 / 离车时不写（车机马上就睡了，写了也白写）；
     * 不知道就放行 —— 宁可多试一次，也不要因为读不到点火状态而整段不执行。
     */
    fun isPowered(ignitionState: Int?): Boolean = when (ignitionState) {
        null -> true
        AdaptapiSensors.IGNITION_ACTIVE,
        AdaptapiSensors.IGNITION_DRIVING,
        -> true
        else -> false
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 异步触发一次「自动关闭启停」。
     *
     * @param trigger 触发来源，只进日志/诊断，便于分辨是哪条路生效
     * @param quiet 低频巡检用：不执行时**不打日志**，免得日志被「本次不执行」刷屏
     */
    fun apply(context: Context, trigger: String, quiet: Boolean = false) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        if (!prefs.issKeepEnabled) {
            if (!quiet) Logx.d(LogTags.VEHICLE, "自动关闭启停：开关关闭", "trigger" to trigger)
            return
        }
        // 开机广播和桌面启动可能前后脚到：串行化，后到的那个直接放弃
        if (!running.compareAndSet(false, true)) {
            if (!quiet) {
                Logx.i(
                    LogTags.VEHICLE,
                    "自动关闭启停：上一次还在执行，本次跳过",
                    "trigger" to trigger,
                )
            }
            return
        }
        Thread {
            try {
                runOnce(app, prefs, trigger, quiet)
            } catch (t: Throwable) {
                Logx.w(LogTags.VEHICLE, "自动关闭启停执行异常", t, "trigger" to trigger)
            } finally {
                running.set(false)
            }
        }.apply {
            name = "iss-auto-start"
            isDaemon = true
        }.start()
    }

    /**
     * 低频兜底巡检：桌面活着的时候每 [GUARD_INTERVAL_MS] 顺手看一眼。
     *
     * ## 为什么需要它
     *
     * 冷启动只有**一次**机会：那一次要是被冷却挡住、或者写下去被车机丢了，
     * 这一整个点火循环就再没人管了 —— 正是 12-02 诊断包里的样子。
     *
     * 巡检本身很便宜：有 20 秒节流，且 [apply] 读到「已确凿关闭」就直接返回
     * （一次读 = 两次 binder 往返，与采样器每秒几十次读取相比可以忽略）。
     *
     * @param ignitionState 当前点火状态（`AdaptapiSensors.IGNITION_*`）；
     *        `null` = 不知道（放行），明确的熄火态则跳过，没必要在停车时戳车机
     */
    fun guard(
        context: Context,
        trigger: String = TRIGGER_GUARD,
        ignitionState: Int? = null,
        nowUptime: Long = SystemClock.elapsedRealtime(),
    ) {
        if (!isPowered(ignitionState)) return
        if (!Prefs(context.applicationContext).issKeepEnabled) return
        val last = lastGuardAt.get()
        if (last != 0L && nowUptime >= last && nowUptime - last < GUARD_INTERVAL_MS) return
        if (!lastGuardAt.compareAndSet(last, nowUptime)) return
        apply(context, trigger, quiet = true)
    }

    /** 一次完整的执行（在后台线程上跑）。 */
    private fun runOnce(app: Context, prefs: Prefs, trigger: String, quiet: Boolean) {
        // 主动 init 一次：桌面（LauncherView）不一定已经起来。
        // `VehicleController.init` 本身幂等（`if (initialized) return`）。
        runCatching { VehicleController.init(app, prefs) }
            .onFailure { Logx.w(LogTags.VEHICLE, "自动关闭启停：初始化车控失败", it) }

        val gw = awaitGateway()
        if (gw == null) {
            record(prefs, "失败：车控通道超时未连上", confirmed = false, unconfirmed = prefs.issAutoUnconfirmed + 1)
            Logx.w(LogTags.VEHICLE, "自动关闭启停：车控通道超时未连上", "trigger" to trigger)
            return
        }

        // 等信号明确可读：冷启动时功能号在、信号还没上来，这时候写基本会被丢
        if (!awaitIssReadable(gw)) {
            Logx.w(
                LogTags.VEHICLE,
                "自动关闭启停：等不到明确的启停信号，仍然尝试下发",
                "trigger" to trigger,
                "waitedMs" to SIGNAL_READY_TIMEOUT_MS,
            )
        }

        val current = IssControl.read(gw)
        val now = BootMark.now(app)
        val lastAt = prefs.issAutoLastAt
        val last = prefs.issAutoLastBootMark()
        val unconfirmed = prefs.issAutoUnconfirmed

        if (!shouldRun(true, current, lastAt, last, now, unconfirmed)) {
            val why = skipReason(true, current, lastAt, last, now, unconfirmed)
            if (!quiet && why != "启停已确凿关闭") {
                Logx.i(
                    LogTags.VEHICLE,
                    "自动关闭启停：本次不执行",
                    "trigger" to trigger,
                    "current" to current.label(),
                    "reason" to why,
                    "rebooted" to rebootedSince(last, now),
                )
            }
            return
        }

        // 时间戳先记：两个入口并发时有一个能看到「刚试过」
        prefs.issAutoLastAt = System.currentTimeMillis()
        prefs.issAutoSaveBootMark(now)

        val outcome = IssApplyLoop(
            write = { runCatching { IssControl.write(gw, false) }.getOrDefault(false) },
            read = { runCatching { IssControl.read(gw, log = false) }.getOrNull() },
        ).run()

        if (outcome.confirmed) {
            val done = BootMark.now(app)
            prefs.issAutoLastAt = System.currentTimeMillis()
            prefs.issAutoSaveBootMark(done)
            record(prefs, "已自动关闭启停", confirmed = true, unconfirmed = 0)
            Logx.i(
                LogTags.VEHICLE,
                "自动关闭启停：结果",
                "trigger" to trigger,
                "ok" to true,
                "attempts" to outcome.attempts,
                "current" to current.label(),
                "rebooted" to rebootedSince(last, done),
            )
        } else {
            val tries = unconfirmed + 1
            val message = if (outcome.written) {
                "已下发启停指令，但回读没确认已关闭"
            } else {
                "失败：启停指令没发出去"
            }
            record(prefs, message, confirmed = false, unconfirmed = tries)
            Logx.w(
                LogTags.VEHICLE,
                "自动关闭启停：结果未确认",
                "trigger" to trigger,
                "written" to outcome.written,
                "attempts" to outcome.attempts,
                "unconfirmed" to tries,
                "nextRetryMs" to backoffMs(tries),
            )
        }
    }

    /**
     * 等车控通道就绪（最多 [WAIT_TIMEOUT_MS]）。
     */
    private fun awaitGateway(): VehicleGateway? {
        var waited = 0L
        while (waited < WAIT_TIMEOUT_MS) {
            val gw = if (VehicleController.initialized) {
                runCatching { VehicleController.gateway }.getOrNull()
            } else {
                null
            }
            if (gw != null && runCatching { gw.isServiceConnected() }.getOrDefault(false)) {
                return gw
            }
            Thread.sleep(WAIT_POLL_MS)
            waited += WAIT_POLL_MS
        }
        return null
    }

    /**
     * 等「启停状态明确可读」（最多 [SIGNAL_READY_TIMEOUT_MS]）。
     *
     * @return `true` = 读到了 `isOn != null`；`false` = 等超时了
     */
    private fun awaitIssReadable(gw: VehicleGateway): Boolean {
        var waited = 0L
        while (waited < SIGNAL_READY_TIMEOUT_MS) {
            val state = runCatching { IssControl.read(gw, log = false) }.getOrNull()
            if (isReadable(state)) return true
            Thread.sleep(WAIT_POLL_MS)
            waited += WAIT_POLL_MS
        }
        return false
    }

    /** 记一笔结果，供诊断包查看（用户报「无效」时一眼能看出跑到哪一步）。 */
    private fun record(prefs: Prefs, message: String, confirmed: Boolean, unconfirmed: Int) {
        runCatching {
            prefs.issAutoLastResult = message
            prefs.issAutoLastConfirmed = confirmed
            prefs.issAutoUnconfirmed = unconfirmed
        }.onFailure { Logx.w(LogTags.VEHICLE, "记录自动关闭启停结果失败", it) }
    }
}

/** 上次尝试的开机标记（老版本没记过 → 三个字段都拿不到，只能退化到墙上时钟判定）。 */
internal fun Prefs.issAutoLastBootMark(): IssAutoStart.BootMark = IssAutoStart.BootMark(
    bootCount = issAutoLastBootCount,
    uptimeMs = issAutoLastUptime,
    bootAtMs = issAutoLastBootAt,
)

/** 记下这次尝试属于哪次开机。 */
internal fun Prefs.issAutoSaveBootMark(mark: IssAutoStart.BootMark) {
    issAutoLastUptime = mark.uptimeMs
    issAutoLastBootCount = mark.bootCount
    issAutoLastBootAt = mark.bootAtMs
}
