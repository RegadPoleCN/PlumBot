// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.api.bot.BotState

/** 最近一次 Bot 失败的来源分类。 */
enum class BotFailureSource(val label: String) {
    STARTUP("启动"),
    RELOAD("重载"),
    CONFIG("配置"),
    RUNTIME("运行时")
}

/** 最近一次 Bot 失败的快照。消息只保留首行，避免把堆栈塞进命令输出。 */
data class BotFailureInfo(
    val source: BotFailureSource,
    val type: String,
    val message: String,
    val atMillis: Long,
)

/**
 * /plumbot status 与群内状态卡共享的 Bot 只读快照。
 *
 * type / displayName 为 null 表示当前没有 Bot 实例；state 此时为 BotState.INIT。
 */
data class BotStatusSnapshot(
    val type: String?,
    val displayName: String?,
    val state: BotState,
    val lastFailure: BotFailureInfo?,
)
