package com.cardesk.launcher.ui.pip

import com.cardesk.launcher.core.HostTaskDisplay
import com.cardesk.launcher.core.PipRenderPlan

/**
 * 画中画**黑屏自愈**的判据与分级决策 —— 纯逻辑（不碰 View，可 JVM 单测）。
 *
 * ## 为什么要有这个文件（第130轮）
 *
 * 第129轮取证时撞见「画中画黑屏」，查下来是**一整条链子断了**：
 *
 * 1. **黑屏从来没被桌面发现过** —— 判黑的探针压根没在工作
 *    （见 [PipFrameProbe] 的注释：以前取不到 surface 时是**静默跳过**的，
 *    连一行日志都不留）；
 * 2. 于是「黑屏自愈」永远不会触发；
 * 3. 就算触发了，**只自愈一次**（`blackHealDone`），
 *    而且动作只有「重发一次启动」这一档 —— 承载应用的 task
 *    真挂在**旧 VirtualDisplay** 上时，重发启动救不回来 → **永久黑屏**。
 *
 * 这个文件把「判黑」和「该做什么」两件事从 View 代码里抽出来，
 * 变成可以单测的纯函数。
 *
 * ## 判据：三条
 *
 * | 判据 | 含义 | 可信度 |
 * |---|---|---|
 * | [taskOffDisplay] | 承载应用的 Activity **不在我们的 VirtualDisplay 上** | **权威**（直接对应黑屏的成因） |
 * | [sawContent] + 连续黑帧 | 像素判黑（**只有证明采样能看到应用画面之后**才认） | 辅助 |
 * | 连续空帧 | 整片**没有结构**（只剩容器底色；日间白屏 / 夜间黑屏） | 辅助（BUG-20261202-02 新增） |
 * | 连续盲帧超时 | 长时间「看不见承载面」（只在盲帧确实代表「没有画面」的配置下认） | 辅助（长黑轮新增） |
 *
 * ### 为什么像素判黑不能单独用（第130轮实测）
 *
 * 原来判黑靠 `PixelCopy` 采承载面的画面。实测（模拟器 + 高德）：
 *
 * ```
 * 画中画画面采样：状态变化 black=true maxLuma=0 avgLuma=0 brightPct=0
 * ```
 *
 * 而同一时刻**屏幕截图**上高德明明在渲染地图。
 *
 * 原因：`ActivityView` 内部是 `SurfaceView`，它的内容画在**独立的图层**上，
 * 而窗口自己的缓冲在那个位置是**透明的洞** ——
 * `PixelCopy.request(window, …)` 拷到的是**窗口缓冲**，拷不到那个图层。
 * 于是「应用画面是黑的」和「我们根本看不见应用画面」在数据上**完全一样**。
 *
 * 拿它当判据 = **把正常的高德判成黑屏**（实测确实误判并重启了高德）。
 *
 * 所以像素判黑必须**先证明采样能看到应用画面**（[sawContent]）才生效；
 * 而真正管用的判据是 [taskOffDisplay]。
 *
 * ## 长黑轮：三条判据在真车上**全都失效**（长时间黑屏不自愈的根因）
 *
 * 真车诊断包（导航应用画中画，切到其它页较久后回来仍黑）里的采样证据：
 *
 * ```
 * 重新看得见承载面 opaquePct=100 blind=14
 * 状态变化 black=true opaquePct=100 maxLuma=238 avgLuma=32 brightPct=1 streak=1
 * 状态变化 black=false … streak=0
 * 看不见承载面（半透明窗口/透明洞），不判黑 opaquePct=0
 * ```
 *
 * 1. 承载面没有画面时，采样的第一表现是 **BLIND**（窗口缓冲在该位置是透明的洞），
 *    不是连续黑帧：42 秒里连续 14 帧全盲，只在末尾夹了 **1 帧**黑
 *    （亮像素占比 1%，压在地图暗帧的 2% 阈值边上）。
 * 2. 旧规则「盲帧清零连续黑帧」⇒ 连续黑帧永远到不了阈值 ⇒ 自愈永不触发。
 * 3. 权威判据 [taskOffDisplay] 在车机上恒为「判不准」
 *    （调试构建拿不到别人 task 的 displayId ⇒ [HostTaskDisplay] 返回 UNKNOWN）；
 *    输出面体检只看「VirtualDisplay 绑的 surface 还在不在」，不看「有没有画面」。
 *
 * 修复分两半：
 *
 * - 盲帧不再清零连续黑帧（见 `PipSampleGate.nextBlackStreak`）；
 * - 本文件新增**盲帧超时判据**：连续够多帧看不见承载面 ⇒ 按「没有画面」自愈。
 *   它只在盲帧确实代表「没有画面」的配置下启用（见 [blindCanMeanLost]）——
 *   半透明窗口（视频壁纸）下盲帧是正常的（第224轮踩过），永不启用。
 *
 * ## 分级自愈
 *
 * | 阶段 | 动作 | 为什么 |
 * |---|---|---|
 * | 0 | [Action.RELAUNCH] 重发启动 | 轻量：多数黑屏是「承载应用的 Activity 被回收」，拉起来就好 |
 * | 1 | [Action.REBUILD] **重建承载面** | 重量：task 挂在**旧 VirtualDisplay** 上时，重发启动只会把旧 task 拉回来（旧 display！）→ 还是黑。必须拆掉旧承载面、连同旧 VirtualDisplay 一起释放，再干净地重建 |
 * | 2 | 放弃 | 再重建也是白搭（例如承载应用自己就是黑的）。**绝不能无限重启** —— 反复重启比一直黑更烦人 |
 *
 * 每级之间有**递增冷却**（见 [cooldownFor]）：黑屏是用户可见的故障，
 * 第一次要快（8s），第二次可以慢些（20s），第三次直接放弃。
 *
 * ## BUG-20261202-02：日间白屏（**空帧**）此前根本发现不了
 *
 * 真车反馈：倒车 360 退出 / 偏航重新规划之后，导航画中画**日间白屏、夜间黑屏**，
 * 点全屏再返回才恢复。按渲染链路推断（也是新判据的依据）：那块区域只剩
 * **卡面底色**（`Skin.flat` 那层，日间 `0xBAFFFFFF` 白 / 夜间 `0xA8161B22` 黑），
 * 采样完全可用、也不暗 —— 老的两条像素判据都够不着：
 *
 * - 判黑看的是「暗」，白帧根本不暗；
 * - 盲帧看的是「透明洞」，白帧一点都不透明。
 *
 * 于是它被当成「有画面」→ 自愈永不触发 → 只能手动切全屏。
 * 夜里同一块区域是黑的，理论上判黑能命中，但黑帧判据要求 [sawContent]
 * （防误判闸），而承载应用停画之后采样里再也没有过真画面 ⇒ 同样触发不了。
 *
 * 所以补第三条判据：**连续空帧**（[com.cardesk.launcher.core.PipSampleGate] 里判成
 * `Frame.BLANK`）——
 * 「采样看得见、但整片没有结构」就是「只剩容器底色」，与颜色无关，
 * 白屏黑屏一网打尽。它不要求 [sawContent]：这条判据的证据来自**我们自己的窗口缓冲**，
 * 不是「应用画面黑不黑」，所以那道防误判闸对它没有意义。
 *
 * 阈值比黑帧宽一档（[BLANK_STREAK_LIMIT]，约 12 秒），并且照样走分级自愈 +
 * 冷却 + 重建后放弃，绝不会把承载应用反复重启。
 */
