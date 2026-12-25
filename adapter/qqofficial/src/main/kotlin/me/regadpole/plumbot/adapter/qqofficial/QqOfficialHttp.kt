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
    val body: String? = null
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
 * 连接/请求超时由 qqofficial.request_timeout_ms 控制。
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
            try {
                val builder = HttpRequest.newBuilder(URI(request.url))
                    .timeout(Duration.ofMillis(config.requestTimeoutMs))
                request.headers.forEach { (name, value) -> builder.header(name, value) }
                when (request.method.uppercase()) {
                    "GET" -> builder.GET()
                    "POST" -> builder.POST(
                        request.body?.let { HttpRequest.BodyPublishers.ofString(it) }
                            ?: HttpRequest.BodyPublishers.noBody()
                    )
                    "PUT" -> builder.PUT(
                        request.body?.let { HttpRequest.BodyPublishers.ofString(it) }
                            ?: HttpRequest.BodyPublishers.noBody()
                    )
                    "PATCH" -> builder.method(
                        "PATCH",
                        request.body?.let { HttpRequest.BodyPublishers.ofString(it) }
                            ?: HttpRequest.BodyPublishers.noBody()
                    )
                    "DELETE" -> builder.DELETE()
                    else -> builder.method(
                        request.method.uppercase(),
                        request.body?.let { HttpRequest.BodyPublishers.ofString(it) }
                            ?: HttpRequest.BodyPublishers.noBody()
                    )
                }
                val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
                QqOfficialHttpResponse(response.statusCode(), response.headers().map(), response.body() ?: "")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("QQ 官方 HTTP 请求被中断")
            } catch (e: IOException) {
                throw QqOfficialTransportException("QQ 官方 HTTP 请求失败：" + (e.message ?: e.javaClass.simpleName), e)
            } catch (e: IllegalArgumentException) {
                throw QqOfficialTransportException("QQ 官方 HTTP 请求地址无效", e)
            }
        }
}
