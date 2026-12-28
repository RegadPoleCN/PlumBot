// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.event.GroupMessageEvent
import me.regadpole.plumbot.bot.BotEventDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialInboundEventTest {

    private data class Harness(
        val adapter: QqOfficialAdapter,
        val messages: FakeQqOfficialMessages,
        val window: QqOfficialPassiveWindow,
        val logs: MutableList<String>
    )

    private fun harness(
        config: QqOfficialConfig = apiConfig(),
        messages: FakeQqOfficialMessages = FakeQqOfficialMessages(),
        window: QqOfficialPassiveWindow = QqOfficialPassiveWindow()
    ): Harness {
        val logs = mutableListOf<String>()
        val adapter = QqOfficialAdapter(
            context = fakePlatformContext(logs),
            config = config,
            messages = messages,
            gatewayLoop = FakeQqOfficialGatewayLoop(),
            passiveWindow = window
        )
        return Harness(adapter, messages, window, logs)
    }

    private fun gate(type: String, data: JsonObject, eventId: String? = null) =
        QqOfficialGatewayEvent(type, data, sequence = null, eventId = eventId, receivedAtMillis = 42L)

    private suspend fun awaitTrue(timeoutMillis: Long = 2000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("condition not reached in time")
            delay(5)
        }
    }

    @Test
    fun groupAtMessageNormalizesMentionsAndDispatchesNormalizedText() = runBlocking {
        val h = harness()
        var received: GroupMessageEvent? = null
        val handle = BotEventDispatcher.registerGroupMessageHandler { received = it }
        try {
            h.adapter.onGatewayEvent(gate("GROUP_AT_MESSAGE_CREATE", json("""{"group_openid":"g1","content":"<@!abc-1_2> /help <@all>世界","id":"msg-1","message_type":0,"author":{"member_openid":"m1","id":"u1","bot":false}}""")))
            awaitTrue { received != null }
            val event = assertNotNull(received)
            assertEquals("g1", event.groupId)
            assertEquals("m1", event.userId)
            assertEquals("/help 世界", event.message)
        } finally { handle.close() }
    }

    @Test
    fun fullGroupMessageUsesSameHandlerAndCrossTypeDuplicateIsDropped() = runBlocking {
        val h = harness()
        var count = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { count++ }
        try {
            val data = json("""{"group_openid":"g1","content":"<@!bot> hi","id":"same-id","message_type":0,"author":{"member_openid":"m1"}}""")
            h.adapter.onGatewayEvent(gate("GROUP_AT_MESSAGE_CREATE", data))
            awaitTrue { count == 1 }
            h.adapter.onGatewayEvent(gate("GROUP_MESSAGE_CREATE", data))
            delay(80)
            assertEquals(1, count)
        } finally { handle.close() }
    }

    @Test
    fun mentionOnlyMessageIsDroppedAfterCleaning() = runBlocking {
        val h = harness()
        var count = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { count++ }
        try {
            h.adapter.onGatewayEvent(gate("GROUP_AT_MESSAGE_CREATE", json("""{"group_openid":"g1","content":" <@!bot1> <@all> ","id":"m1","message_type":0,"author":{"member_openid":"m1"}}""")))
            delay(80)
            assertEquals(0, count)
        } finally { handle.close() }
    }

    @Test
    fun botAuthorIsIgnoredAndNotRemembered() = runBlocking {
        val h = harness()
        var count = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { count++ }
        try {
            h.adapter.onGatewayEvent(gate("GROUP_AT_MESSAGE_CREATE", json("""{"group_openid":"g1","content":"self","id":"m1","message_type":0,"author":{"member_openid":"bot","bot":true}}""")))
            delay(80)
            assertEquals(0, count)
            assertEquals(0, h.window.trackedConversations())
            assertNull(h.window.acquire("g1", 5))
        } finally { handle.close() }
    }

    @Test
    fun nonTextMessageTypeRemembersWindowWithoutDispatching() = runBlocking {
        val h = harness()
        var count = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { count++ }
        try {
            h.adapter.onGatewayEvent(gate("GROUP_MESSAGE_CREATE", json("""{"group_openid":"g1","content":"picture","id":"m2","message_type":2,"author":{"member_openid":"m1"}}""")))
            awaitTrue { h.window.trackedConversations() == 1 }
            val lease = assertNotNull(h.window.acquire("g1", 5))
            assertEquals("m2", lease.messageId)
            assertEquals(1, lease.seq)
            assertEquals(0, count)
        } finally { handle.close() }
    }

    @Test
    fun c2cMessageRemembersWindowWithFourReplyBudget() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("C2C_MESSAGE_CREATE", json("""{"author":{"user_openid":"u1","id":"u2","bot":false},"id":"c1","content":"hello"}""")))
        awaitTrue { h.window.trackedConversations() == 1 }
        assertEquals(1, h.window.acquire("u1", 4)?.seq)
        assertEquals(2, h.window.acquire("u1", 4)?.seq)
        assertEquals(3, h.window.acquire("u1", 4)?.seq)
        assertEquals(4, h.window.acquire("u1", 4)?.seq)
        assertNull(h.window.acquire("u1", 4))
    }

    @Test
    fun memberLifecycleEventsDoNotLeakFailures() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("GROUP_MEMBER_ADD", json("""{"group_openid":"g1","member_openid":"m1","timestamp":100}""")))
        h.adapter.onGatewayEvent(gate("GROUP_MEMBER_REMOVE", json("""{"group_openid":"g1","member_openid":"m1","timestamp":101}""")))
        delay(80)
        assertFalse(h.logs.any { it.contains("事件处理失败") })
    }

    @Test
    fun joinRequestLogsGroupSourceAndRiskTips() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("GROUP_JOIN_REQUEST", json("""{"group_openid":"g1","apply_source":"invited","risk_tips":"warning"}""")))
        awaitTrue { h.logs.any { it.contains("入群申请") } }
        val log = h.logs.first { it.contains("入群申请") }
        assertTrue(log.contains("group=g1") && log.contains("source=invited") && log.contains("hasRiskTips=true"))
    }

    @Test
    fun groupAddRobotMarksWindowAndDelRobotClearsWindowStateAndCache() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("GROUP_ADD_ROBOT", json("""{"group_openid":"g1"}""")))
        awaitTrue { h.adapter.groupState.isPassiveWindowAvailable("g1") }
        h.window.remember("g1", "m1")
        h.adapter.groupState.setMemberRole("g1", "admin")
        h.adapter.onGatewayEvent(gate("GROUP_DEL_ROBOT", json("""{"group_openid":"g1"}""")))
        awaitTrue { h.adapter.groupState.snapshot("g1") == null }
        assertEquals(0, h.window.trackedConversations())
        assertFalse(h.adapter.groupState.isPassiveWindowAvailable("g1"))
    }

    @Test
    fun recvScopeChangeUpdatesGroupState() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("GROUP_BOT_RECV_SCOPE_CHANGE", json("""{"group_openid":"g1","recv_msg_setting":"only_mention","previous_recv_msg_setting":"all"}""")))
        awaitTrue { h.adapter.groupState.snapshot("g1")?.recvMsgSetting == "only_mention" }
        assertEquals("only_mention", h.adapter.groupState.snapshot("g1")?.recvMsgSetting)
    }

    @Test
    fun proactiveMessageChangeUpdatesState() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("GROUP_BOT_PROACTIVE_MSG_CHANGE", json("""{"group_openid":"g1","allow_proactive_msg":false}""")))
        awaitTrue { h.adapter.groupState.snapshot("g1")?.allowProactiveMsg == false }
        h.adapter.onGatewayEvent(gate("GROUP_BOT_PROACTIVE_MSG_CHANGE", json("""{"group_openid":"g1","allow_proactive_msg":true}""")))
        awaitTrue { h.adapter.groupState.snapshot("g1")?.allowProactiveMsg == true }
    }

    @Test
    fun memberRoleChangeForBotUpdatesRoleAndAdminPermission() = runBlocking {
        val h = harness()
        h.adapter.groupState.setBotMemberOpenid("g1", "bot-member")
        h.adapter.onGatewayEvent(gate("GROUP_MEMBER_ROLE_CHANGE", json("""{"group_openid":"g1","member_openid":"bot-member","member_role":"admin","admin_permissions":[{"permission":"at_all_members","group_authorized":true}]}""")))
        awaitTrue { h.adapter.groupState.snapshot("g1")?.memberRole == "admin" }
        val state = assertNotNull(h.adapter.groupState.snapshot("g1"))
        assertEquals("admin", state.memberRole)
        assertTrue(state.allowsAtAll)
        assertEquals(50, state.maxPassiveReplies)
    }

    @Test
    fun botPermissionChangeTogglesAtAllAuthorization() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("GROUP_BOT_PERMISSION_CHANGE", json("""{"group_openid":"g1","changes":[{"permission":"at_all_members","enabled":true}]}""")))
        awaitTrue { h.adapter.groupState.snapshot("g1")?.allowsAtAll == true }
        assertTrue(h.adapter.groupState.snapshot("g1")!!.allowsAtAll)
    }

    @Test
    fun c2cAllowedAndFriendChangesUpdateRelationshipState() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("C2C_MSG_REJECT", json("""{"openid":"u1"}""")))
        awaitTrue { !h.adapter.groupState.isC2CAllowed("u1") }
        h.adapter.onGatewayEvent(gate("C2C_MSG_RECEIVE", json("""{"openid":"u1"}""")))
        awaitTrue { h.adapter.groupState.isC2CAllowed("u1") }
        h.adapter.onGatewayEvent(gate("FRIEND_ADD", json("""{"openid":"u1"}""")))
        awaitTrue { h.adapter.groupState.isFriend("u1") }
        h.adapter.onGatewayEvent(gate("FRIEND_DEL", json("""{"openid":"u1"}""")))
        awaitTrue { !h.adapter.groupState.isFriend("u1") }
    }

    @Test
    fun unknownAndRetiredEventsAreIgnoredSafely() = runBlocking {
        val h = harness()
        h.adapter.onGatewayEvent(gate("GROUP_MSG_RECEIVE", json("""{"group_openid":"g1"}""")))
        h.adapter.onGatewayEvent(gate("UNKNOWN_EVENT", json("""{}""")))
        awaitTrue { h.logs.any { it.contains("忽略事件") } }
        assertFalse(h.logs.any { it.contains("事件处理失败") })
    }

    @Test
    fun type11InteractionReadsResolvedButtonDataAndSourceMessageIdWithoutAck() = runBlocking {
        val h = harness()
        val payload = json("""{"id":"inter-1","type":11,"group_openid":"g1","group_member_openid":"m1","user_openid":"u1","data":{"type":11,"resolved":{"button_data":"tok-1","message_id":"src-1"}}}""")
        assertEquals("tok-1", h.adapter.extractActionToken(payload))
        assertEquals("src-1", h.adapter.extractSourceMessageId(payload))
        h.adapter.onGatewayEvent(gate("INTERACTION_CREATE", payload))
        delay(80)
        assertTrue(h.messages.acks.isEmpty())
        assertTrue(h.messages.groupSends.isEmpty() && h.messages.userSends.isEmpty())
        assertEquals(0, h.adapter.eventDeduper.size())
    }

    @Test
    fun type11InteractionFallsBackToLegacyButtonDataLocations() = runBlocking {
        val h = harness()
        assertEquals("tok-old", h.adapter.extractActionToken(json("""{"data":{"button_data":"tok-old"}}""")))
        assertEquals("tok-top", h.adapter.extractActionToken(json("""{"button_data":"tok-top"}""")))
        assertNull(h.adapter.extractActionToken(json("""{"data":{"resolved":{}}}""")))
    }

    @Test
    fun type12QuickMenuAcknowledgesOnceWithoutSendingOrBotUi() = runBlocking {
        val h = harness()
        val payload = json("""{"id":"inter-2","type":12,"user_openid":"u1","data":{"type":12,"resolved":{"feature_id":"menu-1"}}}""")
        h.adapter.onGatewayEvent(gate("INTERACTION_CREATE", payload))
        awaitTrue { h.messages.acks.isNotEmpty() }
        delay(30)
        assertEquals(listOf("inter-2" to 0), h.messages.acks)
        assertTrue(h.messages.groupSends.isEmpty() && h.messages.userSends.isEmpty())
    }

    @Test
    fun interactionTypes13to19AreIgnoredWithoutAck() = runBlocking {
        val h = harness()
        for (type in 13..19) {
            h.adapter.onGatewayEvent(gate("INTERACTION_CREATE", json("""{"id":"i-$type","type":$type,"user_openid":"u1","data":{"type":$type}}""")))
        }
        delay(100)
        assertTrue(h.messages.acks.isEmpty())
        assertTrue(h.messages.groupSends.isEmpty())
        assertEquals(0, h.adapter.eventDeduper.size())
    }

    @Test
    fun type12QuickMenuAckFailureIsOnlyDebug() = runBlocking {
        val messages = FakeQqOfficialMessages().apply { ackFailure = IllegalStateException("ack down") }
        val h = harness(messages = messages)
        h.adapter.onGatewayEvent(gate("INTERACTION_CREATE", json("""{"id":"inter-3","type":12,"user_openid":"u1","data":{"type":12}}""")))
        awaitTrue { h.logs.any { it.contains("单聊快捷菜单 ACK 失败") } }
        assertTrue(messages.acks.isEmpty())
        assertEquals(0, h.adapter.eventDeduper.size())
    }
}
