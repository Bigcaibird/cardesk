package com.cardesk.launcher.core.media

import com.cardesk.launcher.core.media.MediaKeyRoute.Decision
import com.cardesk.launcher.core.media.MediaKeyRoute.Input
import com.cardesk.launcher.core.media.MediaKeyRoute.KeyAction
import com.cardesk.launcher.core.media.MediaKeyRoute.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 媒体键接管决策单测（[MediaKeyRoute]）。
 *
 * 这一轮修的两个真车 bug 都落在「接住还是放行」这一层，所以必须把边界钉死：
 *
 * 1. **没有会话 ⇒ 吞掉**（CONSUME）——放行就是系统回退给音乐 App 拉起播放器
 *    （BUG-20261203-02：旋钮第一下就把音乐拉起来）；
 * 2. **有会话 ⇒ 交给它**（HANDLE）——不能吞掉不做事，否则旋钮不能暂停
 *    （BUG-20261203-03）；
 * 3. **后台 ⇒ 一律放行**——用户在导航/音乐里按键，桌面绝不能抢；
 * 4. 同一次按键从 Activity / MediaSession / 广播几条路到达时只处理一次，
 *    配对的抬起要吞掉，否则系统会把半对键再解释一遍。
 */
class MediaKeyRouteTest {

    private fun input(
        keyCode: Int = 85,
        action: KeyAction = KeyAction.DOWN,
        repeatCount: Int = 0,
        path: Path = Path.SESSION,
        foreground: Boolean = true,
        canDispatch: Boolean = true,
        lastHandledKeyCode: Int = 0,
        lastHandledAtMs: Long = 0L,
        nowMs: Long = 10_000L,
    ) = Input(
        keyCode = keyCode,
        action = action,
        repeatCount = repeatCount,
        path = path,
        foreground = foreground,
        canDispatch = canDispatch,
        lastHandledKeyCode = lastHandledKeyCode,
        lastHandledAtMs = lastHandledAtMs,
        nowMs = nowMs,
    )

    // ------------------------------------------------------------ 键码边界

    @Test
    fun decide_nonMediaKey_passes() {
        // 上一曲/下一曲有自己的定向转发通道，不归这个决策管；更不能误吞返回键/音量键。
        for (key in intArrayOf(87, 88, 86, 4, 24, 25, -1)) {
            val v = MediaKeyRoute.decide(input(keyCode = key))
            assertEquals("key=$key", Decision.PASS, v.decision)
        }
    }

    @Test
    fun decide_allThreeMediaKeysAreOurs() {
        for (key in intArrayOf(85, 126, 127)) {
            assertEquals("key=$key", Decision.HANDLE, MediaKeyRoute.decide(input(keyCode = key)).decision)
        }
    }

    // ------------------------------------------------------------ 前台 / 后台

    @Test
    fun decide_background_alwaysPasses() {
        // 红线：即使用户在别的 App 里听歌、我们也有会话，后台也不能接键。
        for (path in Path.values()) {
            for (key in intArrayOf(85, 126, 127)) {
                val v = MediaKeyRoute.decide(
                    input(keyCode = key, path = path, foreground = false, canDispatch = true),
                )
                assertEquals("path=$path key=$key", Decision.PASS, v.decision)
            }
        }
    }

    @Test
    fun decide_backgroundPassesEvenWithoutSession() {
        val v = MediaKeyRoute.decide(input(foreground = false, canDispatch = false))
        assertEquals(Decision.PASS, v.decision)
    }

    // ------------------------------------------------------------ 无会话：吞掉，不拉起

    @Test
    fun decide_noSession_down_consumes() {
        for (path in Path.values()) {
            val v = MediaKeyRoute.decide(input(path = path, canDispatch = false))
            assertEquals("path=$path", Decision.CONSUME, v.decision)
            assertTrue("理由要能看出「不拉起播放器」: ${v.reason}", v.reason.contains("不拉起播放器"))
        }
    }

    @Test
    fun decide_noSession_upOnBroadcast_consumesLikeClick() {
        // 部分车机只发 UP：没有配对的按下时，抬起就是一次完整点击。
        val v = MediaKeyRoute.decide(
            input(action = KeyAction.UP, path = Path.BROADCAST, canDispatch = false),
        )
        assertEquals(Decision.CONSUME, v.decision)
    }

