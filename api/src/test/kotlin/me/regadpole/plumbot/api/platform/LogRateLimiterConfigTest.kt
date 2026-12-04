// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogRateLimiterConfigTest {

    @Test
    fun `configure changes window and first n`() {
        LogRateLimiter.reset()
        try {
            LogRateLimiter.configure(windowSeconds = 10L, firstN = 2, summaryIntervalSeconds = 20L)
            val key = "adapter|send_fail|onebot:group:1"

            assertTrue(LogRateLimiter.tryAcquireAt(key, 1_000L).allowed)
            assertTrue(LogRateLimiter.tryAcquireAt(key, 1_001L).allowed)
            assertFalse(LogRateLimiter.tryAcquireAt(key, 1_002L).allowed)

            val next = LogRateLimiter.tryAcquireAt(key, 11_000L)
            assertTrue(next.allowed)
            assertEquals(1, next.suppressed)
            assertEquals(10L, next.windowSeconds)
            assertEquals(20L, next.summaryIntervalSeconds)
        } finally {
            LogRateLimiter.configure(
                windowSeconds = LogRateLimiter.DEFAULT_WINDOW_SECONDS,
                firstN = LogRateLimiter.DEFAULT_FIRST_N,
                summaryIntervalSeconds = LogRateLimiter.DEFAULT_SUMMARY_INTERVAL_SECONDS,
            )
            LogRateLimiter.reset()
        }
    }
}