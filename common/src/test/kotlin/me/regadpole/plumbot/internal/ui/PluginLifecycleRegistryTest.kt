// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.bot.BotExtensionRegistry
import me.regadpole.plumbot.api.bot.BotFactory
import me.regadpole.plumbot.api.exception.UiInteractionClosedException
import me.regadpole.plumbot.bot.BotEventDispatcher
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginLifecycleRegistryTest {

    private class FakePlugin(
        override val name: String,
        override val isEnabled: Boolean = true,
        override val version: String = "1.0.0",
    ) : Plugin

    private class RecordingExtensionRegistry : BotExtensionRegistry {
        val calls = mutableListOf<Plugin>()
        var onCall: (() -> Unit)? = null
        override fun registerExternalFactory(factory: BotFactory, plugin: Plugin): Boolean = false
        override fun unregisterExternalFactory(type: String, plugin: Plugin): Boolean = false
        override fun unregisterAllFor(plugin: Plugin): Int {
            calls += plugin
            onCall?.invoke()
            return 1
        }
        override fun snapshot(): List<Pair<String, Plugin>> = emptyList()
    }

    @BeforeTest
    fun setUp() {
        BotEventDispatcher.clearAllListeners()
        PluginLifecycleRegistry.resetForTests()
    }

    @AfterTest
    fun tearDown() {
        BotEventDispatcher.clearAllListeners()
        PluginLifecycleRegistry.resetForTests()
    }

    @Test
    fun `ensureActive uses lowercase locale key and reuses the generation across wrapper instances`() {
        val first = PluginLifecycleRegistry.ensureActive(FakePlugin("MyPlugin"))
        assertEquals(PluginKey("myplugin"), first.key)
        assertEquals(1L, first.generation)

        val otherWrapper = FakePlugin("myplugin")
        assertEquals(first, PluginLifecycleRegistry.ensureActive(otherWrapper))
        assertTrue(PluginLifecycleRegistry.isActive(first.key, first.generation))
    }

    @Test
    fun `ensureActive rejects disabled plugins with UiInteractionClosedException`() {
        val e = assertFailsWith<UiInteractionClosedException> {
            PluginLifecycleRegistry.ensureActive(FakePlugin("disabled", isEnabled = false))
        }
        assertEquals("插件未启用", e.message)
        assertEquals(null, PluginLifecycleRegistry.activeGeneration(PluginKey("disabled")))
    }

    @Test
    fun `onPluginDisabled invalidates the generation before close and the next use gets a new generation`() {
        val plugin = FakePlugin("Generation")
        val first = PluginLifecycleRegistry.ensureActive(plugin)
        var closed = 0
        var activeDuringClose = true
        val handle = PluginLifecycleRegistry.register(plugin, HandleKind.ACTION) {
            closed += 1
            activeDuringClose = PluginLifecycleRegistry.isActive(first
                .key, first.generation)
        }

        PluginLifecycleRegistry.onPluginDisabled(plugin, null)

        assertEquals(1, closed)
        assertFalse(activeDuringClose, "generation must be inactive before close callbacks run")
        assertFalse(PluginLifecycleRegistry.isActive(first.key, first.generation))
        assertEquals(null, PluginLifecycleRegistry.activeGeneration(first.key))
        handle.close()
        assertEquals(1, closed, "old handle close is idempotent")

        val second = PluginLifecycleRegistry.ensureActive(plugin)
        assertEquals(first.generation + 1, second.generation)
        assertTrue(PluginLifecycleRegistry.isActive(second))
        assertFalse(PluginLifecycleRegistry.isActive(first))

        handle.close()
        assertTrue(PluginLifecycleRegistry.isActive(second), "an old-generation handle cannot affect the new generation")
    }

    @Test
    fun `onPluginDisabled closes every kind in reverse order, isolates failures, then cleans extension and hooks`() {
        val plugin = FakePlugin("AllKinds")
        val order = mutableListOf<String>()
        for (kind in HandleKind.values()) {
            PluginLifecycleRegistry.register(plugin, kind) {
                if (kind == HandleKind.INTERACTION) {
                    order += "throw"
                    throw IllegalStateException("boom")
                }
                order += "close:$kind"
            }
        }
        PluginLifecycleRegistry.addPluginDisabledHook { order += "hook:${it.generation}" }
        val extension = RecordingExtensionRegistry()
        extension.onCall = { order += "extension" }

        PluginLifecycleRegistry.onPluginDisabled(plugin, extension)

        assertEquals(
            listOf(
                "close:RESOURCE",
                "close:EXTENSION_FACTORY",
                "throw",
                "close:ACTION",
                "close:COMMAND",
                "close:EVENT",
                "extension",
                "hook:1",
            ),
            order,
        )
        assertEquals(listOf<Plugin>(plugin), extension.calls)

        val closeEventsBefore = order.count { it.startsWith("close:") || it == "throw" }
        PluginLifecycleRegistry.onPluginDisabled(plugin, extension)
        assertEquals(closeEventsBefore, order.count { it.startsWith("close:") || it == "throw" },
            "second disable must not re-close any handle")
    }

    @Test
    fun `onPluginDisabled without an active generation still cleans extension factories`() {
        val plugin = FakePlugin("NeverSubscribed")
        val extension = RecordingExtensionRegistry()
        PluginLifecycleRegistry.onPluginDisabled(plugin, extension)
        assertEquals(listOf<Plugin>(plugin), extension.calls)
    }

    @Test
    fun `BotEventDispatcher unregisterAllFor closes both old event subscription kinds`() {
        val plugin = FakePlugin("DispatchPlugin")
        var groupCount = 0
        var memberCount = 0
        val groupHandle = BotEventDispatcher.registerGroupMessageHandler { groupCount += 1 }
        BotEventDispatcher.bindPluginLifecycle(plugin, groupHandle)
        val memberHandle = BotEventDispatcher.registerMemberDecreaseHandler { memberCount += 1 }
        BotEventDispatcher.bindPluginLifecycle(plugin, memberHandle)
        val generation = PluginLifecycleRegistry.activeGeneration(PluginKey.of(plugin))

        BotEventDispatcher.dispatchGroupMessage("m", "1", "2")
        BotEventDispatcher.dispatchUserDecrease("1", "2")
        assertEquals(1, groupCount)
        assertEquals(1, memberCount)

        BotEventDispatcher.unregisterAllFor(plugin)

        BotEventDispatcher.dispatchGroupMessage("m", "1", "2")
        BotEventDispatcher.dispatchUserDecrease("1", "2")
        assertEquals(1, groupCount)
        assertEquals(1, memberCount)
        assertFalse(PluginLifecycleRegistry.isActive(generation!!))
    }

    @Test
    fun `clearAllListeners closes old event handles but preserves command and action handles`() {
        val plugin = FakePlugin("ClearPlugin")
        var eventClosed = 0
        var commandClosed = 0
        PluginLifecycleRegistry.register(plugin, HandleKind.EVENT) { eventClosed += 1 }
        PluginLifecycleRegistry.register(plugin, HandleKind.COMMAND) { commandClosed += 1 }

        BotEventDispatcher.clearAllListeners()

        assertEquals(1, eventClosed)
        assertEquals(0, commandClosed)
        assertTrue(PluginLifecycleRegistry.isActive(PluginLifecycleRegistry.activeGeneration(PluginKey.of(plugin))!!))

        PluginLifecycleRegistry.onPluginDisabled(plugin, null)
        assertEquals(1, commandClosed)
    }
}