// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.MemberInfo
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.logRateLimited
import me.regadpole.plumbot.api.ui.ConversationKind
import me.regadpole.plumbot.api.ui.UiCapabilities
import me.regadpole.plumbot.api.ui.UiLimits
import me.regadpole.plumbot.bot.AbstractBotAdapter
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.InboundInteraction
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import me.regadpole.plumbot.bot.ui.spi.UiConversationHandle
import me.regadpole.plumbot.bot.ui.spi.UiInteractionSession
import me.regadpole.plumbot.internal.ui.BotUiCore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** 网关循环的最小接口；单测可注入 no-op，生产由 QqOfficialGateway 实现。 */
internal interface QqOfficialGatewayLoop {
    fun start(scope: CoroutineScope): Job

    fun stop()
}

internal class QqOfficialGatewayLoopImpl(
    private val gateway: QqOfficialGateway
) : QqOfficialGatewayLoop {
    override fun start(scope: CoroutineScope): Job = gateway.start(scope)

    override fun stop() = gateway.stop()
}

/**
 * QQ 官方机器人适配器。
 *
 * 能力上报刻意保守：图片、群成员查询和原生指令面板没有实现/没有开放 API，保持关闭；
 * 内联键盘按钮受平台审核控制，只有配置 `bot.qqofficial.keyboard_enabled=true` 时才上报。
 * 未上报的能力由核心 UiPlanner 降级为文本，而不是在适配器里静默丢弃。
 */
