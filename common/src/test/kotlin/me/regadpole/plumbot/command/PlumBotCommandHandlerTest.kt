// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.command

import me.regadpole.plumbot.bot.BotFailureSource
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.bot.BotReloadResult
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakeBotFactory
import me.regadpole.plumbot.testing.FakePlatformContext
import me.regadpole.plumbot.utils.toPlainText
import net.kyori.adventure.text.Component
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `/plumbot` 三端统一实现的语义测试。
 *
 * 各端自写一份 help/status/bind 时文案与边界会漂移（例如 Hytale 的 `bind add` 参数校验
 * 顺序与另外两端不同）。公共语义钉死在 common，本类就是那份契约。
 */
class PlumBotCommandHandlerTest {

    private class RecordingOutput : CommandOutput {
        private val messages = mutableListOf<Component>()

        override fun send(message: Component) {
            messages += message
        }

        fun plain(): List<String> = messages.map { it.toPlainText() }

        fun joined(): String = plain().joinToString("\n")
    }

    private class FakeHost(
        private val reloadError: Exception? = null,
        private val botResult: BotReloadResult = BotReloadResult.Unchanged("onebot"),
        private val throwBeforeCallback: Throwable? = null,
        private val throwAfterCallback: Throwable? = null,
    ) : CommandHost {
        var reloadCount = 0
        var reloadBotCount = 0
        var kickedPlayer: String? = null
        var playerCount = 3

        override val displayName: String = "PlumBot Test"

        override fun reloadPlugin() {
            reloadCount++
            reloadError?.let { throw it }
        }

        override fun reloadBot(onComplete: (BotReloadResult) -> Unit) {
            reloadBotCount++
            throwBeforeCallback?.let { throw it }
            onComplete(botResult)
            throwAfterCallback?.let { throw it }
        }

        override fun onlinePlayerCount(): Int = playerCount

        override fun kickPlayer(playerName: String) {
            kickedPlayer = playerName
        }
    }

    @AfterTest
    fun cleanup() {
        BotProvider.unloadBot()
        BotProvider.clearFactories()
    }

    private fun run(host: CommandHost, vararg args: String): RecordingOutput {
        val output = RecordingOutput()
        PlumBotCommandHandler(host).execute(output, args.toList())
        return output
    }

    @Test
    fun `no args prints the help with every subcommand`() {
        val output = run(FakeHost())
        val text = output.joined()
        assertTrue(text.contains("PlumBot 指令帮助"), text)
        assertTrue(text.contains("/plumbot reload"), text)
        assertTrue(text.contains("/plumbot status"), text)
        assertTrue(text.contains("/plumbot bind query"), text)
        assertTrue(text.contains("/plumbot render doctor"), text)
        assertTrue(text.contains("/plumbot doctor echo"), text)
        assertTrue(text.contains("/plumbot render stats"), text)
        assertTrue(text.contains("/plumbot render reset"), text)
        assertTrue(text.contains("敏感词库与 Bot 连接"), text)
        assertEquals(11, output.plain().size, "帮助应为 1 行标题 + 10 行指令")
    }

    @Test
    fun `reload reports unchanged result through the host`() {
        val host = FakeHost(botResult = BotReloadResult.Unchanged("onebot"))
        val output = run(host, "reload")
        assertEquals(1, host.reloadCount)
        assertEquals(1, host.reloadBotCount)
        assertTrue(output.joined().contains("Bot 连接未变化（onebot）"), output.joined())
    }

    @Test
    fun `reload reports switched bot with previous and current type`() {
        val host = FakeHost(botResult = BotReloadResult.Reloaded("onebot", "milky"))
        val output = run(host, "reload")
        val text = output.joined()
        assertTrue(text.contains("onebot → milky"), text)
    }

    @Test
    fun `reload failure keeps old connection message when previous was kept`() {
        val host = FakeHost(
            botResult = BotReloadResult.Failed("milky", "连接失败", previousKept = true, previousType = "onebot")
        )
        val output = run(host, "reload")
        assertTrue(output.joined().contains("旧连接保留"), output.joined())
    }

    @Test
    fun `reload failure reports no available bot when there was no previous bot`() {
        val host = FakeHost(
            botResult = BotReloadResult.Failed("milky", "连接失败", previousKept = true, previousType = null)
        )
        val output = run(host, "reload")
        assertTrue(output.joined().contains("当前无可用 Bot"), output.joined())
    }

    @Test
    fun `reload failure reports old connection stopped when replacement failed after stop`() {
        val host = FakeHost(
            botResult = BotReloadResult.Failed("milky", "启动失败", previousKept = false, previousType = "onebot")
        )
        val output = run(host, "reload")
        assertTrue(output.joined().contains("旧连接已停止"), output.joined())
    }

