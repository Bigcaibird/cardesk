package com.cardesk.launcher.ui.embed

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.View
import com.cardesk.launcher.core.HostTaskDisplay
import com.cardesk.launcher.core.PipResumeWake
import com.cardesk.launcher.core.VirtualDisplayIdResolver
import com.cardesk.launcher.core.log.LogTags
import com.cardesk.launcher.core.log.Logx

/**
 * 用 `ActivityView` + `VirtualDisplay` 把别的应用真正嵌进自己的窗口。
 *
 * 用的是系统类
 * `android.app.ActivityView`：
 *
 * - 构造 `new ActivityView(context, null, 0)`；
 * - `setCallback(...)` → 回调里 `startActivity(intent)`；
 * - 尺寸变化时同步内部 `mVirtualDisplay`，否则画面会拉伸/黑边。
 *
 * 这一整套都是 @SystemApi / 隐藏 API：**平台签名或 sharedUserId=android.uid.system 时可用**，
 * 普通应用会抛异常 → 这里返回 null，由调用方降级成卡片。
 *
 * ## 两个必须踩准的点（都踩过）
 *
 * ### 1. 承载面没就绪就启动 → 应用全屏抢屏
 *
 * `ActivityView` 内部是 `SurfaceView` + `VirtualDisplay`，**VirtualDisplay 是在 surface
 * 创建（surfaceCreated）时才建出来的**。在它之前调启动 API：
 *
 * - API 29（Android 10）：`startActivity(Intent)` **不带 displayId**，
 *   应用被拉到**默认显示器** → 全屏盖住桌面，画中画位置是空的；
 * - API 30+：同一个方法会抛 `IllegalStateException("Trying to start activity before
 *   ActivityView is ready.")`。
 *
 * 在 `onActivityViewReady` 回调里启动
 * 正是为了避开这个时序。我们在 R+ 上 `StateCallback` 是**抽象类**代理不了，
 * 所以这里改成**轮询探测承载面是否就绪**，就绪后再启动。
 *
 * ### 2. 启动 API 的顺序不能反
 *
 * 各版本可用的重载不一样，**带 displayId 的才会落在 VirtualDisplay 上**：
 *
 * | API | 可用重载 | 落点 |
 * | --- | --- | --- |
 * | 30+ | `startActivity(PendingIntent[, ActivityOptions])`、`startActivity(Intent)` | VirtualDisplay ✓ |
 * | 29 | `startActivityForResult(Intent, int)` | VirtualDisplay ✓ |
 * | 29 | `startActivity(Intent)` | **默认显示器** ✗（全屏抢屏） |
 * | **28（领克车机）** | `startActivity(PendingIntent)` | VirtualDisplay ✓ |
 *
 * API 28 的 `ActivityView`（AOSP `android-9.0.0_r1`）里 `startActivity(PendingIntent)`
 * 会走 → 带 → 落在 VirtualDisplay 上，
 * 所以「PendingIntent 单参重载」这一档在 API 28 就能用。
 *
 * 所以顺序固定为：PendingIntent 重载 → `startActivityForResult` → `startActivity(Intent)`，
 * 与顺序一致（在 PendingIntent
 * 失败时兜底到 `startActivity(Intent)`，那是它的最后手段。
 */
object ActivityEmbed {

    /**
     * 画中画承载启动的 Intent flags。
     *
     * = `FLAG_ACTIVITY_NEW_TASK (0x10000000)` | `FLAG_ACTIVITY_RESET_TASK_IF_NEEDED (0x00200000)`
     */
    const val PIP_LAUNCH_FLAGS =
        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED

    /**
     * 画中画「待启动」意图的 flags。
     *
     * = 201326592 = 0x0C000000。
     *
     * 同一个数值在两套旗标里各有所指，两边都用得上：
     *
     * - 当作 **Intent 的 activity 旗标**：`FLAG_ACTIVITY_CLEAR_TOP (0x04000000)` |
     *   `FLAG_ACTIVITY_MULTIPLE_TASK (0x08000000)`；
     * - 当作 **PendingIntent 的旗标**：`FLAG_IMMUTABLE (0x04000000)` |
     *   `FLAG_UPDATE_CURRENT (0x08000000)` —— 这两个位刚好一一对应，
     *   所以把这个常量直接传给 `PendingIntent.getActivity` 也是合法的
     *   （targetSdk 31+ 要求必须带 IMMUTABLE/MUTABLE，正好满足）。
     */
    const val PIP_PENDING_INTENT_FLAGS =
        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP

    /** 承载面就绪的探测间隔（毫秒）。 */
    private const val READY_POLL_MS = 120L

    /** 承载面就绪的「快速探测」上限（毫秒）。超过后转成慢速探测。 */
    private const val READY_FAST_MS = 8000L

    /** 慢速探测的间隔（毫秒）。 */
    private const val READY_SLOW_MS = 1000L

    /** 慢速探测的总上限（毫秒）。 */
    private const val READY_SLOW_TOTAL_MS = 300_000L

    /**
     * 判定 task 归属时最多查多少个最近任务（第224轮）。
     *
     * 与 `PipSurface.MAX_RUNNING_TASKS` 同口径：取最近 50 个足够覆盖
     * 「画中画承载应用 + 桌面 + 几个系统界面」。
     */
    private const val MAX_HOST_TASKS = 50

    /** 承载面 → 就绪等待器（拆承载面时要一并停掉）。 */
    private val starters = java.util.WeakHashMap<View, ReadyStarter>()

    /**
     * 第226轮：**我们自己**建的虚拟屏（`ui/pip/PipMirrorHost.kt`）的 displayId。
     *
     * 窗口透明时画中画改走「自建虚拟屏 + `TextureView` 镜像」，
     * 那块 View 不是 `ActivityView`、没有 `mVirtualDisplay` 字段可探，
     * 所以由宿主在虚拟屏建好后 [bindHostedDisplay] 登记进来。
     *
     * [virtualDisplayIdOf] 会**先查这张表** —— 否则搬移/黑屏自愈拿不到 displayId，
     * 会退回「判据不可用」⇒ 自愈与守护窗口整级失效。
     */
    private val hostedDisplayIds = java.util.WeakHashMap<View, Int>()

    /** 登记「这块 View 的承载画面在我们自己建的虚拟屏 [displayId] 上」（第226轮）。 */
    fun bindHostedDisplay(view: View, displayId: Int) {
        synchronized(hostedDisplayIds) { hostedDisplayIds[view] = displayId }
        Logx.i(LogTags.NAV_UI, "画中画宿主屏已登记", "display" to displayId)
    }

    /** 注销登记（释放时调用）。 */
    fun unbindHostedDisplay(view: View) {
        synchronized(hostedDisplayIds) { hostedDisplayIds.remove(view) }
    }

    /** 试着把 [pkg] 嵌进来；失败返回 null。 */
    fun embed(context: Context, pkg: String, onStarted: (() -> Unit)? = null): View? {
        // 注意：**这里不能按 SDK 版本拦截**。
        //
        // `android.app.ActivityView` 在 Android 9（API 28）上就已经存在（@hide 的系统类），
        // AOSP `android-9.0.0_r1` 的 里：
        // - 构造器 `ActivityView(Context, AttributeSet, int)` ✓
        // - `StateCallback.onActivityViewReady / onActivityViewDestroyed` ✓
        // - `startActivity(Intent)` / `startActivity(PendingIntent)` ✓（**带 launchDisplayId**）
        //
        // - 私有字段 `mSurfaceView` / `mVirtualDisplay` ✓
        //
        // API 28 缺的只有 `startActivityViewPendingIntent(...)`（那是 API 29+ 的名字），
        // 而我们下面本来就是「先试带 ActivityOptions 的重载，再试单参重载」，
        // 单参 `startActivity(PendingIntent)` 在 API 28 上正好可用。
        //
        // 真机（领克 dcy11，Android 9 / SDK 28）之前就是被这里的版本门直接挡掉，
        // 日志里是「嵌入失败：系统版本过低 sdk=28」→ 画中画永远降级成卡片。
        Logx.i(LogTags.NAV_UI, "尝试 ActivityView 嵌入", "pkg" to pkg, "sdk" to Build.VERSION.SDK_INT)
        return runCatching {
            val cls = Class.forName("android.app.ActivityView")
            val ctor = runCatching {
                cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java, Int::class.javaPrimitiveType)
            }.getOrNull() ?: runCatching {
                cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
            }.getOrNull() ?: cls.getConstructor(Context::class.java)
            val args: Array<Any?> = when (ctor.parameterCount) {
                3 -> arrayOf(context, null, 0)
                2 -> arrayOf(context, null)
                else -> arrayOf(context)
            }
            val view = ctor.newInstance(*args) as View
            val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launchIntent == null) {
                // 排障场景：「画中画不显示」——包名查不到启动 Intent 就是根因。
                Logx.w(LogTags.NAV_UI, "嵌入失败：包名没有启动 Intent", "pkg" to pkg)
                return null
            }
            val intent = launchIntent.addFlags(PIP_LAUNCH_FLAGS)

