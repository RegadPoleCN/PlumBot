// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bukkit.listener

import me.dreamvoid.miraimc.bukkit.event.group.member.MiraiMemberJoinEvent
import me.dreamvoid.miraimc.bukkit.event.group.member.MiraiMemberLeaveEvent
import me.dreamvoid.miraimc.bukkit.event.message.passive.MiraiGroupMessageEvent
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.adapter.miraimc.MiraiCodeParser
import me.regadpole.plumbot.adapter.miraimc.MiraiGroupRouter
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.config.isInteropGroup
import me.regadpole.plumbot.bot.BotEventDispatcher
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener

class MiraiMCListener(private val plugin: PlumBot): Listener {
    @EventHandler
    fun onGroupMessage(event: MiraiGroupMessageEvent) {
        val groupId = MiraiGroupRouter.route(event.groupID) { plugin.config.isInteropGroup(it) } ?: return

        val rawMessage = event.message
        val senderId = BotIds.normalize(event.senderID.toString()) ?: return
        plugin.platform.scheduler.runAsync {
            val bot = BotProvider.getBot()
            val parsedMessage = MiraiCodeParser.parse(rawMessage) { targetQq ->
                bot?.getGroupUserCard(groupId, targetQq) ?: targetQq
            }
            BotEventDispatcher.dispatchGroupMessage(parsedMessage, groupId, senderId)
        }
    }

    @EventHandler
    fun onGroupDecrease(event: MiraiMemberLeaveEvent) {
        val groupId = MiraiGroupRouter.route(event.groupID) { plugin.config.isInteropGroup(it) } ?: return
        val targetId = BotIds.normalize(event.targetID.toString()) ?: return
        plugin.platform.scheduler.runAsync {
            BotEventDispatcher.dispatchUserDecrease(groupId, targetId)
        }
    }

    @EventHandler
    fun onGroupIncrease(event: MiraiMemberJoinEvent) {
        val groupId = MiraiGroupRouter.route(event.groupID) { plugin.config.isInteropGroup(it) } ?: return
        val memberId = BotIds.normalize(event.newMemberID.toString()) ?: return
        // 进群失效"不在群内"的负缓存，与退群对称，统一走中心分发点。
        plugin.platform.scheduler.runAsync {
            BotEventDispatcher.dispatchUserIncrease(groupId, memberId)
        }
    }
}
