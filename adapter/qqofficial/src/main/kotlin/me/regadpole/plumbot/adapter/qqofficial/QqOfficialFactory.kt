// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.PublicApi
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotCapability
import me.regadpole.plumbot.api.bot.BotFactory
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformType

/** QQ 官方机器人适配器工厂；三端共用，运行期不引入额外第三方库。 */
@PublicApi
object QqOfficialFactory : BotFactory {
    override val metadata: BotAdapterMetadata = BotAdapterMetadata(
        type = "qqofficial",
        displayName = "QQ 官方机器人",
        supportedPlatforms = setOf(PlatformType.BUKKIT, PlatformType.VELOCITY, PlatformType.HYTALE),
        requiredPlugins = emptySet(),
        capabilities = setOf(
            BotCapability.GROUP_MESSAGE_SEND,
            BotCapability.USER_MESSAGE_SEND,
            BotCapability.GROUP_MESSAGE_RECEIVE,
            BotCapability.GROUP_MEMBER_DECREASE_RECEIVE
        )
    )

    override fun create(context: PlatformContext): IBot {
        val config = try {
            QqOfficialConfig.from(context.config) { message -> context.log(LogLevel.WARN, "[QQ] " + message) }
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException(failure.message ?: "bot.qqofficial 配置无效", failure)
        }
        val missing = config.missingCredentials
        if (missing.isNotEmpty()) {
            throw IllegalStateException("bot.qqofficial 缺少必填配置：" + missing.joinToString(", "))
        }
        context.log(LogLevel.INFO, "[QQ] 启动 QQ 官方机器人（" + config.redactedSummary + "）")

        val transport = JdkQqOfficialHttpTransport(config)
        val retryPolicy = QqOfficialRetryPolicy(config)
        val tokens = QqOfficialAccessTokenProvider(config.appId, config.appSecret, transport, tokenUrl = config.tokenUrl, retryPolicy = retryPolicy)
        val openApi = QqOfficialOpenApi(
            config, transport, tokens,
            retryPolicy = retryPolicy,
            onWarning = { message -> context.log(LogLevel.WARN, "[QQ] " + message) }
        )
        val messages = QqOfficialOpenApiMessageApi(openApi)
        var adapterRef: QqOfficialAdapter? = null

        // 只申请真正使用的事件：群/单聊消息 1<<25、按钮交互 1<<26、群成员变更 1<<24。
        val intents = (1L shl 25) or (1L shl 26) or (1L shl 24)
        val gateway = QqOfficialGateway(
            session = QqOfficialGatewaySession(intents),
            socketFactory = JdkQqOfficialSocketFactory(config.requestTimeoutMs),
            gatewayUrlProvider = { openApi.gatewayUrl() },
            tokenProvider = { forceRefresh -> tokens.get(forceRefresh) },
            onEvent = { event -> adapterRef?.onGatewayEvent(event) },
            onState = { state -> adapterRef?.onGatewayState(state) },
            onDiagnostic = { message -> context.log(LogLevel.DEBUG, "[QQ] " + message) }
        )
        val adapter = QqOfficialAdapter(
            context = context,
            config = config,
            messages = messages,
            gatewayLoop = QqOfficialGatewayLoopImpl(gateway),
            keyboardEnabled = config.keyboardEnabled
        )
        adapterRef = adapter
        return adapter
    }
}
