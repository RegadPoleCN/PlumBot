// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class QqOfficialRetryTest {

    private fun retryable(retryAfterMillis: Long? = null) = QqOfficialApiException(
        QqOfficialApiError(500, 50000001, "busy", QqOfficialErrorDisposition.RETRY, retryAfterMillis = retryAfterMillis)
    )

    @Test
    fun maxAttemptsIncludesTheFirstCall() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val policy = QqOfficialRetryPolicy(3, 100, 1000, 0.0, { sleeps += it }, { 0.5 })
        var calls = 0
        assertFailsWith<QqOfficialApiException> {
            policy.execute {
                calls++
                throw retryable()
            }
        }
        assertEquals(3, calls)
        assertEquals(listOf(100L, 200L), sleeps)
    }

    @Test
    fun nonRetryableDispositionThrowsWithoutSleeping() = runBlocking {
        var calls = 0
        var slept = 0
        val policy = QqOfficialRetryPolicy(3, 100, 1000, 0.0, { slept++ }, { 0.5 })
        assertFailsWith<QqOfficialApiException> {
            policy.execute {
                calls++
                throw QqOfficialApiException(QqOfficialApiError(200, 40054005, "dup", QqOfficialErrorDisposition.DUPLICATE))
            }
        }
        assertEquals(1, calls)
        assertEquals(0, slept)
    }

    @Test
    fun cancellationIsRethrownImmediately() = runBlocking {
        var calls = 0
        var slept = 0
        val policy = QqOfficialRetryPolicy(3, 100, 1000, 0.0, { slept++ }, { 0.5 })
        val marker = CancellationException("stop")
        val got = assertFailsWith<CancellationException> { policy.execute { calls++; throw marker } }
        assertSame(marker, got)
        assertEquals(1, calls)
        assertEquals(0, slept)
    }

    @Test
    fun symmetricJitterAndCap() {
        val low = QqOfficialRetryPolicy(3, 1000, 10000, 0.2, {}, { 0.0 }).delayForRetry(1)
        val mid = QqOfficialRetryPolicy(3, 1000, 10000, 0.2, {}, { 0.5 }).delayForRetry(1)
        val high = QqOfficialRetryPolicy(3, 1000, 10000, 0.2, {}, { 1.0 }).delayForRetry(1)
        assertEquals(800L, low)
        assertEquals(1000L, mid)
        assertEquals(1200L, high)
        assertEquals(10000L, QqOfficialRetryPolicy(5, 8000, 10000, 0.0, {}, { 0.5 }).delayForRetry(2))
    }

    @Test
    fun retryAfterWinsOnlyWhenLarger() {
        val policy = QqOfficialRetryPolicy(3, 100, 10000, 0.0, {}, { 0.5 })
        assertEquals(5000L, policy.delayForRetry(1, 5000))
        assertEquals(100L, policy.delayForRetry(1, 50))
    }

    @Test
    fun executeHonoursRetryAfterFromTheApiError() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val policy = QqOfficialRetryPolicy(2, 100, 10000, 0.0, { sleeps += it }, { 0.5 })
        var calls = 0
        val value = policy.execute {
            calls++
            if (calls == 1) throw retryable(retryAfterMillis = 2500)
            "ok"
        }
        assertEquals("ok", value)
        assertEquals(listOf(2500L), sleeps)
    }

    @Test
    fun transportFailuresAreRetriedToo() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val policy = QqOfficialRetryPolicy(2, 10, 1000, 0.0, { sleeps += it }, { 0.5 })
        var calls = 0
        val value = policy.execute {
            calls++
            if (calls == 1) throw QqOfficialTransportException("boom")
            "ok"
        }
        assertEquals("ok", value)
        assertEquals(listOf(10L), sleeps)
        assertTrue(calls == 2)
    }
}
