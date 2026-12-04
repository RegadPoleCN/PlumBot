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
