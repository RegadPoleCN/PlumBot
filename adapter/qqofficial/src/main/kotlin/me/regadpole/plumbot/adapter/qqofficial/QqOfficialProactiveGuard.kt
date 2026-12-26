// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.ArrayDeque

internal enum class QqOfficialProactiveAudience { GROUP, FRIEND }

internal enum class QqOfficialProactiveDenyReason(val description: String) {
    QUIET_HOURS("静默时段（Asia/Shanghai 00:00:00–05:59:59）"),
    GROUP_DISABLED("群已关闭主动消息"),
    USER_DISABLED("用户已拒收主动消息"),
    BOT_QPM("达到机器人每分钟主动消息上限"),
    RELATIONSHIP_QPM("达到单关系每分钟主动消息上限"),
    GROUP_DAILY("达到群每日主动消息上限"),
    FRIEND_DAILY("达到好友每日主动消息上限"),
    AT_ALL_DISABLED("本地已禁用 @全体"),
    AT_ALL_FORBIDDEN("没有 @全体 权限"),
    AT_ALL_LIMITED("该群今日 @全体 次数已用尽")
}

/**
 * 主动消息本地治理（进程内、非权威）：静默时段、会话允许标记、滑动频控、自然日上限与 @全体预检。
 * 平台错误码是最终权威；本类只减少已知无意义的请求，不跨进程共享计数。
 */
