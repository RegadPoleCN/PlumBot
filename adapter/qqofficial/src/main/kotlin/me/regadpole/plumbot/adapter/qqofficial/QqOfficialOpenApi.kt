// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * QQ Bot v2 OpenAPI 的薄封装：统一鉴权头、错误分类与 401 刷新 token。
 *
 * 这里不实现具体业务方法（发消息/取群信息在 C13 的协议层），只提供请求原语。
 * 业务重试由调用方按 QqOfficialApiError.retryable 决定，避免对非幂等消息盲目重发。
 */
internal class QqOfficialOpenApi(
    private val config: QqOfficialConfig,
    private val transport: QqOfficialHttpTransport,
    private val tokens: QqOfficialAccessTokenProvider,
    private val userAgent: String = "PlumBot-QQOfficial"
) {

    private val gson = Gson()

    suspend fun request(
        method: String,
        path: String,
        body: JsonObject? = null,
        retryOnUnauthorized: Boolean = true
    ): JsonObject? {
        require(path.startsWith('/')) { "OpenAPI path 必须以 / 开头" }
        var forceRefresh = false
        var attempt = 0
        while (true) {
            val token = tokens.get(forceRefresh)
            val headers = linkedMapOf(
                "Authorization" to "QQBot " + token,
                "Accept" to "application/json",
                "User-Agent" to userAgent
            )
            if (body != null) headers["Content-Type"] = "application/json"
            val response = transport.execute(
                QqOfficialHttpRequest(
                    method = method,
                    url = config.apiBaseUrl + path,
                    headers = headers,
                    body = body?.let(gson::toJson)
                )
            )
            if (response.statusCode == 401 && retryOnUnauthorized && attempt == 0) {
                tokens.invalidate()
                forceRefresh = true
                attempt++
                continue
            }
            if (response.statusCode !in 200..299) {
                throw QqOfficialApiException(
                    QqOfficialErrorClassifier.classify(
                        response.statusCode,
                        response.body,
                        response.header("Retry-After")
                    )
                )
            }
            if (response.body.isBlank()) return null
            val json = QqOfficialJson.parseObject(response.body)
                ?: throw invalidResponse("OpenAPI 响应不是 JSON 对象")
            QqOfficialErrorClassifier.businessError(response.statusCode, json)?.let {
                throw QqOfficialApiException(it)
            }
            return json
        }
    }

    suspend fun getSelf(): JsonObject =
        request("GET", "/users/@me") ?: throw invalidResponse("用户信息响应为空")

    /** 网关地址来自官方接口；只接受 wss（本机回环调试允许 ws）。 */
    suspend fun gatewayUrl(): String {
        val json = request("GET", "/gateway/bot") ?: throw invalidResponse("网关响应为空")
        val url = QqOfficialJson.stringOrNull(json, "url")?.trim().orEmpty()
        if (url.isEmpty()) throw invalidResponse("网关响应缺少 url")
        val uri = try {
            URI(url)
        } catch (_: RuntimeException) {
            throw invalidResponse("网关 url 无效")
        }
        val scheme = uri.scheme?.lowercase()
        val loopback = uri.host in setOf("localhost", "127.0.0.1", "::1")
        if (scheme != "wss" && !(scheme == "ws" && loopback)) {
            throw invalidResponse("网关 url 必须使用 wss")
        }
        if (uri.host.isNullOrBlank()) throw invalidResponse("网关 url 缺少 host")
        return url
    }

    /** 发送群消息；响应体可能为空，不能因为缺少 id 就判定失败。 */
    suspend fun sendGroupMessage(groupOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/groups/" + encodeSegment(groupOpenid) + "/messages", body)

    /** 发送单聊消息。 */
    suspend fun sendC2CMessage(userOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/users/" + encodeSegment(userOpenid) + "/messages", body)

    /**
     * 回应按钮交互（ACK）。QQ 只允许 ACK 一次，且指令按钮的 ACK 窗口约 3 秒；
     * 0=成功，1=失败。重复 ACK 会得到平台错误，因此调用方必须先做幂等保护。
     */
    suspend fun ackInteraction(interactionId: String, code: Int) {
        request(
            "PUT",
            "/interactions/" + encodeSegment(interactionId),
            JsonObject().apply { addProperty("code", code) }
        )
    }

    /** 群基本信息（群名等）；平台未开放时由调用方回落原始 ID。 */
    suspend fun groupInfo(groupOpenid: String): JsonObject? =
        request("GET", "/v2/groups/" + encodeSegment(groupOpenid) + "/info")

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun invalidResponse(message: String): QqOfficialApiException =
        QqOfficialApiException(
            QqOfficialApiError(
                statusCode = 200,
                code = null,
                message = message,
                kind = QqOfficialErrorKind.PERMANENT
            )
        )
}
