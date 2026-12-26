// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialGatewaySessionTest {

    private fun session(intents: Long = 1L shl 25) = QqOfficialGatewaySession(intents)

    private fun hello(interval: Long = 30_000L): String =
        """{"op":10,"d":{"heartbeat_interval":$interval}}"""

    private fun dispatch(type: String, seq: Long, data: String = """{}"""): String =
        """{"op":0,"s":$seq,"t":"$type","d":$data}"""

    @Test
    fun helloStartsHeartbeatAndSendsIdentify() {
        val session = session()
        session.prepareConnection("access-token")
        val actions = session.handleFrame(hello(), 1_000L)
        assertEquals(2, actions.size)
        assertIs<QqOfficialSessionAction.StartHeartbeat>(actions[0])
        val send = assertIs<QqOfficialSessionAction.SendFrame>(actions[1])
        val frame = send.frame
        assertEquals(2, frame.get("op").asInt)
        val d = frame.getAsJsonObject("d")
        assertEquals("QQBot access-token", d.get("token").asString)
        assertEquals(1L shl 25, d.get("intents").asLong)
        assertEquals(0, d.getAsJsonArray("shard")[0].asInt)
        assertEquals(1, d.getAsJsonArray("shard")[1].asInt)
        assertEquals("linux", d.getAsJsonObject("properties").get("\$os").asString)
        assertFalse(session.resumeAvailable)
    }

    @Test
    fun readyStoresSessionAndNextHelloResumes() {
        val session = session()
        session.prepareConnection("old")
        session.handleFrame(hello(), 1_000L)
        val readyActions = session.handleFrame(
            dispatch("READY", 1, """{"session_id":"sess-1","user":{"id":"bot"}}"""),
            1_001L
        )
        val ready = assertIs<QqOfficialSessionAction.Dispatch>(readyActions.single())
        assertEquals("sess-1", ready.event.data.get("session_id").asString)
        assertTrue(session.resumeAvailable)

        session.prepareConnection("new")
        val actions = session.handleFrame(hello(), 2_000L)
        val send = assertIs<QqOfficialSessionAction.SendFrame>(actions.last())
        assertEquals(6, send.frame.get("op").asInt)
        val d = send.frame.getAsJsonObject("d")
        assertEquals("QQBot new", d.get("token").asString)
        assertEquals("sess-1", d.get("session_id").asString)
        assertEquals(1L, d.get("seq").asLong)
    }

    @Test
    fun duplicateSequenceIsDroppedAcrossReconnect() {
        val session = session()
        session.prepareConnection("t")
        session.handleFrame(hello(), 1_000L)
        val first = session.handleFrame(dispatch("GROUP_AT_MESSAGE_CREATE", 5), 1_001L)
        assertIs<QqOfficialSessionAction.Dispatch>(first.single())
        val duplicate = session.handleFrame(dispatch("GROUP_AT_MESSAGE_CREATE", 5), 1_002L)
        assertIs<QqOfficialSessionAction.ProtocolWarning>(duplicate.single())
        val next = session.handleFrame(dispatch("GROUP_AT_MESSAGE_CREATE", 6), 1_003L)
        assertIs<QqOfficialSessionAction.Dispatch>(next.single())
    }

    @Test
    fun serverHeartbeatRequestRepliesWithLastSequence() {
        val session = session()
        session.prepareConnection("t")
        session.handleFrame(hello(), 1_000L)
        session.handleFrame(dispatch("READY", 7), 1_001L)
        val actions = session.handleFrame("""{"op":1}""", 1_002L)
        val send = assertIs<QqOfficialSessionAction.SendFrame>(actions.single())
        assertEquals(1, send.frame.get("op").asInt)
        assertEquals(7L, send.frame.get("d").asLong)
    }

    @Test
    fun heartbeatTickReconnectsWhenAckMissing() {
        val session = session()
        session.prepareConnection("t")
        session.handleFrame(hello(), 1_000L)
        val first = session.onHeartbeatTick()
        assertIs<QqOfficialSessionAction.SendFrame>(first.single())
        val second = session.onHeartbeatTick()
        assertEquals(2, second.size)
        assertIs<QqOfficialSessionAction.StopHeartbeat>(second[0])
        assertIs<QqOfficialSessionAction.Reconnect>(second[1])

        val acked = session
        acked.prepareConnection("t")
        acked.handleFrame(hello(), 1_000L)
        acked.onHeartbeatTick()
        acked.handleFrame("""{"op":11}""", 1_001L)
        assertIs<QqOfficialSessionAction.SendFrame>(acked.onHeartbeatTick().single())
    }

    @Test
    fun op7KeepsSessionAndOp9ClearsIt() {
        val session = session()
        session.prepareConnection("t")
        session.handleFrame(hello(), 1_000L)
        session.handleFrame(dispatch("READY", 2, """{"session_id":"s1"}"""), 1_001L)
        val reconnect = session.handleFrame("""{"op":7}""", 1_002L)
        assertIs<QqOfficialSessionAction.Reconnect>(reconnect[1])
        assertFalse((reconnect[1] as QqOfficialSessionAction.Reconnect).clearSession)
        assertTrue(session.resumeAvailable)

        val invalid = session.handleFrame("""{"op":9,"d":true}""", 1_003L)
        assertTrue((invalid[1] as QqOfficialSessionAction.Reconnect).clearSession)
        assertFalse(session.resumeAvailable)
    }

    @Test
    fun malformedAndUnknownFramesOnlyWarn() {
        val session = session()
        session.prepareConnection("t")
        assertIs<QqOfficialSessionAction.ProtocolWarning>(session.handleFrame("not-json", 1L).single())
        assertIs<QqOfficialSessionAction.ProtocolWarning>(session.handleFrame("""{"op":99}""", 2L).single())
        assertIs<QqOfficialSessionAction.ProtocolWarning>(session.handleFrame("""{"op":0,"t":""}""", 3L).single())
        assertIs<QqOfficialSessionAction.ProtocolWarning>(session.handleFrame("""{"op":10,"d":{}}""", 4L).single())
    }

    @Test
    fun eventIdPrefersTopLevelThenDataId() {
        val session = session()
        session.prepareConnection("t")
        session.handleFrame(hello(), 1L)
        val top = assertIs<QqOfficialSessionAction.Dispatch>(
            session.handleFrame("""{"op":0,"s":1,"t":"X","id":"top","d":{"id":"inner"}}""", 2L).single()
        )
        assertEquals("top", top.event.eventId)
        val inner = assertIs<QqOfficialSessionAction.Dispatch>(
            session.handleFrame("""{"op":0,"s":2,"t":"X","d":{"id":"inner"}}""", 3L).single()
        )
        assertEquals("inner", inner.event.eventId)
        val none = assertIs<QqOfficialSessionAction.Dispatch>(
            session.handleFrame("""{"op":0,"s":3,"t":"X","d":{}}""", 4L).single()
        )
        assertNull(none.event.eventId)
        assertNotNull(none.event.sequence)
    }
}

