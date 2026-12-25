// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.api.StableApi
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotFactory
import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.internal.HealthCounters
import me.regadpole.plumbot.internal.ui.BotUiCore
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformLogger

@StableApi
object BotProvider {

    private const val DEFAULT_TYPE = "onebot"

    private val registry = BotRegistry()

    /** 串行化启动、热重载与停止，避免旧连接释放和新连接建立互相踩踏。 */
    private val lifecycleLock = Any()

    @Volatile
    private var bot: IBot? = null

    @Volatile
    private var hasLoaded = false

    /** 插件停用后拒绝新的热重载；下一次 loadBot 会重新置 true。 */
    @Volatile
    private var acceptingLoads = true

    /** 当前 Bot 成功启动时的配置指纹；只在生命周期锁内读写。 */
    private var loadedFingerprint: String? = null

    @Volatile
    private var lastFailure: BotFailureInfo? = null

    @Volatile
    private var logger: PlatformLogger? = null

    /** @deprecated 零调用成员：请改用 getBot() != null 判断（主版本内保留）。 */
    @Deprecated("改用 getBot() != null")
    val isReady: Boolean
        get() = hasLoaded && bot != null

    fun registerFactory(factory: BotFactory) {
        registry.register(factory)
    }

    /**
     * 按 [BotAdapterMetadata.type] 注销单个 factory：供第三方扩展精确清理，不必清空整个注册表。
     *
     * @return 确实删除了 factory 时返回 true，否则 false
     */
    fun unregisterFactory(type: String): Boolean {
        return registry.unregister(type)
    }

    fun clearFactories() {
        registry.clear()
    }

    fun availableAdapters(): List<BotAdapterMetadata> {
        return registry.factories().map { it.metadata }
    }

    fun loadBot(plugin: PlumBot, type: String?) {
        loadBot(plugin.platform, type, null)
    }

    fun loadBot(context: PlatformContext, type: String?) {
        loadBot(context, type, null)
    }

    /**
     * 加载 Bot；[fingerprint] 为启动时的配置指纹，供后续 reload 判断配置是否真的变化。
     */
    fun loadBot(context: PlatformContext, type: String?, fingerprint: String?) {
        synchronized(lifecycleLock) {
            acceptingLoads = true
            logger = context
            clearLastFailure()

            var factory: BotFactory? = null
            var fresh: IBot? = null
            try {
                val resolved = resolveFactory(context, type)
                factory = resolved

                if (!resolved.metadata.supports(context.platformType)) {
                    throw IllegalStateException(
                        "Bot type " + resolved.metadata.type + " is not compatible with platform " + context.platformType
                    )
                }

                val missingPlugins = resolved.metadata.requiredPlugins.filterNot { context.isPluginAvailable(it) }
                if (missingPlugins.isNotEmpty()) {
                    throw IllegalStateException(
                        "Bot type " + resolved.metadata.type + " requires missing plugins: " + missingPlugins.joinToString()
                    )
                }

                fresh = resolved.create(context)
                val started = fresh.start()
                bot = started
                attachBotUi(started)
                context.log(
                    LogLevel.INFO,
                    "Loaded bot " + resolved.metadata.type + " with capabilities: " + resolved.metadata.capabilities.joinToString()
                )
                hasLoaded = true
                loadedFingerprint = fingerprint
                clearLastFailure()
                HealthCounters.increment(HealthCounters.Key.BOT_STARTED)
            } catch (t: Throwable) {
                val failedType = factory?.metadata?.type ?: normalizeType(type)
                context.log(LogLevel.ERROR, "Failed to load bot " + failedType + ": " + (t.message ?: t.javaClass.name))
                context.log(LogLevel.ERROR, t.stackTraceToString())
                hasLoaded = false
                // 只释放本次新建的实例（可能已持有连接/协程作用域），避免残留（否则 unloadBot 也够不着它）
                bot = null
                loadedFingerprint = null
                detachBotUi(fresh)
                runCatching { fresh?.shutdown() }
                recordFailure(BotFailureSource.STARTUP, failedType, t.message ?: t.javaClass.name)
                when (t) {
                    is Error -> throw t
                    else -> throw IllegalStateException("Failed to load bot " + failedType, t)
                }
            }
        }
    }

