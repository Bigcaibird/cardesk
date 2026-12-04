package com.cardesk.launcher.core.media

import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * [OfficialMediaBridge] 方控回调链路（`clientValue` → `dispatch` → `commands.send`）的集成测试。
 *
 * 覆盖 BUG-20261204-01：`dispatch()` 首次算目标时带 `lastBridgeableSource` 兜底，
 * 但 `main.post` 里的二次校验漏了同一个兜底 —— 样本与 `controlTarget` 都为空、
 * 只有「最后见过的可桥接来源」有值时，回调计数会涨、命令却被静默丢掉。
 *
 * 测试只从 `clientValue()` 这个原车真正会调的回调入口进入，不直接调 `dispatch()`，
 * 保证「回调入口 → 目标解析 → 二次校验 → 下发」整条链路都被覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfficialMediaBridgeDispatchTest {

    /** 模拟原车 `IMusicClient` 的方控回调方法（只需要方法名，参数/返回值都不参与）。 */
    private interface FakeClient {
        fun onNext()
        fun onPrevious()
        fun onPlay()
    }

    private class RecordingCommands : OfficialMediaBridge.Commands {
        val sent = mutableListOf<String>()

        override fun send(
            action: String,
            source: String,
            origin: MediaKeyPolicy.Origin,
            sourceAlive: Boolean,
        ): Boolean {
            sent += "$action|$source|${origin.name}|$sourceAlive"
            return true
        }
    }

    private val commands = RecordingCommands()
    private var changedCount = 0

    @Before
    fun setUp() {
        resetBridge()
        OfficialMediaBridge.clearBroadcast()
    }

    @After
    fun tearDown() {
        resetBridge()
        OfficialMediaBridge.clearBroadcast()
    }

    // ------------------------------------------------------------------ 用例

    /**
     * P0 回归：样本为空、`controlTarget` 为空、只有 `lastBridgeableSource` 有值。
     *
     * 修复前：`callbackCount` 涨到 1，但 `commands.send` 一次都没调（二次校验重算成 ""）。
     * 修复后：按 luna 下发，且 `alive=false`（当前没有活着的样本）。
     */
    @Test
    fun `empty sample falls back to last bridgeable source and sends command`() {
        seedLastBridgeableOnly(LUNA)
        startBridge()

        assertEquals(0, snapshotInt("callbackCount"))
        assertEquals(true, clientCallback("onNext"))

        idleMain()

        assertEquals(1, snapshotInt("callbackCount"))
        assertEquals(listOf("next|$LUNA|MEDIA_KEY|false"), commands.sent)
        assertEquals(1, changedCount)
        assertEquals("next", OfficialMediaBridge.snapshot()["lastCallback"])
    }

    /** `onPrevious` 走同一条兜底链路（避免只修了 next）。 */
    @Test
    fun `previous also uses the last bridgeable fallback`() {
        seedLastBridgeableOnly(LUNA)
        startBridge()

        assertEquals(true, clientCallback("onPrevious"))

        idleMain()

        assertEquals(1, snapshotInt("callbackCount"))
        assertEquals(listOf("previous|$LUNA|MEDIA_KEY|false"), commands.sent)
    }

    /**
     * 二次校验仍然要能拦住「dispatch 之后目标被改掉」的旧回调 —— 修复不是把校验删掉。
     */
    @Test
    fun `target change between dispatch and post still drops the command`() {
        seedLastBridgeableOnly(LUNA)
        startBridge()

        assertEquals(true, clientCallback("onNext"))
        // dispatch 已经算完 source，但 main.post 还没跑：此时兜底目标被用户改掉。
        setField("controlTarget", QQ)

        idleMain()

        // 回调本身已经计数（这是真实到达的回调），但命令不能发给旧目标。
        assertEquals(1, snapshotInt("callbackCount"))
        assertTrue(commands.sent.isEmpty())
        assertEquals(0, changedCount)
    }

    /** 目标完全不可桥接时，回调在第一次校验就被挡掉：不计数、不下发。 */
    @Test
    fun `unbridgeable target is rejected before counting`() {
        setField("controlTarget", "com.ecarx.multimedia")
        startBridge()

        assertFalse(clientCallback("onNext") as Boolean)

        idleMain()

        assertEquals(0, snapshotInt("callbackCount"))
        assertTrue(commands.sent.isEmpty())
    }

    /** 有样本时以样本来源为准（样本优先于兜底目标），`alive=true`。 */
    @Test
    fun `sample source wins over control target`() {
        OfficialMediaBridge.updateBroadcast(NETEASE, "t", "a", "", 0L, 0L, false)
        setField("controlTarget", QQ)
        startBridge()

        assertEquals(true, clientCallback("onNext"))

        idleMain()

        assertEquals(listOf("next|$NETEASE|MEDIA_KEY|true"), commands.sent)
    }

    // ------------------------------------------------------------------ 工具

    private fun resetBridge() {
        setField("running", false)
        setField("commands", null)
        setField("changed", null)
        setField("nativeSourcePlaying", false)
        setField("callbackCount", 0)
        setField("lastCallback", "")
        setField("controlTarget", "")
        setField("lastBridgeableSource", "")
        setField("generation", 0)
        changedCount = 0
        commands.sent.clear()
    }

    private fun startBridge() {
        setField("running", true)
        setField("commands", commands)
        setField("changed", { changedCount++ })
    }

    /**
     * 先让桥「见过」一个可桥接来源（走公开的广播入口），再清掉广播样本。
     * 结果：`sample` 为空、`lastBridgeableSource` 保留 —— 正是 P0 的现场。
     */
    private fun seedLastBridgeableOnly(pkg: String) {
        OfficialMediaBridge.updateBroadcast(pkg, "t", "a", "", 0L, 0L, false)
        OfficialMediaBridge.clearBroadcast()
        assertEquals(pkg, getField<String>("lastBridgeableSource"))
        assertEquals("", OfficialMediaBridge.snapshot()["source"])
    }

    /** 从原车真正会调的回调入口 `clientValue` 进入（不是直接调 dispatch）。 */
    private fun clientCallback(name: String): Any? {
        val method: Method = FakeClient::class.java.getDeclaredMethod(name)
        val clientValue = OfficialMediaBridge::class.java.getDeclaredMethod(
            "clientValue",
            Any::class.java,
            Method::class.java,
            Array<Any?>::class.java,
        ).apply { isAccessible = true }
        return clientValue.invoke(OfficialMediaBridge, Any(), method, null)
    }

    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun snapshotInt(key: String): Int = OfficialMediaBridge.snapshot()[key] as Int

    private fun setField(name: String, value: Any?) {
        val f: Field = OfficialMediaBridge::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(OfficialMediaBridge, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getField(name: String): T {
        val f: Field = OfficialMediaBridge::class.java.getDeclaredField(name)
        f.isAccessible = true
        return f.get(OfficialMediaBridge) as T
    }

    private companion object {
        const val LUNA = "com.luna.music.car"
        const val NETEASE = "com.netease.cloudmusic.iot"
        const val QQ = "com.tencent.qqmusiccar"
    }
}
