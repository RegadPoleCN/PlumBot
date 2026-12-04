// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import me.regadpole.plumbot.api.StableApi

/**
 * PlumBot 唯一的日志出口。
 *
 * 业务代码只依赖本接口；有 [PlatformContext] 时上下文本身就是 PlatformLogger，
 * 没有上下文的对象在构造时注入同一个平台实现实例。接口不持有全局单例，
 * 也不提供 install/clear 生命周期。
 */
@StableApi
fun interface PlatformLogger {
    fun log(level: LogLevel, message: String)

    fun debug(message: String) = log(LogLevel.DEBUG, message)
    fun info(message: String) = log(LogLevel.INFO, message)
    fun warn(message: String) = log(LogLevel.WARN, message)
    fun error(message: String) = log(LogLevel.ERROR, message)
}
