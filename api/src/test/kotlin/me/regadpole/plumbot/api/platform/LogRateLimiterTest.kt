// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogRateLimiterTest {

    @Test
    fun `first entry is allowed and following entries are suppressed`() {
        LogRateLimiter.reset()
        val key = "adapter|send_fail|onebot:group:123"

        assertTrue(LogRateLimiter.tryAcquireAt(key, 1_000L).allowed)
        assertFalse(LogRateLimiter.tryAcquireAt(key, 1_001L).allowed)
        assertFalse(LogRateLimiter.tryAcquireAt(key, 1_002L).allowed)
        assertEquals(2, LogRateLimiter.suppressed(key))
    }

    @Test
    fun `window expiry reports suppressed summary and allows again`() {
        LogRateLimiter.reset()
        val key = "adapter|reconnect|onebot"

        assertTrue(LogRateLimiter.tryAcquireAt(key, 1_000L).allowed)
        assertFalse(LogRateLimiter.tryAcquireAt(key, 2_000L).allowed)
        assertFalse(LogRateLimiter.tryAcquireAt(key, 3_000L).allowed)

        val next = LogRateLimiter.tryAcquireAt(key, 302_000L)
        assertTrue(next.allowed)
        assertEquals(2, next.suppressed)
        assertEquals(0, LogRateLimiter.suppressed(key))
    }

    @Test
    fun `different targets have independent buckets`() {
        LogRateLimiter.reset()

        assertTrue(LogRateLimiter.tryAcquireAt("adapter|send_fail|onebot:group:1", 1_000L).allowed)
        assertFalse(LogRateLimiter.tryAcquireAt("adapter|send_fail|onebot:group:1", 1_001L).allowed)
        assertTrue(LogRateLimiter.tryAcquireAt("adapter|send_fail|onebot:group:2", 1_002L).allowed)
    }

    @Test
    fun `expired buckets are swept on the next window`() {
        LogRateLimiter.reset()
        // 时间戳必须单调递增：过期判定是 nowMillis - windowStartMillis >= window * 1_000L。
        repeat(10) { index -> LogRateLimiter.tryAcquireAt("adapter|send_fail|target:$index", 1_000L) }
        assertEquals(10, LogRateLimiter.bucketCount())

        // 跨过一个完整窗口后的首次调用触发清理：旧桶全过期，只剩 probe 自己。
        LogRateLimiter.tryAcquireAt("adapter|send_fail|probe", 302_000L)
        assertTrue(
            LogRateLimiter.bucketCount() <= 2,
            "过期桶应被清理，实际剩余：" + LogRateLimiter.bucketCount()
        )
    }

    @Test
    fun `bucket count stays bounded under many targets`() {
        LogRateLimiter.reset()
        // 同一时间戳下灌入超过上限的 key：清理不会发生（未跨窗口），只能靠硬上限兜底。
        repeat(4_200) { index -> LogRateLimiter.tryAcquireAt("render|capacity_full|target:$index", 1_000L) }
        assertTrue(
            LogRateLimiter.bucketCount() <= 4_096,
            "桶数必须被硬上限约束，实际：" + LogRateLimiter.bucketCount()
        )
    }

    @Test
    fun `reset clears buckets`() {
        LogRateLimiter.reset()
        val key = "render|font|home"

        assertTrue(LogRateLimiter.tryAcquireAt(key, 1_000L).allowed)
        assertFalse(LogRateLimiter.tryAcquireAt(key, 2_000L).allowed)
        assertEquals(1, LogRateLimiter.suppressed(key))

        LogRateLimiter.reset()
        assertEquals(0, LogRateLimiter.suppressed(key))
        assertTrue(LogRateLimiter.tryAcquireAt(key, 3_000L).allowed)
    }
}