object PipBlackHeal {

    /** 自愈阶段：还没自愈过。 */
    const val STAGE_NONE = 0

    /** 自愈阶段：已经重发过一次启动。 */
    const val STAGE_RELAUNCH = 1

    /** 自愈阶段：已经重建过一次承载面。 */
    const val STAGE_REBUILD = 2

    /** 第一级自愈前的冷却（毫秒）。黑屏是用户可见的故障，第一次要快。 */
    const val COOLDOWN_FIRST_MS = 8_000L

    /** 第二级自愈前的冷却（毫秒）。 */
    const val COOLDOWN_SECOND_MS = 20_000L

    /** 自愈动作。 */
    enum class Action {
        /** 不动作（还没到判据，或者已经放弃）。 */
        NONE,

        /** 重发一次启动（轻量）。 */
        RELAUNCH,

        /** 重建承载面（重量：释放旧 VirtualDisplay 再干净重建）。 */
        REBUILD,
    }

    /**
     * 决策结果。
     *
     * @param action 该做什么
     * @param reason 为什么（进日志，便于事后对账）
     */
    data class Decision(val action: Action, val reason: String) {
        companion object {
            /** 不动作。 */
            val NONE = Decision(Action.NONE, "未达判据")
        }
    }

    /**
     * 连续全黑几帧才判黑。
     *
     * 看门狗 3s 一轮 → 3 帧 ≈ **9 秒**。避开地图加载中的短暂黑帧。
     */
    const val BLACK_STREAK_LIMIT = PipFrameProbe.BLACK_STREAK_LIMIT

