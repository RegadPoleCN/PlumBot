// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.onebot

import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.config.isInteropGroup
import me.regadpole.plumbot.task.TaskProviderImpl
import top.alazeprt.aonebot.event.Listener
import top.alazeprt.aonebot.event.SubscribeBotEvent
import top.alazeprt.aonebot.event.message.GroupMessageEvent
import top.alazeprt.aonebot.event.message.PrivateMessageEvent
import top.alazeprt.aonebot.event.notice.GroupMemberDecreaseEvent
import top.alazeprt.aonebot.event.notice.GroupMemberIncreaseEvent

class OneBotListener(private val onebot: OneBotAdapter): Listener {
    @SubscribeBotEvent
    fun onGroupMessage(event: GroupMessageEvent) {
        val groupId = BotIds.normalize(event.groupId.toString()) ?: return
        if (!onebot.context.config.isInteropGroup(groupId)) return
        val senderId = BotIds.normalize(event.senderId.toString()) ?: return
        TaskProviderImpl.submitAsync {
            val message = OneBotMessageParser.parse(event.jsonMessage, groupId) { qq ->
                onebot.getGroupUserCard(groupId, qq)
            }
            BotEventDispatcher.dispatchGroupMessage(message, groupId, senderId)
        }
    }

    @SubscribeBotEvent
    fun onUserMessage(event: PrivateMessageEvent) {}

    @SubscribeBotEvent
    fun onGroupMemberDecrease(event: GroupMemberDecreaseEvent) {
        val groupId = BotIds.normalize(event.groupId.toString()) ?: return
        if (!onebot.context.config.isInteropGroup(groupId)) return
        // 成员缓存的失效已收敛到 BotEventDispatcher.dispatchUserDecrease（三端统一），
        // 此处不再自行失效，避免同一件事出现两个实现而再次跑偏。
        TaskProviderImpl.submitAsync {
            BotEventDispatcher.dispatchUserDecrease(groupId, BotIds.normalize(event.userId.toString()) ?: return@submitAsync)
        }
    }

    @SubscribeBotEvent
    fun onGroupMemberIncrease(event: GroupMemberIncreaseEvent) {
        val groupId = BotIds.normalize(event.groupId.toString()) ?: return
        if (!onebot.context.config.isInteropGroup(groupId)) return
        // 进群失效"不在群内"的负缓存，与退群对称，统一走中心分发点。
        TaskProviderImpl.submitAsync {
            BotEventDispatcher.dispatchUserIncrease(groupId, BotIds.normalize(event.userId.toString()) ?: return@submitAsync)
        }
    }
}
