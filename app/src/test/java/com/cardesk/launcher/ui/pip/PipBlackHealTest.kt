package com.cardesk.launcher.ui.pip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画中画**黑屏自愈**的判据与分级决策单测（第130轮）。
 *
 * ## 这条测试守住什么
 *
 * 第129轮撞见「画中画黑屏」，查下来是**一整条链子断了**：
 *
 * 1. 黑屏**从来没被桌面发现过**（探针压根没在工作）；
 * 2. 自愈只有**一次**机会 → 自愈一次不奏效就**永久黑屏**。
 *
 * 这里把「判黑」和「该做什么动作」两条决策钉死：
 * - **task 不在我们的 display 上 → 判黑**（权威判据，不需要像素证据）；
 * - **像素判黑必须先见过应用画面**（否则会把正常的高德判成黑屏 —— 实测踩过）；
 * - **分级不能退化**（必须能从「重发启动」升级到「重建承载面」，
 *   而且重建过之后必须**放弃**，绝不无限重启）。
 */
class PipBlackHealTest {

    private fun decide(
        healStage: Int = PipBlackHeal.STAGE_NONE,
        sawContent: Boolean = true,
        taskOffDisplay: Boolean = false,
        consecutiveBlack: Int = PipBlackHeal.BLACK_STREAK_LIMIT,
        sinceLastHealMs: Long = Long.MAX_VALUE,
        consecutiveBlank: Int = 0,
        consecutiveBrightBlank: Int = 0,
        darkBlankCanMeanLost: Boolean = false,
        externalOverlayOn: Boolean = false,
        focusSuspended: Boolean = false,
    ) = PipBlackHeal.decide(
        healStage = healStage,
        sawContent = sawContent,
        taskOffDisplay = taskOffDisplay,
        consecutiveBlack = consecutiveBlack,
        sinceLastHealMs = sinceLastHealMs,
        consecutiveBlank = consecutiveBlank,
        consecutiveBrightBlank = consecutiveBrightBlank,
        darkBlankCanMeanLost = darkBlankCanMeanLost,
        externalOverlayOn = externalOverlayOn,
        focusSuspended = focusSuspended,
    )

    // ---------------------------------------------------------------- 判据

    @Test
    fun `没达判据就不动作`() {
        // 黑帧不够多、task 也在我们的 display 上
        assertEquals(
            PipBlackHeal.Action.NONE,
            decide(consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT - 1).action,
        )
    }

    @Test
    fun `见过画面之后连续全黑就重发启动`() {
        val d = decide(sawContent = true, consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT)
        assertEquals(PipBlackHeal.Action.RELAUNCH, d.action)
    }

    /**
     * **第130轮实测踩过的坑**：像素判黑在没有「见过应用画面」时**不能**成立。
     *
     * `ActivityView` 的画面在独立图层上，`PixelCopy` 拷窗口拷不到它 ——
     * 于是「应用画面是黑的」和「我们看不见应用画面」数据上完全一样。
     * 当成判据 = 把正常的高德判成黑屏（实测确实误判并重启了高德）。
     */
    @Test
    fun `没见过应用画面时像素判黑不成立_防误判闸`() {
        val d = decide(
            sawContent = false,
            taskOffDisplay = false,
            consecutiveBlack = 99,
        )
        assertEquals(PipBlackHeal.Action.NONE, d.action)
    }

    /**
     * 权威判据：承载应用的 Activity **不在我们的 VirtualDisplay 上** → 黑屏。
     *
     * 这条**不需要**任何像素证据 —— 它就是黑屏的成因本身。
     */
    @Test
    fun `任务不在我们的display上就判黑_权威判据`() {
        val d = decide(
            sawContent = false,
            taskOffDisplay = true,
            consecutiveBlack = 0,
        )
        assertEquals(PipBlackHeal.Action.RELAUNCH, d.action)
        assertTrue(d.reason.contains("VirtualDisplay"))
    }

    // ---------------------------------------------------------------- 分级

