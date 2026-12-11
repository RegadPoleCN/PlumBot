// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.PublicApi
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotCapability
import me.regadpole.plumbot.api.bot.BotFactory
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformType
import me.regadpole.plumbot.internal.LogLevel
import org.ntqqrev.saltify.SaltifyApplication
import org.ntqqrev.saltify.model.event.EventConnectionType

/**
 * Milky 适配器工厂。
 *
 * 关键约束：**本类不能持有 MilkyAdapter 之外任何 Saltify 类型的字段/属性**，且构造
 * SaltifyApplication 必须发生在 [MilkyLibraryLoader.ensure] 之后 —— Saltify 是
 * compileOnly 依赖，运行期由 Libby 注入。若直接 new 会抛 NoClassDefFoundError，
 * 而 BotProvider 只 catch (Exception)，整个插件会加载失败。
 */
@PublicApi
object MilkyFactory : BotFactory {

    override val metadata: BotAdapterMetadata = BotAdapterMetadata(
        type = "milky",
        displayName = "Milky",
        supportedPlatforms = setOf(PlatformType.BUKKIT, PlatformType.VELOCITY, PlatformType.HYTALE),
        requiredPlugins = emptySet(),
        capabilities = setOf(
            BotCapability.GROUP_MESSAGE_SEND,
            BotCapability.USER_MESSAGE_SEND,
            BotCapability.IMAGE_SEND,
            BotCapability.GROUP_MEMBER_QUERY,
            BotCapability.GROUP_MEMBER_CHECK,
            BotCapability.GROUP_MESSAGE_RECEIVE,
            BotCapability.GROUP_MEMBER_DECREASE_RECEIVE
        )
    )

    override fun create(context: PlatformContext): IBot {
        // 依赖未就绪时抛 IllegalStateException（不是 Error），BotProvider 会记录原因并回落 bot = null。
        MilkyLibraryLoader.ensure()
        context.log(LogLevel.DEBUG, "[Milky] Ktor 运行期校验通过：" + MilkyLibraryLoader.describeRuntime())

        val config = MilkyConfig.from(context.config)
        context.log(
            LogLevel.INFO,
            "[Milky] 连接 " + config.redactedBaseUrl + "（事件通道 " + (if (config.useSse) "SSE" else "WebSocket") +
                "，图片传输 " + config.imageTransport + "）"
        )

        val app = SaltifyApplication {
            connection {
                baseUrl = config.baseUrl
                if (config.accessToken.isNotEmpty()) accessToken = config.accessToken
                apiRequestTimeout = config.requestTimeoutMs
                events {
                    type = if (config.useSse) EventConnectionType.SSE else EventConnectionType.WebSocket
                    // SDK 默认只重试 5 次就进终态；PlumBot 的语义是"一直重连直到 shutdown"。
                    autoReconnect = config.autoReconnect
                    maxReconnectionAttempts = Int.MAX_VALUE
                    baseReconnectionInterval = 500L
                    maxReconnectionInterval = 10_000L
                }
            }
        }
        return MilkyAdapter(context, app, config, metadata)
    }
}
