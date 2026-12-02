package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PipResumeWakeTest {

    @Test
    fun `never picks display 0 or invalid display id`() {
        val stacks = listOf(
            PipResumeWake.StackTarget(
                stackId = 1,
                displayId = 0,
                topPackage = "com.autonavi.amapautp.yh",
                taskIds = listOf(10),
                taskNames = listOf("com.autonavi.amapautp.yh/com.autonavi.amapauto.MainMapActivity"),
            ),
        )
        assertNull(PipResumeWake.pickStackOnDisplay(null, "com.autonavi.amapautp.yh", stacks))
        assertNull(PipResumeWake.pickStackOnDisplay(0, "com.autonavi.amapautp.yh", stacks))
        assertNull(PipResumeWake.pickStackOnDisplay(-1, "com.autonavi.amapautp.yh", stacks))
    }

    @Test
    fun `ignores main display fullscreen amap and only picks stack on our virtual display`() {
        val stacks = listOf(
            PipResumeWake.StackTarget(
                stackId = 0,
                displayId = 0,
                topPackage = "com.ecarx.cardesk",
                taskIds = listOf(142),
                taskNames = listOf("com.ecarx.cardesk/com.cardesk.launcher.MainActivity"),
            ),
            PipResumeWake.StackTarget(
                stackId = 5,
                displayId = 0,
                topPackage = "com.autonavi.amapautp.yh",
                taskIds = listOf(150),
                taskNames = listOf("com.autonavi.amapautp.yh/com.autonavi.amapauto.MainMapActivity"),
            ),
            PipResumeWake.StackTarget(
                stackId = 12,
                displayId = 3,
                topPackage = "com.autonavi.amapautp.yh",
                taskIds = listOf(137),
                taskNames = listOf("com.autonavi.amapautp.yh/com.autonavi.auto.remote.fill.UsbFillActivity"),
            ),
        )
        val picked = PipResumeWake.pickStackOnDisplay(3, "com.autonavi.amapautp.yh", stacks)
        assertEquals(PipResumeWake.PickedStack(stackId = 12, topTaskId = 137), picked)
        assertNull(PipResumeWake.pickStackOnDisplay(4, "com.autonavi.amapautp.yh", stacks))
    }

    @Test
    fun `prefers stack matching package name when multiple stacks exist on virtual display`() {
        val stacks = listOf(
            PipResumeWake.StackTarget(
                stackId = 11,
                displayId = 3,
                topPackage = "com.android.packageinstaller",
                taskIds = listOf(130),
                taskNames = listOf("com.android.packageinstaller/.GrantPermissionsActivity"),
            ),
            PipResumeWake.StackTarget(
                stackId = 12,
                displayId = 3,
                topPackage = "com.autonavi.amapautp.yh",
                taskIds = listOf(136, 137),
                taskNames = listOf("com.autonavi.amapautp.yh/com.autonavi.amapauto.MainMapActivity"),
            ),
        )
        val picked = PipResumeWake.pickStackOnDisplay(3, "com.autonavi.amapautp.yh", stacks)
        assertEquals(PipResumeWake.PickedStack(stackId = 12, topTaskId = 137), picked)
    }

    @Test
    fun `skips empty stacks on our display`() {
        val stacks = listOf(
            PipResumeWake.StackTarget(
                stackId = 12,
                displayId = 3,
                topPackage = null,
                taskIds = emptyList(),
                taskNames = emptyList(),
            ),
        )
        assertNull(PipResumeWake.pickStackOnDisplay(3, "com.autonavi.amapautp.yh", stacks))
    }

    @Test
    fun `shouldWake requires all five guards`() {
        assertTrue(PipResumeWake.shouldWake(true, true, true, true, false))
        assertFalse(PipResumeWake.shouldWake(false, true, true, true, false))
        assertFalse(PipResumeWake.shouldWake(true, false, true, true, false))
        assertFalse(PipResumeWake.shouldWake(true, true, false, true, false))
        assertFalse(PipResumeWake.shouldWake(true, true, true, false, false))
        assertFalse(PipResumeWake.shouldWake(true, true, true, true, true))
    }

    // ---------------------------------------------------------------- 360 退出唤醒（BUG-20261202-02）

    /**
     * 用户报的路径：**360 退出之后画中画白屏**，要点全屏再返回才恢复。
     *
     * 「360 退出」是桌面唯一能免费拿到的时机（厂商窗口不经过我们的生命周期），
     * 这里用它在真退出那一帧补一次唤醒；抖动 / 重复回调必须被吃掉。
     */
    @Test
    fun `360 真退出才补唤醒`() {
        assertTrue(
            "on: true -> false 就是用户说的『360 自动退出』，正是要补唤醒的那一下",
            PipResumeWake.shouldWakeAfterOverlay(wasOn = true, nowOn = false, sinceLastWakeMs = Long.MAX_VALUE),
        )
        assertFalse(
            "一直是 false 的轮询回调不能每次都唤醒（车机通道每轮询都会回调一次）",
            PipResumeWake.shouldWakeAfterOverlay(wasOn = false, nowOn = false, sinceLastWakeMs = Long.MAX_VALUE),
        )
        assertFalse(
            "360 打开的那一下不用唤醒（画面正被厂商窗口盖着，唤了也看不见）",
            PipResumeWake.shouldWakeAfterOverlay(wasOn = false, nowOn = true, sinceLastWakeMs = Long.MAX_VALUE),
        )
        assertFalse(
            "还没收到过 360 状态（冷启动）时不动手",
            PipResumeWake.shouldWakeAfterOverlay(wasOn = null, nowOn = false, sinceLastWakeMs = Long.MAX_VALUE),
        )
    }

    @Test
    fun `360 退出抖动有冷却`() {
        val cooldown = PipResumeWake.OVERLAY_WAKE_COOLDOWN_MS
        assertFalse(
            "真车实测退出瞬间会抖出 true->false->true->false，第二次必须被冷却吃掉",
            PipResumeWake.shouldWakeAfterOverlay(
                wasOn = true,
                nowOn = false,
                sinceLastWakeMs = cooldown - 1,
            ),
        )
        assertTrue(
            "冷却过后再退出（用户又倒了一次车）应该照常补唤醒",
            PipResumeWake.shouldWakeAfterOverlay(
                wasOn = true,
                nowOn = false,
                sinceLastWakeMs = cooldown,
            ),
        )
    }

    // ------------------------------------------------- 验收阻断项 1：360 期间不抢焦点

    /**
     * 倒车影像盖在桌面之上时，桌面收不到 `onStop` ⇒ `hostOnScreen` 仍为 true。
     * 只靠它不够：在 360 画面里 `setFocusedStack` 抢焦点是**行车安全**问题。
     */
    @Test
    fun `360 覆盖层显示期间绝不唤醒`() {
        assertTrue("五道闸全过时应当唤醒", PipResumeWake.shouldWake(true, true, true, true, false))
        assertFalse(
            "补上第六道闸：覆盖层开着就不许抢焦点",
            PipResumeWake.shouldWake(
                needsWake = true,
                contentVisible = true,
                hostOnScreen = true,
                hasContent = true,
                pkgBlank = false,
                externalOverlayOn = true,
            ),
        )
    }
}
