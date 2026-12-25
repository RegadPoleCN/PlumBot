// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

/**
 * Optional internal extension of [me.regadpole.plumbot.api.bot.BotHandler] used by adapters that
 * know the platform message id. The public `BotHandler.onGroupMessage` signature is frozen
 * (`@StableApi`), so the id travels through this internal interface only; handlers that do not
 * implement it keep receiving the three-argument callback.
 */
internal interface RawMessageIdAwareHandler {
    fun onGroupMessageWithId(message: String, groupId: String, userId: String, rawMessageId: String?)
}
