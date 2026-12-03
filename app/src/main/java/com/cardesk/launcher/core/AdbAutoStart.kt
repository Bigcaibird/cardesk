package com.cardesk.launcher.core

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「开机自动 ADB」的执行端（修复 2.0.16-preview 真车反馈「自动 ADB 无效，需手动开启」）。
 *
 * ## 旧实现为什么在真机上无效
 *
 * 以前只有 [com.cardesk.launcher.BootReceiver] 里那段 `applyAdbAutoStart`：
 *
 * ```
 * enableDebug()      // 只写 development_settings_enabled / adb_enabled / 组件状态
 * enableWireless()   // 只写 service.adb.tcp.port 然后尝试 ctl.restart
 * ```
 *
 * 而设置页里**点一下就好使**的手动按钮走的是另一条链路
 * [AdbController.enableUsbSession]：
 *
 * ```
 * enableDebug()
 * enableUsb()        // ★ 把 USB 功能位切到 ADB（UsbManager.setCurrentFunctions）
 * 等待接口稳定
 * ```
 *
 * 差的正是带 ★ 的那一步。这台车机（Android 9 / MSM8996）上
 * `adb_enabled=1` 只是「允许调试」的开关，**adbd 进程本身要靠 USB 功能位切换才会被 init 拉起来**；
 * 自动链路只写设置、不切功能位，于是状态页显示「USB 调试：开启」，
 * 电脑却始终连不上 —— 用户只能再去点一次手动按钮。无线那条同理：
 * adbd 没起来时 `service.adb.tcp.port=5555` 写了也没人监听。
 *
 * ## 这一版补齐的四件事
 *
 * 1. **执行链路与手动按钮一致**：自动 = [AdbController.enableUsbSession]（调试开关 + USB 功能位）。
 * 2. **第二个触发点**：桌面冷启动也触发一次。这台车机冷启动**不发** `BOOT_COMPLETED`
 *    （4231 诊断包里一条「收到开机广播」都没有，[com.cardesk.launcher.ui.LauncherView]
 *    里已给驾驶模式 / 启停 / 热点补过同样的入口，ADB 一直漏着）。
 * 3. **一次开机只做一次**：两个触发点共用一份落盘记录（开机次数 + 开机内单调时钟），
 *    成功过就跳过；失败也留 2 分钟冷却，避免开机广播和桌面启动前后脚重复折腾 adbd。
 * 4. **做完要验、失败要响**：写成功不等于生效。这里会回读 `adb_enabled` / `adbd` /
 *    USB 功能位 / 5555 是否真的接受连接，不通过就退避重试（最多 [MAX_ATTEMPTS] 次），
 *    最终结果连同「第几次尝试、哪一段没确认」一起落日志、进诊断包
 *    （[describe] → `summary.txt` 的「---- 自动 ADB ----」段）。
 *
 * ## 触发入口
 *
 * | 入口 | 时机 |
 * | --- | --- |
 * | `BootReceiver` | 收到 `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` |
 * | `LauncherView` | 桌面冷启动（这台车机的主路径） |
 *
 * 真正的执行逻辑在 [AdbAutoRunner]：纯 Kotlin、无 Android 依赖，单测直接注入假实现
 * （见 `AdbAutoStartTest`）。
 */
object AdbAutoStart {

    /** 一次开机内最多尝试几轮（每轮都会重新走一遍「开调试 → 切 USB → 切端口」）。 */
    const val MAX_ATTEMPTS = 3

    /** 重试退避基数：第 n 轮失败后等 `n × 1.5s`（给系统 USB/adbd 状态机留出反应时间）。 */
    const val RETRY_BACKOFF_MS = 1_500L

    /**
     * 失败后，同一次开机内再次被触发时的冷却时间。
     *
     * 开机广播和桌面冷启动经常只差几秒；冷却期内直接跳过，
     * 免得第二轮在 adbd 还没稳定时又去切一次 USB 功能位。
     * 冷却过后（比如用户过一会儿手动重启了桌面）允许再试一次。
     */
    const val FAIL_RETRY_COOLDOWN_MS = 120_000L

    /** 判定「换了一次开机」时单调时钟回退的容差（毫秒）。 */
    const val BOOT_TOLERANCE_MS = 15_000L

