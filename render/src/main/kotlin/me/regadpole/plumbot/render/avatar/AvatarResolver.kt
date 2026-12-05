// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render.avatar

import java.util.Base64
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.render.pipeline.FailureCooldown
import me.regadpole.plumbot.render.support.JsonParser

/**
 * Minecraft 皮肤头像的**五级漏斗**中前三级的调度器。
 *
 * ```
 * ① 皮肤插件（SkinsRestorer 等，平台反射取得纹理 URL）
 * ② 内存 GameProfile 纹理（正版登录 / 插件注入）
 * ③ 正版皮肤源（sessionserver.mojang.com → textures.minecraft.net）
 * ④ 绑定 QQ 头像  ← 由调用方处理
 * ⑤ 占位图       ← 由前端组件降级
 * ```
 *
 * 每一级有**独立超时**（[LEVEL_TIMEOUT_MS]），整条漏斗另有**总预算**（[TOTAL_BUDGET_MS]）：
 * 某一级卡住只拖慢该级，任何一级失败都静默进入下一级；头像解析与卡片渲染是两套独立预算。
 *
 * 产物是**已裁切的头部 PNG**（裁切在服务端完成），缓存按**来源 + 裁切尺寸**分键
 * （`skin:<source>:h<尺寸>:<玩家名>`）：换源不会脏读到上一级的皮肤，改 `head_size` 也不会。
 */
