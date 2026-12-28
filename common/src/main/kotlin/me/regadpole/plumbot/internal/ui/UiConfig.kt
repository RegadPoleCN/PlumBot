// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.bot.ui.UiLimits
import java.util.Locale

/** Built-in command pipeline owner (§7.3). The final default is the catalog path. */
internal enum class BuiltinCommandOwner { LEGACY, CATALOG }

/**
 * Immutable Bot UI configuration snapshot (§10.1). Read from the main config's "bot-ui" section.
 * Callers obtain a fresh snapshot after a reload; in-flight requests keep the snapshot they read.
 */
internal data class UiConfig(
    val builtinCommandOwner: BuiltinCommandOwner = BuiltinCommandOwner.CATALOG,
    val actionDefaultTtlMillis: Long = DEFAULT_ACTION_TTL_MILLIS,
    val actionMaxTtlMillis: Long = DEFAULT_ACTION_MAX_TTL_MILLIS,
    val actionMaxActive: Int = DEFAULT_ACTION_MAX_ACTIVE,
    val persistenceScope: String = DEFAULT_PERSISTENCE_SCOPE,
    val persistenceRetentionMillis: Long = DEFAULT_PERSISTENCE_RETENTION_MILLIS,
    val interactionContextTtlMillis: Long = DEFAULT_INTERACTION_CONTEXT_TTL_MILLIS,
    val dedupeTtlMillis: Long = DEFAULT_DEDUPE_TTL_MILLIS,
    val dedupeMaxEntries: Int = DEFAULT_DEDUPE_MAX_ENTRIES,
    val auditEnabled: Boolean = true,
    val limits: UiLimits = UiLimits()
) {
    companion object {
        const val DEFAULT_ACTION_TTL_MILLIS: Long = 15 * 60 * 1000L
        const val DEFAULT_ACTION_MAX_TTL_MILLIS: Long = 24 * 60 * 60 * 1000L
        const val DEFAULT_ACTION_MAX_ACTIVE: Int = 10_000
        const val DEFAULT_PERSISTENCE_SCOPE: String = "default"
        const val DEFAULT_PERSISTENCE_RETENTION_MILLIS: Long = 24 * 60 * 60 * 1000L
        const val DEFAULT_INTERACTION_CONTEXT_TTL_MILLIS: Long = 5 * 60 * 1000L
        const val DEFAULT_DEDUPE_TTL_MILLIS: Long = 60 * 60 * 1000L
        const val DEFAULT_DEDUPE_MAX_ENTRIES: Int = 100_000

        /**
         * Reads one snapshot. Missing keys use the code defaults; malformed values warn and
         * keep the default. Limits may only tighten the model/core defaults and can never relax
         * them. A failing read never throws: one bad optional field must not break Bot UI.
         */
        fun read(config: PlatformConfig, warn: (String) -> Unit = {}): UiConfig {
            val defaults = UiConfig()
            val owner = readOwner(config, warn)
            val defaultTtl = readDuration(config, warn, "bot-ui.action.default-ttl", defaults.actionDefaultTtlMillis, allowZero = false)
            val maxTtl = readDuration(config, warn, "bot-ui.action.max-ttl", defaults.actionMaxTtlMillis, allowZero = false)
            val maxActive = readInt(config, warn, "bot-ui.action.max-active", defaults.actionMaxActive, minimum = 0)
            val scope = readText(config, "bot-ui.persistence.scope")?.trim()?.takeIf { it.isNotEmpty() } ?: defaults.persistenceScope
            val retention = readDuration(config, warn, "bot-ui.persistence.retention", defaults.persistenceRetentionMillis, allowZero = true)
            val contextTtl = readDuration(config, warn, "bot-ui.interaction.context-ttl", defaults.interactionContextTtlMillis, allowZero = false)
            val dedupeTtl = readDuration(config, warn, "bot-ui.dedupe.ttl", defaults.dedupeTtlMillis, allowZero = false)
            val dedupeMax = readInt(config, warn, "bot-ui.dedupe.max-entries", defaults.dedupeMaxEntries, minimum = 1)
            val audit = readBoolean(config, warn, "bot-ui.audit.enabled", defaults.auditEnabled)
            val limits = readLimits(config, warn, defaults.limits)
            return UiConfig(owner, defaultTtl, maxTtl, maxActive, scope, retention, contextTtl, dedupeTtl, dedupeMax, audit, limits)
        }

        private fun readOwner(config: PlatformConfig, warn: (String) -> Unit): BuiltinCommandOwner {
            val raw = readText(config, "bot-ui.builtin-command-owner")?.trim()?.lowercase(Locale.ROOT)
            return when (raw) {
                null, "", "catalog" -> BuiltinCommandOwner.CATALOG
                "legacy" -> BuiltinCommandOwner.LEGACY
                else -> {
                    warn("[PlumBot] bot-ui.builtin-command-owner 的值无效：$raw（仅 legacy | catalog），按 catalog 处理")
                    BuiltinCommandOwner.CATALOG
                }
            }
        }

        private fun readText(config: PlatformConfig, vararg path: String): String? {
            val segments = path.flatMap { it.split('.') }.toTypedArray()
            val text = try { config.getString(*segments) } catch (_: Throwable) { null }
            if (text != null) return text
            return try {
                when (config.rawTypeOf(*segments)) {
                    "Integer", "Long", "Short", "Byte" -> config.getLong(*segments).toString()
                    "Double", "Float" -> config.getDouble(*segments).toString()
                    "Boolean" -> config.getBoolean(*segments).toString()
                    else -> null
                }
            } catch (_: Throwable) { null }
        }

        private fun readDuration(
            config: PlatformConfig,
            warn: (String) -> Unit,
            path: String,
            defaultMillis: Long,
            allowZero: Boolean
        ): Long {
            val raw = readText(config, *path.split('.').toTypedArray()) ?: return defaultMillis
            val parsed = parseUiDurationMillis(raw)
            if (parsed == null || parsed < 0 || (!allowZero && parsed == 0L)) {
                warn("[PlumBot] 配置项 $path 的值无效：$raw，使用默认值")
                return defaultMillis
            }
            return parsed
        }

        private fun readInt(config: PlatformConfig, warn: (String) -> Unit, path: String, default: Int, minimum: Int): Int {
            val raw = readText(config, *path.split('.').toTypedArray()) ?: return default
            val parsed = raw.trim().toLongOrNull()
            if (parsed == null || parsed < minimum || parsed > Int.MAX_VALUE) {
                warn("[PlumBot] 配置项 $path 的值无效：$raw，使用默认值")
                return default
            }
            return parsed.toInt()
        }

        private fun readBoolean(config: PlatformConfig, warn: (String) -> Unit, path: String, default: Boolean): Boolean {
            val raw = readText(config, *path.split('.').toTypedArray())?.trim()?.lowercase(Locale.ROOT) ?: return default
            return when (raw) {
                "true" -> true
                "false" -> false
                else -> { warn("[PlumBot] 配置项 $path 的值无效：$raw，使用默认值"); default }
            }
        }

        private fun readLimits(config: PlatformConfig, warn: (String) -> Unit, base: UiLimits): UiLimits {
            fun intLimit(key: String, current: Int): Int {
                val path = "bot-ui.limits.$key"
                val raw = readText(config, "bot-ui", "limits", key) ?: return current
                val parsed = raw.trim().toLongOrNull()
                if (parsed == null || parsed < 0 || parsed > Int.MAX_VALUE) {
                    warn("[PlumBot] 配置项 $path 的值无效：$raw，使用默认值")
                    return current
                }
                if (parsed > current) {
                    warn("[PlumBot] 配置项 $path 只能收紧不能放宽：$raw，使用默认值")
                    return current
                }
                return parsed.toInt()
            }
            val maxImageBytes: Long = run {
                val raw = readText(config, "bot-ui", "limits", "max-image-bytes") ?: return@run base.maxImageBytes
                val parsed = raw.trim().toLongOrNull()
                if (parsed == null || parsed < 0) { warn("[PlumBot] 配置项 bot-ui.limits.max-image-bytes 的值无效：$raw，使用默认值"); base.maxImageBytes }
                else if (parsed > base.maxImageBytes) { warn("[PlumBot] 配置项 bot-ui.limits.max-image-bytes 只能收紧不能放宽：$raw，使用默认值"); base.maxImageBytes }
                else parsed
            }
            return UiLimits(
                maxTitleLength = intLimit("max-title-length", base.maxTitleLength),
                maxTextLength = intLimit("max-text-length", base.maxTextLength),
                maxFields = intLimit("max-fields", base.maxFields),
                maxFieldNameLength = intLimit("max-field-name-length", base.maxFieldNameLength),
                maxFieldValueLength = intLimit("max-field-value-length", base.maxFieldValueLength),
                maxImagesPerMessage = intLimit("max-images-per-message", base.maxImagesPerMessage),
                maxImageBytes = maxImageBytes,
                maxActionsPerRow = intLimit("max-actions-per-row", base.maxActionsPerRow),
                maxActionsPerMessage = intLimit("max-actions-per-message", base.maxActionsPerMessage),
                maxButtonLabelLength = intLimit("max-button-label-length", base.maxButtonLabelLength),
                maxUrlLength = intLimit("max-url-length", base.maxUrlLength),
                maxPayloadBytes = intLimit("max-payload-bytes", base.maxPayloadBytes)
            )
        }
    }
}

/** Parses the duration spellings accepted by bot-ui config: plain 0 (for retention) or <number><s|m|h|d>. */
internal fun parseUiDurationMillis(raw: String): Long? {
    val text = raw.trim().lowercase(Locale.ROOT)
    if (text == "0") return 0L
    if (text.isEmpty()) return null
    val unit = text.last()
    val factor = when (unit) { 's' -> 1000L; 'm' -> 60_000L; 'h' -> 3_600_000L; 'd' -> 86_400_000L; else -> return null }
    val number = text.dropLast(1).trim().toLongOrNull() ?: return null
    if (number < 0) return null
    return try { Math.multiplyExact(number, factor) } catch (_: ArithmeticException) { null }
}
