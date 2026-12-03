// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.bot.command.whitelist.BindApplyCommand
import me.regadpole.plumbot.bot.command.whitelist.BindQueryCommand
import me.regadpole.plumbot.bot.command.whitelist.BindRemoveCommand
import me.regadpole.plumbot.bot.command.whitelist.BindUserDecreaseCommand

class WhitelistCommandService(service: BotCommandService) {
    private val applyCommand = BindApplyCommand(service)
    private val queryCommand = BindQueryCommand(service)
    private val removeCommand = BindRemoveCommand(service)
    private val userDecreaseCommand = BindUserDecreaseCommand(service)

    fun apply(message: String, groupId: String, userId: String) = applyCommand.execute(message, groupId, userId)
    fun query(message: String, groupId: String, userId: String) = queryCommand.execute(message, groupId, userId)
    fun remove(message: String, groupId: String, userId: String) = removeCommand.execute(message, groupId, userId)
    fun onUserDecrease(groupId: String, userId: String) = userDecreaseCommand.execute("", groupId, userId)
}
