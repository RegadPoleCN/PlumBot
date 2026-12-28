// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.api.ListenerHandle
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.PlumBotApiProvider
import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.exception.BotNotReadyException
import me.regadpole.plumbot.api.exception.UiInteractionClosedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionRegistration
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.BotUi
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandCatalog
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandInvocation
import me.regadpole.plumbot.api.bot.ui.CommandRegistration
import me.regadpole.plumbot.api.bot.ui.CommandSource
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.ConversationRef
import me.regadpole.plumbot.api.bot.ui.SendResult
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.api.bot.ui.UiInteractionEvent
import me.regadpole.plumbot.api.bot.ui.InteractionContext
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.bot.command.CommandCatalogImpl
import me.regadpole.plumbot.bot.command.CommandTextParser
import me.regadpole.plumbot.bot.command.NativeCommandProjector
import me.regadpole.plumbot.bot.ui.spi.BotUiAdapter
import me.regadpole.plumbot.bot.ui.spi.InboundInteraction
import me.regadpole.plumbot.bot.ui.spi.InboundNativeCommand
import me.regadpole.plumbot.bot.ui.spi.UiConversationHandle
import me.regadpole.plumbot.bot.ui.spi.UiInteractionSession
import me.regadpole.plumbot.config.isAdminId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val ACTION_ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,47}")

/**
 * The BotUi host runtime: plugin-generation scoped facades, command/action/subscription registries,
 * and the bridge from adapter inbound entry points to UiInteractionRuntime.
 *
 * Persistent grant rows are never deleted here: closing a registration or a generation only
 * removes in-memory registrations so old buttons fail closed until the same identity is registered again.
 */
