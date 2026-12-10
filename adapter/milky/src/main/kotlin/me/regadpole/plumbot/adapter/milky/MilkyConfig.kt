// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.platform.PlatformConfig

/**
 * bot.milky 段的强类型视图。
 *
 * 单独抽出来是为了让 `MilkyFactoryConfigTest` 能在没有 Saltify 运行时的情况下验证
 * 每一项的读取、默认值与归一化（尤其 event 的 websocket/sse 与 image_transport 的
 * base64/file 两处枚举式取值：配错必须回落到默认值而不是让工厂抛异常）。
 */
internal data class MilkyConfig(
    val baseUrl: String,
    val accessToken: String,
    val useSse: Boolean,
    val autoReconnect: Boolean,
    val requestTimeoutMs: Long,
    val imageTransport: String,
    val imageMaxBytes: Long
) {
    val imageTransportIsFile: Boolean get() = imageTransport.equals("file", ignoreCase = true)

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:3010"
        const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
        const val DEFAULT_IMAGE_MAX_BYTES = 2_097_152L

        /**
         * 从配置读取。任何一项缺失或非法都回落到默认值 —— 配置错误由 BotIdGuard 在启动时
         * 统一告警，工厂不做二次校验，避免"配错就起不来"。
         */
        fun from(config: PlatformConfig): MilkyConfig {
            val baseUrl = config.getString("bot", "milky", "base_url")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_BASE_URL
            val token = config.getString("bot", "milky", "access_token").orEmpty()
            val event = config.getString("bot", "milky", "event").orEmpty().trim()
            val transport = config.getString("bot", "milky", "image_transport").orEmpty().trim()
            val timeout = config.getLong("bot", "milky", "request_timeout_ms")
                .takeIf { it > 0 }
                ?: DEFAULT_REQUEST_TIMEOUT_MS
            val maxBytes = config.getLong("bot", "milky", "image_max_bytes")
                .takeIf { it > 0 }
                ?: DEFAULT_IMAGE_MAX_BYTES
            return MilkyConfig(
                baseUrl = normalizeBaseUrl(baseUrl),
                accessToken = token,
                useSse = event.equals("sse", ignoreCase = true),
                autoReconnect = config.getBoolean("bot", "milky", "auto_reconnect"),
                requestTimeoutMs = timeout,
                imageTransport = if (transport.equals("file", ignoreCase = true)) "file" else "base64",
                imageMaxBytes = maxBytes
            )
        }

        /** 与 OneBotFactory 一致：允许用户只写 host:port。 */
        internal fun normalizeBaseUrl(raw: String): String =
            if (raw.contains("://")) raw else "http://" + raw
    }
}
