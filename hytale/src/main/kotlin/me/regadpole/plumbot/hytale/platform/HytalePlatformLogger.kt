// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.hytale.platform

import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformLogger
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

    override fun log(level: LogLevel, message: String) {
        val line = HytaleLogMapping.map(level, message, debugProvider.isEnabled)
        // debug.log 只收 DEBUG/TRACE（与旧行为一致）；DebugProvider 自身在未启用时忽略。
        if (line.appendToDebugFile) debugProvider.log(message)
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
