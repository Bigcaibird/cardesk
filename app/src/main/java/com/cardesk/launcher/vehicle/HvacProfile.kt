package com.cardesk.launcher.vehicle

/**
 * 空调协议方言（platform dialect）。
 *
 * 820A / E03 与领克 09（OSN09）在同一条 AdaptAPI 属性通道上，但注册的
 * `zone` 与值域契约不同：
 *
 * | 项目 | 820A / E03（默认） | 领克 09（OSN09） |
 * | --- | --- | --- |
 * | 风量 zone | `1`（`ZONE_GLOBAL`） | **`8`**（前排总区；动态探测不到时兜底 8） |
 * | 风量档位 | `1..7` | **`1..9`** |
 * | 温度下限 | `16.0℃` | **`15.5℃`** |
 * | 外循环写入值 | `CIRCULATION_OUTSIDE` | **`0`** |
 * | 副驾座椅通风 | 不支持（左舵单座信号） | **支持**（09 四座 PA 完整实现） |
 *
 * 默认值 [DEFAULT] 与仓库原有行为**逐项相同**，所以 820A / E03 的调用点
 * 不需要传参也不会改变任何行为；只有识别到 OSN09 的调用方显式使用
 * [osn09]（或其变体）。
 *
 * [fanZone] 用函数而不是常量：09 上优先通过
 * `ICarFunction.getSupportedFunctionZones(HVAC_FUNC_FAN_SPEED)` 动态探测，
 * 车控通道异步就绪后探测结果才会变化，所以每次写入时再取一次（实现内部有缓存）。
 */
class HvacProfile(
    /** 风量上限（1..[fanMax] 档）。 */
    val fanMax: Int = HvacIds.FAN_MAX,
    /** 温度下限（℃）。 */
    val tempMin: Float = HvacIds.TEMP_MIN,
    /** 温度上限（℃）。 */
    val tempMax: Float = HvacIds.TEMP_MAX,
    /** 外循环写入值。 */
    val circulationOutsideRaw: Int = HvacIds.CIRC_OUTSIDE,
    /** 副驾（zone=4）座椅通风是否可用。 */
    val passengerSeatVent: Boolean = false,
    /** 风量读写使用的 zone（09 为 8，其余为 1）。 */
    val fanZone: () -> Int = { HvacIds.ZONE_GLOBAL },
) {
    /** 风量写入值（兼容 `0` 关机与 `FAN_SPEED + level` 编码）。 */
    fun fanRaw(level: Int): Int =
        if (level <= 0) 0 else HvacIds.FAN_SPEED + level.coerceIn(HvacIds.FAN_MIN_STEP, fanMax)

    /** 风量原始值 → 档位（09 需认到 9 档）。 */
    fun fanLevel(raw: Int): Int = when {
        raw == HvacIds.FAN_SPEED_AUTO -> fanMax
        raw == 0 || raw == HvacIds.FAN_SPEED -> 0
        raw in 1..fanMax -> raw
        raw in (HvacIds.FAN_SPEED + 1)..(HvacIds.FAN_SPEED + fanMax) -> raw - HvacIds.FAN_SPEED
        else -> 0
    }

    /** 循环模式写入值（09 外循环 = 0）。 */
    fun circulationRaw(index: Int): Int =
        if (index == 0) HvacIds.CIRC_INNER else circulationOutsideRaw

    // 注意：这里用伴生对象里的函数而不是 `val`，便于在构造函数默认值里引用。
    companion object {
        /** 820A / E03 的默认口径（与改动前逐项一致）。 */
        val DEFAULT: HvacProfile = HvacProfile()

        /**
         * 领克 09 口径。
         *
         * @param fanZone 风量 zone 提供者；默认兜底 `zone=8`。
         */
        fun osn09(fanZone: () -> Int = { HvacIds.ZONE_FAN_OSN09 }): HvacProfile = HvacProfile(
            fanMax = HvacIds.FAN_MAX_OSN09,
            tempMin = HvacIds.TEMP_MIN_OSN09,
            tempMax = HvacIds.TEMP_MAX,
            circulationOutsideRaw = HvacIds.CIRC_OUTSIDE_OSN09,
            passengerSeatVent = true,
            fanZone = fanZone,
        )
    }
}
