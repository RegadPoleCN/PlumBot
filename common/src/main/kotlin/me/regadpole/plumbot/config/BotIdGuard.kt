// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.toLegacyLongOrNull

/**
 * 启动期的标识配置体检。
 *
 * 之所以要单独校验：`PlatformConfig.getIdList` 会静默丢弃空项与超长项（接口层没有日志器），
 * 用户只看到「配置没生效」却不知道原因。这里按 [BotConfigIds.ID_LIST_PATHS] 读**原始**字符串列表
 * （绕过 getIdList），逐项报告可定位的问题；真正的读取仍由各消费点的语义访问器完成。
 *
 * 只告警、不阻断启动——配置错误不应让整个插件无法加载；唯一例外是 MiraiMC 的 botId 非数字，
 * 由适配器在 doStart 里 fail-closed（机器人保持离线并记 ERROR）。
 */
object BotIdGuard {

    /**
     * @param warn 接收告警文本的回调（插件启动时接到平台日志）
     */
    fun validate(config: PlatformConfig, warn: (String) -> Unit) {
        BotConfigIds.ID_LIST_PATHS.forEach { path ->
            val label = path.joinToString(".")
            config.getStringList(*path).forEachIndexed { index, raw ->
                val value = raw?.trim().orEmpty()
                when {
                    value.isEmpty() ->
                        warn("[PlumBot-Config] " + label + " 第 " + (index + 1) + " 项为空，读取时会被忽略。")

                    value.length > BotIds.MAX_ID_LENGTH ->
                        warn("[PlumBot-Config] " + label + " 第 " + (index + 1) + " 项超过 " + BotIds.MAX_ID_LENGTH + " 个字符，读取时会被忽略。")
                }
            }
        }

        val botId = config.getString("bot", "miraimc", "botId")
        if (!botId.isNullOrBlank() && botId.toLegacyLongOrNull() == null) {
            warn("[PlumBot-Config] bot.miraimc.botId「" + botId + "」无法解析为数字，MiraiMC 机器人将保持离线。")
        }
    }
}
