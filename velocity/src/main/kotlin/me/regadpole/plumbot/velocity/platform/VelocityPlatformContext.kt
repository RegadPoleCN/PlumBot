// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.velocity.platform

import com.velocitypowered.api.proxy.ProxyServer
import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.internal.RemoteConsoleAudit
import me.regadpole.plumbot.api.platform.*
import me.regadpole.plumbot.config.ConsoleEchoSetting
import me.regadpole.plumbot.config.LoggingConfig
import me.regadpole.plumbot.config.YamlConfigurator
import net.kyori.adventure.text.Component
import org.slf4j.Logger
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class VelocityPlatformContext(
    val server: ProxyServer,
    private val slf4jLogger: Logger,
    private val debugProvider: DebugProvider,
    override val dataDirectory: Path,
    private val configProvider: () -> YamlConfigurator,
    private val datasourceProvider: () -> YamlConfigurator,
    override val scheduler: PlatformScheduler,
    override val playerService: PlatformPlayerService
) : PlatformContext {

    override val config: YamlConfigurator get() = configProvider()
    override val datasource: YamlConfigurator get() = datasourceProvider()
    override val platformType: PlatformType = PlatformType.VELOCITY

    @Volatile
    private var loggingConfig: LoggingConfig = LoggingConfig.DEFAULT

    override val supportedCapabilities: Set<PlatformCapability> = setOf(
        PlatformCapability.CHAT_RECEIVE,
        PlatformCapability.CHAT_BROADCAST,
        PlatformCapability.PRE_LOGIN_INTERCEPT,
        PlatformCapability.PLAYER_JOIN_BROADCAST,
        PlatformCapability.PLAYER_QUIT_BROADCAST,
        PlatformCapability.SERVER_SWITCH_BROADCAST,
        PlatformCapability.COMMAND_DISPATCH
    )

    override fun configureLogging(config: PlatformConfig) {
        loggingConfig = LoggingConfig.from(config) { message -> log(LogLevel.WARN, message) }
        LogRateLimiter.configure(
            windowSeconds = loggingConfig.rateLimitWindowSeconds,
            firstN = loggingConfig.rateLimitFirstN,
            summaryIntervalSeconds = loggingConfig.rateLimitSummaryIntervalSeconds,
        )
    }

    override fun log(level: LogLevel, message: String) {
        if (loggingConfig.shouldLogToFile(level)) {
            debugProvider.log(level, message)
        }
        if (!loggingConfig.shouldLogToConsole(level, message)) return
        when (level) {
            LogLevel.TRACE -> slf4jLogger.trace(message)
            LogLevel.DEBUG -> slf4jLogger.debug(message)
            LogLevel.INFO -> slf4jLogger.info(message)
            LogLevel.WARN -> slf4jLogger.warn(message)
            LogLevel.ERROR, LogLevel.FATAL -> slf4jLogger.error(message)
        }
    }

    override fun sendMessage(message: Component) {
        // 与 Bukkit/Hytale 对齐：群消息回显控制台受 feature.message.console_echo 控制。
        if (!ConsoleEchoSetting.enabled(config)) return
        server.sendMessage(message)
    }

    override fun isPluginAvailable(name: String): Boolean =
        server.pluginManager.isLoaded(name.lowercase())
    /**
     * 审计是否记录**完整指令**（配置键 `feature.remote_console.log_commands`）。
     * 键缺失按"隐藏明细"处理：安全侧失败模式是少记而不是多记；正常安装下该键由
     * 内置模板与 `ConfigMigrator` 补齐（默认 `true`）。
     */
    private fun logCommandsEnabled(): Boolean =
        config.getBoolean("feature", "remote_console", "log_commands")

    @Deprecated(
        "字符串契约已由 dispatchConsoleCommandEcho 的结构化结果取代",
        ReplaceWith("dispatchConsoleCommandEcho(command)")
    )
    override fun dispatchConsoleCommand(command: String): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        val capturer = CapturingVelocityCommandSource(server.consoleCommandSource)
        // 与 Bukkit 侧保持同一份审计日志：远程控制台是高风险能力，
        // 三端都必须在执行前留痕，否则"代理端执行了什么"无从追溯。
        log(LogLevel.INFO, RemoteConsoleAudit.describe(command, logCommandsEnabled()))
        server.commandManager.executeAsync(capturer, command).thenAccept { _ ->
            future.complete(capturer.getOutput())
        }.exceptionally { err ->
            future.complete(EchoResult.LEGACY_EXCEPTION_PREFIX + ": " + err.message)
            null
        }
        return future
    }

    /**
     * 结构化回显：把 `executeAsync` 的布尔结果与捕获行映射成 [EchoResult]，才能区分
     * "执行成功但无回显"和"指令未识别"，并带上真实通道名 `velocity`。
     * 旧 [dispatchConsoleCommand] 仍保留字符串契约，供未迁移的调用方使用。
     */
    override fun dispatchConsoleCommandEcho(command: String): CompletableFuture<EchoResult> {
        val startNanos = System.nanoTime()
        val capturer = CapturingVelocityCommandSource(server.consoleCommandSource)
        log(LogLevel.INFO, RemoteConsoleAudit.describe(command, logCommandsEnabled()))
        val future = CompletableFuture<EchoResult>()
        server.commandManager.executeAsync(capturer, command).whenComplete { executed, err ->
            val lines = capturer.getOutputOrEmpty()
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val durationMs = (System.nanoTime() - startNanos) / 1_000_000
            future.complete(
                when {
                    err != null -> EchoResult(
                        state = EchoState.FAILED,
                        channel = "velocity",
                        lines = lines,
                        durationMs = durationMs,
                        code = EchoCode.ECHO_EXCEPTION,
                        detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    )
                    executed == false -> EchoResult(
                        state = EchoState.UNKNOWN_OR_REJECTED,
                        channel = "velocity",
                        lines = lines,
                        durationMs = durationMs,
                        code = EchoCode.ECHO_DISPATCH_FALSE,
                        detail = "代理端未识别或拒绝该指令"
                    )
                    lines.isNotEmpty() -> EchoResult(
                        state = EchoState.CAPTURED,
                        channel = "velocity",
                        lines = lines,
                        durationMs = durationMs
                    )
                    else -> EchoResult(
                        state = EchoState.SUCCESS_NO_OUTPUT,
                        channel = "velocity",
                        durationMs = durationMs,
                        code = EchoCode.ECHO_NO_CHANNEL,
                        detail = "代理端执行成功，但没有捕获到回显"
                    )
                }
            )
        }
        return future
    }
}
