// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.api.ListenerHandle
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.event.GroupMemberDecreaseEvent
import me.regadpole.plumbot.api.event.GroupMessageEvent
import me.regadpole.plumbot.api.platform.PlatformLogger
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.internal.ui.HandleKind
import me.regadpole.plumbot.internal.ui.PluginLifecycleRegistry
import java.util.concurrent.CopyOnWriteArrayList

/** bot 侧入站事件（群消息、群成员减少）的统一分发入口。 */
object BotEventDispatcher {

    private val groupMessageHandlers: MutableList<(GroupMessageEvent) -> Unit> = CopyOnWriteArrayList()
    private val memberDecreaseHandlers: MutableList<(GroupMemberDecreaseEvent) -> Unit> = CopyOnWriteArrayList()

    @Volatile
    var attachedPlugin: PlumBot? = null
        set(value) {
            field = value
            if (value != null) logger = value.platform
        }

    @Volatile
    private var logger: PlatformLogger? = null

    fun registerGroupMessageHandler(handler: (GroupMessageEvent) -> Unit): ListenerHandle {
        groupMessageHandlers.add(handler)
        return ListenerHandle {
            groupMessageHandlers.remove(handler)
        }
    }

    fun registerMemberDecreaseHandler(handler: (GroupMemberDecreaseEvent) -> Unit): ListenerHandle {
        memberDecreaseHandlers.add(handler)
        return ListenerHandle {
            memberDecreaseHandlers.remove(handler)
        }
    }

    fun bindPluginLifecycle(plugin: Plugin, handle: ListenerHandle) {
        PluginLifecycleRegistry.register(plugin, HandleKind.EVENT) { handle.close() }
    }

    fun unregisterAllFor(plugin: Plugin) {
        PluginLifecycleRegistry.onPluginDisabled(plugin, null)
    }

    fun clearAllListeners() {
        PluginLifecycleRegistry.closeHandlesOfKind(HandleKind.EVENT)
        groupMessageHandlers.clear()
        memberDecreaseHandlers.clear()
    }

    fun dispatchGroupMessage(
        messageRaw: String,
        groupId: String,
        senderId: String,
        rawMessageId: String? = null,
    ) {
        // 内置 handler 与第三方监听器互相隔离：内置 handler 抛异常（如数据库挂了）不能让事件送不到注册方，否则一次业务错误就会让所有扩展静默收不到消息。
        runCatching {
            val handler = BotProvider.getBot()?.handler
            if (handler is RawMessageIdAwareHandler) {
                handler.onGroupMessageWithId(messageRaw, groupId, senderId, rawMessageId)
            } else {
                handler?.onGroupMessage(messageRaw, groupId, senderId)
            }
        }
            .onFailure { logListenerFailure("内置 GroupMessage handler", it) }

        val event = GroupMessageEvent(
            botId = currentBotId(),
            groupId = groupId,
            userId = senderId,
            message = messageRaw,
            timestamp = System.currentTimeMillis(),
        )
        dispatchTo(groupMessageHandlers, event, "GroupMessage")
    }

    fun dispatchUserDecrease(groupId: String, userId: String) {
        val bot = BotProvider.getBot()
        // 先失效适配器的本地成员缓存，再走业务处理。所有适配器的监听器都汇聚到本方法，一处失效
        // 即可对全部生效，也不会因新增适配器而遗漏；若交给各适配器自行失效，漏掉一处就会让退群者
        // 在缓存 TTL（30 分钟）内仍被判为"仍在群内"。
        runCatching { bot?.invalidateGroupMember(groupId, userId) }
            .onFailure { logListenerFailure("成员缓存失效", it) }
        runCatching { bot?.handler?.onUserDecrease(groupId, userId) }
            .onFailure { logListenerFailure("内置 GroupMemberDecrease handler", it) }

        val event = GroupMemberDecreaseEvent(
            botId = currentBotId(),
            groupId = groupId,
            userId = userId,
            timestamp = System.currentTimeMillis(),
        )
        dispatchTo(memberDecreaseHandlers, event, "GroupMemberDecrease")
    }

    /**
     * 成员进群：失效"不在群内"的负缓存，避免新成员在缓存 TTL（30 分钟）内仍被判为不在群。
     *
     * 与 [dispatchUserDecrease] 对称，三端监听器统一汇聚到本方法。目前只做缓存失效，
     * 不派发公共事件（BotHandler / @PublicApi 事件面暂无进群需求，保持最小改动）。
     */
    fun dispatchUserIncrease(groupId: String, userId: String) {
        val bot = BotProvider.getBot()
        runCatching { bot?.invalidateGroupMember(groupId, userId) }
            .onFailure { logListenerFailure("成员缓存失效", it) }
    }

    private fun <E> dispatchTo(
        handlers: List<(E) -> Unit>,
        event: E,
        label: String,
    ) {
        for (handler in handlers) {
            try {
                handler(event)
            } catch (e: Throwable) {
                logListenerFailure(label, e)
            }
        }
    }

    private fun currentBotId(): String =
        BotProvider.getBot()?.metadata?.type ?: "unknown"

    private fun logListenerFailure(label: String, e: Throwable) {
        val plugin = attachedPlugin
        val msg = "BotEventDispatcher $label listener threw: ${e.message ?: e.javaClass.simpleName}"
        if (plugin != null) {
            plugin.log(LogLevel.WARN, msg)
        } else {
            logger?.warn(msg)
        }
    }
}
