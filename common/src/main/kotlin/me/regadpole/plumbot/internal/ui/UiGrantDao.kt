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
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/** PreparedStatement-only DAO. Transaction boundaries live in PersistentGrantStore. */
internal object UiGrantDao {
    private const val COLUMNS =
        "token_hash, bot_scope, owner_plugin_key, owner_plugin_version, kind, action_id, action_revision, " +
            "command_id, target_kind, target_raw_id, source_message_raw_id, requester_raw_user_id, " +
            "binding, usage, access, ttl_policy_ms, payload_json, created_at, expires_at, state, use_count, last_used_at"

    private const val INSERT_SQL =
        "INSERT INTO plumbot_ui_grant (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

    fun insert(connection: Connection, record: GrantRecord) {
        connection.prepareStatement(INSERT_SQL).use { ps ->
            ps.setString(1, record.tokenHash)
            ps.setString(2, record.botScope)
            ps.setString(3, record.ownerPluginKey)
            ps.setString(4, record.ownerPluginVersion)
            ps.setString(5, record.kind.name)
            ps.setNullableString(6, record.actionId?.value)
            ps.setNullableInt(7, record.actionRevision)
            ps.setNullableString(8, record.commandId?.value)
            ps.setString(9, record.targetKind.name)
            ps.setString(10, record.targetRawId)
            ps.setNullableString(11, record.sourceMessageRawId)
            ps.setNullableString(12, record.requesterRawUserId)
            ps.setString(13, record.binding.name)
            ps.setString(14, record.usage.name)
            ps.setString(15, record.access.name)
            ps.setLong(16, record.ttlPolicyMillis)
            ps.setNullableString(17, record.payloadJson)
            ps.setLong(18, record.createdAt)
            ps.setLong(19, record.expiresAt)
            ps.setString(20, record.state.name)
            ps.setLong(21, record.useCount)
            ps.setNullableLong(22, record.lastUsedAt)
            ps.executeUpdate()
        }
    }

    fun findByHash(connection: Connection, tokenHash: String): GrantRecord? {
        connection.prepareStatement("SELECT " + COLUMNS + " FROM plumbot_ui_grant WHERE token_hash = ?").use { ps ->
            ps.setString(1, tokenHash)
            ps.executeQuery().use { rs ->
                return if (rs.next()) readRecord(rs) else null
            }
        }
    }

    fun countActive(connection: Connection, botScope: String, now: Long): Int {
        connection.prepareStatement(
            "SELECT COUNT(*) FROM plumbot_ui_grant WHERE bot_scope = ? AND state = 'ACTIVE' AND expires_at > ?"
        ).use { ps ->
            ps.setString(1, botScope)
            ps.setLong(2, now)
            ps.executeQuery().use { rs -> rs.next(); return rs.getInt(1) }
        }
    }

    /** At-capacity path may delete expired rows and all records already in a terminal state. */
    fun deleteAtCapacity(connection: Connection, botScope: String, now: Long): Int {
        connection.prepareStatement(
            "DELETE FROM plumbot_ui_grant WHERE bot_scope = ? AND (state <> 'ACTIVE' OR expires_at <= ?)"
        ).use { ps ->
            ps.setString(1, botScope)
            ps.setLong(2, now)
            return ps.executeUpdate()
        }
    }

    fun markExpired(connection: Connection, tokenHash: String, now: Long): Int {
        connection.prepareStatement(
            "UPDATE plumbot_ui_grant SET state = 'EXPIRED' WHERE token_hash = ? AND state = 'ACTIVE' AND expires_at <= ?"
        ).use { ps ->
            ps.setString(1, tokenHash)
            ps.setLong(2, now)
            return ps.executeUpdate()
        }
    }

    /** The single conditional UPDATE whose affected-row count decides whether consume succeeded. */
    fun consume(connection: Connection, tokenHash: String, usage: ActionUsage, now: Long): Int {
        val sql = if (usage == ActionUsage.ONE_SHOT) {
            "UPDATE plumbot_ui_grant SET state = 'CONSUMED', last_used_at = ? " +
                "WHERE token_hash = ? AND state = 'ACTIVE' AND expires_at > ?"
        } else {
            "UPDATE plumbot_ui_grant SET use_count = use_count + 1, last_used_at = ? " +
                "WHERE token_hash = ? AND state = 'ACTIVE' AND expires_at > ?"
        }
        connection.prepareStatement(sql).use { ps ->
            ps.setLong(1, now)
            ps.setString(2, tokenHash)
            ps.setLong(3, now)
            return ps.executeUpdate()
        }
    }

