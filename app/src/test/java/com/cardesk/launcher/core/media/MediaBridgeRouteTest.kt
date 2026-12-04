package com.cardesk.launcher.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第203轮：无会话切歌的路由 / 去重（[MediaBridgeRoute]）单测。
 *
 * 真车上的会话会随屏幕熄灭、应用退后台而短暂消失；这些分支必须在 JVM 上钉死，
 * 否则「仪表显示着歌、切歌没反应」只能靠真车复现。
 */
class MediaBridgeRouteTest {

    // ---------------------------------------------------------------- 目标

    @Test
    fun target_prefersCurrentSource() {
        assertEquals("com.example.current", MediaBridgeRoute.target("com.example.current", "com.example.last"))
        // 当前来源带空白也不能当成有效目标
        assertEquals("com.example.last", MediaBridgeRoute.target("   ", "com.example.last"))
        assertEquals("com.example.last", MediaBridgeRoute.target(null, "com.example.last"))
        assertEquals("", MediaBridgeRoute.target(null, null))
    }

    // ---------------------------------------------------------------- 通道

    @Test
    fun route_sessionWinsEvenWhenTargetKnown() {
        assertEquals(
            MediaBridgeRoute.Route.SESSION,
            MediaBridgeRoute.route(hasSessionForSource = true, target = "com.example.player", targetInstalled = true),
        )
    }

    @Test
    fun route_targetedWhenPackageInstalled() {
        assertEquals(
            MediaBridgeRoute.Route.TARGETED,
            MediaBridgeRoute.route(hasSessionForSource = false, target = "com.example.player", targetInstalled = true),
        )
    }

    @Test
    fun route_genericWhenNoTarget() {
        assertEquals(
            MediaBridgeRoute.Route.GENERIC,
            MediaBridgeRoute.route(hasSessionForSource = false, target = "", targetInstalled = false),
        )
        assertEquals(
            MediaBridgeRoute.Route.GENERIC,
            MediaBridgeRoute.route(hasSessionForSource = false, target = null, targetInstalled = true),
        )
    }

    @Test
    fun route_genericWhenTargetHasNoLaunchEntry() {
        // 系统蓝牙音乐没有启动入口 —— 定向广播到不了它，只能走通用媒体键（AVRCP）。
        assertEquals(
            MediaBridgeRoute.Route.GENERIC,
            MediaBridgeRoute.route(hasSessionForSource = false, target = "com.android.bluetooth", targetInstalled = false),
        )
    }

    // ---------------------------------------------------------------- 去重

    @Test
    fun shouldAccept_firstCommandAndChangedCommand() {
        assertTrue(MediaBridgeRoute.shouldAccept("next", "com.a", 1_000L, null, null, 0L))
        assertTrue(MediaBridgeRoute.shouldAccept("next", "com.a", 1_000L, "previous", "com.a", 900L))
        assertTrue(MediaBridgeRoute.shouldAccept("next", "com.a", 1_000L, "next", "com.b", 900L))
    }

    @Test
    fun shouldAccept_dropsSameActionAndTargetWithinWindow() {
        assertFalse(MediaBridgeRoute.shouldAccept("next", "com.a", 1_000L, "next", "com.a", 800L))
        // 边界：正好 300ms 放行
        assertTrue(MediaBridgeRoute.shouldAccept("next", "com.a", 1_100L, "next", "com.a", 800L))
        // 窗口可注入，便于测边界
        assertFalse(MediaBridgeRoute.shouldAccept("next", "com.a", 1_000L, "next", "com.a", 900L, windowMs = 150L))
    }

    @Test
    fun shouldAccept_clockBackwardsDoesNotSwallowKey() {
        assertTrue(MediaBridgeRoute.shouldAccept("next", "com.a", 100L, "next", "com.a", 900L))
    }
}