    /**
     * 连续几帧「看不见承载面」才按「没有画面」自愈（长黑轮）。
     *
     * 看门狗 3s 一轮 → 10 帧 ≈ **30 秒**。比 [BLACK_STREAK_LIMIT] 宽松得多：
     * 盲帧是弱证据（透明洞在正常换帧时也会短暂出现），
     * 而且只在 [blindCanMeanLost] 成立的配置下才启用。
     */
    const val BLIND_STREAK_LIMIT = PipFrameProbe.BLIND_STREAK_LIMIT

    /**
     * 连续几帧「整片没有结构（只剩容器底色）」才按「没有画面」自愈（BUG-20261202-02）。
     *
     * 看门狗 3s 一轮 → 4 帧 ≈ **12 秒**。比黑帧多一档：
     * 空帧在正常使用里唯一可能出现的场合是「承载应用自己画了一个纯色页」
     * （启动页 / 全屏提示），那种页通常只停一两帧，12 秒足够避开。
     * 而用户报的白屏是**一直白着**，12 秒后必然超过。
     */
    const val BLANK_STREAK_LIMIT = 4

    /**
     * 「看不见承载面」能不能当成「没有画面」（= 黑屏证据）？
     *
     * ## 什么时候能认
     *
     * 盲帧（窗口缓冲在承载面位置是透明的洞）既可能来自「承载面没有画面」，
     * 也可能来自「窗口本身就是半透明，我们永远采不到那一层」。
     * 只有前一种才有诊断价值 —— 真车实测（[PipRenderPlan] 两条路线）：
     *
     * | 路线 | 窗口 | 有画面时采样 | 盲帧的含义 |
     * |---|---|---|---|
     * | [PipRenderPlan.Mode.LAYER] | 不透明 | 不透明像素 ≈ 100% | **承载面没有画面** ⇒ 认 |
     * | [PipRenderPlan.Mode.LAYER] | 半透明 | 恒为 0%（第224轮的误判来源） | 说明不了 ⇒ **不认** |
     * | [PipRenderPlan.Mode.MIRROR] | 任意 | 不透明像素 ≈ 100%（画进窗口缓冲） | **承载面没有画面** ⇒ 认 |
     *
     * `null`（降级成静态卡片 / 还没建好）⇒ 判不准，**不认**（安全方向）。
     *
     * @param activeMode 当前承载内容实际走的路线（null = 没有承载面）
     * @param translucentWindow 桌面窗口当前是不是半透明
     * @return true = 盲帧可以当作「没有画面」的证据
     */
    fun blindCanMeanLost(activeMode: PipRenderPlan.Mode?, translucentWindow: Boolean): Boolean =
        when (activeMode) {
            PipRenderPlan.Mode.LAYER -> !translucentWindow
            PipRenderPlan.Mode.MIRROR -> true
            null -> false
        }

