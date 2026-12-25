// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.api.bot.BotCapability
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.bot.requireCapability

/**
 * 命令回复的最小出口。旧 builtin 路径注入 [LegacyReplySink]，新目录路径由 BotUi 运行时的
 * CommandInvocation 回复实现接管；两套 owner 共用同一批业务服务与消息构造逻辑。
 */
interface ReplySink {
    fun requireCapability(capability: BotCapability)
    fun hasCapability(capability: BotCapability): Boolean
    val adapterType: String
    fun sendGroupText(groupId: String, message: String, asImage: Boolean)
    fun sendGroupImage(groupId: String, png: ByteArray): Boolean
}

/** 旧 lane：完全保持原 IBot 发送原语与异常语义，不经过 UiMessage。 */
internal class LegacyReplySink(private val bot: IBot) : ReplySink {
    override fun requireCapability(capability: BotCapability) = bot.requireCapability(capability)
    override fun hasCapability(capability: BotCapability): Boolean = capability in bot.metadata.capabilities
    override val adapterType: String get() = bot.metadata.type
    override fun sendGroupText(groupId: String, message: String, asImage: Boolean) {
        bot.sendMsg(true, groupId, message, asImage)
    }
    override fun sendGroupImage(groupId: String, png: ByteArray): Boolean = bot.sendGroupImage(groupId, png)
}
