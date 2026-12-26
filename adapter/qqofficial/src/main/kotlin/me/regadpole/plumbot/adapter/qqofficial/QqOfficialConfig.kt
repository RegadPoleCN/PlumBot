// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.platform.PlatformConfig
import java.net.URI

private fun maskQqOfficialAppId(value: String): String {
    val trimmed = value.trim()
    return when {
        trimmed.isEmpty() -> "<unset>"
        trimmed.length <= 4 -> "***"
        else -> trimmed.take(2) + "***" + trimmed.takeLast(2)
    }
}

/**
 * `bot.qqofficial` 段的强类型视图。
 *
 * 只保存协议客户端启动所必需的参数；AppSecret 是凭据，任何日志/诊断都不得回显它。
 * 这里对缺失/非法值只做安全回落，不在读取阶段抛异常：配置错误由工厂在 `create()`
 * 时转成带可读原因的 `IllegalStateException`，让 `BotProvider` 能记录并回落到无 bot 状态，
 * 而不是让整个插件加载失败。
 *
 * 托管能力（group_info、成员查询、bot_state、面板、菜单）默认关闭：它们需要平台审核或白名单。
 * 非法数值回落默认并通过 `warn` 回调报告一次（不包含任何凭据）。
 */
internal data class QqOfficialConfig(
    val appId: String,
    val appSecret: String,
    val sandbox: Boolean,
    val requestTimeoutMs: Long,
    /**
     * 是否启用内联键盘按钮。QQ 官方要求自定义键盘先通过平台审核，未审核的机器人只能发
     * 文本/Markdown；默认关闭，避免把平台拒绝包装成“发送失败”。开启后才向 BotUi 上报
     * 回调按钮能力。
     */
    val keyboardEnabled: Boolean = false,
    /** 显式覆盖的 HTTP API 根地址；空串使用 [apiBaseUrl] 的默认选择。 */
    val apiBaseUrlOverride: String = "",
    /** 显式覆盖的 token 地址；空串使用 [tokenUrl] 的默认推导。 */
    val tokenUrlOverride: String = "",
    val uploadTimeoutMs: Long = DEFAULT_UPLOAD_TIMEOUT_MS,
    val imagesEnabled: Boolean = true,
    val markdownImagesEnabled: Boolean = true,
    val imageMaxBytes: Int = DEFAULT_IMAGE_MAX_BYTES,
    val groupInfoEnabled: Boolean = false,
    val memberQueryEnabled: Boolean = false,
    val memberPreloadMaxPages: Int = DEFAULT_MEMBER_PRELOAD_MAX_PAGES,
    val botStateEnabled: Boolean = false,
    val nativePanelsEnabled: Boolean = false,
    val c2cMenuEnabled: Boolean = false,
    val c2cCommandsEnabled: Boolean = true,
    val proactiveGovernanceEnabled: Boolean = true,
    val proactiveBotQpm: Int = DEFAULT_PROACTIVE_BOT_QPM,
    val proactivePerRelationshipQpm: Int = DEFAULT_PROACTIVE_PER_RELATIONSHIP_QPM,
    val proactivePerGroupDaily: Int = DEFAULT_PROACTIVE_PER_GROUP_DAILY,
    val proactivePerFriendDaily: Int = DEFAULT_PROACTIVE_PER_FRIEND_DAILY,
    val proactiveQuietHoursEnabled: Boolean = true,
    val atAllDailyLimit: Int = DEFAULT_AT_ALL_DAILY_LIMIT,
    val eventDedupeTtlMs: Long = DEFAULT_EVENT_DEDUPE_TTL_MS,
    val eventDedupeMaxEntries: Int = DEFAULT_EVENT_DEDUPE_MAX_ENTRIES,
    val retryMaxAttempts: Int = DEFAULT_RETRY_MAX_ATTEMPTS,
    val retryBaseDelayMs: Long = DEFAULT_RETRY_BASE_DELAY_MS,
    val retryMaxDelayMs: Long = DEFAULT_RETRY_MAX_DELAY_MS,
    val retryJitterRatio: Double = DEFAULT_RETRY_JITTER_RATIO
) {
    /** 实际使用的 HTTP API 根地址（已去尾斜杠）。 */
    val apiBaseUrl: String
        get() = apiBaseUrlOverride.ifEmpty {
            if (sandbox) LEGACY_SANDBOX_API_BASE else PRODUCTION_API_BASE
        }

    /** 实际使用的 AppAccessToken 地址。 */
    val tokenUrl: String
        get() = tokenUrlOverride.ifEmpty { apiBaseUrl + "/app/getAppAccessToken" }

    /** 沙箱且没有显式 api_base_url：正在使用文档未给出的历史兼容域，启动时必须 WARN。 */
    val usesLegacySandboxDefault: Boolean
        get() = sandbox && apiBaseUrlOverride.isEmpty()

    /** 凭证是否齐全；工厂据此拒绝启动并给出缺失项，不打印 secret。 */
    val missingCredentials: List<String>
        get() = buildList {
            if (appId.isBlank()) add("app_id")
            if (appSecret.isBlank()) add("app_secret")
        }

    /** 日志用开关摘要；所有值都是非敏感开关。 */
    val switchSummary: String
        get() = "keyboard=" + keyboardEnabled +
            ",images=" + imagesEnabled +
            ",markdownImages=" + markdownImagesEnabled +
            ",groupInfo=" + groupInfoEnabled +
            ",memberQuery=" + memberQueryEnabled +
            ",botState=" + botStateEnabled +
            ",panels=" + nativePanelsEnabled +
            ",menu=" + c2cMenuEnabled +
            ",c2cCommands=" + c2cCommandsEnabled +
            ",proactiveGovernance=" + proactiveGovernanceEnabled +
            ",quietHours=" + proactiveQuietHoursEnabled

    /** 日志用：环境、掩码后的应用 ID、网关 intent 与开关摘要，永远不会包含 AppSecret。 */
    val redactedSummary: String
        get() = (if (sandbox) "sandbox" else "production") + ", app_id=" + maskQqOfficialAppId(appId) +
            ", intents=" + DEFAULT_GATEWAY_INTENTS + ", " + switchSummary

    companion object {
        const val PRODUCTION_API_BASE = "https://api.bot.qq.com"
        const val LEGACY_SANDBOX_API_BASE = "https://sandbox.api.sgroup.qq.com"
        const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
        const val DEFAULT_UPLOAD_TIMEOUT_MS = 30_000L
        const val DEFAULT_IMAGE_MAX_BYTES = 5_242_880
        const val MAX_IMAGE_MAX_BYTES = 20_971_520
        const val DEFAULT_MEMBER_PRELOAD_MAX_PAGES = 10
        const val DEFAULT_PROACTIVE_BOT_QPM = 30
        const val DEFAULT_PROACTIVE_PER_RELATIONSHIP_QPM = 20
        const val DEFAULT_PROACTIVE_PER_GROUP_DAILY = 1000
        const val DEFAULT_PROACTIVE_PER_FRIEND_DAILY = 1000
        const val DEFAULT_AT_ALL_DAILY_LIMIT = 1
        const val DEFAULT_EVENT_DEDUPE_TTL_MS = 3_600_000L
        const val DEFAULT_EVENT_DEDUPE_MAX_ENTRIES = 10_000
        const val DEFAULT_RETRY_MAX_ATTEMPTS = 3
        const val DEFAULT_RETRY_BASE_DELAY_MS = 1_000L
        const val DEFAULT_RETRY_MAX_DELAY_MS = 30_000L
        const val DEFAULT_RETRY_JITTER_RATIO = 0.2
        const val DEFAULT_GATEWAY_INTENTS: Long = (1L shl 25) or (1L shl 26) or (1L shl 24)
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")

        fun from(config: PlatformConfig, warn: (String) -> Unit = {}): QqOfficialConfig {
            fun bool(key: String, default: Boolean): Boolean =
                if (config.contains("bot", "qqofficial", key)) config.getBoolean("bot", "qqofficial", key) else default

            fun long(key: String, default: Long, valid: (Long) -> Boolean = { it > 0L }): Long {
                if (!config.contains("bot", "qqofficial", key)) return default
                val value = config.getLong("bot", "qqofficial", key)
                if (valid(value)) return value
                warn("bot.qqofficial." + key + " 非法，使用默认值 " + default)
                return default
            }

            fun int(key: String, default: Int, valid: (Int) -> Boolean = { it > 0 }): Int {
                if (!config.contains("bot", "qqofficial", key)) return default
                val value = config.getInteger("bot", "qqofficial", key)
                if (valid(value)) return value
                warn("bot.qqofficial." + key + " 非法，使用默认值 " + default)
                return default
            }

            val timeout = config.getLong("bot", "qqofficial", "request_timeout_ms")
                .takeIf { it > 0 }
                ?: DEFAULT_REQUEST_TIMEOUT_MS

            val apiOverride = normalizeEndpoint(
                config.getString("bot", "qqofficial", "api_base_url").orEmpty().trim(),
                "api_base_url"
            )
            val tokenOverride = normalizeEndpoint(
                config.getString("bot", "qqofficial", "token_url").orEmpty().trim(),
                "token_url"
            )

            val retryBase = long("retry_base_delay_ms", DEFAULT_RETRY_BASE_DELAY_MS)
            val retryMax = long("retry_max_delay_ms", DEFAULT_RETRY_MAX_DELAY_MS) { it > 0L }
            val retryMaxNormalized = if (retryMax < retryBase) {
                warn("bot.qqofficial.retry_max_delay_ms 小于 retry_base_delay_ms，使用默认值 " + DEFAULT_RETRY_MAX_DELAY_MS)
                DEFAULT_RETRY_MAX_DELAY_MS
            } else retryMax

            val jitter: Double = config.getDoubleOrNull("bot", "qqofficial", "retry_jitter_ratio") ?: DEFAULT_RETRY_JITTER_RATIO
            val jitterNormalized = if (jitter in 0.0..1.0) jitter else {
                warn("bot.qqofficial.retry_jitter_ratio 非法，使用默认值 " + DEFAULT_RETRY_JITTER_RATIO)
                DEFAULT_RETRY_JITTER_RATIO
            }

            val configValue = QqOfficialConfig(
                appId = config.getString("bot", "qqofficial", "app_id").orEmpty().trim(),
                appSecret = config.getString("bot", "qqofficial", "app_secret").orEmpty().trim(),
                sandbox = bool("sandbox", false),
                requestTimeoutMs = timeout,
                keyboardEnabled = bool("keyboard_enabled", false),
                apiBaseUrlOverride = apiOverride,
                tokenUrlOverride = tokenOverride,
                uploadTimeoutMs = long("upload_timeout_ms", DEFAULT_UPLOAD_TIMEOUT_MS),
                imagesEnabled = bool("images_enabled", true),
                markdownImagesEnabled = bool("markdown_images_enabled", true),
                imageMaxBytes = int("image_max_bytes", DEFAULT_IMAGE_MAX_BYTES) { it in 1..MAX_IMAGE_MAX_BYTES },
                groupInfoEnabled = bool("group_info_enabled", false),
                memberQueryEnabled = bool("member_query_enabled", false),
                memberPreloadMaxPages = int("member_preload_max_pages", DEFAULT_MEMBER_PRELOAD_MAX_PAGES) { it in 1..100 },
                botStateEnabled = bool("bot_state_enabled", false),
                nativePanelsEnabled = bool("native_panels_enabled", false),
                c2cMenuEnabled = bool("c2c_menu_enabled", false),
                c2cCommandsEnabled = bool("c2c_commands_enabled", true),
                proactiveGovernanceEnabled = bool("proactive_governance_enabled", true),
                proactiveBotQpm = int("proactive_bot_qpm", DEFAULT_PROACTIVE_BOT_QPM),
                proactivePerRelationshipQpm = int("proactive_per_relationship_qpm", DEFAULT_PROACTIVE_PER_RELATIONSHIP_QPM),
                proactivePerGroupDaily = int("proactive_per_group_daily", DEFAULT_PROACTIVE_PER_GROUP_DAILY),
                proactivePerFriendDaily = int("proactive_per_friend_daily", DEFAULT_PROACTIVE_PER_FRIEND_DAILY),
                proactiveQuietHoursEnabled = bool("proactive_quiet_hours_enabled", true),
                atAllDailyLimit = int("at_all_daily_limit", DEFAULT_AT_ALL_DAILY_LIMIT) { it >= 0 },
                eventDedupeTtlMs = long("event_dedupe_ttl_ms", DEFAULT_EVENT_DEDUPE_TTL_MS),
                eventDedupeMaxEntries = int("event_dedupe_max_entries", DEFAULT_EVENT_DEDUPE_MAX_ENTRIES),
                retryMaxAttempts = int("retry_max_attempts", DEFAULT_RETRY_MAX_ATTEMPTS) { it in 1..10 },
                retryBaseDelayMs = retryBase,
                retryMaxDelayMs = retryMaxNormalized,
                retryJitterRatio = jitterNormalized
            )
            if (configValue.usesLegacySandboxDefault) {
                warn("沙箱域名为历史兼容值，请以开放平台当前文档为准或配置 api_base_url")
            }
            return configValue
        }

        /**
         * 非空 URL：必须 https 且 host 非空；仅回环主机允许 http（本地 mock）。
         * 返回去掉末尾斜杠的规范值；空串返回空串。非法抛 IllegalArgumentException（不打印凭据）。
         */
        private fun normalizeEndpoint(raw: String, field: String): String {
            if (raw.isEmpty()) return ""
            val uri = try { URI(raw) } catch (_: Exception) { null }
            val scheme = uri?.scheme?.lowercase()
            val host = uri?.host
            val allowedScheme = scheme == "https" || (scheme == "http" && host in LOOPBACK_HOSTS)
            if (uri == null || !allowedScheme || host.isNullOrBlank() || uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
                throw IllegalArgumentException("bot.qqofficial." + field + " 无效：必须为 https URL（仅回环测试允许 http）")
            }
            return raw.trimEnd('/')
        }
    }
}