internal class QqOfficialAdapter(
    override val context: PlatformContext,
    private val config: QqOfficialConfig,
    private val messages: QqOfficialMessageApi,
    private val gatewayLoop: QqOfficialGatewayLoop,
    private val keyboardEnabled: Boolean = config.keyboardEnabled,
    private val passiveWindow: QqOfficialPassiveWindow = QqOfficialPassiveWindow(),
    private val proactiveGuard: QqOfficialProactiveGuard = QqOfficialProactiveGuard(config)
) : AbstractBotAdapter() {

    override val metadata: BotAdapterMetadata = QqOfficialFactory.metadata

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var gatewayScope: CoroutineScope? = null

    override fun doStart() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        gatewayScope = scope
        try {
            gatewayLoop.start(scope)
        } catch (t: Throwable) {
            markFailed("QQ 网关启动失败：" + (t.message ?: t.javaClass.simpleName))
            throw t
        }
    }

    override fun doShutdown() {
        gatewayLoop.stop()
        gatewayScope?.cancel()
        gatewayScope = null
        passiveWindow.clear()
        ioScope.cancel()
    }

    override fun preloadGroupCaches() = Unit

    override fun fetchMember(groupId: String, userId: String): CompletableFuture<MemberInfo?> =
        CompletableFuture.completedFuture(null)

    override fun loadGroupName(groupId: String): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        if (!ioScope.isActive) {
            future.complete(groupId)
            return future
        }
        ioScope.launch {
            val name = try {
                val info = messages.groupInfo(groupId)
                info?.let { QqOfficialJson.stringOrNull(it, "group_name") ?: QqOfficialJson.stringOrNull(it, "groupName") }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                null
            }
            future.complete(name?.takeIf { it.isNotBlank() } ?: groupId)
        }
        return future
    }

    internal fun groupNameFuture(groupId: String): CompletableFuture<String> = loadGroupName(groupId)

    private fun leaseTarget(conversationId: String, maxReplies: Int): QqOfficialReplyTarget? {
        val lease = passiveWindow.acquire(conversationId, maxReplies) ?: return null
        return QqOfficialReplyTarget.PassiveMessage(lease.messageId, lease.seq)
    }

    override fun sendGroupMsg(targetId: String, message: String) {
        if (message.isBlank()) return
        val body = QqOfficialOutbound.buildText(message, leaseTarget(targetId, QqOfficialPassiveWindow.GROUP_MAX_REPLIES) ?: QqOfficialReplyTarget.Active)
        ioScope.launch { sendLogged("群消息", "group:" + targetId) { messages.sendGroup(targetId, body) } }
    }

    override fun sendUserMsg(targetId: String, message: String) {
        if (message.isBlank()) return
        val body = QqOfficialOutbound.buildText(message, leaseTarget(targetId, QqOfficialPassiveWindow.C2C_MAX_REPLIES) ?: QqOfficialReplyTarget.Active)
        ioScope.launch { sendLogged("单聊消息", "user:" + targetId) { messages.sendC2C(targetId, body) } }
    }

    override fun sendGroupMsgAt(targetId: String, userId: String, message: String) {
        val content = "<qqbot-at-user id=\"" + escapeMarkdownAttribute(userId) + "\" /> " + message
        val body = QqOfficialOutbound.buildMarkdown(content, leaseTarget(targetId, QqOfficialPassiveWindow.GROUP_MAX_REPLIES) ?: QqOfficialReplyTarget.Active)
        ioScope.launch { sendLogged("群 @ 消息", "group:" + targetId) { messages.sendGroup(targetId, body) } }
    }

    override fun sendGroupMsgAtAll(targetId: String, message: String) {
        if (message.isBlank()) return
        val denied = proactiveGuard.checkAtAll(targetId)
        if (denied != null) {
            context.log(LogLevel.WARN, "[QQ] @全体被本地治理拦截：" + denied.description)
            return
        }
        val body = QqOfficialOutbound.buildMarkdown(
            "<qqbot-at-everyone /> " + message,
            leaseTarget(targetId, QqOfficialPassiveWindow.GROUP_MAX_REPLIES) ?: QqOfficialReplyTarget.Active
        )
        ioScope.launch { sendLogged("群 @全体消息", "group:" + targetId) { messages.sendGroup(targetId, body) } }
    }

    override fun capabilities(target: UiConversationHandle): UiCapabilities = reportedCapabilities()

    internal fun reportedCapabilities(): UiCapabilities = UiCapabilities(
        title = true,
        text = true,
        fields = true,
        images = false,
        divider = true,
        linkButtons = keyboardEnabled,
        submitButtons = keyboardEnabled,
        runCommandButtons = keyboardEnabled,
        limits = UiLimits()
    )

    override suspend fun send(target: UiConversationHandle, message: PlannedMessage): AdapterSendResult =
        sendTo(target.kind, target.rawId, message)

    internal suspend fun sendTo(kind: ConversationKind, rawId: String, message: PlannedMessage): AdapterSendResult {
        val limit = if (kind == ConversationKind.GROUP) QqOfficialPassiveWindow.GROUP_MAX_REPLIES else QqOfficialPassiveWindow.C2C_MAX_REPLIES
        val body = QqOfficialOutbound.build(
            message,
            leaseTarget(rawId, limit) ?: QqOfficialReplyTarget.Active,
            keyboardEnabled
        )
        try {
            val response = when (kind) {
                ConversationKind.GROUP -> messages.sendGroup(rawId, body)
                ConversationKind.DIRECT -> messages.sendC2C(rawId, body)
                ConversationKind.CHANNEL -> throw BotMessageSendException("QQ 官方适配器不支持频道会话")
            }
            return AdapterSendResult(
                accepted = true,
                rawMessageId = response?.let { QqOfficialJson.stringOrNull(it, "id") }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: BotMessageSendException) {
            throw e
        } catch (e: Throwable) {
            throw BotMessageSendException("QQ 消息发送失败：" + (e.message ?: e.javaClass.simpleName), e)
        }
    }

    internal fun onGatewayState(state: QqOfficialGatewayState) {
        when (state) {
            QqOfficialGatewayState.CONNECTING -> Unit
            QqOfficialGatewayState.ONLINE -> {
                markOnline()
                BotUiCore.syncNativeCommands(this)
            }
            is QqOfficialGatewayState.RETRYING -> markRetrying(state.reason)
            is QqOfficialGatewayState.FAILED -> markFailed(state.reason)
            QqOfficialGatewayState.STOPPED -> Unit
        }
    }

    internal fun onGatewayEvent(event: QqOfficialGatewayEvent) {
        if (!ioScope.isActive) return
        ioScope.launch { dispatchGatewayEvent(event) }
    }

    private suspend fun dispatchGatewayEvent(event: QqOfficialGatewayEvent) {
        try {
            when (event.type) {
                "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" -> handleGroupMessage(event)
                "C2C_MESSAGE_CREATE" -> handleC2CMessage(event)
                "INTERACTION_CREATE" -> handleInteraction(event)
                "GROUP_MEMBER_ADD" -> dispatchMember(event, increase = true)
                "GROUP_MEMBER_REMOVE" -> dispatchMember(event, increase = false)
                else -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            context.log(LogLevel.WARN, "[QQ] 事件处理失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun handleGroupMessage(event: QqOfficialGatewayEvent) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val author = data.getAsJsonObject("author") ?: return
        val memberOpenid = QqOfficialJson.stringOrNull(author, "member_openid")
            ?: QqOfficialJson.stringOrNull(author, "id")
            ?: return
        val messageId = QqOfficialJson.stringOrNull(data, "id")
        if (!messageId.isNullOrBlank()) passiveWindow.remember(groupOpenid, messageId)
        val content = QqOfficialJson.stringOrNull(data, "content").orEmpty()
        if (content.isBlank()) return
        // QQ 可能重复推送同一 msg_id；把平台 id 交给核心，文本指令才能按稳定 eventId 去重。
        BotEventDispatcher.dispatchGroupMessage(content, groupOpenid, memberOpenid, messageId)
    }

    private fun handleC2CMessage(event: QqOfficialGatewayEvent) {
        val data = event.data
        val author = data.getAsJsonObject("author") ?: return
        val userOpenid = QqOfficialJson.stringOrNull(author, "user_openid")
            ?: QqOfficialJson.stringOrNull(author, "id")
            ?: return
        val messageId = QqOfficialJson.stringOrNull(data, "id")
        if (!messageId.isNullOrBlank()) passiveWindow.remember(userOpenid, messageId)
    }

    private fun handleInteraction(event: QqOfficialGatewayEvent) {
        val data = event.data
        val interactionId = QqOfficialJson.stringOrNull(data, "id") ?: return
        val type = QqOfficialJson.longOrNull(data, "type")
        if (type != 11L && type != 12L) return
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid")
        val userOpenid = QqOfficialJson.stringOrNull(data, "user_openid")
        val kind: ConversationKind
        val rawConversationId: String
        if (!groupOpenid.isNullOrBlank()) {
            kind = ConversationKind.GROUP
            rawConversationId = groupOpenid
        } else if (!userOpenid.isNullOrBlank()) {
            kind = ConversationKind.DIRECT
            rawConversationId = userOpenid
        } else {
            return
        }
        val actor = QqOfficialJson.stringOrNull(data, "group_member_openid") ?: userOpenid ?: return
        val eventId = event.eventId?.takeIf { it.isNotBlank() }
            ?: ("INTERACTION_CREATE:" + interactionId)
        val session = QqOfficialInteractionSession(
            messages = messages,
            interactionId = interactionId,
            kind = kind,
            rawConversationId = rawConversationId,
            eventId = eventId,
            keyboardEnabled = keyboardEnabled
        )
        BotUiCore.handleInteraction(
            this,
            InboundInteraction(
                eventId = eventId,
                eventIdStable = true,
                conversationKind = kind,
                rawConversationId = rawConversationId,
                rawActorId = actor,
                actionToken = extractActionToken(data).orEmpty(),
                rawSourceMessageId = QqOfficialJson.stringOrNull(data, "message_id"),
                session = session
            )
        )
    }

    private fun dispatchMember(event: QqOfficialGatewayEvent, increase: Boolean) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val memberOpenid = QqOfficialJson.stringOrNull(data, "member_openid")
            ?: QqOfficialJson.stringOrNull(data, "op_member_openid")
            ?: return
        if (increase) BotEventDispatcher.dispatchUserIncrease(groupOpenid, memberOpenid)
        else BotEventDispatcher.dispatchUserDecrease(groupOpenid, memberOpenid)
    }

    private fun extractActionToken(data: JsonObject): String? {
        val payload = data.getAsJsonObject("data")
        val resolved = payload?.getAsJsonObject("resolved")
        return QqOfficialJson.stringOrNull(resolved ?: JsonObject(), "button_data")
            ?: QqOfficialJson.stringOrNull(payload ?: JsonObject(), "button_data")
            ?: QqOfficialJson.stringOrNull(data, "button_data")
    }

    private suspend fun sendLogged(label: String, target: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN,
                "qqofficial",
                "send",
                target,
                "[QQ] " + label + "发送失败（" + target + "）：" + (t.message ?: t.javaClass.simpleName)
            )
        }
    }

    private fun escapeMarkdownAttribute(value: String): String =
        value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
}

