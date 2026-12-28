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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotCapability
import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.bot.MemberInfo
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.logRateLimited
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.config.getGroups
import me.regadpole.plumbot.bot.AbstractBotAdapter
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.InboundInteraction
import me.regadpole.plumbot.bot.ui.spi.NativeCommandSurface
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import me.regadpole.plumbot.bot.ui.spi.UiConversationHandle
import me.regadpole.plumbot.bot.ui.spi.UiInteractionSession
import me.regadpole.plumbot.internal.ui.BotUiCore
import me.regadpole.plumbot.listener.DefaultBotHandler
import java.io.File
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
 * 能力上报按配置开关动态决定：images_enabled 控制图片，member_query_enabled 控制群成员查询，
 * native_panels_enabled / c2c_menu_enabled 启用 QQ 原生指令面；这些平台受控开关默认关闭。
 * 内联键盘按钮受平台审核控制，只有配置 `bot.qqofficial.keyboard_enabled=true` 时才上报。
 * 未上报的能力由核心 UiPlanner 降级为文本，而不是在适配器里静默丢弃。
 */
internal class QqOfficialAdapter(
    override val context: PlatformContext,
    private val config: QqOfficialConfig,
    private val messages: QqOfficialMessageApi,
    private val gatewayLoop: QqOfficialGatewayLoop,
    private val keyboardEnabled: Boolean = config.keyboardEnabled,
    internal val passiveWindow: QqOfficialPassiveWindow = QqOfficialPassiveWindow(),
    internal val proactiveGuard: QqOfficialProactiveGuard = QqOfficialProactiveGuard(config),
    internal val groupState: QqOfficialGroupStateStore = QqOfficialGroupStateStore(),
    private val sender: QqOfficialSender = QqOfficialSender(
        config = config,
        messages = messages,
        passiveWindow = passiveWindow,
        proactiveGuard = proactiveGuard,
        keyboardEnabled = keyboardEnabled,
        onWarning = { message -> context.logRateLimited(LogLevel.WARN, "qqofficial", "send-warning", "adapter", message) },
        groupMaxReplies = { group -> groupState.snapshot(group)?.maxPassiveReplies ?: QqOfficialPassiveWindow.GROUP_MAX_REPLIES }
    )
) : AbstractBotAdapter() {

    override val metadata: BotAdapterMetadata
        get() {
            val caps = QqOfficialFactory.metadata.capabilities.toMutableSet()
            if (config.imagesEnabled) caps += BotCapability.IMAGE_SEND
            if (config.memberQueryEnabled) {
                caps += BotCapability.GROUP_MEMBER_QUERY
                caps += BotCapability.GROUP_MEMBER_CHECK
            }
            return QqOfficialFactory.metadata.copy(capabilities = caps)
        }

    override val nativeCommands: NativeCommandSurface? get() = nativeSurface

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nativeSurface: QqOfficialNativeSurface? =
        if (config.nativePanelsEnabled || config.c2cMenuEnabled) {
            QqOfficialNativeSurface(
                config = config,
                messages = messages,
                scope = ioScope,
                onWarning = { message ->
                    context.logRateLimited(
                        LogLevel.WARN, "qqofficial", "native-surface", "native-surface", "[QQ] " + message
                    )
                },
                onDebug = { message -> context.log(LogLevel.DEBUG, "[QQ] " + message) }
            )
        } else {
            null
        }
    private val isPreloaded = AtomicBoolean(false)
    internal val eventDeduper = QqOfficialEventDeduper(
        ttlMillis = config.eventDedupeTtlMs,
        maxEntries = config.eventDedupeMaxEntries
    )
    internal val quickMenuCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var gatewayScope: CoroutineScope? = null

    /** 与 Milky 相同：事件通道异步建立，基类 start() 的同步 preload 会太早；改由首次 ONLINE 触发。 */
    override fun start(): IBot {
        transitionTo(BotState.CONNECTING)
        resetLoadAnnouncement()
        handler = DefaultBotHandler(context, this)
        try {
            doStart()
        } catch (t: Throwable) {
            transitionTo(
                BotState.FAILED,
                "启动失败：" + t.javaClass.simpleName + "\n" + t.stackTraceToString()
            )
            throw t
        }
        return this
    }

    override fun doStart() {
        isPreloaded.set(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        gatewayScope = scope
        try {
            gatewayLoop.start(scope)
        } catch (t: Throwable) {
            markFailed("QQ 网关启动失败：" + t.javaClass.simpleName)
            throw t
        }
    }

    override fun doShutdown() {
        gatewayLoop.stop()
        gatewayScope?.cancel()
        gatewayScope = null
        passiveWindow.clear()
        groupState.clear()
        eventDeduper.clear()
        quickMenuCounts.clear()
        isPreloaded.set(false)
        ioScope.cancel()
    }

    override fun preloadGroupCaches() {
        if (!config.botStateEnabled && !config.memberQueryEnabled && !config.groupInfoEnabled) return
        if (!isPreloaded.compareAndSet(false, true)) return
        val groups = try {
            context.config.getGroups()
        } catch (t: Throwable) {
            context.log(LogLevel.DEBUG, "[QQ] 群缓存预热取群列表失败：" + t.javaClass.simpleName)
            return
        }
        if (groups.isEmpty()) return
        ioScope.launch {
            for (groupOpenid in groups) {
                if (config.botStateEnabled) refreshBotState(groupOpenid)
                if (config.memberQueryEnabled) preloadGroupMembers(groupOpenid)
                if (config.groupInfoEnabled) {
                    try {
                        getGroupName(groupOpenid)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        context.log(LogLevel.DEBUG, "[QQ] 群名预热失败：group=" + groupOpenid + " " + describeStateError(t))
                    }
                }
            }
        }
    }

    private suspend fun refreshBotState(groupOpenid: String) {
        try {
            val data = messages.botState(groupOpenid) ?: return
            val state = parseQqOfficialGroupBotState(data)
            groupState.put(groupOpenid, state)
            if (state.allowProactiveMsg != null) proactiveGuard.setGroupAllowed(groupOpenid, state.allowProactiveMsg)
            proactiveGuard.updateGroupFromBotState(groupOpenid, state.memberRole, state.allowsAtAll)
        } catch (e: CancellationException) {
            throw e
        } catch (e: QqOfficialApiException) {
            val detail = "[QQ] bot_state 获取失败：group=" + groupOpenid + " " + describeStateError(e)
            if (e.error.code == 11253) {
                context.logRateLimited(LogLevel.WARN, "qqofficial", "bot-state-11253", "bot-state", detail)
            } else {
                context.log(LogLevel.DEBUG, detail)
            }
        } catch (t: Throwable) {
            context.log(LogLevel.DEBUG, "[QQ] bot_state 获取失败：group=" + groupOpenid + " " + describeStateError(t))
        }
    }

    private suspend fun preloadGroupMembers(groupOpenid: String) {
        var cursor: String? = null
        var pages = 0
        while (pages < config.memberPreloadMaxPages) {
            val page = try {
                messages.listMembers(groupOpenid, cursor, 30)
            } catch (e: CancellationException) {
                throw e
            } catch (e: QqOfficialApiException) {
                if (e.error.code == 40103002) {
                    context.logRateLimited(
                        LogLevel.DEBUG, "qqofficial", "member-preload-40103002", "member-preload",
                        "[QQ] 成员列表限流：group=" + groupOpenid + " " + describeStateError(e)
                    )
                } else {
                    context.log(LogLevel.DEBUG, "[QQ] 成员列表预热失败：group=" + groupOpenid + " " + describeStateError(e))
                }
                return
            } catch (t: Throwable) {
                context.log(LogLevel.DEBUG, "[QQ] 成员列表预热失败：group=" + groupOpenid + " " + describeStateError(t))
                return
            }
            if (page == null) return
            val members = page.getAsJsonArray("members") ?: return
            for (element in members) {
                val item = element as? JsonObject ?: continue
                val memberOpenid = QqOfficialJson.stringOrNull(item, "member_openid") ?: continue
                val username = QqOfficialJson.stringOrNull(item, "username")?.takeIf { it.isNotBlank() } ?: memberOpenid
                primeGroupMember(
                    groupOpenid,
                    MemberInfo(
                        userId = memberOpenid,
                        name = username,
                        card = username,
                        role = QqOfficialJson.stringOrNull(item, "member_role") ?: "member"
                    )
                )
            }
            pages++
            val next = QqOfficialJson.stringOrNull(page, "next_cursor")
            if (next.isNullOrBlank() || next == cursor) break
            cursor = next
        }
    }

    private fun describeStateError(t: Throwable): String = when (t) {
        is QqOfficialApiException -> "httpStatus=" + t.error.statusCode + ", errCode=" + (t.error.code ?: "-") +
            ", traceId=" + (t.error.traceId ?: "-") + ", disposition=" + t.error.disposition
        is QqOfficialTransportException -> "transport=" + t.javaClass.simpleName
        else -> "error=" + t.javaClass.simpleName
    }

    override fun fetchMember(groupId: String, userId: String): CompletableFuture<MemberInfo?> {
        val future = CompletableFuture<MemberInfo?>()
        if (!config.memberQueryEnabled || !ioScope.isActive) {
            future.complete(null)
            return future
        }
        ioScope.launch {
            val member = try {
                val data = messages.getMember(groupId, userId)
                if (data == null) null else {
                    val memberOpenid = QqOfficialJson.stringOrNull(data, "member_openid") ?: userId
                    val username = QqOfficialJson.stringOrNull(data, "username")?.takeIf { it.isNotBlank() } ?: memberOpenid
                    MemberInfo(
                        userId = memberOpenid,
                        name = username,
                        card = username,
                        role = QqOfficialJson.stringOrNull(data, "member_role") ?: "member"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: QqOfficialApiException) {
                if (e.error.code == 40103002) {
                    context.logRateLimited(
                        LogLevel.DEBUG, "qqofficial", "member-query-40103002", "member-query",
                        "[QQ] 成员查询限流：group=" + groupId + " " + describeStateError(e)
                    )
                } else {
                    context.log(LogLevel.DEBUG, "[QQ] 成员查询失败：group=" + groupId + " " + describeStateError(e))
                }
                null
            } catch (t: Throwable) {
                context.log(LogLevel.DEBUG, "[QQ] 成员查询失败：group=" + groupId + " " + describeStateError(t))
                null
            }
            future.complete(member)
        }
        return future
    }

    override fun loadGroupName(groupId: String): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        if (!config.groupInfoEnabled || !ioScope.isActive) {
            future.complete(groupId)
            return future
        }
        ioScope.launch {
            val name = try {
                val info = messages.groupInfo(groupId)
                info?.let { QqOfficialJson.stringOrNull(it, "group_name") ?: QqOfficialJson.stringOrNull(it, "groupName") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: QqOfficialApiException) {
                val detail = "[QQ] 群信息获取失败：group=" + groupId + " " + describeStateError(e)
                if (e.error.code == 11253) {
                    context.logRateLimited(LogLevel.WARN, "qqofficial", "group-info-11253", "group-info", detail)
                } else {
                    context.log(LogLevel.DEBUG, detail)
                }
                null
            } catch (t: Throwable) {
                context.log(LogLevel.DEBUG, "[QQ] 群信息获取失败：group=" + groupId + " " + describeStateError(t))
                null
            }
            future.complete(name?.takeIf { it.isNotBlank() } ?: groupId)
        }
        return future
    }

    internal fun groupNameFuture(groupId: String): CompletableFuture<String> = loadGroupName(groupId)
    internal fun fetchMemberFuture(groupId: String, userId: String): CompletableFuture<MemberInfo?> =
        fetchMember(groupId, userId)

    override fun sendGroupMsg(targetId: String, message: String) {
        if (message.isBlank()) return
        ioScope.launch { sendLogged("群消息", "group:" + targetId) { sender.sendText(ConversationKind.GROUP, targetId, message) } }
    }

    override fun sendUserMsg(targetId: String, message: String) {
        if (message.isBlank()) return
        ioScope.launch { sendLogged("单聊消息", "user:" + targetId) { sender.sendText(ConversationKind.DIRECT, targetId, message) } }
    }

    override fun sendGroupMsgAt(targetId: String, userId: String, message: String) {
        val content = "<qqbot-at-user id=\"" + escapeMarkdownAttribute(userId) + "\" /> " + message
        ioScope.launch { sendLogged("群 @ 消息", "group:" + targetId) { sender.sendMarkdown(ConversationKind.GROUP, targetId, content) } }
    }

    override fun sendGroupMsgAtAll(targetId: String, message: String) {
        if (message.isBlank()) return
        val denied = proactiveGuard.checkAtAll(targetId)
        if (denied != null) {
            context.log(LogLevel.WARN, "[QQ] @全体被本地治理拦截：" + denied.description)
            return
        }
        ioScope.launch { sendLogged("群 @全体消息", "group:" + targetId) { sender.sendMarkdown(ConversationKind.GROUP, targetId, "<qqbot-at-everyone /> " + message) } }
    }

    override fun capabilities(target: UiConversationHandle): UiCapabilities = reportedCapabilities()

    internal fun reportedCapabilities(): UiCapabilities {
        val baseLimits = UiLimits().copy(maxButtonLabelLength = 10)
        val limits = if (config.imagesEnabled) baseLimits.copy(maxImageBytes = config.imageMaxBytes.toLong()) else baseLimits
        return UiCapabilities(
            title = true,
            text = true,
            fields = true,
            images = config.imagesEnabled,
            divider = true,
            linkButtons = keyboardEnabled,
            submitButtons = keyboardEnabled,
            runCommandButtons = keyboardEnabled,
            limits = limits
        )
    }

    override suspend fun send(target: UiConversationHandle, message: PlannedMessage): AdapterSendResult =
        sendTo(target.kind, target.rawId, message)

    internal suspend fun sendTo(kind: ConversationKind, rawId: String, message: PlannedMessage): AdapterSendResult =
        sender.sendPlanned(kind, rawId, message)

    override fun sendGroupImage(targetId: String, imageFile: File): Boolean =
        sendLegacyImage(ConversationKind.GROUP, targetId, AdapterImage.LocalFile(imageFile))

    override fun sendGroupImage(targetId: String, imageBytes: ByteArray): Boolean =
        sendLegacyImage(ConversationKind.GROUP, targetId, AdapterImage.Bytes(imageBytes))

    override fun sendUserImage(targetId: String, imageFile: File): Boolean =
        sendLegacyImage(ConversationKind.DIRECT, targetId, AdapterImage.LocalFile(imageFile))

    override fun sendUserImage(targetId: String, imageBytes: ByteArray): Boolean =
        sendLegacyImage(ConversationKind.DIRECT, targetId, AdapterImage.Bytes(imageBytes))

    private fun sendLegacyImage(kind: ConversationKind, targetId: String, image: AdapterImage): Boolean {
        if (!config.imagesEnabled) return false
        return try {
            runBlocking(Dispatchers.IO) { sender.sendImage(kind, targetId, image).accepted }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BotMessageSendException) {
            false
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN,
                "qqofficial",
                "send-image",
                targetId,
                "[QQ] 图片发送异常（" + targetId + "）：" + t.javaClass.simpleName
            )
            true
        }
    }

    override fun onDetached() {
        passiveWindow.clear()
        proactiveGuard.clear()
        groupState.clear()
        eventDeduper.clear()
        quickMenuCounts.clear()
    }

    internal fun onGatewayState(state: QqOfficialGatewayState) {
        when (state) {
            QqOfficialGatewayState.CONNECTING -> Unit
            QqOfficialGatewayState.ONLINE -> {
                markOnline()
                BotUiCore.syncNativeCommands(this)
                preloadGroupCaches()
            }
            is QqOfficialGatewayState.RETRYING -> {
                isPreloaded.set(false)
                markRetrying(state.reason)
            }
            is QqOfficialGatewayState.FAILED -> markFailed(state.reason)
            QqOfficialGatewayState.STOPPED -> Unit
        }
    }

    internal fun onGatewayEvent(event: QqOfficialGatewayEvent) {
        if (!ioScope.isActive) return
        ioScope.launch { dispatchGatewayEvent(event) }
    }

    private fun scheduleBotStateRefresh(groupOpenid: String) {
        if (!config.botStateEnabled || !ioScope.isActive) return
        // 群状态变更事件先使旧缓存失效，再异步重拉；拉取失败时按保守默认处理。
        groupState.invalidate(groupOpenid)
        ioScope.launch { refreshBotState(groupOpenid) }
    }

    private suspend fun dispatchGatewayEvent(event: QqOfficialGatewayEvent) {
        try {
            when (event.type) {
                "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" -> handleGroupMessage(event)
                "C2C_MESSAGE_CREATE" -> handleC2CMessage(event)
                "INTERACTION_CREATE" -> handleInteraction(event)
                "GROUP_MEMBER_ADD" -> dispatchMember(event, increase = true)
                "GROUP_MEMBER_REMOVE" -> dispatchMember(event, increase = false)
                "GROUP_JOIN_REQUEST" -> handleJoinRequest(event)
                "GROUP_ADD_ROBOT" -> handleGroupAddRobot(event)
                "GROUP_DEL_ROBOT" -> handleGroupDelRobot(event)
                "GROUP_BOT_RECV_SCOPE_CHANGE" -> handleRecvScopeChange(event)
                "GROUP_BOT_PROACTIVE_MSG_CHANGE" -> handleProactiveMsgChange(event)
                "GROUP_MEMBER_ROLE_CHANGE" -> handleMemberRoleChange(event)
                "GROUP_BOT_PERMISSION_CHANGE" -> handleBotPermissionChange(event)
                "C2C_MSG_RECEIVE" -> handleC2CAllowedChange(event, allowed = true)
                "C2C_MSG_REJECT" -> handleC2CAllowedChange(event, allowed = false)
                "FRIEND_ADD" -> handleFriendChange(event, added = true)
                "FRIEND_DEL" -> handleFriendChange(event, added = false)
                "GROUP_MSG_RECEIVE", "GROUP_MSG_REJECT" -> Unit
                else -> context.log(LogLevel.DEBUG, "[QQ] 忽略事件：" + event.type)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            context.log(LogLevel.WARN, "[QQ] 事件处理失败：" + t.javaClass.simpleName)
        }
    }

    private fun handleGroupMessage(event: QqOfficialGatewayEvent) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val author = data.getAsJsonObject("author") ?: return
        if (QqOfficialJson.booleanOrNull(author, "bot") == true) return
        val memberOpenid = QqOfficialJson.stringOrNull(author, "member_openid")
            ?: QqOfficialJson.stringOrNull(author, "id")
            ?: return
        val messageId = QqOfficialJson.stringOrNull(data, "id")
        val messageType = QqOfficialJson.longOrNull(data, "message_type")
        if (messageType != null && messageType != 0L) {
            if (!messageId.isNullOrBlank()) passiveWindow.remember(groupOpenid, messageId)
            return
        }
        if (!messageId.isNullOrBlank()) {
            if (!eventDeduper.claim("group-msg:" + messageId)) return
            passiveWindow.remember(groupOpenid, messageId)
        }
        val content = QqOfficialJson.stringOrNull(data, "content").orEmpty()
        val cleaned = QQ_MENTION_PLACEHOLDER.replace(content, "").trim()
        if (cleaned.isBlank()) return
        BotEventDispatcher.dispatchGroupMessage(cleaned, groupOpenid, memberOpenid, messageId)
    }

    private fun handleC2CMessage(event: QqOfficialGatewayEvent) {
        val data = event.data
        val author = data.getAsJsonObject("author") ?: return
        if (QqOfficialJson.booleanOrNull(author, "bot") == true) return
        val userOpenid = QqOfficialJson.stringOrNull(author, "user_openid")
            ?: QqOfficialJson.stringOrNull(author, "id")
            ?: return
        val messageId = QqOfficialJson.stringOrNull(data, "id")
        if (!messageId.isNullOrBlank()) passiveWindow.remember(userOpenid, messageId)
        val content = QqOfficialJson.stringOrNull(data, "content").orEmpty()
        if (config.c2cCommandsEnabled && content.isNotBlank()) {
            BotUiCore.handleTextMessage(this, userOpenid, userOpenid, messageId, content, ConversationKind.DIRECT)
        }
    }

    private suspend fun handleInteraction(event: QqOfficialGatewayEvent) {
        val data = event.data
        val interactionId = QqOfficialJson.stringOrNull(data, "id") ?: return
        val payload = data.getAsJsonObject("data")
        val type = QqOfficialJson.longOrNull(data, "type")
            ?: payload?.let { QqOfficialJson.longOrNull(it, "type") }
            ?: return
        when (type) {
            11L -> handleButtonInteraction(event, data, interactionId)
            12L -> handleQuickMenuInteraction(data, interactionId)
            in 13L..19L -> context.log(LogLevel.DEBUG, "[QQ] 忽略交互回调：type=" + type)
            else -> context.log(LogLevel.DEBUG, "[QQ] 忽略交互回调：type=" + type)
        }
    }

    private suspend fun handleButtonInteraction(
        event: QqOfficialGatewayEvent,
        data: JsonObject,
        interactionId: String
    ) {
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
        // Reserve only a callback that BotUi can accept. Slack/ignore, unattached or closed
        // runtimes, and malformed targets must not poison platform redelivery for the TTL.
        if (!BotUiCore.canDispatchInteraction(this)) {
            context.log(LogLevel.DEBUG, "[QQ] 交互回调无可用 BotUi 运行时：" + interactionId)
            return
        }
        val dedupeKey = "interaction:" + interactionId
        if (!eventDeduper.claim(dedupeKey)) return
        val session = QqOfficialInteractionSession(
            messages = messages,
            interactionId = interactionId,
            kind = kind,
            rawConversationId = rawConversationId,
            eventId = eventId,
            keyboardEnabled = keyboardEnabled,
            sender = sender
        )
        val scheduled = BotUiCore.handleInteraction(
            this,
            InboundInteraction(
                eventId = eventId,
                eventIdStable = true,
                conversationKind = kind,
                rawConversationId = rawConversationId,
                rawActorId = actor,
                actionToken = extractActionToken(data).orEmpty(),
                rawSourceMessageId = extractSourceMessageId(data),
                session = session
            )
        )
        if (!scheduled) eventDeduper.release(dedupeKey)
    }

    private suspend fun handleQuickMenuInteraction(data: JsonObject, interactionId: String) {
        val dedupeKey = "interaction:" + interactionId
        if (!eventDeduper.claim(dedupeKey)) return
        try {
            messages.ackInteraction(interactionId, 0)
        } catch (e: CancellationException) {
            eventDeduper.release(dedupeKey)
            throw e
        } catch (t: Throwable) {
            eventDeduper.release(dedupeKey)
            context.log(LogLevel.DEBUG, "[QQ] 单聊快捷菜单 ACK 失败：" + t.javaClass.simpleName)
            return
        }
        val userOpenid = QqOfficialJson.stringOrNull(data, "user_openid") ?: "unknown"
        val count = quickMenuCounts.merge(userOpenid, 1) { old, _ -> old + 1 } ?: 1
        context.log(LogLevel.DEBUG, "[QQ] 单聊快捷菜单回调：user=" + userOpenid + " count=" + count)
    }

    private fun dispatchMember(event: QqOfficialGatewayEvent, increase: Boolean) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val memberOpenid = QqOfficialJson.stringOrNull(data, "member_openid")
            ?: QqOfficialJson.stringOrNull(data, "op_member_openid")
            ?: return
        val timestamp = QqOfficialJson.longOrNull(data, "timestamp")?.toString()
            ?: QqOfficialJson.stringOrNull(data, "timestamp")
            ?: event.eventId
            ?: event.receivedAtMillis.toString()
        if (!eventDeduper.claim(timestamp + ":" + groupOpenid + ":" + memberOpenid)) return
        if (increase) BotEventDispatcher.dispatchUserIncrease(groupOpenid, memberOpenid)
        else BotEventDispatcher.dispatchUserDecrease(groupOpenid, memberOpenid)
    }

    private fun handleJoinRequest(event: QqOfficialGatewayEvent) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val source = QqOfficialJson.stringOrNull(data, "apply_source") ?: "unknown"
        val hasRiskTips = !QqOfficialJson.stringOrNull(data, "risk_tips").isNullOrBlank()
        context.log(
            LogLevel.INFO,
            "[QQ] 入群申请：group=" + groupOpenid + " source=" + source + " hasRiskTips=" + hasRiskTips
        )
    }

    private fun handleGroupAddRobot(event: QqOfficialGatewayEvent) {
        val groupOpenid = QqOfficialJson.stringOrNull(event.data, "group_openid") ?: return
        context.log(LogLevel.INFO, "[QQ] 机器人加入群：group=" + groupOpenid)
        groupState.clearGroup(groupOpenid)
        groupState.markPassiveWindowAvailable(groupOpenid)
        scheduleBotStateRefresh(groupOpenid)
    }

    private fun handleGroupDelRobot(event: QqOfficialGatewayEvent) {
        val groupOpenid = QqOfficialJson.stringOrNull(event.data, "group_openid") ?: return
        context.log(LogLevel.INFO, "[QQ] 机器人被移出群：group=" + groupOpenid)
        passiveWindow.clearConversation(groupOpenid)
        groupState.clearGroup(groupOpenid)
        groupMemberCache.invalidate(groupOpenid)
        refreshCache(groupOpenid)
    }

    private fun handleRecvScopeChange(event: QqOfficialGatewayEvent) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val setting = QqOfficialJson.stringOrNull(data, "recv_msg_setting") ?: return
        if (setting != "all" && setting != "only_mention" && setting != "mention_and_context") {
            context.log(LogLevel.WARN, "[QQ] 未知群接收范围：" + setting)
            return
        }
        groupState.setRecvMsgSetting(groupOpenid, setting)
        scheduleBotStateRefresh(groupOpenid)
        context.log(
            LogLevel.DEBUG,
            "[QQ] 群接收范围变更：group=" + groupOpenid + " setting=" + setting +
                " previous=" + (QqOfficialJson.stringOrNull(data, "previous_recv_msg_setting") ?: "unknown")
        )
    }

    private fun handleProactiveMsgChange(event: QqOfficialGatewayEvent) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val allowed = QqOfficialJson.booleanOrNull(data, "allow_proactive_msg") ?: return
        groupState.setAllowProactive(groupOpenid, allowed)
        proactiveGuard.onGroupBotProactiveMsgChange(groupOpenid, allowed)
        scheduleBotStateRefresh(groupOpenid)
        context.log(LogLevel.DEBUG, "[QQ] 群主动消息开关变更：group=" + groupOpenid + " allowed=" + allowed)
    }

    private fun handleMemberRoleChange(event: QqOfficialGatewayEvent) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val memberOpenid = QqOfficialJson.stringOrNull(data, "member_openid") ?: return
        val role = QqOfficialJson.stringOrNull(data, "member_role") ?: return
        if (groupState.botMemberOpenid(groupOpenid) == memberOpenid) {
            groupState.setMemberRole(groupOpenid, role, parseQqOfficialAdminPermissions(data))
            val state = groupState.snapshot(groupOpenid)
            proactiveGuard.updateGroupFromBotState(groupOpenid, state?.memberRole, state?.allowsAtAll == true)
            scheduleBotStateRefresh(groupOpenid)
            context.log(LogLevel.DEBUG, "[QQ] 机器人角色变更：group=" + groupOpenid + " role=" + role)
        } else {
            invalidateGroupMember(groupOpenid, memberOpenid)
            context.log(LogLevel.DEBUG, "[QQ] 成员角色变更：group=" + groupOpenid + " member=" + memberOpenid + " role=" + role)
        }
    }

    private fun handleBotPermissionChange(event: QqOfficialGatewayEvent) {
        val data = event.data
        val groupOpenid = QqOfficialJson.stringOrNull(data, "group_openid") ?: return
        val changes = data.getAsJsonArray("changes") ?: return
        for (element in changes) {
            val change = element as? JsonObject ?: continue
            val permission = QqOfficialJson.stringOrNull(change, "permission") ?: continue
            val enabled = QqOfficialJson.booleanOrNull(change, "enabled") ?: continue
            groupState.setAdminPermission(groupOpenid, permission, enabled)
        }
        val state = groupState.snapshot(groupOpenid)
        proactiveGuard.updateGroupFromBotState(groupOpenid, state?.memberRole, state?.allowsAtAll == true)
        scheduleBotStateRefresh(groupOpenid)
        context.log(LogLevel.DEBUG, "[QQ] 机器人权限变更：group=" + groupOpenid)
    }

    private fun handleC2CAllowedChange(event: QqOfficialGatewayEvent, allowed: Boolean) {
        val openid = QqOfficialJson.stringOrNull(event.data, "openid") ?: return
        groupState.setC2CAllowed(openid, allowed)
        if (allowed) proactiveGuard.onC2CMsgReceive(openid) else proactiveGuard.onC2CMsgReject(openid)
        context.log(LogLevel.DEBUG, "[QQ] 单聊主动消息许可变更：user=" + openid + " allowed=" + allowed)
    }

    private fun handleFriendChange(event: QqOfficialGatewayEvent, added: Boolean) {
        val openid = QqOfficialJson.stringOrNull(event.data, "openid") ?: return
        if (added) groupState.addFriend(openid) else groupState.removeFriend(openid)
        context.log(LogLevel.DEBUG, "[QQ] 好友关系变更：user=" + openid + " added=" + added)
    }

    internal fun extractActionToken(data: JsonObject): String? {
        val payload = data.getAsJsonObject("data")
        val resolved = payload?.getAsJsonObject("resolved")
        return QqOfficialJson.stringOrNull(resolved ?: JsonObject(), "button_data")
            ?: QqOfficialJson.stringOrNull(payload ?: JsonObject(), "button_data")
            ?: QqOfficialJson.stringOrNull(data, "button_data")
    }

    internal fun extractSourceMessageId(data: JsonObject): String? {
        val payload = data.getAsJsonObject("data") ?: return null
        val resolved = payload.getAsJsonObject("resolved") ?: return null
        return QqOfficialJson.stringOrNull(resolved, "message_id")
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
                "[QQ] " + label + "发送失败（" + target + "）：" + t.javaClass.simpleName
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
    private val keyboardEnabled: Boolean,
    private val sender: QqOfficialSender
) : UiInteractionSession {
    private val ackMutex = Mutex()
    private val acked = AtomicBoolean(false)

    override suspend fun defer() {
        val failure = ack(0)
        if (failure != null) {
            throw BotMessageSendException("QQ 交互 ACK 失败：" + failure.javaClass.simpleName, failure)
        }
    }

    override suspend fun reject() {
        ack(1)
    }

    override suspend fun respond(message: PlannedMessage): AdapterSendResult = send(message)

    override suspend fun followUp(message: PlannedMessage): AdapterSendResult = send(message)

    private suspend fun send(message: PlannedMessage): AdapterSendResult {
        ack(0)
        return sender.sendInteraction(kind, rawConversationId, eventId, message)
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

private val QQ_MENTION_PLACEHOLDER = Regex("<@!?[A-Za-z0-9_-]+>|<@all>")
