package com.cardesk.launcher.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 领克 09（OSN09）空调方言单测。
 *
 * 协议事实来自 09 `Hvac.java`：
 * - `HVAC_FUNC_FAN_SPEED` 只注册在 `zone=8`（前排总区）/ `zone=128`（二排），档位 1..9；
 * - `HVAC_FUNC_CIRCULATION` 值域 `(0, CIRCULATION_INNER)`，外循环必须写 `0`；
 * - 温度下限 `15.5℃`；
 * - 副驾（zone=4）座椅通风有完整 PA 实现。
 */
class HvacOsn09ProfileTest {

    private var now = 10_000L
    private val writes = mutableListOf<Triple<Int, Int, Int>>()
    private val tempWrites = mutableListOf<Pair<Int, Float>>()

    private fun logic(
        profile: HvacProfile = HvacProfile.osn09 { 8 },
        writeOk: (Int) -> Boolean = { true },
    ) = HvacLogic(
        clock = { now },
        write = { func, zone, value ->
            writes.add(Triple(func, zone, value))
            writeOk(func)
        },
        writeTempCelsius = { zone, celsius ->
            tempWrites.add(zone to celsius)
            true
        },
        profile = profile,
    )

    // ------------------------------------------------------------ 风量 zone=8 / 1..9

    @Test
    fun `09 风量写入 zone=8 且档位上限 9`() {
        val h = logic()
        h.stepFan(1) // 0 → 1
        h.stepFan(1)
        h.stepFan(1)
        val fan = writes.filter { it.first == HvacIds.FAN_SPEED }.last()
        assertEquals("09 前排风量必须写 zone=8", 8, fan.second)
        assertEquals(HvacIds.FAN_SPEED + 3, fan.third)
    }

    @Test
    fun `09 风量能到 9 档而 820A 仍封顶 7`() {
        val osn = logic()
        repeat(20) { osn.stepFan(1) }
        assertEquals(9, osn.state.fanLevel)

        val legacy = logic(profile = HvacProfile.DEFAULT)
        repeat(20) { legacy.stepFan(1) }
        assertEquals(7, legacy.state.fanLevel)
    }

    @Test
    fun `09 读回 9 档不越界`() {
        val h = logic()
        h.applyZone(HvacIds.FAN_SPEED, 8, HvacIds.FAN_SPEED + 9)
        assertEquals(9, h.state.fanLevel)
    }

    @Test
    fun `820A 默认方言风量仍写 zone=1`() {
        val h = logic(profile = HvacProfile.DEFAULT)
        h.stepFan(2)
        val fan = writes.filter { it.first == HvacIds.FAN_SPEED }.last()
        assertEquals(HvacIds.ZONE_GLOBAL, fan.second)
    }

    // ------------------------------------------------------------ 外循环 = 0

    @Test
    fun `09 外循环写入 0 而不是 CIRCULATION_OUTSIDE`() {
        val h = logic()
        // 默认 circulation=1（外循环）→ 切到内循环，验证内循环不受影响
        h.toggleCirculation()
        assertEquals(HvacIds.CIRC_INNER, writes.last().third)

        // 再切回外循环：09 必须写 0
        h.toggleCirculation()
        val outside = writes.last()
        assertEquals(HvacIds.CIRCULATION, outside.first)
        assertEquals("09 外循环必须写 0", HvacIds.CIRC_OUTSIDE_OSN09, outside.third)
        assertEquals(1, h.state.circulation)
    }

    @Test
    fun `09 读回 0 归一化为外循环`() {
        val h = logic()
        h.applyZone(HvacIds.CIRCULATION, HvacIds.ZONE_GLOBAL, 0)
        assertEquals(1, h.state.circulation)
    }

    @Test
    fun `820A 外循环仍写 CIRCULATION_OUTSIDE`() {
        val h = logic(profile = HvacProfile.DEFAULT)
        h.toggleCirculation() // 外 → 内
        h.toggleCirculation() // 内 → 外
        assertEquals(HvacIds.CIRC_OUTSIDE, writes.last().third)
    }

    // ------------------------------------------------------------ 温度下限 15.5

    @Test
    fun `09 温度可以降到 15_5 度`() {
        val h = logic()
        h.applyZone(HvacIds.TEMP, HvacIds.ZONE_DRIVER, HvacCodec.tempRaw(16.0f))
        h.stepTemp(HvacIds.ZONE_DRIVER, -1.0f)
        assertEquals(15.5f, h.state.tempDriver)
        assertEquals(15.5f, tempWrites.last().second)
    }

    @Test
    fun `09 温度下限不会越界到 15 度`() {
        val h = logic()
        h.applyZone(HvacIds.TEMP, HvacIds.ZONE_DRIVER, HvacCodec.tempRaw(16.0f))
        repeat(5) { h.stepTemp(HvacIds.ZONE_DRIVER, -1.0f) }
        assertEquals(15.5f, h.state.tempDriver)
    }

    @Test
    fun `820A 温度下限仍是 16 度`() {
        val h = logic(profile = HvacProfile.DEFAULT)
        h.applyZone(HvacIds.TEMP, HvacIds.ZONE_DRIVER, HvacCodec.tempRaw(16.0f))
        h.stepTemp(HvacIds.ZONE_DRIVER, -1.0f)
        assertEquals(16.0f, h.state.tempDriver)
    }

    @Test
    fun `09 读回 15_5 不会被夹到 16`() {
        val h = logic()
        h.applyZone(HvacIds.TEMP, HvacIds.ZONE_DRIVER, HvacCodec.tempRaw(15.5f))
        assertEquals(15.5f, h.state.tempDriver)
    }

    // ------------------------------------------------------------ 副驾通风

    @Test
    fun `09 副驾座椅通风可以写`() {
        val h = logic()
        h.cycleSeat(HvacIds.ZONE_PASSENGER, heat = false)
        // 第一次写是主功能（通风），随后会写一次「加热=0」做互斥 —— 取第一条。
        val w = writes.first()
        assertEquals(HvacIds.SEAT_VENT, w.first)
        assertEquals(HvacIds.ZONE_PASSENGER, w.second)
        assertEquals(1, h.state.seatVentPassenger)
    }

    @Test
    fun `820A 副驾通风仍被拒绝`() {
        val h = logic(profile = HvacProfile.DEFAULT)
        h.cycleSeat(HvacIds.ZONE_PASSENGER, heat = false)
        assertTrue(writes.isEmpty())
    }

    // ------------------------------------------------------------ 级联失败不覆盖主操作

    @Test
    fun `开机风量级联失败 不把电源主操作判成失败`() {
        // 电源写成功；级联风量写失败（09 上真实出现过 7/7 风量失败）
        val h = logic(writeOk = { func -> func != HvacIds.FAN_SPEED })
        h.togglePower()
        assertTrue("电源主操作成功，不能被级联失败覆盖", h.lastPrimaryWriteOk)
        assertFalse("最近一次写（风量）确实失败了", h.lastWriteOk)
        val power = writes.first()
        assertEquals(HvacIds.POWER, power.first)
        assertEquals(1, power.second)
        assertEquals(1, power.third)
        // 风量也确实尝试写了（失败），留日志
        assertTrue(writes.any { it.first == HvacIds.FAN_SPEED })
    }

    @Test
    fun `电源主操作失败时 lastPrimaryWriteOk 必须是 false`() {
        val h = logic(writeOk = { func -> func != HvacIds.POWER })
        h.togglePower()
        assertFalse(h.lastPrimaryWriteOk)
    }
}