    /**
     * 热重载 Bot。
     *
     * 预检阶段（解析类型、兼容性、依赖、factory.create）失败时旧 Bot 不会被停止；
     * 只有旧 Bot 已经 stopCurrent 之后新实例启动失败，previousKept 才为 false。
     */
    fun reloadBot(
        context: PlatformContext,
        type: String?,
        fingerprint: String?,
        force: Boolean = false,
    ): BotReloadResult {
        val previousTypeBefore = bot?.metadata?.type
        var oldStopped = false
        return try {
            synchronized(lifecycleLock) {
                reloadBotLocked(context, type, fingerprint, force, previousTypeBefore) { oldStopped = it }
            }
        } catch (t: Throwable) {
            val failedType = normalizeType(type)
            val message = sanitizeFailureMessage(t.message ?: t.javaClass.name)
            context.log(LogLevel.ERROR, "Failed to reload bot " + failedType + ": " + message)
            context.log(LogLevel.ERROR, t.stackTraceToString())
            recordFailure(BotFailureSource.RELOAD, failedType, message)
            BotReloadResult.Failed(
                type = failedType,
                message = message,
                previousKept = !oldStopped,
                previousType = previousTypeBefore,
            )
        }
    }

    private fun reloadBotLocked(
        context: PlatformContext,
        type: String?,
        fingerprint: String?,
        force: Boolean,
        previousTypeBefore: String?,
        onOldStopped: (Boolean) -> Unit,
    ): BotReloadResult {
        logger = context
        val requestedType = normalizeType(type)

        if (!acceptingLoads) {
            val message = "插件正在停用，拒绝 Bot 重载"
            recordFailure(BotFailureSource.RELOAD, requestedType, message)
            return BotReloadResult.Failed(
                type = requestedType,
                message = message,
                previousKept = true,
                previousType = previousTypeBefore,
            )
        }

        val current = bot
        if (
            current != null &&
            (current.state == BotState.ONLINE || current.state == BotState.CONNECTING) &&
            !force &&
            fingerprint != null &&
            fingerprint == loadedFingerprint
        ) {
            return BotReloadResult.Unchanged(current.metadata.type)
        }

        val factory = resolveFactoryStrict(context, requestedType)
            ?: return failReload(context, requestedType, "Unknown bot type: " + requestedType, true, previousTypeBefore)

        if (!factory.metadata.supports(context.platformType)) {
            return failReload(
                context,
                requestedType,
                "Bot type " + factory.metadata.type + " is not compatible with platform " + context.platformType,
                true,
                previousTypeBefore,
            )
        }

        val missingPlugins = factory.metadata.requiredPlugins.filterNot { context.isPluginAvailable(it) }
        if (missingPlugins.isNotEmpty()) {
            return failReload(
                context,
                requestedType,
                "Bot type " + factory.metadata.type + " requires missing plugins: " + missingPlugins.joinToString(),
                true,
                previousTypeBefore,
            )
        }

        val created = try {
            factory.create(context)
        } catch (t: Throwable) {
            context.log(LogLevel.ERROR, "Failed to create bot " + factory.metadata.type + ": " + (t.message ?: t.javaClass.name))
            context.log(LogLevel.ERROR, t.stackTraceToString())
            return failReload(
                context,
                requestedType,
                t.message ?: t.javaClass.name,
                true,
                previousTypeBefore,
            )
        }

        val previousType = current?.metadata?.type
        val oldStopped = stopCurrent(context, false)
        onOldStopped(oldStopped)

        return try {
            val started = created.start()
            bot = started
            attachBotUi(started)
            hasLoaded = true
            loadedFingerprint = fingerprint
            clearLastFailure()
            HealthCounters.increment(HealthCounters.Key.BOT_STARTED)
            context.log(
                LogLevel.INFO,
                "Reloaded bot " + started.metadata.type + " (previous: " + (previousType ?: "none") + ")"
            )
            BotReloadResult.Reloaded(previousType, started.metadata.type)
        } catch (t: Throwable) {
            bot = null
            hasLoaded = false
            loadedFingerprint = null
            detachBotUi(created)
            runCatching { created.shutdown() }
            context.log(LogLevel.ERROR, "Failed to start reloaded bot " + requestedType + ": " + (t.message ?: t.javaClass.name))
            context.log(LogLevel.ERROR, t.stackTraceToString())
            recordFailure(BotFailureSource.RELOAD, requestedType, t.message ?: t.javaClass.name)
            BotReloadResult.Failed(
                type = requestedType,
                message = sanitizeFailureMessage(t.message ?: t.javaClass.name),
                previousKept = false,
                previousType = previousType,
            )
        }
    }

