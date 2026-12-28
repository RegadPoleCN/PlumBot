// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.Action
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.ActionUsage
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.ImageSource
import me.regadpole.plumbot.api.bot.ui.SendResult
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.api.bot.ui.UiWarning
import me.regadpole.plumbot.api.bot.ui.UiWarningCode
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.BotUiAdapter
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage as AdapterPlannedMessage
import me.regadpole.plumbot.bot.ui.spi.UiConversationHandle
import kotlinx.coroutines.CancellationException
import java.io.File

/** Everything the UI send pipeline needs in order to mint callback grants for one send. */
internal data class UiSendGrantContext(
    val store: GrantStore,
    val botScope: String,
    val senderPluginKey: String,
    val senderPluginVersion: String,
    val defaultActionTtlMillis: Long = UiGrantDefaults.DEFAULT_TTL_MILLIS,
    val maxActionTtlMillis: Long = UiGrantDefaults.MAX_TTL_MILLIS,
    val maxActive: Int = UiGrantDefaults.MAX_ACTIVE,
    val now: () -> Long = System::currentTimeMillis,
    val commandAccess: (CommandId) -> CommandAccess? = { null }
)

/** Terminal of one UI send. Interaction replies use the adapter's session; direct sends use adapter.send. */
internal fun interface UiTerminalSend {
    suspend fun send(message: AdapterPlannedMessage): AdapterSendResult
}

/**
 * The one send entry point. It owns two deliberately separate lanes:
 *
 * - the UI message path: effective capabilities -> UiValidator -> UiPlanner -> adapter send;
 * - the Legacy lane used only by old PlumBotAPI methods: argument passthrough to old IBot
 *   primitives, preserving every old empty-string, colour-code, mention and asImage quirk.
 *
 * The Legacy lane never constructs a UiMessage and never touches validator/planner/grant.
 */
internal object UiSendPipeline {

    // ---- Legacy lane (old PlumBotAPI only) ----

    fun legacySendGroupMessage(bot: IBot, groupId: String, message: String, asImage: Boolean) =
        bot.sendMsg(isGroup = true, targetId = groupId, message = message, isPic = asImage)

    fun legacySendUserMessage(bot: IBot, userId: String, message: String, asImage: Boolean) =
        bot.sendMsg(isGroup = false, targetId = userId, message = message, isPic = asImage)

    fun legacySendGroupMessageAt(bot: IBot, groupId: String, userId: String, message: String) =
        bot.sendGroupMsgAt(groupId, userId, message)

    fun legacySendGroupMessageAtAll(bot: IBot, groupId: String, message: String) =
        bot.sendGroupMsgAtAll(groupId, message)

    fun legacySendGroupImage(bot: IBot, groupId: String, imageFile: File): Boolean =
        bot.sendGroupImage(groupId, imageFile)

    fun legacySendGroupImage(bot: IBot, groupId: String, imageBytes: ByteArray): Boolean =
        bot.sendGroupImage(groupId, imageBytes)

    // ---- UI message path ----