    @Test
    fun `已经重发过一次还黑就升级成重建承载面`() {
        val d = decide(
            healStage = PipBlackHeal.STAGE_RELAUNCH,
            sawContent = true,
            consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT,
        )
        assertEquals(PipBlackHeal.Action.REBUILD, d.action)
    }

    @Test
    fun `已经重建过还黑就放弃_绝不无限重启`() {
        val d = decide(
            healStage = PipBlackHeal.STAGE_REBUILD,
            sawContent = true,
            taskOffDisplay = true,
            consecutiveBlack = 99,
        )
        assertEquals(PipBlackHeal.Action.NONE, d.action)
        assertTrue("放弃的理由要能落进日志", d.reason.contains("放弃"))
    }

    @Test
    fun `冷却期内不动手`() {
        // 第一次自愈后 8 秒内不再动（黑屏是用户可见故障，第一次要快）
        val d = decide(sinceLastHealMs = PipBlackHeal.COOLDOWN_FIRST_MS - 1)
        assertEquals(PipBlackHeal.Action.NONE, d.action)
        assertTrue(d.reason.contains("冷却"))
    }

    @Test
    fun `冷却逐级递增`() {
        assertEquals(
            PipBlackHeal.COOLDOWN_FIRST_MS,
            PipBlackHeal.cooldownFor(PipBlackHeal.STAGE_NONE),
        )
        assertEquals(
            PipBlackHeal.COOLDOWN_SECOND_MS,
            PipBlackHeal.cooldownFor(PipBlackHeal.STAGE_RELAUNCH),
        )
        // 重建过之后不再自愈 → 冷却等于「永远等不到」
        assertEquals(
            Long.MAX_VALUE,
            PipBlackHeal.cooldownFor(PipBlackHeal.STAGE_REBUILD),
        )
        assertTrue(PipBlackHeal.COOLDOWN_SECOND_MS > PipBlackHeal.COOLDOWN_FIRST_MS)
    }

    @Test
    fun `自愈动作会逐级升级而不是一直停在重发启动`() {
        // 完整走一遍：重发启动 → 重建承载面 → 放弃
        var stage = PipBlackHeal.STAGE_NONE
        val actions = mutableListOf<PipBlackHeal.Action>()
        repeat(4) {
            val d = decide(
                healStage = stage,
                sawContent = true,
                taskOffDisplay = true,
                consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT,
                sinceLastHealMs = Long.MAX_VALUE,
            )
            actions.add(d.action)
            stage = when (d.action) {
                PipBlackHeal.Action.RELAUNCH -> PipBlackHeal.STAGE_RELAUNCH
                PipBlackHeal.Action.REBUILD -> PipBlackHeal.STAGE_REBUILD
                PipBlackHeal.Action.NONE -> stage
            }
        }
        assertEquals(
            listOf(
                PipBlackHeal.Action.RELAUNCH,
                PipBlackHeal.Action.REBUILD,
                PipBlackHeal.Action.NONE,
                PipBlackHeal.Action.NONE,
            ),
            actions,
        )
    }

    @Test
    fun `常量符合预期`() {
        assertEquals(0, PipBlackHeal.STAGE_NONE)
        assertEquals(1, PipBlackHeal.STAGE_RELAUNCH)
        assertEquals(2, PipBlackHeal.STAGE_REBUILD)
        assertEquals(3, PipBlackHeal.BLACK_STREAK_LIMIT)
    }

    // ---------------------------------------------------------------- display 判据

    /**
     * 第130轮：黑屏的**权威判据** —— 承载应用的 Activity 还在不在我们的
     * VirtualDisplay 上。
     */
    @Test
    fun `任务不在我们的display上就是黑屏`() {
        assertTrue(PipBlackHeal.isTaskOffDisplay(ourDisplayId = 24, taskDisplayIds = listOf(0)))
        assertTrue(PipBlackHeal.isTaskOffDisplay(ourDisplayId = 24, taskDisplayIds = listOf(25, 0)))
    }

