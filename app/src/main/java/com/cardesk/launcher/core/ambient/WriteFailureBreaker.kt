package com.cardesk.launcher.core.ambient

/**
 * 写入失败熔断器（纯逻辑，JVM 单测覆盖）。
 *
 * 氛围灯颜色写入是 20Hz、状态写入是 3 秒重试。车机固件不支持某个功能号时，
 * 这两种写入会**永远失败**，旧实现于是无限重试、把日志刷满（实车 1109 次写失败）。
 *
 * 规则：
 * 1. 连续失败按指数退避（1s → 2s → 4s …，上限 [maxBackoffMs]）；
 * 2. 连续失败达到 [maxConsecutiveFailures] 次 → **熔断**，停止尝试；
 * 3. 熔断 [tripCooldownMs] 后放行一次探测（用户重新开灯 / 改设置也会 [reset]）；
 * 4. 任意一次成功立即清零并恢复。
 *
 * 时间由调用方传入（毫秒，`SystemClock.elapsedRealtime()` 或
 * `System.currentTimeMillis()` 均可），因此不依赖 Android，可在 JVM 上直接测。
 */
class WriteFailureBreaker(
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_FAILURES,
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val tripCooldownMs: Long = DEFAULT_TRIP_COOLDOWN_MS,
) {

    /** 连续失败次数（成功后清零）。 */
    var consecutiveFailures: Int = 0
        private set

    /** 熔断发生的时刻；[NOT_TRIPPED] = 未熔断。 */
    var trippedAt: Long = NOT_TRIPPED
        private set

    /** 下一次允许尝试的时刻（未熔断时有效）。 */
    var nextAttemptAt: Long = 0L
        private set

    val isTripped: Boolean get() = trippedAt != NOT_TRIPPED

    /** 现在能不能尝试一次写入。 */
    fun canAttempt(now: Long): Boolean {
        if (isTripped) {
            if (now - trippedAt >= tripCooldownMs) {
                // 冷却结束：放行一次探测，但保留失败计数（失败会立刻再次熔断）。
                trippedAt = NOT_TRIPPED
                nextAttemptAt = 0L
                return true
            }
            return false
        }
        return now >= nextAttemptAt
    }

    /** 一次写入成功：清零、恢复。 */
    fun recordSuccess() {
        consecutiveFailures = 0
        trippedAt = NOT_TRIPPED
        nextAttemptAt = 0L
    }

    /** 一次写入失败：累加并发起退避 / 熔断。 */
    fun recordFailure(now: Long) {
        consecutiveFailures++
        if (consecutiveFailures >= maxConsecutiveFailures) {
            trippedAt = now
            nextAttemptAt = Long.MAX_VALUE
            return
        }
        val shift = (consecutiveFailures - 1).coerceIn(0, MAX_BACKOFF_SHIFT)
        val backoff = (baseBackoffMs shl shift).coerceAtMost(maxBackoffMs)
        nextAttemptAt = now + backoff
    }

    /** 用户显式操作（重新开灯 / 改设置）时重置。 */
    fun reset() {
        consecutiveFailures = 0
        trippedAt = NOT_TRIPPED
        nextAttemptAt = 0L
    }

    companion object {
        /** 连续失败多少次后熔断（3 秒重试 ≈ 45 秒，足够覆盖通道异步就绪）。 */
        const val DEFAULT_MAX_FAILURES = 15

        /** 首次失败后的退避。 */
        const val DEFAULT_BASE_BACKOFF_MS = 1000L

        /** 退避上限。 */
        const val DEFAULT_MAX_BACKOFF_MS = 30_000L

        /** 熔断后的冷却时间（之后放行一次探测）。 */
        const val DEFAULT_TRIP_COOLDOWN_MS = 10 * 60_000L

        private const val MAX_BACKOFF_SHIFT = 5

        /** 「未熔断」的哨兵值（不能用 0：测试/真机时间戳可能正好从 0 开始）。 */
        private const val NOT_TRIPPED = Long.MIN_VALUE
    }
}
