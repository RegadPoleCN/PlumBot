// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.server

import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.config.Messages
import me.regadpole.plumbot.config.getGroups

/**
 * 被拒玩家看到的加群引导文案，三平台共用。
 *
 * 内部读取互通群列表：用「、」连接成人读格式，而不是 List.toString() 的
 * `[123, 456]` 括号逗号形。把「读配置」收在这里，调用方只负责平台下发。
 */
object KickTexts {

    fun kickServer(config: PlatformConfig): String =
        Messages.kickServer.replace("%groups%", config.getGroups().joinToString("、"))
}