    @Test
    fun `任务在我们的display上就不是黑屏`() {
        assertFalse(PipBlackHeal.isTaskOffDisplay(ourDisplayId = 24, taskDisplayIds = listOf(24)))
        assertFalse(PipBlackHeal.isTaskOffDisplay(ourDisplayId = 24, taskDisplayIds = listOf(0, 24)))
    }

    @Test
    fun `判不准的时候宁可漏判不能误判`() {
        // 拿不到我们的 displayId → 不知道 → 不判黑
        assertFalse(PipBlackHeal.isTaskOffDisplay(ourDisplayId = null, taskDisplayIds = listOf(0)))
        // 一个 task 都没找到 → 不知道 → 不判黑
        assertFalse(PipBlackHeal.isTaskOffDisplay(ourDisplayId = 24, taskDisplayIds = emptyList()))
    }

    // ---------------------------------------------------------------- 空帧（BUG-20261202-02）
    //
    // 用户报：倒车 360 退出 / 偏航重算之后导航画中画**日间白屏、夜间黑屏**，
    // 点全屏再返回才恢复。白屏时窗口缓冲里是不透明的卡面底色 ——
    // 不黑也不透明，老判据全都够不着 ⇒ 自愈永不触发。

    @Test
    fun `连续非黑空帧够了就自愈_无需见过画面`() {
        val d = decide(
            // 关键：白屏现场**一次都没见过应用画面**（承载应用停画之后就是一块底），
            // 黑帧那条判据的防误判闸（sawContent）在这里永远过不了。
            sawContent = false,
            consecutiveBlack = 0,
            consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            // 日间白底那一档才是「免检」的：黑洞不会白得发亮（验收阻断项 2）。
            consecutiveBrightBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
        )
        assertEquals(PipBlackHeal.Action.RELAUNCH, d.action)
        assertTrue("理由要写清「只剩容器底色」，真车日志才看得懂", d.reason.contains("容器底色"))
    }

    @Test
    fun `空帧不够多就不动作`() {
        assertEquals(
            PipBlackHeal.Action.NONE,
            decide(
                sawContent = false,
                consecutiveBlack = 0,
                consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT - 1,
            ).action,
        )
    }

    @Test
    fun `空帧阈值比黑帧宽一档`() {
        assertTrue(
            "空帧是弱证据（应用可能自己画了纯色页），要比黑帧更耐心",
            PipBlackHeal.BLANK_STREAK_LIMIT > PipBlackHeal.BLACK_STREAK_LIMIT,
        )
        assertTrue(
            "但也不能等到用户自己发现（看门狗 3s 一轮 → 4 帧≈12s）",
            PipBlackHeal.BLANK_STREAK_LIMIT <= 6,
        )
    }

    @Test
    fun `空帧自愈同样受冷却与分级约束`() {
        assertEquals(
            "冷却没过就不动手 —— 别把承载应用连着唤醒",
            PipBlackHeal.Action.NONE,
            decide(
                sawContent = false,
                consecutiveBlack = 0,
                consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
                sinceLastHealMs = PipBlackHeal.COOLDOWN_FIRST_MS - 1,
            ).action,
        )
        assertEquals(
            "重发启动没救回来 → 升级成重建承载面（等效用户手动切全屏再返回）",
            PipBlackHeal.Action.REBUILD,
            decide(
                healStage = PipBlackHeal.STAGE_RELAUNCH,
                sawContent = false,
                consecutiveBlack = 0,
                consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            ).action,
        )
        assertEquals(
            "重建过还空 → 放弃，绝不无限重建",
            PipBlackHeal.Action.NONE,
            decide(
                healStage = PipBlackHeal.STAGE_REBUILD,
                sawContent = false,
                consecutiveBlack = 0,
                consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            ).action,
        )
    }

