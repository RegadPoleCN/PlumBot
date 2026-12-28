// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.database.Binding
import me.regadpole.plumbot.api.database.IDatabase
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionUsage
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class SqliteBackedDatabase(private val dataSource: DataSource) : IDatabase {
    override fun initialize() = Unit
    override fun close() = Unit
    override fun getConnection(): DataSource = dataSource
    override fun getByUser(user: String): List<Binding> = emptyList()
    override fun getByName(name: String): Binding? = null
    override fun getById(id: Int): Binding? = null
    override fun addBind(user: String, name: String) = error("未使用")
    override fun removeBindByNum(user: String, id: Int): String? = error("未使用")
    override fun removeBindByUser(user: String) = error("未使用")
    override fun removeBind(name: String) = error("未使用")
    override fun setUUID(name: String, uuid: UUID) = error("未使用")
}

class PersistentGrantStoreTest {
    private val tempDir: Path = Files.createTempDirectory("plumbot-ui-grant-store-test")

    @AfterTest
    fun cleanup() {
        Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    private fun dataSource(path: Path = tempDir.resolve("grant.db")): SQLiteDataSource = SQLiteDataSource().apply {
        url = "jdbc:sqlite:" + path.toAbsolutePath()
        setBusyTimeout(10_000)
    }

    private fun tokenFor(seed: Int): String =
        "g1_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24) { (seed * 31 + it * 17).toByte() })

    private fun newStore(path: Path = tempDir.resolve("grant.db"), seedStart: Int = 0): PersistentGrantStore {
        var next = seedStart
        val database = SqliteBackedDatabase(dataSource(path))
        return PersistentGrantStore({ database }, { tokenFor(next++) }, { _, _ -> })
    }

    private fun submitRequest(
        scope: String = "onebot:default",
        action: String = "act-1",
        revision: Int = 1,
        ttl: Long = 60_000L,
        usage: ActionUsage = ActionUsage.ONE_SHOT
    ) = GrantMintRequest(
        botScope = scope,
        ownerPluginKey = "plugin-owner",
        ownerPluginVersion = "1.2.3",
        kind = GrantKind.SUBMIT,
        actionId = ActionId(action),
        actionRevision = revision,
        targetKind = ConversationKind.GROUP,
        targetRawId = "group-openid",
        requesterRawUserId = "member-1",
        binding = ActionBinding.REQUESTER_ONLY,
        usage = usage,
        access = CommandAccess.EVERYONE,
        ttlPolicyMillis = ttl,
        payloadJson = """{"amount":1}"""
    )

    private fun commandRequest(scope: String = "onebot:default", command: String = "help") = GrantMintRequest(
        botScope = scope,
        ownerPluginKey = "plugin-owner",
        ownerPluginVersion = "1.2.3",
        kind = GrantKind.RUN_COMMAND,
        commandId = CommandId(command),
        targetKind = ConversationKind.GROUP,
        targetRawId = "group-openid",
        binding = ActionBinding.ANY_MEMBER,
        usage = ActionUsage.REUSABLE,
        access = CommandAccess.EVERYONE,
        ttlPolicyMillis = 60_000L,
        payloadJson = null
    )

    private fun count(source: DataSource, sql: String): Int = source.connection.use { c ->
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }
    }

