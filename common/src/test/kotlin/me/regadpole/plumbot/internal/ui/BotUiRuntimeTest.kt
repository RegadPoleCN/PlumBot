// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.exception.UiInteractionClosedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.*
import me.regadpole.plumbot.bot.ui.spi.*
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage as AdapterPlannedMessage
import me.regadpole.plumbot.testing.FakeBot
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class RuntimeTestPlugin(override val name: String, override val version: String = "1.0.0") : Plugin {
    override var isEnabled: Boolean = true
}

private class RuntimeTestSurface(
    override val constraints: NativeCommandConstraints = NativeCommandConstraints(
        maxNameLength = 32, nameRegex = "^[a-z0-9_-]+$", maxDescriptionLength = 100,
        supportsArgumentsOption = true
    )
) : NativeCommandSurface {
    val synced = mutableListOf<List<NativeCommandProjection>>()
    override fun sync(commands: List<NativeCommandProjection>) { synced += commands }
}

private class RuntimeTestBot : FakeBot() {
    init { markOnline() }
    val sentPlans = mutableListOf<AdapterPlannedMessage>()
    val targets = mutableListOf<UiConversationHandle>()
    override val nativeCommands: NativeCommandSurface? = RuntimeTestSurface()
    override fun capabilities(target: UiConversationHandle): UiCapabilities = testCapabilities()
    override suspend fun send(target: UiConversationHandle, message: AdapterPlannedMessage): AdapterSendResult {
        targets += target
        sentPlans += message
        return AdapterSendResult(accepted = true, rawMessageId = "raw-" + sentPlans.size)
    }
}

private class RuntimeTestSession : UiInteractionSession {
    var deferCalls = 0
    var rejectCalls = 0
    val respondCalls = mutableListOf<AdapterPlannedMessage>()
    val followUpCalls = mutableListOf<AdapterPlannedMessage>()
    override suspend fun defer() { deferCalls++ }
    override suspend fun reject() { rejectCalls++ }
    override suspend fun respond(message: AdapterPlannedMessage): AdapterSendResult {
        respondCalls += message
        return AdapterSendResult(accepted = true, rawMessageId = "response-" + respondCalls.size)
    }
    override suspend fun followUp(message: AdapterPlannedMessage): AdapterSendResult {
        followUpCalls += message
        return AdapterSendResult(accepted = true, rawMessageId = "followup-" + followUpCalls.size)
    }
}

/** Minimal in-memory GrantStore for runtime flow tests (SQL persistence is covered by C06 tests). */
private class MemoryGrantStore : GrantStore {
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
        if (rec.usage == ActionUsage.ONE_SHOT) {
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
    var cleanupCalls = 0
    var lastRetentionMillis: Long? = null
    override fun cleanup(now: Long, retentionMillis: Long): Int {
        cleanupCalls++
        lastRetentionMillis = retentionMillis
        return 0
    }
    override fun clearCache() {}
}

private suspend fun awaitRuntime(timeoutMs: Long = 3000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) throw AssertionError("condition not reached in time")
        delay(10)
    }
}

private suspend fun expectClosed(block: suspend () -> Unit): UiInteractionClosedException {
    try { block() } catch (e: UiInteractionClosedException) { return e }
    throw AssertionError("expected UiInteractionClosedException")
}

class BotUiRuntimeTest {
    private val auditRecords = mutableListOf<UiAuditRecord>()
    private lateinit var store: MemoryGrantStore
    private lateinit var runtime: BotUiRuntime

    @BeforeTest
    fun setUp() {
        PluginLifecycleRegistry.resetForTests()
        BotUiCore.resetForTests()
        auditRecords.clear()
        store = MemoryGrantStore()
        runtime = BotUiRuntime(
            adminCheck = { it == "admin" },
            botScopeProvider = { "fake:default" },
            prefixProvider = { "/" },
            grantStore = store,
            audit = UiAudit(sink = { auditRecords += it }),
            now = { System.currentTimeMillis() },
            contextTtlMillis = 300_000L
        )
        BotUiCore.install(runtime)
    }

    @AfterTest
    fun tearDown() {
        try { runtime.close() } catch (_: Throwable) {}
        BotUiCore.resetForTests()
        PluginLifecycleRegistry.resetForTests()
    }

    @Test
    fun `background cleanup sweeps grants with the configured retention`() = runBlocking {
        val localStore = MemoryGrantStore()
        val local = BotUiRuntime(grantStore = localStore, cleanupIntervalMillis = 20L)
        try {
            awaitRuntime(3000) { localStore.cleanupCalls > 0 }
            assertEquals(UiConfig.DEFAULT_PERSISTENCE_RETENTION_MILLIS, localStore.lastRetentionMillis)
        } finally {
            local.close()
        }
    }