    fun revoke(connection: Connection, tokenHashes: Collection<String>): Int {
        if (tokenHashes.isEmpty()) return 0
        val marks = tokenHashes.joinToString(",") { "?" }
        connection.prepareStatement(
            "UPDATE plumbot_ui_grant SET state = 'REVOKED' WHERE token_hash IN (" + marks + ") AND state = 'ACTIVE'"
        ).use { ps ->
            tokenHashes.forEachIndexed { index, hash -> ps.setString(index + 1, hash) }
            return ps.executeUpdate()
        }
    }

    fun backfillSourceMessage(connection: Connection, tokenHashes: Collection<String>, sourceMessageRawId: String): Int {
        if (tokenHashes.isEmpty()) return 0
        val marks = tokenHashes.joinToString(",") { "?" }
        connection.prepareStatement(
            "UPDATE plumbot_ui_grant SET source_message_raw_id = ? WHERE token_hash IN (" + marks + ")"
        ).use { ps ->
            ps.setString(1, sourceMessageRawId)
            tokenHashes.forEachIndexed { index, hash -> ps.setString(index + 2, hash) }
            return ps.executeUpdate()
        }
    }

    fun cleanup(connection: Connection, now: Long, retentionMillis: Long): Int {
        val cutoff = now - retentionMillis.coerceAtLeast(0)
        connection.prepareStatement(
            "DELETE FROM plumbot_ui_grant WHERE expires_at <= ? OR " +
                "(state IN ('CONSUMED', 'REVOKED', 'EXPIRED') AND COALESCE(last_used_at, created_at) <= ?)"
        ).use { ps ->
            ps.setLong(1, cutoff)
            ps.setLong(2, cutoff)
            return ps.executeUpdate()
        }
    }

    fun countAll(connection: Connection): Int {
        connection.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM plumbot_ui_grant").use { rs -> rs.next(); return rs.getInt(1) }
        }
    }

    private fun readRecord(rs: ResultSet): GrantRecord = GrantRecord(
        tokenHash = rs.getString("token_hash"),
        botScope = rs.getString("bot_scope"),
        ownerPluginKey = rs.getString("owner_plugin_key"),
        ownerPluginVersion = rs.getString("owner_plugin_version"),
        kind = GrantKind.valueOf(rs.getString("kind")),
        actionId = rs.getString("action_id")?.let { ActionId(it) },
        actionRevision = rs.getInt("action_revision").let { if (rs.wasNull()) null else it },
        commandId = rs.getString("command_id")?.let { CommandId(it) },
        targetKind = ConversationKind.valueOf(rs.getString("target_kind")),
        targetRawId = rs.getString("target_raw_id"),
        sourceMessageRawId = rs.getString("source_message_raw_id"),
        requesterRawUserId = rs.getString("requester_raw_user_id"),
        binding = ActionBinding.valueOf(rs.getString("binding")),
        usage = ActionUsage.valueOf(rs.getString("usage")),
        access = CommandAccess.valueOf(rs.getString("access")),
        ttlPolicyMillis = rs.getLong("ttl_policy_ms"),
        payloadJson = rs.getString("payload_json"),
        createdAt = rs.getLong("created_at"),
        expiresAt = rs.getLong("expires_at"),
        state = GrantState.valueOf(rs.getString("state")),
        useCount = rs.getLong("use_count"),
        lastUsedAt = rs.getLong("last_used_at").let { if (rs.wasNull()) null else it }
    )

    private fun PreparedStatement.setNullableString(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private fun PreparedStatement.setNullableInt(index: Int, value: Int?) {
        if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)
    }

    private fun PreparedStatement.setNullableLong(index: Int, value: Long?) {
        if (value == null) setNull(index, Types.BIGINT) else setLong(index, value)
    }
}
