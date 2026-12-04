// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bukkit.platform

import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.LogRateLimiter
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.platform.PlatformLogger
import me.regadpole.plumbot.config.LoggingConfig
import java.util.logging.Logger

class BukkitPlatformLogger(
    private val logger: Logger,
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
        if (loggingConfig.shouldLogToFile(level)) {
            debugProvider.log(level, message)
        }
        if (!loggingConfig.shouldLogToConsole(level, message)) return
        when (level) {
            LogLevel.TRACE -> logger.finest(message)
            LogLevel.DEBUG -> logger.fine(message)
            LogLevel.INFO -> logger.info(message)
            LogLevel.WARN -> logger.warning(message)
            LogLevel.ERROR -> logger.severe(message)
            LogLevel.FATAL -> logger.severe(message)
        }
    }
}
