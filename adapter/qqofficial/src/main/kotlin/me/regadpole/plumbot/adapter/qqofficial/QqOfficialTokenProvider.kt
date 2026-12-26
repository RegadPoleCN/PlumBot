// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

/**
 * QQ 开放平台 AppAccessToken 缓存。
 *
 * token 只存在于 adapter 内存中，不写配置、不写日志、不进入 common。
 * 并发首次获取/过期刷新由 Mutex 合并为一次网络请求。100001 是唯一可重试的 token 业务码。
 */
internal class QqOfficialAccessTokenProvider(
    private val appId: String,
    private val appSecret: String,
    private val transport: QqOfficialHttpTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val refreshSkewMillis: Long = 60_000L,
    /** 默认指向统一域名下的 token 端点；测试可显式传 token_url 覆盖。 */
    private val tokenUrl: String = QqOfficialConfig.PRODUCTION_API_BASE + "/app/getAppAccessToken",
    private val retryPolicy: QqOfficialRetryPolicy = QqOfficialRetryPolicy()
) {

    private data class CachedToken(val value: String, val refreshAtMillis: Long)

    private val gson = Gson()
    private val mutex = Mutex()
    private val cached = AtomicReference<CachedToken?>(null)

    suspend fun get(forceRefresh: Boolean = false): String = mutex.withLock {
        val now = clock()
        val existing = cached.get()
        if (!forceRefresh && existing != null && now < existing.refreshAtMillis) {
            return existing.value
        }
        val fresh = retryPolicy.execute { requestToken(clock()) }
        cached.set(fresh)
        fresh.value
    }

    fun invalidate() {
        cached.set(null)
    }

    private suspend fun requestToken(now: Long): CachedToken {
        val body = JsonObject().apply {
            addProperty("appId", appId)
            addProperty("clientSecret", appSecret)
        }
        val response = transport.execute(
            QqOfficialHttpRequest(
                method = "POST",
                url = tokenUrl,
                headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                body = gson.toJson(body)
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
        val json = QqOfficialJson.parseObject(response.body)
            ?: throw invalidResponse("token 响应不是 JSON 对象")
        QqOfficialErrorClassifier.businessError(response.statusCode, json, response.header("X-Tps-trace-ID"))?.let {
            throw QqOfficialApiException(it)
        }
        val token = QqOfficialJson.stringOrNull(json, "access_token")?.trim()
        if (token.isNullOrEmpty()) throw invalidResponse("token 响应缺少 access_token")
        val expiresInSeconds = QqOfficialJson.longOrNull(json, "expires_in")
            ?: throw invalidResponse("token 响应缺少 expires_in")
        if (expiresInSeconds <= 0L) throw invalidResponse("token 的 expires_in 必须为正数")
        val ttlMillis = Math.multiplyExact(expiresInSeconds, 1000L)
        val refreshAt = now + (ttlMillis - refreshSkewMillis).coerceAtLeast(0L)
        return CachedToken(token, refreshAt)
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
