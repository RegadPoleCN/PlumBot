// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.event.GroupMemberDecreaseEvent
import me.regadpole.plumbot.api.event.GroupMessageEvent
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class BotEventDispatcherTest {

    private class DummyPlugin(override val name: String = "DummyPlugin") : Plugin {
        override val version: String = "1.0.0"
        override val isEnabled: Boolean = true
    }

    @BeforeTest
    fun reset() {
        BotEventDispatcher.clearAllListeners()
    }

    @AfterTest
    fun tearDown() {
        BotEventDispatcher.clearAllListeners()
    }

    @Test
    fun `register unregister round-trip`() {
        var fired = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { fired++ }
        BotEventDispatcher.dispatchGroupMessage("m", "1", "2")
        assertEquals(1, fired)
        handle.close()
        BotEventDispatcher.dispatchGroupMessage("m", "1", "2")
        assertEquals(1, fired)
    }

    @Test
    fun `handler exception is isolated`() {
        BotEventDispatcher.registerGroupMessageHandler { throw IllegalStateException("boom") }
        var secondFired = false
        BotEventDispatcher.registerGroupMessageHandler { secondFired = true }
        BotEventDispatcher.dispatchGroupMessage("m", "1", "2")
        assertTrue(secondFired, "second listener should still execute even if first throws")
    }

    @Test
    fun `clearAllListeners drops everything`() {
        BotEventDispatcher.registerGroupMessageHandler { fail("should not fire") }
        BotEventDispatcher.registerMemberDecreaseHandler { fail("should not fire") }
        BotEventDispatcher.clearAllListeners()
        BotEventDispatcher.dispatchGroupMessage("m", "1", "2")
        BotEventDispatcher.dispatchUserDecrease("1", "2")
    }

    @Test
    fun `bindPluginLifecycle unregisters on plugin disable`() {
        val plugin = DummyPlugin()
        var count = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { count++ }
        BotEventDispatcher.bindPluginLifecycle(plugin, handle)

        BotEventDispatcher.dispatchGroupMessage("hello", "10", "20")
        assertEquals(1, count)

        BotEventDispatcher.unregisterAllFor(plugin)

        BotEventDispatcher.dispatchGroupMessage("hello", "10", "20")
        assertEquals(1, count)
    }
}
