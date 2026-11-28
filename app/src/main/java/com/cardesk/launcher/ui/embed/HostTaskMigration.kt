package com.cardesk.launcher.ui.embed

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import com.cardesk.launcher.core.HostTaskMigrator
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 把承载应用的 task **搬到**我们的 VirtualDisplay 上（第141轮，Android 侧）。
 *
 * ## 这件事的定位
 *
 * **不是**改启动路径，而是**启动之后补一脚**。
 *
 * 启动路径（顺序、旗标、Intent）保持车机验证过的样子，一个字不改；
 * 这里只在启动之后看一眼：
 *
 * - 承载应用的 task **已经在**我们的虚拟屏上 → **什么都不做**；
 * - **不在** → 搬到我们的虚拟屏上。
 *
 * 为什么要补这一脚（第140轮实测取证）：
 *
 * | 环境 | 启动后 task 落在哪 | 画中画 |
 * |---|---|---|
 * | 车机（真机 ROM） | 我们的虚拟屏 ✓ | 正常 |
 * | **AOSP 9 官方模拟器** | **默认显示器（display 0）** ✗ | **全屏抢屏**，画中画一块黑 |
 *
 * AOSP 9 落回主屏的根因在 AMS 源码里：
 * `ActivityStackSupervisor.findTaskLocked(r, displayId)` **跨所有 display**
 * 找 affinity 匹配的 task，目标 display 只是「优先」不是「限定」。
 * 官方 `VirtualDisplay Launcher` 示例的做法就是**启动后再搬**
 * （`moveTaskToDisplay`）。
 *
 * ## 为什么这一步对车机是「零风险」
 *
 * 搬之前先判「**已经在我们屏上了吗**」——
 * 已经在 → 直接返回，**一次 AMS 调用都不发**。
 * 车机上这就是常态 → 行为完全不变。
 *
 * 只有「不在」才搬，而「不在」在车机上恰恰就是**第139轮那个故障**
 * （画中画变成全屏）—— 搬回来正是我们想要的结果。
 *
 * ## 平台差异
 *
 * | API | 用的 AMS 方法 | 实测 |
 * |---|---|---|
 * | 28（AOSP 9） | `IActivityManager.moveStackToDisplay(stackId, displayId)` | ✓ 模拟器上把高德的 task 从 display 0 搬到虚拟屏 |
 * | 29+ | `moveTaskToDisplay(taskId, displayId, toFront)` | 启动本来就落在虚拟屏上，这一步基本用不到 |
 *
 * AOSP 9 **没有** `moveTaskToDisplay`（设备 framework 里数过，命中 0 次），
 * 所以 28 上只能走「搬栈」。
 */
object HostTaskMigration {

    /** 最多看多少个任务（`getRunningTasks` 的上限）。 */
    private const val MAX_TASKS = 80

    /** 第225轮：守护窗口里最多「搬回」几次（防应用反复抢屏时无限搬）。 */
    private const val VERIFY_MAX_MOVES = 3

    /** 宿主 onPause 后的快速复查时间点（ms）：赶在冷启动跳板 Activity 出窗前拦截。 */
    private val PAUSE_FAST_CHECK_DELAYS_MS = longArrayOf(40L, 120L)

    private val handler = Handler(Looper.getMainLooper())

    /** 正在搬移中的包名（看门狗要靠它**暂缓判黑**，见 [isMigrating]）。 */
    private val inFlight = LinkedHashSet<String>()

    /** 已取消的搬移（包名 → 待执行的 Runnable）。 */
    private val pending = HashMap<String, Runnable>()

    /** 正在搬移/守护中的包对应的承载面（供 [onHostActivityPaused] 立即复查）。 */
    private val activeViews = HashMap<String, java.lang.ref.WeakReference<View>>()

    /** 因宿主 Activity 收到 onPause 触发的快速复查 Runnable（取消时一并清理）。 */
    private val pauseChecks = HashMap<String, MutableList<Runnable>>()

    /**
     * 启动承载应用之后调它：**在几秒内**把承载应用的 task 搬到我们的虚拟屏。
     *
     * @param view 承载面（用来拿我们的 VirtualDisplay id）
     * @param pkg 承载应用的包名
     */
    fun schedule(view: View, pkg: String?) {
        val target = pkg ?: return
        if (target.isBlank()) return
        cancel(target)
        synchronized(inFlight) {
            inFlight += target
            activeViews[target] = java.lang.ref.WeakReference(view)
        }
        attempt(view, target, 0)
    }