    /**
     * 「发黑的空帧」能不能当作「承载应用没画」的证据？（**纯函数**，可单测）
     *
     * ## 为什么要按渲染路线分
     *
     * | 路线 | 承载画面画在哪 | 「黑 + 无结构」意味着 |
     * |---|---|---|
     * | [PipRenderPlan.Mode.MIRROR] | 我们自己窗口的 `TextureView`（窗口缓冲） | 那块**确实没有应用画面** ⇒ 认 |
     * | [PipRenderPlan.Mode.LAYER] | 独立 SurfaceFlinger 图层（窗口挖洞） | 可能只是**采不到图层**（`0xFF000000` 黑洞） ⇒ 不认 |
     * | `null`（降级卡片 / 还没建好） | 没有承载面 | 判不准 ⇒ 不认 |
     *
     * 第 130 轮就是被这个洞坑过一次：不透明窗口下 `PixelCopy` 拷到黑洞，
     * 旧判据把**正常的高德**判成黑屏并重启了它。所以 `LAYER` 路线上，
     * 「发黑的空帧」必须继续走 [sawContent] / 已自愈过那道闸（见 [decide]）。
     *
     * 注意：**非黑**的空帧（[com.cardesk.launcher.core.PipSampleGate.Frame.BLANK]，
     * 日间白底那种）不受这条限制 —— 黑洞不会白得发亮。
     *
     * @param activeMode 当前承载内容实际走的路线（null = 没有承载面）
     */
    fun darkBlankCanMeanLost(activeMode: PipRenderPlan.Mode?): Boolean =
        activeMode == PipRenderPlan.Mode.MIRROR

    /**
     * 外部全屏覆盖层（360 环影 / 厂商 AVM 窗口）显示期间，看门狗要不要**完全停手**？
     *
     * ## 为什么必须停（验收阻断项 1）
     *
     * 360 画面是厂商窗口盖在桌面**之上**，桌面收不到 `onStop`（本次诊断包实证 0 条），
     * 所以 `isOnScreen` / `isShown` / `contentVisible` / 熄屏判据全是 true ——
     * 覆盖层期间看门狗会照常采样。而承载应用被盖住时**本来就可能停画**，
     * 于是「倒车入库看 360 超过 12 秒」就会被判成空帧 → 重发启动 / 重建承载面：
     *
     * 1. **抢焦点、干扰倒车影像**（行车安全）；
     * 2. 提前把 `STAGE_NONE → RELAUNCH → REBUILD` 的配额用光，
     *    等 360 真正退出、真需要自愈时反而直接进「已重建，放弃」。
     *
     * ⇒ 覆盖层显示期间：不采样、不体检、不搬屏、不自愈；等它退出再按需补一次唤醒。
     *
     * @param externalOverlayOn 外部全屏覆盖层是否正在显示
     */
    fun suspendedByOverlay(externalOverlayOn: Boolean): Boolean = externalOverlayOn

    /**
     * 每一级自愈之间的冷却。
     *
     * @param stage 已经自愈到第几级（[STAGE_NONE] = 还没自愈过）
     * @return 毫秒；[Long.MAX_VALUE] = 不该再自愈了
     */
    fun cooldownFor(stage: Int): Long = when (stage) {
        STAGE_NONE -> COOLDOWN_FIRST_MS
        STAGE_RELAUNCH -> COOLDOWN_SECOND_MS
        else -> Long.MAX_VALUE
    }

