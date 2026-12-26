// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.BotCapability
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialGroupStateTest {

    private class Harness(
        val adapter: QqOfficialAdapter,
        val messages: FakeQqOfficialMessages,
        val logs: MutableList<String>
    )

    private fun harness(
        config: QqOfficialConfig = apiConfig(),
        messages: FakeQqOfficialMessages = FakeQqOfficialMessages(),
        logs: MutableList<String> = mutableListOf()
    ): Harness = Harness(
        QqOfficialAdapter(
            context = fakePlatformContext(logs, listOf("g-1")),
            config = config,
            messages = messages,
            gatewayLoop = FakeQqOfficialGatewayLoop()
        ),
        messages,
        logs
    )

    private suspend fun awaitTrue(timeoutMillis: Long = 3000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("condition not reached in time")
            delay(5)
        }
    }

    private fun apiFailure(code: Int): QqOfficialApiException = QqOfficialApiException(
        QqOfficialApiError(400, code, "failure", QqOfficialErrorClassifier.dispositionOfCode(code))
    )

    @Test
    fun botStateParsesFieldsAndAdminPermissions() {
        val state = parseQqOfficialGroupBotState(
            json(
                """{"member_openid":"bot-1","joined_at":"2026-12-01T10:00:00+08:00","allow_proactive_msg":true,"recv_msg_setting":"mention_and_context","member_role":"owner","admin_permissions":[{"permission":"at_all_members","group_authorized":true},{"permission":"remove_member","group_authorized":false,"enabled":true}]}"""
            )
        )
        assertEquals("bot-1", state.memberOpenid)
        assertEquals("2026-12-01T10:00:00+08:00", state.joinedAt)
        assertEquals(true, state.allowProactiveMsg)
        assertEquals("mention_and_context", state.recvMsgSetting)
        assertEquals("owner", state.memberRole)
        assertTrue(state.isGroupAdmin)
        assertEquals(50, state.maxPassiveReplies)
        assertTrue(state.allowsAtAll)
        assertEquals(true, state.adminPermissions["at_all_members"])
        assertEquals(false, state.adminPermissions["remove_member"])
    }

    @Test
    fun botStateMissingFieldsUseConservativeDefaults() {
        val state = parseQqOfficialGroupBotState(json("{}"))
        assertNull(state.memberOpenid)
        assertNull(state.allowProactiveMsg)
        assertFalse(state.isGroupAdmin)
        assertEquals(5, state.maxPassiveReplies)
        assertFalse(state.allowsAtAll)
        assertEquals(true, parseQqOfficialGroupBotState(json("""{"member_role":"admin"}""")).isGroupAdmin)
        assertEquals(50, parseQqOfficialGroupBotState(json("""{"member_role":"admin"}""")).maxPassiveReplies)
        assertTrue(parseQqOfficialGroupBotState(json("""{"admin_permissions":[{"permission":"at_all_members","group_authorized":true}]}""")).allowsAtAll)
    }

    @Test
    fun botStateCacheHonoursTtlAndReturnsNullAfterExpiry() {
        var now = 1_000L
        val store = QqOfficialGroupStateStore(ttlMillis = 100, clock = { now })
        assertNull(store.snapshot("g-1"))
        store.put("g-1", QqOfficialGroupBotState(memberRole = "admin"))
        assertNotNull(store.snapshot("g-1"))
        now = 1_099L
        assertNotNull(store.snapshot("g-1"))
        now = 1_100L
        assertNull(store.snapshot("g-1"))
        // 过期的条目不能把旧值带进 update。
        store.setRecvMsgSetting("g-1", "all")
        assertEquals("all", store.snapshot("g-1")?.recvMsgSetting)
        assertNull(store.snapshot("g-1")?.memberRole)
    }

    @Test
    fun botStateStoreSupportsPartialUpdatesAndInvalidation() {
        val store = QqOfficialGroupStateStore()
        store.put("g-1", QqOfficialGroupBotState(memberRole = "member"))
        store.setRecvMsgSetting("g-1", "only_mention")
        store.setAllowProactive("g-1", false)
        store.setAdminPermission("g-1", "at_all_members", true)
        assertEquals("only_mention", store.snapshot("g-1")?.recvMsgSetting)
        assertEquals(false, store.snapshot("g-1")?.allowProactiveMsg)
        assertTrue(store.snapshot("g-1")?.allowsAtAll == true)
        store.invalidate("g-1")
        assertNull(store.snapshot("g-1"))
        store.put("g-1", QqOfficialGroupBotState(memberRole = "owner"))
        store.markPassiveWindowAvailable("g-1")
        store.clearGroup("g-1")
        assertNull(store.snapshot("g-1"))
        assertFalse(store.isPassiveWindowAvailable("g-1"))
    }

    @Test
    fun memberCapabilitiesFollowTheSwitch() {
        val disabled = harness(apiConfig().copy(memberQueryEnabled = false)).adapter
        val enabled = harness(apiConfig().copy(memberQueryEnabled = true)).adapter
        assertFalse(BotCapability.GROUP_MEMBER_QUERY in disabled.metadata.capabilities)
        assertFalse(BotCapability.GROUP_MEMBER_CHECK in disabled.metadata.capabilities)
        assertTrue(BotCapability.GROUP_MEMBER_QUERY in enabled.metadata.capabilities)
        assertTrue(BotCapability.GROUP_MEMBER_CHECK in enabled.metadata.capabilities)
    }

    @Test
    fun disabledMemberQueryReturnsNullWithoutRequest() {
        val messages = FakeQqOfficialMessages()
        val adapter = harness(apiConfig().copy(memberQueryEnabled = false), messages).adapter
        assertNull(adapter.fetchMemberFuture("g-1", "u-1").get(2, TimeUnit.SECONDS))
        assertTrue(messages.memberCalls.isEmpty())
    }

    @Test
    fun enabledMemberQueryMapsMemberInfo() {
        val messages = FakeQqOfficialMessages().apply {
            memberResponse = json("""{"member_openid":"u-2","username":"Ann","member_role":"admin"}""")
        }
        val adapter = harness(apiConfig().copy(memberQueryEnabled = true), messages).adapter
        val member = adapter.fetchMemberFuture("g-1", "u-1").get(2, TimeUnit.SECONDS)
        assertNotNull(member)
        assertEquals("u-2", member.userId)
        assertEquals("Ann", member.name)
        assertEquals("Ann", member.card)
        assertEquals("admin", member.role)
        assertEquals(listOf("g-1" to "u-1"), messages.memberCalls)
    }

    @Test
    fun memberQueryFailuresCompleteWithNull() = runBlocking {
        val messages = FakeQqOfficialMessages()
        val adapter = harness(apiConfig().copy(memberQueryEnabled = true), messages).adapter
        for (code in listOf(40103002, 11253, 40011028)) {
            messages.memberFailures.add(apiFailure(code))
            assertNull(adapter.fetchMemberFuture("g-1", "u-1").get(2, TimeUnit.SECONDS))
        }
        messages.memberFailures.add(QqOfficialTransportException("boom"))
        assertNull(adapter.fetchMemberFuture("g-1", "u-1").get(2, TimeUnit.SECONDS))
        assertEquals(4, messages.memberCalls.size)
    }

    @Test
    fun disabledGroupInfoReturnsRawIdWithoutRequest() {
        val messages = FakeQqOfficialMessages().apply { groupInfo = json("""{"group_name":"测试群"}""") }
        val adapter = harness(apiConfig().copy(groupInfoEnabled = false), messages).adapter
        assertEquals("g-1", adapter.groupNameFuture("g-1").get(2, TimeUnit.SECONDS))
        assertTrue(messages.groupInfoCalls.isEmpty())
    }

    @Test
    fun enabledGroupInfoReadsNameWithFallback() {
        val messages = FakeQqOfficialMessages().apply { groupInfo = json("""{"group_name":"测试群"}""") }
        val adapter = harness(apiConfig().copy(groupInfoEnabled = true), messages).adapter
        assertEquals("测试群", adapter.groupNameFuture("g-1").get(2, TimeUnit.SECONDS))
        messages.groupInfo = json("""{"groupName":"备用名"}""")
        assertEquals("备用名", adapter.groupNameFuture("g-1").get(2, TimeUnit.SECONDS))
        messages.groupInfo = null
        assertEquals("g-1", adapter.groupNameFuture("g-1").get(2, TimeUnit.SECONDS))
    }

    @Test
    fun groupInfoRateLimitLogsAndFallsBackToRawId() {
        val messages = FakeQqOfficialMessages()
        messages.groupInfoFailures.add(apiFailure(11253))
        val h = harness(apiConfig().copy(groupInfoEnabled = true), messages)
        assertEquals("g-1", h.adapter.groupNameFuture("g-1").get(2, TimeUnit.SECONDS))
        assertTrue(h.logs.any { it.contains("11253") || it.contains("group-info-11253") })
    }

    @Test
    fun firstOnlinePreloadsBotStateMembersAndGroupNameOncePerConnection() = runBlocking {
        val messages = FakeQqOfficialMessages().apply {
            botStateResponse = json("""{"member_openid":"bot-1","member_role":"admin","allow_proactive_msg":false,"recv_msg_setting":"only_mention","admin_permissions":[{"permission":"at_all_members","group_authorized":true}]}""")
            groupInfo = json("""{"group_name":"测试群"}""")
            memberListResponses.add(json("""{"members":[{"member_openid":"u-1","username":"Alice","member_role":"member"}],"next_cursor":"c-2"}"""))
            memberListResponses.add(json("""{"members":[{"member_openid":"u-2","username":"Bob"}],"next_cursor":""}"""))
        }
        val config = apiConfig().copy(botStateEnabled = true, memberQueryEnabled = true, groupInfoEnabled = true, memberPreloadMaxPages = 2)
        val h = harness(config, messages)
        h.adapter.onGatewayState(QqOfficialGatewayState.ONLINE)
        awaitTrue { messages.botStateCalls.size == 1 && messages.memberListCalls.size == 2 && messages.groupInfoCalls.size == 1 }
        val state = h.adapter.groupState.snapshot("g-1")
        assertNotNull(state)
        assertEquals("admin", state.memberRole)
        assertEquals(50, state.maxPassiveReplies)
        assertEquals("only_mention", state.recvMsgSetting)
        assertEquals(false, state.allowProactiveMsg)
        assertTrue(state.allowsAtAll)
        assertEquals(listOf<Triple<String, String?, Int?>>(Triple("g-1", null, 30), Triple("g-1", "c-2", 30)), messages.memberListCalls)
        assertEquals("Alice", h.adapter.getGroupUserName("g-1", "u-1"))
        assertTrue(messages.memberCalls.isEmpty())
        assertEquals("测试群", h.adapter.getGroupName("g-1"))

        h.adapter.onGatewayState(QqOfficialGatewayState.ONLINE)
        delay(100)
        assertEquals(1, messages.botStateCalls.size)
        assertEquals(2, messages.memberListCalls.size)

        h.adapter.onGatewayState(QqOfficialGatewayState.RETRYING(1, "reset"))
        h.adapter.onGatewayState(QqOfficialGatewayState.ONLINE)
        awaitTrue { messages.botStateCalls.size == 2 }
        awaitTrue { messages.memberListCalls.size >= 3 }
    }

    @Test
    fun memberPreloadStopsAtConfiguredPageLimit() = runBlocking {
        val messages = FakeQqOfficialMessages().apply {
            memberListResponses.add(json("""{"members":[{"member_openid":"u-1","username":"Alice"}],"next_cursor":"c-2"}"""))
            memberListResponses.add(json("""{"members":[]}"""))
        }
        val h = harness(apiConfig().copy(memberQueryEnabled = true, memberPreloadMaxPages = 1), messages)
        h.adapter.onGatewayState(QqOfficialGatewayState.ONLINE)
        awaitTrue { messages.memberListCalls.size == 1 }
        delay(100)
        assertEquals(1, messages.memberListCalls.size)
        assertEquals(Triple("g-1", null, 30), messages.memberListCalls.single())
    }

    @Test
    fun stateChangeEventInvalidatesAndReloadsBotState() = runBlocking {
        val messages = FakeQqOfficialMessages().apply {
            botStateResponse = json("""{"member_openid":"bot-1","member_role":"admin","recv_msg_setting":"all"}""")
        }
        val h = harness(apiConfig().copy(botStateEnabled = true), messages)
        h.adapter.groupState.put("g-1", QqOfficialGroupBotState(memberRole = "owner"))
        h.adapter.onGatewayEvent(
            QqOfficialGatewayEvent(
                "GROUP_BOT_RECV_SCOPE_CHANGE",
                json("""{"group_openid":"g-1","recv_msg_setting":"all","previous_recv_msg_setting":"only_mention"}"""),
                sequence = null, eventId = null, receivedAtMillis = 1L
            )
        )
        awaitTrue { messages.botStateCalls.size == 1 && h.adapter.groupState.snapshot("g-1")?.memberRole == "admin" }
        assertEquals("all", h.adapter.groupState.snapshot("g-1")?.recvMsgSetting)
    }

    @Test
    fun groupDelRobotClearsGroupState() = runBlocking {
        val h = harness()
        h.adapter.groupState.put("g-1", QqOfficialGroupBotState(memberRole = "owner"))
        h.adapter.groupState.markPassiveWindowAvailable("g-1")
        h.adapter.onGatewayEvent(
            QqOfficialGatewayEvent("GROUP_DEL_ROBOT", json("""{"group_openid":"g-1"}"""), null, null, 1L)
        )
        awaitTrue { h.adapter.groupState.snapshot("g-1") == null }
        assertFalse(h.adapter.groupState.isPassiveWindowAvailable("g-1"))
    }

    @Test
    fun adminPermissionOnlyStateDrivesAtAllAuthorization() {
        val guard = QqOfficialProactiveGuard(apiConfig())
        guard.updateGroupFromBotState("g-1", "member", true)
        assertNull(guard.checkAtAll("g-1"))
        val denied = QqOfficialProactiveGuard(apiConfig())
        denied.updateGroupFromBotState("g-1", "member", false)
        assertEquals(QqOfficialProactiveDenyReason.AT_ALL_FORBIDDEN, denied.checkAtAll("g-1"))
    }
}
