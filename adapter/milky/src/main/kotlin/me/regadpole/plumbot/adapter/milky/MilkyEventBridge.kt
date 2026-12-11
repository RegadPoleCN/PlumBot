// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import org.ntqqrev.milky.Event
import org.ntqqrev.milky.IncomingMessage
import org.ntqqrev.milky.IncomingSegment
import org.ntqqrev.saltify.model.event.EventConnectionState

/**
 * 适配器对协议事件的反应面。由 [MilkyAdapter] 实现，测试里可用假实现记录调用。
 *
 * 拆成接口是为了让事件映射表可以脱离 Saltify 运行时被单测覆盖：桥只做"哪个事件
 * 转成哪个动作"，ID 归一化、白名单过滤、线程切换都在实现方。
 */
internal interface MilkyEventSink {
    fun onGroupMessage(groupId: String, senderId: String, segments: List<IncomingSegment>)
    fun onUserDecrease(groupId: String, userId: String)
    fun onUserIncrease(groupId: String, userId: String)
    fun onBotOffline(reason: String)
    fun onConnecting()
    fun onConnected()
    fun onReconnecting()
    fun onDisconnected()
}

/**
 * Saltify 事件 → [MilkyEventSink] 的映射表（方案 §8 / §7.2）。
 *
 * 只映射四类事件与四种连接状态，其余全部丢弃：Milky 的 Event 有 20 个子类，逐个
 * 处理既无业务意义，也会让协议端新增事件时被迫改动适配器。
 *
 * **Friend 与 Temp 都必须忽略**：两者都是私聊，PlumBot 只处理群消息（与 OneBot 一致）。
 *
 * 事件反序列化由 Saltify 的 `milkyJsonModule` 负责：SDK 1.2.2.1 实测
 * `ignoreUnknownKeys = true` / `explicitNulls = false`，协议端新增字段不会让整条事件解析失败；
 * 该契约由 `MilkySerializationContractTest` 固化，防止升级 SDK 时静默退回严格模式。
 */
internal class MilkyEventBridge(private val sink: MilkyEventSink) {

    fun handleEvent(event: Event) {
        when (event) {
            is Event.MessageReceive -> {
                val message = event.data
                if (message is IncomingMessage.Group) {
                    sink.onGroupMessage(
                        message.peerId.toString(),
                        message.senderId.toString(),
                        message.segments
                    )
                }
            }
            is Event.GroupMemberDecrease -> sink.onUserDecrease(
                event.groupId.toString(),
                event.userId.toString()
            )
            is Event.GroupMemberIncrease -> sink.onUserIncrease(
                event.groupId.toString(),
                event.userId.toString()
            )
            is Event.BotOffline -> sink.onBotOffline(event.reason)
            else -> Unit
        }
    }

    fun handleState(state: EventConnectionState) {
        when (state) {
            is EventConnectionState.Connected -> sink.onConnected()
            EventConnectionState.Connecting -> sink.onConnecting()
            is EventConnectionState.Reconnecting -> sink.onReconnecting()
            is EventConnectionState.Disconnected -> sink.onDisconnected()
        }
    }
}
