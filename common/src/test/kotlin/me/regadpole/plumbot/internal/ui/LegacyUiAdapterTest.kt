// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import me.regadpole.plumbot.bot.ui.spi.UiConversationHandle
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakePlatformContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacyUiAdapterTest {

    private class RecordingBot(context: FakePlatformContext) : FakeBot(context) {
        val primitiveCalls = mutableListOf<String>()
        var sendMsgCalls = 0
        var adapterSendCalls = 0

        override fun sendMsg(isGroup: Boolean, targetId: String, message: String?, isPic: Boolean) {
            sendMsgCalls++
            super.sendMsg(isGroup, targetId, message, isPic)
        }

        override suspend fun send(target: UiConversationHandle, message: PlannedMessage): AdapterSendResult {
            adapterSendCalls++
            return super.send(target, message)
        }

        override fun sendGroupMsg(targetId: String, message: String) {
            primitiveCalls += "group|" + targetId + "|" + message
            super.sendGroupMsg(targetId, message)
        }

        override fun sendUserMsg(targetId: String, message: String) {
            primitiveCalls += "user|" + targetId + "|" + message
            super.sendUserMsg(targetId, message)
        }
    }

    private fun handle(kind: ConversationKind): UiConversationHandle {
        val rawId = if (kind == ConversationKind.DIRECT) "u-1" else "g-1"
        val ref = ConversationRefImpl("bot-1", kind, rawId)
        return UiConversationHandle(ref, kind, rawId, "bot-1")
    }

    private fun plain(vararg texts: String): PlannedMessage = PlannedMessage(
        blocks = texts.map { AdapterBlock.Text(it, false) },
        actions = emptyList(),
        fallbackText = texts.joinToString("\n"),
        plainTextOnly = true
    )

    @Test
    fun legacy_capabilities_report_text_only() {
        val caps = LegacyUiAdapter.capabilitiesFor()
        assertTrue(caps.text)
        assertFalse(caps.title)
        assertFalse(caps.fields)
        assertFalse(caps.images)
        assertFalse(caps.divider)
        assertFalse(caps.linkButtons)
        assertFalse(caps.submitButtons)
        assertFalse(caps.runCommandButtons)
        assertFalse(caps.edit)
        assertFalse(caps.delete)
        assertFalse(caps.ephemeral)
        assertEquals(UiLimits(), caps.limits)
    }

    @Test
    fun legacy_send_joins_text_blocks_and_uses_raw_group_primitive() = runBlocking {
        val bot = RecordingBot(FakePlatformContext())
        val result = LegacyUiAdapter(bot).send(handle(ConversationKind.GROUP), plain("a", "b"))

        assertTrue(result.accepted)
        assertNull(result.rawMessageId)
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        assertEquals(listOf("group|g-1|a\nb"), bot.primitiveCalls)
        assertEquals(0, bot.sendMsgCalls)
    }

    @Test
    fun legacy_send_uses_user_primitive_for_direct_conversations() = runBlocking {
        val bot = RecordingBot(FakePlatformContext())
        val result = LegacyUiAdapter(bot).send(handle(ConversationKind.DIRECT), plain("hi"))

        assertTrue(result.accepted)
        assertEquals(listOf("user|u-1|hi"), bot.primitiveCalls)
        assertEquals(0, bot.sendMsgCalls)
    }

    @Test
    fun legacy_adapter_rejects_non_text_blocks() = runBlocking {
        val bot = RecordingBot(FakePlatformContext())
        val message = PlannedMessage(
            blocks = listOf(AdapterBlock.Fields(listOf("a" to "b"))),
            actions = emptyList(),
            fallbackText = "",
            plainTextOnly = false
        )
        val ex = assertFailsWith<UiUnsupportedException> {
            LegacyUiAdapter(bot).send(handle(ConversationKind.GROUP), message)
        }
        assertEquals("text", ex.capability)
        assertTrue(bot.primitiveCalls.isEmpty())
    }

    @Test
    fun legacy_adapter_rejects_actions() = runBlocking {
        val bot = RecordingBot(FakePlatformContext())
        val message = PlannedMessage(
            blocks = listOf(AdapterBlock.Text("x", false)),
            actions = listOf(AdapterActionRow(listOf(AdapterAction.Link("open", "https://example.com")))),
            fallbackText = "x",
            plainTextOnly = false
        )
        assertFailsWith<UiUnsupportedException> { LegacyUiAdapter(bot).send(handle(ConversationKind.GROUP), message) }
        assertTrue(bot.primitiveCalls.isEmpty())
    }

    @Test
    fun old_sendMsg_is_terminal_and_does_not_call_spi_send() {
        val bot = RecordingBot(FakePlatformContext())
        bot.sendMsg(true, "g-1", "&ahello", false)

        assertEquals(1, bot.sendMsgCalls)
        assertEquals(0, bot.adapterSendCalls)
        assertEquals(listOf("group|g-1|hello"), bot.primitiveCalls)
    }

    @Test
    fun abstract_bot_adapter_send_uses_legacy_adapter_without_recursion() = runBlocking {
        val bot = RecordingBot(FakePlatformContext())
        val result = bot.send(handle(ConversationKind.GROUP), plain("from-ui"))

        assertTrue(result.accepted)
        assertEquals(1, bot.adapterSendCalls)
        assertEquals(0, bot.sendMsgCalls)
        assertEquals(listOf("group|g-1|from-ui"), bot.primitiveCalls)
    }
}
