// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi

/** Result of trying to claim an event id for processing. */
internal enum class UiDedupeResult { ACQUIRED, DUPLICATE, FULL }

/**
 * In-memory, per bot-instance event dedupe (§8.3). It is a fast first line of defense only:
 * the persistent ONE_SHOT grant remains the authoritative exactly-at-most-once gate across
 * restarts. An entry stays after completion (and after a handler failure) until TTL expiry.
 */
internal class UiEventDedup(
    ttlMillis: Long = 60 * 60 * 1000L,
    maxEntries: Int = 100_000,
    private val audit: UiAudit = UiAudit()
) {
    private data class Key(val botInstanceId: String, val eventId: String)

    private class Entry(val expiresAt: Long, var completed: Boolean = false)

    private val lock = Any()
    private val entries = LinkedHashMap<Key, Entry>()

    @Volatile private var ttlMillis: Long = ttlMillis
    @Volatile private var maxEntries: Int = maxEntries

    init {
        require(ttlMillis > 0) { "ttlMillis must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    /** Applies a reloaded bot-ui.dedupe snapshot. Existing entries keep their original expiresAt. */
    fun reconfigure(ttlMillis: Long, maxEntries: Int) {
        require(ttlMillis > 0) { "ttlMillis must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        this.ttlMillis = ttlMillis
        this.maxEntries = maxEntries
    }

    /**
     * Atomically claims (botInstanceId, eventId) for the caller. A DUPLICATE or FULL result
     * means the caller must reject the event and must not consume a grant.
     */
    fun tryBegin(botInstanceId: String, eventId: String, now: Long): UiDedupeResult {
        synchronized(lock) {
            purgeExpiredLocked(now)
            val key = Key(botInstanceId, eventId)
            if (entries.containsKey(key)) {
                audit.emit(UiAuditRecord(UiAuditCode.INTERACTION_DUPLICATE))
                return UiDedupeResult.DUPLICATE
            }
            if (entries.size >= maxEntries) {
                val oldestCompleted = entries.entries.firstOrNull { it.value.completed }?.key
                if (oldestCompleted == null) {
                    audit.emit(UiAuditRecord(UiAuditCode.INTERACTION_DUPLICATE, reason = UiRejectionReason.DEDUPE_FULL))
                    return UiDedupeResult.FULL
                }
                entries.remove(oldestCompleted)
            }
            entries[key] = Entry(expiresAt = safeAdd(now, ttlMillis))
            return UiDedupeResult.ACQUIRED
        }
    }

    /** Marks a claimed event as finished; a completed or failed event is still a duplicate until TTL. */
    fun complete(botInstanceId: String, eventId: String) {
        synchronized(lock) {
            entries[Key(botInstanceId, eventId)]?.completed = true
        }
    }

    /** Removes expired entries and returns how many were removed. */
    fun purgeExpired(now: Long): Int = synchronized(lock) { purgeExpiredLocked(now) }

    internal fun size(): Int = synchronized(lock) { entries.size }

    private fun purgeExpiredLocked(now: Long): Int {
        var removed = 0
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAt <= now) {
                iterator.remove()
                removed++
            }
        }
        return removed
    }

    private fun safeAdd(a: Long, b: Long): Long {
        val sum = a + b
        return if (((a xor sum) and (b xor sum)) < 0) Long.MAX_VALUE else sum
    }
}
