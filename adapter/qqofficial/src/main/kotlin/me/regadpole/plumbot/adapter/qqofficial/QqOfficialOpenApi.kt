// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * 官方接口频率限制（v1.55.1 文档快照）。v1 不造进程内统一限流器（多进程无效、数值可变）：
 * 靠 member_preload_max_pages 限页、NativeSurface.sync 合并与平台 429 兜底。
 */
internal object QqOfficialApiLimits {
    const val GROUP_BOT_STATE_QPS = 30
    const val GROUP_INFO_QPS = 30
    const val GROUP_MEMBER_DETAIL_QPM = 30
    const val GROUP_MEMBER_LIST_QPM = 60
    const val UPLOAD_PREPARE_QPS = 10
    const val UPLOAD_PART_FINISH_QPS = 10
    const val GROUP_FILES_MERGE_QPS = 50
    const val PANEL_LIST_QPM = 30
    const val PANEL_CREATE_QPM = 10
    const val PANEL_UPDATE_QPM = 10
    const val MENU_GET_QPM = 30
    const val MENU_PUT_QPM = 5
}

/**
 * QQ Bot v2 OpenAPI 的薄封装：统一鉴权头、错误分类、401/40011027 刷新一次与有界退避。
 *
 * 业务层只按 QqOfficialErrorDisposition 行动；绝不按 message 文本猜。每次重试复用同一个序列化后的
 * 请求文本（包括同一 msg_seq），不重新构建消息。
 */