    @Test
    fun `scoped facade send mints submit token and click dispatches one response context`() = runBlocking {
        val plugin = RuntimeTestPlugin("Demo")
        val ui = runtime.resolve(plugin)
        val bot = RuntimeTestBot()
        val attachment = BotUiCore.onBotAttached(bot)
        val target = ConversationRefImpl(attachment.botInstanceId, ConversationKind.GROUP, "g1")
        val actor = ActorRefImpl(attachment.botInstanceId, "u1")
        val events = mutableListOf<UiInteractionEvent>()
        val latch = CountDownLatch(1)
        val subscription = ui.subscribeInteractions { events += it; latch.countDown() }
        val actionId = ActionId("demo.open")
        val actionReg = ui.registerAction(ActionSpec(actionId, ActionUsage.ONE_SHOT, ActionBinding.REQUESTER_ONLY, CommandAccess.EVERYONE))
        val payload = JsonValue.Obj(mapOf("x" to JsonValue.Str("y")))
        val message = UiMessage(
            title = "Menu", elements = listOf(UiElement.Text("hello")),
            actions = listOf(ActionRow(listOf(Action.Submit("Open", actionId, payload))))
        )
        val result = ui.send(target, message, actor)
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        assertNotNull(result.messageRef)
        val callback = bot.sentPlans.single().actions.single().actions.single() as AdapterAction.Callback
        assertEquals("Open", callback.label)
        assertTrue(callback.token.startsWith("g1_"))

        val session = RuntimeTestSession()
        runtime.launchInteraction(
            InboundInteraction("evt-1", true, ConversationKind.GROUP, "g1", "u1", callback.token, "raw-1", session)
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val event = events.single()
        assertEquals(actionId, event.actionId)
        assertEquals(payload, event.payload)
        assertEquals("evt-1", event.eventId)
        assertEquals(1, session.deferCalls)

        val response = event.context.respond(UiMessage(elements = listOf(UiElement.Text("clicked"))))
        assertEquals(DeliveryMode.NATIVE, response.deliveryMode)
        assertEquals(1, session.respondCalls.size)
        assertTrue(session.respondCalls.single().blocks.any { it is AdapterBlock.Text && it.text == "clicked" })
        val closed = expectClosed { event.context.respond(UiMessage(elements = listOf(UiElement.Text("again")))) }
        assertEquals("交互上下文已响应，不能再次 respond", closed.message)
        val follow = event.context.followUp(UiMessage(elements = listOf(UiElement.Text("more"))))
        assertEquals(DeliveryMode.NATIVE, follow.deliveryMode)
        assertEquals(1, session.followUpCalls.size)

        actionReg.close()
        subscription.close()
    }

    @Test
    fun `old facade is invalid after plugin disable and a new generation works`() = runBlocking {
        val plugin = RuntimeTestPlugin("Reloadable")
        val bot = RuntimeTestBot()
        val attachment = BotUiCore.onBotAttached(bot)
        val target = ConversationRefImpl(attachment.botInstanceId, ConversationKind.GROUP, "g1")
        val first = runtime.resolve(plugin)
        assertTrue(first.capabilities(target).submitButtons)
        PluginLifecycleRegistry.onPluginDisabled(plugin, null)
        val closed = expectClosed { first.capabilities(target) }
        assertTrue(closed.message != null)
        val second = runtime.resolve(plugin)
        assertTrue(second.capabilities(target).submitButtons)
    }

    @Test
    fun `native command dispatch defers invokes handler with NATIVE_COMMAND and deduplicates`() = runBlocking {
        val plugin = RuntimeTestPlugin("Native")
        val ui = runtime.resolve(plugin)
        val bot = RuntimeTestBot()
        val attachment = BotUiCore.onBotAttached(bot)
        val calls = mutableListOf<CommandInvocation>()
        val commandId = CommandId("native:demo")
        val reg = ui.registerCommand(CommandSpec(
            id = commandId, displayName = "Native", triggers = listOf("native"), description = "demo",
            argumentMode = CommandArgumentMode.OPTIONAL
        ) { invocation ->
            calls += invocation
            invocation.respond(UiMessage(elements = listOf(UiElement.Text("done " + invocation.arguments))))
        })
        val surface = bot.nativeCommands as RuntimeTestSurface
        assertTrue(surface.synced.last().any { it.commandId == commandId })
        val projection = surface.synced.last().first { it.commandId == commandId }
        assertEquals("/native", projection.insertText)
        assertEquals("/native [参数]", projection.textPrompt)
        assertFalse(projection.adminOnly)
        assertFalse(projection.builtIn)
        val session = RuntimeTestSession()
        runtime.launchNativeCommand(attachment, InboundNativeCommand("n1", true, ConversationKind.GROUP, "g1", "u1", commandId, "abc", session))
        awaitRuntime { calls.size == 1 && session.respondCalls.size == 1 }
        val invocation = calls.single()
        assertEquals(CommandSource.NATIVE_COMMAND, invocation.source)
        assertEquals("abc", invocation.arguments)
        assertNull(invocation.interaction)
        assertEquals(1, session.deferCalls)
        runtime.launchNativeCommand(attachment, InboundNativeCommand("n1", true, ConversationKind.GROUP, "g1", "u1", commandId, "abc", session))
        awaitRuntime { session.rejectCalls == 1 }
        assertEquals(1, calls.size)
        reg.close()
    }

    @Test
    fun `text command path uses catalog match and reply context goes through adapter send`() = runBlocking {
        val plugin = RuntimeTestPlugin("Text")
        val ui = runtime.resolve(plugin)
        val bot = RuntimeTestBot()
        BotUiCore.onBotAttached(bot)
        val calls = mutableListOf<CommandInvocation>()
        val commandId = CommandId("text:demo")
        ui.registerCommand(CommandSpec(
            id = commandId, displayName = "Text", triggers = listOf("textcmd"), description = "demo",
            argumentMode = CommandArgumentMode.OPTIONAL
        ) { invocation ->
            calls += invocation
            invocation.respond(UiMessage(elements = listOf(UiElement.Text("reply " + invocation.arguments))))
        })
        assertTrue(runtime.handleTextMessage(bot, "g1", "u1", "m1", "/textcmd hello"))
        awaitRuntime { calls.size == 1 && bot.sentPlans.isNotEmpty() }
        assertEquals(CommandSource.TEXT, calls.single().source)
        assertEquals("hello", calls.single().arguments)
        assertEquals("m1", calls.single().eventId)
        assertTrue(bot.sentPlans.last().blocks.any { it is AdapterBlock.Text && it.text == "reply hello" })
        assertTrue(runtime.handleTextMessage(bot, "g1", "u1", "m1", "/textcmd hello"))
        delay(150)
        assertEquals(1, calls.size)
        assertEquals(false, runtime.handleTextMessage(bot, "g1", "u1", "m2", "nothing"))
    }

    @Test
    fun `action registration validates id revision ttl duplicate generation and close re-registers`() {
        val plugin = RuntimeTestPlugin("Validation")
        val ui = runtime.resolve(plugin)
        assertFailsWith<UiValidationException> { ui.registerAction(ActionSpec(ActionId("Bad Id"))) }
        assertFailsWith<UiValidationException> { ui.registerAction(ActionSpec(ActionId("valid.one"), revision = 0)) }
        assertFailsWith<UiValidationException> { ui.registerAction(ActionSpec(ActionId("valid.two"), ttl = Duration.ZERO)) }
        val first = ui.registerAction(ActionSpec(ActionId("valid.one")))
        assertFailsWith<UiValidationException> { ui.registerAction(ActionSpec(ActionId("valid.one"))) }
        first.close()
        val again = ui.registerAction(ActionSpec(ActionId("valid.one")))
        again.close()
    }

    @Test
    fun `BotUiCore attach assigns fresh opaque instance id and detach clears current`() {
        val bot = RuntimeTestBot()
        val a1 = BotUiCore.onBotAttached(bot)
        assertEquals("bot-1", a1.botInstanceId)
        assertSame(a1, BotUiCore.onBotAttached(bot))
        BotUiCore.onBotDetached(bot)
        assertNull(BotUiCore.attachmentForBot(bot))
        assertNull(BotUiCore.currentAttachment())
        val a2 = BotUiCore.onBotAttached(bot)
        assertEquals("bot-2", a2.botInstanceId)
    }

    @Test
    fun `builtins install into the shared catalog shadow plugins and only their owner can clear them`() = runBlocking {
        val plugin = RuntimeTestPlugin("Demo")
        val ui = runtime.resolve(plugin)
        ui.registerCommand(CommandSpec(
            id = CommandId("demo:help"),
            displayName = "插件帮助",
            triggers = listOf("help"),
            handler = { }
        ))
        val bot = RuntimeTestBot()
        BotUiCore.onBotAttached(bot)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val owner = Any()
        runtime.installBuiltins(owner, listOf(CommandSpec(
            id = CommandId("plumbot:help"),
            displayName = "帮助",
            triggers = listOf("help", "帮助"),
            argumentMode = CommandArgumentMode.NONE,
            caseInsensitive = true,
            handler = { calls.incrementAndGet() }
        )))

        val all = ui.commands.all()
        assertEquals("plumbot:help", all.first().id.value)
        assertTrue(all.any { it.id.value == "demo:help" })
        assertTrue(ui.commands.find(CommandId("plumbot:help"))!!.builtIn)
        val builtinProjection = (bot.nativeCommands as RuntimeTestSurface).synced.last().first { it.commandId == CommandId("plumbot:help") }
        assertTrue(builtinProjection.builtIn)
        assertEquals("/help", builtinProjection.insertText)
        assertTrue(runtime.handleTextMessage(bot, "g1", "u1", "m-help", "/help"))
        awaitRuntime { calls.get() == 1 }

        runtime.clearBuiltins(Any())
        assertTrue(ui.commands.find(CommandId("plumbot:help")) != null)
        runtime.clearBuiltins(owner)
        assertNull(ui.commands.find(CommandId("plumbot:help")))
        assertNotNull(ui.commands.find(CommandId("demo:help")))
        Unit
    }

    @Test
    fun `a builtin text command can respond through its reply context`() = runBlocking {
        val bot = RuntimeTestBot()
        BotUiCore.onBotAttached(bot)
        val owner = Any()
        val latch = CountDownLatch(1)
        val captured = java.util.concurrent.atomic.AtomicReference<CommandInvocation?>(null)
        runtime.installBuiltins(owner, listOf(CommandSpec(
            id = CommandId("plumbot:ping"),
            displayName = "Ping",
            triggers = listOf("ping"),
            argumentMode = CommandArgumentMode.NONE,
            handler = { invocation -> captured.set(invocation); latch.countDown() }
        )))

        assertTrue(runtime.handleTextMessage(bot, "g1", "u1", "m-ping", "/ping"))
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val result = captured.get()!!.respond(UiMessage(elements = listOf(UiElement.Text("pong"))))

        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        assertTrue(bot.sentPlans.any { plan -> plan.blocks.any { it is AdapterBlock.Text && it.text == "pong" } })
        runtime.clearBuiltins(owner)
        Unit
    }

    @Test
    fun `direct text plugin command gets a DIRECT target and can respond`() = runBlocking {
        val plugin = RuntimeTestPlugin("DirectPlugin")
        val ui = runtime.resolve(plugin)
        val bot = RuntimeTestBot()
        BotUiCore.onBotAttached(bot)
        val captured = java.util.concurrent.atomic.AtomicReference<CommandInvocation?>(null)
        ui.registerCommand(CommandSpec(
            id = CommandId("directplugin:demo"), displayName = "Direct", triggers = listOf("directcmd"),
            description = "demo", argumentMode = CommandArgumentMode.NONE
        ) { invocation ->
            captured.set(invocation)
            invocation.respond(UiMessage(elements = listOf(UiElement.Text("direct reply"))))
        })

        assertTrue(runtime.handleTextMessage(bot, "user-1", "user-1", "md-1", "/directcmd", ConversationKind.DIRECT))
        awaitRuntime { captured.get() != null && bot.sentPlans.isNotEmpty() }
        assertEquals(ConversationKind.DIRECT, captured.get()!!.target.kind)
        assertEquals(ConversationKind.DIRECT, bot.targets.last().kind)
        assertEquals("user-1", bot.targets.last().rawId)
        assertTrue(bot.sentPlans.last().blocks.any { it is AdapterBlock.Text && it.text == "direct reply" })
    }

    @Test
    fun `direct text never matches builtins while a plugin command still works`() = runBlocking {
        val plugin = RuntimeTestPlugin("DirectBuiltinPlugin")
        val ui = runtime.resolve(plugin)
        val bot = RuntimeTestBot()
        BotUiCore.onBotAttached(bot)
        val builtinCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val pluginCalls = java.util.concurrent.atomic.AtomicInteger(0)
        runtime.installBuiltins(Any(), listOf(CommandSpec(
            id = CommandId("plumbot:help"), displayName = "帮助", triggers = listOf("help"),
            argumentMode = CommandArgumentMode.NONE, handler = { builtinCalls.incrementAndGet() }
        )))
        ui.registerCommand(CommandSpec(
            id = CommandId("directbuiltinplugin:help"), displayName = "Plugin Help", triggers = listOf("pluginhelp"),
            argumentMode = CommandArgumentMode.NONE
        ) { pluginCalls.incrementAndGet() })

        assertFalse(runtime.handleTextMessage(bot, "user-1", "user-1", "md-b", "/help", ConversationKind.DIRECT))
        delay(150)
        assertEquals(0, builtinCalls.get())
        assertTrue(runtime.handleTextMessage(bot, "user-1", "user-1", "md-p", "/pluginhelp", ConversationKind.DIRECT))
        awaitRuntime { pluginCalls.get() == 1 }
        assertEquals(0, builtinCalls.get())
    }
}