    /** 触发来源：开机广播。 */
    const val TRIGGER_BOOT = "开机广播"

    /** 触发来源：桌面冷启动。 */
    const val TRIGGER_DESKTOP = "桌面启动"

    /** 同一时刻只允许一个实例在跑（开机广播与桌面启动可能前后脚到）。 */
    private val running = AtomicBoolean(false)

    /** 本进程最近一次的结果（诊断页/日志之外，给诊断包兜底用）。 */
    @Volatile
    var lastResult: AdbAutoRun? = null
        private set

    /** 按设置页的两个开关算出这一次要做什么。 */
    fun plan(adbAuto: Boolean, wirelessAuto: Boolean): AdbAutoPlan =
        AdbAutoPlan(autoDebug = adbAuto, autoWireless = wirelessAuto)

    /**
     * 触发一次自动 ADB（异步）。
     *
     * 两个入口都可以随时调：内部有「同一时刻只跑一个」+「一次开机只成功做一次」两道闸。
     */
    fun apply(context: Context, trigger: String) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val plan = plan(prefs.adbAuto, prefs.adbWirelessAuto)
        if (plan.empty) {
            Logx.d(LogTags.SYS, "自动 ADB 未开启，跳过", "trigger" to trigger)
            return
        }
        if (!running.compareAndSet(false, true)) {
            Logx.i(LogTags.SYS, "自动 ADB 正在执行，跳过本次触发", "trigger" to trigger)
            return
        }
        Thread({
            try {
                val runner = AdbAutoRunner(
                    actions = AndroidAdbAutoActions(app),
                    store = PrefsAdbAutoLatchStore(app),
                    bootCount = { readBootCount(app) },
                    bootMs = { SystemClock.elapsedRealtime() },
                    nowMs = { System.currentTimeMillis() },
                    sleeper = { ms -> runCatching { Thread.sleep(ms) } },
                )
                val result = runner.run(plan, trigger)
                lastResult = result
                logResult(trigger, result)
            } catch (t: Throwable) {
                Logx.w(LogTags.SYS, "自动 ADB 执行异常", t, "trigger" to trigger)
            } finally {
                running.set(false)
            }
        }, "adb-auto").apply {
            isDaemon = true
        }.start()
    }

    /**
     * 诊断文本（进 `summary.txt`）。
     *
     * 下一次真车诊断包里，这一段要能**直接回答**：
     * 开关是什么、上次谁触发的、试了几次、哪一段没确认、现在系统侧到底是什么状态。
     */
    fun describe(context: Context): String {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val sb = StringBuilder()
        sb.append("开关: 自动 ADB=").append(prefs.adbAuto)
            .append("  无线 ADB 自启=").append(prefs.adbWirelessAuto).append('\n')
        val latch = PrefsAdbAutoLatchStore(app).load()
        if (latch == null) {
            sb.append("上次尝试: (还没有记录)\n")
        } else {
            val same = AdbAutoRunner.sameBoot(latch, readBootCount(app), SystemClock.elapsedRealtime())
            sb.append("上次触发: ").append(latch.trigger)
                .append(" @ ").append(formatTime(latch.atMs))
                .append("（第 ").append(latch.bootCount).append(" 次开机，开机内 ")
                .append(latch.bootMs / 1000).append("s；")
                .append(if (same) "属于本次开机" else "属于上一次开机").append("）\n")
            sb.append("上次结果: ").append(if (latch.ok) "成功" else "失败")
                .append(" · 尝试 ").append(latch.attempts).append(" 次")
                .append(" · USB=").append(if (latch.usbVerified) "已确认" else "未确认")
                .append(" · 无线=").append(if (latch.wirelessVerified) "已确认" else "未确认")
                .append('\n')
            sb.append("上次详情: ").append(latch.title)
            if (latch.detail.isNotBlank()) sb.append(" — ").append(latch.detail)
            sb.append('\n')
        }
        runCatching {
            val backend = AdbBridge.AndroidAdbBackend(app)
            sb.append("当前: adb_enabled=")
                .append(backend.readSetting(AdbDebug.SETTING_ADB).orEmpty().ifEmpty { "<空>" })
                .append("  development_settings_enabled=")
                .append(backend.readSetting(AdbDebug.SETTING_DEV).orEmpty().ifEmpty { "<空>" })
                .append("  开发者页面=")
                .append(
                    if (backend.componentAvailable()) {
                        AdbDiagnostics.componentLabel(backend.componentState())
                    } else {
                        "不存在（已跳过）"
                    },
                )
                .append("  adbd=").append(backend.readProperty(AdbDebug.PROP_ADBD).ifEmpty { "<空>" })
                .append("  USB功能=")
                .append(AdbDiagnostics.usbFunctionsText(runCatching { backend.usbFunctions() }.getOrDefault(0L)))
                .append("  5555=").append(if (backend.portOpen()) "接受连接" else "未接受连接")
                .append('\n')
        }.onFailure {
            sb.append("当前状态读取失败: ").append(it.message).append('\n')
        }
        return sb.toString()
    }

    /** 日志：一次触发的最终结果（成功/失败都走 [AdbBridge.AdbRuntime.logOutcome]，便于 grep）。 */
    private fun logResult(trigger: String, result: AdbAutoRun) {
        val action = "自动 ADB（$trigger）"
        if (result.skipped) {
            Logx.i(
                LogTags.SYS,
                "自动 ADB 跳过",
                "action" to action,
                "reason" to result.title,
                "last" to result.detail,
            )
            return
        }
        AdbBridge.AdbRuntime.logOutcome(action, AdbOutcome(result.ok, result.title, result.detail))
        Logx.i(
            LogTags.SYS,
            "自动 ADB 校验",
            "action" to action,
            "attempts" to result.attempts,
            "usb" to result.usbVerified,
            "wireless" to result.wirelessVerified,
        )
    }

    /** 读「第几次开机」；读不到返回 -1（[AdbAutoRunner.sameBoot] 会退回单调时钟判断）。 */
    private fun readBootCount(app: Context): Int = runCatching {
        Settings.Global.getInt(app.contentResolver, "boot_count", -1)
    }.getOrDefault(-1)

    /** 时间戳 → `MM-dd HH:mm:ss`（诊断文本用，避免直接甩 epoch 毫秒）。 */
    internal fun formatTime(ms: Long): String =
        if (ms <= 0L) "(未知)" else SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    /**
     * 生产实现：把 [AdbController] 包成自动流程需要的几个动作。
     *
     * 「确认」一律查**系统真实状态**，不信 [AdbOutcome.ok]：
     * 写设置成功只代表 binder 收了，不代表 adbd 起来了。
     */
    private class AndroidAdbAutoActions(app: Context) : AdbAutoActions {

        private val controller = AdbBridge.AdbRuntime.controller(app)
        private val backend = AdbBridge.AndroidAdbBackend(app)

        override fun enableDebug(): AdbOutcome = controller.enableDebug()

        override fun enableUsb(): AdbOutcome = controller.enableUsb()

        override fun enableWireless(): AdbOutcome = controller.enableWirelessSession()

        override fun usbReady(): Boolean {
            val adb = runCatching { backend.readSetting(AdbDebug.SETTING_ADB) }.getOrNull()
            val dev = runCatching { backend.readSetting(AdbDebug.SETTING_DEV) }.getOrNull()
            if (adb != "1" || dev != "1") return false
            // adbd 已经在跑 → 调试通道真的通了（无线/有线都靠它）
            if (runCatching { backend.readProperty(AdbDebug.PROP_ADBD) }.getOrNull() == "running") return true
            // 否则看 USB 功能位里有没有 ADB —— 请求已生效也说明链路走通了
            val functions = runCatching { backend.usbFunctions() }.getOrDefault(0L)
            val adbBit = runCatching { backend.usbAdbFunction() }
                .getOrDefault(AdbDebug.USB_FUNCTION_ADB_FALLBACK)
            return functions and adbBit != 0L
        }

        override fun wirelessReady(): Boolean =
            runCatching { backend.portOpen() }.getOrDefault(false)

        override fun adbdState(): String =
            runCatching { backend.readProperty(AdbDebug.PROP_ADBD) }.getOrDefault("")
    }

    /**
     * 生产实现：把「上次做到哪」落盘到 `SharedPreferences(cardesk)`。
     *
     * 用落盘而不是内存：开机广播和桌面冷启动**可能不是同一个进程实例**
     * （广播先拉起进程 → 系统再拉桌面），内存记录会丢。
     */
    private class PrefsAdbAutoLatchStore(app: Context) : AdbAutoLatchStore {

        private val prefs = Prefs(app)

        override fun load(): AdbAutoLatch? {
            if (!prefs.flag(KEY_PRESENT)) return null
            return AdbAutoLatch(
                bootCount = prefs.intValue(KEY_BOOT_COUNT, -1),
                bootMs = prefs.longValue(KEY_BOOT_MS, 0L),
                atMs = prefs.longValue(KEY_AT, 0L),
                trigger = prefs.stringValue(KEY_TRIGGER, ""),
                ok = prefs.flag(KEY_OK),
                usbVerified = prefs.flag(KEY_USB),
                wirelessVerified = prefs.flag(KEY_WIRELESS),
                attempts = prefs.intValue(KEY_ATTEMPTS, 0),
                title = prefs.stringValue(KEY_TITLE, ""),
                detail = prefs.stringValue(KEY_DETAIL, ""),
            )
        }

        override fun save(latch: AdbAutoLatch) {
            prefs.setIntValue(KEY_BOOT_COUNT, latch.bootCount)
            prefs.setLongValue(KEY_BOOT_MS, latch.bootMs)
            prefs.setLongValue(KEY_AT, latch.atMs)
            prefs.setStringValue(KEY_TRIGGER, latch.trigger)
            prefs.setFlag(KEY_OK, latch.ok)
            prefs.setFlag(KEY_USB, latch.usbVerified)
            prefs.setFlag(KEY_WIRELESS, latch.wirelessVerified)
            prefs.setIntValue(KEY_ATTEMPTS, latch.attempts)
            prefs.setStringValue(KEY_TITLE, latch.title)
            prefs.setStringValue(KEY_DETAIL, latch.detail)
            prefs.setFlag(KEY_PRESENT, true)
        }
    }

    private const val KEY_PRESENT = "adb_auto_present"
    private const val KEY_BOOT_COUNT = "adb_auto_boot_count"
    private const val KEY_BOOT_MS = "adb_auto_boot_ms"
    private const val KEY_AT = "adb_auto_at"
    private const val KEY_TRIGGER = "adb_auto_trigger"
    private const val KEY_OK = "adb_auto_ok"
    private const val KEY_USB = "adb_auto_usb_ok"
    private const val KEY_WIRELESS = "adb_auto_wireless_ok"
    private const val KEY_ATTEMPTS = "adb_auto_attempts"
    private const val KEY_TITLE = "adb_auto_title"
    private const val KEY_DETAIL = "adb_auto_detail"
}