internal class QqOfficialOpenApi(
    private val config: QqOfficialConfig,
    private val transport: QqOfficialHttpTransport,
    private val tokens: QqOfficialAccessTokenProvider,
    private val userAgent: String = "PlumBot-QQOfficial",
    private val retryPolicy: QqOfficialRetryPolicy = QqOfficialRetryPolicy(config),
    private val onWarning: (String) -> Unit = {}
) {

    private val gson = Gson()

    suspend fun request(
        method: String,
        path: String,
        body: JsonObject? = null,
        retryOnUnauthorized: Boolean = true,
        maxAttempts: Int = retryPolicy.maxAttempts
    ): JsonObject? {
        require(path.startsWith('/')) { "OpenAPI path 必须以 / 开头" }
        val serializedBody = body?.let(gson::toJson)
        var forceRefresh = false
        var refreshedOnce = false
        var attemptsUsed = 1
        while (true) {
            val token = tokens.get(forceRefresh)
            val headers = linkedMapOf(
                "Authorization" to "QQBot " + token,
                "Accept" to "application/json",
                "User-Agent" to userAgent
            )
            if (serializedBody != null) headers["Content-Type"] = "application/json"
            val response = try {
                transport.execute(
                    QqOfficialHttpRequest(
                        method = method,
                        url = config.apiBaseUrl + path,
                        headers = headers,
                        body = serializedBody
                    )
                )
            } catch (e: QqOfficialTransportException) {
                if (attemptsUsed >= maxAttempts) {
                    warn("QQ 官方 API 传输异常，已达上限：attempt=" + attemptsUsed)
                    throw e
                }
                warn("QQ 官方 API 传输异常，退避重试：attempt=" + attemptsUsed + ", error=" + e.javaClass.simpleName)
                retryPolicy.sleepBeforeRetry(attemptsUsed)
                attemptsUsed++
                continue
            }
            if (response.statusCode == 401 && retryOnUnauthorized && !refreshedOnce) {
                tokens.invalidate()
                forceRefresh = true
                refreshedOnce = true
                continue
            }
            if (response.statusCode !in 200..299) {
                val error = QqOfficialErrorClassifier.classify(
                    response.statusCode,
                    response.body,
                    response.header("Retry-After"),
                    response.header("X-Tps-trace-ID"),
                    afterTokenRefresh = refreshedOnce
                )
                if (error.disposition == QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY && retryOnUnauthorized && !refreshedOnce) {
                    tokens.invalidate()
                    forceRefresh = true
                    refreshedOnce = true
                    continue
                }
                if (error.disposition == QqOfficialErrorDisposition.RETRY) {
                    if (attemptsUsed >= maxAttempts) {
                        warn(error.logSummary(attemptsUsed))
                        throw QqOfficialApiException(error)
                    }
                    warn(error.logSummary(attemptsUsed))
                    retryPolicy.sleepBeforeRetry(attemptsUsed, error.retryAfterMillis)
                    attemptsUsed++
                    continue
                }
                warn(error.logSummary(attemptsUsed))
                throw QqOfficialApiException(error)
            }
            if (response.body.isBlank()) return null
            val json = QqOfficialJson.parseObject(response.body)
                ?: throw invalidResponse("OpenAPI 响应不是 JSON 对象")
            val business = QqOfficialErrorClassifier.businessError(
                response.statusCode, json, response.header("X-Tps-trace-ID"), afterTokenRefresh = refreshedOnce
            )
            if (business != null) {
                if (business.disposition == QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY && retryOnUnauthorized && !refreshedOnce) {
                    tokens.invalidate()
                    forceRefresh = true
                    refreshedOnce = true
                    continue
                }
                if (business.disposition == QqOfficialErrorDisposition.RETRY) {
                    if (attemptsUsed >= maxAttempts) {
                        warn(business.logSummary(attemptsUsed))
                        throw QqOfficialApiException(business)
                    }
                    warn(business.logSummary(attemptsUsed))
                    retryPolicy.sleepBeforeRetry(attemptsUsed, business.retryAfterMillis)
                    attemptsUsed++
                    continue
                }
                warn(business.logSummary(attemptsUsed))
                throw QqOfficialApiException(business)
            }
            return json
        }
    }

    private fun warn(message: String) = onWarning(message)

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
    suspend fun sendGroupMessage(groupOpenid: String, body: JsonObject, maxAttempts: Int = retryPolicy.maxAttempts): JsonObject? =
        request("POST", "/v2/groups/" + encodeSegment(groupOpenid) + "/messages", body, maxAttempts = maxAttempts)

    /** 发送单聊消息。 */
    suspend fun sendC2CMessage(userOpenid: String, body: JsonObject, maxAttempts: Int = retryPolicy.maxAttempts): JsonObject? =
        request("POST", "/v2/users/" + encodeSegment(userOpenid) + "/messages", body, maxAttempts = maxAttempts)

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

    suspend fun botState(groupOpenid: String): JsonObject? =
        request("GET", "/v2/groups/" + encodeSegment(groupOpenid) + "/bot_state")

    suspend fun listMembers(groupOpenid: String, cursor: String? = null, limit: Int? = null): JsonObject? =
        request("GET", withQuery("/v2/groups/" + encodeSegment(groupOpenid) + "/members", "limit" to limit, "cursor" to cursor))

    suspend fun getMember(groupOpenid: String, memberOpenid: String): JsonObject? =
        request("GET", "/v2/groups/" + encodeSegment(groupOpenid) + "/members/" + encodeSegment(memberOpenid))

    // ---- 富媒体上传（群聊） ----

    suspend fun uploadPrepare(groupOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/groups/" + encodeSegment(groupOpenid) + "/upload_prepare", body)

    suspend fun uploadPartFinish(groupOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/groups/" + encodeSegment(groupOpenid) + "/upload_part_finish", body)

    suspend fun mergeFiles(groupOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/groups/" + encodeSegment(groupOpenid) + "/files", body)

    // ---- 富媒体上传（单聊；与群聊完全隔离） ----

    suspend fun uploadPrepareC2C(userOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/users/" + encodeSegment(userOpenid) + "/upload_prepare", body)

    suspend fun uploadPartFinishC2C(userOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/users/" + encodeSegment(userOpenid) + "/upload_part_finish", body)

    suspend fun mergeFilesC2C(userOpenid: String, body: JsonObject): JsonObject? =
        request("POST", "/v2/users/" + encodeSegment(userOpenid) + "/files", body)

    // ---- Markdown 图片素材（方向 A） ----

    suspend fun mediaImagePrepare(body: JsonObject): JsonObject? =
        request("POST", "/v2/media-images/prepare", body)

    suspend fun mediaImageComplete(body: JsonObject): JsonObject? =
        request("POST", "/v2/media-images/complete", body)

    suspend fun listMediaImages(cursor: String? = null): JsonObject? =
        request("GET", withQuery("/v2/media-images", "cursor" to cursor))

    suspend fun deleteMediaImage(imageId: String) {
        request("DELETE", "/v2/media-images/" + encodeSegment(imageId) + "/delete")
    }

    // ---- 原生指令面板与单聊菜单 ----

    suspend fun listPanels(scope: String, cursor: String? = null, limit: Int? = null): JsonObject? =
        request("GET", withQuery("/v2/panels", "scope" to scope, "limit" to limit, "cursor" to cursor))

    suspend fun createPanel(body: JsonObject): JsonObject? = request("POST", "/v2/panels", body)

    suspend fun updatePanel(panelId: String, body: JsonObject): JsonObject? =
        request("PUT", "/v2/panels/" + encodeSegment(panelId), body)

    suspend fun putMenu(body: JsonObject): JsonObject? = request("PUT", "/v2/menu", body)

    /**
     * 预签名 URL 的原始 PUT：必须 https（仅回环 http 放行）、绝不带 Authorization/App 凭据、
     * Content-Type 由调用方精确指定。异常文本只含 host+path，不含完整查询串。
     */
    suspend fun putPresigned(
        url: String,
        bytes: ByteArray,
        contentType: String,
        timeoutMillis: Long = config.uploadTimeoutMs
    ): QqOfficialHttpResponse {
        validatePresignedUrl(url)
        val response = transport.execute(
            QqOfficialHttpRequest(
                method = "PUT",
                url = url,
                headers = emptyMap(),
                contentType = contentType,
                bodyBytes = bytes,
                timeoutMillis = timeoutMillis
            )
        )
        if (response.statusCode !in 200..299) {
            throw QqOfficialApiException(
                QqOfficialErrorClassifier.classify(
                    response.statusCode,
                    response.body,
                    response.header("Retry-After"),
                    response.header("X-Tps-trace-ID")
                )
            )
        }
        return response
    }

    private fun validatePresignedUrl(url: String) {
        val uri = try { URI(url) } catch (_: RuntimeException) { throw IllegalArgumentException("预签名 URL 无效") }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
        val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
        if (host.isNullOrBlank() || (scheme != "https" && !(scheme == "http" && loopback)) || uri.userInfo != null) {
            throw IllegalArgumentException("预签名 URL 必须使用 https（仅回环允许 http）")
        }
    }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun withQuery(path: String, vararg pairs: Pair<String, Any?>): String {
        val query = pairs.mapNotNull { (name, value) ->
            if (value == null) null else encodeSegment(name) + "=" + encodeSegment(value.toString())
        }.joinToString("&")
        return if (query.isEmpty()) path else path + "?" + query
    }

    private fun invalidResponse(message: String): QqOfficialApiException =
        QqOfficialApiException(
            QqOfficialApiError(
                statusCode = 200,
                code = null,
                message = message,
                disposition = QqOfficialErrorDisposition.PERMANENT
            )
        )
}
