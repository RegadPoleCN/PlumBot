// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.ActionUsage
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandInvocation
import me.regadpole.plumbot.api.bot.ui.CommandSource
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.SendResult
import me.regadpole.plumbot.api.bot.ui.UiInteractionEvent
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.InboundInteraction
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import me.regadpole.plumbot.bot.ui.spi.UiInteractionSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val RUNTIME_TOKEN: String = "g1_" + "a".repeat(32)

private class TestInteractionEnvironment : UiInteractionEnvironment {
    override var botInstanceId: String = "bot-1"
    override var botScope: String = "scope-1"
    override var botActive: Boolean = true
    val activeVersions = mutableMapOf<String, String>()
    val actionSnapshots = mutableMapOf<String, UiActionRuntimeSnapshot>()
    val commandSnapshots = mutableMapOf<CommandId, UiCommandRuntimeSnapshot>()
    val subscriberMap = mutableMapOf<String, MutableList<(UiInteractionEvent) -> Unit>>()
    val admins = mutableSetOf<String>()

    override fun activePluginVersion(pluginKey: String): String? = activeVersions[pluginKey]
    override fun findAction(pluginKey: String, actionId: ActionId): UiActionRuntimeSnapshot? =
        actionSnapshots[pluginKey + "|" + actionId.value]

    override fun findCommand(commandId: CommandId): UiCommandRuntimeSnapshot? = commandSnapshots[commandId]
    override fun subscribers(pluginKey: String): List<(UiInteractionEvent) -> Unit> = subscriberMap[pluginKey]?.toList() ?: emptyList()
    override fun isBotAdmin(actor: ActorRef): Boolean = actor is ActorRefImpl && actor.rawUserId in admins
}

private class TestGrantStore : GrantStore {
    override var available: Boolean = true
    val records = LinkedHashMap<String, GrantRecord>()
    var findCalls = 0
    var consumeCalls = 0
    var consumeOverride: GrantConsumeFailure? = null
    var throwOnFind: Throwable? = null
    var onConsume: () -> Unit = {}

    override fun mint(requests: List<GrantMintRequest>, now: Long, maxTtlMillis: Long, maxActive: Int): List<MintedGrant> = error("unused")
    override fun find(token: String, now: Long): GrantRecord? {
        findCalls++
        throwOnFind?.let { throw it }
        val current = records[token] ?: return null
        if (current.state == GrantState.ACTIVE && now >= current.expiresAt) {
            val expired = current.copy(state = GrantState.EXPIRED)
            records[token] = expired
            return expired
        }
        return current
    }

    override fun findHash(tokenHash: String, now: Long): GrantRecord? = null
    override fun consume(token: String, now: Long): GrantConsumeResult {
        consumeCalls++
        onConsume()
        consumeOverride?.let { return GrantConsumeResult.Failure(it, records[token]) }
        val current = records[token] ?: return GrantConsumeResult.Failure(GrantConsumeFailure.NOT_FOUND)
        if (current.state == GrantState.ACTIVE && now >= current.expiresAt) {
            return GrantConsumeResult.Failure(GrantConsumeFailure.EXPIRED, current)
        }
        when (current.state) {
            GrantState.CONSUMED -> return GrantConsumeResult.Failure(GrantConsumeFailure.ALREADY_CONSUMED, current)
            GrantState.REVOKED -> return GrantConsumeResult.Failure(GrantConsumeFailure.REVOKED, current)
            GrantState.EXPIRED -> return GrantConsumeResult.Failure(GrantConsumeFailure.EXPIRED, current)
            GrantState.ACTIVE -> Unit
        }
        val next = if (current.usage == ActionUsage.ONE_SHOT) {
            current.copy(state = GrantState.CONSUMED, useCount = current.useCount + 1, lastUsedAt = now)
        } else {
            current.copy(useCount = current.useCount + 1, lastUsedAt = now)
        }
        records[token] = next
        return GrantConsumeResult.Success(next)
    }

    override fun revoke(tokenHashes: Collection<String>): Int = 0
    override fun backfillSourceMessage(tokenHashes: Collection<String>, sourceMessageRawId: String): Int = 0
    override fun cleanup(now: Long, retentionMillis: Long): Int = 0
    override fun clearCache() = Unit
}

private class TestSession : UiInteractionSession {
    val calls = mutableListOf<String>()
    var deferAction: () -> Unit = {}
    var deferFailure: Throwable? = null

    override suspend fun defer() {
        calls += "defer"
        deferAction()
        deferFailure?.let { throw it }
    }