    /**
     * Validates, plans and sends one UI message. No grant store exists in this stage: passing
     * grantStoreAvailable=false keeps submit/run-command capabilities unavailable, which makes
     * UiPlanner either reject Submit or degrade RunCommand to text as specified in §6.3.
     */
    suspend fun sendUiMessage(
        adapter: BotUiAdapter,
        target: UiConversationHandle,
        message: UiMessage,
        requester: ActorRef? = null,
        configuredCapabilities: UiCapabilities? = null,
        targetCapabilities: UiCapabilities? = null,
        configuredLimits: UiLimits? = null,
        grantStoreAvailable: Boolean = false,
        commandExists: (CommandId) -> Boolean = { false },
        actionSpec: (ActionId) -> ActionSpec? = { null },
        policy: UiPlannerPolicy = UiPlannerPolicy(),
        grants: UiSendGrantContext? = null,
        terminal: UiTerminalSend? = null
    ): SendResult {
        val capabilities = UiCapabilitiesResolver.resolve(
            adapterCapabilities = adapter.capabilities(target),
            configuredCapabilities = configuredCapabilities,
            targetCapabilities = targetCapabilities,
            configuredLimits = configuredLimits,
            grantStoreAvailable = grantStoreAvailable
        )
        val validated = UiValidator.validate(
            message,
            UiValidationContext(capabilities, requester, commandExists, actionSpec)
        )
        val planned = UiPlanner.plan(validated, capabilities, policy)
        val grantContext = if (planned.needsGrant) {
            grants ?: throw UiUnsupportedException("当前阶段尚无 grant 存储，不能发送回调按钮", "submitButtons")
        } else null
        var mintedGrants: List<MintedGrant> = emptyList()
        if (grantContext != null) {
            mintedGrants = try {
                grantContext.store.mint(
                    buildMintRequests(planned, target, requester, actionSpec, grantContext),
                    grantContext.now(),
                    maxTtlMillis = grantContext.maxActionTtlMillis,
                    maxActive = grantContext.maxActive
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw BotMessageSendException(e.message ?: "动作授权创建失败", e)
            }
        }
        val tokenHashes = mintedGrants.map { it.record.tokenHash }
        fun rollbackGrants() {
            if (tokenHashes.isNotEmpty()) runCatching { grantContext?.store?.revoke(tokenHashes) }
        }
        val adapterMessage = toAdapterMessage(planned, mintedGrants)
        val result = try {
            terminal?.send(adapterMessage) ?: adapter.send(target, adapterMessage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BotMessageSendException) {
            rollbackGrants()
            throw e
        } catch (e: Throwable) {
            rollbackGrants()
            throw BotMessageSendException(e.message ?: "UI 消息发送失败", e)
        }
        if (!result.accepted) {
            rollbackGrants()
            throw BotMessageSendException("适配器未接受 UI 消息")
        }
        if (mintedGrants.isNotEmpty() && result.rawMessageId != null) {
            runCatching { grantContext?.store?.backfillSourceMessage(tokenHashes, result.rawMessageId) }
        }
        val ttlWarnings = if (mintedGrants.any { it.ttlClamped }) {
            listOf(UiWarning(UiWarningCode.GRANT_TTL_CLAMPED, "动作有效期超过上限，已按 max-ttl 截断"))
        } else emptyList()
        val warnings = (planned.warnings + ttlWarnings + result.warnings).distinctBy { it.code to it.message }
        val mode = if (planned.deliveryMode == DeliveryMode.DEGRADED ||
            result.deliveryMode == DeliveryMode.DEGRADED
        ) DeliveryMode.DEGRADED else DeliveryMode.NATIVE
        val messageRef = result.rawMessageId?.let { raw ->
            MessageRefImpl(target.botInstanceId, target.ref as ConversationRefImpl, raw)
        }
        return SendResult(deliveryMode = mode, messageRef = messageRef, warnings = warnings)
    }

    private fun buildMintRequests(
        planned: me.regadpole.plumbot.internal.ui.PlannedMessage,
        target: UiConversationHandle,
        requester: ActorRef?,
        actionSpec: (ActionId) -> ActionSpec?,
        context: UiSendGrantContext
    ): List<GrantMintRequest> {
        val requests = mutableListOf<GrantMintRequest>()
        val targetKind = target.kind
        val targetRawId = (target.ref as ConversationRefImpl).rawId
        for (row in planned.actionRows) {
            for (action in row.actions) {
                when (action) {
                    is Action.Submit -> {
                        val spec = actionSpec(action.actionId)
                            ?: throw UiValidationException("Submit 指向未注册的 ActionId", listOf("actionId"))
                        val requesterId = if (spec.binding == ActionBinding.REQUESTER_ONLY) {
                            (requester as? ActorRefImpl)?.rawUserId
                                ?: throw UiValidationException("REQUESTER_ONLY 动作需要有效 requester", listOf("actionId"))
                        } else null
                        requests += GrantMintRequest(
                            botScope = context.botScope,
                            ownerPluginKey = context.senderPluginKey,
                            ownerPluginVersion = context.senderPluginVersion,
                            kind = GrantKind.SUBMIT,
                            actionId = action.actionId,
                            actionRevision = spec.revision,
                            commandId = null,
                            targetKind = targetKind,
                            targetRawId = targetRawId,
                            sourceMessageRawId = null,
                            requesterRawUserId = requesterId,
                            binding = spec.binding,
                            usage = spec.usage,
                            access = spec.access,
                            ttlPolicyMillis = spec.ttl?.toMillis() ?: context.defaultActionTtlMillis,
                            payloadJson = action.payload?.let { UiJsonCodec.encode(it) }
                        )
                    }
                    is Action.RunCommand -> {
                        val access = context.commandAccess(action.commandId)
                            ?: throw UiValidationException("RunCommand 指向未注册的命令", listOf("commandId"))
                        requests += GrantMintRequest(
                            botScope = context.botScope,
                            ownerPluginKey = context.senderPluginKey,
                            ownerPluginVersion = context.senderPluginVersion,
                            kind = GrantKind.RUN_COMMAND,
                            actionId = null,
                            actionRevision = null,
                            commandId = action.commandId,
                            targetKind = targetKind,
                            targetRawId = targetRawId,
                            sourceMessageRawId = null,
                            requesterRawUserId = null,
                            binding = ActionBinding.ANY_MEMBER,
                            usage = ActionUsage.REUSABLE,
                            access = access,
                            ttlPolicyMillis = context.defaultActionTtlMillis,
                            payloadJson = null
                        )
                    }
                    is Action.Link -> Unit
                }
            }
        }
        return requests
    }

    private fun toAdapterMessage(
        planned: me.regadpole.plumbot.internal.ui.PlannedMessage,
        mintedGrants: List<MintedGrant> = emptyList()
    ): AdapterPlannedMessage {
        val blocks = planned.blocks.map { block ->
            when (block) {
                is PlannedBlock.Title -> AdapterBlock.Text(block.text, markdown = false)
                is PlannedBlock.Text -> AdapterBlock.Text(block.text, markdown = false)
                is PlannedBlock.Fields -> AdapterBlock.Fields(block.fields.map { it.name to it.value })
                is PlannedBlock.Image -> AdapterBlock.Image(
                    when (val source = block.source) {
                        is ImageSource.LocalFile -> AdapterImage.LocalFile(source.file)
                        is ImageSource.Bytes -> AdapterImage.Bytes(source.bytes)
                    },
                    alt = block.alt
                )
                is PlannedBlock.Divider -> AdapterBlock.Divider
            }
        }
        var grantIndex = 0
        val rows = planned.actionRows.map { row ->
            AdapterActionRow(row.actions.map { action ->
                when (action) {
                    is Action.Link -> AdapterAction.Link(action.label, action.url)
                    is Action.Submit, is Action.RunCommand -> {
                        val minted = mintedGrants.getOrNull(grantIndex++)
                            ?: throw IllegalStateException("回调按钮缺少对应授权")
                        AdapterAction.Callback(action.label, minted.token)
                    }
                }
            })
        }
        val plainTextOnly = rows.isEmpty() && blocks.all { it is AdapterBlock.Text }
        return AdapterPlannedMessage(blocks, rows, planned.fallbackText, plainTextOnly)
    }
}
