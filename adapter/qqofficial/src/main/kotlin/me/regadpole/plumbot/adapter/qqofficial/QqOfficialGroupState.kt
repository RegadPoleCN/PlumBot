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
 * 只保存协议字段，不持久化；未知群返回 null（调用方走保守默认）。
 */
internal class QqOfficialGroupStateStore {
    private val states = ConcurrentHashMap<String, QqOfficialGroupBotState>()
    private val passiveWindowAvailable = ConcurrentHashMap.newKeySet<String>()
    private val c2cAllowed = ConcurrentHashMap<String, Boolean>()
    private val friends = ConcurrentHashMap.newKeySet<String>()

    fun snapshot(groupOpenid: String): QqOfficialGroupBotState? = states[groupOpenid]

    fun update(groupOpenid: String, transform: (QqOfficialGroupBotState) -> QqOfficialGroupBotState) {
        states.compute(groupOpenid) { _, old -> transform(old ?: QqOfficialGroupBotState()) }
    }

    fun put(groupOpenid: String, state: QqOfficialGroupBotState) {
        states[groupOpenid] = state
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
}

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
