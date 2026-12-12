// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.config.YamlConfigurator

/**
 * Bot 配置指纹：只覆盖 bot.type 与当前类型的配置子段。
 *
 * 注释、缩进、同文件其他段的变化都不应触发 Bot 重连，因此不能直接哈希整个 config.yml；
 * 这里用 Configurate 解析后的原始值生成稳定文本。
 */
object BotConfigSnapshot {

    fun fingerprint(config: YamlConfigurator): String {
        val type = (config.getString("bot", "type") ?: "onebot")
            .trim()
            .lowercase()
            .ifBlank { "onebot" }
        val section = config.getNode("bot", type).raw()?.toString() ?: ""
        return type + "|" + section
    }
}
