// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject

/** 发消息/ACK/群信息的最小协议面；单测用内存 fake 替代真实 HTTP。 */
internal interface QqOfficialMessageApi {
    suspend fun sendGroup(groupOpenid: String, body: JsonObject): JsonObject?

    suspend fun sendC2C(userOpenid: String, body: JsonObject): JsonObject?

    suspend fun ackInteraction(interactionId: String, code: Int)

    suspend fun groupInfo(groupOpenid: String): JsonObject?
}

internal class QqOfficialOpenApiMessageApi(
    private val api: QqOfficialOpenApi
) : QqOfficialMessageApi {
    override suspend fun sendGroup(groupOpenid: String, body: JsonObject): JsonObject? =
        api.sendGroupMessage(groupOpenid, body)

    override suspend fun sendC2C(userOpenid: String, body: JsonObject): JsonObject? =
        api.sendC2CMessage(userOpenid, body)

    override suspend fun ackInteraction(interactionId: String, code: Int) {
        api.ackInteraction(interactionId, code)
    }

    override suspend fun groupInfo(groupOpenid: String): JsonObject? = api.groupInfo(groupOpenid)
}
