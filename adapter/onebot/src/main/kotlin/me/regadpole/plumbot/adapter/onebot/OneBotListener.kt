// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.onebot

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
        if (!onebot.context.config.isInteropGroup(event.groupId.toString())) return
        TaskProviderImpl.submitAsync {
            val message = OneBotMessageParser.parse(event.jsonMessage, event.groupId.toString()) { qq ->
                onebot.getGroupUserCard(event.groupId.toString(), qq)
            }
            BotEventDispatcher.dispatchGroupMessage(message, event.groupId.toString(), event.senderId.toString())
        }
    }

    @SubscribeBotEvent
    fun onUserMessage(event: PrivateMessageEvent) {}

    @SubscribeBotEvent
    fun onGroupMemberDecrease(event: GroupMemberDecreaseEvent) {
        if (!onebot.context.config.isInteropGroup(event.groupId.toString())) return
        // 成员缓存的失效已收敛到 BotEventDispatcher.dispatchUserDecrease（三端统一），
        // 此处不再自行失效，避免同一件事出现两个实现而再次跑偏。
        TaskProviderImpl.submitAsync {
            BotEventDispatcher.dispatchUserDecrease(event.groupId.toString(), event.userId.toString())
        }
    }

    @SubscribeBotEvent
    fun onGroupMemberIncrease(event: GroupMemberIncreaseEvent) {
        if (!onebot.context.config.isInteropGroup(event.groupId.toString())) return
        // 进群失效"不在群内"的负缓存，与退群对称，统一走中心分发点。
        TaskProviderImpl.submitAsync {
            BotEventDispatcher.dispatchUserIncrease(event.groupId.toString(), event.userId.toString())
        }
    }
}