    override suspend fun reject() {
        calls += "reject"
    }

    override suspend fun respond(message: PlannedMessage): AdapterSendResult = AdapterSendResult(true)
    override suspend fun followUp(message: PlannedMessage): AdapterSendResult = AdapterSendResult(true)
}

private class RuntimeHarness(record: GrantRecord? = null) {
    val env = TestInteractionEnvironment()
    val store = TestGrantStore()
    val auditRecords = mutableListOf<UiAuditRecord>()
    val contexts = mutableListOf<UiResponseContext>()
    val order = mutableListOf<String>()
    var clock = 1_000L
    var sendRespondCalls = 0
    var sendFollowUpCalls = 0
    val runtime: UiInteractionRuntime

    init {
        if (record != null) store.records[RUNTIME_TOKEN] = record
        val audit = UiAudit(sink = { auditRecords += it })
        runtime = UiInteractionRuntime(
            environment = env,
            grantStore = store,
            responseContextFactory = UiResponseContextFactory { req ->
                UiResponseContext(
                    target = req.target,
                    actor = req.actor,
                    eventId = req.eventId,
                    expiresAt = req.expiresAt,
                    now = { clock },
                    isValid = req.isValid,
                    sendRespond = { sendRespondCalls++; SendResult(DeliveryMode.NATIVE, null) },
                    sendFollowUp = { sendFollowUpCalls++; SendResult(DeliveryMode.NATIVE, null) }
                ).also { contexts += it }
            },
            audit = audit,
            dedup = UiEventDedup(audit = audit),
            now = { clock },
            contextTtlMillis = 60_000L
        )
        store.onConsume = { order += "consume" }
    }

    fun installSubmit(record: GrantRecord, handler: (UiInteractionEvent) -> Unit = {}) {
        env.activeVersions[record.ownerPluginKey] = record.ownerPluginVersion
        env.actionSnapshots[record.ownerPluginKey + "|" + record.actionId!!.value] = UiActionRuntimeSnapshot(
            pluginKey = record.ownerPluginKey,
            pluginVersion = record.ownerPluginVersion,
            spec = ActionSpec(
                actionId = record.actionId,
                usage = record.usage,
                binding = record.binding,
                access = record.access,
                revision = record.actionRevision ?: 1
            ),
            ttlPolicyMillis = record.ttlPolicyMillis
        )
        env.subscriberMap[record.ownerPluginKey] = mutableListOf(handler)
    }

    fun installCommand(record: GrantRecord, access: CommandAccess = CommandAccess.EVERYONE, handler: suspend (CommandInvocation) -> Unit) {
        env.activeVersions[record.ownerPluginKey] = record.ownerPluginVersion
        val id = record.commandId!!
        env.commandSnapshots[id] = UiCommandRuntimeSnapshot(id, access, record.ownerPluginKey, record.ownerPluginVersion, handler)
    }
}

private fun submitRecord(
    token: String = RUNTIME_TOKEN,
    botScope: String = "scope-1",
    ownerPluginKey: String = "plugin-owner",
    ownerPluginVersion: String = "1.0.0",
    actionId: ActionId = ActionId("act-1"),
    actionRevision: Int = 1,
    targetKind: ConversationKind = ConversationKind.GROUP,
    targetRawId: String = "group-1",
    sourceMessageRawId: String? = "message-1",
    requesterRawUserId: String? = "user-1",
    binding: ActionBinding = ActionBinding.REQUESTER_ONLY,
    usage: ActionUsage = ActionUsage.ONE_SHOT,
    access: CommandAccess = CommandAccess.EVERYONE,
    ttlPolicyMillis: Long = 60_000L,
    payloadJson: String? = """{"amount":1}""",
    state: GrantState = GrantState.ACTIVE,
    expiresAt: Long = 100_000L
) = GrantRecord(
    tokenHash = GrantTokens.hash(token), botScope = botScope,
    ownerPluginKey = ownerPluginKey, ownerPluginVersion = ownerPluginVersion,
    kind = GrantKind.SUBMIT, actionId = actionId, actionRevision = actionRevision,
    commandId = null, targetKind = targetKind, targetRawId = targetRawId,
    sourceMessageRawId = sourceMessageRawId, requesterRawUserId = requesterRawUserId,
    binding = binding, usage = usage, access = access, ttlPolicyMillis = ttlPolicyMillis,
    payloadJson = payloadJson, createdAt = 0, expiresAt = expiresAt, state = state,
    useCount = 0, lastUsedAt = null
)

