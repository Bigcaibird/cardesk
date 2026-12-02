package com.cardesk.launcher.vehicle

/**
 * 「关闭启停」的**下发 → 回读确认 → 重试**循环（BUG-20261130-01 第二次修复）。
 *
 * ## 为什么不能 `write()` 一次就完事
 *
 * 这台车机（01-820A-753，ECARX AdaptAPI）冷启动时，`ICarFunction` 句柄、
 * CAN 上的 `PaSsActivation` 信号、以及网关背后的车身控制器**不是同时就绪**的：
 *
 * - 句柄没拿到：`writeFunction` 直接返回 false；
 * - 信号还没上来：厂商 `getMappedFunctionValue` 在信号缺失时返回**默认值 1**，
 *   看起来「启停开着」，实际上什么都没读到；
 * - 指令下发时车机正忙（冷启动那几秒）：`writeFunction` 返回 **true**（收下了），
 *   但车身控制器**没执行**，回读还是 1。
 *
 * 第三种最坑：返回值说成功，功能没生效 —— 上一版就信了这个返回值。
 *
 * ## 现在的做法
 *
 * 每轮：写一次 → 每 [pollMs] 回读一次，最多 [confirmPolls] 次，
 * 读到**确凿关闭**（`isOn == false`）才算成功；没确认就隔 [retryBackoffMs] 再写一次，
 * 最多 [attempts] 轮。仍然是「写」比「读」重，所以写次数有硬上限
 * （默认 3 次 × 最多 10 次回读 = 3 次写入 + 30 次读取，最坏约 9 秒）。
 *
 * ## 为什么单独成类
 *
 * 这层逻辑不该藏在 `Thread {}` 里 —— 抽出来之后单测可以直接注入
 * 「第几次写入才生效」「回读一直读不到」这些真实车机才有的时序，
 * 不用连车机、不用 Robolectric。
 *
 * @param write 下发一次「关闭」；返回 `true` = 通道收下了（不代表车机执行了）
 * @param read 回读一次当前状态；`null` = 通道没就绪 / 读不到
 * @param sleep 等待函数（单测注入空实现）
 */
internal class IssApplyLoop(
    private val write: () -> Boolean,
    private val read: () -> IssControl.State?,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val attempts: Int = DEFAULT_ATTEMPTS,
    private val confirmPolls: Int = DEFAULT_CONFIRM_POLLS,
    private val pollMs: Long = DEFAULT_CONFIRM_POLL_MS,
    private val retryBackoffMs: Long = DEFAULT_RETRY_BACKOFF_MS,
) {

    /**
     * 一轮尝试的结果。
     *
     * @param attempts 实际写了几次
     * @param written 有没有至少一次被通道收下
     * @param confirmed 有没有**回读确认**已关闭
     */
    data class Outcome(
        val attempts: Int,
        val written: Boolean,
        val confirmed: Boolean,
    ) {
        /** 只有「收下了 **且** 回读确认」才算成功。 */
        val ok: Boolean get() = written && confirmed
    }

    fun run(): Outcome {
        var written = false
        var tried = 0
        repeat(attempts.coerceAtLeast(1)) { round ->
            if (round > 0) sleep(retryBackoffMs)
            tried++
            // 每次重试都再看一眼：万一上一轮其实生效了、只是回读慢，别白写一次
            if (round > 0 && isClosed()) return Outcome(tried - 1, written, true)
            if (write()) written = true
            if (confirmClose()) return Outcome(tried, written, true)
        }
        return Outcome(tried, written, false)
    }

    /** 回读最多 [confirmPolls] 次，读到确凿关闭就返回 true。 */
    private fun confirmClose(): Boolean {
        repeat(confirmPolls.coerceAtLeast(1)) {
            sleep(pollMs)
            if (isClosed()) return true
        }
        return false
    }

    private fun isClosed(): Boolean = runCatching { read()?.isOn == false }.getOrDefault(false)

    companion object {
        /** 最多写几次。 */
        const val DEFAULT_ATTEMPTS = 3

        /** 每次写完之后回读几次。 */
        const val DEFAULT_CONFIRM_POLLS = 10

        /** 回读间隔（毫秒）：3 秒的确认窗口，够车身控制器跑完一轮。 */
        const val DEFAULT_CONFIRM_POLL_MS = 300L

        /** 两次写入之间的间隔（毫秒）。 */
        const val DEFAULT_RETRY_BACKOFF_MS = 1_500L
    }
}