internal class BotUiRuntime(
    private val adminCheck: (String) -> Boolean = { false },
    private val botScopeProvider: () -> String = { "fake:default" },
    private val prefixProvider: () -> String = { "/" },
    private val grantStore: GrantStore = PersistentGrantStore(),
    private val audit: UiAudit = UiAudit(),
    private val now: () -> Long = System::currentTimeMillis,
    private val contextTtlMillis: Long = 5 * 60 * 1000L,
    private val maxPayloadBytes: Int = 8192,
    private val defaultActionTtlMillis: Long = UiGrantDefaults.DEFAULT_TTL_MILLIS,
    private val maxActionTtlMillis: Long = UiGrantDefaults.MAX_TTL_MILLIS,
    private val maxActive: Int = UiGrantDefaults.MAX_ACTIVE,
    private val configProvider: (() -> UiConfig)? = null,
    private val cleanupIntervalMillis: Long = 60_000L
) : UiInteractionEnvironment {

    constructor(plugin: PlumBot) : this(
        adminCheck = { raw -> plugin.config.isAdminId(raw) },
        botScopeProvider = {
            val type = BotProvider.getBot()?.metadata?.type ?: "unknown"
            type + ":" + UiConfig.read(plugin.config).persistenceScope
        },
        prefixProvider = {
            val raw = plugin.config.getString("command", "prefix")?.trim()
            if (raw.isNullOrEmpty()) "/" else raw
        },
        audit = UiAudit(sink = { record -> plugin.log(LogLevel.DEBUG, UiAuditFormatter.format(record)) }),
        configProvider = { UiConfig.read(plugin.config) { message -> plugin.log(LogLevel.WARN, message) } }
    )

    private data class PluginInfo(val generation: PluginGeneration, val version: String)
    private data class ActionKey(val pluginKey: String, val actionId: String)
    private data class ActionEntry(val generation: PluginGeneration, val snapshot: UiActionRuntimeSnapshot)
    private data class CommandMeta(val pluginKey: String, val pluginVersion: String, val generation: PluginGeneration)
    private data class SubscriberRecord(val generation: PluginGeneration, val handler: (UiInteractionEvent) -> Unit)
    private data class ReplyContextHandle(val context: UiResponseContext, val pluginKeys: Set<String>)

    @Volatile private var uiConfig: UiConfig = UiConfig(
        actionDefaultTtlMillis = defaultActionTtlMillis,
        actionMaxTtlMillis = maxActionTtlMillis,
        actionMaxActive = maxActive,
        interactionContextTtlMillis = contextTtlMillis,
        limits = UiLimits(maxPayloadBytes = maxPayloadBytes)
    )

    private val closed = AtomicBoolean(false)
    private val pluginInfo = ConcurrentHashMap<String, PluginInfo>()
    private val actionEntries = ConcurrentHashMap<ActionKey, ActionEntry>()
    private val commandMeta = ConcurrentHashMap<String, CommandMeta>()
    private val subscribersByPlugin = ConcurrentHashMap<String, CopyOnWriteArrayList<SubscriberRecord>>()
    private val ownedHandles = ConcurrentHashMap.newKeySet<ListenerHandle>()
    private val actionLock = Any()
    private val builtinLock = Any()
    private val builtinOwner = java.util.concurrent.atomic.AtomicReference<Any?>(null)
    private val catalog = CommandCatalogImpl()
    private val dedup = UiEventDedup(audit = audit)
    private val dispatcher = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val replyContexts = CopyOnWriteArrayList<ReplyContextHandle>()
    private val interactionRuntime = UiInteractionRuntime(
        environment = this,
        grantStore = grantStore,
        responseContextFactory = UiResponseContextFactory { request -> createResponseContext(request) },
        audit = audit,
        dedup = dedup,
        now = now,
        contextTtlMillis = contextTtlMillis,
        maxPayloadBytes = maxPayloadBytes
    )
    private val lifecycleHook: ListenerHandle = PluginLifecycleRegistry.addPluginDisabledHook { generation ->
        onPluginDisabled(generation)
    }

    /** §10.1: sweep expired grants and closed/expired contexts; correctness never depends on it. */
    private val cleanupJob = cleanupScope.launch {
        while (isActive) {
            delay(cleanupIntervalMillis)
            val config = uiConfig
            try {
                grantStore.cleanup(now(), config.persistenceRetentionMillis)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A background sweep must never take the runtime down; the next tick retries.
            }
            try {
                interactionRuntime.purgeClosedAndExpired(now())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
            for (handle in replyContexts) {
                if (handle.context.isClosed || now() >= handle.context.expiresAt) {
                    handle.context.close()
                    replyContexts.remove(handle)
                }
            }
        }
    }

    init {
        configProvider?.let { provider -> applyConfig(provider()) }
    }

    /** Re-applies a reloaded bot-ui snapshot. Messages already in flight keep the snapshot they read. */
    internal fun reloadConfig() {
        val provider = configProvider ?: return
        applyConfig(provider())
    }

    private fun applyConfig(config: UiConfig) {
        uiConfig = config
        audit.enabled = config.auditEnabled
        dedup.reconfigure(config.dedupeTtlMillis, config.dedupeMaxEntries)
        interactionRuntime.reconfigure(config.interactionContextTtlMillis, config.limits.maxPayloadBytes)
    }

    // ----- UiInteractionEnvironment (read by the click-validation pipeline) -----

    override val botInstanceId: String get() = BotUiCore.currentAttachment()?.botInstanceId ?: ""
    override val botScope: String get() = botScopeProvider()
    override val botActive: Boolean get() = !closed.get() && BotUiCore.currentAttachment() != null

    override fun activePluginVersion(pluginKey: String): String? {
        val info = pluginInfo[pluginKey] ?: return null
        if (!PluginLifecycleRegistry.isActive(info.generation)) return null
        return info.version
    }

    override fun findAction(pluginKey: String, actionId: ActionId): UiActionRuntimeSnapshot? {
        val entry = actionEntries[ActionKey(pluginKey, actionId.value)] ?: return null
        if (activePluginVersion(pluginKey) != entry.snapshot.pluginVersion) return null
        return entry.snapshot
    }

    override fun findCommand(commandId: CommandId): UiCommandRuntimeSnapshot? {
        val spec = catalog.findSpec(commandId) ?: return null
        if (catalog.isBuiltin(commandId)) {
            return UiCommandRuntimeSnapshot(
                commandId = commandId,
                access = spec.access,
                pluginKey = "plumbot",
                pluginVersion = "builtin",
                handler = spec.handler,
                builtin = true
            )
        }
        val meta = commandMeta[commandId.value] ?: return null
        if (!PluginLifecycleRegistry.isActive(meta.generation)) return null
        if (activePluginVersion(meta.pluginKey) != meta.pluginVersion) return null
        return UiCommandRuntimeSnapshot(
            commandId = commandId,
            access = spec.access,
            pluginKey = meta.pluginKey,
            pluginVersion = meta.pluginVersion,
            handler = spec.handler,
            builtin = false
        )
    }

    override fun subscribers(pluginKey: String): List<(UiInteractionEvent) -> Unit> {
        val list = subscribersByPlugin[pluginKey] ?: return emptyList()
        return list.filter { PluginLifecycleRegistry.isActive(it.generation) }.map { it.handler }
    }

    override fun isBotAdmin(actor: ActorRef): Boolean {
        val raw = (actor as? ActorRefImpl)?.rawUserId ?: return false
        return try { adminCheck(raw) } catch (_: Throwable) { false }
    }

    // ----- facade resolution -----

    fun resolve(plugin: Plugin): BotUi {
        if (closed.get()) throw UiInteractionClosedException("BotUi 运行时已关闭")
        if (!plugin.isEnabled) throw UiInteractionClosedException("插件未启用")
        val generation = PluginLifecycleRegistry.ensureActive(plugin)
        val key = generation.key.value
        pluginInfo[key] = PluginInfo(generation, plugin.version)
        return ScopedBotUi(plugin, generation, plugin.version)
    }

    private fun requireValid(generation: PluginGeneration) {
        if (closed.get()) throw UiInteractionClosedException("BotUi 运行时已关闭")
        if (!PluginLifecycleRegistry.isActive(generation)) throw UiInteractionClosedException("交互上下文已关闭")
    }

    private fun onPluginDisabled(generation: PluginGeneration) {
        val key = generation.key.value
        val info = pluginInfo[key]
        if (info != null && info.generation == generation) pluginInfo.remove(key, info)
        interactionRuntime.closeContextsForPlugin(key)
        for (handle in replyContexts) {
            if (key in handle.pluginKeys) {
                handle.context.close()
                replyContexts.remove(handle)
            }
        }
    }

    internal fun isOpen(): Boolean = !closed.get()

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { lifecycleHook.close() } catch (_: Throwable) {}
        try { interactionRuntime.closeAllContexts() } catch (_: Throwable) {}
        for (handle in ownedHandles.toList()) runCatching { handle.close() }
        ownedHandles.clear()
        actionEntries.clear()
        commandMeta.clear()
        subscribersByPlugin.clear()
        pluginInfo.clear()
        try { dispatcher.cancel() } catch (_: Throwable) {}
        try { cleanupScope.cancel() } catch (_: Throwable) {}
        for (handle in replyContexts) runCatching { handle.context.close() }
        replyContexts.clear()
        BotUiCore.uninstall(this)
        PlumBotApiProvider.unregisterBotUi()
    }

    /** Install the owner-controlled built-ins into the one catalog used by text/native/RunCommand. */
    fun installBuiltins(owner: Any, specs: List<CommandSpec>) {
        if (closed.get()) return
        var changed = false
        synchronized(builtinLock) {
            catalog.replaceBuiltins(specs)
            builtinOwner.set(owner)
            changed = true
        }
        if (changed) requestNativeSync()
    }

    /** Remove built-ins only for the handler instance that installed them. */
    fun clearBuiltins(owner: Any) {
        if (closed.get()) return
        var changed = false
        synchronized(builtinLock) {
            if (builtinOwner.compareAndSet(owner, null)) {
                catalog.replaceBuiltins(emptyList())
                changed = true
            }
        }
        if (changed) requestNativeSync()
    }

    // ----- attachment callbacks -----

    fun onBotAttached(attachment: BotUiCore.Attachment) {
        syncNativeCommands(attachment.adapter)
    }

    fun onBotDetached(attachment: BotUiCore.Attachment) {
        interactionRuntime.closeAllContexts()
        for (handle in replyContexts) runCatching { handle.context.close() }
        replyContexts.clear()
    }

    // ----- inbound dispatch entry points used by BotUiCore -----

    /** True when the interaction was scheduled for processing; false after shutdown. */
    fun launchInteraction(attachment: BotUiCore.Attachment, inbound: InboundInteraction): Boolean {
        if (closed.get()) return false
        dispatcher.launch {
            try { interactionRuntime.handleInteraction(inbound, attachment.botInstanceId) }
            catch (e: CancellationException) { throw e }
            catch (_: Throwable) { }
        }
        return true
    }

    /** 兼容内部调用：使用当前已挂接实例，生产路径应优先传 attachment。 */
    fun launchInteraction(inbound: InboundInteraction) {
        val attachment = BotUiCore.currentAttachment() ?: return
        launchInteraction(attachment, inbound)
    }

    fun launchNativeCommand(attachment: BotUiCore.Attachment, command: InboundNativeCommand) {
        if (closed.get()) return
        dispatcher.launch {
            try { dispatchNative(attachment, command) }
            catch (e: CancellationException) { throw e }
            catch (_: Throwable) { }
        }
    }

    fun handleTextMessage(
        bot: IBot,
        rawGroupId: String,
        rawUserId: String,
        rawMessageId: String?,
        message: String,
        conversationKind: ConversationKind = ConversationKind.GROUP
    ): Boolean {
        if (closed.get()) return false
        val attachment = BotUiCore.attachmentForBot(bot) ?: return false
        val prefix = prefixProvider()
        val trimmed = message.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith(prefix)) return false
        if (CommandTextParser.parse(message, prefix) == null) return false
        val match = catalog.matchText(message, prefix) ?: return false
        val snapshot = findCommand(match.spec.id) ?: return false
        if (conversationKind != ConversationKind.GROUP && snapshot.builtin) return false
        val eventId = rawMessageId ?: UUID.randomUUID().toString()
        val eventIdStable = rawMessageId != null
        dispatcher.launch {
            try { dispatchText(attachment, snapshot, match.arguments, rawGroupId, rawUserId, eventId, eventIdStable, conversationKind) }
            catch (e: CancellationException) { throw e }
            catch (_: Throwable) { }
        }
        return true
    }

    private suspend fun dispatchText(
        attachment: BotUiCore.Attachment,
        snapshot: UiCommandRuntimeSnapshot,
        arguments: String,
        rawGroupId: String,
        rawUserId: String,
        eventId: String,
        eventIdStable: Boolean,
        conversationKind: ConversationKind
    ) {
        val botId = attachment.botInstanceId
        var claimed = false
        if (eventIdStable) {
            when (dedup.tryBegin(botId, eventId, now())) {
                UiDedupeResult.ACQUIRED -> claimed = true
                UiDedupeResult.DUPLICATE, UiDedupeResult.FULL -> return
            }
        } else {
            audit.emit(UiAuditRecord(UiAuditCode.INTERACTION_UNSTABLE))
        }
        try {
            val actor = ActorRefImpl(botId, rawUserId)
            if (snapshot.access == CommandAccess.BOT_ADMIN && !isBotAdmin(actor)) {
                audit.emit(UiAuditRecord(UiAuditCode.COMMAND_DENIED, commandId = snapshot.commandId, pluginKey = snapshot.pluginKey, pluginVersion = snapshot.pluginVersion))
                return
            }
            val target = ConversationRefImpl(botId, conversationKind, rawGroupId)
            val context = createReplyContext(target, actor, eventId, snapshot.pluginKey, snapshot.pluginVersion, null, snapshot.builtin)
            val invocation = UiReplyCommandInvocation(snapshot.commandId, arguments, target, actor, eventId, CommandSource.TEXT, context)
            try { snapshot.handler(invocation) } catch (e: CancellationException) { throw e } catch (_: Throwable) {
                audit.emit(UiAuditRecord(UiAuditCode.COMMAND_ERROR, commandId = snapshot.commandId, pluginKey = snapshot.pluginKey, pluginVersion = snapshot.pluginVersion))
            }
        } finally {
            if (claimed) dedup.complete(botId, eventId)
        }
    }

    private suspend fun dispatchNative(attachment: BotUiCore.Attachment, command: InboundNativeCommand) {
        val botId = attachment.botInstanceId
        var claimed = false
        if (command.eventIdStable) {
            when (dedup.tryBegin(botId, command.eventId, now())) {
                UiDedupeResult.ACQUIRED -> claimed = true
                UiDedupeResult.DUPLICATE, UiDedupeResult.FULL -> {
                    runCatching { command.session?.reject() }
                    return
                }
            }
        } else {
            audit.emit(UiAuditRecord(UiAuditCode.INTERACTION_UNSTABLE))
        }
        try {
            val actor = ActorRefImpl(botId, command.rawActorId)
            val snapshot = findCommand(command.commandId)
            if (snapshot == null) {
                runCatching { command.session?.reject() }
                return
            }
            if (snapshot.access == CommandAccess.BOT_ADMIN && !isBotAdmin(actor)) {
                runCatching { command.session?.reject() }
                audit.emit(UiAuditRecord(UiAuditCode.COMMAND_DENIED, commandId = snapshot.commandId, pluginKey = snapshot.pluginKey, pluginVersion = snapshot.pluginVersion))
                return
            }
            try { command.session?.defer() } catch (e: CancellationException) { throw e } catch (_: Throwable) {
                audit.emit(UiAuditRecord(UiAuditCode.INTERACTION_DEFER_ERROR, commandId = snapshot.commandId, pluginKey = snapshot.pluginKey, pluginVersion = snapshot.pluginVersion))
            }
            val target = ConversationRefImpl(botId, command.conversationKind, command.rawConversationId)
            val context = createReplyContext(target, actor, command.eventId, snapshot.pluginKey, snapshot.pluginVersion, command.session, snapshot.builtin)
            val invocation = UiReplyCommandInvocation(snapshot.commandId, command.arguments, target, actor, command.eventId, CommandSource.NATIVE_COMMAND, context)
            try { snapshot.handler(invocation) } catch (e: CancellationException) { throw e } catch (_: Throwable) {
                audit.emit(UiAuditRecord(UiAuditCode.COMMAND_ERROR, commandId = snapshot.commandId, pluginKey = snapshot.pluginKey, pluginVersion = snapshot.pluginVersion))
            }
        } finally {
            if (claimed) dedup.complete(botId, command.eventId)
        }
    }

    // ----- reply context plumbing -----

    private fun createResponseContext(request: UiResponseContextRequest): UiResponseContext {
        val target = request.target as? ConversationRefImpl
        val actor = request.actor as? ActorRefImpl
        if (target == null || actor == null) throw UiInteractionClosedException()
        return UiResponseContext(
            target = request.target,
            actor = request.actor,
            eventId = request.eventId,
            expiresAt = request.expiresAt,
            now = now,
            isValid = request.isValid,
            sendRespond = { message -> sendContextMessage(target, actor, request.senderPluginKey, request.senderPluginVersion, request.session, false, message) },
            sendFollowUp = { message -> sendContextMessage(target, actor, request.senderPluginKey, request.senderPluginVersion, request.session, true, message) }
        )
    }

    private fun createReplyContext(
        target: ConversationRefImpl,
        actor: ActorRefImpl,
        eventId: String,
        senderPluginKey: String,
        senderPluginVersion: String,
        session: UiInteractionSession?,
        builtin: Boolean = false
    ): UiResponseContext {
        val expiresAt = now() + uiConfig.interactionContextTtlMillis
        val context = UiResponseContext(
            target = target,
            actor = actor,
            eventId = eventId,
            expiresAt = expiresAt,
            now = now,
            isValid = {
                val attachment = BotUiCore.attachmentForInstance(target.botInstanceId)
                !closed.get() && attachment != null && attachment.bot.state == BotState.ONLINE &&
                    (builtin || activePluginVersion(senderPluginKey) == senderPluginVersion)
            },
            sendRespond = { message -> sendContextMessage(target, actor, senderPluginKey, senderPluginVersion, session, false, message) },
            sendFollowUp = { message -> sendContextMessage(target, actor, senderPluginKey, senderPluginVersion, session, true, message) }
        )
        replyContexts.add(ReplyContextHandle(context, if (builtin) emptySet() else setOf(senderPluginKey)))
        return context
    }

    private suspend fun sendContextMessage(
        target: ConversationRefImpl,
        actor: ActorRefImpl,
        senderPluginKey: String,
        senderPluginVersion: String,
        session: UiInteractionSession?,
        followUp: Boolean,
        message: UiMessage
    ): SendResult {
        val config = uiConfig
        val attachment = BotUiCore.attachmentForInstance(target.botInstanceId) ?: throw BotNotReadyException()
        if (attachment.bot.state != BotState.ONLINE) throw BotNotReadyException()
        val handle = UiConversationHandle(target, target.kind, target.rawId, target.botInstanceId)
        val grants = UiSendGrantContext(
            store = grantStore,
            botScope = botScopeProvider(),
            senderPluginKey = senderPluginKey,
            senderPluginVersion = senderPluginVersion,
            defaultActionTtlMillis = config.actionDefaultTtlMillis,
            maxActionTtlMillis = config.actionMaxTtlMillis,
            maxActive = config.actionMaxActive,
            now = now,
            commandAccess = { id -> findCommand(id)?.access }
        )
        val terminal = UiTerminalSend { planned ->
            when {
                session != null && followUp -> session.followUp(planned)
                session != null -> session.respond(planned)
                else -> attachment.adapter.send(handle, planned)
            }
        }
        return UiSendPipeline.sendUiMessage(
            adapter = attachment.adapter,
            target = handle,
            message = message,
            requester = actor,
            grantStoreAvailable = grantStoreAvailable(),
            configuredLimits = config.limits,
            commandExists = { id -> findCommand(id) != null },
            actionSpec = { id -> findAction(senderPluginKey, id)?.spec },
            policy = UiPlannerPolicy(commandPrefix = prefixProvider()),
            grants = grants,
            terminal = terminal
        )
    }

    // ----- scoped facade helpers -----

    private fun attachmentForTarget(target: ConversationRef): BotUiCore.Attachment {
        if (target !is ConversationRefImpl) throw BotNotReadyException("会话引用无效")
        val attachment = BotUiCore.attachmentForInstance(target.botInstanceId) ?: throw BotNotReadyException()
        if (attachment.bot.state != BotState.ONLINE) throw BotNotReadyException()
        return attachment
    }

    private fun validateRequester(requester: ActorRef, attachment: BotUiCore.Attachment) {
        val impl = requester as? ActorRefImpl
        if (impl == null || impl.botInstanceId != attachment.botInstanceId || impl.rawUserId.isBlank()) throw BotNotReadyException()
    }

    private fun grantStoreAvailable(): Boolean = try { grantStore.available } catch (_: Throwable) { false }

    private suspend fun sendScoped(scope: ScopedBotUi, target: ConversationRef, message: UiMessage, requester: ActorRef?): SendResult {
        requireValid(scope.generation)
        val config = uiConfig
        val attachment = attachmentForTarget(target)
        if (requester != null) validateRequester(requester, attachment)
        val ref = target as ConversationRefImpl
        val handle = UiConversationHandle(ref, ref.kind, ref.rawId, ref.botInstanceId)
        val grants = UiSendGrantContext(
            store = grantStore,
            botScope = botScopeProvider(),
            senderPluginKey = scope.pluginKey,
            senderPluginVersion = scope.pluginVersion,
            defaultActionTtlMillis = config.actionDefaultTtlMillis,
            maxActionTtlMillis = config.actionMaxTtlMillis,
            maxActive = config.actionMaxActive,
            now = now,
            commandAccess = { id -> findCommand(id)?.access }
        )
        return UiSendPipeline.sendUiMessage(
            adapter = attachment.adapter,
            target = handle,
            message = message,
            requester = requester,
            grantStoreAvailable = grantStoreAvailable(),
            configuredLimits = config.limits,
            commandExists = { id -> findCommand(id) != null },
            actionSpec = { id -> findAction(scope.pluginKey, id)?.spec },
            policy = UiPlannerPolicy(commandPrefix = prefixProvider()),
            grants = grants
        )
    }

    private suspend fun capabilitiesScoped(scope: ScopedBotUi, target: ConversationRef): UiCapabilities {
        requireValid(scope.generation)
        val config = uiConfig
        val attachment = attachmentForTarget(target)
        val ref = target as ConversationRefImpl
        val handle = UiConversationHandle(ref, ref.kind, ref.rawId, ref.botInstanceId)
        return UiCapabilitiesResolver.resolve(
            adapterCapabilities = attachment.adapter.capabilities(handle),
            configuredLimits = config.limits,
            grantStoreAvailable = grantStoreAvailable()
        )
    }

    private fun registerActionScoped(scope: ScopedBotUi, spec: ActionSpec): ActionRegistration {
        requireValid(scope.generation)
        val id = spec.actionId.value
        if (!ACTION_ID_PATTERN.matches(id)) throw UiValidationException("ActionId 格式非法", listOf("actionId"))
        if (spec.revision < 1) throw UiValidationException("ActionSpec.revision 必须 >= 1", listOf("revision"))
        val ttl = spec.ttl
        if (ttl != null && ttl.toMillis() <= 0) throw UiValidationException("ActionSpec.ttl 必须为正", listOf("ttl"))
        val key = ActionKey(scope.pluginKey, id)
        val snapshot = UiActionRuntimeSnapshot(scope.pluginKey, scope.pluginVersion, spec, ttl?.toMillis() ?: uiConfig.actionDefaultTtlMillis)
        val entry = ActionEntry(scope.generation, snapshot)
        synchronized(actionLock) {
            val old = actionEntries[key]
            if (old != null && PluginLifecycleRegistry.isActive(old.generation)) {
                throw UiValidationException("当前插件代际已注册 ActionId: " + id, listOf("actionId"))
            }
            actionEntries[key] = entry
        }
        val handle = try {
            PluginLifecycleRegistry.register(scope.plugin, HandleKind.ACTION) { actionEntries.remove(key, entry) }
        } catch (e: Throwable) {
            actionEntries.remove(key, entry)
            throw e
        }
        ownedHandles.add(handle)
        return object : ActionRegistration {
            override val actionId: ActionId = spec.actionId
            override fun close() = handle.close()
        }
    }

    private fun registerCommandScoped(scope: ScopedBotUi, spec: CommandSpec): CommandRegistration {
        requireValid(scope.generation)
        val raw = catalog.registerPluginCommand(scope.plugin.name, spec)
        val id = spec.id.value
        val meta = CommandMeta(scope.pluginKey, scope.pluginVersion, scope.generation)
        commandMeta[id] = meta
        val handle = try {
            PluginLifecycleRegistry.register(scope.plugin, HandleKind.COMMAND) {
                raw.close()
                commandMeta.remove(id, meta)
                requestNativeSync()
            }
        } catch (e: Throwable) {
            runCatching { raw.close() }
            commandMeta.remove(id, meta)
            throw e
        }
        ownedHandles.add(handle)
        requestNativeSync()
        return object : CommandRegistration {
            override val commandId: CommandId = spec.id
            override fun close() = handle.close()
        }
    }

    private fun subscribeScoped(scope: ScopedBotUi, handler: (UiInteractionEvent) -> Unit): ListenerHandle {
        requireValid(scope.generation)
        val list = subscribersByPlugin.computeIfAbsent(scope.pluginKey) { CopyOnWriteArrayList() }
        val record = SubscriberRecord(scope.generation, handler)
        list.add(record)
        val handle = try {
            PluginLifecycleRegistry.register(scope.plugin, HandleKind.INTERACTION) { list.remove(record) }
        } catch (e: Throwable) {
            list.remove(record)
            throw e
        }
        ownedHandles.add(handle)
        return handle
    }

    // ----- native command projection -----

    fun syncNativeCommands(adapter: BotUiAdapter) {
        val surface = try { adapter.nativeCommands } catch (e: Throwable) { null } ?: return
        try {
            surface.sync(NativeCommandProjector.project(catalog, surface.constraints, prefixProvider()))
        } catch (e: Throwable) {
            audit.emit(UiAuditRecord(UiAuditCode.NATIVE_SYNC, detail = e.message))
        }
    }

    private fun requestNativeSync() {
        val attachment = BotUiCore.currentAttachment() ?: return
        syncNativeCommands(attachment.adapter)
    }

    private inner class ScopedBotUi(
        val plugin: Plugin,
        val generation: PluginGeneration,
        val pluginVersion: String
    ) : BotUi {
        val pluginKey: String get() = generation.key.value

        override val commands: CommandCatalog get() = catalog

        override suspend fun send(target: ConversationRef, message: UiMessage): SendResult =
            sendScoped(this, target, message, null)

        override suspend fun send(target: ConversationRef, message: UiMessage, requester: ActorRef): SendResult =
            sendScoped(this, target, message, requester)

        override suspend fun capabilities(target: ConversationRef): UiCapabilities = capabilitiesScoped(this, target)

        override fun registerCommand(spec: CommandSpec): CommandRegistration = registerCommandScoped(this, spec)

        override fun registerAction(spec: ActionSpec): ActionRegistration = registerActionScoped(this, spec)

        override fun subscribeInteractions(handler: (UiInteractionEvent) -> Unit): ListenerHandle = subscribeScoped(this, handler)
    }
}

/** CommandInvocation for TEXT and NATIVE_COMMAND: [interaction] is null but respond/followUp still work. */
internal class UiReplyCommandInvocation(
    override val commandId: CommandId,
    override val arguments: String,
    override val target: ConversationRef,
    override val actor: ActorRef,
    override val eventId: String,
    override val source: CommandSource,
    private val replyContext: InteractionContext
) : CommandInvocation {
    override val interaction: InteractionContext? get() = null
    override suspend fun respond(message: UiMessage): SendResult = replyContext.respond(message)
    override suspend fun followUp(message: UiMessage): SendResult = replyContext.followUp(message)
}