    /**
     * 宿主桌面 Activity 收到 `onPause()` 时调用：
     *
     * 如果正处于画中画启动后的搬移/守护窗口（[inFlight] 非空），说明极可能是承载应用
     * （例如高德冷启动时 `UsbFillActivity` 跳 `MainMapActivity`）不带 `launchDisplayId`
     * 抢到了主屏。立刻复查并在 +40ms / +120ms 再查两次，在对方把全屏黑加载窗画出来、
     * 把桌面压进 `onStop()` 之前就把它搬回虚拟屏（而不是干等 600ms 轮询）。
     */
    fun onHostActivityPaused() {
        val snapshot: List<Pair<String, View>> = synchronized(inFlight) {
            if (inFlight.isEmpty()) return
            inFlight.mapNotNull { pkg ->
                val v = activeViews[pkg]?.get()
                if (v != null && v.isAttachedToWindow) pkg to v else null
            }
        }
        for ((pkg, view) in snapshot) {
            runPauseFastCheck(view, pkg)
            val list = ArrayList<Runnable>(2)
            for (delay in PAUSE_FAST_CHECK_DELAYS_MS) {
                val r = Runnable { runPauseFastCheck(view, pkg) }
                list += r
                handler.postDelayed(r, delay)
            }
            synchronized(inFlight) {
                if (inFlight.contains(pkg)) {
                    pauseChecks.remove(pkg)?.forEach { handler.removeCallbacks(it) }
                    pauseChecks[pkg] = list
                } else {
                    list.forEach { handler.removeCallbacks(it) }
                }
            }
        }
    }

    private fun runPauseFastCheck(view: View, pkg: String) {
        synchronized(inFlight) { if (!inFlight.contains(pkg)) return }
        if (!view.isAttachedToWindow) return
        val r = runOnce(view, pkg)
        if (r == Result.MOVED) {
            Logx.i(LogTags.NAV_UI, "承载任务抢主屏（onPause 实时拦截），已立刻搬回虚拟屏", "pkg" to pkg)
            startVerify(view, pkg, 0, "onPause 实时拦回", moves = 1)
        }
    }

    /**
     * 这个包**正在搬移**中吗？
     *
     * ## 看门狗为什么要问这个
     *
     * 搬移完成之前，承载应用的 task 确实**不在**我们的虚拟屏上
     * （它还在主屏，等着被搬）。
     * 这时候黑屏判据会把它判成「黑屏」→ **重启承载应用** → 越搬越乱。
     *
     * 所以搬移期间判据一律按「**不知道**」处理（= 不判黑、不动作）。
     *
     * @param pkg 承载应用的包名
     */
    fun isMigrating(pkg: String): Boolean = synchronized(inFlight) { inFlight.contains(pkg) }

    // ---------------------------------------------------------------- 宽度证据（第321轮）

    /**
     * 第321轮：给 `ActivityEmbed.hostTaskInfo` 补的**第二套证据** —— 只看宽度。
     *
     * ## 为什么需要
     *
     * 搬移守护（[runOnce]）一直靠「任务显示配置的宽度」判 task 在哪块屏，
     * 但这套判据没被「承载面重建 / 黑屏自愈」用上：
     * 那两处只调 `ActivityEmbed.hostTaskInfo`，而它在 API 28 上因为
     * `RunningTaskInfo` 没有 `displayId` 字段恒返回 UNKNOWN
     * ⇒ 用户报的「dock 全屏打开 → 直接切导航页 → 画中画黑屏」既没人搬、也没人自愈。
     *
     * 现在把宽度证据接到四态判据里（规则仍是 [HostTaskMigrator.screenVerdict]，
     * 与搬移守护**同一份**）。下面三个小函数只是把「宽多少」取出来。
     */

    /** 任务所在屏的显示配置宽（dp）；`null` = 读不到。 */
    fun taskWidthDp(task: ActivityManager.RunningTaskInfo): Int? =
        readConfigDp(task, "screenWidthDp")

    /** 我们虚拟屏的宽（dp）；`null` = 读不到虚拟屏 / 度量失败。 */
    fun ourDisplayWidthDp(view: View): Int? {
        val ourId = ActivityEmbed.virtualDisplayIdOf(view) ?: return null
        return metricsOf(displayById(view.context, ourId))?.widthDp
    }

