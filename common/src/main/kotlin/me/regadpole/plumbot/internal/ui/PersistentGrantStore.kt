// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.database.DatabaseProvider
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * Durable GrantStore over the existing DatabaseProvider DataSource.
 *
 * The provider is consulted on every operation (lazily bound) so a runtime constructed before the
 * database initializes recovers on the next access, and a reloaded database is never masked by an
 * old DataSource. [cache] is only read acceleration; every mutation is a DB conditional update.
 */
internal class PersistentGrantStore(
    private val databaseProvider: () -> me.regadpole.plumbot.api.database.IDatabase? = { DatabaseProvider.getDatabase() },
    private val tokenFactory: () -> String = { GrantTokens.newToken() },
    private val onStorageError: (String, Throwable?) -> Unit = { _, _ -> }
) : GrantStore {
    private val cache = ConcurrentHashMap<String, GrantRecord>()
    private val mintLock = Any()
    private val schemaLock = Any()

    @Volatile
    private var ensuredSource: DataSource? = null

    override val available: Boolean
        get() {
            return try {
                currentSource() != null
            } catch (e: Exception) {
                onStorageError("检查 UI grant 存储可用性失败", e)
                false
            }
        }

    override fun mint(
        requests: List<GrantMintRequest>,
        now: Long,
        maxTtlMillis: Long,
        maxActive: Int
    ): List<MintedGrant> {
        if (requests.isEmpty()) return emptyList()
        require(maxTtlMillis >= 0) { "maxTtlMillis 不能为负数" }
        require(maxActive >= 0) { "maxActive 不能为负数" }
        requests.forEach(::validateRequest)
        return synchronized(mintLock) {
            val source = requireSource()
            source.connection.use { connection ->
                val previousAutoCommit = connection.autoCommit
                connection.autoCommit = false
                try {
                    requests.groupBy { it.botScope }.forEach { (scope, group) ->
                        // 达上限前先在同一事务里清理过期/终态，给本批腾位。
                        UiGrantDao.deleteAtCapacity(connection, scope, now)
                        val active = UiGrantDao.countActive(connection, scope, now)
                        if (active + group.size > maxActive) throw GrantCapacityExceededException()
                    }

                    val minted = ArrayList<MintedGrant>(requests.size)
                    for (request in requests) {
                        val token = tokenFactory()
                        if (!GrantTokens.isValidFormat(token)) {
                            throw GrantStoreException("token 生成器返回了非法 token")
                        }
                        val effectiveTtl = minOf(request.ttlPolicyMillis, maxTtlMillis)
                        val record = GrantRecord(
                            tokenHash = GrantTokens.hash(token),
                            botScope = request.botScope,
                            ownerPluginKey = request.ownerPluginKey,
                            ownerPluginVersion = request.ownerPluginVersion,
                            kind = request.kind,
                            actionId = request.actionId,
                            actionRevision = request.actionRevision,
                            commandId = request.commandId,
                            targetKind = request.targetKind,
                            targetRawId = request.targetRawId,
                            sourceMessageRawId = request.sourceMessageRawId,
                            requesterRawUserId = request.requesterRawUserId,
                            binding = request.binding,
                            usage = request.usage,
                            access = request.access,
                            ttlPolicyMillis = request.ttlPolicyMillis,
                            payloadJson = request.payloadJson,
                            createdAt = now,
                            expiresAt = saturatingAdd(now, effectiveTtl),
                            state = GrantState.ACTIVE,
                            useCount = 0L,
                            lastUsedAt = null
                        )
                        UiGrantDao.insert(connection, record)
                        minted += MintedGrant(token, record, request.ttlPolicyMillis > maxTtlMillis)
                    }
                    connection.commit()
                    minted.forEach { cache[it.record.tokenHash] = it.record }
                    minted
                } catch (e: GrantStoreException) {
                    rollbackQuietly(connection)
                    throw e
                } catch (e: Exception) {
                    rollbackQuietly(connection)
                    onStorageError("铸造 UI 动作授权失败", e)
                    throw GrantStoreException("铸造 UI 动作授权失败", e)
                } finally {
                    runCatching { connection.autoCommit = previousAutoCommit }
                }
            }
        }
    }

    override fun find(token: String, now: Long): GrantRecord? {
        val tokenHash = GrantTokens.hashOrNull(token) ?: return null
        return findHash(tokenHash, now)
    }

    override fun findHash(tokenHash: String, now: Long): GrantRecord? {
        try {
            val cached = cache[tokenHash]
            if (cached != null) {
                if (cached.state == GrantState.ACTIVE && now < cached.expiresAt) return cached
                cache.remove(tokenHash, cached)
            }
            val source = currentSource() ?: return null
            source.connection.use { connection ->
                val record = UiGrantDao.findByHash(connection, tokenHash) ?: run {
                    cache.remove(tokenHash)
                    return null
                }
                if (record.state == GrantState.ACTIVE) {
                    if (now >= record.expiresAt) {
                        UiGrantDao.markExpired(connection, tokenHash, now)
                        cache.remove(tokenHash)
                        return record.copy(state = GrantState.EXPIRED)
                    }
                    cache[tokenHash] = record
                } else {
                    cache.remove(tokenHash)
                }
                return record
            }
        } catch (e: Exception) {
            onStorageError("读取 UI 动作授权失败", e)
            return null
        }
    }

    override fun consume(token: String, now: Long): GrantConsumeResult {
        val tokenHash = GrantTokens.hashOrNull(token) ?: return GrantConsumeResult.Failure(GrantConsumeFailure.INVALID_TOKEN)
        try {
            val source = requireSource()
            source.connection.use { connection ->
                val record = UiGrantDao.findByHash(connection, tokenHash)
                    ?: return GrantConsumeResult.Failure(GrantConsumeFailure.NOT_FOUND)
                if (record.state != GrantState.ACTIVE) {
                    cache.remove(tokenHash)
                    return GrantConsumeResult.Failure(failureOf(record.state), record)
                }
                if (now >= record.expiresAt) {
                    UiGrantDao.markExpired(connection, tokenHash, now)
                    cache.remove(tokenHash)
                    return GrantConsumeResult.Failure(GrantConsumeFailure.EXPIRED, record.copy(state = GrantState.EXPIRED))
                }
                val changed = UiGrantDao.consume(connection, tokenHash, record.usage, now)
                if (changed == 1) {
                    val updated = UiGrantDao.findByHash(connection, tokenHash)!!
                    if (updated.state == GrantState.ACTIVE) cache[tokenHash] = updated else cache.remove(tokenHash)
                    return GrantConsumeResult.Success(updated)
                }
                // 条件更新影响 0 行：并发竞争中另一个点击已消费，或状态刚过期。
                val latest = UiGrantDao.findByHash(connection, tokenHash)
                cache.remove(tokenHash)
                return if (latest == null) {
                    GrantConsumeResult.Failure(GrantConsumeFailure.NOT_FOUND)
                } else {
                    GrantConsumeResult.Failure(failureOf(latest.state), latest)
                }
            }
        } catch (e: GrantStoreException) {
            throw e
        } catch (e: Exception) {
            onStorageError("消费 UI 动作授权失败", e)
            throw GrantStoreException("消费 UI 动作授权失败", e)
        }
    }

    override fun revoke(tokenHashes: Collection<String>): Int {
        if (tokenHashes.isEmpty()) return 0
        try {
            val source = requireSource()
            source.connection.use { connection ->
                val changed = UiGrantDao.revoke(connection, tokenHashes)
                tokenHashes.forEach { cache.remove(it) }
                return changed
            }
        } catch (e: GrantStoreException) {
            throw e
        } catch (e: Exception) {
            onStorageError("回滚 UI 动作授权失败", e)
            throw GrantStoreException("回滚 UI 动作授权失败", e)
        }
    }

    override fun backfillSourceMessage(tokenHashes: Collection<String>, sourceMessageRawId: String): Int {
        if (tokenHashes.isEmpty()) return 0
        try {
            val source = requireSource()
            source.connection.use { connection ->
                val changed = UiGrantDao.backfillSourceMessage(connection, tokenHashes, sourceMessageRawId)
                tokenHashes.forEach { hash -> cache.computeIfPresent(hash) { _, current -> current.copy(sourceMessageRawId = sourceMessageRawId) } }
                return changed
            }
        } catch (e: GrantStoreException) {
            throw e
        } catch (e: Exception) {
            onStorageError("回填 UI 动作授权来源消息失败", e)
            throw GrantStoreException("回填 UI 动作授权来源消息失败", e)
        }
    }

    override fun cleanup(now: Long, retentionMillis: Long): Int {
        try {
            val source = requireSource()
            source.connection.use { connection -> return UiGrantDao.cleanup(connection, now, retentionMillis) }
        } catch (e: GrantStoreException) {
            throw e
        } catch (e: Exception) {
            onStorageError("清理 UI 动作授权失败", e)
            throw GrantStoreException("清理 UI 动作授权失败", e)
        }
    }

    override fun clearCache() {
        cache.clear()
    }

    private fun currentSource(): DataSource? {
        val database = databaseProvider()
        if (database == null) {
            ensuredSource = null
            return null
        }
        val source = database.getConnection()
        ensureSchema(source)
        return source
    }

    private fun requireSource(): DataSource {
        return try {
            currentSource() ?: throw GrantStoreUnavailableException()
        } catch (e: GrantStoreException) {
            throw e
        } catch (e: Exception) {
            throw GrantStoreUnavailableException(e)
        }
    }

    private fun ensureSchema(source: DataSource) {
        if (ensuredSource === source) return
        synchronized(schemaLock) {
            if (ensuredSource === source) return
            source.connection.use { connection -> UiGrantSchema.ensure(connection) }
            ensuredSource = source
            // 新 DataSource 代表数据库实例可能换了：旧读缓存不可再作为依据。
            cache.clear()
        }
    }

    private fun validateRequest(request: GrantMintRequest) {
        if (request.ttlPolicyMillis <= 0) throw IllegalArgumentException("ttlPolicyMillis 必须为正数")
        if (request.botScope.isBlank()) throw IllegalArgumentException("botScope 不能为空")
        if (request.ownerPluginKey.isBlank()) throw IllegalArgumentException("ownerPluginKey 不能为空")
        when (request.kind) {
            GrantKind.SUBMIT -> {
                require(request.actionId != null && request.actionRevision != null) { "SUBMIT 需要 actionId 与 actionRevision" }
                require(request.commandId == null) { "SUBMIT 不能带 commandId" }
            }
            GrantKind.RUN_COMMAND -> {
                require(request.commandId != null) { "RUN_COMMAND 需要 commandId" }
                require(request.actionId == null && request.actionRevision == null) { "RUN_COMMAND 不能带 actionId" }
            }
        }
        when (request.binding) {
            ActionBinding.REQUESTER_ONLY -> require(request.requesterRawUserId != null) { "REQUESTER_ONLY 需要 requesterRawUserId" }
            ActionBinding.ANY_MEMBER -> require(request.requesterRawUserId == null) { "ANY_MEMBER 的 requesterRawUserId 必须为 null" }
        }
    }

    private fun failureOf(state: GrantState): GrantConsumeFailure = when (state) {
        GrantState.EXPIRED -> GrantConsumeFailure.EXPIRED
        GrantState.CONSUMED -> GrantConsumeFailure.ALREADY_CONSUMED
        GrantState.REVOKED -> GrantConsumeFailure.REVOKED
        GrantState.ACTIVE -> GrantConsumeFailure.NOT_ACTIVE
    }

    private fun rollbackQuietly(connection: Connection) {
        runCatching { connection.rollback() }
    }

    private fun saturatingAdd(left: Long, right: Long): Long {
        if (right > 0 && left > Long.MAX_VALUE - right) return Long.MAX_VALUE
        return left + right
    }
}