    private fun failReload(
        context: PlatformContext,
        type: String,
        message: String,
        previousKept: Boolean,
        previousType: String?,
    ): BotReloadResult {
        context.log(LogLevel.ERROR, "Failed to reload bot " + type + ": " + message)
        recordFailure(BotFailureSource.RELOAD, type, message)
        return BotReloadResult.Failed(
            type = type,
            message = sanitizeFailureMessage(message),
            previousKept = previousKept,
            previousType = previousType,
        )
    }

    /**
     * 停止当前 Bot；返回是否确实存在并处理了一个实例。
     *
     * shutdown 异常只记 WARN 并继续——旧连接可能已释放一部分，不能因此阻断新实例启动。
     */
    private fun stopCurrent(logger: PlatformLogger?, clearListeners: Boolean): Boolean {
        val current = bot
        bot = null
        hasLoaded = false
        loadedFingerprint = null

        if (current == null) return false
        detachBotUi(current)

        HealthCounters.increment(HealthCounters.Key.BOT_UNLOADED)
        runCatching { current.shutdown() }
            .onFailure {
                (logger ?: this.logger)?.warn("[PlumBot] Bot 卸载失败：" + (it.message ?: it.javaClass.simpleName))
            }

        // 热重载保留 Public-API 监听器；只有插件停用才清理。
        if (clearListeners) {
            BotEventDispatcher.clearAllListeners()
        }
        return true
    }

    private fun attachBotUi(bot: IBot) {
        runCatching { BotUiCore.onBotAttached(bot) }
    }

    private fun detachBotUi(bot: IBot?) {
        if (bot != null) runCatching { BotUiCore.onBotDetached(bot) }
    }

    private fun resolveFactory(context: PlatformContext, type: String?): BotFactory {
        val requestedType = normalizeType(type)
        val factory = registry.find(requestedType)
        if (factory != null) return factory

        context.log(LogLevel.ERROR, "Unknown bot type: " + requestedType + "! Using OneBot...")
        return registry.find(DEFAULT_TYPE)
            ?: throw IllegalStateException(
                "No bot factory registered for requested type '" + requestedType + "' or fallback '" + DEFAULT_TYPE + "'"
            )
    }

    private fun resolveFactoryStrict(context: PlatformContext, requestedType: String): BotFactory? {
        val factory = registry.find(requestedType)
        if (factory == null) {
            context.log(LogLevel.ERROR, "Unknown bot type: " + requestedType)
        }
        return factory
    }

    private fun normalizeType(type: String?): String {
        return type?.trim()?.lowercase()?.ifBlank { DEFAULT_TYPE } ?: DEFAULT_TYPE
    }

    /**
     * 卸载当前 Bot。
     *
     * **无条件尝试释放**：加载失败会留下 bot 已赋值、hasLoaded=false 的半初始化实例
     * （连接与协程作用域都还在），若以 hasLoaded 为条件调用 shutdown()，它就永远不会被回收。
     */
    fun unloadBot(logger: PlatformLogger? = null) {
        acceptingLoads = false
        synchronized(lifecycleLock) {
            val stopped = stopCurrent(logger ?: this.logger, true)
            clearLastFailure()
            // 保持旧语义：没有当前实例时 unloadBot 也计一次卸载。
            if (!stopped) {
                HealthCounters.increment(HealthCounters.Key.BOT_UNLOADED)
            }
        }
    }

    fun getBot(): IBot? {
        return bot
    }

    /** 当前 Bot 只读快照；优先展示运行期失败，其次展示启动/重载失败。 */
    fun getStatus(): BotStatusSnapshot {
        val current = bot
        val runtimeFailure = current?.lastFailure?.let { message ->
            BotFailureInfo(
                source = BotFailureSource.RUNTIME,
                type = current.metadata.type,
                message = sanitizeFailureMessage(message),
                atMillis = current.lastFailureAt ?: System.currentTimeMillis(),
            )
        }
        return BotStatusSnapshot(
            type = current?.metadata?.type,
            displayName = current?.metadata?.displayName,
            state = current?.state ?: BotState.INIT,
            lastFailure = runtimeFailure ?: lastFailure,
        )
    }

    internal fun recordFailure(source: BotFailureSource, type: String?, message: String?) {
        lastFailure = BotFailureInfo(
            source = source,
            type = normalizeType(type),
            message = sanitizeFailureMessage(message),
            atMillis = System.currentTimeMillis(),
        )
    }

    private fun clearLastFailure() {
        lastFailure = null
    }

    private fun sanitizeFailureMessage(message: String?): String {
        return message
            ?.lineSequence()
            ?.firstOrNull()
            ?.trim()
            ?.take(200)
            ?.ifBlank { "未知错误" }
            ?: "未知错误"
    }
}