    /** 主屏（承载面所在那块屏）的宽（dp）；`null` = 读不到。 */
    fun mainDisplayWidthDp(view: View): Int? = metricsOf(view.display)?.widthDp

    /** 取消某个包正在进行的搬移（承载面被拆了 / 换应用了）。 */
    fun cancel(pkg: String) {
        synchronized(inFlight) {
            inFlight.remove(pkg)
            activeViews.remove(pkg)
            pending.remove(pkg)?.let { handler.removeCallbacks(it) }
            pauseChecks.remove(pkg)?.forEach { handler.removeCallbacks(it) }
        }
    }

    /** 取消全部搬移（桌面退出时用）。 */
    fun cancelAll() {
        synchronized(inFlight) {
            val all = pending.values.toList()
            val allPause = pauseChecks.values.flatten()
            pending.clear()
            pauseChecks.clear()
            activeViews.clear()
            inFlight.clear()
            all.forEach { handler.removeCallbacks(it) }
            allPause.forEach { handler.removeCallbacks(it) }
        }
    }

    /** 第 attempt 次尝试。 */
    private fun attempt(view: View, pkg: String, attempt: Int) {
        if (attempt >= HostTaskMigrator.MAX_ATTEMPTS) {
            finish(pkg, moved = false, reason = "尝试次数用尽")
            return
        }
        val r = runOnce(view, pkg)
        when (r) {
            Result.DONE -> startVerify(view, pkg, 0, "已在我们的虚拟屏上")
            // 搬完**不等于搬稳了** —— AMS 调用没报错 ≠ task 真留在虚拟屏上。
            // （实测：高德进程自己起活动时会把 task 又拉回主屏。）
            // 所以搬完**再验一次**：还在 → 收工；不在 → 继续追。
            Result.MOVED -> scheduleNext(view, pkg, attempt, "已搬一次，再验一次是否搬稳")
            Result.NOT_FOUND -> scheduleNext(view, pkg, attempt, "还没找到承载应用的 task")
            Result.NO_DISPLAY_ID -> scheduleNext(view, pkg, attempt, "取不到我们的虚拟屏 id")
            Result.UNKNOWN_DISPLAY -> scheduleNext(view, pkg, attempt, "读不到 task 的 displayId（判据不可用）")
            Result.CANNOT_MOVE -> scheduleNext(view, pkg, attempt, "搬不了（缺 stackId）")
            Result.FAILED -> scheduleNext(view, pkg, attempt, "搬移调用失败")
        }
    }

    private fun scheduleNext(view: View, pkg: String, attempt: Int, reason: String) {
        val next = attempt + 1
        if (next >= HostTaskMigrator.MAX_ATTEMPTS) {
            finish(pkg, moved = false, reason = "$reason，且已达最大尝试次数")
            return
        }
        val delay = HostTaskMigrator.delayMsForAttempt(next)
        val runnable = Runnable { attempt(view, pkg, next) }
        synchronized(inFlight) {
            if (!inFlight.contains(pkg)) return
            pending[pkg]?.let { handler.removeCallbacks(it) }
            pending[pkg] = runnable
        }
        Logx.d(
            LogTags.NAV_UI,
            "承载任务搬移重试",
            "pkg" to pkg,
            "attempt" to next,
            "delay" to delay,
            "reason" to reason,
        )
        handler.postDelayed(runnable, delay)
    }

