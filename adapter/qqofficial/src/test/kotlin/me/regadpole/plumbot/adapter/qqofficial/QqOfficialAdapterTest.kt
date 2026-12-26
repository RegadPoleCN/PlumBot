// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.ui.ConversationKind
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QqOfficialAdapterTest {

    private val context = fakePlatformContext()

    private fun adapter(
        messages: FakeQqOfficialMessages = FakeQqOfficialMessages(),
        keyboardEnabled: Boolean = false,
        config: QqOfficialConfig = apiConfig()
    ) = QqOfficialAdapter(
        context = context,
        config = config,
        messages = messages,
        gatewayLoop = FakeQqOfficialGatewayLoop(),
        keyboardEnabled = keyboardEnabled
    )

    private fun textMessage() = PlannedMessage(
        listOf(AdapterBlock.Text("hello", markdown = false)),
        emptyList(),
        "hello",
        plainTextOnly = true
    )

    @Test
    fun capabilitiesExposeEnabledImagesAndConfiguredLimits() {
        val capabilities = adapter(keyboardEnabled = false).reportedCapabilities()
        assertTrue(capabilities.title)
        assertTrue(capabilities.text)
        assertTrue(capabilities.fields)
        assertTrue(capabilities.images)
        assertFalse(capabilities.linkButtons)
        assertFalse(capabilities.submitButtons)
        assertFalse(capabilities.runCommandButtons)
        assertEquals(10, capabilities.limits.maxButtonLabelLength)
        assertEquals(apiConfig().imageMaxBytes.toLong(), capabilities.limits.maxImageBytes)
    }

    @Test
    fun disablingImagesHidesTheImageCapability() {
        val capabilities = QqOfficialAdapter(
            context = context,
            config = apiConfig().copy(imagesEnabled = false),
            messages = FakeQqOfficialMessages(),
            gatewayLoop = FakeQqOfficialGatewayLoop(),
            keyboardEnabled = false
        ).reportedCapabilities()
        assertFalse(capabilities.images)
    }

    @Test
    fun keyboardCapabilitiesFollowConfiguration() {
        val capabilities = adapter(keyboardEnabled = true).reportedCapabilities()
        assertTrue(capabilities.linkButtons)
        assertTrue(capabilities.submitButtons)
        assertTrue(capabilities.runCommandButtons)
    }

    @Test
    fun activeGroupMessageCarriesNoReplyReferenceAndReturnsMessageId() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val result = adapter(messages).sendTo(ConversationKind.GROUP, "g-1", textMessage())
        val (target, body) = messages.groupSends.single()
        assertEquals("g-1", target)
        assertEquals("hello", body.get("content").asString)
        assertFalse(body.has("msg_id"))
        assertTrue(result.accepted)
        assertEquals("m-1", result.rawMessageId)
    }

    @Test
    fun directMessageUsesC2cEndpoint() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val result = adapter(messages).sendTo(ConversationKind.DIRECT, "u-1", textMessage())
        assertEquals("u-1", messages.userSends.single().first)
        assertEquals("u-1", result.rawMessageId)
    }

    @Test
    fun channelSessionsAreRejectedExplicitly() = runBlocking {
        val messages = FakeQqOfficialMessages()
        assertFailsWith<BotMessageSendException> {
            adapter(messages).sendTo(ConversationKind.CHANNEL, "c-1", textMessage())
        }
        assertTrue(messages.groupSends.isEmpty() && messages.userSends.isEmpty())
    }

    @Test
    fun platformFailureIsWrappedButTypedSendFailureIsPropagated() = runBlocking {
        val wrapped = FakeQqOfficialMessages().apply { sendFailure = IllegalStateException("boom") }
        val first = assertFailsWith<BotMessageSendException> {
            adapter(wrapped).sendTo(ConversationKind.GROUP, "g-1", textMessage())
        }
        assertTrue(first.message.orEmpty().contains("error=IllegalStateException"))
        assertFalse(first.message.orEmpty().contains("boom"))

        val typed = BotMessageSendException("typed")
        val second = FakeQqOfficialMessages().apply { sendFailure = typed }
        val propagated = assertFailsWith<BotMessageSendException> {
            adapter(second).sendTo(ConversationKind.GROUP, "g-1", textMessage())
        }
        assertTrue(propagated === typed)
    }

    @Test
    fun groupNameFallsBackToRawIdWhenLookupFails() {
        val messages = FakeQqOfficialMessages().apply {
            groupInfo = json("""{"group_name":"测试群"}""")
        }
        assertEquals("测试群", adapter(messages, config = apiConfig().copy(groupInfoEnabled = true)).groupNameFuture("g-1").get(2, TimeUnit.SECONDS))

        val missing = FakeQqOfficialMessages().apply { groupInfo = null }
        assertEquals("g-1", adapter(missing, config = apiConfig().copy(groupInfoEnabled = true)).groupNameFuture("g-1").get(2, TimeUnit.SECONDS))
    }
}
