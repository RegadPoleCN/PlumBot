// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.hytale.platform

import me.regadpole.plumbot.api.platform.LogLevel

/**
 * Hytale 宿主控制台可用的级别：只保留 [HytalePlatformLogger.log] 会分发的 5 档，
 * 不带 OFF/ALL/CONFIG 之类的管理级别，避免与 JUL 的开放集合混同。
 */
internal enum class HytaleConsoleLevel { FINEST, FINE, INFO, WARNING, SEVERE }

/** 一条已定级的日志：级别 + 最终落到宿主的文本。 */
internal data class HytaleLogLine(
    val level: HytaleConsoleLevel,
    val text: String
)

/**
 * 平台 [LogLevel] → Hytale 宿主日志的映射。
 *
 * 背景：HytaleLogger 默认只把 **INFO 及以上** 打到控制台，旧实现把 DEBUG/TRACE 映射成
 * atFine()，于是 debug.enable=true 打开后控制台仍一行调试日志都看不到。
 *
 * - debug 开启：DEBUG/TRACE 用 INFO 输出并加 [DEBUG] / [TRACE] 前缀，一眼能看出
 *   是调试级别而不是被降级的正常日志；
 * - debug 关闭：保持 FINE/FINEST，交给宿主级别设置决定，默认不可见但不污染控制台；
 *
 * 是否写入 `debug.log` **不由本函数决定**，而是由 `logging.file.level` 统一裁决（见
 * [HytalePlatformLogger.log]）——配置项必须是唯一真相，否则会出现「用户设了 file.level=INFO
 * 但 INFO 反而写不进文件」这种自相矛盾的行为。
 *
 * 刻意做成不依赖任何 Hytale 类型的纯函数，才能在 :hytale:test 里断言（宿主 jar 是
 * compileOnly，测试运行期不可见）。
 */
internal object HytaleLogMapping {

    fun map(level: LogLevel, message: String, debugEnabled: Boolean): HytaleLogLine = when (level) {
        LogLevel.TRACE -> if (debugEnabled) {
            HytaleLogLine(HytaleConsoleLevel.INFO, "[TRACE] $message")
        } else {
            HytaleLogLine(HytaleConsoleLevel.FINEST, message)
        }

        LogLevel.DEBUG -> if (debugEnabled) {
            HytaleLogLine(HytaleConsoleLevel.INFO, "[DEBUG] $message")
        } else {
            HytaleLogLine(HytaleConsoleLevel.FINE, message)
        }

        LogLevel.INFO -> HytaleLogLine(HytaleConsoleLevel.INFO, message)
        LogLevel.WARN -> HytaleLogLine(HytaleConsoleLevel.WARNING, message)
        LogLevel.ERROR,
        LogLevel.FATAL -> HytaleLogLine(HytaleConsoleLevel.SEVERE, message)
    }
}
