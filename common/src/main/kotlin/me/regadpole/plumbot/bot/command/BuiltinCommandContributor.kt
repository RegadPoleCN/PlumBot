// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandInvocation
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.config.Messages
import me.regadpole.plumbot.internal.ui.ActorRefImpl
import me.regadpole.plumbot.internal.ui.ConversationRefImpl
import me.regadpole.plumbot.render.RenderRoute

/**
 * C05 owner-migrated built-ins. The descriptors are rebuilt from live config so a reload of
 * command.keys.* changes the catalog without touching plugin entries. Execution delegates to
 * the same command services as the old handler; only the reply exit is the ReplySink seam.
 */
internal class BuiltinCommandContributor(
    private val context: PlatformContext,
    private val commandService: BotCommandService
) {
    private val whitelistCommandService = WhitelistCommandService(commandService)
    private val playerListCommandService = PlayerListCommandService(commandService)
    private val statusCommandService = StatusCommandService(commandService)
    private val remoteConsoleCommandService = RemoteConsoleCommandService(commandService)

    private fun triggers(name: String): List<String> =
        context.config.getSubConfig("command", "keys").getStringList(name).filterNotNull().filter { it.isNotBlank() }

    private fun currentPrefix(): String = context.config.getString("command", "prefix") ?: "/"

    /**
     * Order matters: help is registered first so that it wins a trigger-name tie against every
     * other built-in (all built-ins share priority 0). This reproduces the old handler's
     * help-before-loop ordering while keeping plumbot:help in the catalog.
     */
    fun buildSpecs(): List<CommandSpec> = listOf(
        helpSpec(),
        CommandSpec(
            id = CommandId("plumbot:list"),
            displayName = "在线人数",
            triggers = triggers("list"),
            description = "查看在线玩家列表",
            argumentMode = CommandArgumentMode.NONE,
            access = CommandAccess.EVERYONE,
            handler = handlerFor("plumbot:list")
        ),
        CommandSpec(
            id = CommandId("plumbot:bind.apply"),
            displayName = "申请白名单",
            triggers = triggers("addBind"),
            description = "申请白名单绑定",
            argumentMode = CommandArgumentMode.REQUIRED,
            access = CommandAccess.EVERYONE,
            handler = handlerFor("plumbot:bind.apply")
        ),
        CommandSpec(
            id = CommandId("plumbot:bind.remove"),
            displayName = "移除白名单",
            triggers = triggers("deleteBind"),
            description = "移除白名单绑定",
            argumentMode = CommandArgumentMode.REQUIRED,
            access = CommandAccess.EVERYONE,
            handler = handlerFor("plumbot:bind.remove")
        ),
        CommandSpec(
            id = CommandId("plumbot:bind.query"),
            displayName = "查询白名单",
            triggers = triggers("queryBind"),
            description = "查询自己的白名单绑定",
            argumentMode = CommandArgumentMode.OPTIONAL,
            access = CommandAccess.EVERYONE,
            handler = handlerFor("plumbot:bind.query")
        ),
        CommandSpec(
            id = CommandId("plumbot:status"),
            displayName = "服务器状态",
            triggers = triggers("status"),
            description = "查看服务器性能与状态",
            argumentMode = CommandArgumentMode.NONE,
            access = CommandAccess.EVERYONE,
            handler = handlerFor("plumbot:status")
        ),
        CommandSpec(
            id = CommandId("plumbot:remote-console"),
            displayName = "远程控制台",
            triggers = triggers("remote_console"),
            description = "远程执行控制台指令",
            argumentMode = CommandArgumentMode.OPTIONAL,
            access = CommandAccess.BOT_ADMIN,
            handler = handlerFor("plumbot:remote-console")
        ),
        CommandSpec(
            id = CommandId("plumbot:avatar"),
            displayName = "玩家头像",
            triggers = triggers("avatar"),
            description = "查看玩家头像",
            argumentMode = CommandArgumentMode.OPTIONAL,
            access = CommandAccess.EVERYONE,
            handler = handlerFor("plumbot:avatar")
        )
    )

    private fun helpSpec(): CommandSpec = CommandSpec(
        id = CommandId("plumbot:help"),
        displayName = "帮助",
        triggers = listOf("help", "帮助"),
        description = "查看命令帮助",
        argumentMode = CommandArgumentMode.NONE,
        access = CommandAccess.EVERYONE,
        caseInsensitive = true,
        handler = handlerFor("plumbot:help")
    )

    private fun handlerFor(id: String): suspend (CommandInvocation) -> Unit = { invocation ->
        val target = invocation.target as? ConversationRefImpl
            ?: error("BuiltinCommandContributor requires a core ConversationRef")
        val actor = invocation.actor as? ActorRefImpl
            ?: error("BuiltinCommandContributor requires a core ActorRef")
        dispatch(id, invocation.arguments, target.rawId, actor.rawUserId, currentPrefix())
    }

    /** Replace all built-in entries atomically, leaving plugin entries untouched. */
    fun installInto(catalog: CommandCatalogImpl) = catalog.replaceBuiltins(buildSpecs())

    /** 便捷测试目录：一个只装了内置条目、owner=catalog 语义的独立目录。 */
    fun newCatalog(): CommandCatalogImpl = CommandCatalogImpl().also { installInto(it) }

    /**
     * Dispatch a match returned by the catalog. Returns false only for an unknown CommandId.
     * Feature-off and access-denied matches are consumed (true) without calling a handler.
     */
    fun dispatch(match: CommandMatch, groupId: String, userId: String, prefix: String): Boolean {
        val spec = match.spec
        if (spec.access == CommandAccess.BOT_ADMIN && !commandService.isAdmin(userId)) {
            context.log(LogLevel.DEBUG, "[PlumBot] 命令被拒绝: " + spec.id.value)
            return true
        }
        return dispatch(spec.id.value, match.arguments, groupId, userId, prefix)
    }

    fun dispatch(commandId: String, arguments: String, groupId: String, userId: String, prefix: String): Boolean {
        val feature = when (commandId) {
            "plumbot:list" -> "list"
            "plumbot:bind.apply", "plumbot:bind.remove", "plumbot:bind.query" -> "bind"
            "plumbot:status" -> "status"
            "plumbot:remote-console" -> "remote_console"
            "plumbot:avatar" -> "avatar"
            "plumbot:help" -> null
            else -> return false
        }
        if (feature != null && !commandService.isFeatureEnabled(feature)) {
            context.log(LogLevel.DEBUG, "[PlumBot] 命令 " + commandId + " 命中但功能 " + feature + " 已关闭，已忽略（不转发）。")
            return true
        }
        when (commandId) {
            "plumbot:list" -> playerListCommandService.list(arguments, groupId, userId)
            "plumbot:bind.apply" -> whitelistCommandService.apply(arguments, groupId, userId)
            "plumbot:bind.remove" -> whitelistCommandService.remove(arguments, groupId, userId)
            "plumbot:bind.query" -> whitelistCommandService.query(arguments, groupId, userId)
            "plumbot:status" -> statusCommandService.showStatus(arguments, groupId, userId)
            "plumbot:remote-console" -> remoteConsoleCommandService.execute(arguments, groupId, userId)
            "plumbot:avatar" -> onAvatar(arguments, groupId, userId, prefix)
            "plumbot:help" -> sendHelp(groupId, prefix)
        }
        return true
    }

    fun onAvatar(message: String, groupId: String, userId: String, cmdPrefix: String) {
        val playerName = message.trim().substringBefore(' ').trim()
        if (playerName.isEmpty()) {
            commandService.sendRawMessage(
                groupId,
                commandService.render(Messages.avatarUsage, "%cmdprefix%" to cmdPrefix)
            )
            return
        }
        commandService.sendAvatarCard(
            groupId = groupId,
            playerName = playerName,
            fallbackText = commandService.render(Messages.avatarCard, "%player_name%" to playerName)
        )
    }

    fun sendHelp(groupId: String, prefix: String) {
        val helpLines = Messages.help.ifEmpty {
            listOf(
                "PlumBot 帮助",
                $$"%cmdprefix%$list   - 查看在线人数",
                $$"%cmdprefix%$addBind <玩家名>   - 申请白名单",
                $$"%cmdprefix%$deleteBind <玩家名>   - 移除白名单",
                $$"%cmdprefix%$queryBind   - 查询自己申请的所有白名单",
                $$"%cmdprefix%$status   - 查看服务器性能与状态",
                $$"%cmdprefix%$avatar <玩家名>   - 查看玩家头像",
                $$"%cmdprefix%$remote_console <指令>   - [管理员] 远程执行控制台指令"
            )
        }
        val keys = context.config.getSubConfig("command", "keys")
        val listKey = keys.getStringList("list").firstOrNull() ?: "在线人数"
        val addBindKey = keys.getStringList("addBind").firstOrNull() ?: "申请白名单"
        val deleteBindKey = keys.getStringList("deleteBind").firstOrNull() ?: "删除白名单"
        val queryBindKey = keys.getStringList("queryBind").firstOrNull() ?: "查询白名单"
        val statusKey = keys.getStringList("status").firstOrNull() ?: "status"
        val avatarKey = keys.getStringList("avatar").firstOrNull() ?: "avatar"
        val remoteConsoleKey = keys.getStringList("remote_console").firstOrNull() ?: "cmd"

        val resolvedLines = helpLines.map { line ->
            line.replace("%cmdprefix%", prefix)
                .replace($$"$list", listKey)
                .replace($$"$addBind", addBindKey)
                .replace($$"$deleteBind", deleteBindKey)
                .replace($$"$queryBind", queryBindKey)
                .replace($$"$status", statusKey)
                .replace($$"$avatar", avatarKey)
                .replace($$"$remote_console", remoteConsoleKey)
        }
        val formatted = resolvedLines.joinToString("\n")

        commandService.sendCard(
            groupId = groupId,
            route = RenderRoute.HELP,
            card = RenderCards.help(formatted, prefix, resolvedLines)
        )
    }
}
