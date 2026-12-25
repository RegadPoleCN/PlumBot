// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class UiEventDedupTest {
    @Test
    fun acquiredEntryIsDuplicateUntilTtlAndOtherBotIsIndependent() {
        val dedup = UiEventDedup(ttlMillis = 1_000L, maxEntries = 10)
        assertEquals(UiDedupeResult.ACQUIRED, dedup.tryBegin("bot-1", "ev-1", 100))
        assertEquals(UiDedupeResult.DUPLICATE, dedup.tryBegin("bot-1", "ev-1", 100))
        dedup.complete("bot-1", "ev-1")
        assertEquals(UiDedupeResult.DUPLICATE, dedup.tryBegin("bot-1", "ev-1", 500))
        assertEquals(UiDedupeResult.ACQUIRED, dedup.tryBegin("bot-2", "ev-1", 500))
        assertEquals(1, dedup.purgeExpired(1_100))
        assertEquals(UiDedupeResult.ACQUIRED, dedup.tryBegin("bot-1", "ev-1", 1_100))
    }

    @Test
    fun fullEvictsOldestCompletedOnlyAndReportsFullWhenAllInFlight() {
        val audit = mutableListOf<UiAuditRecord>()
        val dedup = UiEventDedup(ttlMillis = 10_000L, maxEntries = 2, audit = UiAudit({ audit += it }))
        assertEquals(UiDedupeResult.ACQUIRED, dedup.tryBegin("b", "a", 0))
        assertEquals(UiDedupeResult.ACQUIRED, dedup.tryBegin("b", "b", 0))
        assertEquals(UiDedupeResult.FULL, dedup.tryBegin("b", "c", 0))
        assertEquals(UiAuditCode.INTERACTION_DUPLICATE, audit.last().code)
        assertEquals(UiRejectionReason.DEDUPE_FULL, audit.last().reason)

        dedup.complete("b", "a")
        assertEquals(UiDedupeResult.ACQUIRED, dedup.tryBegin("b", "c", 0))
    }

    @Test
    fun concurrentFirstClaimHasExactlyOneWinner() {
        val dedup = UiEventDedup(ttlMillis = 10_000L, maxEntries = 1000)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (1..32).map {
                pool.submit<UiDedupeResult> {
                    start.await(5, TimeUnit.SECONDS)
                    dedup.tryBegin("bot-1", "same-event", 1)
                }
            }
            start.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == UiDedupeResult.ACQUIRED })
            assertEquals(31, results.count { it == UiDedupeResult.DUPLICATE })
            assertEquals(1, dedup.size())
        } finally {
            pool.shutdownNow()
        }
    }
}
