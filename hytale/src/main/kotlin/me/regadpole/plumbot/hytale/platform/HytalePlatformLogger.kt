// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.hytale.platform

import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.LogRateLimiter
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.platform.PlatformLogger
import me.regadpole.plumbot.config.LoggingConfig
import me.regadpole.plumbot.hytale.PlumBotHytale

/**
 * Hytale 平台日志实现。
 *
 * 独立于 [HytalePlatformContext]：调度器在上下文构造前就需要告警出口，
 * 这里只依赖宿主 JavaPlugin 与 DebugProvider，避免构造循环。
 */
class HytalePlatformLogger(
    private val plugin: PlumBotHytale,
    private val debugProvider: DebugProvider,
) : PlatformLogger {

    @Volatile
    private var loggingConfig: LoggingConfig = LoggingConfig.DEFAULT

    /** 配置加载后刷新控制台/文件策略；由 [me.regadpole.plumbot.PlumBot.loadConfig] 统一调用。 */
    fun configureLogging(config: PlatformConfig) {
        loggingConfig = LoggingConfig.from(config) { message -> log(LogLevel.WARN, message) }
        LogRateLimiter.configure(
            windowSeconds = loggingConfig.rateLimitWindowSeconds,
            firstN = loggingConfig.rateLimitFirstN,
            summaryIntervalSeconds = loggingConfig.rateLimitSummaryIntervalSeconds,
        )
    }

    override fun log(level: LogLevel, message: String) {
        // console_debug 只影响宿主控制台，不改变 debug.log 的文件阈值。
        val line = HytaleLogMapping.map(level, message, loggingConfig.hytaleConsoleDebug)
        if (loggingConfig.shouldLogToFile(level)) {
            debugProvider.log(level, message)
        }
        val effectiveConsoleLevel = when (line.level) {
            HytaleConsoleLevel.FINEST -> LogLevel.TRACE
            HytaleConsoleLevel.FINE -> LogLevel.DEBUG
            HytaleConsoleLevel.INFO -> LogLevel.INFO
            HytaleConsoleLevel.WARNING -> LogLevel.WARN
            HytaleConsoleLevel.SEVERE -> LogLevel.ERROR
        }
        if (!loggingConfig.shouldLogToConsole(effectiveConsoleLevel, message)) return
        val logger = plugin.logger
        when (line.level) {
            HytaleConsoleLevel.FINEST -> logger.atFinest().log(line.text)
            HytaleConsoleLevel.FINE -> logger.atFine().log(line.text)
            HytaleConsoleLevel.INFO -> logger.atInfo().log(line.text)
            HytaleConsoleLevel.WARNING -> logger.atWarning().log(line.text)
            HytaleConsoleLevel.SEVERE -> logger.atSevere().log(line.text)
        }
    }
}
