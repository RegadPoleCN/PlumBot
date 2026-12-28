// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.bot.AbstractBotAdapter
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.BotUiAdapter
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage as AdapterPlannedMessage
import me.regadpole.plumbot.bot.ui.spi.UiConversationHandle

/**
 * Adapts an arbitrary legacy [IBot] to [BotUiAdapter].
 *
 * The legacy adapter has no structured UI capability: every structure, image and action is
 * degraded to text by [UiPlanner] before it gets here. [send] therefore accepts text blocks
 * only and calls the raw text terminal without going through AbstractBotAdapter.sendMsg
 * (which would apply legacy colour stripping again and recurse through the old entry).
 */
internal class LegacyUiAdapter(private val bot: IBot) : BotUiAdapter {

    override fun capabilities(target: UiConversationHandle): UiCapabilities = capabilitiesFor()

    override suspend fun send(target: UiConversationHandle, message: AdapterPlannedMessage): AdapterSendResult {
        if (message.actions.isNotEmpty() || message.blocks.any { it !is AdapterBlock.Text }) {
            throw UiUnsupportedException("LegacyUiAdapter 只接受规划后的纯文本消息", "text")
        }
        val text = message.blocks.joinToString("\n") { (it as AdapterBlock.Text).text }
        val isGroup = target.kind != ConversationKind.DIRECT
        if (bot is AbstractBotAdapter) {
            bot.rawSendText(isGroup, target.rawId, text)
        } else {
            // A bare IBot implementation has no common base to reach its protected primitives.
            // Its public legacy primitive is the terminal entry and must not call the UI pipeline.
            bot.sendMsg(isGroup, target.rawId, text, false)
        }
        return AdapterSendResult(accepted = true)
    }

    companion object {
        private val LEGACY_CAPABILITIES = UiCapabilities(
            title = false,
            text = true,
            fields = false,
            images = false,
            divider = false,
            linkButtons = false,
            submitButtons = false,
            runCommandButtons = false,
            limits = UiLimits(),
            edit = false,
            delete = false,
            ephemeral = false
        )

        fun capabilitiesFor(): UiCapabilities = LEGACY_CAPABILITIES
    }
}
