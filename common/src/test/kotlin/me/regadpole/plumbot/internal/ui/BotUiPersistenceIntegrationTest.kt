// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.database.Binding
import me.regadpole.plumbot.api.database.IDatabase
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.*
import me.regadpole.plumbot.bot.ui.spi.*
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage as AdapterPlannedMessage
import me.regadpole.plumbot.testing.FakeBot
import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MatrixPlugin(override val name: String, override val version: String = "1.0.0") : Plugin {
    override var isEnabled: Boolean = true
}

private class MatrixBot : FakeBot() {
    init { markOnline() }
    val sentPlans = mutableListOf<AdapterPlannedMessage>()
    override fun capabilities(target: UiConversationHandle): UiCapabilities = testCapabilities()
    override suspend fun send(target: UiConversationHandle, message: AdapterPlannedMessage): AdapterSendResult {
        sentPlans += message
        return AdapterSendResult(accepted = true, rawMessageId = "raw-" + sentPlans.size)
    }
}

private class MatrixSession : UiInteractionSession {
    @Volatile var deferCalls = 0
    @Volatile var rejectCalls = 0
    override suspend fun defer() { deferCalls++ }
    override suspend fun reject() { rejectCalls++ }
    override suspend fun respond(message: AdapterPlannedMessage): AdapterSendResult = AdapterSendResult(accepted = true, rawMessageId = "response-1")
    override suspend fun followUp(message: AdapterPlannedMessage): AdapterSendResult = AdapterSendResult(accepted = true, rawMessageId = "followup-1")
}

private class MatrixDatabase(private val source: DataSource) : IDatabase {
    override fun initialize() = Unit
    override fun close() = Unit
    override fun getConnection(): DataSource = source
    override fun getByUser(user: String): List<Binding> = emptyList()
    override fun getByName(name: String): Binding? = null
    override fun getById(id: Int): Binding? = null
    override fun addBind(user: String, name: String) = error("未使用")
    override fun removeBindByNum(user: String, id: Int): String? = error("未使用")
    override fun removeBindByUser(user: String) = error("未使用")
    override fun removeBind(name: String) = error("未使用")
    override fun setUUID(name: String, uuid: UUID) = error("未使用")
}

private suspend fun awaitCondition(timeoutMs: Long = 5000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) throw AssertionError("condition not reached in time")
        delay(10)
    }
}

private val MATRIX_ACTION = ActionId("matrix.click")
private val MATRIX_PAYLOAD = JsonValue.Obj(mapOf("n" to JsonValue.Num(java.math.BigDecimal(7))))

private fun matrixMessage(): UiMessage = UiMessage(
    title = "Matrix",
    elements = listOf(UiElement.Text("hello")),
    actions = listOf(ActionRow(listOf(Action.Submit("Go", MATRIX_ACTION, MATRIX_PAYLOAD))))
)

private fun callbackToken(plans: List<AdapterPlannedMessage>): String =
    (plans.last().actions.single().actions.single() as AdapterAction.Callback).token

class BotUiPersistenceIntegrationTest {
    private val tempDir: Path = Files.createTempDirectory("plumbot-ui-runtime-integration")
    private val auditRecords = mutableListOf<UiAuditRecord>()

