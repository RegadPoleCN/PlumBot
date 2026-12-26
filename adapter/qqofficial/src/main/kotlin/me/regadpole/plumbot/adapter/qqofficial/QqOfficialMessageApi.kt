// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject

/** 发消息、ACK、群信息、富媒体上传与素材库的最小协议面；单测用内存 fake 替代真实 HTTP。 */
internal interface QqOfficialMessageApi {
    suspend fun sendGroup(groupOpenid: String, body: JsonObject): JsonObject?

    suspend fun sendC2C(userOpenid: String, body: JsonObject): JsonObject?

    suspend fun ackInteraction(interactionId: String, code: Int)

    suspend fun groupInfo(groupOpenid: String): JsonObject?

    /** GET /v2/groups/{group_openid}/bot_state（需 group_info_enabled / bot_state_enabled 门控调用方）。 */
    suspend fun botState(groupOpenid: String): JsonObject?

    /** GET /v2/groups/{group_openid}/members 分页成员列表。 */
    suspend fun listMembers(groupOpenid: String, cursor: String? = null, limit: Int? = null): JsonObject?

    /** GET /v2/groups/{group_openid}/members/{member_openid} 单个成员。 */
    suspend fun getMember(groupOpenid: String, memberOpenid: String): JsonObject?

    // ---- 原生指令面板与单聊菜单 ----

    suspend fun listPanels(scope: String, cursor: String? = null, limit: Int? = null): JsonObject?

    suspend fun createPanel(body: JsonObject): JsonObject?

    suspend fun updatePanel(panelId: String, body: JsonObject): JsonObject?

    suspend fun putMenu(body: JsonObject): JsonObject?

    // ---- 富媒体分片上传（群聊 / 单聊完全隔离） ----

    suspend fun uploadPrepare(groupOpenid: String, body: JsonObject): JsonObject?

    suspend fun uploadPartFinish(groupOpenid: String, body: JsonObject): JsonObject?

    suspend fun mergeFiles(groupOpenid: String, body: JsonObject): JsonObject?

    suspend fun uploadPrepareC2C(userOpenid: String, body: JsonObject): JsonObject?

    suspend fun uploadPartFinishC2C(userOpenid: String, body: JsonObject): JsonObject?

    suspend fun mergeFilesC2C(userOpenid: String, body: JsonObject): JsonObject?

    suspend fun putPresigned(url: String, bytes: ByteArray, contentType: String, timeoutMillis: Long): QqOfficialHttpResponse

    // ---- Markdown 图片素材 ----

    suspend fun mediaImagePrepare(body: JsonObject): JsonObject?

    suspend fun mediaImageComplete(body: JsonObject): JsonObject?

    suspend fun listMediaImages(cursor: String? = null): JsonObject?

    suspend fun deleteMediaImage(imageId: String)
}

internal class QqOfficialOpenApiMessageApi(
    private val api: QqOfficialOpenApi
) : QqOfficialMessageApi {
    override suspend fun sendGroup(groupOpenid: String, body: JsonObject): JsonObject? =
        api.sendGroupMessage(groupOpenid, body, maxAttempts = 1)

    override suspend fun sendC2C(userOpenid: String, body: JsonObject): JsonObject? =
        api.sendC2CMessage(userOpenid, body, maxAttempts = 1)

    override suspend fun ackInteraction(interactionId: String, code: Int) {
        api.ackInteraction(interactionId, code)
    }

    override suspend fun groupInfo(groupOpenid: String): JsonObject? = api.groupInfo(groupOpenid)

    override suspend fun botState(groupOpenid: String): JsonObject? = api.botState(groupOpenid)

    override suspend fun listMembers(groupOpenid: String, cursor: String?, limit: Int?): JsonObject? =
        api.listMembers(groupOpenid, cursor, limit)

    override suspend fun getMember(groupOpenid: String, memberOpenid: String): JsonObject? =
        api.getMember(groupOpenid, memberOpenid)

    override suspend fun listPanels(scope: String, cursor: String?, limit: Int?): JsonObject? =
        api.listPanels(scope, cursor, limit)

    override suspend fun createPanel(body: JsonObject): JsonObject? = api.createPanel(body)

    override suspend fun updatePanel(panelId: String, body: JsonObject): JsonObject? =
        api.updatePanel(panelId, body)

    override suspend fun putMenu(body: JsonObject): JsonObject? = api.putMenu(body)

    override suspend fun uploadPrepare(groupOpenid: String, body: JsonObject): JsonObject? =
        api.uploadPrepare(groupOpenid, body)

    override suspend fun uploadPartFinish(groupOpenid: String, body: JsonObject): JsonObject? =
        api.uploadPartFinish(groupOpenid, body)

    override suspend fun mergeFiles(groupOpenid: String, body: JsonObject): JsonObject? =
        api.mergeFiles(groupOpenid, body)

    override suspend fun uploadPrepareC2C(userOpenid: String, body: JsonObject): JsonObject? =
        api.uploadPrepareC2C(userOpenid, body)

    override suspend fun uploadPartFinishC2C(userOpenid: String, body: JsonObject): JsonObject? =
        api.uploadPartFinishC2C(userOpenid, body)

    override suspend fun mergeFilesC2C(userOpenid: String, body: JsonObject): JsonObject? =
        api.mergeFilesC2C(userOpenid, body)

    override suspend fun putPresigned(
        url: String, bytes: ByteArray, contentType: String, timeoutMillis: Long
    ): QqOfficialHttpResponse = api.putPresigned(url, bytes, contentType, timeoutMillis)

    override suspend fun mediaImagePrepare(body: JsonObject): JsonObject? = api.mediaImagePrepare(body)

    override suspend fun mediaImageComplete(body: JsonObject): JsonObject? = api.mediaImageComplete(body)

    override suspend fun listMediaImages(cursor: String?): JsonObject? = api.listMediaImages(cursor)

    override suspend fun deleteMediaImage(imageId: String) = api.deleteMediaImage(imageId)
}
