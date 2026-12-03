// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.api.platform.PlatformConfig

/**
 * 标识类配置项的**唯一**语义入口。
 *
 * [PlatformConfig] 只保留类型原语（[PlatformConfig.getId] / [PlatformConfig.getIdList]），
 * 业务键（groups / admins / remote_console.groups）与「是否互通」判断收敛在这里：
 * 平台层与适配器不再出现配置键字面量，改键名时只需动一处。
 */
object BotConfigIds {

    internal val GROUPS_PATH: Array<String> = arrayOf("groups")
    internal val ADMINS_PATH: Array<String> = arrayOf("admins")
    internal val REMOTE_CONSOLE_GROUPS_PATH: Array<String> = arrayOf("feature", "remote_console", "groups")

    /** 所有「平台 ID 列表」配置项，供迁移与启动校验统一遍历。 */
    val ID_LIST_PATHS: List<Array<String>> = listOf(
        GROUPS_PATH,
        ADMINS_PATH,
        REMOTE_CONSOLE_GROUPS_PATH
    )
}

/** 机器人响应的群 / 频道列表（已按 [BotIds.normalize] 归一化并过滤非法项）。 */
fun PlatformConfig.getGroups(): List<String> = getIdList(*BotConfigIds.GROUPS_PATH)

/** 事件所属会话是否在互通列表内；两边都按 [BotIds.normalize] 归一化后比较。 */
fun PlatformConfig.isInteropGroup(rawId: String): Boolean {
    val normalized = BotIds.normalize(rawId) ?: return false
    return getGroups().any { it == normalized }
}

/** 可执行管理指令的账号列表。 */
fun PlatformConfig.getAdmins(): List<String> = getIdList(*BotConfigIds.ADMINS_PATH)

/** 是否为管理员账号；按归一化后的字符串比较。 */
fun PlatformConfig.isAdminId(rawId: String): Boolean {
    val normalized = BotIds.normalize(rawId) ?: return false
    return getAdmins().any { it == normalized }
}

/** 允许使用远程控制台的群 / 频道列表；留空表示所有互通会话均可（由调用方判断）。 */
fun PlatformConfig.getRemoteConsoleGroups(): List<String> = getIdList(*BotConfigIds.REMOTE_CONSOLE_GROUPS_PATH)

/** 当前群 / 频道是否允许使用远程控制台。 */
fun PlatformConfig.isRemoteConsoleGroup(rawId: String): Boolean {
    val normalized = BotIds.normalize(rawId) ?: return false
    return getRemoteConsoleGroups().any { it == normalized }
}
