// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.ConversationRef
import me.regadpole.plumbot.api.bot.ui.MessageRef
import java.security.MessageDigest

/**
 * Internal, opaque reference implementations for Bot UI.
 *
 * Public API code only sees the marker interfaces. The implementations live in :common and
 * compare exactly the three identity fields. String forms never expose a raw platform id.
 */
internal class ConversationRefImpl(
    val botInstanceId: String,
    override val kind: ConversationKind,
    val rawId: String
) : ConversationRef {
    override fun equals(other: Any?): Boolean =
        other is ConversationRefImpl && botInstanceId == other.botInstanceId && kind == other.kind && rawId == other.rawId

    override fun hashCode(): Int = 31 * (31 * botInstanceId.hashCode() + kind.hashCode()) + rawId.hashCode()

    override fun toString(): String = "ConversationRef($kind, ${shortDigest(botInstanceId + '\u0000' + rawId)})"
}

internal class ActorRefImpl(
    val botInstanceId: String,
    val rawUserId: String
) : ActorRef {
    override fun equals(other: Any?): Boolean =
        other is ActorRefImpl && botInstanceId == other.botInstanceId && rawUserId == other.rawUserId

    override fun hashCode(): Int = 31 * botInstanceId.hashCode() + rawUserId.hashCode()

    override fun toString(): String = "ActorRef(${shortDigest(botInstanceId + '\u0000' + rawUserId)})"
}

internal class MessageRefImpl(
    val botInstanceId: String,
    val conversation: ConversationRefImpl,
    val rawMessageId: String
) : MessageRef {
    override fun equals(other: Any?): Boolean =
        other is MessageRefImpl && botInstanceId == other.botInstanceId && conversation == other.conversation && rawMessageId == other.rawMessageId

    override fun hashCode(): Int = 31 * (31 * botInstanceId.hashCode() + conversation.hashCode()) + rawMessageId.hashCode()

    override fun toString(): String = "MessageRef(${shortDigest(botInstanceId + '\u0000' + rawMessageId)})"
}

private fun shortDigest(value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return bytes.take(6).joinToString("") { "%02x".format(it) }
}
