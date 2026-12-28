// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.CommandDescriptor
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandRegistration
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** A resolved command candidate. Internal only: the handler never leaves the catalog. */
internal data class CommandMatch(
    val spec: CommandSpec,
    val builtIn: Boolean,
    val ownerKey: String?,
    val token: Long,
    val arguments: String = ""
)

/**
 * In-memory command catalog. All public reads use an immutable volatile snapshot;
 * all mutations are serialised by one lock and publish a fresh snapshot before returning.
 */
internal class CommandCatalogImpl(
    private val onWarning: (String) -> Unit = {}
) : me.regadpole.plumbot.api.bot.ui.CommandCatalog {

    private data class TriggerKey(val caseInsensitive: Boolean, val normalized: String)

    private class Entry(
        val spec: CommandSpec,
        val builtIn: Boolean,
        val priority: Int,
        val sequence: Long,
        val token: Long,
        val ownerKey: String?
    )

    private class Snapshot(
        val ordered: List<Entry>,
        val byId: Map<String, Entry>,
        val byTrigger: Map<TriggerKey, List<Entry>>
    )

    private val lock = Any()
    private val live = LinkedHashMap<Long, Entry>()
    private var nextSequence = 0L
    private var nextToken = 0L

    @Volatile
    private var snapshot = Snapshot(emptyList(), emptyMap(), emptyMap())

    /** Incremented after every directory mutation so adapters can resynchronise native surfaces. */
    @Volatile
    var nativeSyncVersion: Long = 0L
        private set

    override fun all(): List<CommandDescriptor> = snapshot.ordered.map { it.toDescriptor() }

    override fun find(id: CommandId): CommandDescriptor? = snapshot.byId[id.value]?.toDescriptor()

    internal fun findSpec(id: CommandId): CommandSpec? = snapshot.byId[id.value]?.spec

    internal fun isBuiltin(id: CommandId): Boolean = snapshot.byId[id.value]?.builtIn == true

    /** Raw specs for in-module projections (name/description fields that CommandDescriptor omits). */
    internal fun allSpecs(): List<CommandSpec> = snapshot.ordered.map { it.spec }

    internal fun ownerKeyOf(id: CommandId): String? = snapshot.byId[id.value]?.ownerKey

    internal fun isActive(token: Long): Boolean = snapshot.ordered.any { it.token == token }

    internal fun registerPluginCommand(pluginName: String, spec: CommandSpec): CommandRegistration {
        val warnings: List<String>
        var token = -1L
        synchronized(lock) {
            if (pluginName.isBlank()) {
                throw UiValidationException("插件名不能为空", fields = listOf("pluginName"))
            }
            val pluginKey = pluginName.lowercase(Locale.ROOT)
            validateSpec(spec)
            validatePluginId(pluginKey, spec.id)
            if (live.values.any { it.spec.id.value == spec.id.value }) {
                throw UiValidationException("命令 ID 已存在: " + spec.id.value, fields = listOf("id"))
            }
            val before = snapshot
            val entry = newEntry(spec, builtIn = false, priority = 1, ownerKey = pluginKey)
            live[entry.token] = entry
            token = entry.token
            val after = buildSnapshot(live.values)
            snapshot = after
            nativeSyncVersion++
            warnings = shadowWarnings(before, after)
        }
        warnings.forEach(onWarning)
        return CommandRegistrationImpl(token, spec.id)
    }

    internal fun registerBuiltin(spec: CommandSpec): CommandRegistration {
        val warnings: List<String>
        var token = -1L
        synchronized(lock) {
            validateSpec(spec)
            if (live.values.any { it.spec.id.value == spec.id.value }) {
                throw UiValidationException("命令 ID 已存在: " + spec.id.value, fields = listOf("id"))
            }
            val before = snapshot
            val entry = newEntry(spec, builtIn = true, priority = 0, ownerKey = null)
            live[entry.token] = entry
            token = entry.token
            val after = buildSnapshot(live.values)
            snapshot = after
            nativeSyncVersion++
            warnings = shadowWarnings(before, after)
        }
        warnings.forEach(onWarning)
        return CommandRegistrationImpl(token, spec.id)
    }

    /**
     * Atomically replaces every built-in entry while leaving plugin entries untouched.
     * Validation happens before any mutation, so a failing rebuild leaves the old catalog intact.
     */
    internal fun replaceBuiltins(specs: List<CommandSpec>): List<CommandRegistration> {
        val warnings: List<String>
        val registrations: List<CommandRegistration>
        synchronized(lock) {
            specs.forEach { validateSpec(it) }
            val kept = live.values.filter { !it.builtIn }
            val ids = HashSet<String>()
            kept.forEach { ids.add(it.spec.id.value) }
            for (spec in specs) {
                if (!ids.add(spec.id.value)) {
                    throw UiValidationException("命令 ID 已存在: " + spec.id.value, fields = listOf("id"))
                }
            }
            val before = snapshot
            live.entries.removeIf { it.value.builtIn }
            val created = ArrayList<CommandRegistration>(specs.size)
            for (spec in specs) {
                val entry = newEntry(spec, builtIn = true, priority = 0, ownerKey = null)
                live[entry.token] = entry
                created.add(CommandRegistrationImpl(entry.token, spec.id))
            }
            val after = buildSnapshot(live.values)
            snapshot = after
            nativeSyncVersion++
            warnings = shadowWarnings(before, after)
            registrations = created
        }
        warnings.forEach(onWarning)
        return registrations
    }

    /** Resolve an already-split trigger and raw arguments to the first matching live command. */
    internal fun match(trigger: String, arguments: String): CommandMatch? {
        val snap = snapshot
        val candidates = ArrayList<Entry>(8)
        snap.byTrigger[TriggerKey(false, trigger)]?.let { candidates.addAll(it) }
        snap.byTrigger[TriggerKey(true, trigger.lowercase(Locale.ROOT))]?.let { candidates.addAll(it) }
        val ordered = candidates.distinctBy { it.token }.sortedWith(compareBy<Entry> { it.priority }.thenBy { it.sequence })
        val hasArguments = arguments.isNotBlank()
        for (entry in ordered) {
            val accepted = when (entry.spec.argumentMode) {
                CommandArgumentMode.NONE -> !hasArguments
                CommandArgumentMode.REQUIRED -> hasArguments
                CommandArgumentMode.OPTIONAL -> true
            }
            if (accepted) return CommandMatch(entry.spec, entry.builtIn, entry.ownerKey, entry.token, arguments)
        }
        return null
    }

    /** §7.4 entry point: parse a whole chat message and resolve it, or return null to hand it onward. */
    internal fun matchText(message: String, prefix: String = "/"): CommandMatch? {
        val parsed = CommandTextParser.parse(message, prefix) ?: return null
        return match(parsed.trigger, parsed.arguments)
    }

    private fun newEntry(spec: CommandSpec, builtIn: Boolean, priority: Int, ownerKey: String?): Entry =
        Entry(
            spec = spec,
            builtIn = builtIn,
            priority = priority,
            sequence = nextSequence++,
            token = nextToken++,
            ownerKey = ownerKey
        )

    private fun buildSnapshot(source: Collection<Entry>): Snapshot {
        val ordered = source.sortedWith(compareBy<Entry> { it.priority }.thenBy { it.sequence })
        val byId = HashMap<String, Entry>()
        val pairs = ArrayList<Pair<TriggerKey, Entry>>()
        for (entry in ordered) {
            byId[entry.spec.id.value] = entry
            for (trigger in entry.spec.triggers) {
                val normalized = if (entry.spec.caseInsensitive) trigger.lowercase(Locale.ROOT) else trigger
                pairs.add(TriggerKey(entry.spec.caseInsensitive, normalized) to entry)
            }
        }
        val byTrigger = LinkedHashMap<TriggerKey, List<Entry>>()
        for ((key, entry) in pairs) {
            val list = byTrigger[key]?.toMutableList() ?: ArrayList()
            list.add(entry)
            byTrigger[key] = list
        }
        return Snapshot(ordered, byId, byTrigger)
    }

    private fun shadowWarnings(before: Snapshot, after: Snapshot): List<String> {
        val out = ArrayList<String>()
        for ((key, afterList) in after.byTrigger) {
            val top = afterList.firstOrNull() ?: continue
            val beforeTop = before.byTrigger[key]?.firstOrNull()
            if (beforeTop != null && beforeTop.token != top.token && afterList.any { it.token == beforeTop.token }) {
                out.add(shadowMessage(beforeTop, top, key))
            }
            val beforeTokens = before.byTrigger[key]?.map { it.token }?.toSet() ?: emptySet<Long>()
            for (entry in afterList) {
                if (entry.token != top.token && entry.token !in beforeTokens) {
                    out.add(shadowMessage(entry, top, key))
                }
            }
        }
        return out
    }

    private fun shadowMessage(loser: Entry, winner: Entry, key: TriggerKey): String =
        "命令触发名被遮蔽: commandId=" + loser.spec.id.value + ", winner=" + winner.spec.id.value + ", trigger=" + key.normalized

    private fun Entry.toDescriptor(): CommandDescriptor = CommandDescriptor(
        id = spec.id,
        displayName = spec.displayName,
        triggers = spec.triggers.toList(),
        description = spec.description,
        usage = spec.usage,
        access = spec.access,
        builtIn = builtIn
    )

    private fun validateSpec(spec: CommandSpec) {
        if (spec.id.value.isBlank()) {
            throw UiValidationException("命令 ID 不能为空", fields = listOf("id"))
        }
        if (spec.displayName.isBlank()) {
            throw UiValidationException("命令显示名不能为空", fields = listOf("displayName"))
        }
        if (spec.triggers.isEmpty()) {
            throw UiValidationException("命令触发名不能为空", fields = listOf("triggers"))
        }
        val seen = HashSet<String>()
        for ((index, trigger) in spec.triggers.withIndex()) {
            if (trigger.isBlank() || trigger.any { it.isWhitespace() || it.isISOControl() }) {
                throw UiValidationException("命令触发名不能为空或包含空白/控制字符", fields = listOf("triggers[" + index + "]"))
            }
            val normalized = if (spec.caseInsensitive) trigger.lowercase(Locale.ROOT) else trigger
            if (!seen.add(normalized)) {
                throw UiValidationException("命令触发名重复: " + trigger, fields = listOf("triggers[" + index + "]"))
            }
        }
    }

    private fun validatePluginId(pluginKey: String, id: CommandId) {
        val prefix = pluginKey + ":"
        if (!id.value.startsWith(prefix)) {
            throw UiValidationException("插件命令 ID 必须以插件键为前缀: " + id.value, fields = listOf("id"))
        }
        val local = id.value.substring(prefix.length)
        if (!LOCAL_ID_PATTERN.matches(local)) {
            throw UiValidationException("插件命令 ID 的本地部分不合法: " + id.value, fields = listOf("id"))
        }
    }

    private inner class CommandRegistrationImpl(
        private val token: Long,
        override val commandId: CommandId
    ) : CommandRegistration {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(lock) {
                if (live.remove(token) != null) {
                    snapshot = buildSnapshot(live.values)
                    nativeSyncVersion++
                }
            }
        }
    }

    private companion object {
        private val LOCAL_ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,47}")
    }
}
