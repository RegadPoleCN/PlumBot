// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.CancellationException
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiInteractionClosedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandInvocation
import me.regadpole.plumbot.api.bot.ui.CommandSource
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.ConversationRef
import me.regadpole.plumbot.api.bot.ui.InteractionContext
import me.regadpole.plumbot.api.bot.ui.JsonValue
import me.regadpole.plumbot.api.bot.ui.SendResult
import me.regadpole.plumbot.api.bot.ui.UiInteractionEvent
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.bot.ui.spi.InboundInteraction
import me.regadpole.plumbot.bot.ui.spi.UiInteractionSession
import java.util.concurrent.CopyOnWriteArrayList

/** What the currently registered action looks like at validation time. */
internal data class UiActionRuntimeSnapshot(
    val pluginKey: String,
    val pluginVersion: String,
    val spec: ActionSpec,
    /** The effective number passed when minting: spec.ttl coerced by the configured default/max policy. */
    val ttlPolicyMillis: Long
)

/** What the target command looks like at validation time. */
internal data class UiCommandRuntimeSnapshot(
    val commandId: CommandId,
    val access: CommandAccess,
    val pluginKey: String,
    val pluginVersion: String,
    val handler: suspend (CommandInvocation) -> Unit,
    /** Built-in commands belong to the core catalog, not a plugin generation. */
    val builtin: Boolean = false
)

/** Read-only view of dynamically changing host state (implemented by the BotUi runtime in C09). */
internal interface UiInteractionEnvironment {
    val botInstanceId: String
    val botScope: String
    val botActive: Boolean
    fun activePluginVersion(pluginKey: String): String?
    fun findAction(pluginKey: String, actionId: ActionId): UiActionRuntimeSnapshot?
    fun findCommand(commandId: CommandId): UiCommandRuntimeSnapshot?
    fun subscribers(pluginKey: String): List<(UiInteractionEvent) -> Unit>
    fun isBotAdmin(actor: ActorRef): Boolean
}

internal data class UiResponseContextRequest(
    val target: ConversationRef,
    val actor: ActorRef,
    val eventId: String,
    val expiresAt: Long,
    val pluginKeys: Set<String>,
    val isValid: () -> Boolean,
    val session: UiInteractionSession? = null,
    val senderPluginKey: String = "",
    val senderPluginVersion: String = ""
)

internal fun interface UiResponseContextFactory {
    fun create(request: UiResponseContextRequest): UiResponseContext
}

internal sealed interface UiInteractionOutcome {
    data class Dispatched(val eventId: String) : UiInteractionOutcome
    data class Rejected(val reason: UiRejectionReason) : UiInteractionOutcome
}

/**
 * §8.2 validation and §8.4 response-context owner for a card interaction (SUBMIT / RUN_COMMAND).
 *
 * The pipeline is intentionally fail-closed: every rejection rejects the adapter session,
 * writes an audit reason and never consumes a grant unless all checks up to step 7 passed.
 */
