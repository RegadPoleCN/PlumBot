// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.api.bot.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.ListenerHandle

@ExperimentalApi
enum class CommandAccess { EVERYONE, BOT_ADMIN }

@ExperimentalApi
enum class CommandSource { NATIVE_COMMAND, CARD_BUTTON, TEXT }

@ExperimentalApi
enum class CommandArgumentMode { NONE, OPTIONAL, REQUIRED }

@ExperimentalApi
data class CommandSpec(
    val id: CommandId,
    val displayName: String,
    val triggers: List<String>,
    val description: String = "",
    val usage: String? = null,
    val access: CommandAccess = CommandAccess.EVERYONE,
    val nativeName: String? = null,
    val nativeDescription: String? = null,
    val argumentMode: CommandArgumentMode = CommandArgumentMode.OPTIONAL,
    val caseInsensitive: Boolean = false,
    val handler: suspend (CommandInvocation) -> Unit
)

@ExperimentalApi
data class CommandDescriptor(
    val id: CommandId,
    val displayName: String,
    val triggers: List<String>,
    val description: String,
    val usage: String?,
    val access: CommandAccess,
    val builtIn: Boolean
)

@ExperimentalApi
interface CommandCatalog {
    fun all(): List<CommandDescriptor>
    fun find(id: CommandId): CommandDescriptor?
}

@ExperimentalApi
interface CommandRegistration : ListenerHandle {
    val commandId: CommandId
}

@ExperimentalApi
interface CommandInvocation {
    val commandId: CommandId
    val arguments: String
    val target: ConversationRef
    val actor: ActorRef
    val eventId: String
    val source: CommandSource
    val interaction: InteractionContext?

    suspend fun respond(message: UiMessage): SendResult
    suspend fun followUp(message: UiMessage): SendResult
}

@ExperimentalApi
enum class ActionUsage { ONE_SHOT, REUSABLE }

@ExperimentalApi
enum class ActionBinding { REQUESTER_ONLY, ANY_MEMBER }

@ExperimentalApi
data class ActionSpec(
    val actionId: ActionId,
    val usage: ActionUsage = ActionUsage.ONE_SHOT,
    val binding: ActionBinding = ActionBinding.REQUESTER_ONLY,
    val access: CommandAccess = CommandAccess.EVERYONE,
    val ttl: java.time.Duration? = null,
    val revision: Int = 1
)

@ExperimentalApi
interface ActionRegistration : ListenerHandle {
    val actionId: ActionId
}

@ExperimentalApi
interface InteractionContext {
    suspend fun respond(message: UiMessage): SendResult
    suspend fun followUp(message: UiMessage): SendResult
}

@ExperimentalApi
interface UiInteractionEvent {
    val target: ConversationRef
    val actor: ActorRef
    val actionId: ActionId
    val payload: JsonValue?
    val message: MessageRef?
    val eventId: String
    val context: InteractionContext
}

@ExperimentalApi
interface BotUi {
    val commands: CommandCatalog

    suspend fun send(target: ConversationRef, message: UiMessage): SendResult

    suspend fun send(target: ConversationRef, message: UiMessage, requester: ActorRef): SendResult

    suspend fun capabilities(target: ConversationRef): UiCapabilities

    fun registerCommand(spec: CommandSpec): CommandRegistration

    fun registerAction(spec: ActionSpec): ActionRegistration

    fun subscribeInteractions(handler: (UiInteractionEvent) -> Unit): ListenerHandle
}
