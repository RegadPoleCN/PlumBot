// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.BotCapability
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialAdapterTest {

    private val context = fakePlatformContext()

    companion object {
        /** 2026-12-25 12:00:00 Asia/Shanghai；主动治理使用固定时钟，测试不受运行时刻或宿主机时区影响。 */
        private const val FIXED_NOON_MILLIS = 1_798_171_200_000L
    }

    private fun adapter(
        messages: FakeQqOfficialMessages = FakeQqOfficialMessages(),
        keyboardEnabled: Boolean = false,
        config: QqOfficialConfig = apiConfig(),
        platformContext: PlatformContext = context
    ) = QqOfficialAdapter(
        context = platformContext,
        config = config,
        messages = messages,
        gatewayLoop = FakeQqOfficialGatewayLoop(),
        keyboardEnabled = keyboardEnabled,
        proactiveGuard = QqOfficialProactiveGuard(config, nowMillis = { FIXED_NOON_MILLIS })
    )

    private fun textMessage() = PlannedMessage(
        listOf(AdapterBlock.Text("hello", markdown = false)),
        emptyList(),
        "hello",
        plainTextOnly = true
    )

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6, 7, 8, 9)

    /** 合成成功响应，不访问网络；块大小与测试 PNG 一致，单块即可完成媒体上传。 */
    private fun prepareLegacyUpload(messages: FakeQqOfficialMessages) {
        messages.uploadPrepareResponse = json(
            """{"upload_id":"up-1","block_size":"${png.size}","parts":[{"index":0,"presigned_url":"https://upload.example/p0","block_size":"${png.size}"}],"upload_config":{"concurrency":1}}"""
        )
        messages.mergeFilesResponse = json("""{"file_info":"file-info-1","file_uuid":"fu-1","ttl":7200}""")
    }

    private fun prepareMarkdownUpload(messages: FakeQqOfficialMessages) {
        messages.mediaImagePrepareResponse = json(
            """{"upload_id":"upload-1","presigned_url":"https://upload.example/pre","expires_in":600}"""
        )
        messages.putPresignedResponse = response(
            headers = mapOf("ETag" to listOf(QqOfficialMediaSupport.md5Hex(png)))
        )
        messages.mediaImageCompleteResponse = json(
            """{"image_id":"img-1","url":"qqbot-media://image/v1/token-1","ttl":7776000}"""
        )
    }

    private fun imageAndActionsMessage() = PlannedMessage(
        listOf(
            AdapterBlock.Text("看图", markdown = true),
            AdapterBlock.Image(AdapterImage.Bytes(png), "示例图")
        ),
        listOf(AdapterActionRow(listOf(AdapterAction.Callback("点我", "grant-token")))),
        "看图",
        plainTextOnly = false
    )

    private fun imageOnlyMessage() = PlannedMessage(
        listOf(
            AdapterBlock.Text("看图", markdown = true),
            AdapterBlock.Image(AdapterImage.Bytes(png), "示例图")
        ),
        emptyList(),
        "看图",
        plainTextOnly = false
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

    @Test
    fun metadataAdvertisesOptionalCapabilitiesOnlyForTheRunningConfiguration() {
        val minimal = adapter(config = apiConfig().copy(imagesEnabled = false, memberQueryEnabled = false)).metadata
        assertFalse(BotCapability.IMAGE_SEND in minimal.capabilities)
        assertFalse(BotCapability.GROUP_MEMBER_QUERY in minimal.capabilities)
        assertFalse(BotCapability.GROUP_MEMBER_CHECK in minimal.capabilities)

        val enabled = adapter(config = apiConfig().copy(imagesEnabled = true, memberQueryEnabled = true)).metadata
        assertTrue(BotCapability.IMAGE_SEND in enabled.capabilities)
        assertTrue(BotCapability.GROUP_MEMBER_QUERY in enabled.capabilities)
        assertTrue(BotCapability.GROUP_MEMBER_CHECK in enabled.capabilities)
        // 实例开关只影响当前适配器的副本，不能污染工厂的静态描述。
        assertFalse(BotCapability.IMAGE_SEND in QqOfficialFactory.metadata.capabilities)
        assertFalse(BotCapability.GROUP_MEMBER_QUERY in QqOfficialFactory.metadata.capabilities)
    }

    @Test
    fun disabledImageSendingRejectsAllFourOverloadsBeforeAnyRequest() {
        val messages = FakeQqOfficialMessages()
        val adapter = adapter(messages, config = apiConfig().copy(imagesEnabled = false))
        val file = File("image-is-never-read-when-disabled.png")
        val bytes = png.copyOf()

        assertFalse(adapter.sendGroupImage("g-1", file))
        assertFalse(adapter.sendGroupImage("g-1", bytes))
        assertFalse(adapter.sendUserImage("u-1", file))
        assertFalse(adapter.sendUserImage("u-1", bytes))
        assertTrue(messages.groupSendAttempts.isEmpty() && messages.userSendAttempts.isEmpty())
        assertTrue(messages.groupUploadPrepares.isEmpty() && messages.userUploadPrepares.isEmpty())
        assertTrue(messages.putPresignedCalls.isEmpty())
    }

    @Test
    fun enabledImageSendingUploadsAndSendsThroughGroupAndDirectOverloads() {
        val file = Files.createTempFile("qq-official-adapter-", ".png").toFile()
        try {
            file.writeBytes(png)
            val messages = FakeQqOfficialMessages()
            prepareLegacyUpload(messages)
            val adapter = adapter(messages)

            assertTrue(adapter.sendGroupImage("g-1", file))
            assertTrue(adapter.sendGroupImage("g-1", png))
            assertTrue(adapter.sendUserImage("u-1", file))
            assertTrue(adapter.sendUserImage("u-1", png))

            assertEquals(2, messages.groupUploadPrepares.size)
            assertEquals(2, messages.userUploadPrepares.size)
            assertEquals(4, messages.putPresignedCalls.size)
            assertEquals(4, messages.groupFilesMerges.size + messages.userFilesMerges.size)
            assertEquals(listOf("g-1", "g-1"), messages.groupSends.map { it.first })
            assertEquals(listOf("u-1", "u-1"), messages.userSends.map { it.first })
            assertTrue(messages.groupSends.all { it.second.get("msg_type").asInt == 7 })
            assertTrue(messages.userSends.all { it.second.get("msg_type").asInt == 7 })
            assertTrue(messages.groupSends.all { it.second.getAsJsonObject("media").get("file_info").asString == "file-info-1" })
        } finally {
            Files.deleteIfExists(file.toPath())
        }
    }

    @Test
    fun imageUploadFailureIsAnExplicitFalseWithoutABodyAttempt() {
        val noUpload = FakeQqOfficialMessages()
        assertFalse(adapter(noUpload).sendGroupImage("g-1", png))
        assertEquals(1, noUpload.groupUploadPrepares.size)
        assertTrue(noUpload.groupSendAttempts.isEmpty())
        assertTrue(noUpload.groupSends.isEmpty())

        val invalidImage = FakeQqOfficialMessages()
        assertFalse(adapter(invalidImage).sendUserImage("u-1", ByteArray(0)))
        assertTrue(invalidImage.userSendAttempts.isEmpty())
        assertTrue(invalidImage.userUploadPrepares.isEmpty())
    }

    @Test
    fun legacyTextHelpersUseTheSenderAndEscapeMentionIds() {
        val messages = FakeQqOfficialMessages()
        val adapter = adapter(messages)
        runBlocking {
            adapter.sendGroupMsg("g-1", "hello")
            adapter.sendUserMsg("u-1", "hi")
            adapter.sendGroupMsgAt("g-1", "user<&\"", "look")
            adapter.sendGroupMsgAtAll("g-1", "notice")
            withTimeout(5_000) {
                while (messages.groupSends.size < 3 || messages.userSends.size < 1) delay(5)
            }
        }

        val groupBodies = messages.groupSends.map { it.second }
        assertEquals(3, groupBodies.size)
        assertEquals("hello", groupBodies.single { it.get("msg_type").asInt == 0 }.get("content").asString)
        val markdown = groupBodies.filter { it.get("msg_type").asInt == 2 }
            .map { it.getAsJsonObject("markdown").get("content").asString }
        assertTrue("<qqbot-at-user id=\"user&lt;&amp;&quot;\" /> look" in markdown)
        assertTrue("<qqbot-at-everyone /> notice" in markdown)

        val (target, userBody) = messages.userSends.single()
        assertEquals("u-1", target)
        assertEquals(0, userBody.get("msg_type").asInt)
        assertEquals("hi", userBody.get("content").asString)
        assertTrue((groupBodies + userBody).all { !it.has("msg_id") && !it.has("msg_seq") && !it.has("event_id") })
    }

    @Test
    fun directionAUsesOneMarkdownMessageOnlyWhenImagesActionsAndKeyboardAreEnabled() = runBlocking {
        val messages = FakeQqOfficialMessages()
        prepareMarkdownUpload(messages)
        val result = adapter(messages, keyboardEnabled = true).sendTo(ConversationKind.GROUP, "g-1", imageAndActionsMessage())

        assertTrue(result.accepted)
        val body = messages.groupSends.single().second
        assertEquals(2, body.get("msg_type").asInt)
        val content = body.getAsJsonObject("markdown").get("content").asString
        assertTrue(content.contains("qqbot-media://image/v1/token-1"), content)
        assertTrue(body.has("keyboard"))
        assertEquals(1, messages.mediaImagePrepares.size)
        assertEquals(1, messages.mediaImageCompletes.size)
        assertTrue(messages.groupUploadPrepares.isEmpty())
    }

    @Test
    fun directionAFallsBackToLegacySegmentsWhenTheMarkdownImageSwitchIsOff() = runBlocking {
        val messages = FakeQqOfficialMessages()
        prepareLegacyUpload(messages)
        val result = adapter(
            messages,
            keyboardEnabled = true,
            config = apiConfig().copy(markdownImagesEnabled = false)
        ).sendTo(ConversationKind.GROUP, "g-1", imageAndActionsMessage())

        assertTrue(result.accepted)
        assertEquals(2, messages.groupSends.size)
        assertEquals(7, messages.groupSends.first().second.get("msg_type").asInt)
        assertEquals(2, messages.groupSends.last().second.get("msg_type").asInt)
        assertTrue(messages.groupSends.last().second.has("keyboard"))
        assertTrue(messages.mediaImagePrepares.isEmpty())
        assertEquals(1, messages.groupUploadPrepares.size)
    }

    @Test
    fun directionADoesNotActivateForMessagesWithoutActions() = runBlocking {
        val messages = FakeQqOfficialMessages()
        prepareLegacyUpload(messages)
        val result = adapter(messages, keyboardEnabled = true).sendTo(ConversationKind.GROUP, "g-1", imageOnlyMessage())

        assertTrue(result.accepted)
        assertEquals(listOf(7, 2), messages.groupSends.map { it.second.get("msg_type").asInt })
        assertTrue(messages.mediaImagePrepares.isEmpty())
        assertEquals(1, messages.groupUploadPrepares.size)
    }

    @Test
    fun disabledKeyboardRejectsSubmitActionsBeforeUploadingAnything() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val error = assertFailsWith<UiUnsupportedException> {
            adapter(messages).sendTo(ConversationKind.GROUP, "g-1", imageAndActionsMessage())
        }

        assertEquals("submitButtons", error.capability)
        assertTrue(messages.groupSendAttempts.isEmpty() && messages.userSendAttempts.isEmpty())
        assertTrue(messages.groupUploadPrepares.isEmpty() && messages.mediaImagePrepares.isEmpty())
        assertTrue(messages.putPresignedCalls.isEmpty())
    }

    @Test
    fun detachClearsEveryPerConnectionStateStore() {
        val config = apiConfig().copy(proactivePerGroupDaily = 1, atAllDailyLimit = 1)
        val window = QqOfficialPassiveWindow().apply { remember("g-1", "existing-message") }
        val guard = QqOfficialProactiveGuard(config, nowMillis = { FIXED_NOON_MILLIS }).apply {
            setGroupAllowed("g-1", false)
            updateGroupFromBotState("g-role", "admin", true)
            applyErrorDisposition(QqOfficialErrorDisposition.PROACTIVE_QUIET_HOURS, QqOfficialProactiveAudience.GROUP, "g-1")
        }
        val state = QqOfficialGroupStateStore().apply {
            put("g-1", QqOfficialGroupBotState())
            markPassiveWindowAvailable("g-1")
            setC2CAllowed("u-1", false)
            addFriend("f-1")
        }
        val adapter = QqOfficialAdapter(
            context = context,
            config = config,
            messages = FakeQqOfficialMessages(),
            gatewayLoop = FakeQqOfficialGatewayLoop(),
            keyboardEnabled = false,
            passiveWindow = window,
            proactiveGuard = guard,
            groupState = state
        )

        assertEquals(QqOfficialProactiveDenyReason.GROUP_DISABLED, guard.checkGroup("g-1"))
        assertNull(guard.checkAtAll("g-role"))
        assertEquals(QqOfficialProactiveDenyReason.AT_ALL_LIMITED, guard.checkAtAll("g-role"))
        assertTrue(adapter.eventDeduper.claim("existing-event"))
        adapter.quickMenuCounts.merge("u-1", 1) { old, _ -> old + 1 }

        adapter.onDetached()

        assertEquals(0, window.trackedConversations())
        assertNull(guard.lastQuietHoursSignalAtMillis)
        assertNull(guard.checkGroup("g-1"))
        assertNull(guard.checkAtAll("g-role"))
        assertEquals(0, adapter.eventDeduper.size())
        assertTrue(adapter.eventDeduper.claim("existing-event"))
        assertTrue(adapter.quickMenuCounts.isEmpty())
        assertNull(state.snapshot("g-1"))
        assertFalse(state.isPassiveWindowAvailable("g-1"))
        assertTrue(state.isC2CAllowed("u-1"))
        assertFalse(state.isFriend("f-1"))
    }
}
