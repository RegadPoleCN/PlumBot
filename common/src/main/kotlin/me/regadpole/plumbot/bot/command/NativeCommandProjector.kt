// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.bot.ui.spi.NativeCommandConstraints
import me.regadpole.plumbot.bot.ui.spi.NativeCommandProjection
import java.security.MessageDigest
import java.util.Locale

/**
 * 把目录里的 CommandSpec 投影成各 adapter 的 native 命令面（§7.5）。纯函数：不读配置、不
 * 触碰 adapter；调用方拿同一 constraints 再算一次得到的名字稳定可重复（重名序按传入列表）。
 */
internal object NativeCommandProjector {

    fun project(
        catalog: CommandCatalogImpl,
        constraints: NativeCommandConstraints,
        prefix: String = "/"
    ): List<NativeCommandProjection> =
        project(catalog.allSpecs(), constraints, prefix).map {
            if (catalog.isBuiltin(it.commandId)) it.copy(builtIn = true) else it
        }

    fun project(
        specs: List<CommandSpec>,
        constraints: NativeCommandConstraints,
        prefix: String = "/"
    ): List<NativeCommandProjection> {
        val regex = runCatching { Regex(constraints.nameRegex) }.getOrElse { Regex("^[a-z0-9_-]+$") }
        val used = HashSet<String>()
        return specs.map { spec ->
            val prompt = textPrompt(spec, prefix)
            NativeCommandProjection(
                commandId = spec.id,
                name = allocateName(spec, constraints, regex, used),
                description = describe(spec, constraints.maxDescriptionLength),
                textPrompt = prompt,
                argumentsOptionName = if (constraints.supportsArgumentsOption) {
                    constraints.argumentsOptionName.ifBlank { "arguments" }
                } else null,
                insertText = insertText(spec, prefix),
                adminOnly = spec.access == CommandAccess.BOT_ADMIN
            )
        }
    }

    /**
     * 名称：nativeName（非空时优先）否则 primary trigger → 小写 → 非法字符换 '-' → 截断。
     * 仍不匹配 constraints.nameRegex 或为空 → cmd-<SHA-256(commandId) 前 8 位 hex>。
     * 已占用名追加 -2/-3…（先截再追加，保证总长 <= maxNameLength）；都装不下就用哈希回退。
     */
    private fun allocateName(
        spec: CommandSpec,
        constraints: NativeCommandConstraints,
        regex: Regex,
        used: MutableSet<String>
    ): String {
        val max = constraints.maxNameLength.coerceAtLeast(0)
        val raw = spec.nativeName?.takeIf { it.isNotBlank() } ?: spec.triggers.firstOrNull().orEmpty()
        val normalized = normalize(raw, max)
        if (normalized != null && regex.matches(normalized)) {
            return uniquify(normalized, constraints, regex, used) ?: hashName(spec.id, constraints, regex, used)
        }
        return hashName(spec.id, constraints, regex, used)
    }

    private fun normalize(raw: String, maxNameLength: Int): String? {
        if (maxNameLength <= 0) return null
        val lowered = raw.trim().lowercase(Locale.ROOT)
        val replaced = buildString(lowered.length) {
            for (ch in lowered) append(if (ch.isLetterOrDigit() || ch == '_' || ch == '-') ch else '-')
        }
        var candidate = replaced
            .replace(Regex("-{2,}"), "-")
            .trim('-')
        if (candidate.length > maxNameLength) {
            candidate = candidate.take(maxNameLength).trimEnd('-', '_')
        }
        return candidate.takeIf { it.isNotBlank() }
    }

    private fun uniquify(
        base: String,
        constraints: NativeCommandConstraints,
        regex: Regex,
        used: MutableSet<String>
    ): String? {
        if (used.add(base)) return base
        val max = constraints.maxNameLength
        var n = 2
        while (n <= 9999) {
            val suffix = "-" + n
            if (suffix.length < max) {
                val stem = base.take(max - suffix.length).trimEnd('-', '_')
                val candidate = stem + suffix
                if (candidate.isNotEmpty() && regex.matches(candidate) && used.add(candidate)) return candidate
            }
            n++
        }
        return null
    }

    private fun hashName(
        id: CommandId,
        constraints: NativeCommandConstraints,
        regex: Regex,
        used: MutableSet<String>
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(id.value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(8)
        val max = constraints.maxNameLength.coerceAtLeast(0)
        val base = "cmd-" + digest
        val fitted = if (base.length <= max) base else base.take(max)
        if (fitted.isNotEmpty() && regex.matches(fitted)) {
            uniquify(fitted, constraints, regex, used)?.let { return it }
        }
        // Very small maxNameLength or a regex with no '-' support: try a compact alphanumeric form.
        val compact = "cmd" + digest
        val compactFitted = if (compact.length <= max) compact else compact.take(max)
        if (compactFitted.isNotEmpty() && regex.matches(compactFitted)) {
            uniquify(compactFitted, constraints, regex, used)?.let { return it }
        }
        return compactFitted.ifEmpty { "cmd" }.take(max.coerceAtLeast(1))
    }

    private fun describe(spec: CommandSpec, maxDescriptionLength: Int): String {
        val source = spec.nativeDescription?.takeIf { it.isNotBlank() }
            ?: spec.description.takeIf { it.isNotBlank() }
            ?: spec.displayName
        return source.trim().take(maxDescriptionLength.coerceAtLeast(0))
    }

    private fun textPrompt(spec: CommandSpec, prefix: String): String {
        val primary = spec.triggers.firstOrNull() ?: spec.id.value
        val base = prefix + primary
        return when (spec.argumentMode) {
            CommandArgumentMode.NONE -> base
            CommandArgumentMode.OPTIONAL -> base + " [参数]"
            CommandArgumentMode.REQUIRED -> base + " <参数>"
        }
    }

    private fun insertText(spec: CommandSpec, prefix: String): String =
        prefix + (spec.triggers.firstOrNull() ?: spec.id.value)
}