private fun commandRecord(
    token: String = RUNTIME_TOKEN,
    botScope: String = "scope-1",
    ownerPluginKey: String = "plugin-owner",
    ownerPluginVersion: String = "1.0.0",
    commandId: CommandId = CommandId("cmd-1"),
    targetKind: ConversationKind = ConversationKind.GROUP,
    targetRawId: String = "group-1",
    requesterRawUserId: String? = "user-1",
    binding: ActionBinding = ActionBinding.ANY_MEMBER,
    usage: ActionUsage = ActionUsage.REUSABLE,
    access: CommandAccess = CommandAccess.EVERYONE,
    ttlPolicyMillis: Long = 60_000L,
    state: GrantState = GrantState.ACTIVE,
    expiresAt: Long = 100_000L
) = GrantRecord(
    tokenHash = GrantTokens.hash(token), botScope = botScope,
    ownerPluginKey = ownerPluginKey, ownerPluginVersion = ownerPluginVersion,
    kind = GrantKind.RUN_COMMAND, actionId = null, actionRevision = null,
    commandId = commandId, targetKind = targetKind, targetRawId = targetRawId,
    sourceMessageRawId = null, requesterRawUserId = requesterRawUserId,
    binding = binding, usage = usage, access = access, ttlPolicyMillis = ttlPolicyMillis,
    payloadJson = null, createdAt = 0, expiresAt = expiresAt, state = state,
    useCount = 0, lastUsedAt = null
)

private fun inbound(
    token: String = RUNTIME_TOKEN,
    eventId: String = "ev-1",
    stable: Boolean = true,
    conv: String = "group-1",
    actor: String = "user-1",
    session: TestSession = TestSession()
) = InboundInteraction(eventId, stable, ConversationKind.GROUP, conv, actor, token, "message-1", session)

class UiInteractionRuntimeTest {
    @Test
    fun inboundReferencesBindToTheAdapterInstanceThatDeliveredTheInteraction() = runBlocking {
        val record = submitRecord()
        val h = RuntimeHarness(record)
        val events = mutableListOf<UiInteractionEvent>()
        h.installSubmit(record) { events += it }

        val out = h.runtime.handleInteraction(inbound(), "bot-old")

        assertEquals(UiInteractionOutcome.Dispatched("ev-1"), out)
        assertEquals("bot-old", (events.single().target as ConversationRefImpl).botInstanceId)
        assertEquals("bot-old", (events.single().actor as ActorRefImpl).botInstanceId)
        assertEquals("bot-old", (events.single().message as MessageRefImpl).botInstanceId)
    }

    @Test
    fun submitHappyPathConsumesDefersThenDispatchesToSubscribers() = runBlocking {
        val record = submitRecord()
        val h = RuntimeHarness(record)
        val events = mutableListOf<UiInteractionEvent>()
        h.installSubmit(record) { events += it; h.order += "dispatch" }
        val session = TestSession()
        session.deferAction = { h.order += "defer" }
        val out = h.runtime.handleInteraction(inbound(session = session))

        assertEquals(UiInteractionOutcome.Dispatched("ev-1"), out)
        assertEquals(1, h.store.consumeCalls)
        assertEquals(listOf("defer"), session.calls)
        assertEquals(listOf("consume", "defer", "dispatch"), h.order)
        assertEquals(GrantState.CONSUMED, h.store.records[RUNTIME_TOKEN]!!.state)
        assertEquals(1, events.size)
        assertEquals(ActionId("act-1"), events.single().actionId)
        assertNotNull(events.single().payload)
        assertNotNull(events.single().message)
        assertEquals("ev-1", events.single().eventId)
        assertEquals(1, h.contexts.size)
        assertTrue(events.single().context is UiResponseContext)
    }