    /**
     * 第 225 轮：**搬稳之后继续守一会儿**。
     *
     * 承载应用（实测是高德）进来之后自己还会再起一个活动，那个活动**不带
     * `launchDisplayId`**，AOSP 9 会把它放到默认显示器上 —— task 又跑回主屏，
     * 画中画变黑、应用全屏抢屏。原来的搬移在「已在我们的虚拟屏上」就收工，
     * 正好漏掉这一次（见 [com.cardesk.launcher.core.HostTaskMigrator.verifyDelayMsForAttempt]）。
     *
     * 这里按 [HostTaskMigrator.verifyDelayMsForAttempt] 的节奏复查若干次：
     * - 还在我们屏上 → 继续等下一轮；
     * - 又跑到别的屏 → **搬回来**（只搬 task，不重启应用）；
     * - 判据不可用 / task 暂时找不到 → 交回原来的搬移流程重试。
     *
     * @param round 第几次复查（0 = 搬稳后的第一次）
     */
    private fun startVerify(
        view: View,
        pkg: String,
        round: Int,
        reason: String,
        moves: Int = 0,
    ) {
        // 第225轮：应用自己反复把活动拉到主屏时，别无限搬下去。
        if (moves > VERIFY_MAX_MOVES) {
            finish(pkg, moved = false, reason = "承载应用反复把自己的活动拉到主屏，停止搬移（$reason）")
            return
        }
        val delay = HostTaskMigrator.verifyDelayMsForAttempt(round)
        if (delay == null) {
            finish(pkg, moved = true, reason = "$reason，守护窗口结束")
            return
        }
        val runnable = Runnable { verify(view, pkg, round, moves) }
        synchronized(inFlight) {
            if (!inFlight.contains(pkg)) return
            pending[pkg]?.let { handler.removeCallbacks(it) }
            pending[pkg] = runnable
        }
        Logx.d(
            LogTags.NAV_UI,
            "承载任务守护",
            "pkg" to pkg,
            "round" to round,
            "delay" to delay,
            "reason" to reason,
        )
        handler.postDelayed(runnable, delay)
    }

    /** 守护窗口里的一次复查。 */
    private fun verify(view: View, pkg: String, round: Int, moves: Int) {
        synchronized(inFlight) { if (!inFlight.contains(pkg)) return }
        when (runOnce(view, pkg)) {
            Result.DONE -> startVerify(view, pkg, round + 1, "还在我们的虚拟屏上", moves)
            // 刚被打回主屏、又搬回来了 —— 守护窗口从头再数一遍
            Result.MOVED -> startVerify(view, pkg, 0, "又被拉到别的屏，已搬回", moves + 1)
            // 判据不可用 / task 暂时不在 → 回到搬移流程（它还会再试几轮）
            else -> {
                Logx.d(LogTags.NAV_UI, "承载任务守护：判据不可用，回到搬移流程", "pkg" to pkg)
                attempt(view, pkg, 0)
            }
        }
    }

    private fun finish(pkg: String, moved: Boolean, reason: String) {
        synchronized(inFlight) {
            inFlight.remove(pkg)
            activeViews.remove(pkg)
            pending.remove(pkg)?.let { handler.removeCallbacks(it) }
            pauseChecks.remove(pkg)?.forEach { handler.removeCallbacks(it) }
        }
        if (moved) {
            Logx.i(LogTags.NAV_UI, "承载任务搬移完成", "pkg" to pkg, "reason" to reason)
        } else {
            Logx.w(
                LogTags.NAV_UI,
                "承载任务没能搬到我们的虚拟屏（画中画可能显示为全屏）",
                "pkg" to pkg,
                "reason" to reason,
            )
        }
    }

    /** 一次尝试的结果。 */
    private enum class Result {
        /** 已经在我们的虚拟屏上。 */
        DONE,

        /** 搬完了。 */
        MOVED,

        /** 还没找到承载应用的 task（应用刚起来，task 还没建好）。 */
        NOT_FOUND,

        /** 取不到我们的虚拟屏 id。 */
        NO_DISPLAY_ID,

        /** 搬不了（缺 stackId）。 */
        CANNOT_MOVE,

        /** AMS 调用抛了。 */
        FAILED,

        /**
         * 找到了 task，但**读不到它的 displayId** → 不知道它在哪个屏上。
         *
         * 这跟「已在我们的屏上」是**两回事**：
         * 前者 = 判据不可用（读不到隐藏字段），后者 = 确确实实在上面。
         * 混为一谈会让排障时把「读不到」当成「正常」（第141轮踩过）。
         */
        UNKNOWN_DISPLAY,
    }

