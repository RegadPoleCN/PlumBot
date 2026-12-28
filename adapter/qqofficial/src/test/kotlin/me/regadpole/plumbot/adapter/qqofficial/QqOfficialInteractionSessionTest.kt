// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class QqOfficialInteractionSessionTest {

    private fun textMessage() = PlannedMessage(
        listOf(AdapterBlock.Text("好的", markdown = false)),
        emptyList(),
        "好的",
        plainTextOnly = true
    )

    private fun sender(messages: FakeQqOfficialMessages, keyboardEnabled: Boolean): QqOfficialSender {
        val config = apiConfig()
        return QqOfficialSender(
            config = config,
            messages = messages,
            passiveWindow = QqOfficialPassiveWindow(),
            proactiveGuard = QqOfficialProactiveGuard(config),
            keyboardEnabled = keyboardEnabled
        )
    }

    private fun session(
        messages: FakeQqOfficialMessages = FakeQqOfficialMessages(),
        kind: ConversationKind = ConversationKind.GROUP,
        rawConversationId: String = "g-1",
        keyboardEnabled: Boolean = false
    ) = QqOfficialInteractionSession(
        messages, "i-1", kind, rawConversationId, "evt-1", keyboardEnabled,
        sender(messages, keyboardEnabled)
    )

    @Test
    fun deferAcknowledgesExactlyOnce() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val session = session(messages)
        session.defer()
        session.defer()
        assertEquals(listOf("i-1" to 0), messages.acks)
    }

    @Test
    fun rejectAcknowledgesFailureOnceAndIsBestEffort() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val session = session(messages)
        session.reject()
        session.reject()
        assertEquals(listOf("i-1" to 1), messages.acks)

        val failing = FakeQqOfficialMessages().apply { ackFailure = IllegalStateException("ack down") }
        session(failing).reject()
        assertTrue(failing.acks.isEmpty())
    }

    @Test
    fun respondSendsPassiveEventMessageAndReturnsMessageId() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val result = session(messages).respond(textMessage())
        assertEquals(listOf("i-1" to 0), messages.acks)
        assertEquals(1, messages.groupSends.size)
        val (target, body) = messages.groupSends.single()
        assertEquals("g-1", target)
        assertEquals("evt-1", body.get("event_id").asString)
        assertEquals(0, body.get("msg_type").asInt)
        assertTrue(result.accepted)
        assertEquals("m-1", result.rawMessageId)
    }

    @Test
    fun followUpAlsoUsesEventIdAndDoesNotReAck() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val session = session(messages)
        session.defer()
        session.followUp(textMessage())
        assertEquals(listOf("i-1" to 0), messages.acks)
        assertEquals("evt-1", messages.groupSends.single().second.get("event_id").asString)
    }

    @Test
    fun directInteractionUsesC2cEndpoint() = runBlocking {
        val messages = FakeQqOfficialMessages()
        session(messages, kind = ConversationKind.DIRECT, rawConversationId = "u-1").respond(textMessage())
        assertTrue(messages.groupSends.isEmpty())
        assertEquals("u-1", messages.userSends.single().first)
    }

    @Test
    fun deferFailureIsWrappedAsSendException() = runBlocking {
        val messages = FakeQqOfficialMessages().apply { ackFailure = IllegalStateException("ack down") }
        assertFailsWith<BotMessageSendException> { session(messages).defer() }
    }

    @Test
    fun channelInteractionFailsWithoutSilentFallback() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val failure = assertFailsWith<BotMessageSendException> {
            session(messages, kind = ConversationKind.CHANNEL).respond(textMessage())
        }
        assertTrue(failure.message.orEmpty().contains("频道"))
        assertTrue(messages.groupSends.isEmpty() && messages.userSends.isEmpty())
    }

    @Test
    fun callbackWithoutKeyboardPermissionFailsAfterAck() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val message = PlannedMessage(
            listOf(AdapterBlock.Text("选一个", markdown = false)),
            listOf(AdapterActionRow(listOf(AdapterAction.Callback("确认", "token")))),
            "选一个",
            plainTextOnly = false
        )
        assertFailsWith<me.regadpole.plumbot.api.exception.UiUnsupportedException> {
            session(messages, keyboardEnabled = false).respond(message)
        }
        assertEquals(listOf("i-1" to 0), messages.acks)
        assertTrue(messages.groupSends.isEmpty())
    }
}