    @Test
    fun duplicateEventIdIsRejectedBeforeStoreLookupAndDoesNotConsume() = runBlocking {
        val record = submitRecord()
        val h = RuntimeHarness(record)
        var count = 0
        h.installSubmit(record) { count++ }
        val first = h.runtime.handleInteraction(inbound())
        val afterFirstCalls = h.store.consumeCalls
        val secondSession = TestSession()
        val second = h.runtime.handleInteraction(inbound(session = secondSession))

        assertIs<UiInteractionOutcome.Dispatched>(first)
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.DUPLICATE), second)
        assertEquals(listOf("reject"), secondSession.calls)
        assertEquals(afterFirstCalls, h.store.consumeCalls)
        assertEquals(1, count)
        assertTrue(h.auditRecords.any { it.code == UiAuditCode.INTERACTION_DUPLICATE })
    }

    @Test
    fun invalidTokenRejectsWithoutStoreOrConsume() = runBlocking {
        val h = RuntimeHarness(submitRecord())
        val session = TestSession()
        val out = h.runtime.handleInteraction(inbound(token = "not-a-token", session = session))
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.INVALID_TOKEN), out)
        assertEquals(listOf("reject"), session.calls)
        assertEquals(0, h.store.findCalls)
        assertEquals(0, h.store.consumeCalls)
    }

    @Test
    fun unknownGrantAndStoreUnavailableAreFailClosed() = runBlocking {
        val h = RuntimeHarness()
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.UNKNOWN_GRANT), h.runtime.handleInteraction(inbound()))
        val h2 = RuntimeHarness(submitRecord())
        h2.store.available = false
        val session = TestSession()
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.STORAGE_UNAVAILABLE), h2.runtime.handleInteraction(inbound(session = session)))
        assertEquals(listOf("reject"), session.calls)
        assertEquals(0, h2.store.findCalls)
    }

    @Test
    fun scopeAndTargetMismatchRejectBeforeConsume() = runBlocking {
        val h = RuntimeHarness(submitRecord())
        h.env.botScope = "other-scope"
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.SCOPE_MISMATCH), h.runtime.handleInteraction(inbound()))
        val h2 = RuntimeHarness(submitRecord())
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.TARGET_MISMATCH), h2.runtime.handleInteraction(inbound(conv = "other-group")))
        assertEquals(0, h.store.consumeCalls); assertEquals(0, h2.store.consumeCalls)
    }

    @Test
    fun pluginAndActionChecksRejectWithSpecificReasons() = runBlocking {
        val record = submitRecord()
        val disabled = RuntimeHarness(record)
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.PLUGIN_DISABLED), disabled.runtime.handleInteraction(inbound()))

        val unavailable = RuntimeHarness(record)
        unavailable.env.activeVersions["plugin-owner"] = "1.0.0"
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.ACTION_UNAVAILABLE), unavailable.runtime.handleInteraction(inbound()))

        val changed = RuntimeHarness(record)
        changed.installSubmit(record) {}
        changed.env.activeVersions["plugin-owner"] = "2.0.0"
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.ACTION_CHANGED), changed.runtime.handleInteraction(inbound()))

        val noSub = RuntimeHarness(record)
        noSub.installSubmit(record) {}
        noSub.env.subscriberMap["plugin-owner"] = mutableListOf()
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.NO_SUBSCRIBER), noSub.runtime.handleInteraction(inbound()))
    }

    @Test
    fun grantStateAndRequesterBindingAreChecked() = runBlocking {
        for (state in listOf(GrantState.EXPIRED, GrantState.CONSUMED, GrantState.REVOKED)) {
            val record = submitRecord(state = state, expiresAt = 1_000_000L)
            val h = RuntimeHarness(record)
            h.installSubmit(record) {}
            val expected = when (state) { GrantState.EXPIRED -> UiRejectionReason.EXPIRED; GrantState.CONSUMED -> UiRejectionReason.CONSUMED; else -> UiRejectionReason.REVOKED }
            assertEquals(UiInteractionOutcome.Rejected(expected), h.runtime.handleInteraction(inbound()))
        }
        val expiredRecord = submitRecord(expiresAt = 1_000L)
        val expired = RuntimeHarness(expiredRecord)
        expired.installSubmit(expiredRecord) {}
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.EXPIRED), expired.runtime.handleInteraction(inbound()))
        val bindingRecord = submitRecord()
        val binding = RuntimeHarness(bindingRecord)
        binding.installSubmit(bindingRecord) {}
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.BINDING_MISMATCH), binding.runtime.handleInteraction(inbound(actor = "someone-else")))
    }

    @Test
    fun botAdminAccessIsCheckedAgainstHostAdmins() = runBlocking {
        val record = submitRecord(access = CommandAccess.BOT_ADMIN)
        val h = RuntimeHarness(record)
        h.installSubmit(record) {}
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.PERMISSION_DENIED), h.runtime.handleInteraction(inbound()))
        h.env.admins += "user-1"
        assertEquals(UiInteractionOutcome.Dispatched("ev-2"), h.runtime.handleInteraction(inbound(eventId = "ev-2")))
    }

    @Test
    fun corruptPayloadRejectsBeforeConsume() = runBlocking {
        val h = RuntimeHarness(submitRecord(payloadJson = "not json"))
        h.installSubmit(h.store.records[RUNTIME_TOKEN]!!) {}
        val out = h.runtime.handleInteraction(inbound())
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.GRANT_CORRUPT), out)
        assertEquals(0, h.store.consumeCalls)
        assertTrue(h.auditRecords.any { it.code == UiAuditCode.GRANT_CORRUPT })
    }

    @Test
    fun consumeRaceFailureIsRejectedAndAudited() = runBlocking {
        val record = submitRecord()
        val h = RuntimeHarness(record)
        h.installSubmit(record) {}
        h.store.consumeOverride = GrantConsumeFailure.ALREADY_CONSUMED
        val session = TestSession()
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.CONSUMED), h.runtime.handleInteraction(inbound(session = session)))
        assertEquals(listOf("reject"), session.calls)
        assertTrue(h.auditRecords.any { it.code == UiAuditCode.ACTION_REJECT && it.reason == UiRejectionReason.CONSUMED })
    }

    @Test
    fun deferFailureAfterConsumeStillDispatchesAndAudits() = runBlocking {
        val record = submitRecord()
        val h = RuntimeHarness(record)
        var dispatched = 0
        h.installSubmit(record) { dispatched++ }
        val session = TestSession()
        session.deferFailure = IllegalStateException("defer failed")
        assertEquals(UiInteractionOutcome.Dispatched("ev-1"), h.runtime.handleInteraction(inbound(session = session)))
        assertEquals(1, dispatched)
        assertTrue(h.auditRecords.any { it.code == UiAuditCode.INTERACTION_DEFER_ERROR })
    }

    @Test
    fun subscriberFailureIsIsolatedAndOtherSubscribersContinue() = runBlocking {
        val record = submitRecord()
        val h = RuntimeHarness(record)
        h.installSubmit(record) {}
        var seen = 0
        h.env.subscriberMap["plugin-owner"] = mutableListOf(
            { throw IllegalStateException("boom") },
            { seen++ }
        )
        assertEquals(UiInteractionOutcome.Dispatched("ev-1"), h.runtime.handleInteraction(inbound()))
        assertEquals(1, seen)
        assertTrue(h.auditRecords.any { it.code == UiAuditCode.ACTION_HANDLER_ERROR })
    }

    @Test
    fun runCommandBuildsCardButtonInvocationWithInteractionContext() = runBlocking {
        val record = commandRecord()
        val h = RuntimeHarness(record)
        var invocation: CommandInvocation? = null
        h.installCommand(record) { invocation = it }
        val session = TestSession()
        val out = h.runtime.handleInteraction(inbound(session = session))
        assertEquals(UiInteractionOutcome.Dispatched("ev-1"), out)
        assertEquals(listOf("defer"), session.calls)
        val inv = invocation!!
        assertEquals(CommandId("cmd-1"), inv.commandId)
        assertEquals("", inv.arguments)
        assertEquals(CommandSource.CARD_BUTTON, inv.source)
        assertEquals("ev-1", inv.eventId)
        assertNotNull(inv.interaction)
        val result = inv.respond(UiMessage(title = "yes"))
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        assertEquals(1, h.sendRespondCalls)
    }

    @Test
    fun runCommandUsesCurrentCommandAccessAndValidity() = runBlocking {
        val record = commandRecord(access = CommandAccess.EVERYONE)
        val h = RuntimeHarness(record)
        h.installCommand(record, access = CommandAccess.BOT_ADMIN) {}
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.PERMISSION_DENIED), h.runtime.handleInteraction(inbound()))
        assertEquals(0, h.store.consumeCalls)

        val invalid = RuntimeHarness(record)
        invalid.env.activeVersions["plugin-owner"] = "1.0.0"
        assertEquals(UiInteractionOutcome.Rejected(UiRejectionReason.COMMAND_INVALID), invalid.runtime.handleInteraction(inbound()))
    }

    @Test
    fun closingPluginContextsAndBotContextsClosesResponseContexts() = runBlocking {
        val record = submitRecord()
        val h = RuntimeHarness(record)
        h.installSubmit(record) {}
        h.runtime.handleInteraction(inbound())
        val ctx = h.contexts.single()
        h.runtime.closeContextsForPlugin("plugin-owner")
        assertEquals(UiResponseState.CLOSED, ctx.state)
        assertFailsWith<me.regadpole.plumbot.api.exception.UiInteractionClosedException> { ctx.respond(UiMessage(title = "x")) }

        val record2 = submitRecord()
        val h2 = RuntimeHarness(record2)
        h2.installSubmit(record2) {}
        h2.runtime.handleInteraction(inbound())
        h2.runtime.closeAllContexts()
        assertEquals(UiResponseState.CLOSED, h2.contexts.single().state)
    }
}
