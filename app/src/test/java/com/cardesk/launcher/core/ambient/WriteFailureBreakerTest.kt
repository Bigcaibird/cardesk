package com.cardesk.launcher.core.ambient

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 氛围灯写失败熔断：连续失败到上限后停止重试，冷却后放行一次探测。
 */
class WriteFailureBreakerTest {

    @Test
    fun `连续失败按指数退避`() {
        val b = WriteFailureBreaker(baseBackoffMs = 1000, maxBackoffMs = 8000)
        assertTrue(b.canAttempt(0))
        b.recordFailure(1000)
        assertEquals(1, b.consecutiveFailures)
        assertFalse("1 秒退避内不能再试", b.canAttempt(1500))
        assertTrue(b.canAttempt(2000))

        b.recordFailure(2000)
        assertFalse(b.canAttempt(3500))
        assertTrue(b.canAttempt(4000))

        b.recordFailure(4000)
        assertFalse(b.canAttempt(7000))
        assertTrue(b.canAttempt(8000))
    }

    @Test
    fun `连续失败达到上限后熔断`() {
        val b = WriteFailureBreaker(maxConsecutiveFailures = 5)
        var now = 0L
        repeat(5) {
            b.recordFailure(now)
            now += 1
        }
        assertTrue(b.isTripped)
        assertFalse("熔断后立即停止尝试", b.canAttempt(now))
        assertFalse(b.canAttempt(now + 60_000))
    }

    @Test
    fun `冷却结束后放行一次探测`() {
        val b = WriteFailureBreaker(maxConsecutiveFailures = 3, tripCooldownMs = 10_000)
        b.recordFailure(0)
        b.recordFailure(0)
        b.recordFailure(0)
        assertTrue(b.isTripped)
        assertFalse(b.canAttempt(9_999))
        assertTrue(b.canAttempt(10_000))
        assertFalse("放行后仍受退避约束（失败会再次熔断）", b.isTripped)
    }

    @Test
    fun `成功后立即恢复`() {
        val b = WriteFailureBreaker(maxConsecutiveFailures = 3)
        b.recordFailure(0)
        b.recordFailure(0)
        b.recordSuccess()
        assertEquals(0, b.consecutiveFailures)
        assertFalse(b.isTripped)
        assertTrue(b.canAttempt(0))
    }

    @Test
    fun `用户重置后立刻可以再试`() {
        val b = WriteFailureBreaker(maxConsecutiveFailures = 2)
        b.recordFailure(0)
        b.recordFailure(0)
        assertTrue(b.isTripped)
        b.reset()
        assertEquals(0, b.consecutiveFailures)
        assertTrue(b.canAttempt(0))
    }
}
