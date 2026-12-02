package com.cardesk.launcher.core

/**
 * Android 9（API 28）画中画承载任务「补一次 onResume 唤醒」的纯逻辑选栈与闸门。
 *
 * ## 根因背景（car15 / Android 9 单 resumed 限制）
 *
 * Android 9 全局同时只能有一个 Activity 处于 `RESUMED` 状态（多屏多 resume 从 Android 10 才引入）：
 *
 * 1. 桌面切到后台（用户打开设置 / 其它 App → `MainActivity.onStop`）时，
 *    `ActivityView` / `PipMirrorHost` 把虚拟屏输出面置空（`VirtualDisplay` 变 `OFF`），
 *    虚拟屏上的高德 `MainMapActivity` 走 `onStop()` 并销毁 `MapSurfaceView`（`surfaceDestroyed`）；
 * 2. 用户按 HOME 回到桌面首页（`page=0`）时，导航页处于离屏保活态，虚拟屏输出面重建变 `ON`，
 *    高德只走到 `onStart()` → 停在 `PAUSED`（全局唯一的 `RESUMED` 槽被 `MainActivity` 占着）；
 * 3. 高德只在 `onResume()` 里重建 `MapSurfaceView`，`onStart()` 不会建；
 *    而为了不把正在导航的高德踢回首页，承载面重建时又不重发 `startActivity(Intent)`；
 * 4. 于是用户从首页切到导航页时，高德仍停在 `PAUSED`、零 `MapSurfaceView` → 画中画纯黑，
 *    必须手动点一下画中画让 WMS 把焦点移到虚拟屏触发 `onResume()` 才恢复。
 *
 * 修法：通过 `IActivityManager.setFocusedStack(stackId)`（严格限定在「我们的虚拟屏」上的栈）
 * 给既有承载任务补一次焦点/唤醒，触发 `onResume()` 重建渲染面，**不重发 Intent、不打断导航路线**。
 */
object PipResumeWake {

    /**
     * 「外部全屏窗口刚退出」后允许补一次唤醒的最小间隔（毫秒）。
     *
     * 360 环影的状态回调**不是只报变化**：车机通道每轮询一次就回调一次
     * （真车诊断包里 `on=false` 每分钟好几条），退出瞬间还会抖出 `true→false→true→false`。
     * 8 秒足够吃掉这种抖动，又不会把「用户其实想再开一次 360」拖太久。
     */
    const val OVERLAY_WAKE_COOLDOWN_MS = 8_000L

    /**
     * 「外部全屏窗口（360 环影）刚退出」这一下，要不要给画中画补一次唤醒？
     *
     * ## 为什么单独一条闸门
     *
     * 360 的画面是**车机厂商的窗口**盖在桌面上（`LauncherView` 的 360 回调注释：
     * 桌面不弹浮层、不缩放），桌面自己的 `onStop`/`onPause` 不一定会来，所以「360 退出」这个**事件**
     * 是我们唯一能拿到的、免费的时机。用它补一次 onResume 唤醒，
     * 承载应用就不用等看门狗（3 秒一轮 + 4 帧阈值）才发现自己该重画。
     *
     * 三道闸：
     * - **必须是真退出**（`wasOn == true && nowOn == false`）——
     *   首次回调（`wasOn == null`）不动手，重复的 `false` 也不动手；
     * - **距上次唤醒够久**（[cooldownMs]）—— 抖动不会连打两次；
     * - 其余（有承载面 / 画中画可见 / 桌面在屏上）由调用方判。
     *
     * @param wasOn 上一次收到的 360 状态（`null` = 还没收到过）
     * @param nowOn 这一次收到的 360 状态
     * @param sinceLastWakeMs 距上次「外部窗口退出唤醒」的毫秒数（`Long.MAX_VALUE` = 从没做过）
     * @param cooldownMs 冷却
     */
    fun shouldWakeAfterOverlay(
        wasOn: Boolean?,
        nowOn: Boolean,
        sinceLastWakeMs: Long,
        cooldownMs: Long = OVERLAY_WAKE_COOLDOWN_MS,
    ): Boolean = wasOn == true && !nowOn && sinceLastWakeMs >= cooldownMs

    /** `IActivityManager.getAllStackInfos()` 拍平后的单条栈快照。 */
    data class StackTarget(
        val stackId: Int,
        val displayId: Int,
        val topPackage: String?,
        val taskIds: List<Int>,
        val taskNames: List<String>,
    )

    /** 选出的待唤醒目标（一定落在我们的虚拟屏上）。 */
    data class PickedStack(
        val stackId: Int,
        val topTaskId: Int?,
    )

    /**
     * 当前是否应当执行一次「补 onResume 唤醒」。
     *
     * 六道闸全过才动手：
     * - [needsWake]：确实经历过 `onStop` / surface 销毁重建或离屏冷启（避免反复抢焦点）；
     * - [contentVisible]：导航页画中画此刻正在屏幕上可见（绝不在首页偷焦点）；
     * - [hostOnScreen]：桌面窗口在屏幕上（绝不打断前台全屏应用）；
     * - [hasContent] 且 [!pkgBlank]：承载面和包名有效；
     * - [!externalOverlayOn]：**外部全屏覆盖层（360 环影）没开着** ——
     *   倒车影像盖在桌面之上时 `hostOnScreen` 仍为 true（桌面收不到 `onStop`），
     *   光靠它会漏判；在倒车画面里 `setFocusedStack` 抢焦点是**行车安全**问题
     *   （验收阻断项 1）。
     */
    fun shouldWake(
        needsWake: Boolean,
        contentVisible: Boolean,
        hostOnScreen: Boolean,
        hasContent: Boolean,
        pkgBlank: Boolean,
        externalOverlayOn: Boolean = false,
    ): Boolean = needsWake && contentVisible && hostOnScreen && hasContent && !pkgBlank &&
        !externalOverlayOn

    /**
     * 从系统全部栈里挑出**严格落在我们虚拟屏 [ourDisplayId] 上**的承载栈。
     *
     * 绝不碰主屏（`displayId <= 0`）或其它显示器的栈 —— 就算用户把高德全屏打开在主屏，
     * 这里也会返回 null，绝不误动主屏任务。
     */
    fun pickStackOnDisplay(
        ourDisplayId: Int?,
        pkg: String,
        stacks: List<StackTarget>,
    ): PickedStack? {
        if (ourDisplayId == null || ourDisplayId <= 0) return null
        val onOurs = stacks.filter { it.displayId == ourDisplayId && it.taskIds.isNotEmpty() }
        if (onOurs.isEmpty()) return null
        val matched = if (pkg.isNotBlank()) {
            onOurs.firstOrNull { stack ->
                stack.topPackage == pkg ||
                    stack.taskNames.any { it == pkg || it.startsWith("$pkg/") }
            }
        } else {
            null
        }
        val chosen = matched ?: onOurs.first()
        return PickedStack(
            stackId = chosen.stackId,
            topTaskId = chosen.taskIds.lastOrNull(),
        )
    }
}