    @Test
    fun `空帧阈值置零时这条判据不生效`() {
        val d = PipBlackHeal.decide(
            healStage = PipBlackHeal.STAGE_NONE,
            sawContent = false,
            taskOffDisplay = false,
            consecutiveBlack = 0,
            sinceLastHealMs = Long.MAX_VALUE,
            consecutiveBlank = 99,
            blankStreakLimit = 0,
        )
        assertEquals("留一个关闸的口子（排障 / 特殊机型）", PipBlackHeal.Action.NONE, d.action)
    }

    // ------------------------------------------------- 验收阻断项 2：黑 != 空 / 路线闸门

    /**
     * 验收阻断项 2 的核心回归：**不透明窗口黑洞**（`0xFF000000`，`sawContent=false`）
     * 在 `LAYER` 路线上不能 12 秒后就把正常应用重启掉 —— 那是第 130 轮踩过的坑。
     */
    @Test
    fun `LAYER路线下 没见过画面的纯黑空帧不误触发`() {
        val d = decide(
            sawContent = false,
            consecutiveBlack = 0,
            consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            consecutiveBrightBlank = 0,
            darkBlankCanMeanLost = false, // LAYER：黑可能是「采不到图层」，不是「没画」
        )
        assertEquals(PipBlackHeal.Action.NONE, d.action)
    }

    /**
     * 同一串黑空帧，在 `MIRROR` 路线下就是**真·夜间黑屏**：
     * `TextureView` 把画面画进我们自己的窗口缓冲，采样看到的黑色就是事实。
     */
    @Test
    fun `MIRROR路线下 没见过画面的夜间黑屏正确触发空帧自愈`() {
        val d = decide(
            sawContent = false,
            consecutiveBlack = 0,
            consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            consecutiveBrightBlank = 0,
            darkBlankCanMeanLost = true,
        )
        assertEquals(PipBlackHeal.Action.RELAUNCH, d.action)
        assertTrue("理由要能看出是「整片没有结构」", d.reason.contains("整片没有结构"))
    }

    /** 日间白底那种**非黑**空帧不可能是采样黑洞 ⇒ 任何路线都免 `sawContent`。 */
    @Test
    fun `LAYER路线下 日间白底空帧不需要见过画面`() {
        val d = decide(
            sawContent = false,
            consecutiveBlack = 0,
            consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            consecutiveBrightBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            darkBlankCanMeanLost = false,
        )
        assertEquals(PipBlackHeal.Action.RELAUNCH, d.action)
    }

    /** `LAYER` 下已经见过画面：黑空帧说明「刚才还能画、现在没画了」⇒ 可以自愈。 */
    @Test
    fun `LAYER路线下 见过画面后的黑空帧可以自愈`() {
        assertEquals(
            PipBlackHeal.Action.RELAUNCH,
            decide(
                sawContent = true,
                consecutiveBlack = 0,
                consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
                consecutiveBrightBlank = 0,
                darkBlankCanMeanLost = false,
            ).action,
        )
    }

    /** `LAYER` 下已经重发过一次启动（stage=RELAUNCH）：不再等画面证据，直接升级重建。 */
    @Test
    fun `LAYER路线下 已重发过启动的黑空帧升级重建`() {
        assertEquals(
            PipBlackHeal.Action.REBUILD,
            decide(
                healStage = PipBlackHeal.STAGE_RELAUNCH,
                sawContent = false,
                consecutiveBlack = 0,
                consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
                consecutiveBrightBlank = 0,
                darkBlankCanMeanLost = false,
            ).action,
        )
    }

    @Test
    fun `暗色有结构的帧不会把空帧计数顶上去`() {
        // 采样侧保证 consecutiveBlank 只由 featureless 帧累加（PipSampleGate.nextBlankStreak），
        // 所以「有结构的暗帧」根本不会让 decide 看到 blank 计数 —— 这里钉住判定侧不叠加：
        assertEquals(
            PipBlackHeal.Action.NONE,
            decide(
                sawContent = false,
                consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT, // 黑帧到了，但没见过画面
                consecutiveBlank = 0,
                consecutiveBrightBlank = 0,
            ).action,
        )
    }

    // ------------------------------------------------- 验收阻断项 1：360 覆盖期间停手

