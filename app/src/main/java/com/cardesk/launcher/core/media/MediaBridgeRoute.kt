package com.cardesk.launcher.core.media

/**
 * 仪表 / 方向盘方控在「没有可控制会话」时的按键落点（第203轮，纯逻辑，可 JVM 单测）。
 *
 * ## 为什么需要它
 *
 * 原车的方控回调只认「注册在案的在线音乐源」，不关心我们桌面上当前绑定了哪个
 * `MediaController`。真车诊断包（BUG-20261202-04）里，蓝牙音乐在放、会话也在，
 * 但 `mediaBridgeCommands.send` 只按 `controller?.packageName == source` 判断
 * 「有没有会话」；一旦会话短暂重建 / 屏幕熄灭后 controller 掉了，下一首、上一首
 * 就被当成「过期回调」直接丢掉 —— 用户看到的是「仪表显示着歌，切歌没反应」。
 *
 * 这里把「发给谁、走哪条通道」抽成纯函数，便于把边界钉死在 JVM 单测里：
 *
 * - [Route.SESSION]：来源自己的 controller 还在 —— 走 `TransportControls`；
 * - [Route.TARGETED]：没有 controller，但知道目标包名且它装着 —— 发**包名定向**
 *   的媒体键广播，只叫醒它，不打开界面；
 * - [Route.GENERIC]：目标不可用（空 / 没装 / 蓝牙这种没有启动入口的通路）——
 *   退**通用媒体键**，交给系统当前媒体键会话（蓝牙会经 AVRCP 回到手机）。
 *
 * ## 去重
 *
 * 原车在按键抖动 / 通道切换时可能把同一条命令回调两次；重复下发会让歌一次跳两首。
 * 同动作 + 同目标在 [DEDUP_WINDOW_MS] 内只放行一次。窗口很短，正常连按两下不受影响。
 */
object MediaBridgeRoute {

    /** 同一条切歌命令的去重窗口（毫秒）。 */
    const val DEDUP_WINDOW_MS = 300L

    /** 按键该走哪条通道。 */
    enum class Route {
        /** 来源自己的会话还在，交给 `TransportControls`。 */
        SESSION,

        /** 没有会话，但目标包名可用 —— 包名定向媒体键。 */
        TARGETED,

        /** 没有可用目标 —— 通用媒体键。 */
        GENERIC,
    }

    /**
     * 决定这次命令的目标包名。
     *
     * 当前样本 / 用户选源给出的 [source] 优先；它为空时退回**最后已知**的来源
     * [lastKnownSource]（例如屏幕熄灭后样本被清空，但用户刚才明明在放它）。
     *
     * @return 空串 = 连最后已知来源都没有
     */
    fun target(source: String?, lastKnownSource: String?): String {
        val current = source?.trim().orEmpty()
        if (current.isNotEmpty()) return current
        return lastKnownSource?.trim().orEmpty()
    }

    /**
     * 选通道。
     *
     * @param hasSessionForSource 来源自己的 controller 是否还在
     * @param target 目标包名（[target] 的结果，可空）
     * @param targetInstalled 目标是否有可用的启动入口（蓝牙这类系统通路为 false）
     */
    fun route(
        hasSessionForSource: Boolean,
        target: String?,
        targetInstalled: Boolean,
    ): Route = when {
        hasSessionForSource -> Route.SESSION
        target.isNullOrBlank() -> Route.GENERIC
        targetInstalled -> Route.TARGETED
        else -> Route.GENERIC
    }

    /**
     * 这条命令要不要真的发出去（去重）。
     *
     * 动作或目标变了立刻放行；同动作同目标在 [windowMs] 内只放行第一次。
     * `now < lastAt`（时钟回拨 / 测试里传了更小的值）按「放行」处理，
     * 宁可多发一次，也不要因为时钟问题把用户的按键吞掉。
     */
    fun shouldAccept(
        action: String,
        target: String,
        now: Long,
        lastAction: String?,
        lastTarget: String?,
        lastAt: Long,
        windowMs: Long = DEDUP_WINDOW_MS,
    ): Boolean {
        if (action != lastAction || target != lastTarget) return true
        val elapsed = now - lastAt
        return elapsed < 0 || elapsed >= windowMs
    }
}
