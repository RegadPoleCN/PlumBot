// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal data class QqOfficialHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    /** 用于分片 PUT / media-images PUT 的原始字节体；与 [body] 互斥。 */
    val bodyBytes: ByteArray? = null,
    /** 单次请求的 Content-Type；调用方也可直接在 headers 里给出。 */
    val contentType: String? = null,
    /** 覆盖本次请求的超时（上传用 upload_timeout_ms）；null 使用 request_timeout_ms。 */
    val timeoutMillis: Long? = null
)

internal data class QqOfficialHttpResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>>,
    val body: String
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/** 可替换的 HTTP 传输层；生产实现是 JDK HttpClient，测试使用内存 fake。 */
internal interface QqOfficialHttpTransport {
    suspend fun execute(request: QqOfficialHttpRequest): QqOfficialHttpResponse
}

/**
 * JDK HttpClient 实现。禁止自动跳转，避免把 Authorization 带去第三方地址；
 * 连接/请求超时由 qqofficial.request_timeout_ms 控制，单次可覆盖。
 * 字面量请求体与字节体二选一；日志和异常文本绝不包含完整 URL 查询串。
 */
internal class JdkQqOfficialHttpTransport(
    private val config: QqOfficialConfig,
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(config.requestTimeoutMs))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
) : QqOfficialHttpTransport {

    override suspend fun execute(request: QqOfficialHttpRequest): QqOfficialHttpResponse =
        withContext(Dispatchers.IO) {
            require(request.body == null || request.bodyBytes == null) { "body 与 bodyBytes 不能同时提供" }
            try {
                val builder = HttpRequest.newBuilder(URI(request.url))
                    .timeout(Duration.ofMillis(request.timeoutMillis ?: config.requestTimeoutMs))
                val headers = LinkedHashMap(request.headers)
                if (request.contentType != null && headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                    headers["Content-Type"] = request.contentType
                }
                headers.forEach { (name, value) -> builder.header(name, value) }
                val publisher: HttpRequest.BodyPublisher = when {
                    request.bodyBytes != null -> HttpRequest.BodyPublishers.ofByteArray(request.bodyBytes)
                    request.body != null -> HttpRequest.BodyPublishers.ofString(request.body)
                    else -> HttpRequest.BodyPublishers.noBody()
                }
                when (request.method.uppercase()) {
                    "GET" -> builder.GET()
                    "POST" -> builder.POST(publisher)
                    "PUT" -> builder.PUT(publisher)
                    "PATCH" -> builder.method("PATCH", publisher)
                    "DELETE" -> builder.DELETE()
                    else -> builder.method(request.method.uppercase(), publisher)
                }
                val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
                QqOfficialHttpResponse(response.statusCode(), response.headers().map(), response.body() ?: "")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("QQ 官方 HTTP 请求被中断")
            } catch (e: IOException) {
                throw QqOfficialTransportException("QQ 官方 HTTP 请求失败：" + e.javaClass.simpleName, e)
            } catch (e: IllegalArgumentException) {
                throw QqOfficialTransportException("QQ 官方 HTTP 请求地址无效", e)
            }
        }
}