    @Test
    fun decide_noSession_upOnActivity_passes() {
        // 窗口路径只收到半个 UP（比如 Activity 重建）：没有按下就不该吞。
        val v = MediaKeyRoute.decide(
            input(action = KeyAction.UP, path = Path.ACTIVITY, canDispatch = false),
        )
        assertEquals(Decision.PASS, v.decision)
    }

    @Test
    fun decide_broadcastUpWithSession_handles() {
        val v = MediaKeyRoute.decide(
            input(action = KeyAction.UP, path = Path.BROADCAST, canDispatch = true),
        )
        assertEquals(Decision.HANDLE, v.decision)
    }

    // ------------------------------------------------------------ 有会话：交给它

    @Test
    fun decide_sessionDown_handles() {
        for (path in Path.values()) {
            val v = MediaKeyRoute.decide(input(path = path, canDispatch = true))
            assertEquals("path=$path", Decision.HANDLE, v.decision)
        }
    }

    // ------------------------------------------------------------ 去重

    @Test
    fun decide_sameKeyWithinDedupWindow_consumes() {
        val v = MediaKeyRoute.decide(
            input(
                lastHandledKeyCode = 85,
                lastHandledAtMs = 10_000L - MediaKeyRoute.DEDUP_WINDOW_MS + 1,
                nowMs = 10_000L,
            ),
        )
        assertEquals(Decision.CONSUME, v.decision)
    }

    @Test
    fun decide_sameKeyAfterDedupWindow_handlesAgain() {
        val v = MediaKeyRoute.decide(
            input(
                lastHandledKeyCode = 85,
                lastHandledAtMs = 10_000L - MediaKeyRoute.DEDUP_WINDOW_MS - 1,
                nowMs = 10_000L,
            ),
        )
        assertEquals(Decision.HANDLE, v.decision)
    }

    @Test
    fun decide_differentKeyWithinWindow_handles() {
        // 快速按「播放」再按「暂停」是两次不同意图，不能去重掉。
        val v = MediaKeyRoute.decide(
            input(
                keyCode = 127,
                lastHandledKeyCode = 126,
                lastHandledAtMs = 9_900L,
                nowMs = 10_000L,
            ),
        )
        assertEquals(Decision.HANDLE, v.decision)
    }

    @Test
    fun decide_clockWentBackwards_doesNotDedup() {
        // 时钟回拨（delta < 0）：宁可多接一次，也不吞掉用户的按键。
        val v = MediaKeyRoute.decide(
            input(lastHandledKeyCode = 85, lastHandledAtMs = 10_500L, nowMs = 10_000L),
        )
        assertEquals(Decision.HANDLE, v.decision)
    }

    // ------------------------------------------------------------ 抬起 / 长按

    @Test
    fun decide_pairedUp_consumes() {
        val v = MediaKeyRoute.decide(
            input(
                action = KeyAction.UP,
                lastHandledKeyCode = 85,
                lastHandledAtMs = 10_000L - MediaKeyRoute.CONSUME_WINDOW_MS,
                nowMs = 10_000L,
            ),
        )
        assertEquals(Decision.CONSUME, v.decision)
    }

    @Test
    fun decide_upAfterConsumeWindow_passes() {
        val v = MediaKeyRoute.decide(
            input(
                action = KeyAction.UP,
                path = Path.SESSION,
                lastHandledKeyCode = 85,
                lastHandledAtMs = 10_000L - MediaKeyRoute.CONSUME_WINDOW_MS - 1,
                nowMs = 10_000L,
            ),
        )
        assertEquals(Decision.PASS, v.decision)
    }

    @Test
    fun decide_pairedUpOnOtherKey_passes() {
        val v = MediaKeyRoute.decide(
            input(action = KeyAction.UP, lastHandledKeyCode = 126, lastHandledAtMs = 9_900L),
        )
        assertEquals(Decision.PASS, v.decision)
    }

    @Test
    fun decide_repeatDown_consumes() {
        val v = MediaKeyRoute.decide(input(repeatCount = 1, canDispatch = true))
        assertEquals(Decision.CONSUME, v.decision)
    }

    @Test
    fun decide_repeatDownNoSession_consumes() {
        val v = MediaKeyRoute.decide(input(repeatCount = 2, canDispatch = false))
        assertEquals(Decision.CONSUME, v.decision)
    }
}
