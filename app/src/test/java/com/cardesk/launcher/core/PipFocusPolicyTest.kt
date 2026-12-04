package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双画**焦点仲裁**单测。
 *
 * ## 这条测试守住什么
 *
 * 「双画中画一开，主画的地图就黑掉」的根因不是渲染，是**焦点**：
 * Android 9 全局只有一个 resumed 槽，`startActivity(launchDisplayId)` /
 * `setFocusedStack` 都会把槽抢到自己那块虚拟屏上，另一块立刻 `onPause`；
 * 地图在 `onPause` 里销毁渲染面 ⇒ 只剩窗口底色。
 *
 * 而画中画链路上的两处顺序都是**主画先、副画后**（刷新画中画、360 退出回调），
 * 「补一次唤醒」也是同一个顺序 ⇒ 焦点永远停在副画上，主画永远是被按下去的那块。
 *
 * 所以约定必须钉死：
 * - **单画**：两块都能唤醒（与老版本行为一致，绝不能顺手改动单画）；
 * - **双画**：只有主画能抢焦点，副画只记账；
 * - 副画被暂停时看门狗不许自愈（自愈动作本身就是一次抢焦点）；
 * - 布局落定后主画要回收一次焦点（否则副画启动那次就把主画按死了）。
 */
class PipFocusPolicyTest {

    private val main = PipFocusPolicy.Role.MAIN
    private val secondary = PipFocusPolicy.Role.SECONDARY

    // ------------------------------------------------------------ 唤醒权

    @Test
    fun `单画时两块都能唤醒`() {
        // 单画下副画也是「主画」—— 不设 secondary 角色，所以两块自由。
        assertTrue(PipFocusPolicy.mayWake(main, dual = false))
        assertTrue(PipFocusPolicy.mayWake(secondary, dual = false))
    }

    @Test
    fun `双画时只有主画能唤醒`() {
        assertTrue(PipFocusPolicy.mayWake(main, dual = true))
        assertFalse(
            "副画唤醒 = 主画地图被 onPause（Android 9 只有一个 resumed 槽）",
            PipFocusPolicy.mayWake(secondary, dual = true),
        )
    }

    // ------------------------------------------------------------ 停画闸

    @Test
    fun `副画在双画里被暂停是预期 不许自愈`() {
        assertTrue(PipFocusPolicy.focusSuspended(secondary, dual = true))
        assertFalse("主画没有豁免权：它停画就是真故障", PipFocusPolicy.focusSuspended(main, dual = true))
    }

    @Test
    fun `单画时没有任何画中画处于预期暂停`() {
        assertFalse(PipFocusPolicy.focusSuspended(main, dual = false))
        assertFalse(PipFocusPolicy.focusSuspended(secondary, dual = false))
    }

    // ------------------------------------------------------------ 焦点回收

    @Test
    fun `双画两块都有内容时布局落定要回收焦点`() {
        assertTrue(PipFocusPolicy.shouldReclaim(dual = true, mainHasContent = true, secondaryHasContent = true))
    }

    @Test
    fun `回收条件缺一不可`() {
        assertFalse("单画没人抢焦点", PipFocusPolicy.shouldReclaim(false, true, true))
        assertFalse("主画没内容 → 没有要救的地图", PipFocusPolicy.shouldReclaim(true, false, true))
        assertFalse(
            "副画只有占位 / 与主画同应用 → 没有独立承载面",
            PipFocusPolicy.shouldReclaim(true, true, false),
        )
    }

    @Test
    fun `回收延迟必须给副画的异步启动留出时间`() {
        // 副画的启动要等 surface / VirtualDisplay 就绪，回调触发是常态 ——
        // 0ms 会抢在副画启动**之前**唤醒主画，等于没回收。
        assertTrue(PipFocusPolicy.DUAL_RECLAIM_DELAY_MS > 0L)
        assertTrue("别拖到用户能察觉", PipFocusPolicy.DUAL_RECLAIM_DELAY_MS <= 1_000L)
    }

    @Test
    fun `角色枚举就两个 顺序固定`() {
        // 主/副顺序被 `refreshPip` 的「主画先、副画后」依赖，改动会静默改变焦点归属。
        assertEquals(listOf(main, secondary), PipFocusPolicy.Role.values().toList())
    }
}