internal class QqOfficialProactiveGuard(
    private val config: QqOfficialConfig,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
) {
    private data class DayCount(val day: LocalDate, val count: Int)

    private val lock = Any()
    private val botMinute = ArrayDeque<Long>()
    private val relationshipMinute = HashMap<String, ArrayDeque<Long>>()
    private val groupDaily = HashMap<String, DayCount>()
    private val friendDaily = HashMap<String, DayCount>()
    private val groupAllowed = HashMap<String, Boolean>()
    private val userAllowed = HashMap<String, Boolean>()
    private val groupAtAllAllowed = HashMap<String, Boolean>()
    private val atAllDaily = HashMap<String, DayCount>()

    /** 静默时段等平台信号最近一次记录，仅供诊断，不代表长期开关。 */
    var lastQuietHoursSignalAtMillis: Long? = null
        private set

    fun checkGroup(groupOpenid: String): QqOfficialProactiveDenyReason? =
        check(QqOfficialProactiveAudience.GROUP, groupOpenid)

    fun checkFriend(userOpenid: String): QqOfficialProactiveDenyReason? =
        check(QqOfficialProactiveAudience.FRIEND, userOpenid)

    /**
     * 完整预检并在允许时原子占一次额度。返回 null 表示放行；返回原因表示发送前拒绝（不消耗任何计数）。
     */
    fun check(audience: QqOfficialProactiveAudience, conversationId: String): QqOfficialProactiveDenyReason? {
        if (!config.proactiveGovernanceEnabled) return null
        val now = nowMillis()
        val local = Instant.ofEpochMilli(now).atZone(zone)
        synchronized(lock) {
            if (config.proactiveQuietHoursEnabled && local.toLocalTime().toSecondOfDay() < 6 * 3600) {
                return QqOfficialProactiveDenyReason.QUIET_HOURS
            }
            if (audience == QqOfficialProactiveAudience.GROUP && groupAllowed[conversationId] == false) {
                return QqOfficialProactiveDenyReason.GROUP_DISABLED
            }
            if (audience == QqOfficialProactiveAudience.FRIEND && userAllowed[conversationId] == false) {
                return QqOfficialProactiveDenyReason.USER_DISABLED
            }

            pruneMinute(botMinute, now)
            if (botMinute.size >= config.proactiveBotQpm) return QqOfficialProactiveDenyReason.BOT_QPM
            val relationshipKey = audience.name + ":" + conversationId
            val relationship = relationshipMinute.getOrPut(relationshipKey) { ArrayDeque() }
            pruneMinute(relationship, now)
            if (relationship.size >= config.proactivePerRelationshipQpm) {
                return QqOfficialProactiveDenyReason.RELATIONSHIP_QPM
            }

            val today = local.toLocalDate()
            if (audience == QqOfficialProactiveAudience.GROUP) {
                if (countToday(groupDaily[conversationId], today) >= config.proactivePerGroupDaily) {
                    return QqOfficialProactiveDenyReason.GROUP_DAILY
                }
            } else {
                if (countToday(friendDaily[conversationId], today) >= config.proactivePerFriendDaily) {
                    return QqOfficialProactiveDenyReason.FRIEND_DAILY
                }
            }

            botMinute.addLast(now)
            relationship.addLast(now)
            if (audience == QqOfficialProactiveAudience.GROUP) {
                groupDaily[conversationId] = DayCount(today, countToday(groupDaily[conversationId], today) + 1)
            } else {
                friendDaily[conversationId] = DayCount(today, countToday(friendDaily[conversationId], today) + 1)
            }
            return null
        }
    }

    // ---- 会话允许标记（来自事件 / bot_state / 平台错误码） ----

    fun setGroupAllowed(groupOpenid: String, allowed: Boolean) {
        synchronized(lock) { groupAllowed[groupOpenid] = allowed }
    }

    fun setUserAllowed(userOpenid: String, allowed: Boolean) {
        synchronized(lock) { userAllowed[userOpenid] = allowed }
    }

    fun onGroupBotProactiveMsgChange(groupOpenid: String, allowed: Boolean) = setGroupAllowed(groupOpenid, allowed)

    fun onC2CMsgReject(userOpenid: String) = setUserAllowed(userOpenid, false)

    fun onC2CMsgReceive(userOpenid: String) = setUserAllowed(userOpenid, true)

    // ---- @全体（在 passiveWindow.acquire 之前调用，被拒时不消耗被动租约） ----

    /** 平台 bot_state 已知时调用：owner/admin 或 at_all_members 授权才允许。 */
    fun updateGroupFromBotState(groupOpenid: String, memberRole: String?, atAllMembersAuthorized: Boolean) {
        synchronized(lock) {
            groupAtAllAllowed[groupOpenid] =
                memberRole == "owner" || memberRole == "admin" || atAllMembersAuthorized
        }
    }

    fun setGroupAtAllAllowed(groupOpenid: String, allowed: Boolean) {
        synchronized(lock) { groupAtAllAllowed[groupOpenid] = allowed }
    }

    /** 预检成功即占一次当日额度；返回 null 表示放行。 */
    fun checkAtAll(groupOpenid: String): QqOfficialProactiveDenyReason? {
        if (config.atAllDailyLimit <= 0) return QqOfficialProactiveDenyReason.AT_ALL_DISABLED
        val today = Instant.ofEpochMilli(nowMillis()).atZone(zone).toLocalDate()
        synchronized(lock) {
            if (groupAtAllAllowed[groupOpenid] == false) return QqOfficialProactiveDenyReason.AT_ALL_FORBIDDEN
            val used = countToday(atAllDaily[groupOpenid], today)
            if (used >= config.atAllDailyLimit) return QqOfficialProactiveDenyReason.AT_ALL_LIMITED
            atAllDaily[groupOpenid] = DayCount(today, used + 1)
            return null
        }
    }

    /** 平台返回 AT_ALL_LIMITED：记该群当日 @全体已用尽。 */
    fun recordAtAllLimited(groupOpenid: String) {
        val today = Instant.ofEpochMilli(nowMillis()).atZone(zone).toLocalDate()
        synchronized(lock) { atAllDaily[groupOpenid] = DayCount(today, config.atAllDailyLimit.coerceAtLeast(1)) }
    }

    // ---- 平台错误码状态更新 ----

    /** 返回 true 表示该处置已应用到本治理器的状态。 */
    fun applyErrorDisposition(
        disposition: QqOfficialErrorDisposition,
        audience: QqOfficialProactiveAudience,
        conversationId: String
    ): Boolean = synchronized(lock) {
        when (disposition) {
            QqOfficialErrorDisposition.PROACTIVE_GROUP_DISABLED -> {
                if (audience == QqOfficialProactiveAudience.GROUP) groupAllowed[conversationId] = false
                true
            }
            QqOfficialErrorDisposition.PROACTIVE_USER_DISABLED -> {
                if (audience == QqOfficialProactiveAudience.FRIEND) userAllowed[conversationId] = false
                true
            }
            QqOfficialErrorDisposition.CLEAR_RELATION -> {
                clearRelation(audience, conversationId)
                true
            }
            QqOfficialErrorDisposition.PROACTIVE_QUIET_HOURS -> {
                lastQuietHoursSignalAtMillis = nowMillis()
                true
            }
            QqOfficialErrorDisposition.AT_ALL_LIMITED -> {
                atAllDaily[conversationId] =
                    DayCount(Instant.ofEpochMilli(nowMillis()).atZone(zone).toLocalDate(), config.atAllDailyLimit.coerceAtLeast(1))
                true
            }
            else -> false
        }
    }

    private fun clearRelation(audience: QqOfficialProactiveAudience, conversationId: String) {
        if (audience == QqOfficialProactiveAudience.GROUP) {
            groupAllowed.remove(conversationId)
            groupAtAllAllowed.remove(conversationId)
            atAllDaily.remove(conversationId)
        } else {
            userAllowed.remove(conversationId)
        }
        // 关系缓存失效：两种命名空间下该 id 的本地计数一并清掉，避免旧关系计数污染新关系。
        relationshipMinute.remove(audience.name + ":" + conversationId)
        groupDaily.remove(conversationId)
        friendDaily.remove(conversationId)
    }

    private fun pruneMinute(queue: ArrayDeque<Long>, now: Long) {
        val cutoff = now - 60_000L
        while (queue.isNotEmpty() && queue.first() <= cutoff) queue.removeFirst()
    }

    private fun countToday(value: DayCount?, today: LocalDate): Int =
        if (value != null && value.day == today) value.count else 0

    fun clear() {
        synchronized(lock) {
            botMinute.clear()
            relationshipMinute.clear()
            groupDaily.clear()
            friendDaily.clear()
            groupAllowed.clear()
            userAllowed.clear()
            groupAtAllAllowed.clear()
            atAllDaily.clear()
            lastQuietHoursSignalAtMillis = null
        }
    }
}
