package com.cardesk.launcher.vehicle

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 领克 09 四门 + 机盖 + 尾门读取。
 *
 * 09 `Bcm.java:79-129`：`BCM_FUNC_DOOR (0x21020100)` 下注册了
 * 主驾(`1`)/副驾(`4`)/左后(`16`)/右后(`64`)/机盖(`268435456`)/尾门(`536870912`)，
 * 而 `BCM_FUNC_DOOR_POS` 在 09 上没有实现。本测试锁住这条 09 专属路径。
 */
class AdaptapiBodyOsn09DoorTest {

    @After
    fun tearDown() {
        AdaptapiConstants.resetForTest()
    }

    private class FakeGateway(
        private val values: Map<Pair<Int, Int>, Int>,
    ) : VehicleGateway {
        override val id: String = "fake-09"
        override val displayName: String = "假 09 通道"
        override var on360State: ((Boolean) -> Unit)? = null
        val rawReads = mutableListOf<Pair<Int, Int>>()

        override fun connect(onResult: (Boolean) -> Unit) = onResult(true)
        override fun disconnect() = Unit
        override fun isConnected(): Boolean = true
        override fun setHvac(func: Int, zone: Int, value: Int): Boolean = false
        override fun setTemp(zone: Int, celsius: Float): Boolean = false
        override fun readAll(): Map<Int, Int> = emptyMap()
        override fun registerListener(listener: (Int, Int, Int) -> Unit) = Unit
        override fun unregisterListener(listener: (Int, Int, Int) -> Unit) = Unit

        override fun readRawFunctionValue(func: Int, zone: Int): Int? {
            rawReads.add(func to zone)
            return values[func to zone]
        }
    }

    @Test
    fun `09 通过 BCM_FUNC_DOOR 读四扇侧门`() {
        val values = mapOf(
            (AdaptapiBody.BCM_DOOR to 1) to 0,   // 主驾：0 = 关
            (AdaptapiBody.BCM_DOOR to 4) to 1,   // 副驾：1 = 开
            (AdaptapiBody.BCM_DOOR to 16) to 0,  // 左后：关
            (AdaptapiBody.BCM_DOOR to 64) to 0,  // 右后：关
        )
        val state = AdaptapiBody.readDoors(FakeGateway(values), osn09 = true)
        assertEquals(listOf(true, false, true, true), state.eachClosed)
        assertEquals("有一扇开着，整体不能算全关", false, state.allClosed)
    }

    @Test
    fun `09 读取的是 BCM_FUNC_DOOR 而不是 DOOR_POS`() {
        val values = mapOf(
            (AdaptapiBody.BCM_DOOR to 1) to 0,
            (AdaptapiBody.BCM_DOOR to 4) to 0,
            (AdaptapiBody.BCM_DOOR to 16) to 0,
            (AdaptapiBody.BCM_DOOR to 64) to 0,
        )
        val gw = FakeGateway(values)
        val state = AdaptapiBody.readDoors(gw, osn09 = true)
        assertEquals(true, state.allClosed)
        assertTrue("09 路径必须读 BCM_FUNC_DOOR", gw.rawReads.any { it.first == AdaptapiBody.BCM_DOOR })
        assertTrue("09 路径不应再读 BCM_DOOR_POS", gw.rawReads.none { it.first == AdaptapiBody.BCM_DOOR_POS })
        assertEquals(listOf(1, 4, 16, 64), gw.rawReads.map { it.second }.take(4))
    }

    @Test
    fun `09 机盖与尾门也走 BCM_FUNC_DOOR 的固定 zone`() {
        AdaptapiConstants.testOverride = mapOf(
            "DOOR_HOOD" to 268435456,
            "DOOR_REAR" to 536870912,
        )
        val values = mapOf(
            (AdaptapiBody.BCM_DOOR to 268435456) to 1, // 机盖开着
            (AdaptapiBody.BCM_DOOR to 536870912) to 0, // 尾门关着
        )
        val state = AdaptapiBody.readDoors(FakeGateway(values), osn09 = true)
        assertEquals(false, state.hood)
        assertEquals(true, state.trunk)
    }

    @Test
    fun `固件反射缺字段时机盖尾门用兜底 zone`() {
        // 不设置 testOverride，模拟特定固件里 DOOR_HOOD / DOOR_REAR 字段缺失：
        // 代码必须用源码级确定值兜底，而不是直接放弃机盖/尾门状态。
        val values = mapOf(
            (AdaptapiBody.BCM_DOOR to AdaptapiBody.HOOD_ZONE_FALLBACK) to 1,
            (AdaptapiBody.BCM_DOOR to AdaptapiBody.TRUNK_ZONE_FALLBACK) to 0,
        )
        val state = AdaptapiBody.readDoors(FakeGateway(values), osn09 = true)
        assertEquals(false, state.hood)
        assertEquals(true, state.trunk)
    }

    @Test
    fun `09 一扇门读不到不影响其余三扇`() {
        val values = mapOf(
            (AdaptapiBody.BCM_DOOR to 1) to 0,
            (AdaptapiBody.BCM_DOOR to 4) to 0,
            // 16 缺失
            (AdaptapiBody.BCM_DOOR to 64) to 0,
        )
        val state = AdaptapiBody.readDoors(FakeGateway(values), osn09 = true)
        assertEquals(listOf(true, true, null, true), state.eachClosed)
    }

    @Test
    fun `09 全部读不到时保持 null 不猜关闭`() {
        val state = AdaptapiBody.readDoors(FakeGateway(emptyMap()), osn09 = true)
        assertNull(state.eachClosed)
        assertNull(state.allClosed)
    }
}
