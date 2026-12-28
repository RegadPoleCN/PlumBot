// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.CommandId

/** Structured audit/diagnostic event names from §10.2 (never a place for secrets). */
internal enum class UiAuditCode {
    SEND,
    ACTION_MINT,
    ACTION_REJECT,
    GRANT_STORE_ERROR,
    GRANT_CORRUPT,
    COMMAND_DENIED,
    COMMAND_ERROR,
    INTERACTION_DUPLICATE,
    NATIVE_SYNC,
    /** eventIdStable=false means the event is processed without dedupe. */
    INTERACTION_UNSTABLE,
    /** defer failed after the grant was consumed; dispatch still continues. */
    INTERACTION_DEFER_ERROR,
    /** A subscriber/handler failed; other subscribers continue. */
    ACTION_HANDLER_ERROR
}

/** Stable machine-readable reasons recorded by ACTION_REJECT. */
internal enum class UiRejectionReason {
    INVALID_TOKEN,
    UNKNOWN_GRANT,
    SCOPE_MISMATCH,
    TARGET_MISMATCH,
    PLUGIN_DISABLED,
    ACTION_CHANGED,
    ACTION_UNAVAILABLE,
    NO_SUBSCRIBER,
    COMMAND_INVALID,
    EXPIRED,
    CONSUMED,
    REVOKED,
    NOT_ACTIVE,
    BINDING_MISMATCH,
    PERMISSION_DENIED,
    STORAGE_UNAVAILABLE,
    GRANT_CORRUPT,
    DUPLICATE,
    DEDUPE_FULL
}

/**
 * A deliberately narrow audit record: ids, outcomes and counts only. There is no field for a
 * token, a payload, an image or a raw platform conversation/user id; callers cannot leak them
 * through this type by accident.
 */
internal data class UiAuditRecord(
    val code: UiAuditCode,
    val reason: UiRejectionReason? = null,
    val actionId: ActionId? = null,
    val commandId: CommandId? = null,
    val pluginKey: String? = null,
    val pluginVersion: String? = null,
    val detail: String? = null
)

/**
 * Best-effort structured audit sink. A failing listener never affects validation or delivery.
 * [enabled] is the audited switch from bot-ui.audit.enabled (C10 may flip it).
 */
internal class UiAudit(
    private val sink: (UiAuditRecord) -> Unit = {},
    @Volatile var enabled: Boolean = true
) {
    fun emit(record: UiAuditRecord) {
        if (!enabled) return
        try {
            sink(record)
        } catch (_: Throwable) {
            // Audit is diagnostic only: failures and listener exceptions are isolated.
        }
    }
}

/** One-line, bounded rendering for the structured audit/diagnostic log (§10.2). */
internal object UiAuditFormatter {
    fun format(record: UiAuditRecord): String {
        val parts = mutableListOf("[PlumBot] [BotUi] ${record.code}")
        record.reason?.let { parts += "reason=$it" }
        record.actionId?.let { parts += "actionId=${sanitize(it.value, 96)}" }
        record.commandId?.let { parts += "commandId=${sanitize(it.value, 96)}" }
        record.pluginKey?.let { parts += "plugin=${sanitize(it, 96)}" }
        record.pluginVersion?.let { parts += "version=${sanitize(it, 32)}" }
        record.detail?.let { parts += "detail=${sanitize(it, 256)}" }
        return parts.joinToString(" ")
    }

    private fun sanitize(value: String, maxChars: Int): String =
        value.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').take(maxChars)
}
