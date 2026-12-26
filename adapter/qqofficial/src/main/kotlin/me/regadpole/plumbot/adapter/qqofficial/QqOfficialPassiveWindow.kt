// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import java.util.ArrayDeque

/**
 * QQ 被动回复窗口租约：消息在 60 分钟内有效，每条 msg_id 可回复的次数由调用方动态传入
 * （普通群 5、管理员/群主群 50、单聊 4）。这里只登记和分配序号，不假定管理权限。
 *
 * acquire 会先占用一次额度和 seq；发送方按错误处置决定 commit（成功，无需改动）、
 * refund（明确未送达才退回次数，seq 不回退）或 drop（被动凭证失效，整条移除）。
 */
internal data class PassiveLease(
    val conversationId: String,
    val messageId: String,
    val seq: Int
)

internal class QqOfficialPassiveWindow(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = 60L * 60L * 1000L
) {
    private data class Entry(
        val messageId: String,
        val expiresAtMillis: Long,
        var nextSeq: Int = 0,
        var usedReplies: Int = 0
    )

    private data class LeaseKey(val conversationId: String, val messageId: String, val seq: Int)

    private val lock = Any()
    private val entries = HashMap<String, ArrayDeque<Entry>>()
    private val activeLeases = HashSet<LeaseKey>()

    /** 只登记消息，不写死次数；同一个 messageId 重复登记不重置预算。 */
    fun remember(conversationId: String, messageId: String) {
        if (conversationId.isBlank() || messageId.isBlank()) return
        val now = clock()
        synchronized(lock) {
            val queue = entries.getOrPut(conversationId) { ArrayDeque() }
            if (queue.any { it.messageId == messageId && it.expiresAtMillis > now }) return
            queue.removeAll { it.expiresAtMillis <= now || it.messageId == messageId }
            queue.addLast(Entry(messageId, now + ttlMillis))
        }
    }

    /** 选最近一条未耗尽消息并原子地占一个 seq；没有可用消息返回 null。 */
    fun acquire(conversationId: String, maxReplies: Int): PassiveLease? {
        if (maxReplies <= 0) return null
        val now = clock()
        synchronized(lock) {
            val queue = entries[conversationId] ?: return null
            queue.removeAll { it.expiresAtMillis <= now || it.usedReplies >= maxReplies }
            if (queue.isEmpty()) {
                entries.remove(conversationId)
                return null
            }
            val entry = queue.last()
            entry.nextSeq++
            entry.usedReplies++
            val lease = PassiveLease(conversationId, entry.messageId, entry.nextSeq)
            activeLeases.add(LeaseKey(lease.conversationId, lease.messageId, lease.seq))
            return lease
        }
    }

    /** 成功或平台去重：额度已经占用，只结束租约。 */
    fun commit(lease: PassiveLease) {
        synchronized(lock) { activeLeases.remove(LeaseKey(lease.conversationId, lease.messageId, lease.seq)) }
    }

    /** 明确未送达：退回一次已用额度，但 seq 永不回退，后续序号仍唯一。 */
    fun refund(lease: PassiveLease) {
        synchronized(lock) {
            if (!activeLeases.remove(LeaseKey(lease.conversationId, lease.messageId, lease.seq))) return
            val entry = entries[lease.conversationId]?.firstOrNull { it.messageId == lease.messageId } ?: return
            if (entry.usedReplies > 0) entry.usedReplies--
        }
    }

    /** 被动凭证失效：该消息整条作废，不再尝试；旧租约的后续处置均为空操作。 */
    fun drop(lease: PassiveLease) {
        synchronized(lock) {
            activeLeases.remove(LeaseKey(lease.conversationId, lease.messageId, lease.seq))
            val queue = entries[lease.conversationId] ?: return
            queue.removeAll { it.messageId == lease.messageId }
            if (queue.isEmpty()) entries.remove(lease.conversationId)
        }
    }

    /** 群被移出机器人时清掉该会话的全部被动窗口与在途租约。 */
    fun clearConversation(conversationId: String) {
        synchronized(lock) {
            entries.remove(conversationId)
            activeLeases.removeAll { it.conversationId == conversationId }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            activeLeases.clear()
        }
    }

    internal fun trackedConversations(): Int = synchronized(lock) { entries.size }

    internal fun outstandingLeases(): Int = synchronized(lock) { activeLeases.size }

    companion object {
        const val GROUP_MAX_REPLIES = 5
        const val GROUP_ADMIN_MAX_REPLIES = 50
        const val C2C_MAX_REPLIES = 4

        fun groupMaxReplies(isAdmin: Boolean): Int = if (isAdmin) GROUP_ADMIN_MAX_REPLIES else GROUP_MAX_REPLIES
    }
}
