package com.cardesk.launcher.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 传感器哨兵过滤：修复 UI 显示 2147483647 与 COND_AQI_GT 误触发。
 */
class SensorSanitizerTest {

    @Test
    fun `AQI 的 Float_MAX_VALUE 哨兵被过滤`() {
        // 旧代码：raw >= 0f → Math.round(Float.MAX_VALUE) == Int.MAX_VALUE
        assertNull(SensorSanitizer.sanitizeAqi(Float.MAX_VALUE))
        assertEquals(Int.MAX_VALUE, Math.round(Float.MAX_VALUE)) // 证明旧行为确实会溢出
    }

    @Test
    fun `AQI 的 NaN Infinite 负值与超上限被过滤`() {
        assertNull(SensorSanitizer.sanitizeAqi(Float.NaN))
        assertNull(SensorSanitizer.sanitizeAqi(Float.POSITIVE_INFINITY))
        assertNull(SensorSanitizer.sanitizeAqi(Float.NEGATIVE_INFINITY))
        assertNull(SensorSanitizer.sanitizeAqi(-1f))
        assertNull(SensorSanitizer.sanitizeAqi(1000.5f))
        assertNull(SensorSanitizer.sanitizeAqi(100000f))
    }

    @Test
    fun `AQI 有效范围正常返回`() {
        assertEquals(0, SensorSanitizer.sanitizeAqi(0f))
        assertEquals(21, SensorSanitizer.sanitizeAqi(21f))
        assertEquals(21, SensorSanitizer.sanitizeAqi(21.4f))
        assertEquals(1000, SensorSanitizer.sanitizeAqi(1000f))
    }

    @Test
    fun `车外环温过滤哨兵与越界值`() {
        assertNull(SensorSanitizer.sanitizeAmbientC(Float.MAX_VALUE))
        assertNull(SensorSanitizer.sanitizeAmbientC(Float.MIN_VALUE))
        assertNull(SensorSanitizer.sanitizeAmbientC(Float.NaN))
        assertNull(SensorSanitizer.sanitizeAmbientC(-60.1f))
        assertNull(SensorSanitizer.sanitizeAmbientC(100.1f))
    }

    @Test
    fun `车外环温有效范围正常返回`() {
        assertEquals(-20, SensorSanitizer.sanitizeAmbientC(-20f))
        assertEquals(0, SensorSanitizer.sanitizeAmbientC(0f))
        assertEquals(26, SensorSanitizer.sanitizeAmbientC(26.4f))
        assertEquals(100, SensorSanitizer.sanitizeAmbientC(100f))
        assertEquals(-60, SensorSanitizer.sanitizeAmbientC(-60f))
    }

    @Test
    fun `PM2_5 过滤与范围`() {
        assertNull(SensorSanitizer.sanitizePm25(Float.MAX_VALUE))
        assertNull(SensorSanitizer.sanitizePm25(-2f))
        assertNull(SensorSanitizer.sanitizePm25(1024f))
        assertEquals(4, SensorSanitizer.sanitizePm25(4f))
        assertEquals(1023, SensorSanitizer.sanitizePm25(1023f))
    }

    @Test
    fun `isUsable 覆盖所有哨兵`() {
        assertFalse(SensorSanitizer.isUsable(Float.NaN))
        assertFalse(SensorSanitizer.isUsable(Float.POSITIVE_INFINITY))
        assertFalse(SensorSanitizer.isUsable(Float.NEGATIVE_INFINITY))
        assertFalse(SensorSanitizer.isUsable(Float.MAX_VALUE))
        assertFalse(SensorSanitizer.isUsable(-Float.MAX_VALUE))
        assertFalse(SensorSanitizer.isUsable(Float.MIN_VALUE))
        assertTrue(SensorSanitizer.isUsable(0f))
        assertTrue(SensorSanitizer.isUsable(-1f))
    }

    @Test
    fun `09 监听列表多出环温 而 820A 列表完全不变`() {
        val legacy = AdaptapiSensors.listenedSensorsFor(osn09 = false).toList()
        assertEquals(AdaptapiSensors.LISTENED_SENSORS.toList(), legacy)
        assertFalse(legacy.contains(AdaptapiSensors.SENSOR_TEMP_AMBIENT))

        val osn = AdaptapiSensors.listenedSensorsFor(osn09 = true).toList()
        assertTrue(osn.contains(AdaptapiSensors.SENSOR_TEMP_AMBIENT))
        assertEquals(legacy.size + 1, osn.size)
    }
}
