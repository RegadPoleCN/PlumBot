// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.command

import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.config.Messages
import me.regadpole.plumbot.database.DatabaseProvider
import me.regadpole.plumbot.testing.RecordingDatabase
import me.regadpole.plumbot.utils.toPlainText
import net.kyori.adventure.text.Component
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `/plumbot bind add` 的账号参数校验：统一走 Messages.idInvalid，而不是各写一份字面量。 */
class PlumBotCommandHandlerBindIdTest {

    private class RecordingOutput : CommandOutput {
        private val messages = mutableListOf<Component>()
        override fun send(message: Component) { messages += message }
        fun plain(): List<String> = messages.map { it.toPlainText() }
        fun joined(): String = plain().joinToString("\n")
    }

    private class FakeHost : CommandHost {
        override val displayName: String = "PlumBot Test"
        override fun reloadPlugin() {}
        override fun reloadBot(onComplete: (me.regadpole.plumbot.bot.BotReloadResult) -> Unit) {}
        override fun onlinePlayerCount(): Int = 0
        override fun kickPlayer(playerName: String) {}
    }

    private lateinit var database: RecordingDatabase
    private var savedIdInvalid: String = ""

    @BeforeTest
    fun setUp() {
        savedIdInvalid = Messages.idInvalid
        Messages.idInvalid = "账号[%id%]无效，上限%max%"
        database = RecordingDatabase()
        DatabaseProvider.start(database)
    }

    @AfterTest
    fun tearDown() {
        DatabaseProvider.shutdown()
        Messages.idInvalid = savedIdInvalid
    }

    private fun run(vararg args: String): RecordingOutput {
        val output = RecordingOutput()
        PlumBotCommandHandler(FakeHost()).execute(output, args.toList())
        return output
    }

    @Test
    fun `bind add 空账号走 idInvalid 模板`() {
        val output = run("bind", "add", "", "Steve")

        assertEquals(listOf("账号[]无效，上限" + BotIds.MAX_ID_LENGTH), output.plain())
        assertTrue(database.getByName("Steve") == null, "非法参数不得写库")
    }

    @Test
    fun `bind add 超长账号走 idInvalid 模板`() {
        val tooLong = "9".repeat(BotIds.MAX_ID_LENGTH + 1)
        val output = run("bind", "add", tooLong, "Steve")

        assertEquals(listOf("账号[" + tooLong + "]无效，上限" + BotIds.MAX_ID_LENGTH), output.plain())
        assertTrue(database.getByName("Steve") == null, "非法参数不得写库")
    }

    @Test
    fun `bind add 非数字但合法账号可以正常绑定`() {
        val output = run("bind", "add", "kook:123", "Steve")

        assertTrue(output.joined().contains("绑定"), output.joined())
        assertEquals("kook:123", database.getByName("Steve")?.userId, "非数字账号是合法 ID，必须原样落库")
    }
}
