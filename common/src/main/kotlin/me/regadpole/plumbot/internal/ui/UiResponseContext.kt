// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiInteractionClosedException
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.ConversationRef
import me.regadpole.plumbot.api.bot.ui.InteractionContext
import me.regadpole.plumbot.api.bot.ui.SendResult
import me.regadpole.plumbot.api.bot.ui.UiMessage
import java.util.concurrent.atomic.AtomicReference

/** Observable lifecycle of one response context (§8.4). */
internal enum class UiResponseState { OPEN, RESPONDED, CLOSED }

/**
 * The single response context created for one inbound interaction.
 *
 * - respond() may succeed at most once per context. The very first attempt consumes the
 *   context even when delivery fails: the context becomes CLOSED and no retry is possible.
 * - followUp() is allowed only after a successful respond (RESPONDED) and may be called
 *   multiple times while the context remains valid.
 * - A per-context Mutex serializes respond/followUp, so sequential awaits keep their order;
 *   different contexts do not share a lock.
 * - Expiry, plugin disable/reload or bot stop closes the context permanently.
 */
internal class UiResponseContext(
    val target: ConversationRef,
    val actor: ActorRef,
    val eventId: String,
    val expiresAt: Long,
    private val now: () -> Long,
    private val isValid: () -> Boolean,
    private val sendRespond: suspend (UiMessage) -> SendResult,
    private val sendFollowUp: suspend (UiMessage) -> SendResult
) : InteractionContext {

    private enum class Phase { OPEN, IN_FLIGHT, RESPONDED, CLOSED }

    private val phase = AtomicReference(Phase.OPEN)
    private val mutex = Mutex()

    val state: UiResponseState
        get() = when (phase.get()) {
            Phase.OPEN, Phase.IN_FLIGHT -> UiResponseState.OPEN
            Phase.RESPONDED -> UiResponseState.RESPONDED
            Phase.CLOSED -> UiResponseState.CLOSED
        }

    val isClosed: Boolean get() = phase.get() == Phase.CLOSED

    /** Plugin disable/reload, bot stop or explicit cancellation closes this context. */
    fun close() {
        phase.set(Phase.CLOSED)
    }

    override suspend fun respond(message: UiMessage): SendResult {
        mutex.lock()
        try {
            val current = phase.get()
            if (current == Phase.CLOSED) throw UiInteractionClosedException()
            if (current == Phase.RESPONDED) throw UiInteractionClosedException("交互上下文已响应，不能再次 respond")
            if (current == Phase.IN_FLIGHT) throw UiInteractionClosedException("交互上下文正在处理响应")
            if (!usableLocked()) throw UiInteractionClosedException("交互上下文已过期或失效")
            if (!phase.compareAndSet(Phase.OPEN, Phase.IN_FLIGHT)) throw UiInteractionClosedException()

            try {
                val result = sendRespond(message)
                // A concurrent close() wins; otherwise this is the successful first response.
                phase.compareAndSet(Phase.IN_FLIGHT, Phase.RESPONDED)
                return result
            } catch (t: Throwable) {
                phase.set(Phase.CLOSED)
                throw t
            }
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun followUp(message: UiMessage): SendResult {
        mutex.lock()
        try {
            val current = phase.get()
            if (current == Phase.CLOSED) throw UiInteractionClosedException()
            if (current != Phase.RESPONDED) throw UiInteractionClosedException("交互上下文尚未成功响应，不能 followUp")
            if (!usableLocked()) throw UiInteractionClosedException("交互上下文已过期或失效")
            try {
                return sendFollowUp(message)
            } catch (e: UiInteractionClosedException) {
                // The platform explicitly closed the context.
                phase.set(Phase.CLOSED)
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A normal send failure does not close an already RESPONDED context.
                throw e
            }
        } finally {
            mutex.unlock()
        }
    }

    private fun usableLocked(): Boolean {
        if (now() >= expiresAt) {
            phase.set(Phase.CLOSED)
            return false
        }
        val stillValid = try {
            isValid()
        } catch (_: Throwable) {
            false
        }
        if (!stillValid) {
            phase.set(Phase.CLOSED)
            return false
        }
        return true
    }
}