    @Test
    fun `reload failure reports no available bot when the old connection was already stopped`() {
        val host = FakeHost(
            botResult = BotReloadResult.Failed("milky", "启动失败", previousKept = false, previousType = null)
        )
        val output = run(host, "reload")
        assertTrue(output.joined().contains("当前无可用 Bot"), output.joined())
        assertFalse(output.joined().contains("旧连接已停止"), "没有旧连接时不得声称旧连接已停止：" + output.joined())
    }

    @Test
    fun `reload plugin failure does not start bot reload`() {
        val host = FakeHost(reloadError = IllegalStateException("boom"))
        val output = run(host, "reload")
        assertTrue(output.joined().contains("重载失败: boom"), output.joined())
        assertEquals(0, host.reloadBotCount)
    }

    @Test
    fun `callback throwing after reply does not emit a second message`() {
        val host = FakeHost(throwAfterCallback = IllegalStateException("late boom"))
        val output = run(host, "reload")
        assertEquals(1, output.plain().size, output.joined())
        assertTrue(output.joined().contains("Bot 连接未变化"), output.joined())
    }

    @Test
    fun `status shows the host display name and live player count`() {
        val output = run(FakeHost(), "status")
        val text = output.joined()
        assertTrue(text.contains("[PlumBot Test 运行状态]"), text)
        assertTrue(text.contains("在线玩家数: 3"), text)
    }

    @Test
    fun `status shows online bot without failure`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(bot))
        BotProvider.loadBot(context, "fake", "fp")

        val text = run(FakeHost(), "status").joined()
        assertTrue(text.contains("Bot 状态: ONLINE"), text)
        assertTrue(text.contains("最近失败: 无"), text)
    }

    @Test
    fun `status shows startup failure when no bot is connected`() {
        BotProvider.recordFailure(BotFailureSource.STARTUP, "onebot", "连接被拒绝")
        val text = run(FakeHost(), "status").joined()
        assertTrue(text.contains("Bot 类型: 未连接（onebot）"), text)
        assertTrue(text.contains("Bot 状态: 未连接"), text)
        assertTrue(text.contains("最近失败: 启动 · 连接被拒绝"), text)
    }

    @Test
    fun `status shows runtime failure together with online state`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(bot))
        BotProvider.loadBot(context, "fake", "fp")
        BotProvider.recordFailure(BotFailureSource.RELOAD, "fake", "重载失败")

        val text = run(FakeHost(), "status").joined()
        assertTrue(text.contains("Bot 状态: ONLINE"), text)
        assertTrue(text.contains("最近失败: 重载 · 重载失败"), text)
    }

    @Test
    fun `render without a platform service reports the gap instead of failing`() {
        val output = run(FakeHost(), "render", "doctor")
        assertTrue(output.joined().contains("未接入渲染诊断"), output.joined())
    }

    @Test
    fun `doctor echo prints platform diagnostics without dispatching commands`() {
        val output = RecordingOutput()
        PlumBotCommandHandler(FakeHost(), null) { listOf("候选通道: paper_feedback -> console", "最近一次: 本会话尚未执行") }
            .execute(output, listOf("doctor", "echo"))
        val text = output.joined()
        assertTrue(text.contains("远程控制台回显诊断"), text)
        assertTrue(text.contains("候选通道: paper_feedback -> console"), text)
        assertTrue(text.contains("探测只读"), text)
    }

    @Test
    fun `doctor defaults to render diagnosis`() {
        val output = run(FakeHost(), "doctor")
        assertTrue(output.joined().contains("未接入渲染诊断"), output.joined())
    }

    @Test
    fun `unknown subcommand is rejected with guidance`() {
        val output = run(FakeHost(), "nope")
        assertTrue(output.joined().contains("未知子命令"), output.joined())
    }

    @Test
    fun `bind usage is printed before touching the database`() {
        val output = run(FakeHost(), "bind")
        assertTrue(output.joined().contains("用法: /plumbot bind"), output.joined())
    }

    @Test
    fun `suggestions cover top level and bind subcommands`() {
        val handler = PlumBotCommandHandler(FakeHost())
        assertEquals(listOf("reload", "status", "bind", "render", "doctor"), handler.suggest(emptyList()))
        assertEquals(listOf("status"), handler.suggest(listOf("st")))
        assertEquals(listOf("query", "add", "remove"), handler.suggest(listOf("bind", "")))
        assertEquals(listOf("doctor", "install", "stats", "reset"), handler.suggest(listOf("render", "")))
        assertEquals(listOf("install"), handler.suggest(listOf("render", "ins")))
        assertEquals(listOf("render", "echo"), handler.suggest(listOf("doctor", "")))
        assertEquals(listOf("echo"), handler.suggest(listOf("doctor", "ec")))
        assertEquals(emptyList(), handler.suggest(listOf("status", "")))
    }
}
