// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import java.util.concurrent.ConcurrentHashMap

/** bot_state 的解析结果；缺失字段保持 null，调用方按保守默认处理。 */
internal data class QqOfficialGroupBotState(
    val memberOpenid: String? = null,
    val joinedAt: String? = null,
    val allowProactiveMsg: Boolean? = null,
    val recvMsgSetting: String? = null,
    val memberRole: String? = null,
    val adminPermissions: Map<String, Boolean> = emptyMap()
) {
    val isGroupAdmin: Boolean
        get() = memberRole == "owner" || memberRole == "admin"

    val maxPassiveReplies: Int
        get() = if (isGroupAdmin) QqOfficialPassiveWindow.GROUP_ADMIN_MAX_REPLIES else QqOfficialPassiveWindow.GROUP_MAX_REPLIES

    val allowsAtAll: Boolean
        get() = isGroupAdmin || adminPermissions["at_all_members"] == true
}

/**
 * 群状态的内存视图：由 bot_state 初始加载，并由 §4.6 的状态变更事件增量更新。
 * 只保存协议字段，不持久化；bot_state 缓存 TTL 5 分钟，过期后按保守默认处理。
 */
internal class QqOfficialGroupStateStore(
    private val ttlMillis: Long = DEFAULT_STATE_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private data class Cached(val state: QqOfficialGroupBotState, val expiresAt: Long)

    private val states = ConcurrentHashMap<String, Cached>()
    private val passiveWindowAvailable = ConcurrentHashMap.newKeySet<String>()
    private val c2cAllowed = ConcurrentHashMap<String, Boolean>()
    private val friends = ConcurrentHashMap.newKeySet<String>()

    private fun cached(state: QqOfficialGroupBotState): Cached =
        Cached(state, clock() + ttlMillis.coerceAtLeast(0))

    fun snapshot(groupOpenid: String): QqOfficialGroupBotState? {
        val item = states[groupOpenid] ?: return null
        if (item.expiresAt <= clock()) {
            states.remove(groupOpenid, item)
            return null
        }
        return item.state
    }

    fun update(groupOpenid: String, transform: (QqOfficialGroupBotState) -> QqOfficialGroupBotState) {
        states.compute(groupOpenid) { _, old ->
            val current = old?.takeIf { it.expiresAt > clock() }?.state ?: QqOfficialGroupBotState()
            cached(transform(current))
        }
    }

    fun put(groupOpenid: String, state: QqOfficialGroupBotState) {
        states[groupOpenid] = cached(state)
    }

    /** 事件驱动的失效：只移除缓存，不触碰被动窗口/关系标记。 */
    fun invalidate(groupOpenid: String) {
        states.remove(groupOpenid)
    }

    fun setRecvMsgSetting(groupOpenid: String, setting: String) =
        update(groupOpenid) { it.copy(recvMsgSetting = setting) }

    fun setAllowProactive(groupOpenid: String, allowed: Boolean) =
        update(groupOpenid) { it.copy(allowProactiveMsg = allowed) }

    fun setMemberRole(groupOpenid: String, role: String, permissions: Map<String, Boolean>? = null) =
        update(groupOpenid) { it.copy(memberRole = role, adminPermissions = permissions ?: it.adminPermissions) }

    fun setAdminPermission(groupOpenid: String, permission: String, enabled: Boolean) =
        update(groupOpenid) { it.copy(adminPermissions = it.adminPermissions + (permission to enabled)) }

    fun adminPermissions(groupOpenid: String): Map<String, Boolean> = snapshot(groupOpenid)?.adminPermissions.orEmpty()

    fun setBotMemberOpenid(groupOpenid: String, memberOpenid: String) =
        update(groupOpenid) { it.copy(memberOpenid = memberOpenid) }

    fun botMemberOpenid(groupOpenid: String): String? = snapshot(groupOpenid)?.memberOpenid

    fun markPassiveWindowAvailable(groupOpenid: String) { passiveWindowAvailable.add(groupOpenid) }

    fun isPassiveWindowAvailable(groupOpenid: String): Boolean = groupOpenid in passiveWindowAvailable

    fun clearGroup(groupOpenid: String) {
        states.remove(groupOpenid)
        passiveWindowAvailable.remove(groupOpenid)
    }

    fun setC2CAllowed(openid: String, allowed: Boolean) { c2cAllowed[openid] = allowed }

    fun isC2CAllowed(openid: String): Boolean = c2cAllowed[openid] != false

    fun addFriend(openid: String) { friends.add(openid) }

    fun removeFriend(openid: String) { friends.remove(openid) }

    fun isFriend(openid: String): Boolean = openid in friends

    fun clear() {
        states.clear()
        passiveWindowAvailable.clear()
        c2cAllowed.clear()
        friends.clear()
    }

    companion object {
        const val DEFAULT_STATE_TTL_MILLIS: Long = 5 * 60 * 1000L
    }
}

/** 解析 GET /v2/groups/{group_openid}/bot_state 的响应。 */
internal fun parseQqOfficialGroupBotState(data: com.google.gson.JsonObject): QqOfficialGroupBotState =
    QqOfficialGroupBotState(
        memberOpenid = QqOfficialJson.stringOrNull(data, "member_openid"),
        joinedAt = QqOfficialJson.stringOrNull(data, "joined_at"),
        allowProactiveMsg = QqOfficialJson.booleanOrNull(data, "allow_proactive_msg"),
        recvMsgSetting = QqOfficialJson.stringOrNull(data, "recv_msg_setting"),
        memberRole = QqOfficialJson.stringOrNull(data, "member_role"),
        adminPermissions = parseQqOfficialAdminPermissions(data).orEmpty()
    )

internal fun parseQqOfficialAdminPermissions(data: com.google.gson.JsonObject): Map<String, Boolean>? {
    val array = data.getAsJsonArray("admin_permissions") ?: return null
    val result = LinkedHashMap<String, Boolean>()
    for (element in array) {
        val item = element as? com.google.gson.JsonObject ?: continue
        val permission = QqOfficialJson.stringOrNull(item, "permission") ?: continue
        val authorized = QqOfficialJson.booleanOrNull(item, "group_authorized")
            ?: QqOfficialJson.booleanOrNull(item, "enabled")
            ?: false
        result[permission] = authorized
    }
    return result
}