    /**
     * 承载应用的 Activity **不在**我们的 VirtualDisplay 上吗？（**纯函数**，可单测）
     *
     * ## 这就是黑屏的成因本身
     *
     * `ActivityView` 的画面 = 它那个 VirtualDisplay 上的内容。
     * 应用的 task 挂到别的 display 上（用户全屏拉走 / 换肤重建后旧 display
     * 没释放干净）时，我们的 VirtualDisplay 上就**什么都没有** → 一块黑。
     *
     * 判法跟 AOSP 官方 `VirtualDisplay Launcher` 示例一样：
     * `task.displayId == virtualDisplay.getDisplayId()`。
     *
     * ## 为什么要「判不准就当没黑」
     *
     * 拿不到我们的 displayId（反射失败）、或者一个 task 的 displayId 读不出来时，
     * **宁可漏判也不能误判** —— 误判的代价是**把用户正在用的应用重启**。
     *
     * @param ourDisplayId 我们这个承载面的 displayId（null = 取不到）
     * @param taskDisplayIds 承载应用那些 task 各自的 displayId（空 = 没找到 task）
     * @return true = **不在**我们的 display 上（= 黑屏）；false = 在 / 判断不了
     */
    fun isTaskOffDisplay(ourDisplayId: Int?, taskDisplayIds: List<Int>): Boolean =
        // 第224轮：判据下沉到 [HostTaskDisplay]（`ReadyStarter` 也要用同一份判断），
        // 这里改为**委托**，保证整条链路上只有一份实现、不会分叉。
        //
        // 语义完全一致：ourDisplayId == null → UNKNOWN → false；
        // 没有 task → NOT_FOUND → false；其余看是否有匹配。
        HostTaskDisplay.isOffScreenForBlackHeal(
            HostTaskDisplay.stateOf(ourDisplayId, taskDisplayIds),
        )

