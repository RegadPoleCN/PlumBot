// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.Action
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionRow
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.api.bot.ui.ConversationRef
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.ImageSource
import me.regadpole.plumbot.api.bot.ui.UiElement
import me.regadpole.plumbot.api.bot.ui.UiInteractionEvent
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.api.bot.ui.UiWarningCode
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.internal.ui.ActorRefImpl
import me.regadpole.plumbot.internal.ui.BotUiCore
import me.regadpole.plumbot.internal.ui.BotUiRuntime
import me.regadpole.plumbot.internal.ui.ConversationRefImpl
import me.regadpole.plumbot.internal.ui.GrantConsumeFailure
import me.regadpole.plumbot.internal.ui.GrantConsumeResult
import me.regadpole.plumbot.internal.ui.GrantKind
import me.regadpole.plumbot.internal.ui.GrantMintRequest
import me.regadpole.plumbot.internal.ui.GrantRecord
import me.regadpole.plumbot.internal.ui.GrantState
import me.regadpole.plumbot.internal.ui.GrantStore
import me.regadpole.plumbot.internal.ui.GrantTokens
import me.regadpole.plumbot.internal.ui.MintedGrant
import me.regadpole.plumbot.internal.ui.PluginLifecycleRegistry
import me.regadpole.plumbot.internal.ui.UiAudit
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

private class QqIntegrationPlugin(override val name: String) : Plugin {
    override val version: String = "1.0.0"
    override var isEnabled: Boolean = true
}

/** 与 common 的 BotUiRuntimeTest.MemoryGrantStore 同语义的进程内授权存储。 */
private class QqIntegrationGrantStore : GrantStore {
    override val available: Boolean = true
    private val rows = LinkedHashMap<String, GrantRecord>()
    override fun mint(requests: List<GrantMintRequest>, now: Long, maxTtlMillis: Long, maxActive: Int): List<MintedGrant> =
        requests.map { r ->
            val token = GrantTokens.newToken()
            val hash = GrantTokens.hash(token)
            val clamped = r.ttlPolicyMillis > maxTtlMillis
            val ttl = if (clamped) maxTtlMillis else r.ttlPolicyMillis
            val rec = GrantRecord(
                tokenHash = hash, botScope = r.botScope, ownerPluginKey = r.ownerPluginKey,
                ownerPluginVersion = r.ownerPluginVersion, kind = r.kind, actionId = r.actionId,
                actionRevision = r.actionRevision, commandId = r.commandId, targetKind = r.targetKind,
                targetRawId = r.targetRawId, sourceMessageRawId = r.sourceMessageRawId,
                requesterRawUserId = r.requesterRawUserId, binding = r.binding, usage = r.usage,
                access = r.access, ttlPolicyMillis = r.ttlPolicyMillis, payloadJson = r.payloadJson,
                createdAt = now, expiresAt = now + ttl, state = GrantState.ACTIVE, useCount = 0, lastUsedAt = null
            )
            rows[hash] = rec
            MintedGrant(token, rec, clamped)
        }
    override fun find(token: String, now: Long): GrantRecord? = GrantTokens.hashOrNull(token)?.let { rows[it] }
    override fun findHash(tokenHash: String, now: Long): GrantRecord? = rows[tokenHash]
    override fun consume(token: String, now: Long): GrantConsumeResult {
        val hash = GrantTokens.hashOrNull(token) ?: return GrantConsumeResult.Failure(GrantConsumeFailure.INVALID_TOKEN)
        val rec = rows[hash] ?: return GrantConsumeResult.Failure(GrantConsumeFailure.NOT_FOUND)
        if (rec.state == GrantState.CONSUMED) return GrantConsumeResult.Failure(GrantConsumeFailure.ALREADY_CONSUMED, rec)
        if (rec.state == GrantState.REVOKED) return GrantConsumeResult.Failure(GrantConsumeFailure.REVOKED, rec)
        if (rec.state == GrantState.EXPIRED || now >= rec.expiresAt) return GrantConsumeResult.Failure(GrantConsumeFailure.EXPIRED, rec)
        if (rec.usage == me.regadpole.plumbot.api.bot.ui.ActionUsage.ONE_SHOT) {
            val next = rec.copy(state = GrantState.CONSUMED, useCount = rec.useCount + 1, lastUsedAt = now)
            rows[hash] = next
            return GrantConsumeResult.Success(next)
        }
        val next = rec.copy(useCount = rec.useCount + 1, lastUsedAt = now)
        rows[hash] = next
        return GrantConsumeResult.Success(next)
    }
    override fun revoke(tokenHashes: Collection<String>): Int {
        var n = 0
        for (h in tokenHashes) { val r = rows[h] ?: continue; rows[h] = r.copy(state = GrantState.REVOKED); n++ }
        return n
    }
    override fun backfillSourceMessage(tokenHashes: Collection<String>, sourceMessageRawId: String): Int {
        var n = 0
        for (h in tokenHashes) { val r = rows[h] ?: continue; rows[h] = r.copy(sourceMessageRawId = sourceMessageRawId); n++ }
        return n
    }
    override fun cleanup(now: Long, retentionMillis: Long): Int = 0
    override fun clearCache() {}
}

