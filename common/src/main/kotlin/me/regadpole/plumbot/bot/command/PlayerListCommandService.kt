// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.config.Messages
import me.regadpole.plumbot.database.DatabaseProvider
import me.regadpole.plumbot.render.AvatarBlend
import me.regadpole.plumbot.render.AvatarComposeRequest
import me.regadpole.plumbot.render.AvatarLayer
import me.regadpole.plumbot.render.RenderPortal
import me.regadpole.plumbot.render.RenderRoute

/**
 * 在线人数指令：组装玩家列表载荷并交给渲染门户出图。载荷在渲染协程内构建（玩家名、
 * 绑定 QQ、头像都在此刻读取）；纯文本降级复用同一份投影，正文与列表数据同源。
 */
class PlayerListCommandService(private val service: BotCommandService) {

    fun list(message: String, groupId: String, userId: String) {
        val players = service.context.playerService.listPlayers()

        val fallback = service.render(
            Messages.playerList,
            "%player_list%" to service.context.playerService.listPlayerString(),
            "%player_num%" to players.size.toString()
        )

        // 头像由服务端预取/合成并写入磁盘缓存，浏览器只收成品 data URL，
        // 渲染耗时与外部头像服务抖动解耦。
        service.sendCard(
            groupId = groupId,
            route = RenderRoute.PLAYER_LIST,
            text = fallback,
            title = "在线玩家"
        ) { portal ->
            // 一次批量取回全部绑定（键=玩家名原样）：此前逐个 getBindByName，N 名玩家 = N 次 DB 往返。
            val bindQq = DatabaseProvider.getBindUserIdsByNames(players)
            mapOf(
                "total" to players.size,
                "players" to players.map { name ->
                    val qq = bindQq[name]
                    mapOf(
                        "name" to name,
                        "boundQq" to qq,
                        "avatarUrl" to resolveAvatar(portal, name, qq)
                    )
                }
            )
        }
    }

    /**
     * 头像解析顺序（五级漏斗）：① 皮肤插件 ② GameProfile 纹理 ③ 正版皮肤源（以上由门户完成：
     * 服务端裁头 + 缓存）④ 平台原生外观图层（Hytale 部件化皮肤，服务端合成）
     * ⑤ 绑定 QQ 头像（服务端预取并缓存）；仍不可用返回 null，交由前端占位图。
     */
    private suspend fun resolveAvatar(portal: RenderPortal, playerName: String, qq: String?): String? {
        // ①–③ 皮肤漏斗
        runCatching { portal.resolveSkinAvatar(playerName) }.getOrNull()?.let { return it }

        // ④ 平台原生外观图层
        val platformLayers = runCatching {
            service.context.playerService.resolveAvatarLayers(playerName)
        }.getOrDefault(emptyList())

        if (platformLayers.isNotEmpty()) {
            val composed = runCatching {
                portal.composeAvatar(
                    AvatarComposeRequest(
                        cacheKey = "platform:$playerName",
                        layers = platformLayers.map { layer ->
                            AvatarLayer(
                                png = layer.png,
                                blend = if (layer.blend.equals("multiply", ignoreCase = true)) {
                                    AvatarBlend.MULTIPLY
                                } else {
                                    AvatarBlend.NORMAL
                                },
                                color = layer.color
                            )
                        }
                    )
                )
            }.getOrNull()
            if (composed != null) return composed
        }

        // ⑤ 绑定 QQ 头像
        return qq?.let { buildQqAvatarUrl(portal, it) }
    }

    /** 优先返回预取后的 data URL；预取失败则回退为原始链接（前端仍可自行加载）。 */
    private suspend fun buildQqAvatarUrl(portal: RenderPortal, qq: String): String {
        val url = "https://q1.qlogo.cn/g?b=qq&nk=$qq&s=640"
        return runCatching { portal.fetchAvatarAsDataUrl("qq:$qq", url) }.getOrNull() ?: url
    }
}
