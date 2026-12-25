// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.api.bot.BotFactory
import me.regadpole.plumbot.api.bot.BotHandler
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakePlatformContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * **内置 handler 抛异常不得阻断第三方监听器**：内置 handler 里是数据库、渲染、成员查询，任何
 * 一处抛异常（例如库连接断了）若直接冒泡，**所有扩展都收不到事件**且看不出原因。
 */
class BotEventDispatcherIsolationTest {

    @AfterTest
    fun cleanup() {
        BotProvider.unloadBot()
        BotProvider.clearFactories()
        BotEventDispatcher.clearAllListeners()
    }

    @Test
    fun `a throwing built-in handler does not stop third-party listeners`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context)
        BotProvider.registerFactory(factoryOf(bot))
        BotProvider.loadBot(context, bot.metadata.type)

        // loadBot 会用内置 handler 覆盖，因此注入要在其之后
        bot.handler = ExplodingHandler()

        var received = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { received++ }

        BotEventDispatcher.dispatchGroupMessage("hello", groupId = "1", senderId = "2")

        assertEquals(1, received, "内置 handler 抛异常时，第三方监听器仍必须收到事件")
        handle.close()
    }

    @Test
    fun `a healthy built-in handler is still called first`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context)
        BotProvider.registerFactory(factoryOf(bot))
        BotProvider.loadBot(context, bot.metadata.type)

        val recording = RecordingHandler()
        bot.handler = recording

        var received = 0
        val handle = BotEventDispatcher.registerGroupMessageHandler { received++ }

        BotEventDispatcher.dispatchGroupMessage("hi", groupId = "3", senderId = "4")

        assertEquals(1, recording.calls.size, "内置 handler 应被调用一次")
        assertEquals("hi", recording.calls.first())
        assertEquals(1, received)
        handle.close()
    }

    @Test
    fun `an id-aware handler receives the platform message id`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context)
        BotProvider.registerFactory(factoryOf(bot))
        BotProvider.loadBot(context, bot.metadata.type)

        val recording = RecordingIdHandler()
        bot.handler = recording

        BotEventDispatcher.dispatchGroupMessage("hi", groupId = "3", senderId = "4", rawMessageId = "msg-1")

        assertEquals(listOf("hi|msg-1"), recording.calls)
    }

    @Test
    fun `an id-aware handler still works when the platform has no id`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context)
        BotProvider.registerFactory(factoryOf(bot))
        BotProvider.loadBot(context, bot.metadata.type)

        val recording = RecordingIdHandler()
        bot.handler = recording

        BotEventDispatcher.dispatchGroupMessage("hi", groupId = "3", senderId = "4")

        assertEquals(listOf("hi|null"), recording.calls)
    }

    private fun factoryOf(bot: FakeBot): BotFactory = object : BotFactory {
        override val metadata = bot.metadata
        override fun create(context: PlatformContext) = bot
    }

    private class ExplodingHandler : BotHandler {
        override fun onGroupMessage(message: String, groupId: String, userId: String): Unit =
            throw IllegalStateException("built-in handler boom")

        override fun onWhitelistApply(message: String, groupId: String, userId: String) = Unit
        override fun onWhitelistQuery(message: String, groupId: String, userId: String) = Unit
        override fun onWhitelistRemove(message: String, groupId: String, userId: String) = Unit
        override fun onPlayerList(message: String, groupId: String, userId: String) = Unit
        override fun onUserDecrease(groupId: String, userId: String) = Unit
    }

    private class RecordingHandler : BotHandler {
        val calls = mutableListOf<String>()

        override fun onGroupMessage(message: String, groupId: String, userId: String) {
            calls += message
        }

        override fun onWhitelistApply(message: String, groupId: String, userId: String) = Unit
        override fun onWhitelistQuery(message: String, groupId: String, userId: String) = Unit
        override fun onWhitelistRemove(message: String, groupId: String, userId: String) = Unit
        override fun onPlayerList(message: String, groupId: String, userId: String) = Unit
        override fun onUserDecrease(groupId: String, userId: String) = Unit
    }

    private class RecordingIdHandler : BotHandler, RawMessageIdAwareHandler {
        val calls = mutableListOf<String>()

        override fun onGroupMessage(message: String, groupId: String, userId: String) {
            calls += "$message|legacy"
        }

        override fun onGroupMessageWithId(message: String, groupId: String, userId: String, rawMessageId: String?) {
            calls += "$message|$rawMessageId"
        }

        override fun onWhitelistApply(message: String, groupId: String, userId: String) = Unit
        override fun onWhitelistQuery(message: String, groupId: String, userId: String) = Unit
        override fun onWhitelistRemove(message: String, groupId: String, userId: String) = Unit
        override fun onPlayerList(message: String, groupId: String, userId: String) = Unit
        override fun onUserDecrease(groupId: String, userId: String) = Unit
    }
}