class QqOfficialCloseCodesTest {

    @Test
    fun classifiesOfficialCloseCodeTableExactly() {
        assertEquals(QqOfficialDisconnectAction.RESUME, QqOfficialCloseCodes.classify(4008))
        assertEquals(QqOfficialDisconnectAction.RESUME, QqOfficialCloseCodes.classify(4009))
        assertEquals(QqOfficialDisconnectAction.RESET_SESSION, QqOfficialCloseCodes.classify(4006))
        assertEquals(QqOfficialDisconnectAction.RESET_SESSION, QqOfficialCloseCodes.classify(4007))
        for (code in 4900..4913) assertEquals(QqOfficialDisconnectAction.RESET_SESSION, QqOfficialCloseCodes.classify(code), "code $code")
        for (code in listOf(4001, 4002, 4010, 4011, 4012, 4013, 4014, 4914, 4915, 4916)) {
            assertEquals(QqOfficialDisconnectAction.FATAL, QqOfficialCloseCodes.classify(code), "code $code")
        }
        assertEquals(QqOfficialDisconnectAction.REFRESH_TOKEN, QqOfficialCloseCodes.classify(4004))
        assertEquals(QqOfficialDisconnectAction.RESET_SESSION, QqOfficialCloseCodes.classify(1006))
        assertEquals(QqOfficialDisconnectAction.RESET_SESSION, QqOfficialCloseCodes.classify(9999))
    }
}

class QqOfficialEventDeduperTest {

    @Test
    fun claimsOnlyFirstAndExpires() {
        var now = 1_000L
        val deduper = QqOfficialEventDeduper(ttlMillis = 100L, maxEntries = 10, clock = { now })
        assertTrue(deduper.claim("msg-1"))
        assertFalse(deduper.claim("msg-1"))
        assertFalse(deduper.claim(null))
        assertFalse(deduper.claim("  "))
        now = 1_200L
        assertTrue(deduper.claim("msg-1"))
    }

    @Test
    fun evictsOldestWhenFull() {
        var now = 1_000L
        val deduper = QqOfficialEventDeduper(ttlMillis = 10_000L, maxEntries = 2, clock = { now })
        assertTrue(deduper.claim("a"))
        now++
        assertTrue(deduper.claim("b"))
        now++
        assertTrue(deduper.claim("c"))
        assertEquals(2, deduper.size())
        assertTrue(deduper.claim("a"))
    }

    @Test
    fun concurrentClaimsHaveExactlyOneWinner() = runBlocking {
        val deduper = QqOfficialEventDeduper()
        val wins = coroutineScope {
            (1..32).map { async(Dispatchers.Default) { deduper.claim("same") } }.awaitAll()
        }
        assertEquals(1, wins.count { it })
    }
}

class QqOfficialReconnectBackoffTest {

    @Test
    fun growsExponentiallyWithJitterBounds() {
        val noJitter = QqOfficialReconnectBackoff(baseMillis = 1_000L, maxMillis = 5_000L, jitterRatio = 0.2, random = { 0.5 })
        assertEquals(1_000L, noJitter.delayMillis(1))
        assertEquals(2_000L, noJitter.delayMillis(2))
        assertEquals(4_000L, noJitter.delayMillis(3))
        assertEquals(5_000L, noJitter.delayMillis(4))
        assertEquals(5_000L, noJitter.delayMillis(99))

        val low = QqOfficialReconnectBackoff(baseMillis = 1_000L, maxMillis = 10_000L, jitterRatio = 0.2, random = { 0.0 })
        val high = QqOfficialReconnectBackoff(baseMillis = 1_000L, maxMillis = 10_000L, jitterRatio = 0.2, random = { 1.0 })
        assertEquals(800L, low.delayMillis(1))
        assertEquals(1_200L, high.delayMillis(1))
    }
}