private suspend fun eventually(timeoutMs: Long = 4000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) throw AssertionError("condition not reached in time")
        delay(10)
    }
}

class QqOfficialBotUiIntegrationTest {
    private lateinit var store: QqIntegrationGrantStore
    private lateinit var runtime: BotUiRuntime
    private lateinit var plugin: QqIntegrationPlugin
    private lateinit var ui: me.regadpole.plumbot.api.bot.ui.BotUi
    private lateinit var messages: FakeQqOfficialMessages
    private lateinit var passiveWindow: QqOfficialPassiveWindow
    private lateinit var adapter: QqOfficialAdapter
    private lateinit var logs: MutableList<String>
    private var botInstanceId: String = ""
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6, 7, 8, 9)

    @BeforeTest
    fun setUp() {
        PluginLifecycleRegistry.resetForTests()
        BotEventDispatcher.clearAllListeners()
        BotUiCore.resetForTests()
        store = QqIntegrationGrantStore()
        runtime = BotUiRuntime(
            adminCheck = { it == "admin" },
            botScopeProvider = { "qq:test" },
            prefixProvider = { "/" },
            grantStore = store,
            audit = UiAudit(),
            now = { System.currentTimeMillis() },
            contextTtlMillis = 300_000L
        )
        BotUiCore.install(runtime)
        plugin = QqIntegrationPlugin("QQIntegration")
        ui = runtime.resolve(plugin)
    }

    @AfterTest
    fun tearDown() {
        try { if (::adapter.isInitialized) adapter.shutdown() } catch (_: Throwable) {}
        try { if (::adapter.isInitialized) BotUiCore.onBotDetached(adapter) } catch (_: Throwable) {}
        try { runtime.close() } catch (_: Throwable) {}
        BotEventDispatcher.clearAllListeners()
        BotUiCore.resetForTests()
        PluginLifecycleRegistry.resetForTests()
    }

    private fun mount(
        config: QqOfficialConfig = apiConfig().copy(proactiveGovernanceEnabled = false, retryBaseDelayMs = 0L),
        guard: QqOfficialProactiveGuard? = null,
        online: Boolean = true
    ): QqOfficialAdapter {
        messages = FakeQqOfficialMessages()
        logs = java.util.concurrent.CopyOnWriteArrayList()
        passiveWindow = QqOfficialPassiveWindow()
        adapter = QqOfficialAdapter(
            context = fakePlatformContext(logs),
            config = config.copy(retryBaseDelayMs = 0L),
            messages = messages,
            gatewayLoop = FakeQqOfficialGatewayLoop(),
            keyboardEnabled = config.keyboardEnabled,
            passiveWindow = passiveWindow,
            proactiveGuard = guard ?: QqOfficialProactiveGuard(config)
        )
        botInstanceId = BotUiCore.onBotAttached(adapter).botInstanceId
        if (online) adapter.onGatewayState(QqOfficialGatewayState.ONLINE)
        return adapter
    }

    private fun groupTarget(): ConversationRef = ConversationRefImpl(botInstanceId, ConversationKind.GROUP, "g-1")
    private fun directTarget(): ConversationRef = ConversationRefImpl(botInstanceId, ConversationKind.DIRECT, "u-c2c")
    private fun actor(user: String = "u-1"): ActorRef = ActorRefImpl(botInstanceId, user)

    private fun gatewayEvent(type: String, data: JsonObject, eventId: String? = null, seq: Long? = 1) =
        QqOfficialGatewayEvent(type, data, seq, eventId, System.currentTimeMillis())

    private fun groupMessageEvent(id: String, content: String): QqOfficialGatewayEvent {
        val data = JsonObject().apply {
            addProperty("id", id)
            addProperty("group_openid", "g-1")
            addProperty("message_type", 0)
            addProperty("content", content)
            add("author", JsonObject().apply {
                addProperty("id", "u-1")
                addProperty("member_openid", "u-1")
                addProperty("username", "user")
            })
        }
        return gatewayEvent("GROUP_AT_MESSAGE_CREATE", data, "evt-" + id)
    }

    private fun c2cEvent(id: String, content: String): QqOfficialGatewayEvent {
        val data = JsonObject().apply {
            addProperty("id", id)
            addProperty("content", content)
            add("author", JsonObject().apply {
                addProperty("id", "u-c2c")
                addProperty("user_openid", "u-c2c")
            })
        }
        return gatewayEvent("C2C_MESSAGE_CREATE", data, "evt-" + id)
    }

    private fun prepare(uploadId: String, bytes: ByteArray): JsonObject = json(
        "{\"upload_id\":\"" + uploadId + "\",\"block_size\":\"" + bytes.size + "\",\"parts\":[{\"index\":0,\"presigned_url\":\"https://upload.example/p0\",\"block_size\":\"" + bytes.size + "\"}],\"upload_config\":{\"concurrency\":1}}"
    )

    private fun happyLegacy() {
        messages.uploadPrepareResponse = prepare("up-1", png)
        messages.mergeFilesResponse = json("{\"file_info\":\"file-info-1\",\"file_uuid\":\"fu-1\",\"ttl\":7200}")
    }

    private fun happyMarkdown() {
        messages.mediaImagePrepareResponse = json("{\"upload_id\":\"upload-1\",\"presigned_url\":\"https://upload.example/pre\",\"expires_in\":600}")
        messages.putPresignedResponse = response(headers = mapOf("ETag" to listOf(QqOfficialMediaSupport.md5Hex(png))))
        messages.mediaImageCompleteResponse = json("{\"image_id\":\"img-1\",\"url\":\"qqbot-media://image/v1/token-1\",\"ttl\":7776000}")
    }

    @Test
    fun groupTextCommandUsesPassiveReplyAndIgnoresDuplicateMessage() = runBlocking {
        mount()
        val calls = AtomicInteger(0)
        val registration = ui.registerCommand(CommandSpec(
            id = CommandId("qqintegration:ping"), displayName = "Ping", triggers = listOf("ping"),
            description = "ping command", argumentMode = CommandArgumentMode.OPTIONAL
        ) { invocation ->
            calls.incrementAndGet()
            invocation.respond(UiMessage(elements = listOf(UiElement.Text("pong " + invocation.arguments))))
        })
        val groupHandler = BotEventDispatcher.registerGroupMessageHandler { e ->
            BotUiCore.handleTextMessage(adapter, e.groupId, e.userId, "msg-1", e.message, ConversationKind.GROUP)
        }
        try {
            adapter.onGatewayEvent(groupMessageEvent("msg-1", "<@!999> /ping hi"))
            eventually { calls.get() == 1 && messages.groupSends.size == 1 }
            val (groupId, body) = messages.groupSends.single()
            assertEquals("g-1", groupId)
            assertEquals(setOf("msg_type", "content", "msg_id", "msg_seq"), body.keySet())
            assertEquals(0, body.get("msg_type").asInt)
            assertEquals("pong hi", body.get("content").asString)
            assertEquals("msg-1", body.get("msg_id").asString)
            assertEquals(1, body.get("msg_seq").asInt)

            adapter.onGatewayEvent(groupMessageEvent("msg-1", "<@!999> /ping hi"))
            delay(250)
            assertEquals(1, calls.get())
            assertEquals(1, messages.groupSends.size)
        } finally {
            groupHandler.close()
            registration.close()
        }
    }

    @Test
    fun buttonCallbackAcknowledgesOnceDispatchesRespondAndDedupesEvent() = runBlocking {
        mount(apiConfig().copy(keyboardEnabled = true, proactiveGovernanceEnabled = false))
        val actionId = ActionId("qqintegration.open")
        val actionRegistration = ui.registerAction(ActionSpec(actionId = actionId))
        val events = CopyOnWriteArrayList<UiInteractionEvent>()
        val subscription = ui.subscribeInteractions { events += it }
        try {
            val sent = ui.send(
                groupTarget(),
                UiMessage(
                    elements = listOf(UiElement.Text("menu")),
                    actions = listOf(ActionRow(listOf(Action.Submit("打开", actionId))))
                ),
                actor()
            )
            assertEquals(DeliveryMode.NATIVE, sent.deliveryMode)
            val button = messages.groupSends.single().second.getAsJsonObject("keyboard")
                .getAsJsonObject("content").getAsJsonArray("rows")[0].asJsonObject
                .getAsJsonArray("buttons")[0].asJsonObject
            assertEquals(1, button.getAsJsonObject("action").get("type").asInt)
            val token = button.getAsJsonObject("action").get("data").asString

            val interaction = JsonObject().apply {
                addProperty("id", "inter-1")
                addProperty("type", 11)
                addProperty("group_openid", "g-1")
                addProperty("group_member_openid", "u-1")
                add("data", JsonObject().apply {
                    add("resolved", JsonObject().apply {
                        addProperty("button_data", token)
                        addProperty("message_id", "src-1")
                    })
                })
            }
            val evt = gatewayEvent("INTERACTION_CREATE", interaction, "evt-inter-1", 2)
            adapter.onGatewayEvent(evt)
            eventually { events.size == 1 }
            assertEquals(actionId, events.single().actionId)
            assertEquals(listOf("inter-1" to 0), messages.acks)
            val response = events.single().context.respond(UiMessage(elements = listOf(UiElement.Text("clicked"))))
            assertEquals(DeliveryMode.NATIVE, response.deliveryMode)
            assertEquals(listOf("inter-1" to 0), messages.acks)
            assertEquals(2, messages.groupSends.size)
            val reply = messages.groupSends[1].second
            assertEquals("evt-inter-1", reply.get("event_id").asString)
            assertEquals("clicked", reply.get("content").asString)
            assertFalse(reply.has("msg_id"))
            assertFalse(reply.has("msg_seq"))

            adapter.onGatewayEvent(evt)
            delay(250)
            assertEquals(1, messages.acks.size)
            assertEquals(1, events.size)
            assertEquals(2, messages.groupSends.size)

            val quick = JsonObject().apply {
                addProperty("id", "menu-1")
                addProperty("type", 12)
                addProperty("user_openid", "u-2")
                add("data", JsonObject().apply { add("resolved", JsonObject().apply { addProperty("feature_id", "feature-1") }) })
            }
            adapter.onGatewayEvent(gatewayEvent("INTERACTION_CREATE", quick, "evt-menu-1", 3))
            eventually { messages.acks.size == 2 }
            assertEquals("menu-1" to 0, messages.acks[1])
            assertEquals(1, events.size)
            assertEquals(2, messages.groupSends.size)
        } finally {
            subscription.close()
            actionRegistration.close()
        }
    }

    @Test
    fun keyboardMessageBuildsExactMarkdownAndKeyboardShape() = runBlocking {
        mount(apiConfig().copy(keyboardEnabled = true, proactiveGovernanceEnabled = false))
        val actionId = ActionId("qqintegration.kb")
        val actionRegistration = ui.registerAction(ActionSpec(actionId = actionId))
        try {
            val result = ui.send(
                groupTarget(),
                UiMessage(
                    elements = listOf(UiElement.Text("hello")),
                    actions = listOf(ActionRow(listOf(
                        Action.Link("官网", "https://example.com"),
                        Action.Submit("确认", actionId)
                    )))
                ),
                actor()
            )
            assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
            val body = messages.groupSends.single().second
            assertEquals(2, body.get("msg_type").asInt)
            assertFalse(body.has("content"))
            assertEquals("hello", body.getAsJsonObject("markdown").get("content").asString)
            val rows = body.getAsJsonObject("keyboard").getAsJsonObject("content").getAsJsonArray("rows")
            assertEquals(1, rows.size())
            val buttons = rows[0].asJsonObject.getAsJsonArray("buttons")
            assertEquals(2, buttons.size())
            assertEquals("b0_0", buttons[0].asJsonObject.get("id").asString)
            assertEquals("官网", buttons[0].asJsonObject.getAsJsonObject("render_data").get("label").asString)
            assertEquals("官网", buttons[0].asJsonObject.getAsJsonObject("render_data").get("visited_label").asString)
            assertEquals(0, buttons[0].asJsonObject.getAsJsonObject("render_data").get("style").asInt)
            assertEquals(0, buttons[0].asJsonObject.getAsJsonObject("action").get("type").asInt)
            assertEquals("https://example.com", buttons[0].asJsonObject.getAsJsonObject("action").get("data").asString)
            assertEquals(2, buttons[0].asJsonObject.getAsJsonObject("action").getAsJsonObject("permission").get("type").asInt)
            assertEquals(QqOfficialOutbound.UNSUPPORT_TIPS, buttons[0].asJsonObject.getAsJsonObject("action").get("unsupport_tips").asString)
            assertEquals("确认", buttons[1].asJsonObject.getAsJsonObject("render_data").get("label").asString)
            assertEquals(1, buttons[1].asJsonObject.getAsJsonObject("render_data").get("style").asInt)
            assertEquals(1, buttons[1].asJsonObject.getAsJsonObject("action").get("type").asInt)
            assertTrue(buttons[1].asJsonObject.getAsJsonObject("action").get("data").asString.isNotBlank())
        } finally { actionRegistration.close() }
    }

    @Test
    fun unattachedInteractionIsNotClaimedAndRedeliveryReachesBotUiOnce() = runBlocking {
        mount(online = false)
        BotUiCore.onBotDetached(adapter)
        val interaction = JsonObject().apply {
            addProperty("id", "inter-redelivery")
            addProperty("type", 11)
            addProperty("group_openid", "g-1")
            addProperty("group_member_openid", "u-1")
            add("data", JsonObject().apply {
                add("resolved", JsonObject().apply { addProperty("button_data", "unknown-grant") })
            })
        }
        val event = gatewayEvent("INTERACTION_CREATE", interaction, "evt-redelivery", 2)
        adapter.onGatewayEvent(event)
        eventually { logs.any { it.contains("交互回调无可用 BotUi 运行时") } }
        assertTrue(messages.acks.isEmpty())
        assertEquals(0, adapter.eventDeduper.size())

        botInstanceId = BotUiCore.onBotAttached(adapter).botInstanceId
        adapter.onGatewayEvent(event)
        eventually { messages.acks.isNotEmpty() }
        assertEquals(listOf("inter-redelivery" to 1), messages.acks)
        assertEquals(1, adapter.eventDeduper.size())

        // A genuine platform redelivery after the first callback reached BotUi is dropped
        // at the adapter boundary, so neither ACK nor rejection feedback is sent twice.
        adapter.onGatewayEvent(event)
        delay(100)
        assertEquals(1, messages.acks.size)
    }

    @Test
    fun keyboardDisabledRejectsSubmitBeforeAnyHttp() = runBlocking {
        mount(apiConfig().copy(keyboardEnabled = false, proactiveGovernanceEnabled = false))
        val actionId = ActionId("qqintegration.blocked")
        ui.registerAction(ActionSpec(actionId = actionId))
        val error = assertFailsWith<UiUnsupportedException> {
            ui.send(groupTarget(), UiMessage(actions = listOf(ActionRow(listOf(Action.Submit("确认", actionId)))), elements = listOf(UiElement.Text("hello"))), actor())
        }
        assertTrue(messages.groupSends.isEmpty())
        assertTrue(messages.groupSendAttempts.isEmpty())
        assertEquals("submitButtons", error.capability)
    }

    @Test
    fun legacyImagePathUploadsThenSendsMediaAndTextSegments() = runBlocking {
        mount(apiConfig().copy(proactiveGovernanceEnabled = false))
        happyLegacy()
        passiveWindow.remember("g-1", "msg-1")
        val result = ui.send(
            groupTarget(),
            UiMessage(elements = listOf(UiElement.Text("看图"), UiElement.Image(ImageSource.Bytes(png), alt = "示例图"), UiElement.Text("完毕")))
        )
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        eventually { messages.groupSends.size == 2 }
        val (image, text) = messages.groupSends.map { it.second }
        assertEquals(7, image.get("msg_type").asInt)
        assertEquals("file-info-1", image.getAsJsonObject("media").get("file_info").asString)
        assertEquals("msg-1", image.get("msg_id").asString)
        assertEquals(1, image.get("msg_seq").asInt)
        assertEquals(0, text.get("msg_type").asInt)
        assertTrue(text.get("content").asString.contains("看图"))
        assertTrue(text.get("content").asString.contains("完毕"))
        assertEquals("msg-1", text.get("msg_id").asString)
        assertEquals(2, text.get("msg_seq").asInt)
        assertEquals(1, messages.groupUploadPrepares.size)
        assertEquals(1, messages.groupUploadPartFinishes.size)
        assertEquals(1, messages.groupFilesMerges.size)
        assertEquals(1, messages.putPresignedCalls.size)
    }

    @Test
    fun imagesDisabledCapabilityDegradesToTextPlaceholderWithoutUpload() = runBlocking {
        mount(apiConfig().copy(imagesEnabled = false, proactiveGovernanceEnabled = false))
        val caps = ui.capabilities(groupTarget())
        assertFalse(caps.images)
        val result = ui.send(groupTarget(), UiMessage(elements = listOf(UiElement.Image(ImageSource.Bytes(png), alt = "截图"))))
        assertEquals(DeliveryMode.DEGRADED, result.deliveryMode)
        assertTrue(result.warnings.any { it.code == UiWarningCode.IMAGE_DEGRADED })
        eventually { messages.groupSends.size == 1 }
        val body = messages.groupSends.single().second
        assertEquals(0, body.get("msg_type").asInt)
        assertTrue(body.get("content").asString.contains("[图片：截图]"))
        assertTrue(messages.groupUploadPrepares.isEmpty())
    }

    @Test
    fun oversizedImageIsRejectedBeforeSend() = runBlocking {
        mount(apiConfig().copy(proactiveGovernanceEnabled = false))
        val huge = ByteArray(apiConfig().imageMaxBytes + 1)
        huge[0] = 0x89.toByte(); huge[1] = 0x50; huge[2] = 0x4E; huge[3] = 0x47
        val error = assertFailsWith<UiValidationException> {
            ui.send(groupTarget(), UiMessage(elements = listOf(UiElement.Image(ImageSource.Bytes(huge), alt = "大图"))))
        }
        assertTrue(error.message.orEmpty().contains("maxImageBytes"))
        assertTrue(messages.groupSendAttempts.isEmpty())
        assertTrue(messages.groupUploadPrepares.isEmpty())
    }

    @Test
    fun directionAInlinesImageAndActionsInOnePassiveMarkdownMessage() = runBlocking {
        mount(apiConfig().copy(keyboardEnabled = true, proactiveGovernanceEnabled = false))
        happyMarkdown()
        passiveWindow.remember("g-1", "msg-1")
        val result = ui.send(
            groupTarget(),
            UiMessage(
                elements = listOf(UiElement.Text("看图"), UiElement.Image(ImageSource.Bytes(png), alt = "示例图")),
                actions = listOf(ActionRow(listOf(Action.Link("打开", "https://example.com"))))
            )
        )
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        assertEquals(1, messages.groupSends.size)
        val body = messages.groupSends.single().second
        assertEquals(2, body.get("msg_type").asInt)
        val content = body.getAsJsonObject("markdown").get("content").asString
        assertTrue(content.contains("qqbot-media://image/v1/token-1"), content)
        assertTrue(content.contains("![示例图]"), content)
        assertTrue(body.has("keyboard"))
        assertEquals("msg-1", body.get("msg_id").asString)
        assertEquals(1, body.get("msg_seq").asInt)
        assertEquals(1, messages.mediaImagePrepares.size)
        assertEquals(1, messages.mediaImageCompletes.size)
        assertEquals(1, messages.putPresignedCalls.size)
        assertTrue(messages.groupUploadPrepares.isEmpty())
        assertEquals(0, passiveWindow.outstandingLeases())
    }

    @Test
    fun directionAUploadFailureFallsBackToLegacyPathWithoutMediaImageMessage() = runBlocking {
        mount(apiConfig().copy(keyboardEnabled = true, proactiveGovernanceEnabled = false))
        happyLegacy()
        happyMarkdown()
        messages.mediaImagePrepareFailures += RuntimeException("upload down")
        val result = ui.send(
            groupTarget(),
            UiMessage(
                elements = listOf(UiElement.Text("看图"), UiElement.Image(ImageSource.Bytes(png), alt = "示例图")),
                actions = listOf(ActionRow(listOf(Action.Link("打开", "https://example.com"))))
            )
        )
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        eventually { messages.groupSends.size == 2 }
        assertEquals(7, messages.groupSends[0].second.get("msg_type").asInt)
        assertEquals(2, messages.groupSends[1].second.get("msg_type").asInt)
        assertTrue(messages.groupSends.none { it.second.toString().contains("qqbot-media://") })
        assertEquals(1, messages.groupUploadPrepares.size)
        assertEquals(0, messages.mediaImageCompletes.size)
    }

    @Test
    fun directionADoesNotFallBackAfterSendAttemptsBegin() = runBlocking {
        mount(apiConfig().copy(keyboardEnabled = true, proactiveGovernanceEnabled = false))
        happyMarkdown()
        repeat(3) { messages.groupSendFailures += QqOfficialTransportException("net") }
        val result = ui.send(
            groupTarget(),
            UiMessage(
                elements = listOf(UiElement.Image(ImageSource.Bytes(png), alt = "示例图")),
                actions = listOf(ActionRow(listOf(Action.Link("打开", "https://example.com"))))
            )
        )
        assertTrue(result.deliveryMode == DeliveryMode.NATIVE)
        assertEquals(1, messages.mediaImageCompletes.size)
        assertEquals(3, messages.groupSendAttempts.size)
        assertEquals(0, messages.groupSends.size)
        assertTrue(messages.groupUploadPrepares.isEmpty())
        delay(200)
        assertTrue(messages.groupUploadPrepares.isEmpty())
    }

    @Test
    fun markdownImagesDisabledMakesNoMediaImageRequests() = runBlocking {
        mount(apiConfig().copy(keyboardEnabled = true, markdownImagesEnabled = false, proactiveGovernanceEnabled = false))
        happyLegacy()
        val result = ui.send(
            groupTarget(),
            UiMessage(
                elements = listOf(UiElement.Text("看图"), UiElement.Image(ImageSource.Bytes(png), alt = "示例图")),
                actions = listOf(ActionRow(listOf(Action.Link("打开", "https://example.com"))))
            )
        )
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        eventually { messages.groupSends.size == 2 }
        assertTrue(messages.mediaImagePrepares.isEmpty())
        assertTrue(messages.mediaImageCompletes.isEmpty())
        assertTrue(messages.mediaImageListCalls.isEmpty())
        assertEquals(1, messages.groupUploadPrepares.size)
    }

    @Test
    fun quietHoursBlocksActiveMessageBeforeNetwork() = runBlocking {
        val config = apiConfig()
        val night = ZonedDateTime.of(2026, 1, 2, 3, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        val guard = QqOfficialProactiveGuard(config, nowMillis = { night })
        mount(config, guard)
        val error = assertFailsWith<BotMessageSendException> {
            ui.send(groupTarget(), UiMessage(elements = listOf(UiElement.Text("hello"))))
        }
        assertTrue(error.message.orEmpty().contains("主动消息被本地治理拦截：静默时段"))
        assertTrue(messages.groupSendAttempts.isEmpty())
        assertTrue(messages.groupSends.isEmpty())
    }

    @Test
    fun disabledGroupProactiveMessageIsBlockedBeforeNetwork() = runBlocking {
        val config = apiConfig()
        val noon = ZonedDateTime.of(2026, 1, 2, 12, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        val guard = QqOfficialProactiveGuard(config, nowMillis = { noon })
        guard.setGroupAllowed("g-1", false)
        mount(config, guard)
        val error = assertFailsWith<BotMessageSendException> {
            ui.send(groupTarget(), UiMessage(elements = listOf(UiElement.Text("hello"))))
        }
        assertTrue(error.message.orEmpty().contains("主动消息被本地治理拦截：群已关闭主动消息"))
        assertTrue(messages.groupSendAttempts.isEmpty())
    }

    @Test
    fun activeMessageInAllowedHoursHasNoReplyReference() = runBlocking {
        val config = apiConfig()
        val noon = ZonedDateTime.of(2026, 1, 2, 12, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        val guard = QqOfficialProactiveGuard(config, nowMillis = { noon })
        mount(config, guard)
        val result = ui.send(groupTarget(), UiMessage(elements = listOf(UiElement.Text("hello"))))
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        assertEquals(1, messages.groupSends.size)
        val body = messages.groupSends.single().second
        assertEquals("hello", body.get("content").asString)
        assertFalse(body.has("msg_id"))
        assertFalse(body.has("msg_seq"))
        assertFalse(body.has("event_id"))
    }

    @Test
    fun c2cPluginCommandDispatchesAsDirectAndRespondsWhileBuiltinIsSkipped() = runBlocking {
        mount(apiConfig().copy(proactiveGovernanceEnabled = false))
        val pluginCalls = AtomicInteger(0)
        val builtinCalls = AtomicInteger(0)
        val registration = ui.registerCommand(CommandSpec(
            id = CommandId("qqintegration:directcmd"), displayName = "Direct", triggers = listOf("directcmd"),
            description = "direct", argumentMode = CommandArgumentMode.OPTIONAL
        ) { invocation ->
            pluginCalls.incrementAndGet()
            invocation.respond(UiMessage(elements = listOf(UiElement.Text("direct reply " + invocation.arguments))))
        })
        runtime.installBuiltins(Any(), listOf(CommandSpec(
            id = CommandId("plumbot:qqhelp"), displayName = "QQ Help", triggers = listOf("qqhelp"),
            argumentMode = CommandArgumentMode.NONE, handler = { builtinCalls.incrementAndGet() }
        )))
        try {
            assertFalse(runtime.handleTextMessage(adapter, "u-c2c", "u-c2c", "other-1", "/qqhelp", ConversationKind.DIRECT))
            delay(100)
            assertEquals(0, builtinCalls.get())
            adapter.onGatewayEvent(c2cEvent("cmsg-1", "/directcmd hello"))
            eventually { pluginCalls.get() == 1 && messages.userSends.size == 1 }
            assertEquals(0, builtinCalls.get())
            val (userId, body) = messages.userSends.single()
            assertEquals("u-c2c", userId)
            assertEquals("direct reply hello", body.get("content").asString)
            assertEquals("cmsg-1", body.get("msg_id").asString)
            assertEquals(1, body.get("msg_seq").asInt)
            assertTrue(messages.groupSends.isEmpty())
        } finally { registration.close() }
    }

    @Test
    fun nativeSurfaceIsNullAndInactiveWhenSwitchesAreOff() = runBlocking {
        mount(apiConfig().copy(proactiveGovernanceEnabled = false))
        assertNull(adapter.nativeCommands)
        delay(200)
        assertTrue(messages.panelListCalls.isEmpty())
        assertTrue(messages.panelCreateCalls.isEmpty())
        assertTrue(messages.menuPutCalls.isEmpty())
    }

    @Test
    fun nativeSurfaceSyncReconcilesPanelsAndMenuWhenSwitchesAreOn() = runBlocking {
        val config = apiConfig().copy(nativePanelsEnabled = true, c2cMenuEnabled = true, proactiveGovernanceEnabled = false)
        mount(config, online = false)
        val registration = ui.registerCommand(CommandSpec(
            id = CommandId("qqintegration:nativecmd"), displayName = "Native", triggers = listOf("nativecmd"),
            description = "native command", argumentMode = CommandArgumentMode.NONE
        ) { invocation -> invocation.respond(UiMessage(elements = listOf(UiElement.Text("native")))) })
        try {
            assertNotNull(adapter.nativeCommands)
            adapter.onGatewayState(QqOfficialGatewayState.ONLINE)
            eventually(6000) { messages.panelListCalls.size >= 2 && messages.panelCreateCalls.size >= 2 && messages.menuPutCalls.isNotEmpty() }
            assertTrue(messages.panelListCalls.any { it.first == "group" })
            assertTrue(messages.panelListCalls.any { it.first == "c2c" })
            val scopes = messages.panelCreateCalls.mapNotNull { it.get("scope")?.asString }
            assertTrue("group" in scopes)
            assertTrue("c2c" in scopes)
            assertTrue(messages.menuPutCalls.isNotEmpty())
        } finally { registration.close() }
    }
}
