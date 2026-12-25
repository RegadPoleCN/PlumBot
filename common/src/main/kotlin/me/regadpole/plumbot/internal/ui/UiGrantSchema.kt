// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.ui

import java.sql.Connection
import java.sql.SQLException

internal enum class UiGrantDialect { SQLITE, MYSQL }

/**
 * Additive DDL for the independent UI grant tables. The binding table and IDatabase are never
 * touched. The two dialects differ only in index syntax and table options: MySQL has no
 * "CREATE INDEX IF NOT EXISTS", so its indexes are declared inline in CREATE TABLE.
 */
internal object UiGrantSchema {
    const val GRANT_TABLE = "plumbot_ui_grant"
    const val META_TABLE = "plumbot_ui_meta"
    const val SCHEMA_VERSION = "1"
    const val SCHEMA_VERSION_KEY = "schema_version"

    fun detectDialect(productName: String?): UiGrantDialect {
        val name = productName.orEmpty().lowercase(java.util.Locale.ROOT)
        return when {
            name.contains("mysql") || name.contains("mariadb") -> UiGrantDialect.MYSQL
            name.contains("sqlite") -> UiGrantDialect.SQLITE
            else -> throw IllegalStateException("不是受支持的 UI grant 数据库方言: " + productName)
        }
    }

    fun statements(dialect: UiGrantDialect): List<String> = when (dialect) {
        UiGrantDialect.SQLITE -> listOf(
            """
            CREATE TABLE IF NOT EXISTS plumbot_ui_grant (
                token_hash VARCHAR(191) NOT NULL PRIMARY KEY,
                bot_scope VARCHAR(191) NOT NULL,
                owner_plugin_key VARCHAR(191) NOT NULL,
                owner_plugin_version VARCHAR(191) NOT NULL,
                kind VARCHAR(32) NOT NULL,
                action_id VARCHAR(191),
                action_revision INTEGER,
                command_id VARCHAR(191),
                target_kind VARCHAR(32) NOT NULL,
                target_raw_id VARCHAR(191) NOT NULL,
                source_message_raw_id VARCHAR(191),
                requester_raw_user_id VARCHAR(191),
                binding VARCHAR(32) NOT NULL,
                usage VARCHAR(32) NOT NULL,
                access VARCHAR(32) NOT NULL,
                ttl_policy_ms BIGINT NOT NULL,
                payload_json TEXT,
                created_at BIGINT NOT NULL,
                expires_at BIGINT NOT NULL,
                state VARCHAR(32) NOT NULL,
                use_count BIGINT NOT NULL DEFAULT 0,
                last_used_at BIGINT
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_ui_grant_scope_state_expires ON plumbot_ui_grant (bot_scope, state, expires_at)",
            "CREATE INDEX IF NOT EXISTS idx_ui_grant_plugin_state ON plumbot_ui_grant (owner_plugin_key, state)",
            "CREATE TABLE IF NOT EXISTS plumbot_ui_meta (meta_key VARCHAR(191) NOT NULL PRIMARY KEY, meta_value VARCHAR(191) NOT NULL)"
        )
        UiGrantDialect.MYSQL -> listOf(
            """
            CREATE TABLE IF NOT EXISTS plumbot_ui_grant (
                token_hash VARCHAR(191) NOT NULL,
                bot_scope VARCHAR(191) NOT NULL,
                owner_plugin_key VARCHAR(191) NOT NULL,
                owner_plugin_version VARCHAR(191) NOT NULL,
                kind VARCHAR(32) NOT NULL,
                action_id VARCHAR(191) NULL,
                action_revision INT NULL,
                command_id VARCHAR(191) NULL,
                target_kind VARCHAR(32) NOT NULL,
                target_raw_id VARCHAR(191) NOT NULL,
                source_message_raw_id VARCHAR(191) NULL,
                requester_raw_user_id VARCHAR(191) NULL,
                binding VARCHAR(32) NOT NULL,
                usage VARCHAR(32) NOT NULL,
                access VARCHAR(32) NOT NULL,
                ttl_policy_ms BIGINT NOT NULL,
                payload_json TEXT NULL,
                created_at BIGINT NOT NULL,
                expires_at BIGINT NOT NULL,
                state VARCHAR(32) NOT NULL,
                use_count BIGINT NOT NULL DEFAULT 0,
                last_used_at BIGINT NULL,
                PRIMARY KEY (token_hash),
                KEY idx_ui_grant_scope_state_expires (bot_scope, state, expires_at),
                KEY idx_ui_grant_plugin_state (owner_plugin_key, state)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """.trimIndent(),
            "CREATE TABLE IF NOT EXISTS plumbot_ui_meta (meta_key VARCHAR(191) NOT NULL, meta_value VARCHAR(191) NOT NULL, PRIMARY KEY (meta_key)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"
        )
    }

    /** Creates the additive tables once and records/validates the schema version in plumbot_ui_meta. */
    fun ensure(connection: Connection): UiGrantDialect {
        val dialect = detectDialect(connection.metaData.databaseProductName)
        connection.createStatement().use { statement ->
            statements(dialect).forEach { statement.execute(it) }
        }
        val existing = readSchemaVersion(connection)
        if (existing == null) {
            val insert = if (dialect == UiGrantDialect.MYSQL) {
                "INSERT IGNORE INTO plumbot_ui_meta (meta_key, meta_value) VALUES (?, ?)"
            } else {
                "INSERT OR IGNORE INTO plumbot_ui_meta (meta_key, meta_value) VALUES (?, ?)"
            }
            connection.prepareStatement(insert).use { ps ->
                ps.setString(1, SCHEMA_VERSION_KEY)
                ps.setString(2, SCHEMA_VERSION)
                ps.executeUpdate()
            }
        }
        val recorded = readSchemaVersion(connection)
        if (recorded != SCHEMA_VERSION) {
            throw IllegalStateException("plumbot_ui_meta schema 版本不受支持: " + recorded)
        }
        return dialect
    }

    private fun readSchemaVersion(connection: Connection): String? {
        connection.prepareStatement("SELECT meta_value FROM plumbot_ui_meta WHERE meta_key = ?").use { ps ->
            ps.setString(1, SCHEMA_VERSION_KEY)
            ps.executeQuery().use { rs -> return if (rs.next()) rs.getString(1) else null }
        }
    }
}