    /**
     * 倒车入库看 360 超过 12 秒：覆盖层显示期间**一律不动手**，
     * 否则会抢焦点干扰倒车影像，还把自愈配额提前用光。
     */
    @Test
    fun `外部全屏覆盖层显示期间 看门狗判定与自愈都停手`() {
        // 证据拉满（task 跑了 + 连续黑帧 + 连续空帧）也不许动。
        val d = decide(
            sawContent = true,
            taskOffDisplay = true,
            consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT,
            consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            consecutiveBrightBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            darkBlankCanMeanLost = true,
            externalOverlayOn = true,
        )
        assertEquals(PipBlackHeal.Action.NONE, d.action)
        assertTrue("理由要能看出是 360 覆盖层挡的", d.reason.contains("360"))
        assertTrue(PipBlackHeal.suspendedByOverlay(true))
        assertTrue("覆盖层没开时不能误挡", !PipBlackHeal.suspendedByOverlay(false))
    }

    // ------------------------------------------------- 双画焦点闸：预期停画不自愈

    /**
     * 双画下副画被暂停是**布局的常态**（Android 9 只有一个 resumed 槽）。
     *
     * 这时候它的黑帧 / 盲帧 / 空帧全都不能当故障证据 —— 一旦自愈，
     * 动作本身就是 `startActivity` 抢焦点，会把主画正在导航的地图按下去，
     * 制造出真正的事故（用户报的就是「双画一开地图就黑」）。
     *
     * 所以证据拉满也不许动 —— 包括最权威的「task 跑出我们的虚拟屏」：
     * 那条判据只说明画不在我们屏上，不说明该在**副画**上把它抢回来。
     */
    @Test
    fun `副画焦点被另一块拿着时 看门狗与自愈都停手`() {
        val d = decide(
            sawContent = true,
            taskOffDisplay = true,
            consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT,
            consecutiveBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            consecutiveBrightBlank = PipBlackHeal.BLANK_STREAK_LIMIT,
            darkBlankCanMeanLost = true,
            focusSuspended = true,
        )
        assertEquals(PipBlackHeal.Action.NONE, d.action)
        assertTrue("理由要能看出是焦点被另一块画中画拿着", d.reason.contains("焦点"))
    }

    @Test
    fun `焦点闸不吞掉真故障 主画该自愈还是要自愈`() {
        // 同样的证据、去掉焦点闸 → 必须照常升级到「重发启动」。
        val d = decide(
            sawContent = true,
            taskOffDisplay = true,
            consecutiveBlack = PipBlackHeal.BLACK_STREAK_LIMIT,
            focusSuspended = false,
        )
        assertEquals(PipBlackHeal.Action.RELAUNCH, d.action)
    }

    @Test
    fun `焦点闸比自愈分级更优先 重建过也返回同一个理由`() {
        // 暂停态下无论到哪一级都不动作；理由仍应指向焦点（而不是「已重建过」）。
        val d = decide(
            healStage = PipBlackHeal.STAGE_REBUILD,
            taskOffDisplay = true,
            focusSuspended = true,
        )
        assertEquals(PipBlackHeal.Action.NONE, d.action)
        assertTrue(d.reason.contains("焦点"))
    }

    @Test
    fun `发黑的空帧能不能当证据 由渲染路线决定`() {
        assertTrue(
            "MIRROR：画面画进我们自己的窗口缓冲，黑就是真的黑",
            PipBlackHeal.darkBlankCanMeanLost(com.cardesk.launcher.core.PipRenderPlan.Mode.MIRROR),
        )
        assertFalse(
            "LAYER：独立图层 + 不透明窗口可能采到黑洞，不能认",
            PipBlackHeal.darkBlankCanMeanLost(com.cardesk.launcher.core.PipRenderPlan.Mode.LAYER),
        )
        assertFalse(
            "没有承载面（降级卡片）⇒ 判不准",
            PipBlackHeal.darkBlankCanMeanLost(null),
        )
    }
}
