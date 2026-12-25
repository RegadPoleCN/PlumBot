// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject

internal class FakeQqOfficialTransport : QqOfficialHttpTransport {
    val requests = mutableListOf<QqOfficialHttpRequest>()
    var handler: suspend (QqOfficialHttpRequest) -> QqOfficialHttpResponse = { request ->
        error("未配置 fake HTTP 响应：" + request.method + " " + request.url)
    }

    override suspend fun execute(request: QqOfficialHttpRequest): QqOfficialHttpResponse {
        requests += request
        return handler(request)
    }
}

internal fun response(
    status: Int = 200,
    body: String = "{}",
    headers: Map<String, List<String>> = emptyMap()
): QqOfficialHttpResponse = QqOfficialHttpResponse(status, headers, body)

internal fun tokenResponse(token: String, expiresIn: Any = 7200): QqOfficialHttpResponse {
    val json = JsonObject().apply {
        addProperty("access_token", token)
        if (expiresIn is Number) addProperty("expires_in", expiresIn) else addProperty("expires_in", expiresIn.toString())
    }
    return response(body = json.toString())
}

internal fun apiConfig(sandbox: Boolean = false): QqOfficialConfig =
    QqOfficialConfig(appId = "123456", appSecret = "secret", sandbox = sandbox, requestTimeoutMs = 5_000L)

internal fun json(text: String): JsonObject =
    QqOfficialJson.parseObject(text) ?: error("测试 JSON 无效：" + text)
