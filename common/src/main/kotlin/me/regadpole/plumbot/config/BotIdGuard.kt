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

                    // 非纯数字：读取层会原样保留（BotIds.normalize 不转换），但所有出站
                    // 发送都要走 toLegacyLongOrNull()，必然失败。放在启动期提示一次，
                    // 比运行时每条消息打一行 WARN 更省控制台，也更容易定位到配置行。
                    !BotIds.isNumeric(value) ->
                        warn("[PlumBot-Config] " + label + " 第 " + (index + 1) + " 项「" + value + "」不是纯数字，发送时会被拒绝。")
                }
            }
        }

        val botId = config.getString("bot", "miraimc", "botId")
        if (!botId.isNullOrBlank() && botId.toLegacyLongOrNull() == null) {
            warn("[PlumBot-Config] bot.miraimc.botId「" + botId + "」无法解析为数字，MiraiMC 机器人将保持离线。")
        }

        // Milky 的三条：都是"能连上但一定出问题"的配置，启动期提示一次比运行期逐条报错更省控制台。
        // 与其他体检一样只告警不阻断——协议端没起来不该让整个插件加载失败。
        val baseUrl = config.getString("bot", "milky", "base_url").orEmpty().trim()
        if (baseUrl.contains("://")) {
            // 裸 host:port 是合法的：MilkyConfig.normalizeBaseUrl() 会自动补 http://。
            // 只有显式写了非 http/https 协议（ws://、ftp:// 等）才必然连不上。
            val scheme = baseUrl.substringBefore("://")
            if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
                warn(
                    "[PlumBot-Config] bot.milky.base_url「" + baseUrl + "」协议「" +
                        scheme.ifBlank { "未知" } + "」不是 http/https，Milky 将无法连接。"
                )
            }
        }

        val accessToken = config.getString("bot", "milky", "access_token")
        if (!accessToken.isNullOrBlank() && accessToken.any { it.isWhitespace() }) {
            warn("[PlumBot-Config] bot.milky.access_token 含空白字符，多半是从文档复制时带进了换行，鉴权会失败。")
        }

        val imageMaxBytes = config.getString("bot", "milky", "image_max_bytes")
        val imageMaxBytesValue = imageMaxBytes?.trim()?.toLongOrNull()
        if (imageMaxBytesValue != null && imageMaxBytesValue <= 0L) {
            warn(
                "[PlumBot-Config] bot.milky.image_max_bytes 为 " + imageMaxBytesValue +
                    "，不是正数，Milky 将回落默认值 2 MB（2097152 字节）。"
            )
        }
    }
}
