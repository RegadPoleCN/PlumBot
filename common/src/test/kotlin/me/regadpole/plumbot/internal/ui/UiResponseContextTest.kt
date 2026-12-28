// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.UiInteractionClosedException
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.SendResult
import me.regadpole.plumbot.api.bot.ui.UiMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UiResponseContextTest {
    private val message = UiMessage(title = "hello")

    private fun ok(): SendResult = SendResult(DeliveryMode.NATIVE, null)

    private fun context(
        expiresAt: Long = 10_000L,
        now: () -> Long = { 0L },
        valid: () -> Boolean = { true },
        respond: suspend (UiMessage) -> SendResult = { ok() },
        followUp: suspend (UiMessage) -> SendResult = { ok() }
    ) = UiResponseContext(
        target = ConversationRefImpl("bot-1", ConversationKind.GROUP, "group-1"),
        actor = ActorRefImpl("bot-1", "user-1"),
        eventId = "evt-1",
        expiresAt = expiresAt,
        now = now,
        isValid = valid,
        sendRespond = respond,
        sendFollowUp = followUp
    )

    @Test
    fun firstRespondSucceedsThenSecondRespondIsClosedAndFollowUpIsAllowed() = runBlocking {
        var responds = 0
        var follows = 0
        val ctx = context(respond = { responds++; ok() }, followUp = { follows++; ok() })
        ctx.respond(message)
        assertEquals(UiResponseState.RESPONDED, ctx.state)
        assertFailsWith<UiInteractionClosedException> { ctx.respond(message) }
        ctx.followUp(message)
        ctx.followUp(message)
        assertEquals(1, responds)
        assertEquals(2, follows)
    }

    @Test
    fun firstRespondFailureConsumesTheOnlyAttemptAndCloses() = runBlocking {
        var responds = 0
        val ctx = context(respond = { responds++; throw BotMessageSendException("boom") })
        assertFailsWith<BotMessageSendException> { ctx.respond(message) }
        assertEquals(UiResponseState.CLOSED, ctx.state)
        assertFailsWith<UiInteractionClosedException> { ctx.respond(message) }
        assertFailsWith<UiInteractionClosedException> { ctx.followUp(message) }
        assertEquals(1, responds)
    }

    @Test
    fun followUpBeforeFirstRespondThrowsAndLeavesContextUsable() = runBlocking {
        val ctx = context()
        assertFailsWith<UiInteractionClosedException> { ctx.followUp(message) }
        assertEquals(UiResponseState.OPEN, ctx.state)
        ctx.respond(message)
        assertEquals(UiResponseState.RESPONDED, ctx.state)
    }

    @Test
    fun expiryIsCheckedOnEveryCallAndClosesTheContext() = runBlocking {
        var clock = 100L
        var sent = 0
        val ctx = context(expiresAt = 100L, now = { clock }, respond = { sent++; ok() })
        assertFailsWith<UiInteractionClosedException> { ctx.respond(message) }
        assertEquals(UiResponseState.CLOSED, ctx.state)
        assertEquals(0, sent)
    }

    @Test
    fun invalidIsValidClosesAndInvalidTrueStillAllows() = runBlocking {
        var valid = false
        var sent = 0
        val ctx = context(valid = { valid }, respond = { sent++; ok() })
        assertFailsWith<UiInteractionClosedException> { ctx.respond(message) }
        assertEquals(UiResponseState.CLOSED, ctx.state)

        val ctx2 = context(valid = { true }, respond = { sent++; ok() })
        ctx2.respond(message)
        assertEquals(1, sent)
    }

    @Test
    fun followUpFailureDoesNotCloseARespondedContext() = runBlocking {
        var attempts = 0
        val ctx = context(followUp = {
            attempts++
            if (attempts == 1) throw BotMessageSendException("temporary")
            ok()
        })
        ctx.respond(message)
        assertFailsWith<BotMessageSendException> { ctx.followUp(message) }
        assertEquals(UiResponseState.RESPONDED, ctx.state)
        ctx.followUp(message)
        assertEquals(2, attempts)
    }

    @Test
    fun concurrentRespondHasExactlyOneWinner() = runBlocking {
        var sends = 0
        val ctx = context(respond = { delay(30); sends++; ok() })
        val results = (1..2).map { async { runCatching { ctx.respond(message) } } }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, results.count { it.exceptionOrNull() is UiInteractionClosedException })
        assertEquals(1, sends)
        assertEquals(UiResponseState.RESPONDED, ctx.state)
    }

    @Test
    fun concurrentCloseDuringInFlightWins() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val ctx = context(respond = {
            entered.complete(Unit)
            gate.await()
            ok()
        })
        val job = launch { runCatching { ctx.respond(message) } }
        entered.await()
        ctx.close()
        gate.complete(Unit)
        job.join()
        assertEquals(UiResponseState.CLOSED, ctx.state)
        assertTrue(ctx.isClosed)
        assertFalse(ctx.state == UiResponseState.RESPONDED)
    }

    @Test
    fun closedContextRejectsBothCalls() = runBlocking {
        val ctx = context()
        ctx.close()
        assertFailsWith<UiInteractionClosedException> { ctx.respond(message) }
        assertFailsWith<UiInteractionClosedException> { ctx.followUp(message) }
    }
}
