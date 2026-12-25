// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class QqOfficialTokenProviderTest {

    @Test
    fun cachesTokenUntilRefreshSkew() = runBlocking {
        var now = 1_000L
        var requests = 0
        val transport = FakeQqOfficialTransport().apply {
            handler = {
                requests++
                tokenResponse("token-" + requests)
            }
        }
        val provider = QqOfficialAccessTokenProvider("app", "secret", transport, { now })
        assertEquals("token-1", provider.get())
        assertEquals("token-1", provider.get())
        assertEquals(1, requests)
        now = 7_152_000L // 到 refreshAt 之后
        assertEquals("token-2", provider.get())
        assertEquals(2, requests)
    }

    @Test
    fun forceRefreshAndInvalidateRequestAgain() = runBlocking {
        var requests = 0
        val transport = FakeQqOfficialTransport().apply {
            handler = { requests++; tokenResponse("t" + requests) }
        }
        val provider = QqOfficialAccessTokenProvider("app", "secret", transport)
        assertEquals("t1", provider.get())
        assertEquals("t2", provider.get(forceRefresh = true))
        provider.invalidate()
        assertEquals("t3", provider.get())
        assertEquals(3, requests)
    }

    @Test
    fun concurrentFirstCallsAreCoalesced() = runBlocking {
        var requests = 0
        val transport = FakeQqOfficialTransport().apply {
            handler = {
                requests++
                delay(20)
                tokenResponse("only")
            }
        }
        val provider = QqOfficialAccessTokenProvider("app", "secret", transport)
        val values = coroutineScope {
            (1..20).map { async { provider.get() } }.awaitAll()
        }
        assertTrue(values.all { it == "only" })
        assertEquals(1, requests)
    }

    @Test
    fun acceptsNumericStringExpiresIn() = runBlocking {
        val transport = FakeQqOfficialTransport().apply { handler = { tokenResponse("t", "7200") } }
        val provider = QqOfficialAccessTokenProvider("app", "secret", transport)
        assertEquals("t", provider.get())
    }

    @Test
    fun tokenEndpointErrorsAreClassified() = runBlocking {
        val transport = FakeQqOfficialTransport().apply {
            handler = { response(401, """{"code":100016,"message":"invalid appid"}""") }
        }
        val provider = QqOfficialAccessTokenProvider("app", "secret", transport)
        val error = assertFailsWith<QqOfficialApiException> { provider.get() }
        assertEquals(QqOfficialErrorKind.AUTHENTICATION, error.error.kind)
    }

    @Test
    fun http200BusinessErrorInTokenResponseFails() = runBlocking {
        val transport = FakeQqOfficialTransport().apply {
            handler = { response(body = """{"code":11253,"message":"no permission"}""") }
        }
        val provider = QqOfficialAccessTokenProvider("app", "secret", transport)
        val error = assertFailsWith<QqOfficialApiException> { provider.get() }
        assertEquals(QqOfficialErrorKind.PERMISSION, error.error.kind)
        assertEquals(11253, error.error.code)
    }

    @Test
    fun invalidTokenResponsesFailWithoutLeakingSecret() = runBlocking {
        for (body in listOf("""{}""", """{"access_token":"t"}""", """{"access_token":"t","expires_in":0}""")) {
            val transport = FakeQqOfficialTransport().apply { handler = { response(body = body) } }
            val provider = QqOfficialAccessTokenProvider("my-secret-app", "super-secret", transport)
            val error = assertFailsWith<QqOfficialApiException> { provider.get() }
            assertTrue(!error.message.orEmpty().contains("super-secret"))
            assertTrue(!error.message.orEmpty().contains("my-secret-app"))
        }
    }
}
