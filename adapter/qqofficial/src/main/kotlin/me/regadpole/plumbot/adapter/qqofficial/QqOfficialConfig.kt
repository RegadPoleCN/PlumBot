// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.platform.PlatformConfig

/**
 * `bot.qqofficial` 段的强类型视图。
 *
 * 只保存协议客户端启动所必需的参数；AppSecret 是凭据，任何日志/诊断都不得回显它。
 * 这里对缺失/非法值只做安全回落，不在读取阶段抛异常：配置错误由工厂在 `create()`
 * 时转成带可读原因的 `IllegalStateException`，让 `BotProvider` 能记录并回落到无 bot 状态，
 * 而不是让整个插件加载失败。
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
    val keyboardEnabled: Boolean = false
) {
    /** HTTP API 根地址；沙箱和正式环境只差主机名。 */
    val apiBaseUrl: String
        get() = if (sandbox) SANDBOX_API_BASE else PRODUCTION_API_BASE

    /** 凭证是否齐全；工厂据此拒绝启动并给出缺失项，不打印 secret。 */
    val missingCredentials: List<String>
        get() = buildList {
            if (appId.isBlank()) add("app_id")
            if (appSecret.isBlank()) add("app_secret")
        }

    /** 日志用：只暴露环境与应用 ID，永远不会包含 AppSecret。 */
    val redactedSummary: String
        get() = (if (sandbox) "sandbox" else "production") + ", app_id=" + appId.ifBlank { "<unset>" }

    companion object {
        const val PRODUCTION_API_BASE = "https://api.sgroup.qq.com"
        const val SANDBOX_API_BASE = "https://sandbox.api.sgroup.qq.com"
        const val TOKEN_URL = "https://bots.qq.com/app/getAppAccessToken"
        const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L

        fun from(config: PlatformConfig): QqOfficialConfig {
            val timeout = config.getLong("bot", "qqofficial", "request_timeout_ms")
                .takeIf { it > 0 }
                ?: DEFAULT_REQUEST_TIMEOUT_MS
            return QqOfficialConfig(
                appId = config.getString("bot", "qqofficial", "app_id").orEmpty().trim(),
                appSecret = config.getString("bot", "qqofficial", "app_secret").orEmpty().trim(),
                sandbox = config.getBoolean("bot", "qqofficial", "sandbox"),
                requestTimeoutMs = timeout,
                keyboardEnabled = config.getBoolean("bot", "qqofficial", "keyboard_enabled")
            )
        }
    }
}
