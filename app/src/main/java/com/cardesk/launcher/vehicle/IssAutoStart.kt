package com.cardesk.launcher.vehicle

import android.content.Context
import com.cardesk.launcher.core.Prefs
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 「开机自动关闭启停」的执行端（修复 BUG-20261130-01）。
 *
 * ## 为什么以前经常无效
 *
 * 1. **入口单一**：以前只在 [com.cardesk.launcher.BootReceiver] 监听 `BOOT_COMPLETED` 广播，
 *    而领克等车机（如 01-820A-753）冷启动时极常不向普通/桌面应用发送开机广播；
 *    桌面作为 HOME 应用冷起后，[com.cardesk.launcher.ui.LauncherView] 只执行了驾驶模式与热点自动启动，
 *    却完全没有触发启停自动关闭。
 * 2. **缺少状态与冷却追踪**：以前没有记录上次执行时间与结果，诊断包里无法获知执行详情，
 *    也缺乏结构化的冷却控制。
 *
 * ## 触发入口与规则
 *
 * 1. **开机广播**（`BootReceiver`）；
 * 2. **桌面启动**（`LauncherView` 冷起）；
 * 3. 两个入口统一由 [shouldRun] 校验：开关是否开启、是否已处于关闭状态、是否在 10 分钟冷却期内；
 * 4. 轮询等待车控通道就绪（最多 30s）；
 * 5. 执行完成后记录结果到 Prefs，并在系统诊断中输出。
 */
object IssAutoStart {

    /** 等车控通道就绪的最长时间（毫秒）。 */
    const val WAIT_TIMEOUT_MS = 30_000L

    /** 轮询间隔（毫秒）。 */
    const val WAIT_POLL_MS = 500L

    /** 自动执行的冷却时间（10分钟）。 */
    const val COOLDOWN_MS = 10 * 60 * 1000L

    /**
     * 冷却窗口过没过。
     */
    fun cooldownElapsed(lastAt: Long, now: Long): Boolean =
        lastAt <= 0L || now - lastAt >= COOLDOWN_MS

    /**
     * 当前是否确凿已处于关闭状态。
     *
     * 只有读出确凿已关闭（isOn == false）才认为无需重复下发；
     * 若 isOn 为 null（读不到 / 未知）或 true（开着），都需要执行写入。
     */
    fun alreadyClosed(state: IssControl.State?): Boolean =
        state?.isOn == false

    /**
     * 这次要不要执行自动关闭启停。
     *
     * @param enabled 开关（`iss_keep_enabled`）
     * @param currentState 当前读到的状态（null = 尚未读到或通道未就绪）
     * @param lastAt 上次执行时间戳
     * @param now 当前时间戳
     */
    fun shouldRun(
        enabled: Boolean,
        currentState: IssControl.State?,
        lastAt: Long,
        now: Long,
    ): Boolean = enabled &&
        !alreadyClosed(currentState) &&
        cooldownElapsed(lastAt, now)

    /**
     * 跳过执行的原因（排障与日志用）。
     */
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
     * 异步触发一次「自动关闭启停」。
     *
     * @param trigger 触发来源（`开机广播` / `桌面启动`）
     */
    fun apply(context: Context, trigger: String) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        if (!prefs.issKeepEnabled) {
            Logx.d(LogTags.VEHICLE, "自动关闭启停：开关关闭", "trigger" to trigger)
            return
        }

        val now = System.currentTimeMillis()
        val lastAt = prefs.issAutoLastAt
        if (!cooldownElapsed(lastAt, now)) {
            Logx.i(
                LogTags.VEHICLE,
                "自动关闭启停：冷却中，跳过",
                "trigger" to trigger,
                "sinceLastMs" to (now - lastAt),
            )
            return
        }

        Thread {
            runCatching {
                runCatching { VehicleController.init(app, prefs) }
                    .onFailure { Logx.w(LogTags.VEHICLE, "自动关闭启停：初始化车控失败", it) }

                val gw = awaitGateway()
                if (gw == null) {
                    record(prefs, "失败：车控通道超时未连上")
                    Logx.w(LogTags.VEHICLE, "自动关闭启停：车控通道超时未连上", "trigger" to trigger)
                    return@runCatching
                }

                val current = IssControl.read(gw)
                val at = System.currentTimeMillis()
                val previous = prefs.issAutoLastAt
                if (!shouldRun(true, current, previous, at)) {
                    val why = skipReason(true, current, previous, at)
                    Logx.i(
                        LogTags.VEHICLE,
                        "自动关闭启停：本次不执行",
                        "trigger" to trigger,
                        "current" to current.label(),
                        "reason" to why,
                    )
                    return@runCatching
                }

                // 冷却从这次执行下发开始算，避免短时间内多次重复戳车机
                prefs.issAutoLastAt = at
                VehicleController.setIssEnabled(false) { ok, msg ->
                    record(prefs, if (ok) "已自动关闭启停" else msg)
                    Logx.i(
                        LogTags.VEHICLE,
                        "自动关闭启停：结果",
                        "trigger" to trigger,
                        "ok" to ok,
                        "message" to msg,
                    )
                }
            }.onFailure {
                Logx.w(LogTags.VEHICLE, "自动关闭启停执行异常", it, "trigger" to trigger)
            }
        }.apply {
            name = "iss-auto-start"
            isDaemon = true
        }.start()
    }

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

    private fun record(prefs: Prefs, message: String) {
        runCatching {
            prefs.issAutoLastResult = message
        }.onFailure { Logx.w(LogTags.VEHICLE, "记录自动关闭启停结果失败", it) }
    }
}
