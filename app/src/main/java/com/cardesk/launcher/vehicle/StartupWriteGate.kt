package com.cardesk.launcher.vehicle

import java.util.LinkedHashMap

/**
 * 启动期车控写入排队器（纯 Kotlin，无 Android 依赖，便于 JVM 单测）。
 *
 * ## 为什么需要它
 *
 * 冷启动时桌面会比车控服务先就绪：`AdaptapiGateway.connect()` 成功时
 * `isConnected()` 即为 true，但 `isServiceConnected()` 读的是 `carServiceConnected`，
 * 后者要等 `IConnectWatcher.onConnected` 回调（或 watcher 注册失败兜底）才置 true。
 * 自动任务/进桌面任务恰好在桌面就绪这一刻集中下发，此时逐条写属性会全部失败，
 * [VehicleController.reportWriteResult] 又按「每条失败一次 toast」提示，
 * 于是用户刚进桌面就看到一串「车控写入失败」。
 *
 * 排队器在启动窗口内把动作按去重键攒起来（同键后写覆盖前写），
 * 等车控服务真正就绪后按首次入队顺序补发；窗口结束仍未就绪则只补发一次，
 * 由调用方汇总成一条提示。
 *
 * 去重键由调用方决定：座椅加热/通风带 zone，键是 `op:zone`，
 * 主驾与副驾互相独立；其余全局属性直接用 `op`。
 */
internal class StartupWriteGate(private val windowMs: Long) {

    /** 一个待补发的车控动作；[key] 是去重键（如 `座椅加热:1`）。 */
    class Deferred(val key: String, val run: () -> Unit)

    private val pending = LinkedHashMap<String, Deferred>()
    private var startMs = -1L

    /** 启动计时（`VehicleController.init()` 时调用；`reconnect()` 经由 `init()` 也会重置窗口）。 */
    @Synchronized
    fun reset(nowMs: Long) {
        pending.clear()
        startMs = nowMs
    }

    /** 是否仍处于启动等待窗口；未 reset 时视为不在窗口内，保持原有直写行为。 */
    @Synchronized
    fun withinWindow(nowMs: Long): Boolean =
        startMs >= 0 && nowMs - startMs < windowMs

    /** 当前排队条数（诊断页展示）。 */
    val size: Int get() = synchronized(this) { pending.size }

    /** 当前排队中的去重键（日志用，如 `座椅加热:1`）。 */
    val keys: List<String> get() = synchronized(this) { pending.keys.toList() }

    /**
     * 入队。返回 false 表示启动窗口已过，调用方应立即按原路径执行。
     *
     * 同一个 `key` 只保留最后一次动作：启动瞬间多条规则可能写同一属性，
     * 补发时只需要车端认可最终值。带 zone 的属性由调用方把 zone 编进 key，
     * 不同 zone 互不覆盖。
     */
    @Synchronized
    fun submit(key: String, nowMs: Long, run: () -> Unit): Boolean {
        if (!withinWindow(nowMs)) return false
        pending[key] = Deferred(key, run)
        return true
    }

    /** 取出全部待补发动作（首次入队顺序），并清空队列。 */
    @Synchronized
    fun drain(): List<Deferred> {
        if (pending.isEmpty()) return emptyList()
        val out = pending.values.toList()
        pending.clear()
        return out
    }

    /** 丢弃某个 key 的待补发动作（服务已就绪后又有更新的直写时调用）。 */
    @Synchronized
    fun remove(key: String) {
        pending.remove(key)
    }

    @Synchronized
    fun clear() {
        pending.clear()
    }
}

/**
 * 启动期补发失败时的汇总提示文案。
 *
 * 补发通常是「多条规则一起失败」，逐条 toast 会刷屏，所以整轮只提示一次；
 * 没有失败时返回 null（静默）。
 */
internal fun startupWriteFailureToast(failures: Int, reason: String?): String? {
    if (failures <= 0) return null
    val detail = reason?.takeIf { it.isNotBlank() } ?: "车机服务未就绪"
    val count = if (failures > 1) "（${failures} 项操作）" else ""
    return "车控写入失败：$detail$count"
}
