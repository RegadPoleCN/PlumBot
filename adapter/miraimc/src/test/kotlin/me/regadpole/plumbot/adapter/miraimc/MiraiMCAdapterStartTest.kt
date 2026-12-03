// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.miraimc

import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformPlayerService
import me.regadpole.plumbot.api.platform.PlatformScheduler
import me.regadpole.plumbot.api.platform.PlatformTaskHandle
import me.regadpole.plumbot.api.platform.PlatformType
import net.kyori.adventure.text.Component
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration

private class BadBotIdConfig : PlatformConfig {
    override fun getString(vararg path: String?): String? = "not-a-number"
    override fun getLong(vararg path: String?): Long = 0L
    override fun getInteger(vararg path: String?): Int = 0
    override fun getBoolean(vararg path: String?): Boolean = false
    override fun getStringList(vararg path: String?): List<String?> = emptyList()
    override fun getSubConfig(vararg path: String?): PlatformConfig = this
}

private class StubScheduler : PlatformScheduler {
    private val handle = PlatformTaskHandle { true }
    override fun runSync(task: () -> Unit): PlatformTaskHandle { task(); return handle }
    override fun runAsync(task: () -> Unit): PlatformTaskHandle { task(); return handle }
    override fun runLater(delay: Duration, task: () -> Unit): PlatformTaskHandle = handle
    override fun runLaterAsync(delay: Duration, task: () -> Unit): PlatformTaskHandle = handle
    override fun runRepeating(initialDelay: Duration, period: Duration, task: () -> Unit): PlatformTaskHandle = handle
    override fun runRepeatingAsync(initialDelay: Duration, period: Duration, task: () -> Unit): PlatformTaskHandle = handle
}

private class StubPlayers : PlatformPlayerService {
    override fun kickPlayer(name: String) {}
    override fun listPlayers(): List<String> = emptyList()
    override fun listPlayerString(): String = ""
}

private class RecordingContext : PlatformContext {
    val logs = ConcurrentLinkedQueue<Pair<LogLevel, String>>()
    override val config: PlatformConfig = BadBotIdConfig()
    override val datasource: PlatformConfig = BadBotIdConfig()
    override val dataDirectory = Files.createTempDirectory("plumbot-miraimc-test")
    override val scheduler: PlatformScheduler = StubScheduler()
    override val playerService: PlatformPlayerService = StubPlayers()
    override val platformType: PlatformType = PlatformType.STANDALONE
    override fun log(level: LogLevel, message: String) { logs.add(level to message) }
    override fun sendMessage(message: Component) {}
    override fun isPluginAvailable(name: String): Boolean = false
}

class MiraiMCAdapterStartTest {

    @Test
    fun `non numeric bot id fails closed`() {
        val ctx = RecordingContext()
        val adapter = MiraiMCAdapter(ctx, BotAdapterMetadata(type = "miraimc", displayName = "MiraiMC"))

        val error = assertFailsWith<IllegalStateException> { adapter.start() }

        assertTrue(error.message!!.contains("botId"), "异常信息应指明 botId 配置问题，实际：" + error.message)
        assertEquals(BotState.FAILED, adapter.state, "启动失败必须落到 FAILED，而不是停在 CONNECTING")
        assertTrue(ctx.logs.any { it.first == LogLevel.INFO && it.second.contains("FAILED") },
            "状态迁移应有 FAILED 记录，实际：" + ctx.logs)
    }
}
