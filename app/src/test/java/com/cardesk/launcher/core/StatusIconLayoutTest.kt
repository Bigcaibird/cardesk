package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态栏连接图标**绘制几何**单测（Phase 1，纯逻辑，不依赖 android.graphics）。
 *
 * 覆盖规格里三件容易画崩的事：
 *
 * 1. WiFi 弧段数（0..4 格，读不到不画弧）；
 * 2. 热点角标文案（0 台 / 读不到都不画，>99 截成 `99+`）；
 * 3. 角标与弧段都**不越出 26×26 图标格**，因此不会压到相邻图标（间距 [StatusIconLayout.ICON_GAP]）。
 */
class StatusIconLayoutTest {

    // ------------------------------------------------------------------ 尺寸常量

    @Test
    fun `间距口径保持 30 与 19`() {
        // 第三百三十七轮：图标 25 → 30、间距 16 → 19（用户要求放大右侧图标）。
        assertEquals(30f, StatusIconLayout.ICON, 0f)
        assertEquals(26f, StatusIconLayout.ICON_BASE, 0f)
        assertEquals(19f, StatusIconLayout.ICON_GAP, 0f)
    }

    @Test
    fun `角标字号落在规格要求的 13 到 14px`() {
        // 第三百三十七轮：图标放大后角标同步放大（10.1px → 13.3px）。
        val onScreen = StatusIconLayout.BADGE_TEXT_SIZE * StatusIconLayout.ICON / StatusIconLayout.ICON_BASE
        assertTrue("实际字号 $onScreen 应 ≥ 13", onScreen >= 13f)
        assertTrue("实际字号 $onScreen 应 ≤ 14", onScreen <= 14f)
    }

    // ------------------------------------------------------------------ WiFi 弧段

    @Test
    fun `WiFi 弧段数 读不到不画弧`() {
        assertEquals(0, StatusIconLayout.wifiArcCount(SystemStatusPolicy.LEVEL_UNKNOWN))
        assertEquals(0, StatusIconLayout.wifiArcCount(-7))
    }

    @Test
    fun `WiFi 弧段数 零格只有圆点`() {
        assertEquals(0, StatusIconLayout.wifiArcCount(0))
    }

    @Test
    fun `WiFi 弧段数 一到四格原样`() {
        for (i in 1..4) {
            assertEquals(i, StatusIconLayout.wifiArcCount(i))
        }
    }

    @Test
    fun `WiFi 弧段数 超过四格截到四`() {
        assertEquals(4, StatusIconLayout.wifiArcCount(5))
        assertEquals(4, StatusIconLayout.wifiArcCount(99))
    }

    /**
     * 四段弧的最外圈（半径 14.1，圆心 13,21）在 225°..315° 区间内
     * 不会越出 26×26 图标格。半径口径与 `ShellStatusBar.drawWifi` 一致。
     *
     * 注意弧只覆盖**上半圆**，所以最低点是两个端点（y≈11.0），不是 `cy + r`。
     */
    @Test
    fun `WiFi 四段弧不越出图标格`() {
        val cx = 13f
        val cy = 21f
        val maxR = 4.8f + (StatusIconLayout.WIFI_ARC_MAX - 1) * 3.1f
        for (deg in floatArrayOf(225f, 315f)) {
            val rad = Math.toRadians(deg.toDouble())
            val x = cx + maxR * kotlin.math.cos(rad).toFloat()
            val y = cy + maxR * kotlin.math.sin(rad).toFloat()
            assertTrue("端点 x=$x 越界", x >= 0f && x <= StatusIconLayout.ICON_BASE)
            assertTrue("端点 y=$y 越界", y >= 0f && y <= StatusIconLayout.ICON_BASE)
        }
        // 弧顶（270°）。
        assertTrue("顶部越界", cy - maxR >= 0f)
    }

    // ------------------------------------------------------------------ 角标文案

    @Test
    fun `热点角标 读不到或零台不画`() {
        assertNull(StatusIconLayout.hotspotBadgeText(SystemStatusPolicy.CLIENT_UNKNOWN))
        assertNull(StatusIconLayout.hotspotBadgeText(-5))
        assertNull(StatusIconLayout.hotspotBadgeText(0))
    }

    @Test
    fun `热点角标 一到九十九显示原数`() {
        assertEquals("1", StatusIconLayout.hotspotBadgeText(1))
        assertEquals("9", StatusIconLayout.hotspotBadgeText(9))
        assertEquals("42", StatusIconLayout.hotspotBadgeText(42))
        assertEquals("99", StatusIconLayout.hotspotBadgeText(99))
    }

    @Test
    fun `热点角标 超过九十九截成 99+`() {
        assertEquals("99+", StatusIconLayout.hotspotBadgeText(100))
        assertEquals("99+", StatusIconLayout.hotspotBadgeText(1000))
    }

    // ------------------------------------------------------------------ 角标外框

    @Test
    fun `角标右对齐到图标右边缘`() {
        val box = StatusIconLayout.hotspotBadgeBox(12f)
        assertEquals(26f, box.right, 0f)
        assertEquals(14f, box.left, 0f)
        assertEquals(12f, box.width, 0f)
        assertEquals(StatusIconLayout.BADGE_BOTTOM, box.bottom, 0f)
        assertEquals(StatusIconLayout.BADGE_BOTTOM, box.height, 0f)
    }

    @Test
    fun `角标宽度为负时按零处理 仍贴右边缘`() {
        val box = StatusIconLayout.hotspotBadgeBox(-3f)
        assertEquals(26f, box.left, 0f)
        assertEquals(0f, box.width, 0f)
    }

    @Test
    fun `角标不越出图标格 因此不压相邻图标`() {
        // `99+` 在 10.5px 字号下量出来约 17–19px；这里取更宽的 24px 也仍在格内。
        for (w in floatArrayOf(0f, 12f, 19f, 24f, 26f, 100f)) {
            val box = StatusIconLayout.hotspotBadgeBox(w)
            assertTrue("left=${box.left} 越界", box.left >= 0f)
            assertEquals(26f, box.right, 0f)
            assertTrue("宽度 ${box.width} 超过一格", box.width <= StatusIconLayout.ICON_BASE)
        }
    }

    @Test
    fun `角标下沿在热点机身上沿之上 不压图标本体`() {
        assertTrue(StatusIconLayout.BADGE_BOTTOM < 11.4f)
    }
}