/** 这一次要做什么（直接对应设置页的两个开关）。 */
data class AdbAutoPlan(
    /** 「自动 ADB」：开调试开关，并把 USB 功能位切到 ADB（= 手动「开启 USB 调试」那条链路）。 */
    val autoDebug: Boolean,
    /** 「无线 ADB 自启」：再把端口切到 5555 并等它真的接受连接。 */
    val autoWireless: Boolean,
) {
    val empty: Boolean get() = !autoDebug && !autoWireless
}

/** 一次开机的执行结果（落盘 + 诊断包都读它）。 */
data class AdbAutoLatch(
    val bootCount: Int,
    val bootMs: Long,
    val atMs: Long,
    val trigger: String,
    val ok: Boolean,
    val usbVerified: Boolean,
    val wirelessVerified: Boolean,
    val attempts: Int,
    val title: String,
    val detail: String,
)

/** [AdbAutoRunner.run] 的返回值。 */
data class AdbAutoRun(
    /** 真正执行了（false = 被闸门跳过或没开开关）。 */
    val ran: Boolean,
    val ok: Boolean,
    val skipped: Boolean,
    val attempts: Int,
    val usbVerified: Boolean,
    val wirelessVerified: Boolean,
    /** 一句话结论（成功/失败/跳过原因）。 */
    val title: String,
    /** 细节，失败时写明卡在哪一段。 */
    val detail: String,
)

