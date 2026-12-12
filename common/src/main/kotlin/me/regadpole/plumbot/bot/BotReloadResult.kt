// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

/**
 * 一次 Bot 热重载的结果。
 *
 * 命令层只依赖这个封闭结果类型，不直接接触 BotProvider 的锁和异常：
 * 预检失败、启动失败、异步异常都必须翻译成 Failed，让“失败原因”可见。
 */
sealed interface BotReloadResult {

    /** 本次请求对应的 Bot 类型（已规范化）。 */
    val type: String

    /** 配置未变化且当前连接可用：没有执行任何启停。 */
    data class Unchanged(override val type: String) : BotReloadResult

    /** 旧连接已停止（若存在），新实例已成功启动。 */
    data class Reloaded(
        val previousType: String?,
        override val type: String,
    ) : BotReloadResult

    /**
     * 重载失败。
     *
     * previousKept 为 true 表示旧连接没有被主动停止（预检阶段失败）；
     * 为 false 表示旧连接已经停止，而新实例未能启动。
     */
    data class Failed(
        override val type: String,
        val message: String,
        val previousKept: Boolean,
        val previousType: String? = null,
    ) : BotReloadResult
}
