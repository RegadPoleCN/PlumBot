// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.bot.ui.spi

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.ConversationRef
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiWarning
import java.io.File

/*
 * Internal adapter SPI. This package is public only so separately built adapter modules can
 * implement it; plugins must not depend on it. The plugin-facing contract lives in
 * me.regadpole.plumbot.api.bot.ui.
 */

/** Adapter-side implementation of the Bot UI send contract. */
interface BotUiAdapter {
    /** Capability snapshot for one target. The core constructs and validates the target. */
    fun capabilities(target: UiConversationHandle): UiCapabilities

    /** Sends an already-planned message. Callback tokens are opaque grant ids. */
    suspend fun send(target: UiConversationHandle, message: PlannedMessage): AdapterSendResult

    /** Native command surface; null means the adapter has none (legacy default). */
    val nativeCommands: NativeCommandSurface? get() = null

    /** Optional cleanup hook when the bot detaches or reloads. */
    fun onDetached() {}
}

/** Adapter-side native command surface. */
interface NativeCommandSurface {
    val constraints: NativeCommandConstraints

    /** Full desired snapshot; the adapter owns diff, registration, revoke and retries. */
    fun sync(commands: List<NativeCommandProjection>)
}

data class NativeCommandConstraints(
    val maxNameLength: Int,
    val nameRegex: String,
    val maxDescriptionLength: Int,
    val supportsArgumentsOption: Boolean,
    /** Adapter-chosen name of the single optional STRING arguments option (e.g. "arguments"). */
    val argumentsOptionName: String = "arguments"
)

data class NativeCommandProjection(
    val commandId: CommandId,
    val name: String,
    val description: String,
    val textPrompt: String,
    val argumentsOptionName: String?,
    /** Text inserted into the input box when the user taps this native command (without placeholders). */
    val insertText: String = textPrompt,
    /** Only bot administrators may see/use this native command. */
    val adminOnly: Boolean = false,
    /** True for PlumBot's own built-in commands (not plugin commands). */
    val builtIn: Boolean = false
)

/** Core-to-adapter planned message. It never contains plugin payloads or signing secrets. */
data class PlannedMessage(
    val blocks: List<AdapterBlock>,
    val actions: List<AdapterActionRow>,
    val fallbackText: String,
    val plainTextOnly: Boolean
)

sealed interface AdapterBlock {
    data class Text(val text: String, val markdown: Boolean) : AdapterBlock
    data class Fields(val fields: List<Pair<String, String>>) : AdapterBlock
    data class Image(val image: AdapterImage, val alt: String? = null) : AdapterBlock
    data object Divider : AdapterBlock
}

sealed interface AdapterImage {
    data class LocalFile(val file: File) : AdapterImage
    data class Bytes(val bytes: ByteArray) : AdapterImage
}

data class AdapterActionRow(val actions: List<AdapterAction>)

sealed interface AdapterAction {
    val label: String
    data class Link(override val label: String, val url: String) : AdapterAction
    data class Callback(override val label: String, val token: String) : AdapterAction
}

data class AdapterSendResult(
    val accepted: Boolean,
    val rawMessageId: String? = null,
    val deliveryMode: DeliveryMode = DeliveryMode.NATIVE,
    val warnings: List<UiWarning> = emptyList()
)

data class InboundInteraction(
    val eventId: String,
    val eventIdStable: Boolean,
    val conversationKind: ConversationKind,
    val rawConversationId: String,
    val rawActorId: String,
    val actionToken: String,
    val rawSourceMessageId: String?,
    val session: UiInteractionSession
)

data class InboundNativeCommand(
    val eventId: String,
    val eventIdStable: Boolean,
    val conversationKind: ConversationKind,
    val rawConversationId: String,
    val rawActorId: String,
    val commandId: CommandId,
    val arguments: String,
    val session: UiInteractionSession?
)

interface UiInteractionSession {
    suspend fun defer()
    suspend fun reject()
    suspend fun respond(message: PlannedMessage): AdapterSendResult
    suspend fun followUp(message: PlannedMessage): AdapterSendResult
}

class UiConversationHandle internal constructor(
    val ref: ConversationRef,
    val kind: ConversationKind,
    val rawId: String,
    val botInstanceId: String
)

class UiActorHandle internal constructor(
    val ref: ActorRef,
    val rawId: String,
    val botInstanceId: String
)