/** 「上次做到哪」的持久化。 */
interface AdbAutoLatchStore {
    fun load(): AdbAutoLatch?
    fun save(latch: AdbAutoLatch)
}

/**
 * 自动 ADB 需要的动作（抽成接口是为了单测能注入假实现，不碰真 USB/属性）。
 */
interface AdbAutoActions {
    /** 开调试开关（写 `development_settings_enabled` / `adb_enabled` / 开发者页面组件并回读）。 */
    fun enableDebug(): AdbOutcome

    /** 请求 USB 功能位切到 ADB。 */
    fun enableUsb(): AdbOutcome

    /** 切无线端口到 5555，并等它接受连接。 */
    fun enableWireless(): AdbOutcome

    /** 系统侧是否真的可调试：`adb_enabled=1` 且（adbd 在跑 或 USB 功能位含 ADB）。 */
    fun usbReady(): Boolean

    /** 5555 是否真的接受连接。 */
    fun wirelessReady(): Boolean

    /** adbd 属性（诊断/日志用）。 */
    fun adbdState(): String
}

/**
 * 自动 ADB 的执行器（纯逻辑）。
 *
 * 顺序与手动按钮保持一致：**开调试 → 切 USB 功能位 →（可选）切无线端口并等监听**。
 * 每一轮结束都回读系统状态，不通过就退避重试；全部失败时保留失败记录，
 * 让下一次诊断包能看出是「没触发」还是「触发了但 USB 这一步没成」。
 */