internal class AvatarResolver(
    private val context: PlatformContext,
    private val fetcher: AvatarFetcher,
    private val headSize: Int = DEFAULT_HEAD_SIZE
) {

    /** 皮肤来源（同时用作缓存键前缀，保证换源不脏读）。 */
    enum class Source(val key: String) {
        PLUGIN("plugin"),
        PROFILE("profile"),
        PREMIUM("premium")
    }

    /** 整条漏斗全灭后的冷却（避免列表里每个无皮肤玩家每次都跑满 3 秒预算）。 */
    private val cooldown = FailureCooldown(cooldownMillis())

    sealed interface Resolution {
        class Found(val png: ByteArray, val source: Source) : Resolution
        data object Miss : Resolution
    }

    suspend fun resolve(playerName: String): Resolution {
        if (playerName.isBlank()) return Resolution.Miss
        // 熔断：冷却期内直接降级，不再发起任何外部请求
        if (cooldown.isCooling(playerName)) return Resolution.Miss

        val found = withTimeoutOrNull(totalBudgetMs()) {
            fromPlugin(playerName)
                ?: fromProfile(playerName)
                ?: fromPremium(playerName)
        }

        if (found == null) {
            cooldown.recordFailure(playerName)
            return Resolution.Miss
        }
        cooldown.clear(playerName)
        return found
    }

    /**
     * 冷却时长（毫秒），配置值按分钟解释：`> 0` 生效，`< 0` **禁用熔断**（返回 0），
     * `0` / 键缺失取默认 10 分钟。
     *
     * 不用「0 = 禁用」是因为 `PlatformConfig.getInteger` 分不清"键缺失"与"显式 0"，
     * 会让未迁移的配置**静默关闭**这层保护；负数则"可禁用"且"缺失时 fail-closed"。
     */
    private fun cooldownMillis(): Long {
        val minutes = context.config.getInteger("render", "avatar", "failure_cooldown_minutes")
        return when {
            minutes > 0 -> minutes * 60_000L
            minutes < 0 -> 0L
            else -> DEFAULT_COOLDOWN_MS
        }
    }

    private fun levelTimeoutMs(): Long =
        context.config.getLong("render", "avatar", "level_timeout_ms")
            .takeIf { it > 0 } ?: LEVEL_TIMEOUT_MS

    private fun totalBudgetMs(): Long =
        context.config.getLong("render", "avatar", "total_budget_ms")
            .takeIf { it > 0 } ?: TOTAL_BUDGET_MS

    /** ① 皮肤插件（反射取得纹理属性）。 */
    private suspend fun fromPlugin(playerName: String): Resolution.Found? = level(Source.PLUGIN, playerName) {
        context.playerService.skinTextureFromPlugin(playerName)
    }

    /** ② 内存 GameProfile 纹理。 */
    private suspend fun fromProfile(playerName: String): Resolution.Found? = level(Source.PROFILE, playerName) {
        context.playerService.skinTextureFromProfile(playerName)
    }

    /**
     * ③ 正版皮肤源：UUID → 会话服务，返回的同样是 base64 纹理属性，
     * 因此三级来源的产物类型一致，`base64 → JSON → SKIN.url` 的解析只有一处。
     */
    private suspend fun fromPremium(playerName: String): Resolution.Found? = level(Source.PREMIUM, playerName) {
        val uuid = context.playerService.premiumUuid(playerName)
            ?.replace("-", "")
            ?.takeIf { it.isNotBlank() }
            ?: return@level null

        // 会话服务返回的是 **JSON**，不是图片：必须走文本通道，否则内容嗅探会把响应当坏图丢掉。
        val body = fetcher.fetchText("${sessionServer()}/$uuid")
            ?: return@level null
        textureValueFromProfileJson(body)
    }

    /** 会话服务地址可配（国内镜像 / 自建反代）；统一去掉尾斜杠，拼 UUID 时不会再出现 `//`。 */
    private fun sessionServer(): String =
        (context.config.getString("render", "avatar", "session_server")
            ?.trim()
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?: DEFAULT_SESSION_SERVER).trimEnd('/')

    /**
     * 执行一级：取纹理属性 → 解析出 SKIN.url → 抓取 → 裁头；[propertyProvider] 返回 base64
     * 纹理属性（三级来源统一形态）。
     */
    private suspend fun level(
        source: Source,
        playerName: String,
        propertyProvider: suspend () -> String?
    ): Resolution.Found? {
        val cacheKey = skinCacheKey(source, headSize, playerName)
        fetcher.readCached(cacheKey)?.let { return Resolution.Found(it, source) }

        val png = withTimeoutOrNull(levelTimeoutMs()) {
            runCatching {
                val property = propertyProvider() ?: return@runCatching null
                val url = companionSkinUrl(property) ?: return@runCatching null
                val raw = fetcher.fetchBytes(null, url) ?: return@runCatching null
                MinecraftSkinCropper.cropHead(raw, headSize)
            }.getOrNull()
        }

        if (png == null) {
            context.log(
                LogLevel.DEBUG,
                "[PlumBot-Render] 头像漏斗 ${source.key} 级未命中（玩家 $playerName）"
            )
            return null
        }
        fetcher.writeCache(cacheKey, png)
        return Resolution.Found(png, source)
    }

    companion object {
        /**
         * 单级超时：某一级卡住不应拖垮整条漏斗。
         *
         * 一级内可能串行发两次请求（会话服务取纹理属性 → 纹理服务器取 PNG），
         * 各 3 秒的连接/读取超时之下，800ms 对跨境链路偏紧，会稳定地卡在第二次请求上。
         */
        const val LEVEL_TIMEOUT_MS = 1_200L

        /** 整条漏斗的总预算。 */
        const val TOTAL_BUDGET_MS = 3_000L

        private const val DEFAULT_SESSION_SERVER = "https://sessionserver.mojang.com/session/minecraft/profile"

        const val DEFAULT_HEAD_SIZE = 128

        /** 漏斗全灭后的默认冷却（10 分钟）。 */
        const val DEFAULT_COOLDOWN_MS = 10 * 60_000L

        /**
         * 皮肤缓存键：来源 + 裁切尺寸 + 玩家名（纯函数，便于单测）。
         *
         * 键里必须带 `head_size`：裁切尺寸变了，旧尺寸的成品不能命中 —— 否则改配置不生效，
         * 还要等缓存自然过期。来源分键的作用是换源后不脏读上一级的皮肤。
         */
        internal fun skinCacheKey(source: Source, headSize: Int, playerName: String): String =
            "skin:${source.key}:h$headSize:$playerName"

        /**
         * 会话服务响应 → base64 纹理属性（纯函数，便于单测）。
         *
         * 按属性**名**取 `textures`：Mojang 返回的属性顺序没有契约保证，写死
         * `properties[0].value` 在有签名属性或顺序变化时会取到错误的值。找不到
         * `textures` 时退回第一项，兼容镜像站裁剪掉 name 字段的情形。
         */
        internal fun textureValueFromProfileJson(body: String): String? {
            val profile = runCatching { JsonParser.parse(body) }.getOrNull() ?: return null
            val properties = JsonParser.path(profile, "properties") as? List<*> ?: return null
            val entries = properties.filterIsInstance<Map<*, *>>()
            val textures = entries.firstOrNull {
                (it["name"] as? String)?.equals("textures", ignoreCase = true) == true
            } ?: entries.firstOrNull()
            return textures?.get("value") as? String
        }

        /** base64 纹理属性 → 皮肤 URL（纯函数，便于单测）。 */
        internal fun companionSkinUrl(property: String): String? {
            val decoded = runCatching {
                Base64.getDecoder().decode(property.trim()).decodeToString()
            }.getOrNull() ?: return null
            val root = runCatching { JsonParser.parse(decoded) }.getOrNull() ?: return null
            val url = JsonParser.path(root, "textures", "SKIN", "url") as? String ?: return null
            return normalizeTextureUrl(url)
        }

        /**
         * 归一化纹理地址：Mojang 返回的 `textures.SKIN.url` 是 **http**
         * （`http://textures.minecraft.net/texture/<hash>`），而抓取器只允许 https，
         * 故只把该域名的 http 升为 https，其余非 https 一律拒绝。
         */
        internal fun normalizeTextureUrl(url: String): String? {
            val trimmed = url.trim()
            if (trimmed.startsWith("https://", ignoreCase = true)) return trimmed
            if (trimmed.startsWith("http://", ignoreCase = true)) {
                val host = trimmed.removePrefix("http://").substringBefore('/').substringBefore(':')
                if (host.equals("textures.minecraft.net", ignoreCase = true)) {
                    return "https://" + trimmed.removePrefix("http://")
                }
            }
            return null
        }
    }
}
