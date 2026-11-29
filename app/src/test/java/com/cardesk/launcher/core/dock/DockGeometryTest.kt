package com.cardesk.launcher.core.dock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全局 Dock 窗口几何的「正常态」判据（第三百二十五轮）。
 *
 * ## 为什么要有这组用例
 *
 * 实车反馈「dock 栏异常」：从沉浸型音乐 App（网易云）按 Home 回桌面后，
 * 全局 Dock 窗口停在**收起态 24px 窄条**上，底部 88px 露出原车
 * `CarNavigationBar`。诊断包 `dumpsys window` 实测：
 *
 * ```
 * Window #2 CarDesk 全局 Dock: mFrame=[0,1056][1920,1080]   ← 24px，本应 112px
 * Window #3 CarNavigationBar:  mFrame=[0,968][1920,1080]
 * ```
 *
 * 根因是旧逻辑用 `collapsed` 这个布尔判断「要不要还原几何」，而它会被隐藏路径
 * 提前清掉。现在改成**直接比几何**，这组用例把两种态的数字钉死。
 */
class DockGeometryTest {

    /** 1920×1080 车机（本项目唯一验证环境）。 */
    private val w = 1920
    private val h = 1080

    @Test
    fun `1920 屏正常态几何`() {
        // 条高 112、顶边 968、铺满屏宽 —— 与 dumpsys 里 RRO 预留带严丝合缝
        assertEquals(112, DockGeometry.barHeightPx(w))
        assertEquals(968, DockGeometry.fullTopY(w, h))
        assertTrue(DockGeometry.isFullGeometry(w, 112, 0, 968, w, h))
    }

    @Test
    fun `收起态 24px 窄条不算正常态`() {
        // 诊断包里那一帧的真实 frame：高 24、y=1056
        assertEquals(1056, DockGeometry.collapsedTopY(h))
        assertEquals(24, DockGeometry.COLLAPSED_STRIP_PX)
        assertFalse(DockGeometry.isFullGeometry(w, 24, 0, 1056, w, h))
    }

    @Test
    fun `高度还原了但位置还停在收起态也不算正常态`() {
        // 只改了 lp.height、忘改 lp.y：仍然会露缝
        assertFalse(DockGeometry.isFullGeometry(w, 112, 0, 1056, w, h))
        // 反过来，位置对、高度停在窄条
        assertFalse(DockGeometry.isFullGeometry(w, 24, 0, 968, w, h))
    }

    @Test
    fun `宽度或 x 漂移都不算正常态`() {
        assertFalse(DockGeometry.isFullGeometry(w - 1, 112, 0, 968, w, h))
        assertFalse(DockGeometry.isFullGeometry(w, 112, 1, 968, w, h))
    }

    @Test
    fun `按屏宽等比换算`() {
        // 1280 宽：round(1280 * 112 / 1920) = round(74.67) = 75
        assertEquals(75, DockGeometry.barHeightPx(1280))
        assertEquals(645, DockGeometry.fullTopY(1280, 720))
        assertTrue(DockGeometry.isFullGeometry(1280, 75, 0, 645, 1280, 720))
        assertFalse(DockGeometry.isFullGeometry(1280, 112, 0, 645, 1280, 720))
        assertEquals(696, DockGeometry.collapsedTopY(720))
    }
}