    @AfterTest
    fun cleanup() {
        BotUiCore.resetForTests()
        PluginLifecycleRegistry.resetForTests()
        Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    private fun dataSource(): SQLiteDataSource = SQLiteDataSource().apply {
        url = "jdbc:sqlite:" + tempDir.resolve("grant.db").toAbsolutePath()
        setBusyTimeout(10_000)
    }

    private fun fixedToken(seed: Int = 1): String =
        "g1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24) { (seed * 37 + it * 11).toByte() })

    private fun store(source: DataSource, token: String = fixedToken()): PersistentGrantStore =
        PersistentGrantStore({ MatrixDatabase(source) }, { token }, { _, _ -> })

    private fun runtime(
        store: GrantStore,
        scope: () -> String = { "fake:default" },
        config: (() -> UiConfig)? = null
    ) = BotUiRuntime(
        adminCheck = { it == "admin" },
        botScopeProvider = scope,
        prefixProvider = { "/" },
        grantStore = store,
        audit = UiAudit(sink = { auditRecords += it }),
        now = { System.currentTimeMillis() },
        configProvider = config
    )

    private fun targetFor(attachment: BotUiCore.Attachment) =
        ConversationRefImpl(attachment.botInstanceId, ConversationKind.GROUP, "g-1")

    @Test
    fun `persistent submit grant survives a runtime restart and dispatches once`() = runBlocking {
        val source = dataSource()
        val token = fixedToken()
        val first = runtime(store(source, token))
        BotUiCore.install(first)
        val pluginA = MatrixPlugin("Persistent")
        val uiA = first.resolve(pluginA)
        val botA = MatrixBot()
        val attachmentA = BotUiCore.onBotAttached(botA)
        val targetA = targetFor(attachmentA)
        val actorA = ActorRefImpl(attachmentA.botInstanceId, "member-1")
        val actionA = uiA.registerAction(ActionSpec(MATRIX_ACTION, ActionUsage.ONE_SHOT, ActionBinding.REQUESTER_ONLY))
        val sent = uiA.send(targetA, matrixMessage(), actorA)
        assertNotNull(sent.messageRef)
        assertEquals(token, callbackToken(botA.sentPlans))
        actionA.close()
        first.close()
        BotUiCore.onBotDetached(botA)
        BotUiCore.resetForTests()

        val second = runtime(store(source, token))
        BotUiCore.install(second)
        val pluginB = MatrixPlugin("Persistent")
        val uiB = second.resolve(pluginB)
        val botB = MatrixBot()
        val attachmentB = BotUiCore.onBotAttached(botB)
        val events = mutableListOf<UiInteractionEvent>()
        uiB.registerAction(ActionSpec(MATRIX_ACTION, ActionUsage.ONE_SHOT, ActionBinding.REQUESTER_ONLY))
        uiB.subscribeInteractions { events += it }
        val session = MatrixSession()
        second.launchInteraction(
            InboundInteraction("evt-restart", true, ConversationKind.GROUP, "g-1", "member-1", token, "m-1", session)
        )
        awaitCondition { events.size == 1 }
        assertEquals(MATRIX_ACTION, events.single().actionId)
        assertEquals(MATRIX_PAYLOAD, events.single().payload)
        assertEquals(1, session.deferCalls)
        second.launchInteraction(
            InboundInteraction("evt-restart-2", true, ConversationKind.GROUP, "g-1", "member-1", token, "m-1", session)
        )
        awaitCondition { session.rejectCalls == 1 }
        assertEquals(1, events.size)
        second.close()
        BotUiCore.onBotDetached(botB)
    }

    @Test
    fun `concurrent ONE_SHOT clicks through runtime have exactly one winner`() = runBlocking {
        val runtime = runtime(store(dataSource()))
        BotUiCore.install(runtime)
        val plugin = MatrixPlugin("Concurrent")
        val ui = runtime.resolve(plugin)
        val bot = MatrixBot()
        val attachment = BotUiCore.onBotAttached(bot)
        val target = targetFor(attachment)
        val actor = ActorRefImpl(attachment.botInstanceId, "member-1")
        ui.registerAction(ActionSpec(MATRIX_ACTION, ActionUsage.ONE_SHOT, ActionBinding.REQUESTER_ONLY))
        val events = java.util.concurrent.atomic.AtomicInteger(0)
        ui.subscribeInteractions { events.incrementAndGet() }
        ui.send(target, matrixMessage(), actor)
        val token = callbackToken(bot.sentPlans)
        val sessions = List(8) { MatrixSession() }
        val latch = CountDownLatch(1)
        val threads = sessions.mapIndexed { index, session ->
            Thread {
                latch.await()
                runtime.launchInteraction(
                    InboundInteraction("evt-race-" + index, true, ConversationKind.GROUP, "g-1", "member-1", token, "m-1", session)
                )
            }.apply { start() }
        }
        latch.countDown()
        threads.forEach { it.join(5000) }
        awaitCondition { events.get() == 1 && sessions.sumOf { it.rejectCalls } == 7 }
        assertEquals(1, events.get())
        assertEquals(7, sessions.sumOf { it.rejectCalls })
        runtime.close()
        BotUiCore.onBotDetached(bot)
    }

    @Test
    fun `cross bot scope and changed plugin version reject without dispatch`() = runBlocking {
        var scope = "fake:default"
        val runtime = runtime(store(dataSource()), scope = { scope })
        BotUiCore.install(runtime)
        val plugin = MatrixPlugin("Generation")
        val ui = runtime.resolve(plugin)
        val bot = MatrixBot()
        val attachment = BotUiCore.onBotAttached(bot)
        val target = targetFor(attachment)
        val actor = ActorRefImpl(attachment.botInstanceId, "member-1")
        ui.registerAction(ActionSpec(MATRIX_ACTION, ActionUsage.REUSABLE, ActionBinding.REQUESTER_ONLY))
        val events = java.util.concurrent.atomic.AtomicInteger(0)
        ui.subscribeInteractions { events.incrementAndGet() }
        ui.send(target, matrixMessage(), actor)
        val token = callbackToken(bot.sentPlans)

        scope = "fake:other"
        val crossScope = MatrixSession()
        runtime.launchInteraction(InboundInteraction("evt-scope", true, ConversationKind.GROUP, "g-1", "member-1", token, "m-1", crossScope))
        awaitCondition { crossScope.rejectCalls == 1 }
        assertEquals(0, events.get())

        scope = "fake:default"
        PluginLifecycleRegistry.onPluginDisabled(plugin, null)
        val pluginV2 = MatrixPlugin("Generation", "2.0.0")
        val uiV2 = runtime.resolve(pluginV2)
        uiV2.registerAction(ActionSpec(MATRIX_ACTION, ActionUsage.REUSABLE, ActionBinding.REQUESTER_ONLY))
        uiV2.subscribeInteractions { events.incrementAndGet() }
        val oldButton = MatrixSession()
        runtime.launchInteraction(InboundInteraction("evt-old-version", true, ConversationKind.GROUP, "g-1", "member-1", token, "m-1", oldButton))
        awaitCondition { oldButton.rejectCalls == 1 }
        assertEquals(0, events.get())
        runtime.close()
        BotUiCore.onBotDetached(bot)
    }

    @Test
    fun `legacy adapter still receives BotUi text through the legacy lane`() = runBlocking {
        val runtime = runtime(store(dataSource()))
        BotUiCore.install(runtime)
        val plugin = MatrixPlugin("Legacy")
        val ui = runtime.resolve(plugin)
        val bot = FakeBot().also { it.markOnlineForTest() }
        val attachment = BotUiCore.onBotAttached(bot)
        val target = targetFor(attachment)
        val result = ui.send(target, UiMessage(elements = listOf(UiElement.Text("legacy lane"))))
        assertNull(result.messageRef)
        assertEquals(listOf("legacy lane"), bot.sentMessages)
        runtime.close()
        BotUiCore.onBotDetached(bot)
    }

    @Test
    fun `reloaded config tightens limits and toggles audit for new messages`() = runBlocking {
        var config = UiConfig(auditEnabled = false, limits = UiLimits(maxTitleLength = 3))
        val runtime = runtime(store(dataSource()), config = { config })
        BotUiCore.install(runtime)
        val plugin = MatrixPlugin("Configured")
        val ui = runtime.resolve(plugin)
        val bot = MatrixBot()
        val attachment = BotUiCore.onBotAttached(bot)
        val target = targetFor(attachment)
        assertFailsWith<UiValidationException> {
            ui.send(target, UiMessage(title = "too long", elements = listOf(UiElement.Text("x"))))
        }
        assertTrue(auditRecords.isEmpty())
        config = UiConfig()
        runtime.reloadConfig()
        val result = ui.send(target, UiMessage(title = "ok", elements = listOf(UiElement.Text("x"))))
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        runtime.close()
        BotUiCore.onBotDetached(bot)
    }
}