    @Test
    fun `mint persists only a hash and round trips the complete record`() {
        val source = dataSource()
        val store = PersistentGrantStore({ SqliteBackedDatabase(source) }, { tokenFor(42) }, { _, _ -> })
        val minted = store.mint(listOf(submitRequest()), now = 1_000L, maxTtlMillis = 60_000L, maxActive = 100)

        assertEquals(1, minted.size)
        val grant = minted.single()
        assertEquals(tokenFor(42), grant.token)
        assertFalse(grant.ttlClamped)
        val record = grant.record
        assertEquals(GrantTokens.hash(grant.token), record.tokenHash)
        assertEquals("onebot:default", record.botScope)
        assertEquals("plugin-owner", record.ownerPluginKey)
        assertEquals("1.2.3", record.ownerPluginVersion)
        assertEquals(GrantKind.SUBMIT, record.kind)
        assertEquals(ActionId("act-1"), record.actionId)
        assertEquals(1, record.actionRevision)
        assertNull(record.commandId)
        assertEquals(ConversationKind.GROUP, record.targetKind)
        assertEquals("group-openid", record.targetRawId)
        assertNull(record.sourceMessageRawId)
        assertEquals("member-1", record.requesterRawUserId)
        assertEquals(ActionBinding.REQUESTER_ONLY, record.binding)
        assertEquals(ActionUsage.ONE_SHOT, record.usage)
        assertEquals(CommandAccess.EVERYONE, record.access)
        assertEquals(60_000L, record.ttlPolicyMillis)
        assertEquals("""{"amount":1}""", record.payloadJson)
        assertEquals(1_000L, record.createdAt)
        assertEquals(61_000L, record.expiresAt)
        assertEquals(GrantState.ACTIVE, record.state)
        assertEquals(0L, record.useCount)
        assertNull(record.lastUsedAt)

        assertEquals(record, store.find(grant.token, 1_500L))

        val rows = mutableListOf<List<String?>>()
        source.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT token_hash, payload_json, ttl_policy_ms FROM plumbot_ui_grant").use { rs ->
                    while (rs.next()) rows += listOf(rs.getString(1), rs.getString(2), rs.getString(3))
                }
            }
        }
        assertEquals(1, rows.size)
        assertEquals(record.tokenHash, rows[0][0])
        assertEquals(record.payloadJson, rows[0][1])
        assertEquals("60000", rows[0][2])
        source.connection.use { c ->
            c.prepareStatement("SELECT COUNT(*) FROM plumbot_ui_grant WHERE token_hash = ?").use { ps ->
                ps.setString(1, grant.token)
                ps.executeQuery().use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) }
            }
        }
    }

    @Test
    fun `ttl over the max is clamped while the original policy value is retained`() {
        val store = newStore(seedStart = 1)
        val clamped = store.mint(listOf(submitRequest(ttl = 10_000L)), now = 1_000L, maxTtlMillis = 4_000L, maxActive = 100).single()
        assertTrue(clamped.ttlClamped)
        assertEquals(10_000L, clamped.record.ttlPolicyMillis)
        assertEquals(5_000L, clamped.record.expiresAt)

        val unclamped = store.mint(listOf(submitRequest(action = "act-2", ttl = 1_000L)), now = 2_000L, maxTtlMillis = 4_000L, maxActive = 100).single()
        assertFalse(unclamped.ttlClamped)
        assertEquals(3_000L, unclamped.record.expiresAt)
    }

    @Test
    fun `capacity is per bot scope and expired rows free space in the same operation`() {
        val source = dataSource()
        val store = newStore(seedStart = 2)
        store.mint(listOf(submitRequest(scope = "onebot:a", ttl = 500L)), 1_000L, 100_000L, 1)
        store.mint(listOf(submitRequest(scope = "onebot:b", ttl = 500L)), 1_000L, 100_000L, 1)

        assertFailsWith<GrantCapacityExceededException> {
            store.mint(listOf(submitRequest(scope = "onebot:a", action = "act-full")), 1_100L, 100_000L, 1)
        }
        assertEquals(1, count(source, "SELECT COUNT(*) FROM plumbot_ui_grant WHERE bot_scope = 'onebot:a'"))

        store.mint(listOf(submitRequest(scope = "onebot:a", action = "act-after-expiry", ttl = 500L)), 1_500L, 100_000L, 1)
        assertEquals(1, count(source, "SELECT COUNT(*) FROM plumbot_ui_grant WHERE bot_scope = 'onebot:a' AND state = 'ACTIVE'"))
    }

    @Test
    fun `one shot consume has exactly one winner under concurrency`() {
        val source = dataSource()
        source.connection.use { c -> c.createStatement().use { it.execute("PRAGMA journal_mode=WAL") } }
        val store = PersistentGrantStore({ SqliteBackedDatabase(source) }, { tokenFor(5) }, { _, _ -> })
        val token = store.mint(listOf(submitRequest()), 1_000L, 60_000L, 100).single().token

        val pool = Executors.newFixedThreadPool(8)
        try {
            val gate = CountDownLatch(1)
            val futures = (1..8).map {
                pool.submit<GrantConsumeResult> { gate.await(); store.consume(token, 2_000L) }
            }
            gate.countDown()
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it is GrantConsumeResult.Success }, results.toString())
            assertEquals(7, results.count { it is GrantConsumeResult.Failure && it.reason == GrantConsumeFailure.ALREADY_CONSUMED }, results.toString())
        } finally {
            pool.shutdownNow()
        }
        assertEquals(GrantState.CONSUMED, store.find(token, 3_000L)?.state)
        val again = store.consume(token, 3_000L) as GrantConsumeResult.Failure
        assertEquals(GrantConsumeFailure.ALREADY_CONSUMED, again.reason)
    }

    @Test
    fun `reusable usage count survives a cache clear and a new store instance`() {
        val path = tempDir.resolve("reusable.db")
        val first = newStore(path)
        val token = first.mint(listOf(commandRequest()), 1_000L).single().token
        val one = first.consume(token, 1_100L) as GrantConsumeResult.Success
        assertEquals(1L, one.record.useCount)
        assertEquals(1_100L, one.record.lastUsedAt)
        assertEquals(2L, (first.consume(token, 1_200L) as GrantConsumeResult.Success).record.useCount)

        first.clearCache()
        val second = newStore(path, seedStart = 50)
        val record = assertNotNull(second.find(token, 1_300L))
        assertEquals(GrantState.ACTIVE, record.state)
        assertEquals(2L, record.useCount)
        assertEquals(1_200L, record.lastUsedAt)
        assertEquals(3L, (second.consume(token, 1_300L) as GrantConsumeResult.Success).record.useCount)
    }

    @Test
    fun `consumed state and the record survive a simulated restart`() {
        val path = tempDir.resolve("restart.db")
        val first = newStore(path)
        val token = first.mint(listOf(submitRequest()), 1_000L).single().token
        assertTrue(first.consume(token, 1_001L) is GrantConsumeResult.Success)

        val second = newStore(path, seedStart = 100)
        val failure = second.consume(token, 1_002L) as GrantConsumeResult.Failure
        assertEquals(GrantConsumeFailure.ALREADY_CONSUMED, failure.reason)
        assertEquals(GrantState.CONSUMED, failure.record?.state)
        assertEquals(GrantState.CONSUMED, second.find(token, 1_003L)?.state)
    }

    @Test
    fun `expired grants are lazily marked EXPIRED and then rejected`() {
        val source = dataSource()
        val store = PersistentGrantStore({ SqliteBackedDatabase(source) }, { tokenFor(8) }, { _, _ -> })
        val token = store.mint(listOf(submitRequest(ttl = 50L)), 1_000L, 60_000L, 100).single().token
        assertEquals(GrantState.ACTIVE, store.find(token, 1_049L)?.state)
        assertEquals(GrantState.EXPIRED, store.find(token, 1_050L)?.state)

        val result = store.consume(token, 1_051L) as GrantConsumeResult.Failure
        assertEquals(GrantConsumeFailure.EXPIRED, result.reason)
        assertEquals(1, count(source, "SELECT COUNT(*) FROM plumbot_ui_grant WHERE state = 'EXPIRED'"))
        assertNull(store.find("g1_" + "A".repeat(32), 2_000L))
    }

    @Test
    fun `revoke backfill and cleanup follow the terminal retention rules`() {
        val source = dataSource()
        val store = newStore(seedStart = 9)
        val token = store.mint(listOf(submitRequest()), 1_000L, 60_000L, 100).single().token
        val hash = GrantTokens.hash(token)

        assertEquals(1, store.backfillSourceMessage(listOf(hash), "raw-msg-1"))
        assertEquals("raw-msg-1", store.find(token, 1_100L)?.sourceMessageRawId)
        store.clearCache()
        assertEquals("raw-msg-1", store.find(token, 1_100L)?.sourceMessageRawId)

        assertEquals(1, store.revoke(listOf(hash)))
        val revoked = store.consume(token, 1_200L) as GrantConsumeResult.Failure
        assertEquals(GrantConsumeFailure.REVOKED, revoked.reason)

        // A terminal row is deleted once its last-used/created timestamp falls behind the retention cutoff.
        assertEquals(1, store.cleanup(now = 1_200L, retentionMillis = 0L))
        assertEquals(0, count(source, "SELECT COUNT(*) FROM plumbot_ui_grant"))
        assertEquals(GrantConsumeFailure.NOT_FOUND, (store.consume(token, 1_300L) as GrantConsumeResult.Failure).reason)

        val activeToken = store.mint(listOf(submitRequest(action = "act-live", ttl = 10_000L)), 1_500L, 60_000L, 100).single().token
        assertEquals(0, store.cleanup(now = 1_500L, retentionMillis = 0L))
        assertEquals(GrantState.ACTIVE, store.find(activeToken, 1_500L)?.state)
        val expiringToken = store.mint(listOf(submitRequest(action = "act-old", ttl = 100L)), 2_000L, 60_000L, 100).single().token
        assertEquals(1, store.cleanup(now = 3_100L, retentionMillis = 1_000L))
        assertNull(store.find(expiringToken, 3_100L))
    }

    @Test
    fun `missing database is unavailable and never silently falls back to memory`() {
        var database: IDatabase? = null
        val store = PersistentGrantStore({ database }, { tokenFor(11) }, { _, _ -> })
        assertFalse(store.available)
        assertNull(store.find(tokenFor(11), 1_000L))

        assertFailsWith<GrantStoreUnavailableException> { store.mint(listOf(submitRequest()), 1_000L) }
        assertFailsWith<GrantStoreUnavailableException> { store.consume(tokenFor(11), 1_000L) }

        database = SqliteBackedDatabase(dataSource())
        assertTrue(store.available)
        val token = store.mint(listOf(submitRequest()), 1_000L).single().token
        assertEquals(GrantState.ACTIVE, store.find(token, 1_000L)?.state)
    }

    @Test
    fun `invalid tokens and invalid mint requests are rejected`() {
        val store = newStore()
        assertEquals(GrantConsumeFailure.INVALID_TOKEN, (store.consume("not-a-token", 0L) as GrantConsumeResult.Failure).reason)
        assertNull(store.find("not-a-token", 0L))
        assertEquals(GrantConsumeFailure.NOT_FOUND, (store.consume(tokenFor(77), 0L) as GrantConsumeResult.Failure).reason)

        assertFailsWith<IllegalArgumentException> { store.mint(listOf(submitRequest(ttl = 0L)), 1_000L) }
        assertFailsWith<IllegalArgumentException> { store.mint(listOf(submitRequest().copy(requesterRawUserId = null)), 1_000L) }
        assertFailsWith<IllegalArgumentException> { store.mint(listOf(submitRequest().copy(actionId = null)), 1_000L) }
    }
}
