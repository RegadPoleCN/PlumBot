// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialPassiveWindowTest {

    private var now = 1_000L
    private val window = QqOfficialPassiveWindow(clock = { now }, ttlMillis = 1_000L)

    @Test
    fun groupMessageCanBeAnsweredFiveTimesThenFallsBackToActive() {
        window.remember("g-1", "m-1", 5)
        val seqs = (1..5).map { (window.next("g-1") as QqOfficialReplyTarget.PassiveMessage).seq }
        assertEquals(listOf(1, 2, 3, 4, 5), seqs)
        assertNull(window.next("g-1"))
    }

    @Test
    fun c2cMessageHasFourReplyBudget() {
        window.remember("u-1", "m-1", 4)
        repeat(4) { window.next("u-1") }
        assertNull(window.next("u-1"))
    }

    @Test
    fun expiredMessageIsNotUsed() {
        window.remember("g-1", "m-1", 5)
        now += 1_001L
        assertNull(window.next("g-1"))
        assertEquals(0, window.trackedConversations())
    }

    @Test
    fun latestRememberedMessageWinsButOlderOneRemainsUsable() {
        window.remember("g-1", "m-1", 1)
        window.remember("g-1", "m-2", 1)
        assertEquals("m-2", (window.next("g-1") as QqOfficialReplyTarget.PassiveMessage).messageId)
        assertEquals("m-1", (window.next("g-1") as QqOfficialReplyTarget.PassiveMessage).messageId)
        assertNull(window.next("g-1"))
    }

    @Test
    fun rememberingSameMessageDoesNotResetItsReplyBudget() {
        window.remember("g-1", "m-1", 2)
        window.next("g-1")
        window.remember("g-1", "m-1", 2)
        val second = window.next("g-1") as QqOfficialReplyTarget.PassiveMessage
        assertEquals(2, second.seq)
        assertNull(window.next("g-1"))
    }

    @Test
    fun clearDropsAllConversations() {
        window.remember("g-1", "m-1", 5)
        window.remember("u-1", "m-2", 4)
        assertEquals(2, window.trackedConversations())
        window.clear()
        assertTrue(window.trackedConversations() == 0)
        assertNull(window.next("g-1"))
    }
}
