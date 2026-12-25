// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.api

import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.BotNotReadyException
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.config.YamlConfigurator
import me.regadpole.plumbot.internal.HealthCounters
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.internal.createPlumBotApi
import me.regadpole.plumbot.render.RenderProvider
import me.regadpole.plumbot.task.TaskProviderImpl
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakeBotFactory
import me.regadpole.plumbot.testing.FakePlatformContext
import net.kyori.adventure.text.Component
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.io.File
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * C03: 旧 PlumBotAPI 发送入口的对外契约（改造前后必须逐项一致）。
 *
 * 这些测试只关心旧入口直接调用 IBot 旧原语这一条路；新 BotUi.send 对旧 adapter 的
 * 文本降级由 LegacyUiAdapterTest 覆盖。
 */
class PlumBotApiLegacySendContractTest {

    /** Kotlin 协程栈跟踪恢复会复制异常并把原异常放回 cause，链上会多一层同名异常。 */
    private fun Throwable.causeChain(): List<Throwable> {
        val chain = ArrayList<Throwable>()
        var current: Throwable? = this
        while (current != null) {
            if (chain.any { it === current }) break
            chain += current
            current = current.cause
        }
        return chain
    }

    private fun Throwable.rootCause(): Throwable = causeChain().last()

    private class StubPlugin(
        private val context: PlatformContext,
        private val configValue: YamlConfigurator
    ) : PlumBot {
        override lateinit var datasource: YamlConfigurator
        override var dataDirectory: Path = Files.createTempDirectory("plumbot-legacy-send-test")
        override var debugProvider: DebugProvider = DebugProvider(this)

        override var config: YamlConfigurator
            get() = configValue
            set(value) {
                throw UnsupportedOperationException("测试不支持替换配置")
            }

        override val platform: PlatformContext
            get() = context

        override fun log(level: LogLevel, log: String) = Unit
        override fun sendMessage(message: Component) = Unit
        override fun kickPlayer(name: String) = Unit
        override fun listPlayers(): List<String> = emptyList()
        override fun listPlayerString(): String = ""
        override fun loadDependencies() = Unit
    }

    private class LegacyRecordingBot(context: FakePlatformContext) : FakeBot(context) {
        val calls = mutableListOf<String>()
        var sendMsgCalls = 0
        var groupPicWithTextCalls = 0
        var userPicWithTextCalls = 0
        var failGroups: Set<String> = emptySet()
        var imageFileResult = true
        var imageBytesResult = true
        var imageFileFailure: Throwable? = null
        var imageBytesFailure: Throwable? = null

        override fun sendMsg(isGroup: Boolean, targetId: String, message: String?, isPic: Boolean) {
            sendMsgCalls++
            super.sendMsg(isGroup, targetId, message, isPic)
        }

        override fun sendGroupMsg(targetId: String, message: String) {
            calls += "groupText|" + targetId + "|" + message
            if (targetId in failGroups) throw IllegalStateException("连接失败: " + targetId)
            super.sendGroupMsg(targetId, message)
        }

        override fun sendUserMsg(targetId: String, message: String) {
            calls += "userText|" + targetId + "|" + message
            super.sendUserMsg(targetId, message)
        }

        override fun sendGroupMsgAt(targetId: String, userId: String, message: String) {
            calls += "groupAt|" + targetId + "|" + userId + "|" + message
        }

        override fun sendGroupMsgAtAll(targetId: String, message: String) {
            calls += "groupAtAll|" + targetId + "|" + message
        }

        override fun sendGroupPicWithText(targetId: String, message: String) {
            groupPicWithTextCalls++
            super.sendGroupPicWithText(targetId, message)
        }

        override fun sendUserPicWithText(targetId: String, message: String) {
            userPicWithTextCalls++
            super.sendUserPicWithText(targetId, message)
        }

        override fun sendGroupImage(targetId: String, imageFile: File): Boolean {
            calls += "groupImageFile|" + targetId + "|" + imageFile.name
            imageFileFailure?.let { throw it }
            return imageFileResult
        }

        override fun sendGroupImage(targetId: String, imageBytes: ByteArray): Boolean {
            calls += "groupImageBytes|" + targetId + "|" + imageBytes.size
            imageBytesFailure?.let { throw it }
            return imageBytesResult
        }
    }

    private lateinit var context: FakePlatformContext
    private lateinit var bot: LegacyRecordingBot
    private lateinit var api: PlumBotAPI

    private fun configOf(): YamlConfigurator {
        val yaml = """
            groups:
              - "100"
              - "200"
        """.trimIndent()
        val node = YamlConfigurationLoader.builder()
            .source { StringReader(yaml).buffered() }
            .build()
            .load()
        return YamlConfigurator(node)
    }

    @BeforeTest
    fun setUp() {
        RenderProvider.shutdown()
        HealthCounters.reset()
        context = FakePlatformContext()
        bot = LegacyRecordingBot(context)
        BotProvider.registerFactory(FakeBotFactory(bot))
        BotProvider.loadBot(context, "fake", "fp")
        api = createPlumBotApi(StubPlugin(context, configOf()))
    }

    @AfterTest
    fun tearDown() {
        BotProvider.unloadBot()
        BotProvider.clearFactories()
        TaskProviderImpl.shutdown()
        RenderProvider.shutdown()
        HealthCounters.reset()
    }

    @Test
    fun old_text_api_keeps_empty_whitespace_and_colour_contract() = runBlocking {
        api.sendGroupMessage("100", "")
        api.sendGroupMessage("100", "   ")
        api.sendGroupMessage("100", "&a红§b蓝")
        api.sendUserMessage("u-1", "  raw  ")

        assertEquals(
            listOf("groupText|100|   ", "groupText|100|红蓝", "userText|u-1|  raw  "),
            bot.calls
        )
        assertEquals(4, bot.sendMsgCalls)
        assertEquals(listOf("   ", "红蓝", "  raw  "), bot.sentMessages)
    }

