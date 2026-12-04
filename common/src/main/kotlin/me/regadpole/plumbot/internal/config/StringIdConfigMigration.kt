// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.config

import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.api.platform.PlatformLogger
import me.regadpole.plumbot.config.BotConfigIds
import org.spongepowered.configurate.CommentedConfigurationNode

/**
 * config_version 2 -> 3：把标识类配置从 YAML 数字改写成字符串，并做与 [BotIds.normalize]
 * 一致的归一化（trim、纯数字去前导零、全零保留 "0"）。
 *
 * 只处理四类键：groups / admins / feature.remote_console.groups / bot.miraimc.botId；
 * 空项与超长项从列表中移除并逐项 WARN（记录路径、序号、原因与迁移前后数量，不打印账号列表）。
 * 无变化时返回 false，保证重复执行幂等。
 */
internal object StringIdConfigMigration : ConfigMigration {

    override val fromVersion: Int = 2

    override fun migrate(root: CommentedConfigurationNode, logger: PlatformLogger?): Boolean {
        var modified = false
        BotConfigIds.ID_LIST_PATHS.forEach { path ->
            if (normalizeIdList(root, path, logger)) modified = true
        }
        if (normalizeBotId(root)) modified = true
        return modified
    }

    private fun normalizeIdList(root: CommentedConfigurationNode, path: Array<String>, logger: PlatformLogger?): Boolean {
        val node = root.node(*path)
        if (node.virtual()) return false

        val children = node.childrenList()
        if (children.isEmpty()) return false

        val before = children.map { it.raw() }
        val after = mutableListOf<String>()
        val removed = mutableListOf<Pair<Int, String>>()
        before.forEachIndexed { index, raw ->
            val normalized = raw?.let { BotIds.normalize(it.toString()) }
            if (normalized == null) {
                val reason = when {
                    raw == null || raw.toString().isBlank() -> "为空"
                    raw.toString().trim().length > BotIds.MAX_ID_LENGTH -> "超过 ${BotIds.MAX_ID_LENGTH} 个字符"
                    else -> "无法归一化"
                }
                removed += (index + 1) to reason
            } else {
                after += normalized
            }
        }
        removed.forEach { (position, reason) ->
            logger?.warn(
                "[PlumBot] 配置迁移 ${path.joinToString(".")} 第 $position 项$reason，已移除" +
                    "（迁移前 ${before.size} 项，迁移后 ${after.size} 项）"
            )
        }

        // 只有「全部原本就是字符串且归一化后完全一致」才算无需改写；数字节点必须落成字符串。
        val unchanged = before.size == after.size && before.indices.all { i ->
            val raw = before[i]
            raw is String && raw == after[i]
        }
        if (unchanged) return false

        logger?.info("[PlumBot] 配置迁移 " + path.joinToString(".") + "：" + before.size + " -> " + after.size + " 项")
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