    /** 跑一次。 */
    private fun runOnce(view: View, pkg: String): Result {
        val ctx = view.context
        val ourId = ActivityEmbed.virtualDisplayIdOf(view) ?: return Result.NO_DISPLAY_ID
        // 两块屏的度量（dp）：
        // - **我们的虚拟屏** —— 判「在不在我们屏上」要比它；
        // - **主屏**（我们自己的窗口所在那块屏）—— 比不上它就说明「不在我们屏上」。
        val ourMetrics = metricsOf(displayById(ctx, ourId))
        val mainMetrics = metricsOf(view.display)
        val tasks = runCatching {
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.getRunningTasks(MAX_TASKS)
        }.getOrNull() ?: return Result.NOT_FOUND
        if (tasks.isEmpty()) return Result.NOT_FOUND

        val snapshots = tasks.map { t ->
            HostTaskMigrator.TaskSnapshot(
                taskId = readInt(t, "taskId") ?: readInt(t, "id") ?: -1,
                stackId = readInt(t, "stackId"),
                // API 29+ 才有这个字段；API 28 上恒为 null（→ 走「显示配置」那条路）
                displayId = ActivityEmbed.displayIdOfTask(t),
                pkg = t.baseActivity?.packageName ?: t.topActivity?.packageName ?: "",
                // 任务所在屏的显示配置（dp 尺寸）—— API 28 上判「在哪块屏」就靠它
                screenWidthDp = readConfigDp(t, "screenWidthDp"),
                screenHeightDp = readConfigDp(t, "screenHeightDp"),
            )
        }
        // 第225轮：**先找「跑到别的屏上」的那个 task**。
        //
        // 承载应用（实测高德）进来之后自己会再起一个活动、建一个**新 task**；
        // 那个 task 不带 `launchDisplayId`，会被 AMS 放到默认显示器上（全屏抢屏）。
        // 老代码只挑「第一个有 stackId 的 task」，挑中的是**还留在虚拟屏上的那个** →
        // 判成「已在我们的虚拟屏上」→ 收工，于是满屏的高德没人管。
        // 现在优先挑「不在我们屏上」的那个，把它搬回来。
        val mine = snapshots.filter { it.pkg == pkg }
        if (mine.isEmpty()) return Result.NOT_FOUND
        val escaped = mine.firstOrNull {
            HostTaskMigrator.isOnOurDisplay(it, ourId, ourMetrics, mainMetrics) == false
        }
        val host = escaped ?: HostTaskMigrator.pickHostTask(mine, pkg) ?: return Result.NOT_FOUND
        if (escaped != null) {
            Logx.d(
                LogTags.NAV_UI,
                "承载任务跑到别的屏上，优先搬它",
                "pkg" to pkg,
                "task" to host.taskId,
                "stack" to host.stackId,
                "size" to "${host.screenWidthDp}x${host.screenHeightDp}",
                "候选" to mine.size,
            )
        }
        // 诊断行（**限频**：每次搬移只有几行）：把「我们看到的」原样记下来。
        //
        // 为什么必须记：`displayId` / `stackId` 都是**隐藏字段**，
        // 各版本字段集又不一样（AOSP 9 的 RunningTaskInfo **没有** displayId），
        // 所以把真实字段名和真实值打出来，排障时一眼能看出「读到了什么」。
        Logx.d(
            LogTags.NAV_UI,
            "承载任务快照",
            "pkg" to pkg,
            "our" to ourId,
            "task" to host.taskId,
            "stack" to host.stackId,
            "display" to host.displayId,
            "size" to "${host.screenWidthDp}x${host.screenHeightDp}",
            "ourSize" to ourMetrics?.let { "${it.widthDp}x${it.heightDp}" },
            "mainSize" to mainMetrics?.let { "${it.widthDp}x${it.heightDp}" },
            "fields" to taskFieldNames(),
        )

        // 判「在不在我们的虚拟屏上」——
        // **不知道就不搬**（宁可不动，也不能误搬一个本来就在对的地方的 task）。
        val onOurs = HostTaskMigrator.isOnOurDisplay(host, ourId, ourMetrics, mainMetrics)
        if (onOurs == null) return Result.UNKNOWN_DISPLAY
        if (onOurs) return Result.DONE

        // 平台支不支持 task 级搬法（AOSP 10+ 有；AOSP 9 只有搬栈）
        val taskApi = hasMethod("moveTaskToDisplay", 3)
        val api = HostTaskMigrator.planMove(host, taskApi) ?: return Result.CANNOT_MOVE

        val ok = when (api) {
            HostTaskMigrator.MoveApi.TASK_TO_DISPLAY ->
                moveTaskToDisplay(host.taskId, ourId)
            HostTaskMigrator.MoveApi.STACK_TO_DISPLAY ->
                moveStackToDisplay(host.stackId!!, ourId)
        }
        if (!ok) return Result.FAILED
        Logx.i(
            LogTags.NAV_UI,
            "承载任务搬到我们的虚拟屏",
            "pkg" to pkg,
            "api" to api.name,
            "task" to host.taskId,
            "stack" to host.stackId,
            "from" to host.displayId,
            "to" to ourId,
        )
        return Result.MOVED
    }

