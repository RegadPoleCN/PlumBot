// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.ui

import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UiGrantSchemaTest {
    private val tempDir = Files.createTempDirectory("plumbot-ui-grant-schema-test")

    @AfterTest
    fun cleanup() {
        Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    private fun sqlite(): SQLiteDataSource = SQLiteDataSource().apply {
        url = "jdbc:sqlite:" + tempDir.resolve("schema.db").toAbsolutePath()
    }

    @Test
    fun `sqlite schema creates both tables indexes and records version`() {
        val source = sqlite()
        val dialect = source.connection.use { connection -> UiGrantSchema.ensure(connection) }
        assertEquals(UiGrantDialect.SQLITE, dialect)

        val columns = mutableListOf<String>()
        source.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(plumbot_ui_grant)").use { rs ->
                    while (rs.next()) columns += rs.getString("name")
                }
            }
        }
        val expected = listOf(
            "token_hash", "bot_scope", "owner_plugin_key", "owner_plugin_version", "kind", "action_id",
            "action_revision", "command_id", "target_kind", "target_raw_id", "source_message_raw_id",
            "requester_raw_user_id", "binding", "usage", "access", "ttl_policy_ms", "payload_json",
            "created_at", "expires_at", "state", "use_count", "last_used_at"
        )
        assertEquals(expected, columns)

        source.connection.use { c ->
            val indexes = mutableListOf<String>()
            c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'plumbot_ui_grant'").use { rs ->
                    while (rs.next()) indexes += rs.getString(1)
                }
            }
            assertTrue(indexes.contains("idx_ui_grant_scope_state_expires"), indexes.toString())
            assertTrue(indexes.contains("idx_ui_grant_plugin_state"), indexes.toString())
            c.createStatement().use { st ->
                st.executeQuery("SELECT meta_value FROM plumbot_ui_meta WHERE meta_key = 'schema_version'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("1", rs.getString(1))
                }
            }
        }
    }

    @Test
    fun `ensure is idempotent and rejects an unknown schema version`() {
        val source = sqlite()
        source.connection.use { UiGrantSchema.ensure(it) }
        source.connection.use { UiGrantSchema.ensure(it) }

        source.connection.use { c ->
            c.createStatement().use { st ->
                st.executeUpdate("UPDATE plumbot_ui_meta SET meta_value = '99' WHERE meta_key = 'schema_version'")
            }
        }
        assertFailsWith<IllegalStateException> { source.connection.use { UiGrantSchema.ensure(it) } }
    }

    @Test
    fun `mysql ddl branch keeps indexes inline and sqlite branch uses create index if not exists`() {
        val mysql = UiGrantSchema.statements(UiGrantDialect.MYSQL).joinToString("\n")
        assertTrue(mysql.contains("ENGINE=InnoDB"))
        assertTrue(mysql.contains("KEY idx_ui_grant_scope_state_expires"))
        assertTrue(mysql.contains("KEY idx_ui_grant_plugin_state"))
        assertTrue(mysql.contains("ttl_policy_ms BIGINT NOT NULL"))
        assertTrue(!mysql.contains("CREATE INDEX IF NOT EXISTS"))
        assertTrue(mysql.contains("plumbot_ui_meta"))

        val sqlite = UiGrantSchema.statements(UiGrantDialect.SQLITE).joinToString("\n")
        assertTrue(sqlite.contains("CREATE INDEX IF NOT EXISTS idx_ui_grant_scope_state_expires"))
        assertTrue(sqlite.contains("CREATE INDEX IF NOT EXISTS idx_ui_grant_plugin_state"))
        assertTrue(sqlite.contains("ttl_policy_ms BIGINT NOT NULL"))

        assertEquals(UiGrantDialect.MYSQL, UiGrantSchema.detectDialect("MySQL"))
        assertEquals(UiGrantDialect.MYSQL, UiGrantSchema.detectDialect("MariaDB"))
        assertEquals(UiGrantDialect.SQLITE, UiGrantSchema.detectDialect("SQLite"))
        assertFailsWith<IllegalStateException> { UiGrantSchema.detectDialect("PostgreSQL") }
    }
}
