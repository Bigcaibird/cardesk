package com.cardesk.launcher.core

import com.cardesk.launcher.core.media.MediaSources

/**
 * 领克 09（OSN09）普通版**首次初始化默认策略**。
 *
 * 只在 `OSN09`（或 `BuildConfig.OSN09_EDITION`）下、且用户**从未显式设置过**对应项时生效；
 * 820A / E03（system 包）永远不会走到这里，因此对既有行为 0 影响。
 *
 * P0 默认值（老板拍板）：
 * 1. **关闭全局悬浮 Dock**（保留桌面内 Dock —— 09 普通 App 无法用 2024 面板 / RRO 预留区）；
 * 2. 默认车模 `05`（SUV，最接近 09 的车身轮廓；09 专属车模留 P1/P2）；
 * 3. 默认媒体源不硬绑未安装的首选播放器：首选源未安装时回退到已安装的播放器，否则保持通用空态；
 * 4. 氛围灯默认关闭（EX11 完整协议留 P1，避免首版实车写失败刷日志）。
 *
 * 「首次」用 `contains(key)` 判断，而不是只看一个全局 marker：
 * 升级上来的用户已经显式设置过的项不会被覆盖。
 */
object Osn09Defaults {

    /** 全局 Dock 开关的键（[Prefs.KEY_GLOBAL_DOCK]）。 */
    const val KEY_GLOBAL_DOCK = Prefs.KEY_GLOBAL_DOCK

    /** 车型键（[CarModels.KEY]）。 */
    const val KEY_CAR_MODEL = CarModels.KEY

    /** 氛围灯开关键。 */
    const val KEY_AMBIENT_ENABLED = "ambient_enabled"

    /** 记录本策略已执行过（便于诊断/测试）。 */
    const val KEY_APPLIED = "osn09_defaults_applied"

    /**
     * 媒体源回退：当前选的是首选来源，但对应包没装
     * → 按内置优先级找第一个已安装的播放器，都没有则回到「通用音乐」空态。
     *
     * @param current 当前来源 id（`qq` / `netease` / ... / `generic`）
     * @param isInstalled 包名安装判断（单测可注入）
     */
    fun fallbackMediaSource(current: String, isInstalled: (String) -> Boolean): String {
        if (current != MediaSources.QQ_ID) return current
        if (isInstalled(MediaSources.PRIMARY_PACKAGES.getValue(MediaSources.QQ_ID))) return current
        // 复用项目既有的「来源 id → 首选包名」映射，不在新代码里重复包名字面量。
        val order = listOf("netease", "kugou", "kuwo", "soda")
        return order.firstOrNull { id ->
            MediaSources.PRIMARY_PACKAGES[id]?.let(isInstalled) == true
        } ?: MediaSources.GENERIC_ID
    }

    /**
     * 应用首次默认值。
     *
     * @param osn09 是否领克 09 普通版（`BuildConfig.OSN09_EDITION` 或设备代号）
     * @param isInstalled 包名安装判断
     * @return true = 本次执行了首次默认（诊断日志用）
     */
    fun applyIfNeeded(prefs: Prefs, osn09: Boolean, isInstalled: (String) -> Boolean): Boolean {
        if (!osn09) return false

        // —— 媒体源：每次启动都做一次安全回退（不是「首次」限定）——
        // 用户可能在设置页选了首选来源，但车机上根本没装；
        // 继续锁一个不存在的包会让媒体卡永远空态。
        val defaultSource = fallbackMediaSource(prefs.defaultMusicSource, isInstalled)
        if (defaultSource != prefs.defaultMusicSource) prefs.defaultMusicSource = defaultSource
        val visibleSource = fallbackMediaSource(prefs.musicSource, isInstalled)
        if (visibleSource != prefs.musicSource) prefs.musicSource = visibleSource

        if (prefs.contains(KEY_APPLIED)) return false

        // 1) 全局悬浮 Dock 默认关（只影响从未设置过的用户）
        if (!prefs.contains(KEY_GLOBAL_DOCK)) prefs.globalDockEnabled = false
        // 2) 默认车模 05（SUV）
        if (!prefs.contains(KEY_CAR_MODEL)) prefs.carModel = CarModels.MODEL_05
        // 3) 氛围灯默认关（EX11 协议 P1 再开）
        if (!prefs.contains(KEY_AMBIENT_ENABLED)) prefs.ambientEnabled = false

        prefs.setFlag(KEY_APPLIED, true)
        return true
    }
}
