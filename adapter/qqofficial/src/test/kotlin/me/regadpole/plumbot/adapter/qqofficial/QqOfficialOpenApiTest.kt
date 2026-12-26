// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class QqOfficialOpenApiTest {

    private fun api(
        transport: FakeQqOfficialTransport,
        config: QqOfficialConfig = apiConfig(),
        retryPolicy: QqOfficialRetryPolicy = QqOfficialRetryPolicy(config, { }, { 0.5 })
    ): Pair<QqOfficialOpenApi, QqOfficialAccessTokenProvider> {
        val tokens = QqOfficialAccessTokenProvider(config.appId, config.appSecret, transport, tokenUrl = config.tokenUrl, retryPolicy = retryPolicy)
        return QqOfficialOpenApi(config, transport, tokens, retryPolicy = retryPolicy) to tokens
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
    fun authFailureAfterRefreshThrowsAuthFailedAndStops() = runBlocking {
        var tokenCalls = 0
        var apiCalls = 0
        val transport = FakeQqOfficialTransport().apply {
            handler = { request ->
                if (request.url.endsWith("/app/getAppAccessToken")) { tokenCalls++; tokenResponse("t" + tokenCalls) }
                else { apiCalls++; response(401, """{"code":11244,"message":"still unauthorized"}""") }
            }
        }
        val (client, _) = api(transport)
        val error = assertFailsWith<QqOfficialApiException> { client.getSelf() }
        assertEquals(QqOfficialErrorDisposition.AUTH_FAILED, error.error.disposition)
        assertEquals(2, apiCalls)
        assertEquals(2, tokenCalls)
    }

    @Test
    fun code40011027RefreshesOnlyOnceAndDoesNotLoop() = runBlocking {
        var tokenCalls = 0
        var apiCalls = 0
        val transport = FakeQqOfficialTransport().apply {
            handler = { request ->
                if (request.url.endsWith("/app/getAppAccessToken")) { tokenCalls++; tokenResponse("t" + tokenCalls) }
                else { apiCalls++; response(body = """{"err_code":40011027,"message":"token invalid"}""") }
            }
        }
        val (client, _) = api(transport)
        val error = assertFailsWith<QqOfficialApiException> { client.getSelf() }
        assertEquals(QqOfficialErrorDisposition.AUTH_FAILED, error.error.disposition)
        assertEquals(2, apiCalls)
        assertEquals(2, tokenCalls)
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
    fun classifiesPermissionErrorAsPermanent() = runBlocking {
        val transport = tokenThen { response(403, """{"code":11253,"message":"no permission","trace_id":"trace"}""") }
        val (client, _) = api(transport)
        val error = assertFailsWith<QqOfficialApiException> { client.getSelf() }
        assertEquals(QqOfficialErrorDisposition.PERMANENT, error.error.disposition)
        assertEquals(11253, error.error.code)
        assertEquals("trace", error.error.traceId)
    }

    @Test
    fun http200BusinessErrorIsTreatedAsFailureAndUnknownCodeIsPermanent() = runBlocking {
        val transport = tokenThen {
            response(body = """{"code":22009,"message":"too many requests"}""")
        }
        val (client, _) = api(transport)
        val error = assertFailsWith<QqOfficialApiException> { client.getSelf() }
        assertEquals(QqOfficialErrorDisposition.PERMANENT, error.error.disposition)
        assertEquals(22009, error.error.code)
        assertTrue(!error.error.retryable)
    }

    @Test
    fun retryableBusinessCodeUsesBackoffAndReusesSameSerializedBody() = runBlocking {
        var apiCalls = 0
        val sleeps = mutableListOf<Long>()
        val transport = tokenThen {
            apiCalls++
            if (apiCalls == 1) response(202, """{"err_code":50000001,"message":"busy"}""")
            else response(body = """{"id":"ok"}""")
        }
        val policy = QqOfficialRetryPolicy(3, 100, 1000, 0.0, { sleeps += it }, { 0.5 })
        val (client, _) = api(transport, retryPolicy = policy)
        val body = json("""{"msg_type":0,"content":"hi","msg_seq":1}""")
        assertEquals("ok", client.sendGroupMessage("g1", body)?.get("id")?.asString)
        assertEquals(2, apiCalls)
        assertEquals(listOf(100L), sleeps)
        val apiRequests = transport.requests.filter { !it.url.endsWith("/app/getAppAccessToken") }
        assertEquals(2, apiRequests.size)
        assertSame(apiRequests[0].body, apiRequests[1].body)
        assertTrue(apiRequests[0].body!!.contains("\"msg_seq\":1"))
    }

    @Test
    fun retryExhaustionThrowsAfterConfiguredAttempts() = runBlocking {
        var apiCalls = 0
        val sleeps = mutableListOf<Long>()
        val transport = tokenThen { apiCalls++; response(50000000, """{"err_code":50000001}""") }
        val policy = QqOfficialRetryPolicy(3, 10, 100, 0.0, { sleeps += it }, { 0.5 })
        val (client, _) = api(transport, retryPolicy = policy)
        val error = assertFailsWith<QqOfficialApiException> { client.getSelf() }
        assertEquals(QqOfficialErrorDisposition.RETRY, error.error.disposition)
        assertEquals(3, apiCalls)
        assertEquals(listOf(10L, 20L), sleeps)
    }

    @Test
    fun emptyBodyReturnsNullAndInvalidJsonFails() = runBlocking {
        var responseBody = ""
        val transport = tokenThen { response(body = responseBody) }
        val (client, _) = api(transport)
        assertNull(client.request("GET", "/users/@me"))
        responseBody = "not-json"
        val error = assertFailsWith<QqOfficialApiException> { client.request("GET", "/users/@me") }
        assertEquals(QqOfficialErrorDisposition.PERMANENT, error.error.disposition)
    }

    @Test
    fun gatewayUrlRequiresWssOrLoopbackWs(): Unit = runBlocking {
        var url = "wss://api.sgroup.qq.com/websocket/"
        val transport = tokenThen { response(body = """{"url":"$url"}""") }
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

    @Test
    fun newMethodsUseExactMethodPathAndBody() = runBlocking {
        val transport = tokenThen { request ->
            response(body = if (request.method == "GET") """{"items":[]}""" else """{"id":"p1"}""")
        }
        val (client, _) = api(transport)
        val expected = mutableListOf<Triple<String, String, String?>>()

        client.botState("g1"); expected += Triple("GET", "/v2/groups/g1/bot_state", null)
        client.listMembers("g1", cursor = "cur", limit = 25); expected += Triple("GET", "/v2/groups/g1/members?limit=25&cursor=cur", null)
        client.getMember("g1", "m1"); expected += Triple("GET", "/v2/groups/g1/members/m1", null)
        val uploadBody = json("""{"file_type":1}""")
        client.uploadPrepare("g1", uploadBody); expected += Triple("POST", "/v2/groups/g1/upload_prepare", uploadBody.toString())
        val partBody = json("""{"upload_id":"u","part_index":0}""")
        client.uploadPartFinish("g1", partBody); expected += Triple("POST", "/v2/groups/g1/upload_part_finish", partBody.toString())
        val mergeBody = json("""{"file_type":1,"upload_id":"u"}""")
        client.mergeFiles("g1", mergeBody); expected += Triple("POST", "/v2/groups/g1/files", mergeBody.toString())
        val mp = json("""{"file_name":"a.png"}""")
        client.mediaImagePrepare(mp); expected += Triple("POST", "/v2/media-images/prepare", mp.toString())
        val mc = json("""{"upload_id":"u","md5":"x"}""")
        client.mediaImageComplete(mc); expected += Triple("POST", "/v2/media-images/complete", mc.toString())
        client.listMediaImages("c1"); expected += Triple("GET", "/v2/media-images?cursor=c1", null)
        client.deleteMediaImage("img1"); expected += Triple("DELETE", "/v2/media-images/img1/delete", null)
        client.listPanels("group", cursor = "c", limit = 20); expected += Triple("GET", "/v2/panels?scope=group&limit=20&cursor=c", null)
        val cp = json("""{"scope":"group"}""")
        client.createPanel(cp); expected += Triple("POST", "/v2/panels", cp.toString())
        client.updatePanel("p1", cp); expected += Triple("PUT", "/v2/panels/p1", cp.toString())
        val menu = json("""{"items":[]}""")
        client.putMenu(menu); expected += Triple("PUT", "/v2/menu", menu.toString())

        val actualRequests = transport.requests.filter { !it.url.endsWith("/app/getAppAccessToken") }
        assertEquals(expected.size, actualRequests.size)
        for (i in expected.indices) {
            val (method, path, body) = expected[i]
            assertEquals(method, actualRequests[i].method, "method #$i")
            assertEquals("https://api.bot.qq.com" + path, actualRequests[i].url, "path #$i")
            if (body == null) assertNull(actualRequests[i].body) else assertEquals(body, actualRequests[i].body)
        }
    }

    @Test
    fun c2cUploadMethodsUseUserPaths() = runBlocking {
        val transport = tokenThen { response(body = "{}") }
        val (client, _) = api(transport)
        client.uploadPrepareC2C("u1", json("""{"file_type":1}"""))
        client.uploadPartFinishC2C("u1", json("""{"upload_id":"x"}"""))
        client.mergeFilesC2C("u1", json("""{"upload_id":"x"}"""))
        val paths = transport.requests.filter { !it.url.endsWith("/app/getAppAccessToken") }.map { it.url }
        assertEquals(listOf("/v2/users/u1/upload_prepare", "/v2/users/u1/upload_part_finish", "/v2/users/u1/files"), paths.map { it.removePrefix("https://api.bot.qq.com") })
    }

    @Test
    fun putPresignedUsesByteBodyWithoutAuthorizationAndPreservesQueryOnlyInRequest() = runBlocking {
        var captured: QqOfficialHttpRequest? = null
        val transport = FakeQqOfficialTransport().apply {
            handler = { request -> captured = request; response(200, "", mapOf("ETag" to listOf("\"abc\""))) }
        }
        val (client, _) = api(transport)
        val bytes = byteArrayOf(1, 2, 3, 4)
        val result = client.putPresigned("https://cos.example.com/object?sign=secret&expires=1", bytes, "image/png")
        assertEquals("\"abc\"", result.header("ETag"))
        val request = assertNotNull(captured)
        assertEquals("PUT", request.method)
        assertEquals("https://cos.example.com/object?sign=secret&expires=1", request.url)
        assertNull(request.headers["Authorization"])
        assertEquals("image/png", request.contentType)
        assertContentEquals(bytes, request.bodyBytes)
        assertNull(request.body)
        assertEquals(apiConfig().uploadTimeoutMs, request.timeoutMillis)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun putPresignedRejectsNonLoopbackHttp() = runBlocking {
        val transport = FakeQqOfficialTransport()
        val (client, _) = api(transport)
        assertFailsWith<IllegalArgumentException> {
            client.putPresigned("http://evil.example.com/a?sign=secret", byteArrayOf(1), "image/png")
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun apiLimitsConstantsMatchDocumentedSnapshot() {
        assertEquals(30, QqOfficialApiLimits.GROUP_BOT_STATE_QPS)
        assertEquals(30, QqOfficialApiLimits.GROUP_INFO_QPS)
        assertEquals(30, QqOfficialApiLimits.GROUP_MEMBER_DETAIL_QPM)
        assertEquals(60, QqOfficialApiLimits.GROUP_MEMBER_LIST_QPM)
        assertEquals(10, QqOfficialApiLimits.UPLOAD_PREPARE_QPS)
        assertEquals(10, QqOfficialApiLimits.UPLOAD_PART_FINISH_QPS)
        assertEquals(50, QqOfficialApiLimits.GROUP_FILES_MERGE_QPS)
        assertEquals(30, QqOfficialApiLimits.PANEL_LIST_QPM)
        assertEquals(10, QqOfficialApiLimits.PANEL_CREATE_QPM)
        assertEquals(10, QqOfficialApiLimits.PANEL_UPDATE_QPM)
        assertEquals(30, QqOfficialApiLimits.MENU_GET_QPM)
        assertEquals(5, QqOfficialApiLimits.MENU_PUT_QPM)
    }
}
