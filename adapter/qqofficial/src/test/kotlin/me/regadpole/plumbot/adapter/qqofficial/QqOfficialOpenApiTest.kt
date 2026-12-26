// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialOpenApiTest {

    private fun api(
        transport: FakeQqOfficialTransport,
        config: QqOfficialConfig = apiConfig()
    ): Pair<QqOfficialOpenApi, QqOfficialAccessTokenProvider> {
        val tokens = QqOfficialAccessTokenProvider(config.appId, config.appSecret, transport, tokenUrl = config.tokenUrl)
        return QqOfficialOpenApi(config, transport, tokens) to tokens
    }

    private fun tokenThen(
        apiHandler: suspend (QqOfficialHttpRequest) -> QqOfficialHttpResponse
    ): FakeQqOfficialTransport = FakeQqOfficialTransport().apply {
        handler = { request ->
            if (request.url.endsWith("/app/getAppAccessToken")) tokenResponse("token-1")
            else apiHandler(request)
        }
    }

    @Test
    fun sendsBearerTokenAndUnionAppIdHeader() = runBlocking {
        val transport = tokenThen { request ->
            assertEquals("GET", request.method)
            assertEquals("https://api.bot.qq.com/users/@me", request.url)
            assertEquals("QQBot token-1", request.headers["Authorization"])
            response(body = """{"id":"bot-1","username":"plum"}""")
        }
        val (client, _) = api(transport)
        val self = client.getSelf()
        assertEquals("bot-1", self.get("id").asString)
        assertEquals(2, transport.requests.size)
        val tokenRequest = transport.requests.first()
        assertEquals(apiConfig().tokenUrl, tokenRequest.url)
        val tokenBody = json(tokenRequest.body.orEmpty())
        assertEquals("123456", tokenBody.get("appId").asString)
        assertEquals("secret", tokenBody.get("clientSecret").asString)
    }

    @Test
    fun refreshesTokenOnceAfter401() = runBlocking {
        var tokenCalls = 0
        var apiCalls = 0
        val transport = FakeQqOfficialTransport().apply {
            handler = { request ->
                if (request.url.endsWith("/app/getAppAccessToken")) {
                    tokenCalls++
                    tokenResponse("token-" + tokenCalls)
                } else {
                    apiCalls++
                    if (apiCalls == 1) response(401, """{"code":11244,"message":"token expired"}""")
                    else response(body = """{"id":"ok"}""")
                }
            }
        }
        val (client, _) = api(transport)
        val result = client.request("GET", "/users/@me")
        assertEquals("ok", result?.get("id")?.asString)
        assertEquals(2, tokenCalls)
        assertEquals(2, apiCalls)
        assertEquals("QQBot token-2", transport.requests.last().headers["Authorization"])
    }

    @Test
    fun doesNotRetryPostOn401WhenDisabled() = runBlocking {
        var apiCalls = 0
        val transport = tokenThen {
            apiCalls++
            response(401, """{"code":11244}""")
        }
        val (client, _) = api(transport)
        assertFailsWith<QqOfficialApiException> {
            client.request("POST", "/v2/groups/g/messages", json("""{"content":"x"}"""), retryOnUnauthorized = false)
        }
        assertEquals(1, apiCalls)
    }

    @Test
    fun classifiesPermissionError() = runBlocking {
        val transport = tokenThen { response(403, """{"code":11253,"message":"no permission","trace_id":"trace"}""") }
        val (client, _) = api(transport)
        val error = assertFailsWith<QqOfficialApiException> { client.getSelf() }
        assertEquals(QqOfficialErrorKind.PERMISSION, error.error.kind)
        assertEquals(11253, error.error.code)
        assertEquals("trace", error.error.traceId)
    }

    @Test
    fun http200BusinessErrorIsTreatedAsFailure() = runBlocking {
        val transport = tokenThen {
            response(body = """{"code":22009,"message":"too many requests"}""")
        }
        val (client, _) = api(transport)
        val error = assertFailsWith<QqOfficialApiException> { client.getSelf() }
        assertEquals(QqOfficialErrorKind.RATE_LIMITED, error.error.kind)
        assertEquals(22009, error.error.code)
        assertTrue(error.error.retryable)
    }

    @Test
    fun emptyBodyReturnsNullAndInvalidJsonFails() = runBlocking {
        var responseBody = ""
        val transport = tokenThen { response(body = responseBody) }
        val (client, _) = api(transport)
        assertNull(client.request("GET", "/users/@me"))
        responseBody = "not-json"
        val error = assertFailsWith<QqOfficialApiException> { client.request("GET", "/users/@me") }
        assertEquals(QqOfficialErrorKind.PERMANENT, error.error.kind)
    }

    @Test
    fun gatewayUrlRequiresWssOrLoopbackWs(): Unit = runBlocking {
        var url = "wss://api.sgroup.qq.com/websocket/"
        val transport = tokenThen { response(body = """{"url":""" + "\"" + url + "\"" + """}""") }
        val (client, _) = api(transport)
        assertEquals(url, client.gatewayUrl())

        url = "ws://127.0.0.1:8080/ws"
        assertEquals(url, client.gatewayUrl())

        url = "ws://evil.example.com/ws"
        assertFailsWith<QqOfficialApiException> { client.gatewayUrl() }

        url = "http://api.sgroup.qq.com/ws"
        assertFailsWith<QqOfficialApiException> { client.gatewayUrl() }
    }

    @Test
    fun missingGatewayUrlFails(): Unit = runBlocking {
        val transport = tokenThen { response(body = """{}""") }
        val (client, _) = api(transport)
        assertFailsWith<QqOfficialApiException> { client.gatewayUrl() }
    }

    @Test
    fun sandboxUsesSandboxBase() = runBlocking {
        val transport = tokenThen { request ->
            assertTrue(request.url.startsWith("https://sandbox.api.sgroup.qq.com"))
            response(body = """{"id":"sandbox-bot"}""")
        }
        val (client, _) = api(transport, apiConfig(sandbox = true))
        assertEquals("sandbox-bot", client.getSelf().get("id").asString)
    }
}
