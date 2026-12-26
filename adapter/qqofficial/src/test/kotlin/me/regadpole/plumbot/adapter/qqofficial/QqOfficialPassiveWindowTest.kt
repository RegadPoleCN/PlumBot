// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialPassiveWindowTest {

    private var now = 1_000L
    private val window = QqOfficialPassiveWindow(clock = { now }, ttlMillis = 1_000L)

    private fun acquire(conversation: String = "g-1", max: Int = 5): PassiveLease? = window.acquire(conversation, max)

    @Test
    fun rememberDeduplicatesAndExpiresAfterTtl() {
        window.remember("g-1", "m-1")
        window.remember("g-1", "m-1")
        val first = assertNotNull(acquire()).seq
        assertEquals(1, first)
        assertEquals(1, window.trackedConversations())
        now += 1_000L
        assertNull(acquire())
        assertEquals(0, window.trackedConversations())
    }

    @Test
    fun acquireUsesLatestUnexhaustedMessage() {
        window.remember("g-1", "m-1")
        window.remember("g-1", "m-2")
        assertEquals("m-2", assertNotNull(acquire(max = 1)).messageId)
        assertEquals("m-1", assertNotNull(acquire(max = 1)).messageId)
        assertNull(acquire(max = 1))
    }

    @Test
    fun acquireIncrementsSeqUntilFiveThenReturnsNull() {
        window.remember("g-1", "m-1")
        val leases = (1..5).map { assertNotNull(acquire()) }
        assertEquals(listOf(1, 2, 3, 4, 5), leases.map { it.seq })
        assertTrue(leases.all { it.messageId == "m-1" && it.conversationId == "g-1" })
        assertNull(acquire())
    }

    @Test
    fun commitKeepsBudgetSpent() {
        window.remember("g-1", "m-1")
        val first = assertNotNull(acquire(max = 1))
        window.commit(first)
        assertNull(acquire(max = 1))
        assertEquals(0, window.outstandingLeases())
    }

    @Test
    fun refundRestoresBudgetButNeverRewindsSeq() {
        window.remember("g-1", "m-1")
        val first = assertNotNull(acquire(max = 2))
        assertEquals(1, first.seq)
        window.refund(first)
        val second = assertNotNull(acquire(max = 2))
        assertEquals(2, second.seq)
        val third = assertNotNull(acquire(max = 2))
        assertEquals(3, third.seq)
        assertNull(acquire(max = 2))
    }

    @Test
    fun refundIsIdempotentForSameLease() {
        window.remember("g-1", "m-1")
        val first = assertNotNull(acquire(max = 2))
        val second = assertNotNull(acquire(max = 2))
        window.refund(first)
        window.refund(first)
        val third = assertNotNull(acquire(max = 2))
        assertEquals(3, third.seq)
        assertNull(acquire(max = 2))
        assertEquals(second.seq, 2)
    }

    @Test
    fun dropRemovesWholeMessageAndOtherOlderMessageSurvives() {
        window.remember("g-1", "m-1")
        window.remember("g-1", "m-2")
        val dropped = assertNotNull(acquire(max = 1))
        assertEquals("m-2", dropped.messageId)
        window.drop(dropped)
        val next = assertNotNull(acquire(max = 1))
        assertEquals("m-1", next.messageId)
        assertEquals(1, next.seq)
        assertNull(acquire(max = 1))
    }

    @Test
    fun dropThenRememberSameMessageStartsFresh() {
        window.remember("g-1", "m-1")
        val first = assertNotNull(acquire())
        window.drop(first)
        window.remember("g-1", "m-1")
        val again = assertNotNull(acquire())
        assertEquals(1, again.seq)
    }

    @Test
    fun rememberingSameMessageDoesNotResetItsReplyBudget() {
        window.remember("g-1", "m-1")
        assertNotNull(acquire(max = 2))
        window.remember("g-1", "m-1")
        val second = assertNotNull(acquire(max = 2))
        assertEquals(2, second.seq)
        assertNull(acquire(max = 2))
    }

    @Test
    fun concurrentAcquireNeverReusesASequence() {
        window.remember("g-1", "m-1")
        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val futures = (1..100).map {
                pool.submit<PassiveLease?> { start.await(); window.acquire("g-1", 1_000) }
            }
            start.countDown()
            val seqs = futures.mapNotNull { it.get()?.seq }.sorted()
            assertEquals((1..100).toList(), seqs)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun exposesGroupAdminAndC2cLimits() {
        assertEquals(5, QqOfficialPassiveWindow.GROUP_MAX_REPLIES)
        assertEquals(50, QqOfficialPassiveWindow.GROUP_ADMIN_MAX_REPLIES)
        assertEquals(4, QqOfficialPassiveWindow.C2C_MAX_REPLIES)
        assertEquals(5, QqOfficialPassiveWindow.groupMaxReplies(false))
        assertEquals(50, QqOfficialPassiveWindow.groupMaxReplies(true))
    }

    @Test
    fun clearDropsAllConversationsAndLeases() {
        window.remember("g-1", "m-1")
        window.remember("u-1", "m-2")
        assertNotNull(acquire("g-1"))
        assertEquals(2, window.trackedConversations())
        window.clear()
        assertEquals(0, window.trackedConversations())
        assertEquals(0, window.outstandingLeases())
        assertNull(acquire("g-1"))
        assertNull(acquire("u-1"))
    }
}
