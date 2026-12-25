// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import java.util.ArrayDeque

/**
 * QQ 被动回复窗口：普通消息在 60 分钟内、每条 msg_id 最多回复 5 次（机器人是群主/管理员时 50 次，
 * 但适配器不假定管理权限，按 5 次保守处理）。C2C 为 4 次。
 *
 * 同一会话可能有多条入站消息，发送时选择最近一条尚有余量的 msg_id，并递增 msg_seq；
 * 全部耗尽后返回 null，由发送方走主动消息。
 */
internal class QqOfficialPassiveWindow(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = 60L * 60L * 1000L
) {
    private data class Entry(
        val messageId: String,
        val expiresAtMillis: Long,
        val maxReplies: Int,
        var usedReplies: Int = 0
    )

    private val lock = Any()
    private val entries = HashMap<String, ArrayDeque<Entry>>()

    fun remember(conversationId: String, messageId: String, maxReplies: Int) {
        if (conversationId.isBlank() || messageId.isBlank() || maxReplies <= 0) return
        val now = clock()
        synchronized(lock) {
            val queue = entries.getOrPut(conversationId) { ArrayDeque() }
            if (queue.any { it.messageId == messageId && it.expiresAtMillis > now }) return
            queue.removeAll { it.expiresAtMillis <= now || it.messageId == messageId }
            queue.addLast(Entry(messageId, now + ttlMillis, maxReplies))
        }
    }

    fun next(conversationId: String): QqOfficialReplyTarget? {
        val now = clock()
        synchronized(lock) {
            val queue = entries[conversationId] ?: return null
            queue.removeAll { it.expiresAtMillis <= now || it.usedReplies >= it.maxReplies }
            if (queue.isEmpty()) {
                entries.remove(conversationId)
                return null
            }
            val entry = queue.last()
            entry.usedReplies++
            return QqOfficialReplyTarget.PassiveMessage(entry.messageId, entry.usedReplies)
        }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    internal fun trackedConversations(): Int = synchronized(lock) { entries.size }
}
