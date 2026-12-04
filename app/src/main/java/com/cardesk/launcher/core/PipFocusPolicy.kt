package com.cardesk.launcher.core

/**
 * 双画中画（主画 + 副画）的**焦点仲裁**纯逻辑。
 *
 * ## 为什么需要这条约定
 *
 * Android 9（API 28）全局同时只有**一个** Activity 能处于 `RESUMED` 状态
 * （多屏同时 resume 是 Android 10 才有的能力，机制见 [PipResumeWake] 的类注释）。
 * 一块画中画能持续出画面，靠的是「它所在虚拟屏的栈是当前 focused stack」——
 * 而 `startActivity(launchDisplayId)` 也好、`setFocusedStack` 也好，
 * 都会把**全局唯一的焦点**挪到自己那块屏上，另一块立刻 `onPause`。
 *
 * 地图类应用在 `onPause` 里就会销毁自己的渲染面，窗口只剩一层底色 ——
 * 日间白屏、夜间黑屏。这正是「双画中画一开，主画的地图就黑掉」的直接原因：
 *
 * - [com.cardesk.launcher.ui.LauncherView] 刷新画中画时**主画先、副画后**
 *   （`refreshPip` 先 `pip.show` 再 `pipSecondary.show`）；
 * - 360 退出回调也是**主画先、副画后**；
 * - 页面切回导航页时两块承载面都记了「欠一次唤醒」，副画的唤醒永远最后执行。
 *
 * 于是焦点永远停在副画上，地图永远是被暂停的那一块。
 *
 * ## 约定（本对象是这条约定的唯一出处）
 *
 * - **单画**（[dual] = false）：两块画中画互不相干，谁都不受限 ——
 *   与没有双画之前的版本**行为完全一致**；
 * - **双画**：**主画独占焦点**，副画是「静态跟随」：
 *   暂停时保留最后一帧，不主动唤醒、也不因「停画」自愈去抢焦点。
 *
 * 代价是双画下副画不刷新（Android 9 硬限制，没有第三条路）；
 * 收益是**地图永远是活着的那一块**——导航是安全相关的那一块，
 * 而副画（音乐 / 电台 / 车况之类）停一帧的代价小得多。
 */
object PipFocusPolicy {

    /** 一块画中画在双画布局里的角色。 */
    enum class Role { MAIN, SECONDARY }

    /**
     * 双画布局落定 / 副画启动后，等副画那条 `startActivity` 真正落地，
     * 再把焦点回收给主画的延迟（毫秒）。
     *
     * 副画的启动是**异步**的（`ReadyStarter` 要等 surface / VirtualDisplay 就绪，
     * 可能回调触发、可能轮询触发），所以不能在 `refreshPip` 里同步回收；
     * 500ms 足够覆盖「同步就绪」的常态，真慢启动还有启动回调那条路兜底
     * （[com.cardesk.launcher.ui.pip.PipSurface.onHostAppLaunched]）。
     */
    const val DUAL_RECLAIM_DELAY_MS = 500L

    /**
     * 这块画中画此刻**是否允许主动抢焦点**（= 是否允许排一次唤醒）。
     *
     * 单画下两块都允许；双画下只有主画允许。
     * 被挡住的一方不是「不需要唤醒」，而是「唤醒要记账、等轮到自己」——
     * 调用方负责把 `needsResumeWake` 留着，别把这次欠账丢掉。
     */
    fun mayWake(role: Role, dual: Boolean): Boolean = !dual || role == Role.MAIN

    /**
     * 这块画中画是否处于「焦点被另一块拿着」的**预期暂停**态。
     *
     * 看门狗拿到这个标志时**不能**把黑帧 / 盲帧 / 空帧当成故障去自愈：
     * 双画下副画被暂停是布局的常态，自愈只会把焦点再抢回来，
     * 让主画的地图黑掉 —— 那正是用户报的毛病。task 真的跑到别的屏上
     * 也不在暂停态自愈（同样会抢焦点），等它成为焦点那一轮再修。
     */
    fun focusSuspended(role: Role, dual: Boolean): Boolean = dual && role != Role.MAIN

    /**
     * 布局落定后要不要给主画补一次「焦点回收」。
     *
     * 条件：处于双画、且两块都真的有承载内容（副画是占位 / 与主画同应用时不回收，
     * 那两种情况下副画没有独立承载面，也就没有抢焦点的人）。
     */
    fun shouldReclaim(
        dual: Boolean,
        mainHasContent: Boolean,
        secondaryHasContent: Boolean,
    ): Boolean = dual && mainHasContent && secondaryHasContent
}
