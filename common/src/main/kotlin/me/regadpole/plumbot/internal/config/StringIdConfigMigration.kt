// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.config

import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.config.BotConfigIds
import org.spongepowered.configurate.CommentedConfigurationNode

/**
 * config_version 2 -> 3：把标识类配置从 YAML 数字改写成字符串，并做与 [BotIds.normalize]
 * 一致的归一化（trim、纯数字去前导零、全零保留 "0"）。
 *
 * 只处理四类键：groups / admins / feature.remote_console.groups / bot.miraimc.botId；
 * 空项与超长项从列表中移除（启动时 [me.regadpole.plumbot.config.BotIdGuard] 会对未迁移的
 * 同类问题给出告警）。无变化时返回 false，保证重复执行幂等。
 */
internal object StringIdConfigMigration : ConfigMigration {

    override val fromVersion: Int = 2

    override fun migrate(root: CommentedConfigurationNode): Boolean {
        var modified = false
        BotConfigIds.ID_LIST_PATHS.forEach { path ->
            if (normalizeIdList(root, path)) modified = true
        }
        if (normalizeBotId(root)) modified = true
        return modified
    }

    private fun normalizeIdList(root: CommentedConfigurationNode, path: Array<String>): Boolean {
        val node = root.node(*path)
        if (node.virtual()) return false

        val children = node.childrenList()
        if (children.isEmpty()) return false

        val before = children.map { it.raw() }
        val after = before.mapNotNull { raw ->
            if (raw == null) null else BotIds.normalize(raw.toString())
        }

        // 只有「全部原本就是字符串且归一化后完全一致」才算无需改写；数字节点必须落成字符串。
        val unchanged = before.size == after.size && before.indices.all { i ->
            val raw = before[i]
            raw is String && raw == after[i]
        }
        if (unchanged) return false

        node.set(after)
        return true
    }

    private fun normalizeBotId(root: CommentedConfigurationNode): Boolean {
        val node = root.node("bot", "miraimc", "botId")
        if (node.virtual()) return false

        val raw = node.raw() ?: return false
        val normalized = BotIds.normalize(raw.toString()) ?: return false
        if (raw is String && raw == normalized) return false

        node.set(normalized)
        return true
    }
}
