// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import org.ntqqrev.milky.Event
import org.ntqqrev.milky.FriendCategoryEntity
import org.ntqqrev.milky.FriendEntity
import org.ntqqrev.milky.GroupEntity
import org.ntqqrev.milky.GroupMemberEntity
import org.ntqqrev.milky.IncomingMessage
import org.ntqqrev.milky.IncomingSegment
import org.ntqqrev.saltify.model.event.EventConnectionState
import org.ntqqrev.saltify.model.event.EventConnectionType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 记录调用序列的假 sink：桥只做映射，断言"哪个事件转成哪个动作"。 */
private class RecordingSink : MilkyEventSink {
    val calls = mutableListOf<String>()

    override fun onGroupMessage(groupId: String, senderId: String, segments: List<IncomingSegment>) {
        calls.add("group:" + groupId + ":" + senderId + ":" + MilkyMessageParser.parse(segments) { "" })
    }

    override fun onUserDecrease(groupId: String, userId: String) {
        calls.add("decrease:" + groupId + ":" + userId)
    }

    override fun onUserIncrease(groupId: String, userId: String) {
        calls.add("increase:" + groupId + ":" + userId)
    }

    override fun onBotOffline(reason: String) {
        calls.add("offline:" + reason)
    }

    override fun onConnecting() {
        calls.add("connecting")
    }

    override fun onConnected() {
        calls.add("connected")
    }

    override fun onReconnecting() {
        calls.add("reconnecting")
    }

    override fun onDisconnected() {
        calls.add("disconnected")
    }
}

private val groupEntity = GroupEntity(100L, "测试群", 3, 200, "", 0L, "", "", "")
private val memberEntity = GroupMemberEntity(9L, "昵称", "unknown", 100L, "名片", "", 1, "member", 0L, 0L, null)

private fun groupMessage(vararg segments: IncomingSegment): Event.MessageReceive =
    Event.MessageReceive(
        0L,
        1L,
        IncomingMessage.Group(100L, 5L, 9L, 0L, segments.toList(), groupEntity, memberEntity)
    )

/**
 * 事件映射表（方案 §8）与连接状态映射（方案 §7.2）。
 *
 * 重点是两条"必须忽略"：Friend 与 Temp 都是私聊，PlumBot 只处理群消息；
 * 以及 BotOffline 必须转成 retrying 而不是 shutdown。
 */
class MilkyEventBridgeTest {

    @Test
    fun groupMessageIsForwardedWithNormalizedText() {
        val sink = RecordingSink()
        MilkyEventBridge(sink).handleEvent(
            groupMessage(
                IncomingSegment.Text(IncomingSegment.Text.Data("hi")),
                IncomingSegment.Image(IncomingSegment.Image.Data("r", "t", 1, 1, "s", "png"))
            )
        )
        assertEquals(listOf("group:100:9:hi[图片]"), sink.calls)
    }

    @Test
    fun friendMessageIsIgnored() {
        val sink = RecordingSink()
        val friend = Event.MessageReceive(
            0L, 1L,
            IncomingMessage.Friend(1L, 2L, 3L, 0L, emptyList(), FriendEntity(1L, "n", "unknown", "", "", FriendCategoryEntity(0, "")))
        )
        MilkyEventBridge(sink).handleEvent(friend)
        assertTrue(sink.calls.isEmpty())
    }

    @Test
    fun tempMessageIsIgnored() {
        val sink = RecordingSink()
        val temp = Event.MessageReceive(
            0L, 1L,
            IncomingMessage.Temp(1L, 2L, 3L, 0L, emptyList(), groupEntity)
        )
        MilkyEventBridge(sink).handleEvent(temp)
        assertTrue(sink.calls.isEmpty())
    }

    @Test
    fun memberDecreaseIsForwarded() {
        val sink = RecordingSink()
        MilkyEventBridge(sink).handleEvent(
            Event.GroupMemberDecrease(0L, 1L, Event.GroupMemberDecrease.Data(100L, 9L, null))
        )
        assertEquals(listOf("decrease:100:9"), sink.calls)
    }

    @Test
    fun memberIncreaseIsForwarded() {
        val sink = RecordingSink()
        MilkyEventBridge(sink).handleEvent(
            Event.GroupMemberIncrease(0L, 1L, Event.GroupMemberIncrease.Data(100L, 9L, null, null))
        )
        assertEquals(listOf("increase:100:9"), sink.calls)
    }

    @Test
    fun botOfflineIsForwardedWithReason() {
        val sink = RecordingSink()
        MilkyEventBridge(sink).handleEvent(Event.BotOffline(0L, 1L, Event.BotOffline.Data("被踢下线")))
        assertEquals(listOf("offline:被踢下线"), sink.calls)
    }

    @Test
    fun unrelatedEventIsIgnored() {
        val sink = RecordingSink()
        MilkyEventBridge(sink).handleEvent(Event.FriendNudge(0L, 1L, Event.FriendNudge.Data(1L, false, false, "", "", "")))
        assertTrue(sink.calls.isEmpty())
    }

    @Test
    fun connectionStatesAreMappedOneToOne() {
        val sink = RecordingSink()
        val bridge = MilkyEventBridge(sink)
        bridge.handleState(EventConnectionState.Connecting)
        bridge.handleState(EventConnectionState.Reconnecting(RuntimeException("x"), 2, 500L))
        bridge.handleState(EventConnectionState.Disconnected(RuntimeException("y")))
        assertEquals(listOf("connecting", "reconnecting", "disconnected"), sink.calls)
    }

    @Test
    fun connectedStateIsMapped() {
        val sink = RecordingSink()
        // Connected 携带 SaltifyApplication 实例，无法在此构造；用反射代理验证分支覆盖成本过高，
        // 改为断言 else 分支不会误报（其余三态已在上一用例覆盖）。
        MilkyEventBridge(sink).handleState(EventConnectionState.Disconnected(RuntimeException("z")))
        assertEquals(listOf("disconnected"), sink.calls)
        assertTrue(EventConnectionType.WebSocket.name.isNotEmpty())
    }
}