    /**
     * 这一轮该做什么动作。
     *
     * ## 判据（任一成立即判「黑屏」）
     *
     * 1. **[taskOffDisplay] = true** —— 承载应用的 Activity 不在我们的
     *    VirtualDisplay 上（它跑到别的显示器去了）。
     *    这就是黑屏的**成因本身**，不需要任何像素证据。
     * 2. **[sawContent] = true 且连续黑帧够多** —— 像素判黑。
     *    必须先见过应用画面（[sawContent]）才认这条 ——
     *    否则「我们采不到应用画面」（实测常态）会被当成「应用画面是黑的」，
     *    把正常承载的应用判成黑屏。
     * 3. **连续盲帧够多**（[blindMeansLost] 成立时）—— 长时间「看不见承载面」。
     *    承载面没有画面时，窗口缓冲在承载面位置是**透明的洞**，
     *    采样的第一表现是 BLIND 而不是黑帧（长黑轮真车证据）⇒ 必须有这条兜底。
     * 4. **连续空帧够多** —— 「采样看得见，但整片没有结构」⇒ 只剩容器底色
     *    （日间白屏 / 夜间黑屏，BUG-20261202-02）。这条分两档（验收阻断项 2）：
     *    - **非黑空帧**（`PipSampleGate.Frame.BLANK`，日间白底那种）⇒ **不要求** [sawContent]：
     *      它证明的是「我们的窗口缓冲里没有应用画面」，而且不可能是「采不到」的黑洞；
     *    - **发黑的空帧**（`PipSampleGate.Frame.BLACK` + 无结构，夜间深灰底那种）⇒ 仍受
     *      [darkBlankCanMeanLost]（渲染路线）/ [sawContent] / 已自愈过 的约束 ——
     *      `LAYER` 路线下「黑」可能只是拿不到应用图层（第 130 轮回滚的那条），
     *      不能拿它当「应用没画」的证据。
     *
     * ## 外部全屏覆盖层（360 环影）显示期间一律不动手
     *
     * 见 [suspendedByOverlay]：倒车影像盖在桌面之上，此时既不该采样自愈，
     * 也不该抢焦点 —— 否则倒车超过 12 秒就会把承载应用重启，还可能提前耗尽自愈配额。
     *
     * ## 然后
     *
     * 5. 冷却过了才动手（别连着重启）。
     * 6. 已重建过还黑 → **放弃**（绝不能无限重启承载应用）。
     *
     * @param healStage 已经自愈到第几级（[STAGE_NONE] = 还没自愈过）
     * @param sawContent 探针见过**应用画面**（像素判黑的第一道闸）
     * @param taskOffDisplay 承载应用的 Activity 不在我们的 VirtualDisplay 上
     * @param consecutiveBlack 连续全黑帧数
     * @param sinceLastHealMs 距上次自愈过了多久（`Long.MAX_VALUE` = 从没自愈过）
     * @param consecutiveBlind 连续「看不见承载面」的帧数
     * @param blindStreakLimit 连续盲帧到多少帧才算「没有画面」
     * @param blindMeansLost 当前配置下盲帧是否真的代表「没有画面」
     *   （见 [blindCanMeanLost]；半透明窗口下必须传 false）
     * @param consecutiveBlank 连续「整片没有结构」的帧数（含发黑的空帧）
     * @param consecutiveBrightBlank 其中「非黑」的那一段连续帧数（日间白底那一档）
     * @param blankStreakLimit 连续空帧到多少帧才算「没有画面」
     * @param darkBlankCanMeanLost 当前渲染路线下，「发黑的空帧」能不能当作「应用没画」的证据
     *   （见 [darkBlankCanMeanLost]；`LAYER` 路线必须传 false）
     * @param externalOverlayOn 外部全屏覆盖层（360 环影）是否正在显示 —— 显示期间一律不动手
     */
    fun decide(
        healStage: Int,
        sawContent: Boolean,
        taskOffDisplay: Boolean,
        consecutiveBlack: Int,
        sinceLastHealMs: Long,
        blackStreakLimit: Int = BLACK_STREAK_LIMIT,
        consecutiveBlind: Int = 0,
        blindStreakLimit: Int = BLIND_STREAK_LIMIT,
        blindMeansLost: Boolean = false,
        consecutiveBlank: Int = 0,
        consecutiveBrightBlank: Int = 0,
        blankStreakLimit: Int = BLANK_STREAK_LIMIT,
        darkBlankCanMeanLost: Boolean = false,
        externalOverlayOn: Boolean = false,
        focusSuspended: Boolean = false,
    ): Decision {
        // —— 覆盖层闸（验收阻断项 1）——
        //
        // 360 倒车影像 / 任何厂商全屏覆盖层显示期间，用户看的是那块画面：
        // 桌面这侧的采样没有参考意义（承载应用被盖住本来就可能停画），
        // 而自愈动作（重发启动 / 重建承载面 / 聚焦承载栈）会**抢焦点、干扰倒车影像**，
        // 还会提前把 STAGE_NONE→RELAUNCH→REBUILD 的配额用光，等 360 退出时反而没得修。
        if (suspendedByOverlay(externalOverlayOn)) {
            return Decision(Action.NONE, "外部全屏覆盖层显示中（360 环影），暂停体检与自愈")
        }
        // —— 焦点闸（双画）——
        //
        // Android 9 全局只有一个 resumed Activity（见 [PipFocusPolicy]）。
        // 双画下副画被暂停是布局的**常态**：它没有焦点，画面停住是必然的，
        // 黑帧 / 盲帧 / 空帧全都不能当故障证据 —— 这时候自愈（RELAUNCH / REBUILD）
        // 会重新 startActivity 抢焦点，把主画的地图按下去，制造出真正的事故。
        //
        // 连 task 跑出我们的虚拟屏也不在暂停态修：同一个抢焦点的道理。
        // 等它成为主画（双画关闭 / 换位）那一轮，看门狗自然会把该修的修掉。
        if (focusSuspended) {
            return Decision(Action.NONE, "焦点在另一块画中画上（双画只有一块能 resume），停画是预期")
        }
        // —— 已经重建过还黑 → 放弃（绝不能无限重启承载应用）——
        if (healStage >= STAGE_REBUILD) {
            return Decision(Action.NONE, "已重建过承载面仍黑，放弃（不再反复重启）")
        }
        // —— 判据 1：承载应用的 Activity 不在我们的 VirtualDisplay 上（权威）——
        val blackByTask = taskOffDisplay
        // —— 判据 2：像素判黑（必须先证明采样能看到应用画面）——
        val blackByPixels = sawContent && consecutiveBlack >= blackStreakLimit
        // —— 判据 3：长时间「看不见承载面」（长黑轮新增）——
        //
        // 两道闸：
        // 1. [blindMeansLost]：当前配置下盲帧确实代表「没有画面」
        //    （见 [blindCanMeanLost]；半透明窗口下永不成立）；
        // 2. 已经证明过「采样能看到画面」（[sawContent]）—— 否则可能只是应用
        //    还没画出第一帧（冷启动），30s 内不碰它，避免把慢启动重启掉。
        //    例外：已经重发过一次启动还看不见（stage ≥ [STAGE_RELAUNCH]）时，
        //    不再等画面证据 —— 这次要升级到「重建承载面」才有救。
        val hasBlindEvidence = blindMeansLost && (sawContent || healStage >= STAGE_RELAUNCH)
        val blackByBlind = hasBlindEvidence && consecutiveBlind >= blindStreakLimit
        // —— 判据 4：连续空帧（BUG-20261202-02 新增；验收阻断项 2 分档）——
        //
        // 「采样看得见，但整片没有结构」= 只剩容器底色（日间白屏 / 夜间黑屏）。
        //
        // 分两档，因为「黑」这个词有两种来源：
        //   · 非黑空帧（Frame.BLANK）：日间白底那种，绝不可能来自「采不到图层」的洞 ⇒ 免 sawContent；
        //   · 发黑的空帧（Frame.BLACK + 无结构）：夜间深灰底确实是这样，但 LAYER 路线下的
        //     0xFF000000 黑洞也长这样（第130轮把正常高德重启过）⇒ 必须过路线/见过画面这道闸。
        val blankReached = blankStreakLimit > 0 && consecutiveBlank >= blankStreakLimit
        val brightBlankReached = blankStreakLimit > 0 && consecutiveBrightBlank >= blankStreakLimit
        val darkBlankAllowed = darkBlankCanMeanLost || sawContent || healStage >= STAGE_RELAUNCH
        val blackByBlank = brightBlankReached || (blankReached && darkBlankAllowed)
        if (!blackByTask && !blackByPixels && !blackByBlind && !blackByBlank) {
            return Decision.NONE
        }
        // —— 冷却 ——
        val cooldown = cooldownFor(healStage)
        if (sinceLastHealMs < cooldown) {
            return Decision(Action.NONE, "冷却中（${sinceLastHealMs}ms < ${cooldown}ms）")
        }
        val why = when {
            blackByTask -> "承载应用的 Activity 不在我们的 VirtualDisplay 上"
            blackByPixels -> "连续黑帧 $consecutiveBlack 帧"
            brightBlankReached ->
                "连续 $consecutiveBlank 帧整片没有结构（只剩容器底色：日间白屏 / 夜间黑屏）"

            blackByBlank ->
                "连续 $consecutiveBlank 帧整片没有结构且整体发黑（夜间黑屏；渲染路线/见过画面证据已满足）"
            else -> "连续 $consecutiveBlind 帧看不见承载面（窗口缓冲在承载面位置是透明洞，长时间没有画面）"
        }
        return Decision(
            if (healStage >= STAGE_RELAUNCH) Action.REBUILD else Action.RELAUNCH,
            why,
        )
    }
}
