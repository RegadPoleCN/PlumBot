// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.miraimc

import me.regadpole.plumbot.api.BotIds

/**
 * MiraiMC 平台事件到 common 事件总线的群号路由。
 *
 * 平台模块的 Listener 事件对象难以在单测里构造，这里把"归一化 + 是否互通群"的纯逻辑抽出来，
 * 保证非互通群被静默跳过、18 位雪花群号不会被数值化截断。
 */
object MiraiGroupRouter {

    fun route(rawGroupId: Long, isInteropGroup: (String) -> Boolean): String? {
        val groupId = BotIds.normalize(rawGroupId.toString()) ?: return null
        return groupId.takeIf(isInteropGroup)
    }
}
