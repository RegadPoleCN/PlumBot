// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformConfig

/**
 * 日志配置快照。
 *
 * 只读、不可变：平台日志适配器与 [me.regadpole.plumbot.DebugProvider] 各自在配置加载后
 * 取一份快照，reload 时重新解析。这样控制台阈值与文件阈值可以独立调整，也不会让
 * DebugProvider 成为所有平台日志的唯一入口（它仍然只是文件 sink 的一种实现）。
 */
data class LoggingConfig(
    val consoleLevel: LogLevel = LogLevel.INFO,
    val moduleLevels: Map<String, LogLevel> = emptyMap(),
    val fileEnabled: Boolean = false,
    val fileLevel: LogLevel = LogLevel.DEBUG,
    val filePath: String = DEFAULT_FILE_PATH,
    val maxSizeMb: Long = DEFAULT_MAX_SIZE_MB,
    val maxFiles: Int = DEFAULT_MAX_FILES,
    val rateLimitWindowSeconds: Long = DEFAULT_RATE_LIMIT_WINDOW_SECONDS,
    val rateLimitFirstN: Int = DEFAULT_RATE_LIMIT_FIRST_N,
    val rateLimitSummaryIntervalSeconds: Long = DEFAULT_RATE_LIMIT_SUMMARY_INTERVAL_SECONDS,
    val hytaleConsoleDebug: Boolean = false,
) {
    /** 按消息前缀识别业务模块；未识别的走控制台默认级别。 */
    fun moduleOf(message: String): String? {
        val head = message.trimStart().lowercase()
        return when {
            head.startsWith("[plumbot-render]") -> "render"
            head.startsWith("[plumbot-adapter]") ||
                head.startsWith("[onebot]") ||
                head.startsWith("[miraimc]") -> "adapter"
            head.startsWith("[plumbot-filter]") -> "filter"
            else -> null
        }
    }

    /** 当前消息适用的控制台阈值（模块配置优先于全局 console.level）。 */
    fun consoleLevelFor(message: String): LogLevel =
        moduleOf(message)?.let { moduleLevels[it] } ?: consoleLevel

    /** 是否允许写入控制台；只比较级别，不做格式化。 */
    fun shouldLogToConsole(level: LogLevel, message: String): Boolean =
        level.ordinal >= consoleLevelFor(message).ordinal

    /** 是否允许写入文件 sink；文件阈值独立于控制台阈值。 */
    fun shouldLogToFile(level: LogLevel): Boolean =
        fileEnabled && level.ordinal >= fileLevel.ordinal

    companion object {
        const val DEFAULT_FILE_PATH: String = "%plugin_folder%/logs/plumbot.log"
        const val DEFAULT_MAX_SIZE_MB: Long = 20L
        const val DEFAULT_MAX_FILES: Int = 5
        const val DEFAULT_RATE_LIMIT_WINDOW_SECONDS: Long = 300L
        const val DEFAULT_RATE_LIMIT_FIRST_N: Int = 1
        const val DEFAULT_RATE_LIMIT_SUMMARY_INTERVAL_SECONDS: Long = 300L

        val DEFAULT = LoggingConfig()

        private val MODULE_NAMES = listOf("render", "adapter", "filter")

        /**
         * 从平台配置解析日志段。
         *
         * 兼容策略：
         * - 有 logging 段时按新键读取，缺省值见 [LoggingConfig]；
         * - 没有 logging 段时，文件开关与 Hytale 控制台调试回退到旧 debug.enable，
         *   保证升级后的旧配置行为不变。
         */
        fun from(config: PlatformConfig, warn: ((String) -> Unit)? = null): LoggingConfig {
            val warned = mutableSetOf<String>()
            fun parseLevel(path: String, raw: String?, fallback: LogLevel): LogLevel {
                val value = raw?.trim()?.uppercase() ?: return fallback
                return runCatching { LogLevel.valueOf(value) }.getOrElse {
                    if (warned.add(path)) {
                        warn?.invoke("[PlumBot-Config] logging.$path 的级别 '$raw' 非法，已回退为 $fallback")
                    }
                    fallback
                }
            }

            val debugEnabled = config.getBoolean("debug", "enable")
            val consoleLevel = parseLevel(
                "console.level",
                config.getString("logging", "console", "level"),
                LogLevel.INFO
            )
            val moduleLevels = MODULE_NAMES.mapNotNull { module ->
                if (!config.contains("logging", "console", "modules", module)) {
                    null
                } else {
                    module to parseLevel(
                        "console.modules.$module",
                        config.getString("logging", "console", "modules", module),
                        consoleLevel
                    )
                }
            }.toMap()

            val fileEnabled = if (config.contains("logging", "file", "enabled")) {
                config.getBoolean("logging", "file", "enabled")
            } else {
                debugEnabled
            }
            val fileLevel = parseLevel(
                "file.level",
                config.getString("logging", "file", "level"),
                LogLevel.DEBUG
            )
            val configuredPath = config.getString("logging", "file", "path")
            val legacyPath = config.getString("debug", "file")
            val filePath = configuredPath?.takeIf { it.isNotBlank() }
                ?: legacyPath?.takeIf { it.isNotBlank() }
                ?: DEFAULT_FILE_PATH
            val maxSizeMb = config.getLong("logging", "file", "max_size_mb")
                .takeIf { it > 0L } ?: DEFAULT_MAX_SIZE_MB
            val maxFiles = config.getInteger("logging", "file", "max_files")
                .takeIf { it > 0 } ?: DEFAULT_MAX_FILES
            val rateLimitWindow = config.getLong("logging", "rate_limit", "window_seconds")
                .takeIf { it > 0L } ?: DEFAULT_RATE_LIMIT_WINDOW_SECONDS
            val rateLimitFirstN = config.getInteger("logging", "rate_limit", "first_n")
                .takeIf { it > 0 } ?: DEFAULT_RATE_LIMIT_FIRST_N
            val summaryInterval = config.getLong("logging", "rate_limit", "summary_interval_seconds")
                .takeIf { it > 0L } ?: DEFAULT_RATE_LIMIT_SUMMARY_INTERVAL_SECONDS
            val hytaleConsoleDebug = if (config.contains("logging", "hytale", "console_debug")) {
                config.getBoolean("logging", "hytale", "console_debug")
            } else {
                debugEnabled
            }

            return LoggingConfig(
                consoleLevel = consoleLevel,
                moduleLevels = moduleLevels,
                fileEnabled = fileEnabled,
                fileLevel = fileLevel,
                filePath = filePath,
                maxSizeMb = maxSizeMb,
                maxFiles = maxFiles,
                rateLimitWindowSeconds = rateLimitWindow,
                rateLimitFirstN = rateLimitFirstN,
                rateLimitSummaryIntervalSeconds = summaryInterval,
                hytaleConsoleDebug = hytaleConsoleDebug,
            )
        }
    }
}