internal class UiInteractionRuntime(
    private val environment: UiInteractionEnvironment,
    private val grantStore: GrantStore,
    private val responseContextFactory: UiResponseContextFactory,
    private val audit: UiAudit = UiAudit(),
    private val dedup: UiEventDedup = UiEventDedup(audit = audit),
    private val now: () -> Long = System::currentTimeMillis,
    contextTtlMillis: Long = 5 * 60 * 1000L,
    maxPayloadBytes: Int = 8192
) {
    private class ContextHandle(val context: UiResponseContext, val pluginKeys: Set<String>)

    private val contexts = CopyOnWriteArrayList<ContextHandle>()

    @Volatile private var contextTtlMillis: Long = contextTtlMillis
    @Volatile private var maxPayloadBytes: Int = maxPayloadBytes

    /** Applies a reloaded bot-ui snapshot to contexts created after this point. */
    fun reconfigure(contextTtlMillis: Long, maxPayloadBytes: Int) {
        require(contextTtlMillis > 0) { "contextTtlMillis must be positive" }
        require(maxPayloadBytes > 0) { "maxPayloadBytes must be positive" }
        this.contextTtlMillis = contextTtlMillis
        this.maxPayloadBytes = maxPayloadBytes
    }

    /** Called when a plugin is disabled/reloaded: close every context it owns. */
    fun closeContextsForPlugin(pluginKey: String) {
        for (handle in contexts) {
            if (pluginKey in handle.pluginKeys) {
                handle.context.close()
                contexts.remove(handle)
            }
        }
    }

    /** Called when the bot stops. */
    fun closeAllContexts() {
        for (handle in contexts) {
            handle.context.close()
        }
        contexts.clear()
    }

    /** Drops contexts that can never respond again, so a long-lived runtime does not accumulate them. */
    fun purgeClosedAndExpired(now: Long) {
        for (handle in contexts) {
            if (handle.context.isClosed || now >= handle.context.expiresAt) {
                handle.context.close()
                contexts.remove(handle)
            }
        }
    }

    suspend fun handleInteraction(
        inbound: InboundInteraction,
        botInstanceId: String = environment.botInstanceId
    ): UiInteractionOutcome {
        val startedAt = now()
        var claimed = false
        if (inbound.eventIdStable) {
            when (dedup.tryBegin(botInstanceId, inbound.eventId, startedAt)) {
                UiDedupeResult.ACQUIRED -> claimed = true
                UiDedupeResult.DUPLICATE -> return reject(inbound, UiRejectionReason.DUPLICATE, UiAuditCode.INTERACTION_DUPLICATE)
                UiDedupeResult.FULL -> return reject(inbound, UiRejectionReason.DEDUPE_FULL, UiAuditCode.INTERACTION_DUPLICATE)
            }
        } else {
            audit.emit(UiAuditRecord(UiAuditCode.INTERACTION_UNSTABLE))
        }
        try {
            return process(inbound, botInstanceId, startedAt)
        } finally {
            if (claimed) dedup.complete(botInstanceId, inbound.eventId)
        }
    }

    private suspend fun process(inbound: InboundInteraction, botInstanceId: String, startedAt: Long): UiInteractionOutcome {
        val token = inbound.actionToken
        if (!GrantTokens.isValidFormat(token)) return reject(inbound, UiRejectionReason.INVALID_TOKEN)

        val storeAvailable = try {
            grantStore.available
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            false
        }
        if (!storeAvailable) {
            audit.emit(UiAuditRecord(UiAuditCode.GRANT_STORE_ERROR))
            return reject(inbound, UiRejectionReason.STORAGE_UNAVAILABLE)
        }

        val record = try {
            grantStore.find(token, startedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            audit.emit(UiAuditRecord(UiAuditCode.GRANT_STORE_ERROR))
            return reject(inbound, UiRejectionReason.STORAGE_UNAVAILABLE)
        } ?: return reject(inbound, UiRejectionReason.UNKNOWN_GRANT)

        if (record.botScope != environment.botScope) return reject(inbound, UiRejectionReason.SCOPE_MISMATCH, record = record)
        if (record.targetKind != inbound.conversationKind || record.targetRawId != inbound.rawConversationId) {
            return reject(inbound, UiRejectionReason.TARGET_MISMATCH, record = record)
        }

        val payload = try {
            record.payloadJson?.let { UiJsonCodec.decodeAndValidate(it, maxPayloadBytes) }
        } catch (e: UiValidationException) {
            audit.emit(auditRecord(UiAuditCode.GRANT_CORRUPT, record))
            return reject(inbound, UiRejectionReason.GRANT_CORRUPT, record = record)
        } catch (e: Throwable) {
            audit.emit(auditRecord(UiAuditCode.GRANT_CORRUPT, record))
            return reject(inbound, UiRejectionReason.GRANT_CORRUPT, record = record)
        }

        val conversationRef = ConversationRefImpl(botInstanceId, inbound.conversationKind, inbound.rawConversationId)
        val actorRef = ActorRefImpl(botInstanceId, inbound.rawActorId)

        var actionSnapshot: UiActionRuntimeSnapshot? = null
        var commandSnapshot: UiCommandRuntimeSnapshot? = null
        var subscribers: List<(UiInteractionEvent) -> Unit> = emptyList()

        when (record.kind) {
            GrantKind.SUBMIT -> {
                val activeVersion = environment.activePluginVersion(record.ownerPluginKey)
                    ?: return reject(inbound, UiRejectionReason.PLUGIN_DISABLED, record = record)
                if (activeVersion != record.ownerPluginVersion) {
                    return reject(inbound, UiRejectionReason.ACTION_CHANGED, record = record)
                }
                val actionId = record.actionId ?: return reject(inbound, UiRejectionReason.ACTION_CHANGED, record = record)
                val snapshot = environment.findAction(record.ownerPluginKey, actionId)
                    ?: return reject(inbound, UiRejectionReason.ACTION_UNAVAILABLE, record = record)
                if (snapshot.pluginKey != record.ownerPluginKey ||
                    snapshot.pluginVersion != record.ownerPluginVersion ||
                    snapshot.spec.revision != record.actionRevision ||
                    snapshot.spec.usage != record.usage ||
                    snapshot.spec.binding != record.binding ||
                    snapshot.spec.access != record.access ||
                    snapshot.ttlPolicyMillis != record.ttlPolicyMillis
                ) {
                    return reject(inbound, UiRejectionReason.ACTION_CHANGED, record = record)
                }
                val currentSubscribers = environment.subscribers(record.ownerPluginKey)
                if (currentSubscribers.isEmpty()) return reject(inbound, UiRejectionReason.NO_SUBSCRIBER, record = record)
                actionSnapshot = snapshot
                subscribers = currentSubscribers
            }

            GrantKind.RUN_COMMAND -> {
                val activeVersion = environment.activePluginVersion(record.ownerPluginKey)
                    ?: return reject(inbound, UiRejectionReason.PLUGIN_DISABLED, record = record)
                if (activeVersion != record.ownerPluginVersion) {
                    return reject(inbound, UiRejectionReason.ACTION_CHANGED, record = record)
                }
                val commandId = record.commandId ?: return reject(inbound, UiRejectionReason.COMMAND_INVALID, record = record)
                val command = environment.findCommand(commandId)
                    ?: return reject(inbound, UiRejectionReason.COMMAND_INVALID, record = record)
                // RunCommand is a shortcut, not a copy of the target registration: cross-plugin targets
                // are allowed and permission is the target command's current access (§7.6).
                if (!command.builtin) {
                    val commandVersion = environment.activePluginVersion(command.pluginKey)
                        ?: return reject(inbound, UiRejectionReason.COMMAND_INVALID, record = record)
                    if (commandVersion != command.pluginVersion) return reject(inbound, UiRejectionReason.COMMAND_INVALID, record = record)
                }
                commandSnapshot = command
            }
        }

        when (record.state) {
            GrantState.ACTIVE -> Unit
            GrantState.EXPIRED -> return reject(inbound, UiRejectionReason.EXPIRED, record = record)
            GrantState.CONSUMED -> return reject(inbound, UiRejectionReason.CONSUMED, record = record)
            GrantState.REVOKED -> return reject(inbound, UiRejectionReason.REVOKED, record = record)
        }
        if (startedAt >= record.expiresAt) return reject(inbound, UiRejectionReason.EXPIRED, record = record)

        if (record.binding == me.regadpole.plumbot.api.bot.ui.ActionBinding.REQUESTER_ONLY &&
            record.requesterRawUserId != inbound.rawActorId
        ) {
            return reject(inbound, UiRejectionReason.BINDING_MISMATCH, record = record)
        }

        val requiredAccess = when (record.kind) {
            GrantKind.SUBMIT -> record.access
            GrantKind.RUN_COMMAND -> commandSnapshot!!.access
        }
        if (requiredAccess == CommandAccess.BOT_ADMIN) {
            val admin = try {
                environment.isBotAdmin(actorRef)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                false
            }
            if (!admin) return reject(inbound, UiRejectionReason.PERMISSION_DENIED, record = record)
        }

        val consumeOutcome = try {
            grantStore.consume(token, startedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            audit.emit(auditRecord(UiAuditCode.GRANT_STORE_ERROR, record))
            return reject(inbound, UiRejectionReason.STORAGE_UNAVAILABLE, record = record)
        }
        val consumedRecord = when (consumeOutcome) {
            is GrantConsumeResult.Success -> consumeOutcome.record
            is GrantConsumeResult.Failure -> {
                val reason = when (consumeOutcome.reason) {
                    GrantConsumeFailure.INVALID_TOKEN -> UiRejectionReason.INVALID_TOKEN
                    GrantConsumeFailure.NOT_FOUND -> UiRejectionReason.UNKNOWN_GRANT
                    GrantConsumeFailure.EXPIRED -> UiRejectionReason.EXPIRED
                    GrantConsumeFailure.ALREADY_CONSUMED -> UiRejectionReason.CONSUMED
                    GrantConsumeFailure.REVOKED -> UiRejectionReason.REVOKED
                    GrantConsumeFailure.NOT_ACTIVE -> UiRejectionReason.NOT_ACTIVE
                }
                return reject(inbound, reason, record = record)
            }
        }

        try {
            inbound.session.defer()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // The grant is already consumed; there is no rollback. Still dispatch.
            audit.emit(auditRecord(UiAuditCode.INTERACTION_DEFER_ERROR, consumedRecord))
        }

        val contextPluginKey = when (record.kind) {
            GrantKind.SUBMIT -> record.ownerPluginKey
            GrantKind.RUN_COMMAND -> commandSnapshot!!.pluginKey
        }
        val contextPluginVersion = when (record.kind) {
            GrantKind.SUBMIT -> record.ownerPluginVersion
            GrantKind.RUN_COMMAND -> commandSnapshot!!.pluginVersion
        }
        val builtinContext = record.kind == GrantKind.RUN_COMMAND && commandSnapshot?.builtin == true
        val request = UiResponseContextRequest(
            target = conversationRef,
            actor = actorRef,
            eventId = inbound.eventId,
            expiresAt = startedAt + contextTtlMillis,
            pluginKeys = setOf(contextPluginKey),
            isValid = {
                environment.botActive &&
                    (builtinContext || environment.activePluginVersion(contextPluginKey) == contextPluginVersion)
            },
            session = inbound.session,
            senderPluginKey = contextPluginKey,
            senderPluginVersion = contextPluginVersion
        )
        val context = responseContextFactory.create(request)
        contexts.add(ContextHandle(context, request.pluginKeys))

        return when (record.kind) {
            GrantKind.SUBMIT -> {
                val event = UiInteractionEventImpl(
                    target = conversationRef,
                    actor = actorRef,
                    actionId = record.actionId!!,
                    payload = payload,
                    message = inbound.rawSourceMessageId?.let { MessageRefImpl(botInstanceId, conversationRef, it) },
                    eventId = inbound.eventId,
                    context = context
                )
                for (subscriber in subscribers) {
                    try {
                        subscriber(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        audit.emit(auditRecord(UiAuditCode.ACTION_HANDLER_ERROR, record))
                    }
                }
                UiInteractionOutcome.Dispatched(inbound.eventId)
            }

            GrantKind.RUN_COMMAND -> {
                val command = commandSnapshot!!
                val invocation = UiCardCommandInvocation(
                    commandId = command.commandId,
                    arguments = "",
                    target = conversationRef,
                    actor = actorRef,
                    eventId = inbound.eventId,
                    source = CommandSource.CARD_BUTTON,
                    interaction = context
                )
                try {
                    command.handler(invocation)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    audit.emit(UiAuditRecord(UiAuditCode.COMMAND_ERROR, commandId = command.commandId, pluginKey = command.pluginKey, pluginVersion = command.pluginVersion))
                }
                UiInteractionOutcome.Dispatched(inbound.eventId)
            }
        }
    }

    private suspend fun reject(
        inbound: InboundInteraction,
        reason: UiRejectionReason,
        code: UiAuditCode = UiAuditCode.ACTION_REJECT,
        record: GrantRecord? = null
    ): UiInteractionOutcome {
        try {
            inbound.session.reject()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Best-effort per §8.2: rejection is still recorded and returned.
        }
        audit.emit(
            UiAuditRecord(
                code = code,
                reason = reason,
                actionId = record?.actionId,
                commandId = record?.commandId,
                pluginKey = record?.ownerPluginKey,
                pluginVersion = record?.ownerPluginVersion
            )
        )
        return UiInteractionOutcome.Rejected(reason)
    }
}

private fun auditRecord(code: UiAuditCode, record: GrantRecord?): UiAuditRecord = UiAuditRecord(
    code = code,
    actionId = record?.actionId,
    commandId = record?.commandId,
    pluginKey = record?.ownerPluginKey,
    pluginVersion = record?.ownerPluginVersion
)

private class UiInteractionEventImpl(
    override val target: ConversationRef,
    override val actor: ActorRef,
    override val actionId: ActionId,
    override val payload: JsonValue?,
    override val message: me.regadpole.plumbot.api.bot.ui.MessageRef?,
    override val eventId: String,
    override val context: InteractionContext
) : UiInteractionEvent

internal class UiCardCommandInvocation(
    override val commandId: CommandId,
    override val arguments: String,
    override val target: ConversationRef,
    override val actor: ActorRef,
    override val eventId: String,
    override val source: CommandSource,
    override val interaction: InteractionContext?
) : CommandInvocation {
    override suspend fun respond(message: UiMessage): SendResult =
        (interaction ?: throw UiInteractionClosedException("当前命令调用没有交互上下文")).respond(message)

    override suspend fun followUp(message: UiMessage): SendResult =
        (interaction ?: throw UiInteractionClosedException("当前命令调用没有交互上下文")).followUp(message)
}
