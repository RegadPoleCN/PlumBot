// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.regadpole.plumbot.internal.HealthCounters
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class QqOfficialGatewayTest {

    @Test
    fun connectsIdentifiesAndResumesAfterServerReconnect() = runBlocking {
        val factory = FakeSocketFactory()
        val states = CopyOnWriteArrayList<QqOfficialGatewayState>()
        val events = CopyOnWriteArrayList<QqOfficialGatewayEvent>()
        val delays = CopyOnWriteArrayList<Long>()
        val reconnectsBefore = HealthCounters.get(HealthCounters.Key.BOT_RECONNECTS)
        val gateway = QqOfficialGateway(
            session = QqOfficialGatewaySession(1L shl 25),
            socketFactory = factory,
            gatewayUrlProvider = { "wss://gateway.example/websocket" },
            tokenProvider = { "token-1" },
            onEvent = { events += it },
            onState = { states += it },
            backoff = QqOfficialReconnectBackoff(baseMillis = 10L, maxMillis = 10L, jitterRatio = 0.0, random = { 0.5 }),
            delayMillis = { delays += it }
        )
        val job = gateway.start(this)
        waitUntil("first socket") { factory.sockets.size == 1 }
        val first = factory.sockets[0]
        first.emit(hello())
        waitUntil("identify frame") { first.frames().any { it.op() == 2 } }
        first.emit(dispatch("READY", 1, """{"session_id":"sess-1"}"""))
        waitUntil("online state") { states.contains(QqOfficialGatewayState.ONLINE) }
        assertTrue(events.any { it.type == "READY" })

        first.emit("""{"op":7}""")
        waitUntil("second socket") { factory.sockets.size == 2 }
        val second = factory.sockets[1]
        second.emit(hello())
        waitUntil("resume frame") { second.frames().any { it.op() == 6 } }
        val resume = second.frames().first { it.op() == 6 }.getAsJsonObject("d")
        assertEquals("sess-1", resume.get("session_id").asString)
        assertEquals(1L, resume.get("seq").asLong)
        assertTrue(states.any { it is QqOfficialGatewayState.RETRYING })
        assertTrue(delays.isNotEmpty())
        assertTrue(HealthCounters.get(HealthCounters.Key.BOT_RECONNECTS) > reconnectsBefore)
        second.emit(dispatch("RESUMED", 2, "{}"))
        waitUntil("online after resumed") { states.count { it == QqOfficialGatewayState.ONLINE } >= 2 }
        assertTrue(events.none { it.type == "RESUMED" })

        gateway.stop()
        waitUntil("stopped state") { states.lastOrNull() == QqOfficialGatewayState.STOPPED }
        job.join()
    }

    @Test
    fun fatalCloseStopsWithFailed() = runBlocking {
        val factory = FakeSocketFactory()
        val states = CopyOnWriteArrayList<QqOfficialGatewayState>()
        val tokenRequests = CopyOnWriteArrayList<Boolean>()
        val gateway = QqOfficialGateway(
            session = QqOfficialGatewaySession(1L shl 25),
            socketFactory = factory,
            gatewayUrlProvider = { "wss://gateway.example/websocket" },
            tokenProvider = { force -> tokenRequests += force; "token" },
            onEvent = {},
            onState = { states += it },
            delayMillis = {}
        )
        val job = gateway.start(this)
        waitUntil("socket") { factory.sockets.size == 1 }
        factory.sockets[0].emitClosed(4914, "invalid session")
        waitUntil("failed state") { states.any { it is QqOfficialGatewayState.FAILED } }
        val failed = states.first { it is QqOfficialGatewayState.FAILED } as QqOfficialGatewayState.FAILED
        assertTrue(failed.reason.contains("4914"))
        job.join()
        assertEquals(QqOfficialGatewayState.STOPPED, states.last())
        assertEquals(listOf(false), tokenRequests)
    }

    @Test
    fun authenticationCloseRefreshesTokenOnce() = runBlocking {
        val factory = FakeSocketFactory()
        val tokenRequests = CopyOnWriteArrayList<Boolean>()
        val gateway = QqOfficialGateway(
            session = QqOfficialGatewaySession(1L shl 25),
            socketFactory = factory,
            gatewayUrlProvider = { "wss://gateway.example/websocket" },
            tokenProvider = { force ->
                tokenRequests += force
                if (tokenRequests.size == 1) "token-1" else "token-2"
            },
            onEvent = {},
            onState = {},
            delayMillis = {}
        )
        val job = gateway.start(this)
        waitUntil("first socket") { factory.sockets.size == 1 }
        val first = factory.sockets[0]
        first.emit(hello())
        waitUntil("first identify") { first.frames().any { it.op() == 2 } }
        first.emitClosed(4004, "authentication failed")
        waitUntil("second socket") { factory.sockets.size == 2 }
        val second = factory.sockets[1]
        second.emit(hello())
        waitUntil("second identify") { second.frames().any { it.op() == 2 } }
        val identify = second.frames().first { it.op() == 2 }.getAsJsonObject("d")
        assertEquals("QQBot token-2", identify.get("token").asString)
        assertEquals(listOf(false, true), tokenRequests)
        gateway.stop()
        job.join()
    }

    @Test
    fun stopClosesSocketAndReportsStopped() = runBlocking {
        val factory = FakeSocketFactory()
        val states = CopyOnWriteArrayList<QqOfficialGatewayState>()
        val gateway = QqOfficialGateway(
            session = QqOfficialGatewaySession(1L shl 25),
            socketFactory = factory,
            gatewayUrlProvider = { "wss://gateway.example/websocket" },
            tokenProvider = { "token" },
            onEvent = {},
            onState = { states += it },
            delayMillis = {}
        )
        val job = gateway.start(this)
        waitUntil("socket") { factory.sockets.size == 1 }
        gateway.stop()
        waitUntil("stopped") { states.lastOrNull() == QqOfficialGatewayState.STOPPED }
        job.join()
        assertEquals(1000, factory.sockets[0].closedCode)
        assertEquals(1, factory.closeCount)
    }

    @Test
    fun close4009ResumesWhile4900Resets() = runBlocking {
        for ((code, expectedOp) in listOf(4009 to 6, 4900 to 2)) {
            val factory = FakeSocketFactory()
            val states = CopyOnWriteArrayList<QqOfficialGatewayState>()
            val gateway = QqOfficialGateway(
                session = QqOfficialGatewaySession(1L shl 25),
                socketFactory = factory,
                gatewayUrlProvider = { "wss://gateway.example/websocket" },
                tokenProvider = { "token" },
                onEvent = {},
                onState = { states += it },
                delayMillis = {}
            )
            val job = gateway.start(this)
            waitUntil("socket $code") { factory.sockets.size == 1 }
            val first = factory.sockets[0]
            first.emit(hello())
            waitUntil("identify $code") { first.frames().any { it.op() == 2 } }
            first.emit(dispatch("READY", 1, """{"session_id":"sess-$code"}"""))
            waitUntil("online $code") { states.contains(QqOfficialGatewayState.ONLINE) }
            first.emitClosed(code, "close")
            waitUntil("second socket $code") { factory.sockets.size == 2 }
            val second = factory.sockets[1]
            second.emit(hello())
            waitUntil("reconnect frame $code") { second.frames().any { it.op() == expectedOp } }
            assertEquals(expectedOp, second.frames().first { it.op() == 2 || it.op() == 6 }.op())
            gateway.stop()
            waitUntil("stopped $code") { states.lastOrNull() == QqOfficialGatewayState.STOPPED }
            job.join()
        }
    }

    @Test
    fun jdkSocketFactoryReusesOneHttpClientAndRefusesAfterClose() = runBlocking {
        val factory = JdkQqOfficialSocketFactory(1_000L)
        assertSame(factory.httpClient, factory.httpClient)
        factory.close()
        factory.close()
        val error = assertFailsWith<QqOfficialTransportException> {
            factory.connect("wss://gateway.invalid/websocket") { }
        }
        assertTrue(error.message.orEmpty().contains("已关闭"))
    }

    private suspend fun waitUntil(what: String, condition: () -> Boolean) {
        withTimeout(5_000L) {
            while (!condition()) delay(5L)
        }
    }

    private fun hello(): String = """{"op":10,"d":{"heartbeat_interval":30000}}"""

    private fun dispatch(type: String, seq: Long, data: String): String =
        """{"op":0,"s":$seq,"t":"$type","d":$data}"""

    private class FakeSocketFactory : QqOfficialSocketFactory {
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        var closeCount = 0
        override suspend fun connect(url: String, onEvent: (QqOfficialSocketEvent) -> Unit): QqOfficialSocket {
            val socket = FakeSocket(onEvent)
            sockets += socket
            onEvent(QqOfficialSocketEvent.Open)
            return socket
        }

        override fun close() {
            closeCount++
        }
    }

    private class FakeSocket(private val onEvent: (QqOfficialSocketEvent) -> Unit) : QqOfficialSocket {
        private val sent = CopyOnWriteArrayList<String>()
        @Volatile
        var closedCode: Int? = null

        override fun sendText(text: String): Boolean {
            sent += text
            return true
        }

        override fun close(code: Int, reason: String) {
            closedCode = code
        }

        fun emit(text: String) = onEvent(QqOfficialSocketEvent.Text(text))

        fun emitClosed(code: Int, reason: String) = onEvent(QqOfficialSocketEvent.Closed(code, reason))

        fun frames(): List<JsonObject> = sent.mapNotNull { QqOfficialJson.parseObject(it) }
    }
}

private fun JsonObject.op(): Int? = get("op")?.takeIf { it.isJsonPrimitive }?.asInt