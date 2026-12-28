// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class QqOfficialSenderTest {

    private val noon = ZonedDateTime.of(2026, 1, 2, 12, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6, 7, 8, 9)

    private fun guard(config: QqOfficialConfig = apiConfig()) = QqOfficialProactiveGuard(config, nowMillis = { noon })

    private fun sender(
        api: FakeQqOfficialMessages,
        window: QqOfficialPassiveWindow = QqOfficialPassiveWindow(),
        guard: QqOfficialProactiveGuard = guard(),
        config: QqOfficialConfig = apiConfig(),
        keyboard: Boolean = false,
        warnings: MutableList<String> = mutableListOf(),
        groupMaxReplies: (String) -> Int = { QqOfficialPassiveWindow.GROUP_MAX_REPLIES }
    ): QqOfficialSender = QqOfficialSender(
        config = config,
        messages = api,
        passiveWindow = window,
        proactiveGuard = guard,
        keyboardEnabled = keyboard,
        retryPolicy = QqOfficialRetryPolicy(config, { }, { 0.5 }),
        onWarning = { warnings += it },
        groupMaxReplies = groupMaxReplies
    )

    private fun textPlanned(text: String = "hello") = PlannedMessage(
        listOf(AdapterBlock.Text(text, markdown = false)), emptyList(), text, plainTextOnly = true
    )

    private fun apiError(
        disposition: QqOfficialErrorDisposition,
        code: Int = 40054000,
        message: String = "boom",
        status: Int = 400,
        traceId: String? = "trace-1"
    ) = QqOfficialApiException(QqOfficialApiError(status, code, message, disposition, traceId))

    private fun prepare(uploadId: String, bytes: ByteArray): JsonObject = json(
        "{\"upload_id\":\"" + uploadId + "\",\"block_size\":\"" + bytes.size + "\",\"parts\":[{\"index\":0,\"presigned_url\":\"https://upload.example/p0\",\"block_size\":\"" + bytes.size + "\"}],\"upload_config\":{\"concurrency\":1}}")

    private fun happyLegacyApi(bytes: ByteArray = png): FakeQqOfficialMessages = FakeQqOfficialMessages().also {
        it.uploadPrepareResponse = prepare("up-1", bytes)
        it.mergeFilesResponse = json("{\"file_info\":\"file-info-1\",\"file_uuid\":\"fu-1\",\"ttl\":7200}")
    }

    private fun happyMarkdownApi(bytes: ByteArray = png): FakeQqOfficialMessages = FakeQqOfficialMessages().also {
        it.mediaImagePrepareResponse = json("{\"upload_id\":\"upload-1\",\"presigned_url\":\"https://upload.example/pre\",\"expires_in\":600}")
        it.putPresignedResponse = response(headers = mapOf("ETag" to listOf(QqOfficialMediaSupport.md5Hex(bytes))))
        it.mediaImageCompleteResponse = json("{\"image_id\":\"img-1\",\"url\":\"qqbot-media://image/v1/token-1\",\"ttl\":7776000}")
    }

    @Test
    fun passiveLeaseIsUsedFirstAndReleasedAfterSuccess() = runBlocking {
        val api = FakeQqOfficialMessages()
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val result = sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(result.accepted)
        assertEquals("m-1", result.rawMessageId)
        val body = api.groupSends.single().second
        assertEquals("msg-1", body.get("msg_id").asString)
        assertEquals(1, body.get("msg_seq").asInt)
        assertEquals("hello", body.get("content").asString)
        assertEquals(0, window.outstandingLeases())
    }

    @Test
    fun exhaustedPassiveLeaseFallsBackToActiveWithoutReusingSequence() = runBlocking {
        val api = FakeQqOfficialMessages()
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val sender = sender(api, window)
        repeat(6) { assertTrue(sender.sendText(ConversationKind.GROUP, "g-1", "hello").accepted) }
        assertEquals(6, api.groupSends.size)
        for (i in 0 until 5) {
            assertEquals("msg-1", api.groupSends[i].second.get("msg_id").asString)
            assertEquals(i + 1, api.groupSends[i].second.get("msg_seq").asInt)
        }
        assertFalse(api.groupSends[5].second.has("msg_id"))
        assertFalse(api.groupSends[5].second.has("msg_seq"))
        assertEquals(0, window.outstandingLeases())
    }

    @Test
    fun blockedActiveMessageFailsBeforeNetwork() = runBlocking {
        val api = FakeQqOfficialMessages()
        val g = guard()
        g.setGroupAllowed("g-1", false)
        val error = assertFailsWith<BotMessageSendException> {
            sender(api, guard = g).sendText(ConversationKind.GROUP, "g-1", "hello")
        }
        assertTrue(error.message.orEmpty().contains("主动消息被本地治理拦截：群已关闭主动消息"), error.message)
        assertTrue(api.groupSends.isEmpty())
    }

    @Test
    fun retryReusesTheSameBodyObjectAndSequence() = runBlocking {
        val api = FakeQqOfficialMessages()
        api.groupSendFailures += QqOfficialTransportException("net-1")
        api.groupSendFailures += QqOfficialTransportException("net-2")
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val result = sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(result.accepted)
        assertEquals("m-1", result.rawMessageId)
        assertEquals(3, api.groupSendAttempts.size)
        assertSame(api.groupSendAttempts[0].second, api.groupSendAttempts[1].second)
        assertSame(api.groupSendAttempts[0].second, api.groupSendAttempts[2].second)
        assertEquals(1, api.groupSendAttempts[0].second.get("msg_seq").asInt)
        assertEquals("msg-1", api.groupSendAttempts[0].second.get("msg_id").asString)
        assertEquals(1, api.groupSends.size)
        assertEquals(0, window.outstandingLeases())
    }

    @Test
    fun retryableApiFailureAfterExhaustionIsAcceptedButUncertain() = runBlocking {
        val api = FakeQqOfficialMessages()
        repeat(3) { api.groupSendFailures += apiError(QqOfficialErrorDisposition.RETRY, code = 50000001, status = 500) }
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val warnings = mutableListOf<String>()
        val result = sender(api, window, warnings = warnings).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(result.accepted)
        assertEquals(null, result.rawMessageId)
        assertEquals(3, api.groupSendAttempts.size)
        assertEquals(0, window.outstandingLeases())
        assertTrue(warnings.single().contains("消息发送结果不确定"))
        assertTrue(warnings.single().contains("disposition=RETRY"))
    }

    @Test
    fun transportFailureIsUncertainAndDoesNotLeakMessageText() = runBlocking {
        val api = FakeQqOfficialMessages()
        repeat(3) { api.groupSendFailures += QqOfficialTransportException("secret-connection-text") }
        val warnings = mutableListOf<String>()
        val result = sender(api, warnings = warnings).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(result.accepted)
        assertEquals(null, result.rawMessageId)
        assertTrue(warnings.single().contains("transport=QqOfficialTransportException"))
        assertFalse(warnings.single().contains("secret-connection-text"))
    }

    @Test
    fun duplicateIsAcceptedAndCommitsTheLease() = runBlocking {
        val api = FakeQqOfficialMessages()
        api.groupSendFailures += apiError(QqOfficialErrorDisposition.DUPLICATE, code = 40054005)
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val result = sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(result.accepted)
        assertEquals(null, result.rawMessageId)
        assertEquals(0, window.outstandingLeases())
        // 去重视为已送达：额度不退还，下一次拿到的 seq 继续递增。
        val next = sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(next.accepted)
        assertEquals(2, api.groupSends.last().second.get("msg_seq").asInt)
    }

    @Test
    fun passiveExpiredDropsLeaseAndResendsActiveOnce() = runBlocking {
        val api = FakeQqOfficialMessages()
        api.groupSendFailures += apiError(QqOfficialErrorDisposition.PASSIVE_EXPIRED, code = 40034005)
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val result = sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(result.accepted)
        assertEquals("m-1", result.rawMessageId)
        assertEquals(2, api.groupSendAttempts.size)
        assertEquals("msg-1", api.groupSendAttempts[0].second.get("msg_id").asString)
        assertFalse(api.groupSendAttempts[1].second.has("msg_id"))
        assertEquals(0, window.outstandingLeases())
        // drop 后旧消息的被动额度作废，后续 sendText 只能走主动路径。
        assertTrue(sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello").accepted)
        assertFalse(api.groupSendAttempts[2].second.has("msg_id"))
    }

    @Test
    fun permanentFailureRefundsQuotaButNeverRollsBackSequence() = runBlocking {
        val api = FakeQqOfficialMessages()
        api.groupSendFailures += apiError(QqOfficialErrorDisposition.PERMANENT)
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        assertFailsWith<BotMessageSendException> { sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello") }
        assertEquals(0, window.outstandingLeases())
        val next = sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello")
        assertTrue(next.accepted)
        val successful = api.groupSends.last().second
        assertEquals("msg-1", successful.get("msg_id").asString)
        assertEquals(2, successful.get("msg_seq").asInt)
    }

    @Test
    fun explicitFailureIsWrappedWithDispositionAndNoServerMessage() = runBlocking {
        val api = FakeQqOfficialMessages()
        api.groupSendFailures += apiError(
            QqOfficialErrorDisposition.PERMANENT, code = 40054001, message = "secret-server-detail", traceId = "tr-9"
        )
        val error = assertFailsWith<BotMessageSendException> { sender(api).sendText(ConversationKind.GROUP, "g-1", "hello") }
        val text = error.message.orEmpty()
        assertTrue(text.contains("disposition=PERMANENT"), text)
        assertTrue(text.contains("errCode=40054001"), text)
        assertTrue(text.contains("httpStatus=400"), text)
        assertTrue(text.contains("traceId=tr-9"), text)
        assertFalse(text.contains("secret-server-detail"), text)
    }

    @Test
    fun proactiveGroupDisabledDispositionUpdatesGuardState() = runBlocking {
        val api = FakeQqOfficialMessages()
        api.groupSendFailures += apiError(QqOfficialErrorDisposition.PROACTIVE_GROUP_DISABLED, code = 40034105)
        val g = guard()
        assertFailsWith<BotMessageSendException> { sender(api, guard = g).sendText(ConversationKind.GROUP, "g-1", "hello") }
        assertFailsWith<BotMessageSendException> { sender(api, guard = g).sendText(ConversationKind.GROUP, "g-1", "hello") }
        assertEquals(1, api.groupSendAttempts.size)
    }

    @Test
    fun interactionReplyUsesEventIdAndNeverTouchesPassiveWindow() = runBlocking {
        val api = FakeQqOfficialMessages()
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val result = sender(api, window).sendInteraction(ConversationKind.GROUP, "g-1", "evt-1", textPlanned())
        assertTrue(result.accepted)
        val body = api.groupSends.single().second
        assertEquals("evt-1", body.get("event_id").asString)
        assertFalse(body.has("msg_id"))
        assertFalse(body.has("msg_seq"))
        assertEquals(0, window.outstandingLeases())
        assertTrue(sender(api, window).sendText(ConversationKind.GROUP, "g-1", "hello").accepted)
        assertEquals(1, api.groupSends.last().second.get("msg_seq").asInt)
    }

    @Test
    fun legacyImageAndTextAreSplitInBlockOrder() = runBlocking {
        val api = happyLegacyApi()
        val message = PlannedMessage(
            listOf(AdapterBlock.Text("前文", false), AdapterBlock.Image(AdapterImage.Bytes(png), "图"), AdapterBlock.Text("后文", false)),
            emptyList(), "fallback", plainTextOnly = true
        )
        val result = sender(api).sendPlanned(ConversationKind.GROUP, "g-1", message)
        assertTrue(result.accepted)
        assertEquals("m-1", result.rawMessageId)
        assertEquals(2, api.groupSends.size)
        assertEquals(7, api.groupSends[0].second.get("msg_type").asInt)
        assertEquals("file-info-1", api.groupSends[0].second.getAsJsonObject("media").get("file_info").asString)
        assertEquals(0, api.groupSends[1].second.get("msg_type").asInt)
        assertEquals("前文\n后文", api.groupSends[1].second.get("content").asString)
    }

    @Test
    fun legacySplitKeepsLastMessageIdWhenFinalResponseHasNoId() = runBlocking {
        val api = happyLegacyApi()
        api.groupResponseQueue += json("{\"id\":\"media-msg-1\"}")
        api.groupResponseQueue += null
        val message = PlannedMessage(
            listOf(AdapterBlock.Image(AdapterImage.Bytes(png), null), AdapterBlock.Text("后文", false)),
            emptyList(), "fallback", plainTextOnly = true
        )
        val result = sender(api).sendPlanned(ConversationKind.GROUP, "g-1", message)
        assertTrue(result.accepted)
        assertEquals("media-msg-1", result.rawMessageId)
        assertEquals(2, api.groupSends.size)
    }

    @Test
    fun imageUploadFailureIsTypedAndDoesNotSend() = runBlocking {
        val api = FakeQqOfficialMessages()
        val message = PlannedMessage(
            listOf(AdapterBlock.Image(AdapterImage.Bytes(png), null), AdapterBlock.Text("x", false)),
            emptyList(), "fallback", plainTextOnly = true
        )
        val error = assertFailsWith<BotMessageSendException> { sender(api).sendPlanned(ConversationKind.GROUP, "g-1", message) }
        assertTrue(error.message.orEmpty().startsWith("QQ 图片上传失败："), error.message)
        assertTrue(api.groupSends.isEmpty())
    }

    @Test
    fun sendImageUploadsAndSendsMediaMessage() = runBlocking {
        val api = happyLegacyApi()
        val result = sender(api).sendImage(ConversationKind.GROUP, "g-1", AdapterImage.Bytes(png))
        assertTrue(result.accepted)
        assertEquals("m-1", result.rawMessageId)
        val body = api.groupSends.single().second
        assertEquals(7, body.get("msg_type").asInt)
        assertEquals("file-info-1", body.getAsJsonObject("media").get("file_info").asString)
    }

    @Test
    fun sendMarkdownKeepsContentVerbatim() = runBlocking {
        val api = FakeQqOfficialMessages()
        val result = sender(api).sendMarkdown(ConversationKind.GROUP, "g-1", "**bold**")
        assertTrue(result.accepted)
        val body = api.groupSends.single().second
        assertEquals(2, body.get("msg_type").asInt)
        assertEquals("**bold**", body.getAsJsonObject("markdown").get("content").asString)
    }

    @Test
    fun channelSessionsAreRejectedBeforeAnythingHappens() = runBlocking {
        val api = FakeQqOfficialMessages()
        assertFailsWith<BotMessageSendException> { sender(api).sendText(ConversationKind.CHANNEL, "c-1", "hello") }
        assertTrue(api.groupSends.isEmpty() && api.userSends.isEmpty())
    }

    @Test
    fun directionAUsesOneMarkdownMessageAndOneLease() = runBlocking {
        val api = happyMarkdownApi()
        val window = QqOfficialPassiveWindow()
        window.remember("g-1", "msg-1")
        val config = apiConfig().copy(keyboardEnabled = true)
        val message = PlannedMessage(
            listOf(AdapterBlock.Text("看图", true), AdapterBlock.Image(AdapterImage.Bytes(png), "示例图")),
            listOf(AdapterActionRow(listOf(AdapterAction.Link("打开", "https://example.com")))),
            "fallback", plainTextOnly = false
        )
        val result = sender(api, window, config = config, keyboard = true).sendPlanned(ConversationKind.GROUP, "g-1", message)
        assertTrue(result.accepted)
        val body = api.groupSends.single().second
        assertEquals(2, body.get("msg_type").asInt)
        val content = body.getAsJsonObject("markdown").get("content").asString
        assertTrue(content.contains("qqbot-media://image/v1/token-1"), content)
        assertTrue(content.contains("![示例图]"), content)
        assertTrue(body.has("keyboard"))
        assertEquals("msg-1", body.get("msg_id").asString)
        assertEquals(1, body.get("msg_seq").asInt)
        assertEquals(1, api.mediaImagePrepares.size)
        assertEquals(0, api.groupUploadPrepares.size)
        assertEquals(0, window.outstandingLeases())
    }

    @Test
    fun directionAUploadFailureFallsBackToLegacySplitWithoutMixing() = runBlocking {
        val api = happyLegacyApi()
        api.mediaImagePrepareFailures += RuntimeException("upload down")
        val config = apiConfig().copy(keyboardEnabled = true)
        val warnings = mutableListOf<String>()
        val message = PlannedMessage(
            listOf(AdapterBlock.Text("看图", true), AdapterBlock.Image(AdapterImage.Bytes(png), "示例图")),
            listOf(AdapterActionRow(listOf(AdapterAction.Link("打开", "https://example.com")))),
            "fallback", plainTextOnly = false
        )
        val result = sender(api, config = config, keyboard = true, warnings = warnings).sendPlanned(ConversationKind.GROUP, "g-1", message)
        assertTrue(result.accepted)
        assertEquals(2, api.groupSends.size)
        assertEquals(7, api.groupSends[0].second.get("msg_type").asInt)
        assertTrue(api.groupSends[1].second.get("msg_type").asInt == 2)
        assertTrue(api.groupSends.none { it.second.toString().contains("qqbot-media://") })
        assertEquals(0, api.mediaImageCompletes.size)
        assertTrue(warnings.any { it.contains("整条回退旧发送路径") })
    }
}
