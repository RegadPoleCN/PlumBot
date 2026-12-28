// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionUsage
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Defaults from §10.1; config parsing ships in C10 and may pass different values. */
internal object UiGrantDefaults {
    const val DEFAULT_TTL_MILLIS: Long = 15 * 60 * 1000L
    const val MAX_TTL_MILLIS: Long = 24 * 60 * 60 * 1000L
    const val MAX_ACTIVE: Int = 10_000
    const val RETENTION_MILLIS: Long = 24 * 60 * 60 * 1000L
}

internal enum class GrantKind { SUBMIT, RUN_COMMAND }

internal enum class GrantState { ACTIVE, CONSUMED, REVOKED, EXPIRED }

/**
 * The durable grant record. This is an internal persistence model, not a public API.
 * Plaintext tokens never appear here: [tokenHash] is SHA-256(token) in lowercase hex.
 */
internal data class GrantRecord(
    val tokenHash: String,
    val botScope: String,
    val ownerPluginKey: String,
    val ownerPluginVersion: String,
    val kind: GrantKind,
    val actionId: ActionId?,
    val actionRevision: Int?,
    val commandId: CommandId?,
    val targetKind: ConversationKind,
    val targetRawId: String,
    val sourceMessageRawId: String?,
    val requesterRawUserId: String?,
    val binding: ActionBinding,
    val usage: ActionUsage,
    val access: CommandAccess,
    val ttlPolicyMillis: Long,
    val payloadJson: String?,
    val createdAt: Long,
    val expiresAt: Long,
    val state: GrantState,
    val useCount: Long,
    val lastUsedAt: Long?
)

/** Input for one grant in a mint batch; token/timestamps/state are derived by the store. */
internal data class GrantMintRequest(
    val botScope: String,
    val ownerPluginKey: String,
    val ownerPluginVersion: String,
    val kind: GrantKind,
    val actionId: ActionId? = null,
    val actionRevision: Int? = null,
    val commandId: CommandId? = null,
    val targetKind: ConversationKind,
    val targetRawId: String,
    val sourceMessageRawId: String? = null,
    val requesterRawUserId: String? = null,
    val binding: ActionBinding,
    val usage: ActionUsage,
    val access: CommandAccess,
    val ttlPolicyMillis: Long,
    val payloadJson: String? = null
)

/**
 * One minted grant: [token] is the only plaintext copy and is returned solely for the platform
 * button value. [ttlClamped] lets the send pipeline add GRANT_TTL_CLAMPED.
 */
internal data class MintedGrant(
    val token: String,
    val record: GrantRecord,
    val ttlClamped: Boolean
)

internal sealed interface GrantConsumeResult {
    data class Success(val record: GrantRecord) : GrantConsumeResult
    data class Failure(val reason: GrantConsumeFailure, val record: GrantRecord? = null) : GrantConsumeResult
}

internal enum class GrantConsumeFailure {
    INVALID_TOKEN,
    NOT_FOUND,
    EXPIRED,
    ALREADY_CONSUMED,
    REVOKED,
    NOT_ACTIVE
}

internal open class GrantStoreException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

internal class GrantStoreUnavailableException(cause: Throwable? = null) :
    GrantStoreException("动作授权存储不可用", cause)

internal class GrantCapacityExceededException : GrantStoreException("动作配额已满")

internal interface GrantStore {
    /** False when the database is missing or schema initialization fails; callers must fail closed. */
    val available: Boolean

    /**
     * Atomically inserts all records of one send batch after the per-scope max-active check.
     * Throws [GrantCapacityExceededException] or [GrantStoreException]; on failure no record remains.
     */
    fun mint(
        requests: List<GrantMintRequest>,
        now: Long,
        maxTtlMillis: Long = UiGrantDefaults.MAX_TTL_MILLIS,
        maxActive: Int = UiGrantDefaults.MAX_ACTIVE
    ): List<MintedGrant>

    fun find(token: String, now: Long): GrantRecord?

    fun findHash(tokenHash: String, now: Long): GrantRecord?

    /** Conditional atomic consume. Never returns Success unless this call changed exactly one row. */
    fun consume(token: String, now: Long): GrantConsumeResult

    /** Marks the given grants REVOKED after the adapter definitely rejected the message. */
    fun revoke(tokenHashes: Collection<String>): Int

    /** Fills sourceMessageRawId after a successful send returned a raw message id. */
    fun backfillSourceMessage(tokenHashes: Collection<String>, sourceMessageRawId: String): Int

    /** Removes rows older than retention. Correctness never depends on this sweep. */
    fun cleanup(now: Long, retentionMillis: Long = UiGrantDefaults.RETENTION_MILLIS): Int

    /** Clears only the in-memory read acceleration; DB rows are untouched (lifecycle semantics). */
    fun clearCache()
}

/** Token format + digest helpers. The fixed prefix is part of the opaque platform value. */
internal object GrantTokens {
    const val PREFIX: String = "g1_"
    private const val BODY_CHARS = 32
    private val BODY = Regex("^[A-Za-z0-9_-]{32}$")
    private val SECURE_RANDOM = SecureRandom()

    fun newToken(random: SecureRandom = SECURE_RANDOM): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun isValidFormat(token: String): Boolean =
        token.length == PREFIX.length + BODY_CHARS && token.startsWith(PREFIX) && BODY.matches(token.substring(PREFIX.length))

    fun hash(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun hashOrNull(token: String): String? = if (isValidFormat(token)) hash(token) else null
}
