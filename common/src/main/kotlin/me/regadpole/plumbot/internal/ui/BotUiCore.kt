// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.bot.ui.spi.BotUiAdapter
import me.regadpole.plumbot.bot.ui.spi.InboundInteraction
import me.regadpole.plumbot.bot.ui.spi.InboundNativeCommand
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide bridge between the bot lifecycle (BotProvider) and the BotUi runtime.
 *
 * Attach assigns a new opaque botInstanceId for the attached Bot instance. Handles handed to
 * plugins are bound to a plugin generation instead; this table is only for resolving inbound
 * callbacks and validating ConversationRef/ActorRef ownership.
 */
object BotUiCore {
    internal class Attachment(val bot: IBot, val botInstanceId: String, val adapter: BotUiAdapter)

    private val lock = Any()
    private val byBot = IdentityHashMap<IBot, Attachment>()
    private val byId = HashMap<String, Attachment>()
    private val counter = AtomicLong(0)
    @Volatile private var current: Attachment? = null
    @Volatile private var runtime: BotUiRuntime? = null

    internal fun install(target: BotUiRuntime) {
        runtime = target
        // A bot may already be attached when the runtime is installed (platform startup order is
        // host-specific); replay the attach hook so native command projection is not skipped.
        current?.let { target.onBotAttached(it) }
    }

    /** Re-read the @Volatile config snapshot after PlumBot.config is replaced (startup/reload). */
    internal fun reloadConfig() { runtime?.reloadConfig() }

    internal fun hasRuntime(): Boolean = runtime != null

    /** Install the owner-controlled built-ins into the shared command catalog. */
    internal fun installBuiltins(owner: Any, specs: List<CommandSpec>) { runtime?.installBuiltins(owner, specs) }

    /** Remove built-ins, but only when [owner] is still the active installer. */
    internal fun clearBuiltins(owner: Any) { runtime?.clearBuiltins(owner) }

    internal fun uninstall(target: BotUiRuntime) {
        if (runtime === target) runtime = null
    }

    internal fun onBotAttached(bot: IBot): Attachment {
        val created: Attachment
        synchronized(lock) {
            val old = byBot[bot]
            if (old != null) {
                current = old
                return old
            }
            val adapter: BotUiAdapter = (bot as? BotUiAdapter) ?: LegacyUiAdapter(bot)
            val attachment = Attachment(bot, "bot-" + counter.incrementAndGet(), adapter)
            byBot[bot] = attachment
            byId[attachment.botInstanceId] = attachment
            current = attachment
            created = attachment
        }
        runtime?.onBotAttached(created)
        return created
    }

    internal fun onBotDetached(bot: IBot) {
        val removed: Attachment?
        synchronized(lock) {
            removed = byBot.remove(bot)
            if (removed != null) {
                byId.remove(removed.botInstanceId)
                if (current === removed) current = null
            }
        }
        if (removed != null) {
            try { runtime?.onBotDetached(removed) } catch (_: Throwable) {}
            try { removed.adapter.onDetached() } catch (_: Throwable) {}
        }
    }

    internal fun currentAttachment(): Attachment? = current

    internal fun attachmentForInstance(botInstanceId: String): Attachment? = synchronized(lock) { byId[botInstanceId] }

    internal fun attachmentForBot(bot: IBot): Attachment? = synchronized(lock) { byBot[bot] }

    internal fun attachmentForAdapter(adapter: BotUiAdapter): Attachment? = synchronized(lock) {
        byId.values.firstOrNull { it.adapter === adapter }
    }

    /** True when callbacks from this adapter would currently reach an open BotUi runtime. */
    fun canDispatchInteraction(adapter: BotUiAdapter): Boolean =
        attachmentForAdapter(adapter) != null && runtime?.isOpen() == true

    /** Entry point for adapter click callbacks; non-blocking, the runtime owns the coroutine. */
    fun handleInteraction(adapter: BotUiAdapter, interaction: InboundInteraction): Boolean {
        val attachment = attachmentForAdapter(adapter) ?: return false
        return runtime?.launchInteraction(attachment, interaction) ?: false
    }

    /** Entry point for native command callbacks. */
    fun handleNativeCommand(adapter: BotUiAdapter, command: InboundNativeCommand) {
        val attachment = attachmentForAdapter(adapter) ?: return
        runtime?.launchNativeCommand(attachment, command)
    }

    /**
     * Entry point for text-message command matching when the catalog owner is active.
     * Returns true when a command was recognized and its asynchronous invocation was scheduled.
     */
    fun handleTextMessage(
        bot: IBot,
        rawGroupId: String,
        rawUserId: String,
        rawMessageId: String?,
        message: String,
        conversationKind: ConversationKind = ConversationKind.GROUP
    ): Boolean {
        return runtime?.handleTextMessage(bot, rawGroupId, rawUserId, rawMessageId, message, conversationKind) ?: false
    }

    /** Re-project the current command catalog into the adapter native command surface. */
    fun syncNativeCommands(adapter: BotUiAdapter) { runtime?.syncNativeCommands(adapter) }

    /** Test-only reset of the attach table; no production caller. */
    internal fun resetForTests() {
        synchronized(lock) {
            byBot.clear()
            byId.clear()
            current = null
            counter.set(0)
        }
        runtime = null
    }
}