    @Test
    fun old_text_api_does_not_apply_ui_validation_limits() = runBlocking {
        val long = "x".repeat(5000)
        api.sendGroupMessage("100", long)
        assertEquals(5000, bot.sentMessages.single().length)
    }

    @Test
    fun sendGroupMessageAt_and_AtAll_pass_arguments_verbatim() = runBlocking {
        api.sendGroupMessageAt("100", "u9", "  &ahello  ")
        api.sendGroupMessageAtAll("100", "@全体 and  ")

        assertEquals(
            listOf("groupAt|100|u9|  &ahello  ", "groupAtAll|100|@全体 and  "),
            bot.calls
        )
        assertTrue(bot.sentMessages.isEmpty())
        assertEquals(0, bot.sendMsgCalls)
    }

    @Test
    fun asImage_uses_legacy_render_route_and_falls_back_to_text_without_portal() = runBlocking {
        api.sendGroupMessage("100", "hello", true)
        api.sendUserMessage("u-1", "hi", true)

        assertEquals(1, bot.groupPicWithTextCalls)
        assertEquals(1, bot.userPicWithTextCalls)
        assertEquals(listOf("groupText|100|hello", "userText|u-1|hi"), bot.calls)
        assertEquals(listOf("hello", "hi"), bot.sentMessages)
    }

    @Test
    fun sendGroupImage_validates_file_and_bytes_and_preserves_success_false_and_exception() = runBlocking {
        val file = Files.createTempFile("plumbot-legacy-image", ".png").toFile()
        file.writeText("png")

        api.sendGroupImage("100", file)
        assertEquals("groupImageFile|100|" + file.name, bot.calls.last())

        api.sendGroupImage("100", byteArrayOf(1, 2, 3))
        assertEquals("groupImageBytes|100|3", bot.calls.last())

        val missing = context.tempDir.resolve("missing.png").toFile()
        val missingEx = assertFailsWith<IllegalArgumentException> { api.sendGroupImage("100", missing) }
        assertTrue(missingEx.message!!.startsWith("指定图片文件不存在: "))

        val emptyEx = assertFailsWith<IllegalArgumentException> { api.sendGroupImage("100", ByteArray(0)) }
        assertEquals("图片字节为空", emptyEx.message)

        bot.imageBytesResult = false
        val bytesFalse = assertFailsWith<BotMessageSendException> { api.sendGroupImage("100", byteArrayOf(7)) }
        assertEquals("发送群图片失败 (群: 100)：协议层未送达", bytesFalse.message)
        assertTrue(bytesFalse.causeChain().all { it is BotMessageSendException })

        bot.imageFileResult = false
        val fileFalse = assertFailsWith<BotMessageSendException> { api.sendGroupImage("100", file) }
        assertEquals("发送群图片失败 (群: 100)：协议层未送达", fileFalse.message)
        assertTrue(fileFalse.causeChain().all { it is BotMessageSendException })

        val failure = IllegalStateException("通道故障")
        bot.imageFileFailure = failure
        val wrapped = assertFailsWith<BotMessageSendException> { api.sendGroupImage("100", file) }
        assertEquals("发送群图片失败 (群: 100)", wrapped.message)
        assertSame(failure, wrapped.rootCause())

        bot.imageFileFailure = null
        bot.imageFileResult = true
        bot.imageBytesFailure = IllegalStateException("字节通道故障")
        val wrappedBytes = assertFailsWith<BotMessageSendException> { api.sendGroupImage("100", byteArrayOf(1)) }
        assertEquals("发送群图片失败 (群: 100)", wrappedBytes.message)
        assertTrue(wrappedBytes.rootCause() is IllegalStateException)
    }

    @Test
    fun group_send_failure_is_wrapped_and_broadcast_ignores_single_group_failure() = runBlocking {
        bot.failGroups = setOf("100")
        val ex = assertFailsWith<BotMessageSendException> { api.sendGroupMessage("100", "x") }
        assertEquals("发送群消息失败 (群: 100)", ex.message)
        assertTrue(ex.rootCause() is IllegalStateException)
        assertEquals("连接失败: 100", ex.rootCause().message)

        bot.calls.clear()
        api.broadcastToAllGroups("hi")

        assertEquals(setOf("groupText|100|hi", "groupText|200|hi"), bot.calls.toSet())
        assertEquals(listOf("hi"), bot.sentMessages)
    }

    @Test
    fun async_send_uses_future_and_reports_wrapped_failure() {
        api.sendGroupMessageAsync("100", "async hi").get(3, TimeUnit.SECONDS)
        assertEquals(listOf("async hi"), bot.sentMessages)

        bot.failGroups = setOf("100")
        val ex = assertFailsWith<ExecutionException> {
            api.sendGroupMessageAsync("100", "bad").get(3, TimeUnit.SECONDS)
        }
        assertTrue(ex.causeChain().any { it is BotMessageSendException })
        assertEquals("发送群消息失败 (群: 100)", ex.causeChain().filterIsInstance<BotMessageSendException>().first().message)

        api.broadcastToAllGroupsAsync("broadcast").get(3, TimeUnit.SECONDS)
        assertEquals(listOf("async hi", "broadcast"), bot.sentMessages)
    }

    @Test
    fun old_send_api_throws_BotNotReadyException_when_no_bot(): Unit {
        runBlocking {
            BotProvider.unloadBot()
            BotProvider.clearFactories()
            assertFailsWith<BotNotReadyException> { api.sendGroupMessage("100", "x") }
        }
    }
}
