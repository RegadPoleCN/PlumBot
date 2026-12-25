// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ListenerHandle
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.bot.BotExtensionRegistry
import me.regadpole.plumbot.api.exception.UiInteractionClosedException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Stable plugin namespace key: lowercase with [Locale.ROOT], never a `Plugin` object identity. */
data class PluginKey(val value: String) {
    companion object {
        fun of(plugin: Plugin): PluginKey = PluginKey(plugin.name.lowercase(Locale.ROOT))
    }
}

/** One active lifetime of a plugin. A disable invalidates it permanently; the next use starts a new generation. */
data class PluginGeneration(val key: PluginKey, val generation: Long)

/** Categories of handles tracked by [PluginLifecycleRegistry]. */
enum class HandleKind { EVENT, COMMAND, ACTION, INTERACTION, EXTENSION_FACTORY, RESOURCE }

/**
 * One registry for every plugin-owned handle (legacy event subscriptions, commands, actions,
 * interaction subscriptions and runtime resources). Genertions are keyed by a stable plugin name,
 * never by a wrapper object identity; disabling a plugin marks its generation inactive before any
 * callback runs, so a callback cannot revive it and old handles never touch a new generation.
 */
object PluginLifecycleRegistry {
    private val lock = Any()
    private val generationCounters = HashMap<PluginKey, AtomicLong>()
    private val activeGenerations = HashMap<PluginKey, PluginGeneration>()
    private val handles = HashMap<PluginKey, MutableList<LifecycleHandle>>()
    private val disabledHooks = CopyOnWriteArrayList<(PluginGeneration) -> Unit>()

    fun ensureActive(plugin: Plugin): PluginGeneration = synchronized(lock) { ensureActiveLocked(plugin) }

    private fun ensureActiveLocked(plugin: Plugin): PluginGeneration {
        if (!plugin.isEnabled) throw UiInteractionClosedException("插件未启用")
        val key = PluginKey.of(plugin)
        activeGenerations[key]?.let { return it }
        val counter = generationCounters.getOrPut(key) { AtomicLong(0L) }
        val generation = PluginGeneration(key, counter.incrementAndGet())
        activeGenerations[key] = generation
        return generation
    }

    /** Registers a close action under the plugin's current generation and returns an idempotent handle. */
    fun register(plugin: Plugin, kind: HandleKind, closeAction: () -> Unit): ListenerHandle {
        return synchronized(lock) {
            val generation = ensureActiveLocked(plugin)
            val handle = LifecycleHandle(generation, kind, closeAction)
            handles.getOrPut(generation.key) { mutableListOf() }.add(handle)
            handle
        }
    }

    fun isActive(key: PluginKey, generation: Long): Boolean =
        synchronized(lock) { activeGenerations[key]?.generation == generation }

    fun isActive(generation: PluginGeneration): Boolean = isActive(generation.key, generation.generation)

    fun activeGeneration(key: PluginKey): PluginGeneration? = synchronized(lock) { activeGenerations[key] }

    /** Called by a platform plugin-disable listener. Safe to call repeatedly. */
    fun onPluginDisabled(plugin: Plugin, extensionRegistry: BotExtensionRegistry? = null) {
        val key = PluginKey.of(plugin)
        val generation: PluginGeneration?
        val toClose: List<LifecycleHandle>
        synchronized(lock) {
            generation = activeGenerations.remove(key)
            val registered = handles.remove(key).orEmpty()
            toClose = if (generation == null) registered.toList() else registered.filter { it.generation == generation }
        }
        // Mark-as-inactive already happened (activeGenerations.remove) before callbacks run.
        for (handle in toClose.asReversed()) handle.closeFromRegistry()
        try {
            extensionRegistry?.unregisterAllFor(plugin)
        } catch (_: Throwable) {
            // Cleanup must not stop the remaining lifecycle teardown.
        }
        if (generation != null) {
            for (hook in disabledHooks.toList()) {
                try { hook(generation) } catch (_: Throwable) { }
            }
        }
    }

    /** Runtime-level cleanup hooks (context/catalog/cache cleanup) invoked after a generation is invalidated. */
    fun addPluginDisabledHook(hook: (PluginGeneration) -> Unit): ListenerHandle {
        disabledHooks.add(hook)
        return ListenerHandle { disabledHooks.remove(hook) }
    }

    /** Close every tracked handle of one kind (used by BotEventDispatcher.clearAllListeners for old event subscriptions). */
    internal fun closeHandlesOfKind(kind: HandleKind) {
        val toClose: List<LifecycleHandle>
        synchronized(lock) {
            val found = mutableListOf<LifecycleHandle>()
            val it = handles.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val matched = entry.value.filter { it.kind == kind }
                if (matched.isNotEmpty()) {
                    found += matched
                    entry.value.removeAll(matched.toSet())
                    if (entry.value.isEmpty()) it.remove()
                }
            }
            toClose = found
        }
        for (handle in toClose.asReversed()) handle.closeFromRegistry()
    }

    internal fun resetForTests() {
        synchronized(lock) {
            generationCounters.clear()
            activeGenerations.clear()
            handles.clear()
            disabledHooks.clear()
        }
    }

    private fun detach(handle: LifecycleHandle) {
        synchronized(lock) {
            val list = handles[handle.generation.key] ?: return
            list.remove(handle)
            if (list.isEmpty()) handles.remove(handle.generation.key)
        }
    }

    private class LifecycleHandle(
        val generation: PluginGeneration,
        val kind: HandleKind,
        private val closeAction: () -> Unit,
    ) : ListenerHandle {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            detach(this)
            try { closeAction() } catch (_: Throwable) { }
        }

        fun closeFromRegistry() = close()
    }
}