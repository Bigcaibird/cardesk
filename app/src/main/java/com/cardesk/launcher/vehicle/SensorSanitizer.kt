package com.cardesk.launcher.vehicle

/**
 * 传感器原始值净化（纯函数，JVM 单测覆盖）。
 *
 * 车机 `ISensor` 在「这条传感器没有实现 / 当前无数据」时并不返回 `null`，
 * 而是返回各种**哨兵值**：
 *
 * - `Float.MAX_VALUE`（3.4028235E38，厂商 `AbsSensorFunction.java:443` 的无数据值）；
 * - `Float.MIN_VALUE`（1.4E-45，本项目旧代码用过的「无效」标记）；
 * - `NaN` / `Infinity`；
 * - 负数（对 AQI / PM2.5 这类非负物理量）。
 *
 * 之前的 `dispatch()` 只判 `raw >= 0f`，于是 `Float.MAX_VALUE` 被
 * `Math.round()` 溢出成 **`Int.MAX_VALUE` = 2147483647**：
 *
 * - 车辆页「车内 AQI」直接显示 `2147483647`；
 * - 自动任务 `COND_AQI_GT` 被永久误触发。
 *
 * 这里把「什么是有效读数」集中成一处，任何传感器值在进入 UI / 自动化之前
 * 都必须先过这层。
 */
object SensorSanitizer {

    /** 车内 AQI 的有效上限（厂商文档口径 0..1023，这里留到 1000 更保守）。 */
    const val AQI_MIN = 0f
    const val AQI_MAX = 1000f

    /** 车外环温的有效范围（℃）。09 `SensorNew` 的环温实现落在这个区间内。 */
    const val AMBIENT_MIN_C = -60f
    const val AMBIENT_MAX_C = 100f

    /** 车内 PM2.5 的有效上限（`ISensor.SENSOR_TYPE_PM25_INDOOR` 文档口径 0..1023）。 */
    const val PM25_MIN = 0f
    const val PM25_MAX = 1023f

    /**
     * 原始读数是不是**可用的数**。
     *
     * 过滤 `NaN` / `Infinity` / 两个方向的 `Float.MAX_VALUE` / `Float.MIN_VALUE`。
     */
    fun isUsable(raw: Float): Boolean =
        !raw.isNaN() &&
            !raw.isInfinite() &&
            raw != Float.MAX_VALUE &&
            raw != -Float.MAX_VALUE &&
            raw != Float.MIN_VALUE

    /** 车内 AQI：`0..1000` 之外（含负值与哨兵）一律返回 null。 */
    fun sanitizeAqi(raw: Float): Int? {
        if (!isUsable(raw)) return null
        if (raw < AQI_MIN || raw > AQI_MAX) return null
        return Math.round(raw)
    }

    /** 车内 PM2.5：`0..1023` 之外一律返回 null。 */
    fun sanitizePm25(raw: Float): Int? {
        if (!isUsable(raw)) return null
        if (raw < PM25_MIN || raw > PM25_MAX) return null
        return Math.round(raw)
    }

    /** 车外环温（℃）：`-60..100` 之外一律返回 null。 */
    fun sanitizeAmbientC(raw: Float): Int? {
        if (!isUsable(raw)) return null
        if (raw < AMBIENT_MIN_C || raw > AMBIENT_MAX_C) return null
        return Math.round(raw)
    }
}