    /** 读一个 int 字段（隐藏字段用；读不到返回 null）。 */
    private fun readInt(obj: Any, name: String): Int? = runCatching {
        obj.javaClass.getField(name).getInt(obj)
    }.getOrNull()

    /**
     * 读任务所在屏的**显示配置**里的一个 dp 值（`screenWidthDp` / `screenHeightDp`）。
     *
     * `RunningTaskInfo.configuration` 是**公开字段**（AOSP 9 就有），
     * 它记的是**任务所在那块屏**的配置 → API 28 上判断「task 在哪块屏」
     * 就靠它（第141轮实测：`RunningTaskInfo` 里**没有** `displayId`）。
     */
    private fun readConfigDp(task: Any, name: String): Int? = runCatching {
        val cfg = task.javaClass.getField("configuration").get(task)
                as? android.content.res.Configuration ?: return null
        cfg.javaClass.getField(name).getInt(cfg)
    }.getOrNull()

    /** 按 displayId 取那块屏（拿不到返回 null）。 */
    private fun displayById(ctx: Context, displayId: Int): android.view.Display? = runCatching {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
        dm?.getDisplay(displayId)
    }.getOrNull()

    /**
     * 一块屏的度量（dp）。
     *
     * 用 `getRealSize()`（**未做兼容缩放**的真实尺寸）+ 密度换算成 dp ——
     * 跟任务的 `Configuration.screenWidthDp` 是同一个口径，才能直接比。
     */
    private fun metricsOf(display: android.view.Display?): HostTaskMigrator.DisplayMetrics? {
        val d = display ?: return null
        return runCatching {
            val size = android.graphics.Point()
            d.getRealSize(size)
            val dm = android.util.DisplayMetrics()
            d.getMetrics(dm)
            val dpi = dm.densityDpi.takeIf { it > 0 } ?: 160
            HostTaskMigrator.DisplayMetrics(
                widthDp = size.x * 160 / dpi,
                heightDp = size.y * 160 / dpi,
            )
        }.getOrNull()
    }

    /**
     * 运行时这个 task 类**真实**的公开字段名（诊断用）。
     *
     * 为什么需要它：`RunningTaskInfo` 的字段集**按版本不同**
     * —— AOSP 9 里**没有** `displayId`（第141轮在设备上数过字段），
     * AOSP 10 才加的。想知道「这个平台上到底能读到什么」，
     * 最快的办法就是把真实字段名打出来，而不是照着某个版本的源码猜。
     */
    private fun taskFieldNames(): String = runCatching {
        ActivityManager.RunningTaskInfo::class.java.fields
            .map { it.name }
            .sorted()
            .joinToString(",")
    }.getOrDefault("")

    /** AMS 服务代理（`ActivityManager.getService()`，隐藏方法）。 */
    private fun service(): Any? = runCatching {
        ActivityManager::class.java.getMethod("getService").invoke(null)
    }.getOrNull()

    /** 平台支不支持某个 AMS 方法（连参数个数一起判）。 */
    private fun hasMethod(name: String, argCount: Int): Boolean = runCatching {
        service()?.javaClass?.methods?.any {
            it.name == name && it.parameterTypes.size == argCount
        } == true
    }.getOrDefault(false)

    /** `moveTaskToDisplay(taskId, displayId, toFront)`（AOSP 10+）。 */
    private fun moveTaskToDisplay(taskId: Int, displayId: Int): Boolean = runCatching {
        val svc = service() ?: return false
        val m = svc.javaClass.getMethod(
            "moveTaskToDisplay",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        m.invoke(svc, taskId, displayId, true)
        true
    }.getOrDefault(false)

    /** `moveStackToDisplay(stackId, displayId)`（AOSP 9 / API 28）。 */
    private fun moveStackToDisplay(stackId: Int, displayId: Int): Boolean = runCatching {
        val svc = service() ?: return false
        val m = svc.javaClass.getMethod(
            "moveStackToDisplay",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        m.invoke(svc, stackId, displayId)
        true
    }.getOrDefault(false)
}
