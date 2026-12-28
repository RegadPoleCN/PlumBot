// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class RedactionMapConfig(private val values: Map<String, Any>) : PlatformConfig {
    private fun key(path: Array<out String?>): String = path.joinToString(".") { it ?: "" }
    override fun getString(vararg path: String?): String? = values[key(path)] as? String
    override fun getLong(vararg path: String?): Long = (values[key(path)] as? Number)?.toLong() ?: 0L
    override fun getInteger(vararg path: String?): Int = (values[key(path)] as? Number)?.toInt() ?: 0
    override fun getBoolean(vararg path: String?): Boolean = values[key(path)] as? Boolean ?: false
    override fun getStringList(vararg path: String?): List<String?> =
        (values[key(path)] as? List<*>)?.map { it as? String } ?: emptyList()
    override fun getDoubleOrNull(vararg path: String?): Double? = (values[key(path)] as? Number)?.toDouble()
    override fun contains(vararg path: String?): Boolean = values.containsKey(key(path))
    override fun getSubConfig(vararg path: String?): PlatformConfig = this
}

class QqOfficialRedactionTest {
    private val noon = ZonedDateTime.of(2026, 1, 2, 12, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()

    @Test
    fun startupSummaryMasksAppIdAndNeverIncludesSecret() {
        val secret = "startup-secret-value-xyz"
        val values = mapOf(
            "bot.qqofficial.app_id" to "1234567890",
            "bot.qqofficial.app_secret" to secret
        )
        val logs = mutableListOf<String>()
        val context = fakePlatformContext(logs = logs, config = RedactionMapConfig(values))
        QqOfficialFactory.create(context)
        val startup = logs.joinToString("\n")
        assertTrue(startup.contains("启动 QQ 官方机器人"))
        assertTrue(startup.contains("app_id=12***90"))
        assertTrue(startup.contains("intents=" + QqOfficialConfig.DEFAULT_GATEWAY_INTENTS))
        assertFalse(startup.contains("1234567890"))
        assertFalse(startup.contains(secret))
        assertFalse(startup.contains("app_secret"))
    }

    @Test
    fun apiErrorWarningAndExceptionMessageAreRedacted() = runBlocking {
        val token = "TOKEN-ACCESS-SECRET"
        val payload = "app-secret SECRET-APP; token " + token + "; button_data BUTTON-DATA; content PRIVATE-BODY; https://upload.example/put?sig QUERY-SECRET"
        val body = JsonObject().apply {
            addProperty("code", 11253)
            addProperty("message", payload)
            addProperty("trace_id", "trace-1")
        }.toString()
        val transport = FakeQqOfficialTransport().also {
            it.handler = { request ->
                if (request.url.endsWith("/app/getAppAccessToken")) tokenResponse(token)
                else response(400, body)
            }
        }
        val config = apiConfig().copy(appSecret = "SECRET-APP")
        val tokens = QqOfficialAccessTokenProvider(config.appId, config.appSecret, transport, tokenUrl = config.tokenUrl)
        val warnings = mutableListOf<String>()
        val api = QqOfficialOpenApi(config, transport, tokens, onWarning = { warnings += it })
        val failure = assertFailsWith<QqOfficialApiException> { api.getSelf() }
        assertEquals(QqOfficialErrorDisposition.PERMANENT, failure.error.disposition)
        val warningText = warnings.joinToString("\n")
        assertTrue(warningText.contains("httpStatus=400"))
        assertTrue(warningText.contains("errCode=11253"))
        assertTrue(warningText.contains("traceId=trace-1"))
        for (forbidden in listOf("SECRET-APP", token, "BUTTON-DATA", "PRIVATE-BODY", "QUERY-SECRET")) {
            assertFalse(warningText.contains(forbidden), "warning leaked " + forbidden)
            assertFalse(failure.message.orEmpty().contains(forbidden), "message leaked " + forbidden)
        }
        assertTrue(failure.message.orEmpty().contains("disposition=PERMANENT"))
        assertTrue(failure.message.orEmpty().contains("traceId=trace-1"))
    }

    @Test
    fun tokenFailureExceptionMessageIsRedacted() = runBlocking {
        val secret = "TOKEN-FAILURE-SECRET"
        val body = JsonObject().apply {
            addProperty("code", 11253)
            addProperty("message", "server echo appSecret=" + secret + " token=TOKEN-ACCESS-SECRET")
        }.toString()
        val transport = FakeQqOfficialTransport().also { it.handler = { response(400, body) } }
        val config = apiConfig().copy(appSecret = secret)
        val provider = QqOfficialAccessTokenProvider(config.appId, config.appSecret, transport, tokenUrl = config.tokenUrl)
        val failure = assertFailsWith<QqOfficialApiException> { provider.get() }
        assertFalse(failure.message.orEmpty().contains(secret))
        assertFalse(failure.message.orEmpty().contains("TOKEN-ACCESS-SECRET"))
        assertTrue(failure.message.orEmpty().contains("disposition=PERMANENT"))
    }

    @Test
    fun sendFailureAndUncertainWarningNeverIncludeServerMessageOrBody() = runBlocking {
        val leak = "app-secret SECRET-APP; token TOKEN-ACCESS; button_data BUTTON-DATA; content PRIVATE-BODY; presign QUERY-SECRET"
        val config = apiConfig().copy(retryMaxAttempts = 1)
        val guard = QqOfficialProactiveGuard(config, nowMillis = { noon })
        val messages = FakeQqOfficialMessages()
        messages.groupSendFailures += QqOfficialApiException(
            QqOfficialApiError(400, 11253, leak, QqOfficialErrorDisposition.PERMANENT, "trace-send")
        )
        val warnings = mutableListOf<String>()
        val sender = QqOfficialSender(
            config = config,
            messages = messages,
            passiveWindow = QqOfficialPassiveWindow(),
            proactiveGuard = guard,
            keyboardEnabled = false,
            retryPolicy = QqOfficialRetryPolicy(config, { }, { 0.5 }),
            onWarning = { warnings += it }
        )
        val failure = assertFailsWith<BotMessageSendException> {
            sender.sendText(ConversationKind.GROUP, "group-1", "PRIVATE-MESSAGE-BODY")
        }
        val text = failure.message.orEmpty()
        assertTrue(text.contains("disposition=PERMANENT"))
        assertTrue(text.contains("errCode=11253"))
        for (forbidden in listOf("SECRET-APP", "TOKEN-ACCESS", "BUTTON-DATA", "PRIVATE-BODY", "QUERY-SECRET", "PRIVATE-MESSAGE-BODY")) {
            assertFalse(text.contains(forbidden), "exception leaked " + forbidden)
            assertFalse(warnings.joinToString("\n").contains(forbidden), "warning leaked " + forbidden)
        }
    }

    @Test
    fun uncertainSendWarningIsRedacted() = runBlocking {
        val leak = "server echo SECRET-APP TOKEN-ACCESS BUTTON-DATA PRIVATE-BODY QUERY-SECRET"
        val config = apiConfig().copy(retryMaxAttempts = 1)
        val messages = FakeQqOfficialMessages()
        messages.groupSendFailures += QqOfficialApiException(
            QqOfficialApiError(500, 50000001, leak, QqOfficialErrorDisposition.RETRY, "trace-uncertain")
        )
        val warnings = mutableListOf<String>()
        val sender = QqOfficialSender(
            config = config,
            messages = messages,
            passiveWindow = QqOfficialPassiveWindow(),
            proactiveGuard = QqOfficialProactiveGuard(config, nowMillis = { noon }),
            keyboardEnabled = false,
            retryPolicy = QqOfficialRetryPolicy(config, { }, { 0.5 }),
            onWarning = { warnings += it }
        )
        val result = sender.sendText(ConversationKind.GROUP, "group-1", "PRIVATE-MESSAGE-BODY")
        assertTrue(result.accepted)
        val text = warnings.joinToString("\n")
        assertTrue(text.contains("消息发送结果不确定"))
        for (forbidden in listOf("SECRET-APP", "TOKEN-ACCESS", "BUTTON-DATA", "PRIVATE-BODY", "QUERY-SECRET", "PRIVATE-MESSAGE-BODY")) {
            assertFalse(text.contains(forbidden), "warning leaked " + forbidden)
        }
    }

    @Test
    fun gatewayApiFailureReasonIsRedacted() = runBlocking {
        val leak = "gateway-secret-SECRET-APP-TOKEN-ACCESS"
        val states = CopyOnWriteArrayList<QqOfficialGatewayState>()
        val gateway = QqOfficialGateway(
            session = QqOfficialGatewaySession(1L shl 25),
            socketFactory = QqOfficialSocketFactory { _, _ -> error("must not connect") },
            gatewayUrlProvider = {
                throw QqOfficialApiException(QqOfficialApiError(400, 11253, leak, QqOfficialErrorDisposition.PERMANENT, "trace-gw"))
            },
            tokenProvider = { "token" },
            onEvent = {},
            onState = { states += it },
            delayMillis = {}
        )
        val job = gateway.start(this)
        withTimeout(5_000L) { while (states.none { it is QqOfficialGatewayState.FAILED }) delay(5L) }
        val failed = states.first { it is QqOfficialGatewayState.FAILED } as QqOfficialGatewayState.FAILED
        assertTrue(failed.reason.contains("errCode=11253"))
        assertTrue(failed.reason.contains("traceId=trace-gw"))
        assertFalse(failed.reason.contains(leak))
        job.join()
    }
}
