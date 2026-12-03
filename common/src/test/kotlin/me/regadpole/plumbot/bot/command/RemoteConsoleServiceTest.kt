// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakePlatformContext
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 远程控制台的端到端契约：闸门、输出归一化与截断联动。
 *
 * 1. 非管理员被拦截（且不触碰平台调度）；
 * 2. 超频被限流（按 QQ）；
 * 3. 控制序列在进聊天前清理（否则聊天里是乱码，且会吃掉截断额度）；
 * 4. `max_output_length` 超过平台捕获上限时**钳制并显式告知**，不静默不一致。
 */
class RemoteConsoleServiceTest {

    private val adminQq = "10001"
    private val groupId = "20002"

    private fun context(extra: Map<String, Any> = emptyMap()): FakePlatformContext =
        FakePlatformContext(
            mapOf(
                "feature.remote_console.enable" to true,
                "feature.remote_console.log_commands" to true,
                "feature.remote_console.max_output_length" to 1500,
                "feature.remote_console.rate_limit_per_minute" to 10,
                "feature.remote_console.max_concurrent" to 4,
                "admins" to listOf(adminQq),
            ) + extra
        )

    private fun service(context: FakePlatformContext): Pair<RemoteConsoleCommandService, FakeBot> {
        val bot = FakeBot(context)
        val commandService = BotCommandService(context, bot)
        return RemoteConsoleCommandService(commandService) to bot
    }

    /** 服务最终把回显交给 bot 或 platform 之一（两条通道都收集，断言更稳）。 */
    private fun allOutput(context: FakePlatformContext, bot: FakeBot): String =
        (context.sentMessages + bot.sentMessages + context.logs).joinToString("\n")

    @Test
    fun `non admins are blocked before the platform is touched`() {
        val context = context()
        val (service, bot) = service(context)

        service.execute("say hi", groupId, userId = "999")

        assertTrue(context.consoleCommands.isEmpty(), "非管理员不得触发平台执行")
        assertTrue(allOutput(context, bot).isNotEmpty(), "应给出明确拒绝提示")
    }

    @Test
    fun `executed output is sanitized before reaching the chat`() {
        val context = context()
        context.consoleCommandResult = { CompletableFuture.completedFuture("\u001B[32m[Server] 完成\u001B[0m\u001B[K") }
        val (service, bot) = service(context)

        service.execute("list", groupId, adminQq)

        assertEquals(listOf("list"), context.consoleCommands, "指令应原样交给平台（去掉前导 /）")
        val output = allOutput(context, bot)
        assertFalse(output.contains('\u001B'), "控制序列必须在进聊天前被清理：$output")
        assertTrue(output.isNotBlank(), "执行后必须给出回显：$output")
        // 本项目单测**不加载 messages.yml**，`Messages.remoteCommandExecuted` 会渲染成
        // `<missing:…>`，正文内容在此不可观测；"内容保留、只去控制序列"由 `ConsoleTextTest` 覆盖。
    }

    @Test
    fun `the same qq is rate limited`() {
        val context = context(mapOf("feature.remote_console.rate_limit_per_minute" to 1))
        val (service, bot) = service(context)

        service.execute("list", groupId, adminQq)
        service.execute("list", groupId, adminQq)

        assertEquals(1, context.consoleCommands.size, "第二次必须被限流，不得执行")
        assertTrue(allOutput(context, bot).contains("频繁"), "限流应给出可理解的提示：${allOutput(context, bot)}")
    }

    @Test
    fun `a synchronous dispatch failure releases the concurrency slot`() {
        val context = context(
            mapOf(
                "feature.remote_console.rate_limit_per_minute" to 0,
                "feature.remote_console.max_concurrent" to 1,
            )
        )
        var failNext = true
        context.consoleCommandResult = { command ->
            if (failNext) {
                failNext = false
                throw IllegalStateException("测试：平台同步失败")
            }
            CompletableFuture.completedFuture("已执行: $command")
        }
        val (service, bot) = service(context)

        service.execute("list", groupId, adminQq)
        // 第一次同步抛异常；若没有释放并发额度，第二次会被 TooManyConcurrent 拦下。
        service.execute("list", groupId, adminQq)

        assertEquals(2, context.consoleCommands.size, "同步异常后并发额度必须释放：${allOutput(context, bot)}")
        val visible = (context.sentMessages + bot.sentMessages).joinToString("\n")
        assertTrue(visible.isNotBlank(), "异常必须告知用户，不能静默吞掉：${allOutput(context, bot)}")
        assertFalse(visible.contains("测试：平台同步失败"), "异常细节不得回显到群聊：$visible")
        assertTrue(
            context.logs.joinToString("\n").contains("测试：平台同步失败"),
            "异常细节应进服务端日志以便排查：${context.logs}"
        )
    }

    @Test
    fun `a limit above the platform ceiling is clamped and reported`() {
        val context = context(mapOf("feature.remote_console.max_output_length" to 99_999))
        context.consoleCommandResult = { CompletableFuture.completedFuture("x".repeat(3_000)) }
        val (service, bot) = service(context)

        service.execute("list", groupId, adminQq)

        val output = allOutput(context, bot)
        assertTrue(output.contains("超过平台捕获上限"), "配置超上限必须显式告知，而不是静默截断：$output")
        assertTrue(
            output.length < 3_000,
            "回显长度应被钳制到平台上限附近（实际 ${output.length}）—— 若等于原始长度说明截断根本没生效"
        )
    }

    @Test
    fun `commands from groups outside the allowlist are rejected`() {
        val context = context(mapOf("feature.remote_console.groups" to listOf("20002")))
        val (service, bot) = service(context)

        service.execute("list", groupId = "30003", userId = adminQq)

        assertEquals(0, context.consoleCommands.size, "允许名单外的群不得派发指令")
        assertTrue(allOutput(context, bot).isNotEmpty(), "应给出明确拒绝提示")
    }

    @Test
    fun `commands from allowed groups still dispatch`() {
        val context = context(mapOf("feature.remote_console.groups" to listOf("20002")))
        val (service, bot) = service(context)

        service.execute("list", groupId, adminQq)

        assertEquals(1, context.consoleCommands.size, "允许名单内的群应正常派发")
    }

    @Test
    fun `an empty group allowlist keeps every group allowed`() {
        val context = context()
        val (service, bot) = service(context)

        service.execute("list", groupId = "30003", userId = adminQq)

        assertEquals(1, context.consoleCommands.size, "未配置 groups 时不应收紧现有行为")
    }

    @Test
    fun `a stuck dispatch times out and frees the concurrency slot`() {
        val context = context(mapOf("feature.remote_console.echo_timeout_ms" to 200))
        context.consoleCommandResult = { CompletableFuture.supplyAsync { Thread.sleep(10_000); "永不完成" } }
        val (service, bot) = service(context)

        service.execute("list", groupId, adminQq)
        assertEquals(1, context.consoleCommands.size)
        Thread.sleep(400) // 等待兜底超时触发

        // 超时后并发额度必须释放：下一次指令应能正常派发
        context.consoleCommandResult = { command -> CompletableFuture.completedFuture("已执行: $command") }
        service.execute("list", groupId, adminQq)
        assertEquals(2, context.consoleCommands.size, "超时后并发额度必须释放：${allOutput(context, bot)}")

        val visible = (context.sentMessages + bot.sentMessages).joinToString("\n")
        assertTrue(visible.contains("remoteCommandTimeout"), "超时应单独告知用户：$visible")
        assertTrue(context.logs.joinToString("\n").contains("超时"), "超时应记录服务端日志：${context.logs}")
    }
}