/** 一次按钮交互的会话：ACK 至多一次；respond/followUp 用 event_id 发被动消息。 */
internal class QqOfficialInteractionSession(
    private val messages: QqOfficialMessageApi,
    private val interactionId: String,
    private val kind: ConversationKind,
    private val rawConversationId: String,
    private val eventId: String,
    private val keyboardEnabled: Boolean
) : UiInteractionSession {
    private val ackMutex = Mutex()
    private val acked = AtomicBoolean(false)

    override suspend fun defer() {
        val failure = ack(0)
        if (failure != null) {
            throw BotMessageSendException("QQ 交互 ACK 失败：" + (failure.message ?: failure.javaClass.simpleName), failure)
        }
    }

    override suspend fun reject() {
        ack(1)
    }

    override suspend fun respond(message: PlannedMessage): AdapterSendResult = send(message)

    override suspend fun followUp(message: PlannedMessage): AdapterSendResult = send(message)

    private suspend fun send(message: PlannedMessage): AdapterSendResult {
        ack(0)
        val body = QqOfficialOutbound.build(
            message,
            QqOfficialReplyTarget.PassiveEvent(eventId),
            keyboardEnabled
        )
        try {
            val response = when (kind) {
                ConversationKind.GROUP -> messages.sendGroup(rawConversationId, body)
                ConversationKind.DIRECT -> messages.sendC2C(rawConversationId, body)
                ConversationKind.CHANNEL -> throw BotMessageSendException("QQ 官方适配器不支持频道会话")
            }
            return AdapterSendResult(
                accepted = true,
                rawMessageId = response?.let { QqOfficialJson.stringOrNull(it, "id") }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: BotMessageSendException) {
            throw e
        } catch (t: Throwable) {
            throw BotMessageSendException("QQ 交互回复失败：" + (t.message ?: t.javaClass.simpleName), t)
        }
    }

    private suspend fun ack(code: Int): Throwable? = ackMutex.withLock {
        if (!acked.compareAndSet(false, true)) return@withLock null
        try {
            messages.ackInteraction(interactionId, code)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            t
        }
    }
}