class AdbAutoRunner(
    private val actions: AdbAutoActions,
    private val store: AdbAutoLatchStore,
    private val bootCount: () -> Int,
    private val bootMs: () -> Long,
    private val nowMs: () -> Long,
    private val sleeper: (Long) -> Unit = {},
) {

    fun run(plan: AdbAutoPlan, trigger: String): AdbAutoRun {
        if (plan.empty) {
            return AdbAutoRun(
                ran = false, ok = false, skipped = true, attempts = 0,
                usbVerified = false, wirelessVerified = false,
                title = "自动 ADB 未开启", detail = "",
            )
        }
        val currentBootCount = bootCount()
        val currentBootMs = bootMs()
        val now = nowMs()
        val previous = store.load()
        if (previous != null && sameBoot(previous, currentBootCount, currentBootMs)) {
            if (previous.ok && covers(previous, plan)) {
                return skip(previous, "本次开机已自动开启")
            }
            val since = now - previous.atMs
            if (!previous.ok && since >= 0 && since < AdbAutoStart.FAIL_RETRY_COOLDOWN_MS) {
                return skip(previous, "距上次失败不足 ${AdbAutoStart.FAIL_RETRY_COOLDOWN_MS / 1000} 秒")
            }
        }

        var title = "自动 ADB 未完成"
        var detail = ""
        var usbVerified = false
        var wirelessVerified = false
        var attempt = 0
        while (attempt < AdbAutoStart.MAX_ATTEMPTS) {
            attempt++
            val debug = actions.enableDebug()
            if (!debug.ok) {
                title = debug.title
                detail = debug.detail
                if (attempt < AdbAutoStart.MAX_ATTEMPTS) sleeper(backoff(attempt))
                continue
            }
            if (plan.autoDebug) {
                // ★ 旧自动链路缺的就是这一步：只写 adb_enabled 不会让 adbd 起来
                val usb = actions.enableUsb()
                if (!usb.ok) {
                    title = usb.title
                    detail = usb.detail
                }
            }
            if (plan.autoWireless) {
                var wireless = actions.enableWireless()
                if (!wireless.ok) {
                    title = wireless.title
                    detail = wireless.detail
                }
                // 只开无线时：adbd 可能还没被拉起来（tcp.port 写了也没人监听）。
                // 借一次 USB 功能位点火（enableUsb 会先存原值快照），再切端口。
                if (!actions.wirelessReady() && !plan.autoDebug) {
                    val kick = actions.enableUsb()
                    if (kick.ok) {
                        wireless = actions.enableWireless()
                        if (!wireless.ok) {
                            title = wireless.title
                            detail = wireless.detail
                        }
                    }
                }
            }
            usbVerified = actions.usbReady()
            wirelessVerified = actions.wirelessReady()
            if ((!plan.autoDebug || usbVerified) && (!plan.autoWireless || wirelessVerified)) {
                val latch = AdbAutoLatch(
                    bootCount = currentBootCount,
                    bootMs = currentBootMs,
                    atMs = now,
                    trigger = trigger,
                    ok = true,
                    usbVerified = usbVerified,
                    wirelessVerified = wirelessVerified,
                    attempts = attempt,
                    title = "自动 ADB 已开启",
                    detail = successDetail(plan, attempt),
                )
                store.save(latch)
                return AdbAutoRun(
                    ran = true, ok = true, skipped = false, attempts = attempt,
                    usbVerified = usbVerified, wirelessVerified = wirelessVerified,
                    title = latch.title, detail = latch.detail,
                )
            }
            if (attempt < AdbAutoStart.MAX_ATTEMPTS) sleeper(backoff(attempt))
        }

        val failTitle = title.ifBlank { "自动 ADB 未完成" }
        val failDetail = buildString {
            append("共尝试 ").append(attempt).append(" 次仍未通过校验")
            if (detail.isNotBlank()) append("：").append(detail)
            append("（adb=").append(if (usbVerified) "已确认" else "未确认")
            append("，无线=").append(if (wirelessVerified) "已确认" else "未确认")
            append("，adbd=").append(actions.adbdState().ifBlank { "<空>" }).append("）")
        }
        store.save(
            AdbAutoLatch(
                bootCount = currentBootCount,
                bootMs = currentBootMs,
                atMs = now,
                trigger = trigger,
                ok = false,
                usbVerified = usbVerified,
                wirelessVerified = wirelessVerified,
                attempts = attempt,
                title = failTitle,
                detail = failDetail,
            ),
        )
        return AdbAutoRun(
            ran = true, ok = false, skipped = false, attempts = attempt,
            usbVerified = usbVerified, wirelessVerified = wirelessVerified,
            title = failTitle, detail = failDetail,
        )
    }

    private fun successDetail(plan: AdbAutoPlan, attempt: Int): String = buildString {
        append("第 ").append(attempt).append(" 次尝试通过校验")
        append("；调试开关已开启")
        if (plan.autoDebug) append("；USB 功能位已切到 ADB")
        append("；adbd=").append(actions.adbdState().ifBlank { "<空>" })
        if (plan.autoWireless) append("；本机 5555 接受连接")
    }

    private fun skip(previous: AdbAutoLatch, reason: String) = AdbAutoRun(
        ran = false,
        ok = previous.ok,
        skipped = true,
        attempts = 0,
        usbVerified = previous.usbVerified,
        wirelessVerified = previous.wirelessVerified,
        title = reason,
        detail = "上次：${previous.title} @${AdbAutoStart.formatTime(previous.atMs)}（${previous.trigger}，" +
            "第 ${previous.attempts} 次尝试）",
    )

    private fun backoff(attempt: Int): Long = AdbAutoStart.RETRY_BACKOFF_MS * attempt

    companion object {

        /**
         * 落盘记录是不是**本次开机**留下的。
         *
         * 三重判据，缺一不可（照抄启停那套踩过的坑）：
         * 1. `boot_count` 读得到且不一致 → 换开机了；
         * 2. 单调时钟（`elapsedRealtime`）比重启前还小 → 换开机了（重启会归零）；
         * 3. 两个都读不到（`-1` / 0）时保守地认为是同一次开机 —— 宁可少跑一次，
         *    也不要在同一次开机里反复切 USB 功能位。
         */
        fun sameBoot(latch: AdbAutoLatch, bootCountNow: Int, bootMsNow: Long): Boolean {
            if (latch.bootCount >= 0 && bootCountNow >= 0 && latch.bootCount != bootCountNow) return false
            if (bootMsNow < latch.bootMs - AdbAutoStart.BOOT_TOLERANCE_MS) return false
            return true
        }

        /** 上次的成功记录是否覆盖了这次要做的两段。 */
        fun covers(latch: AdbAutoLatch, plan: AdbAutoPlan): Boolean =
            (!plan.autoDebug || latch.usbVerified) &&
                (!plan.autoWireless || latch.wirelessVerified)
    }
}