            // 承载应用**只在承载面就绪后启动**。
            //
            // 这里的坑有两个：
            // 1) 回调是**异步**触发的，不能拿「回调有没有来过」当「要不要兜底」的判据 ——
            //    那样回调和兜底都会启动一次，应用被拉起两个实例；
            // 2) 承载面没就绪就启动 → 应用被拉到默认显示器全屏抢屏（见类注释）。
            // 所以统一走 [ReadyStarter]：轮询到承载面就绪再启动，且**只启动一次**。
            val starter = ReadyStarter(view, intent, pkg, onStarted)
            attachReadyCallback(view, starter)
            attachSurfaceCallback(view, starter)
            synchronized(starters) { starters[view] = starter }
            starter.begin()
            view
        }.onSuccess {
            // 排障场景：「画中画是黑的」——嵌入成功但没画面，多半卡在 startActivity。
            Logx.i(LogTags.NAV_UI, "ActivityView 嵌入成功", "pkg" to pkg)
        }.onFailure {
            // 排障场景：「画中画降级成卡片」——反射失败原因必须留痕。
            Logx.w(
                LogTags.NAV_UI,
                "ActivityView 嵌入失败（降级为卡片）",
                it,
                "pkg" to pkg,
                "reason" to it.message,
            )
        }.getOrNull()
    }

    /**
     * 挂上承载面的 surface 回调：**surface 重建后重新拉起承载应用**。
     *
     * ## 为什么需要
     *
     * AOSP 9 的 `ActivityView`里：
     *
     * -：
     *   `if (mVirtualDisplay == null) initVirtualDisplay(); else mVirtualDisplay.setSurface(...)`
     *   —— surface 重建时**不会**重建 VirtualDisplay，也**不会**再回调
     *   `onActivityViewReady`；
     * - 只 `mVirtualDisplay.setSurface(null)`，**不 release**。
     *
     * 于是：桌面切到别的页（页面置 GONE）或切到别的应用（Activity 退到后台）时，
     * SurfaceView 的 surface 被销毁 → 承载应用的画面没了；
     * 回到这一页时 surface 重建 → VirtualDisplay 复用 → 但承载应用**没有再被启动**，
     * 画面就停在黑屏，要点一下才有反应。
     *
     * `onActivityViewReady` 只在 VirtualDisplay 首次创建时触发
     * 覆盖不到「surface 重建」这一种；我们在 surface 重建时**重新下发一次启动**，
     * 用的还是那套 PendingIntent + NEW_TASK 旗标（既有 task 会被拉到前台
     * 不会重开一个实例。
     */
    private fun attachSurfaceCallback(view: View, starter: ReadyStarter) {
        val surfaceView = findField(view, "mSurfaceView")?.let { readField(it, view) } as? android.view.SurfaceView
        if (surfaceView == null) {
            Logx.d(LogTags.NAV_UI, "取不到 ActivityView 的 SurfaceView，surface 重建无法自愈")
            return
        }
        val holder = runCatching { surfaceView.holder }.getOrNull()
        if (holder == null) {
            Logx.d(LogTags.NAV_UI, "SurfaceView 没有 SurfaceHolder，surface 重建无法自愈")
            return
        }
        val cb = object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                starter.onSurfaceCreated()
            }

            override fun surfaceChanged(
                holder: android.view.SurfaceHolder,
                format: Int,
                width: Int,
                height: Int,
            ) {
            }

            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
                starter.onSurfaceDestroyed()
            }
        }
        runCatching { holder.addCallback(cb) }
            .onSuccess {
                starter.surfaceCallback = cb
                // 挂上回调之前 surface 就已经建好的情况：
                // 下一次 surfaceCreated 就是「重建」，要按重建处理。
                val already = runCatching { holder.surface?.isValid == true }.getOrDefault(false)
                if (already) starter.markSurfaceAlreadyCreated()
            }
            .onFailure {
                Logx.w(LogTags.NAV_UI, "挂 SurfaceView 回调失败", it)
            }
    }

    /**
     * 挂上承载面就绪回调（能挂就挂，挂不上就靠轮询）。
     *
     * - API 29：`ActivityView.Callback` 是**接口** → 动态代理可用；
     * - API 30+：`ActivityView.StateCallback` 是**抽象类** → 代理不了，只能靠轮询。
     */
    private fun attachReadyCallback(view: View, starter: ReadyStarter) {
        val cls = view.javaClass
        val setCb = cls.methods.firstOrNull { it.name == "setCallback" && it.parameterCount == 1 }
            ?: return
        val cbCls = setCb.parameterTypes[0]
        if (!cbCls.isInterface) {
            Logx.d(
                LogTags.NAV_UI,
                "ActivityView 回调是抽象类，改用轮询探测承载面",
                "cb" to cbCls.name,
            )
            return
        }
        runCatching {
            val proxy = java.lang.reflect.Proxy.newProxyInstance(cbCls.classLoader, arrayOf(cbCls)) { _, method, _ ->
                if (method.name == "onActivityViewReady") {
                    starter.onReady()
                }
                null
            }
            setCb.invoke(view, proxy)
            starter.callbackAttached = true
        }.onFailure {
            Logx.w(LogTags.NAV_UI, "挂 ActivityView 回调失败", it)
        }
    }

    // ------------------------------------------------------------------ 就绪探测

    /**
     * 承载面是否已经就绪（VirtualDisplay 建出来了）。
     *
     * 依次尝试：
     * 1. 公开方法 （API 30+），返回 -1 表示还没好；
     * 2. 私有字段 `mVirtualDisplay`（ActivityView 自己持有）；
     * 3. 私有字段 `mHost` 里挂着的 display 字段。
     *
     * 三种都探不到时返回 true（探不出来就别卡住流程，交给启动 API 抛异常来兜）。
     */
    private fun displayReady(view: View): Boolean {
        // 1) getVirtualDisplayId()（API 30+ 的公开方法，返回 -1 表示还没好）
        val id = runCatching {
            view.javaClass.getMethod("getVirtualDisplayId").invoke(view) as Int
        }.getOrNull()
        if (id != null) return id > 0

        // 2) mVirtualDisplay（ActivityView 自己持有）
        val own = findField(view, "mVirtualDisplay")
        if (own != null) return readField(own, view) != null

        // 3) mHost 里挂着的 display（API 29）
        val hostField = findField(view, "mHost") ?: return true
        val host = readField(hostField, view) ?: return true
        val m = findField(host, "mDisplay") ?: findField(host, "mVirtualDisplay")
        if (m != null) return readField(m, host) != null
        return true
    }

    /** 沿继承链找一个私有字段（拿不到返回 null）。 */
    private fun findField(target: Any, name: String): java.lang.reflect.Field? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            val field = runCatching { cls!!.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field
            }
            cls = cls.superclass
        }
        return null
    }

    /** 读字段值（读不到返回 null）。 */
    private fun readField(field: java.lang.reflect.Field, target: Any): Any? =
        runCatching { field.get(target) }.getOrNull()

    // ------------------------------------------------------------------ 启动

    /**
     * 抑制「surface 重建时重新拉起承载应用」**一次**（第139轮）。
     *
     * ## 为什么需要
     *
     * 换肤重建时我们把承载面**整体搬个家**
     * （旧的 `ActivityView` 挂到新的承载面上，见 `PipSurface.detachContent`）。
     * 搬家过程中 surface 必然销毁重建一次 ——
     * 而承载应用的 task 一直好好的挂在**同一个 `VirtualDisplay`** 上，
     * 重新拉起只会让它**从头再跑一遍**
     * （高德退回首页、正在导航的路线断掉）。
     *
     * 所以搬家的那一次重建要抑制掉。
     * 真正掉线（承载应用被系统回收）时仍然要重新拉起 ——
     * 那是看门狗 / 黑屏自愈那条路，不受这里影响。
     *
     * @param view 正在搬家的承载 View
     */
    fun suppressNextRelaunch(view: View) {
        val starter = synchronized(starters) { starters[view] } ?: return
        starter.suppressRelaunchOnce()
    }

    /**
     * 注册承载面 surface 销毁 / 重建监听（用于 Android 9 单 resumed 限制下的补唤醒）。
     *
     * `ActivityView` 的 surface 销毁时 `VirtualDisplay` 会变 `OFF`、承载应用走 `onStop()` 销毁
     * `MapSurfaceView`；重建后若不重新拉起，应用只走到 `onStart()`（`PAUSED`），必须在可见时补
     * 一次焦点唤醒触发 `onResume()`。
     */
    fun setSurfaceLifecycleListener(
        view: View,
        onDestroyed: (() -> Unit)?,
        onRebuilt: (() -> Unit)?,
    ) {
        val starter = synchronized(starters) { starters[view] } ?: return
        starter.onSurfaceDestroyedListener = onDestroyed
        starter.onSurfaceRebuiltListener = onRebuilt
    }

    /**
     * 唤醒**已经挂在当前虚拟屏上**的承载任务（补一次 `onResume()`，不重发 Intent）。
     *
     * 通过 `IActivityManager.getAllStackInfos()` 严格筛选 `displayId == ourDisplayId` 的栈
     * （绝不碰 display 0 主屏或其它显示器），再调用 `setFocusedStack(stackId)`（兜底
     * `setFocusedTask(taskId)`）让 AMS 触发 `resumeFocusedStackTopActivityLocked()`，
     * 从而让处于 `PAUSED` 且已销毁渲染面的高德执行 `onResume()` 重建 `MapSurfaceView`，
     * 效果等同于用户点一下画中画，但不发触摸事件、不重启应用、不中断导航路线。
     */
    fun resumeHostedTask(view: View, pkg: String): Boolean {
        val ourId = virtualDisplayIdOf(view) ?: return false
        if (ourId <= 0) return false
        val svc = runCatching {
            ActivityManager::class.java.getMethod("getService").invoke(null)
        }.getOrNull() ?: return false
        val rawStacks = runCatching {
            svc.javaClass.getMethod("getAllStackInfos").invoke(svc) as? List<*>
        }.getOrNull() ?: return false

        val targets = rawStacks.mapNotNull { info ->
            if (info == null) return@mapNotNull null
            val stackId = runCatching { info.javaClass.getField("stackId").getInt(info) }.getOrNull()
                ?: return@mapNotNull null
            val displayId = runCatching { info.javaClass.getField("displayId").getInt(info) }.getOrNull()
                ?: return@mapNotNull null
            val topActivity = runCatching {
                info.javaClass.getField("topActivity").get(info) as? android.content.ComponentName
            }.getOrNull()
            val taskIds = runCatching {
                (info.javaClass.getField("taskIds").get(info) as? IntArray)?.toList()
            }.getOrNull().orEmpty()
            val taskNames = runCatching {
                (info.javaClass.getField("taskNames").get(info) as? Array<*>)
                    ?.mapNotNull { it as? String }
            }.getOrNull().orEmpty()
            PipResumeWake.StackTarget(
                stackId = stackId,
                displayId = displayId,
                topPackage = topActivity?.packageName,
                taskIds = taskIds,
                taskNames = taskNames,
            )
        }

        val picked = PipResumeWake.pickStackOnDisplay(ourId, pkg, targets) ?: return false

        val focusedByStack = runCatching {
            svc.javaClass.getMethod("setFocusedStack", Int::class.javaPrimitiveType)
                .invoke(svc, picked.stackId)
            true
        }.getOrDefault(false)
        if (focusedByStack) {
            Logx.i(
                LogTags.NAV_UI,
                "唤醒画中画承载任务（补一次 onResume）",
                "pkg" to pkg,
                "display" to ourId,
                "stack" to picked.stackId,
                "task" to picked.topTaskId,
                "api" to "setFocusedStack",
            )
            return true
        }

        val taskId = picked.topTaskId ?: return false
        val focusedByTask = runCatching {
            svc.javaClass.getMethod("setFocusedTask", Int::class.javaPrimitiveType)
                .invoke(svc, taskId)
            true
        }.getOrDefault(false)
        if (focusedByTask) {
            Logx.i(
                LogTags.NAV_UI,
                "唤醒画中画承载任务（补一次 onResume）",
                "pkg" to pkg,
                "display" to ourId,
                "stack" to picked.stackId,
                "task" to taskId,
                "api" to "setFocusedTask",
            )
            return true
        }
        Logx.w(
            LogTags.NAV_UI,
            "唤醒画中画承载任务失败",
            "pkg" to pkg,
            "display" to ourId,
            "stack" to picked.stackId,
            "task" to taskId,
        )
        return false
    }

    /**
     * 承载面就绪后启动承载应用（**只启动一次**）。
     *
     * 启动 API 的顺序见类注释：带 displayId 的优先。
     *
     * ## 第141轮补的一脚：启动之后**把 task 搬到我们的虚拟屏**
     *
     * 启动顺序、旗标、Intent **一个字都没改**（车机验证过的路径保持原样）。
     * 只是在启动成功之后补一次「**它到底落在哪个屏上**」的检查：
     *
     * - 已经在我们的虚拟屏上 → 什么都不做（**车机上的常态**）；
     * - 不在 → 搬过来（**AOSP 9 模拟器上的常态**）。
     *
     * 详见 [HostTaskMigration]。
     */
    fun startActivity(view: View, intent: Intent) {
        val pkg = intent.`package`

        // —— 1) 隐藏 API：startActivity(PendingIntent, ActivityOptions) ——
        if (startViaPendingIntent(view, intent)) {
            Logx.i(LogTags.NAV_UI, "ActivityView 启动承载应用", "pkg" to pkg, "api" to "pendingIntent")
            HostTaskMigration.schedule(view, pkg)
            return
        }
        // —— 2) startActivityForResult(Intent, int)（API 29 上带 displayId）——
        if (startViaIntentForResult(view, intent)) {
            Logx.i(LogTags.NAV_UI, "ActivityView 启动承载应用", "pkg" to pkg, "api" to "startActivityForResult")
            HostTaskMigration.schedule(view, pkg)
            return
        }
        // —— 3) 兜底：startActivity(Intent) ——
        // API 28 / 30+ 都带 displayId（会落在 VirtualDisplay 上）；
        // 只有 API 29 的 `startActivity(Intent)` 不带 displayId → 应用全屏抢屏。
        runCatching {
            view.javaClass.getMethod("startActivity", Intent::class.java).invoke(view, intent)
        }.onSuccess {
            // 排障场景：「画中画变成全屏 / 桌面被应用盖住」——API 29 上这条路径就是全屏抢屏。
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                Logx.w(
                    LogTags.NAV_UI,
                    "ActivityView 走 startActivity(Intent) 兜底：应用会全屏抢屏",
                    "pkg" to pkg,
                )
            } else {
                Logx.i(LogTags.NAV_UI, "ActivityView 启动承载应用", "pkg" to pkg, "api" to "startActivity")
            }
            HostTaskMigration.schedule(view, pkg)
        }.onFailure {
            Logx.w(LogTags.NAV_UI, "ActivityView 启动承载应用失败", it, "pkg" to pkg)
        }
    }

    /**
     * 隐藏 API 路径：`ActivityView.startActivity(PendingIntent[, ActivityOptions])`。
     *
     *
     *
     * API 28 上没有 `startActivityViewPendingIntent(...)`（API 29+ 才有这个名字），
     * 但有 `startActivity(PendingIntent)`（AOSP android-9.0.0_r1 的 ActivityView 里有，
     * 内部 会带上 → 正好落在 VirtualDisplay 上。
     */
    private fun startViaPendingIntent(view: View, intent: Intent): Boolean {
        val ctx = view.context
        val pending = runCatching {
            PendingIntent.getActivity(ctx, intent.`package`?.hashCode() ?: 0, intent, PIP_PENDING_INTENT_FLAGS)
        }.getOrNull() ?: return false

        // ① 两参重载 `startActivity(PendingIntent, ActivityOptions)`（**优先**，第139轮验过这条路）。
        //
        // 关键：**它用的是我们传进去的 options**，所以 options 里**必须带 launchDisplayId**。
        // 第140轮以前这里传的是 `makeCustomAnimation(ctx, 0, 0)` —— 里面没有 launchDisplayId
        // → 一旦某些 ROM 上这个重载真的按我们给的 options 来，
        // 承载应用就会落到**默认显示器** = **全屏抢屏**（第139轮那个症状的同款）。
        //
        // 拿不到我们这个 VirtualDisplay 的 id 就不用这条路（宁可换一条，也别把应用丢到主屏）。
        val vid = virtualDisplayIdOf(view)
        if (vid != null) {
            val options = runCatching {
                val cls = Class.forName("android.app.ActivityOptions")
                val opts = cls.getMethod("makeBasic").invoke(null)
                cls.getMethod("setLaunchDisplayId", Int::class.javaPrimitiveType).invoke(opts, vid)
                opts
            }.getOrNull()
            if (options != null) {
                val ok = runCatching {
                    view.javaClass
                        .getMethod("startActivity", PendingIntent::class.java, Class.forName("android.app.ActivityOptions"))
                        .invoke(view, pending, options)
                }.isSuccess
                if (ok) return true
            }
        }

        // ② 单参重载 `startActivity(PendingIntent)`。
        //
        // AOSP 的实现（android-9.0.0_r1 实测有）内部是：
        // ```java
        // final ActivityOptions options = prepareActivityOptions();
        // pendingIntent.send(..., options.toBundle());
        // ```
        // `prepareActivityOptions()` 里就是
        // `options.setLaunchDisplayId(mVirtualDisplay.getDisplay().getDisplayId())`
        // → **launchDisplayId 一定带上了** → 承载应用一定落在我们的 VirtualDisplay 上。
        return runCatching {
            view.javaClass.getMethod("startActivity", PendingIntent::class.java).invoke(view, pending)
        }.isSuccess
    }

    /** `startActivityForResult(Intent, int)`（API 29 上带 displayId）。 */
    private fun startViaIntentForResult(view: View, intent: Intent): Boolean =
        runCatching {
            view.javaClass.getMethod("startActivityForResult", Intent::class.java, Int::class.javaPrimitiveType)
                .invoke(view, intent, 0)
        }.isSuccess

    // ------------------------------------------------------------------ 承载面就绪后启动

    /**
     * 「等承载面就绪再启动」的执行器。
     *
     * 两种就绪信号：
     * - 回调（API 29 的 `Callback` 接口能被代理）；
     * - 轮询探测（API 30+ 的 `StateCallback` 是抽象类，只能轮询）。
     *
     * 两条路都走同一个 `started` 标志 —— **只启动一次**，
     * 避免「回调 + 轮询」把应用拉起两个实例。
     */
    private class ReadyStarter(
        private val view: View,
        private val intent: Intent,
        private val pkg: String,
        /**
         * 启动**真正下发**之后的回调（`startActivity` 已返回，task 已落在虚拟屏上）。
         *
         * 双画用它回收焦点：启动是异步的（等 surface 就绪），订阅方需要知道
         * 「副画这一刻才真的抢走了焦点」，才能把主画的地图唤回来。
         */
        private val onStarted: (() -> Unit)? = null,
    ) {
        /** 回调是否挂上了（挂上了就优先等回调，轮询只做兜底）。 */
        var callbackAttached: Boolean = false

        /** surface 回调（用于 surface 重建时自愈）。 */
        var surfaceCallback: android.view.SurfaceHolder.Callback? = null

        /** 宿主监听：surface 销毁（虚拟屏变 OFF，承载应用会进 onStop）。 */
        var onSurfaceDestroyedListener: (() -> Unit)? = null

        /** 宿主监听：surface 重建且跳过重发 startActivity（需在可见时补一次 onResume）。 */
        var onSurfaceRebuiltListener: (() -> Unit)? = null

        private val handler = Handler(Looper.getMainLooper())
        private var started = false
        private var cancelled = false

        /**
         * 「等太久了，停止轮询」（第六十七轮）。
         *
         * ## 为什么不能直接用 [cancelled]
         *
         * 原来超时的处理是 `cancelled = true` —— 而 `cancelled` 的语义是
         * 「**承载面被拆了**」。于是：
         *
         * 1. 用户选好画中画应用后一直**没去导航页**（那时 surface 不会创建）；
         * 2. 超过 5 分钟（`READY_SLOW_TOTAL_MS`）→ `cancelled = true`，放弃启动；
         * 3. 用户进导航页 → surface 建好了 → 但 `cancelled` 已经为真，
         *    [onSurfaceCreated] 直接 return、轮询也不再跑 → **承载应用从来没被启动**；
         * 4. 画面就是一块黑。
         *
         * 而用户的绕法是「**全屏一次再还原**」—— 还原时我们会给承载应用
         * 重新下发一次启动（`PipSurface.relaunchAfterResize`），所以就又能看了。
         *
         * 现在超时时只停**轮询**（[stopped]），不废掉承载面：
         * surface 一建好就重新开始等。
         */
        private var stopped = false
        private var slow = false
        private var warned = false
        private var beginAt = 0L

        /** surface 创建过几次（第一次是正常启动，之后都是「重建」）。 */
        private var surfaceCreatedCount = 0

        /**
         * 「下一次 surface 重建不重新拉起承载应用」（第139轮搬家用）。
         *
         * 只生效一次 —— 用掉就清掉，绝不长期挂着。
         */
        private var suppressRelaunchOnce = false

        /** 搬家用的抑制开关（见 [ActivityEmbed.suppressNextRelaunch]）。 */
        fun suppressRelaunchOnce() {
            suppressRelaunchOnce = true
        }

        fun begin() {
            beginAt = System.currentTimeMillis()
            handler.postDelayed(poll, READY_POLL_MS)
        }

        /** 承载面就绪回调。 */
        fun onReady() {
            handler.post { attempt("callback") }
        }

        /**
         * surface 重建（切页 / 切到别的应用再回来）。
         *
         * AOSP 的 `ActivityView` 在 surface 重建时**不会**重新创建 VirtualDisplay，
         * 也就不会再次触发 `onActivityViewReady`。
         *
         * ## 第67轮的写法：重建时**无条件**重新拉起
         *
         * 当时的假设是「surface 重建 ⇒ 承载应用需要重新拉起」。
         * 用的是那套 NEW_TASK 旗标 —— 但实测**并不总是**「拉到前台」：
         * 承载应用会被重新走一遍启动流程，落回它自己的首页。
         *
         * ## 第224轮：**先判 task 在哪块屏，再决定要不要拉起**
         *
         * 用户报「导入视频壁纸后，画中画的高德跑回首页」。实车日志里
         * 每次 `承载面重建，重新拉起承载应用` 之后都跟着一条
         * `START … pkg=com.autonavi.amapautp.yh` —— 一共 4 次，
         * 全发生在弹完文件选择器、回到桌面之后。
         *
         * 机制：弹文件选择器 → cardesk `onPause/onStop` → `ActivityView` 的
         * surface 被销毁（AOSP 9 只 `mVirtualDisplay.setSurface(null)`，**不 release**）
         * → 回到桌面 surface 重建 → 这里无条件 `startActivity` → 高德被重拉。
         *
         * 而这时高德的 task **一直还在我们的 VirtualDisplay 上**，根本不需要重拉。
         * 所以现在先算 [HostTaskDisplay.State]：
         * **明确在我们屏上 / 判不准 ⇒ 不动**；明确在别的屏 / task 没了 ⇒ 才拉起。
         * （判不准不动，是因为误判的代价是「把用户正在用的应用踢回首页」，
         *  漏判有进程看门狗兜底。）
         *
         * ## 第六十七轮补的一条
         *
         * **还没启动过**的时候也要启动 ——
         * 以前这里只处理「已经启动过 → 重建」，
         * 于是「首次就绪但等待已超时」这一整条路是死的（画中画一块黑，
         * 只有全屏一次再还原才看得到）。
         */
        fun onSurfaceCreated() {
            surfaceCreatedCount++
            if (cancelled) return
            if (suppressRelaunchOnce) {
                // 抑制**只生效一次**，用掉就清掉（否则会误伤后面真正的自愈）。
                suppressRelaunchOnce = false
                if (started) {
                    // 已经启动过 → 这次重建是「我们自己搬家」造成的，
                    // 承载应用的 task 还在原来的 VirtualDisplay 上 → 不用重新拉起。
                    Logx.i(
                        LogTags.NAV_UI,
                        "承载面搬家（换肤重建），不重新拉起承载应用",
                        "pkg" to pkg,
                        "times" to surfaceCreatedCount,
                    )
                    onSurfaceRebuiltListener?.invoke()
                    return
                }
            }
            if (!started) {
                // 还没启动过 → surface 建好了 = VirtualDisplay 建出来了 → 立刻试一次
                if (stopped) {
                    stopped = false
                    slow = false
                    warned = false
                    beginAt = System.currentTimeMillis()
                    Logx.i(
                        LogTags.NAV_UI,
                        "承载面就绪，重新开始等待（之前超时放弃过）",
                        "pkg" to pkg,
                    )
                }
                Logx.d(
                    LogTags.NAV_UI,
                    "承载面首次就绪",
                    "pkg" to pkg,
                    "times" to surfaceCreatedCount,
                    // 顺带记下我们这个 VirtualDisplay 的 id（第140轮）：
                    // 这是黑屏判据的另一半 —— 拿不到它，判据整条失效。
                    // API 28 上以前恒为 null（ActivityView 持有的是
                    // android.hardware.display.VirtualDisplay，不是 android.view.Display）。
                    "vid" to virtualDisplayIdOf(view),
                )
                handler.post { attempt("surface") }
                return
            }
            // —— 第224轮：task 还在我们屏上就不重新拉起 ——
            val state = ActivityEmbed.hostTaskState(view, pkg)
            // —— 第321轮：明确了「task 在别的屏上」→ **搬回来**，不重拉 ——
            //
            // 这是用户报的那条路径：dock 快捷应用把地图**全屏**拉起（task 落在主屏）
            // → 直接按 dock split 键切到导航页。这时 SurfaceView 销毁又重建，
            // task 还在主屏上 ⇒ 以前这里判成 UNKNOWN（API 28 没有 displayId），
            // 「按没黑处理」直接返回 → 画中画一直黑，而且没有任何自动恢复。
            //
            // 现在判据有宽度证据 → OFF_OUR_DISPLAY。动作选**搬 task**而不是
            // `startActivity` 重拉：重拉会把用户正在用的应用踢回首页（第224轮
            // 用户报的就是这个），而搬家只换屏、不重启进程，画面立刻回来。
            // 搬不动的话还有黑屏自愈的 RELAUNCH 兜底（第321轮它也会拿到真判据了）。
            if (state == HostTaskDisplay.State.OFF_OUR_DISPLAY) {
                Logx.i(
                    LogTags.NAV_UI,
                    "承载面重建，承载任务在别的屏上，搬回虚拟屏（不重拉应用）",
                    "pkg" to pkg,
                    "times" to surfaceCreatedCount,
                    "vid" to virtualDisplayIdOf(view),
                )
                HostTaskMigration.schedule(view, pkg)
                onSurfaceRebuiltListener?.invoke()
                return
            }
            if (!HostTaskDisplay.shouldRelaunch(state)) {
                Logx.i(
                    LogTags.NAV_UI,
                    if (state == HostTaskDisplay.State.ON_OUR_DISPLAY) {
                        "承载面重建，承载应用 task 仍在虚拟屏上，不重新拉起"
                    } else {
                        "承载面重建，判不准 task 在哪个屏，按「没黑」处理，不重新拉起"
                    },
                    "pkg" to pkg,
                    "times" to surfaceCreatedCount,
                    "state" to state,
                    "vid" to virtualDisplayIdOf(view),
                )
                onSurfaceRebuiltListener?.invoke()
                return
            }
            Logx.i(
                LogTags.NAV_UI,
                "承载面重建，重新拉起承载应用",
                "pkg" to pkg,
                "times" to surfaceCreatedCount,
                "state" to state,
            )
            handler.post { launch() }
        }

        /** surface 被销毁（切页 / 桌面退到后台）。 */
        fun onSurfaceDestroyed() {
            Logx.d(LogTags.NAV_UI, "承载面销毁", "pkg" to pkg, "times" to surfaceCreatedCount)
            onSurfaceDestroyedListener?.invoke()
        }

        /** 挂回调之前 surface 就已经建好了 → 记成「已经创建过一次」。 */
        fun markSurfaceAlreadyCreated() {
            if (surfaceCreatedCount == 0) surfaceCreatedCount = 1
        }

        /** 承载面被拆掉时停止等待。 */
        fun cancel() {
            cancelled = true
            handler.removeCallbacks(poll)
        }

        private val poll = object : Runnable {
            override fun run() {
                attempt("poll")
            }
        }

        private fun attempt(reason: String) {
            if (started || cancelled || stopped) return
            if (view.isAttachedToWindow && displayReady(view)) {
                started = true
                handler.removeCallbacks(poll)
                Logx.i(
                    LogTags.NAV_UI,
                    "承载面就绪，启动承载应用",
                    "pkg" to pkg,
                    "by" to reason,
                    "w" to view.width,
                    "h" to view.height,
                )
                launch()
                return
            }
            reschedule(reason)
        }

        /**
         * 下发启动 + 通知订阅方。
         *
         * 两个调用点（首次就绪、surface 重建后重拉）都必须走这里，
         * 否则「副画重拉」那条路就不会触发主画的焦点回收 —— 而那正是
         * 「双画开着、副画自愈一次之后主画地图黑掉」的路径。
         */
        private fun launch() {
            startActivity(view, intent)
            onStarted?.invoke()
        }

        private fun reschedule(reason: String) {
            if (started || cancelled || stopped) return
            val elapsed = System.currentTimeMillis() - beginAt
            if (elapsed > READY_SLOW_TOTAL_MS) {
                // 只停**轮询**，不废掉承载面 —— surface 建好时会自动重新开始等。
                // （以前这里置 `cancelled = true`，于是「进导航页 → surface 建好 → 启动」
                //  这一整条路是死的 → 画中画一块黑，只能全屏一次再还原才看得到。）
                Logx.w(
                    LogTags.NAV_UI,
                    "承载面等待超时，停止轮询（surface 建好后会重新尝试）",
                    "pkg" to pkg,
                    "by" to reason,
                    "waited" to elapsed,
                )
                stopped = true
                handler.removeCallbacks(poll)
                return
            }
            if (!slow && elapsed > READY_FAST_MS) {
                // 转慢速探测：导航页不可见时页面是 GONE，SurfaceView 的 surface 不会创建，
                // VirtualDisplay 也就没有 —— 这时不该判死刑。
                // 用户翻到导航页、surface 重建后承载应用会自动起来。
                slow = true
                if (!warned) {
                    warned = true
                    Logx.w(
                        LogTags.NAV_UI,
                        "承载面暂不就绪，转慢速等待（导航页未显示时不创建 surface）",
                        "pkg" to pkg,
                        "by" to reason,
                    )
                }
            }
            handler.removeCallbacks(poll)
            handler.postDelayed(poll, if (slow) READY_SLOW_MS else READY_POLL_MS)
        }
    }

    /**
     * 取承载面所在**窗口**（画面探针采样用，第130轮）。
     *
     * ## 为什么优先从窗口采，而不是从 SurfaceView 的 surface 采
     *
     * `ActivityView` 内部是 `SurfaceView`，它的内容画在**独立的 surface 图层**上。
     * 用 `PixelCopy.request(surface, …)` 直接采那个 surface，
     * 在很多环境上会返回 [android.view.PixelCopy.ERROR_SOURCE_NO_DATA]
     * （实测模拟器上 `result=3`）—— **采不到一帧**。
     *
     * 而从**窗口**采，SurfaceView 的内容会先合成进窗口再被抓下来，
     * 成功率明显更高。所以探针优先走窗口，窗口拿不到再退回 surface。
     *
     * @return null = 拿不到窗口（探针只能安静跳过）
     */
    fun windowOf(view: View): android.view.Window? {
        var ctx: Context? = view.context
        var depth = 0
        while (ctx != null && depth < 8) {
            if (ctx is android.app.Activity) return ctx.window
            val next = (ctx as? android.content.ContextWrapper)?.baseContext
            if (next === ctx) return null
            ctx = next
            depth++
        }
        return null
    }

    /**
     * 取承载面的 **Surface**（画面探针采样用）。
     *
     * AOSP 的 `ActivityView` 内部是 `mSurfaceView`（`SurfaceView`），
     * 画面就画在它的 Surface 上 —— `PixelCopy` 采的就是它。
     *
     * @return null = 取不到（不是 ActivityView / Surface 还没建好 / 已被拆）
     */
    fun surfaceOf(view: View): android.view.Surface? {
        val surfaceView = findField(view, "mSurfaceView")
            ?.let { readField(it, view) } as? android.view.SurfaceView ?: return null
        return runCatching { surfaceView.holder.surface }.getOrNull()
    }

    /**
     * 读一个任务的 **displayId**（第130轮；第224轮修正适用范围）。
     *
     * `ActivityManager.RunningTaskInfo` 的 `displayId` 是隐藏字段（公开 SDK 里没有）→ 反射读。
     *
     * ## 第224轮实测：**API 28 上这个字段根本不存在**
     *
     * 之前这里注释写的是「AOSP 从 API 21 起就有 `TaskInfo.displayId`」——
     * 在 API 28 基准模拟器上实测**不成立**：`RunningTaskInfo` 的字段只有
     * `id / stackId / baseActivity / topActivity / description / numActivities /
     * numRunning / thumbnail / configuration / resizeMode /
     * supportsSplitScreenMultiWindow / lastActiveTime`，**没有 `displayId`**。
     *
     * ⇒ 在车机与基准模拟器（都是 API 28）上，这条判据**恒为 null**：
     * 「task 在哪块屏」永远判不准 → 四态判据永远是 [HostTaskDisplay.State.UNKNOWN]。
     *
     * 本轮**不**去补第二套证据（`stackId` → `getAllStackInfos()` 的栈表、
     * 或「比 `configuration.screenWidthDp`」）：
     * 前者的入口 `ActivityManager.getService()` 在应用进程里被隐藏 API 限制拦住（实测拿不到），
     * 后者在 surface 重建的瞬间会把「正在被搬回来的 task」误判成「被搬到主屏」，
     * 而误判的直接后果就是**又一次重启用户正在用的应用**——正是本轮要修的现象。
     * ⇒ **判不准就当没黑**，这条判据在 API 28 上一律返回 UNKNOWN。
     *
     * @return null = 读不到（车机/API 28 上恒为 null）
     */
    fun displayIdOfTask(task: Any): Int? = runCatching {
        task.javaClass.getField("displayId").getInt(task)
    }.getOrNull()

    /**
     * 取承载面所在 **VirtualDisplay 的 displayId**（第130轮；第140轮补 API 28）。
     *
     * ## 为什么需要它
     *
     * 画中画黑屏的**权威判据**是「承载应用的 Activity 还挂在我们的
     * VirtualDisplay 上吗」—— 挂在别的 display 上时，画中画里就只剩一块黑。
     *
     * 这跟 AOSP 官方 `VirtualDisplay Launcher` 示例判活的方式一致：
     * `task.displayId == virtualDisplay.getDisplayId()`。
     *
     * ## 第140轮补上的洞：API 28 上这一路以前是**恒空**的
     *
     * AOSP 9（`android-9.0.0_r1`）的 `android.app.ActivityView`：
     *
     * ```java
     * import android.hardware.display.VirtualDisplay;
     * private VirtualDisplay mVirtualDisplay;
     * // 用的时候是：
     * options.setLaunchDisplayId(mVirtualDisplay.getDisplay().getDisplayId());
     * ```
     *
     * `android.hardware.display.VirtualDisplay` **不是** `android.view.Display`
     * （它是个 final 类，里面包着一个 `Display`）——
     * 旧代码只认 `android.view.Display`，所以在 API 28（车机系统）上
     * **永远取不到 displayId** → 判据恒为「不知道」
     * → **黑屏自愈那一整级在车机上等于没生效**。
     *
     * ## 取 displayId 的坑（第130轮实测踩过）
     *
     * `ActivityView` 内部有两块「display」：
     * - `mHost.mDisplay` —— **承载面自己所在的那个显示器**（我们桌面的 display 0），
     *   不是虚拟显示器！拿它当虚拟显示器的 id → 跟任何 task 都对不上
     *   → **把正常的画面判成「任务不在我们的 display 上」**（实测误判并重启了高德）；
     * - `mVirtualDisplay`（在 `ActivityView` 或 `mHost` 上）—— 才是我们要的。
     *
     * 所以取值的顺序是：公开方法 → `mVirtualDisplay` → `mHost.mVirtualDisplay`
     * → **只有当它确实是 VirtualDisplay 时**才用 `mHost.mDisplay`。
     *
     * 取舍规则全在纯逻辑里（[VirtualDisplayIdResolver]），这里只负责「探」。
     *
     * @return null = 取不到（判据不可用，调用方必须按「不知道」处理）
     */
    fun virtualDisplayIdOf(view: View): Int? {
        // 0) 第226轮：自己建的虚拟屏（窗口透明时的画中画镜像路线）
        synchronized(hostedDisplayIds) { hostedDisplayIds[view] }?.let { return it }

        val candidates = ArrayList<VirtualDisplayIdResolver.Candidate>(4)

        // 1) 公开方法（API 30+）
        val publicId = runCatching {
            view.javaClass.getMethod("getVirtualDisplayId").invoke(view) as Int
        }.getOrNull()
        candidates += VirtualDisplayIdResolver.Candidate(
            VirtualDisplayIdResolver.Source.PUBLIC_API,
            publicId,
            confirmedVirtual = true,
        )

        // 2) ActivityView 自己持有的 mVirtualDisplay
        //    AOSP 9 起它是 android.hardware.display.VirtualDisplay（**不是** Display），
        //    所以交给解析器剥一层取 id。
        val own = findField(view, "mVirtualDisplay")?.let { readField(it, view) }
        candidates += VirtualDisplayIdResolver.Candidate(
            VirtualDisplayIdResolver.Source.OWN_VIRTUAL_DISPLAY,
            VirtualDisplayIdResolver.displayIdOfVirtualDisplayLike(own),
            confirmedVirtual = true,
        )

        // 3) mHost.mVirtualDisplay（API 27 及更早的 ActivityViewHost）
        // 4) mHost.mDisplay —— **必须确认它是 VirtualDisplay**
        //    （ActivityViewHost.mDisplay 是承载面自己所在的显示器，不是虚拟显示器）
        val host = findField(view, "mHost")?.let { readField(it, view) }
        if (host != null) {
            val hostVirtual = findField(host, "mVirtualDisplay")?.let { readField(it, host) }
            candidates += VirtualDisplayIdResolver.Candidate(
                VirtualDisplayIdResolver.Source.HOST_VIRTUAL_DISPLAY,
                VirtualDisplayIdResolver.displayIdOfVirtualDisplayLike(hostVirtual),
                confirmedVirtual = true,
            )
            val hostDisplay = findField(host, "mDisplay")?.let { readField(it, host) }
            candidates += VirtualDisplayIdResolver.Candidate(
                VirtualDisplayIdResolver.Source.HOST_DISPLAY,
                VirtualDisplayIdResolver.displayIdOfVirtualDisplayLike(hostDisplay),
                confirmedVirtual = VirtualDisplayIdResolver.looksLikeVirtualDisplay(hostDisplay),
            )
        }

        // 我们自己的窗口所在那块屏（车机是多屏的）—— 拿来排除「误把自己当成虚拟屏」
        val ownDisplayId = runCatching { view.display?.displayId }.getOrNull()
        return VirtualDisplayIdResolver.pick(candidates, ownDisplayId)
    }

    /**
     * 取承载面的 **VirtualDisplay 对象**（第三百零六轮）。
     *
     * 取值顺序与 [virtualDisplayIdOf] 完全一致（同一套反射字段），
     * 只是**返回对象本身**，用来问它「你的输出 Surface 还在吗」。
     *
     * ## 为什么要这个对象
     *
     * 车机（API 28）上「task 在不在我们的虚拟屏」判不出来（[displayIdOfTask] 的
     * `displayId` 字段在 API 28 上根本不存在 → 恒为 UNKNOWN）；
     * 而黑屏的真身往往不是「task 跑了」，是 **VirtualDisplay 的输出面丢了**：
     * AOSP 9 的 `ActivityView` 在 surface 销毁时只做 `mVirtualDisplay.setSurface(null)`，
     * surface 重建时再 `setSurface(newSurface)` —— 车机上这一步实测**偶尔没生效**
     * ⇒ task 明明还在我们的虚拟屏上、内容也还在画，但**没有输出面** ⇒ 用户看到一块黑，
     * 只有「全屏一次再还原」（重新下发启动、重建承载面）才能恢复。
     *
     * @return null = 取不到（不是 VirtualDisplay / 反射失败）
     */
    fun virtualDisplayOf(view: View): Any? {
        // 1) ActivityView 自己持有的 mVirtualDisplay（AOSP 9 起在这里）
        val own = findField(view, "mVirtualDisplay")?.let { readField(it, view) }
        if (VirtualDisplayIdResolver.looksLikeVirtualDisplay(own)) return own
        // 2) mHost.mVirtualDisplay（API 27 及更早）
        val host = findField(view, "mHost")?.let { readField(it, view) }
        if (host != null) {
            val hostVirtual = findField(host, "mVirtualDisplay")?.let { readField(it, host) }
            if (VirtualDisplayIdResolver.looksLikeVirtualDisplay(hostVirtual)) return hostVirtual
        }
        return null
    }

    /**
     * 取这个 VirtualDisplay **当前的输出 Surface**（第三百零六轮）。
     *
     * `VirtualDisplay.getSurface()` 是公开 API；返回 null 表示这个虚拟屏
     * **根本没有输出面** —— 此时它上面的内容画到哪里都没人看得到，用户看到的就是黑。
     *
     * @return null = 没有输出面 / 反射失败（两种情况都按「需要体检」处理）
     */
    fun displaySurfaceOf(virtualDisplay: Any): Surface? = runCatching {
        virtualDisplay.javaClass.getMethod("getSurface").invoke(virtualDisplay) as? Surface
    }.getOrNull()

    /**
     * 体检：承载面的 VirtualDisplay **现在有没有可用的输出面**（第三百零六轮）。
     *
     * @return true = 有且有效；false = **没有输出面**（画面必黑）；null = 判不了
     *         （取不到 VirtualDisplay，例如透明窗口镜像路线）
     */
    fun displaySurfaceHealthy(view: View): Boolean? {
        val vd = virtualDisplayOf(view) ?: return null
        val current = displaySurfaceOf(vd) ?: return false
        if (!current.isValid) return false
        // 第三百零六轮（第二版）：**光 isValid 不够**。
        //
        // SurfaceView 的 surface 被销毁重建后，旧 Surface 对象在 GC/release 之前
        // 仍然 `isValid() == true`；而 VirtualDisplay 还绑在**旧的那个** surface 上
        // ⇒ 虚拟屏有内容却没画到新 surface 上 ⇒ 一块黑，判据却说「健康」。
        // 所以必须要求「绑的就是 SurfaceView 现在的这个 surface」（同一个对象）。
        val live = surfaceOf(view) ?: return false
        if (!live.isValid) return false
        return current === live
    }

    /**
     * 诊断用：VirtualDisplay 绑的 surface 与 SurfaceView 现在的 surface
     * **是不是同一个对象**（第三百零六轮）。
     *
     * @return null = 取不到；true = 同一个；false = 不是（= 绑的是旧的/别的 surface）
     */
    fun displaySurfaceIdentitySame(view: View): Boolean? {
        val vd = virtualDisplayOf(view) ?: return null
        val current = displaySurfaceOf(vd) ?: return null
        val live = surfaceOf(view) ?: return null
        return current === live
    }

    /**
     * 承载面的输出面丢了就**重新绑上**（第三百零六轮，不重启应用）。
     *
     * ## 这是黑屏的「不流血」修法
     *
     * 车机上的黑屏大多是「VirtualDisplay 的输出面为 null/失效」（见 [virtualDisplayOf]），
     * 而承载应用的 task 和内容都好好的。这时**不需要**重启高德（那会丢路线），
     * 只要把 `SurfaceView` 现在的 surface 重新 `setSurface` 给 VirtualDisplay，
     * 画面就立刻回来了 —— 效果等同于用户手动「全屏 → 还原」，但不打断应用。
     *
     * ## 只在真坏的时候动手
     *
     * 输出面存在且 `isValid()` 时**什么都不做**（返回 false），
     * 避免每 3 秒的看门狗把好好的承载面反复重绑。
     *
     * @return true = 发现输出面丢失并已重绑（调用方应当把这当成一次自愈）
     */
    fun reattachDisplaySurface(view: View, tag: String): Boolean {
        val vd = virtualDisplayOf(view) ?: return false
        val current = displaySurfaceOf(vd)
        val surface = surfaceOf(view) ?: return false
        if (!surface.isValid) return false
        // 绑的就是现在这个 surface 且有效 → 健康，不动
        if (current != null && current.isValid && current === surface) return false
        val ok = runCatching {
            vd.javaClass.getMethod("setSurface", Surface::class.java).invoke(vd, surface)
            true
        }.getOrElse { e ->
            Logx.w(
                LogTags.NAV_UI,
                "画中画承载面重绑输出面失败",
                e,
                "tag" to tag,
            )
            false
        }
        if (ok) {
            Logx.w(
                LogTags.NAV_UI,
                "画中画承载面输出面丢失，已重新绑定",
                "tag" to tag,
                "wasNull" to (current == null),
            )
        }
        return ok
    }

    /**
     * 承载应用 task 的归属快照（第224轮）。
     *
     * @property state 四态判据（[HostTaskDisplay]）
     * @property ourDisplayId 我们自己的 VirtualDisplay id；null = 取不到
     * @property taskDisplayIds 匹配到承载应用的 task 各自的 displayId（读不到某项时为 null）
     * @property taskWidthsDp 同上各 task 的显示配置宽（dp，第321轮的宽度证据；读不到为 null）
     */
    data class HostTaskInfo(
        val state: HostTaskDisplay.State,
        val ourDisplayId: Int?,
        val taskDisplayIds: List<Int?>,
        val taskWidthsDp: List<Int?> = emptyList(),
    )

    /**
     * 查「承载应用的 task 现在在哪块屏上」（第224轮）。
     *
     * ## 为什么下沉到这里
     *
     * 这段能力原来在 `PipSurface.isTaskOnOurDisplay()` 里（第130/140轮），
     * 但第224轮 `ReadyStarter` 也要用同一个判断 —— 两份实现必然分叉。
     * 所以统一搬到这里：**判据只有一份**，`PipSurface` 与 `ReadyStarter` 都调它。
     *
     * ## 两个「查不到」的区别
     *
     * - `getRunningTasks` 返回**空列表** → 我们看不到全量 task（无权限 / 时序）
     *   ⇒ [HostTaskDisplay.State.UNKNOWN]，**不能**当成「task 没了」；
     * - 列表非空但没有承载应用的 task → 真的被系统回收了
     *   ⇒ [HostTaskDisplay.State.NOT_FOUND]。
     *
     * ## 第224轮补：API 28 没有 `RunningTaskInfo.displayId`
     *
     * 之前这里直接 `displayIdOfTask()`（反射 `displayId`），而 AOSP 9 的
     * `RunningTaskInfo` **根本没有这个字段**（实测字段清单见 [displayIdOfTask]）——
     * 于是「task 在哪块屏」在车机与基准模拟器上恒为 null，四态永远 UNKNOWN。
     *
     * ## 第321轮补：宽度作第二套证据（这一条补上后判据才真的可用）
     *
     * 第224轮把 API 28 上的判据留在安全侧（判不准就不动），代价是
     * 「task 真的跑到主屏上」也没人管 —— 用户报的
     * 「dock 全屏打开地图 → 直接切导航页 → 画中画黑屏」正是这个洞：
     * 承载面重建时判成 UNKNOWN → 既不搬也不重拉，黑屏自愈也拿不到证据。
     *
     * 现在读 `RunningTaskInfo.configuration.screenWidthDp`，用宽度判：
     * 任务宽 == 我们虚拟屏宽 → 在我们屏上；== 主屏宽 → 在别的屏上；
     * 都不是 → 判不准。`displayId`（API 29+）仍然是更精确的第一证据。
     *
     * @param view 承载面（用来取我们自己的 VirtualDisplay id）
     * @param pkg 承载应用包名
     */
    @Suppress("DEPRECATION")
    fun hostTaskInfo(view: View, pkg: String): HostTaskInfo {
        val ourId = virtualDisplayIdOf(view)
        if (pkg.isBlank()) {
            return HostTaskInfo(HostTaskDisplay.State.UNKNOWN, ourId, emptyList())
        }
        // 搬家途中 task 的 displayId 正在变，快照不可信。
        val migrating = HostTaskMigration.isMigrating(pkg)
        val am = view.context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val tasks = runCatching { am?.getRunningTasks(MAX_HOST_TASKS) }.getOrNull()
        if (tasks.isNullOrEmpty()) {
            // 连 task 列表都看不到 ⇒ 判不准（不是「task 没了」）。
            return HostTaskInfo(HostTaskDisplay.State.UNKNOWN, ourId, emptyList())
        }
        // 注意：**不能用 baseIntent** —— API 28 上是隐藏字段，反射会 NoSuchFieldError。
        val mine = tasks.filter {
            it.baseActivity?.packageName == pkg || it.topActivity?.packageName == pkg
        }
        val displayIds = mine.map { displayIdOfTask(it) }
        // —— 第321轮：displayId 读不到时补「任务显示配置的宽度」这第二套证据 ——
        //
        // 上面 displayIds 在本平台（车机 API28 / AOSP 9）**恒为 null**（没有 displayId 字段），
        // 所以四态判据一直恒 UNKNOWN。补上宽度证据后，「task 真的在主屏上」就能被判成
        // OFF_OUR_DISPLAY —— 承载面重建时才有机会把 task 搬回虚拟屏（而不是黑着不动）。
        // 规则与搬移守护共用一份（`HostTaskMigrator.screenVerdict`）。
        val taskWidths = mine.map { HostTaskMigration.taskWidthDp(it) }
        val state = HostTaskDisplay.stateOf(
            ourDisplayId = ourId,
            taskDisplayIds = displayIds,
            migrating = migrating,
            taskWidthsDp = taskWidths,
            ourWidthDp = HostTaskMigration.ourDisplayWidthDp(view),
            mainWidthDp = HostTaskMigration.mainDisplayWidthDp(view),
        )
        return HostTaskInfo(state, ourId, displayIds, taskWidths)
    }

    /** 只要状态时的简写。 */
    fun hostTaskState(view: View, pkg: String): HostTaskDisplay.State =
        hostTaskInfo(view, pkg).state

    /**
     * 释放承载面。
     *
     * 拆解顺序
     * `setCallback(null)` → → 从容器里移除。
     *
     * 不释放的话 VirtualDisplay 和被承载应用的 task 会一直留着 ——
     * 副画/主画来回切几次就能在车机上看到一堆残留任务和黑屏。
     */
    fun release(view: View?) {
        val v = view ?: return
        // 先停掉「等承载面就绪」的等待器 —— 承载面都拆了，就不该再把应用拉起来。
        val starter = synchronized(starters) { starters.remove(v) }
        starter?.cancel()
        // 摘掉 surface 回调，避免承载面拆了之后还来回调自愈逻辑。
        val cb = starter?.surfaceCallback
        if (cb != null) {
            runCatching {
                val surfaceView = findField(v, "mSurfaceView")?.let { readField(it, v) } as? android.view.SurfaceView
                surfaceView?.holder?.removeCallback(cb)
            }.onFailure {
                Logx.d(LogTags.NAV_UI, "摘 SurfaceView 回调失败", "reason" to it.message)
            }
        }
        runCatching {
            v.javaClass.getMethod("setCallback", Class.forName("android.app.ActivityView\$Callback"))
                .invoke(v, null)
        }
        runCatching {
            v.javaClass.getMethod("setCallback", Class.forName("android.app.ActivityView\$StateCallback"))
                .invoke(v, null)
        }
        runCatching {
            v.javaClass.getMethod("release").invoke(v)
        }.onFailure {
            Logx.d(LogTags.NAV_UI, "释放 ActivityView 失败", "reason" to it.message)
        }
    }

    /**
     * 尺寸变化时同步 VirtualDisplay，否则画面会拉伸/黑边（resizeVirtualDisplay）。
     *
     * ## 为什么要多调一次
     *
     * resize 之后紧接着
     * `activityView.onLocationChanged()` —— 它会把承载任务的**显示配置**刷新一遍，
     * 应用才会按新的显示尺寸重新排版。
     *
     * 只 resize 不通知的话，应用会拿旧尺寸的布局硬塞进新画面里：
     * **画中画全屏 → 还原**之后地图会被放大裁掉一块（模拟器实测：
     * 高德按 1920 宽排的版，还原到 1363 宽后仍按旧尺寸绘制，看着像被放大 1.4 倍。
     */
    fun resizeVirtualDisplay(view: View, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        // 排障场景：「画中画面拉伸 / 黑边」——尺寸同步用 DEBUG，不落盘。
        Logx.d(LogTags.NAV_UI, "ActivityView 同步 VirtualDisplay 尺寸", "w" to w, "h" to h)
        runCatching {
            // API 30+：VirtualDisplay 由 ActivityView 自己持有（mVirtualDisplay）
            val own = findField(view, "mVirtualDisplay")
            if (own != null) {
                readField(own, view)?.let { resizeDisplay(it, w, h, view) }
                notifyLocationChanged(view)
                return@runCatching
            }
            // API 29：display 挂在 mHost 上
            val hostField = findField(view, "mHost")
            if (hostField != null) {
                val host = readField(hostField, view)
                if (host != null) {
                    val m = findField(host, "mDisplay") ?: findField(host, "mVirtualDisplay")
                    if (m != null) {
                        readField(m, host)?.let { resizeDisplay(it, w, h, view) }
                    }
                }
            }
            notifyLocationChanged(view)
        }
    }

    /**
     * 通知承载面「位置/尺寸变了」（里的
     * `activityView.onLocationChanged()`。
     *
     * AOSP 9 的 `ActivityView.onLocationChanged()` 会让承载任务刷新显示配置，
     * 应用据此重新排版 —— 少了这一步，全屏还原后画面比例会错。
     */
    private fun notifyLocationChanged(view: View) {
        runCatching {
            view.javaClass.getMethod("onLocationChanged").invoke(view)
        }.onFailure {
            // 老平台没有这个方法 → 忽略（画面拉伸由 resize 兜底）
            Logx.d(LogTags.NAV_UI, "ActivityView onLocationChanged 调用失败", "reason" to it.message)
        }
    }

    /** 调整 VirtualDisplay 尺寸（不同固件签名不一样，三参优先）。 */
    private fun resizeDisplay(display: Any, w: Int, h: Int, view: View) {
        val dpi = view.context.resources.displayMetrics.densityDpi
        val three = display.javaClass.methods.firstOrNull {
            it.name == "resize" && it.parameterTypes.size == 3
        }
        if (three != null) {
            three.invoke(display, w, h, dpi)
        } else {
            display.javaClass.methods.firstOrNull {
                it.name == "resize" && it.parameterTypes.size == 2
            }?.invoke(display, w, h)
        }
    }
}
