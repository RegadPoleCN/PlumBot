// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.ui.Action
import me.regadpole.plumbot.api.ui.ActionId
import me.regadpole.plumbot.api.ui.ActionSpec
import me.regadpole.plumbot.api.ui.ActorRef
import me.regadpole.plumbot.api.ui.CommandId
import me.regadpole.plumbot.api.ui.DeliveryMode
import me.regadpole.plumbot.api.ui.ImageSource
import me.regadpole.plumbot.api.ui.SendResult
import me.regadpole.plumbot.api.ui.UiCapabilities
import me.regadpole.plumbot.api.ui.UiLimits
import me.regadpole.plumbot.api.ui.UiMessage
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
        policy: UiPlannerPolicy = UiPlannerPolicy()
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
        if (planned.needsGrant) {
            throw UiUnsupportedException("当前阶段尚无 grant 存储，不能发送回调按钮", "submitButtons")
        }
        val adapterMessage = toAdapterMessage(planned)
        val result = try {
            adapter.send(target, adapterMessage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BotMessageSendException) {
            throw e
        } catch (e: Throwable) {
            throw BotMessageSendException(e.message ?: "UI 消息发送失败", e)
        }
        if (!result.accepted) {
            throw BotMessageSendException("适配器未接受 UI 消息")
        }
        val warnings = (planned.warnings + result.warnings).distinctBy { it.code to it.message }
        val mode = if (planned.deliveryMode == DeliveryMode.DEGRADED ||
            result.deliveryMode == DeliveryMode.DEGRADED
        ) DeliveryMode.DEGRADED else DeliveryMode.NATIVE
        val messageRef = result.rawMessageId?.let { raw ->
            MessageRefImpl(target.botInstanceId, target.ref as ConversationRefImpl, raw)
        }
        return SendResult(deliveryMode = mode, messageRef = messageRef, warnings = warnings)
    }

    private fun toAdapterMessage(planned: me.regadpole.plumbot.internal.ui.PlannedMessage): AdapterPlannedMessage {
        val blocks = planned.blocks.map { block ->
            when (block) {
                is PlannedBlock.Title -> AdapterBlock.Text(block.text, markdown = false)
                is PlannedBlock.Text -> AdapterBlock.Text(block.text, markdown = false)
                is PlannedBlock.Fields -> AdapterBlock.Fields(block.fields.map { it.name to it.value })
                is PlannedBlock.Image -> AdapterBlock.Image(
                    when (val source = block.source) {
                        is ImageSource.LocalFile -> AdapterImage.LocalFile(source.file)
                        is ImageSource.Bytes -> AdapterImage.Bytes(source.bytes)
                    }
                )
                is PlannedBlock.Divider -> AdapterBlock.Divider
            }
        }
        val rows = planned.actionRows.map { row ->
            AdapterActionRow(row.actions.map { action ->
                when (action) {
                    is Action.Link -> AdapterAction.Link(action.label, action.url)
                    is Action.Submit, is Action.RunCommand ->
                        throw UiUnsupportedException("回调按钮需要 grant 存储", "submitButtons")
                }
            })
        }
        val plainTextOnly = rows.isEmpty() && blocks.all { it is AdapterBlock.Text }
        return AdapterPlannedMessage(blocks, rows, planned.fallbackText, plainTextOnly)
    }
}
