package com.cardesk.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 平台识别：领克 09（EX11）必须在 820A 判定**之前**命中，
 * 同时 820A / E03 的既有结果逐项不变。
 */
class PlatformProfileOsn09Test {

    @Test
    fun `实车 Build 三个字段都能识别 09`() {
        // 实车确认：MODEL=EX11_A3 / PRODUCT=ex11_high_12g / DEVICE=ex11_high_12g
        assertTrue(Platforms.isOsn09Device("ex11_high_12g", "EX11_A3", "ex11_high_12g"))
        assertTrue(Platforms.isOsn09Device("ex11_high_12g", "", ""))
        assertTrue(Platforms.isOsn09Device("", "ex11_a3", ""))
        assertTrue(Platforms.isOsn09Device("", "", "EX11_HIGH_12G"))
    }

    @Test
    fun `820A 与 E03 不会被误判成 09`() {
        assertFalse(Platforms.isOsn09Device("dcy11", "Lynk & Co 05", "dcy11"))
        assertFalse(Platforms.isOsn09Device("e03", "E03", "e03"))
        assertFalse(Platforms.isOsn09Device("", "", ""))
    }

    @Test
    fun `09 优先于 820A 的密度长边规则`() {
        // 09 屏幕 2560×1600 @160dpi —— 旧规则会落进 E820A
        assertEquals(
            CarPlatform.OSN09,
            Platforms.detectPlatform(160, 2560, "ex11_high_12g", "EX11_A3", "ex11_high_12g"),
        )
    }

    @Test
    fun `820A 判定与改动前一致`() {
        assertEquals(CarPlatform.E820A, Platforms.detectPlatform(160, 1920, "dcy11", "Lynk & Co 05", "dcy11"))
        assertEquals(CarPlatform.E820A, Platforms.detectPlatform(128, 2560, "dcy11", "Lynk & Co 05", "dcy11"))
    }

    @Test
    fun `E03 判定与改动前一致`() {
        assertEquals(CarPlatform.E03, Platforms.detectPlatform(240, 1920, "e03", "E03", "e03"))
        assertEquals(CarPlatform.E03, Platforms.detectPlatform(220, 1280, "e03", "E03", "e03"))
    }

    @Test
    fun `未知尺寸的兜底规则不变`() {
        // 长边 < 1800 且 dpi 不在 161..260 → E03
        assertEquals(CarPlatform.E03, Platforms.detectPlatform(320, 1280, "", "", ""))
        // 长边 >= 1800 且 dpi 不在 161..260 → 旧逻辑仍是 E820A
        assertEquals(CarPlatform.E820A, Platforms.detectPlatform(320, 1920, "", "", ""))
    }

    @Test
    fun `09 车控通道优先级不含 EcarxSignals`() {
        val order = Platforms.gatewayPriority(CarPlatform.OSN09)
        assertFalse(order.contains(com.cardesk.launcher.vehicle.VehicleGateway.CHANNEL_ECARX))
        assertEquals(com.cardesk.launcher.vehicle.VehicleGateway.CHANNEL_ADAPTAPI, order.first())
        assertEquals(com.cardesk.launcher.vehicle.VehicleGateway.CHANNEL_MOCK, order.last())
    }
}
