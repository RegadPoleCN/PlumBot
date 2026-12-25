// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.listener

import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakePlatformContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CommandOwnerSwitchTest {
    private fun fullConfig(owner: String? = null): MutableMap<String, Any> = linkedMapOf(
        "command.prefix" to "/",
        "list" to listOf("listcmd"),
        "addBind" to listOf("addbind"),
        "deleteBind" to listOf("delbind"),
        "queryBind" to listOf("querybind"),
        "status" to listOf("statuscmd"),
        "remote_console" to listOf("consolecmd"),
        "avatar" to listOf("avatarcmd"),
        "feature.list.enable" to true,
        "feature.bind.enable" to true,
        "feature.status.enable" to true,
        "feature.remote_console.enable" to true,
        "feature.avatar.enable" to true,
        "feature.message.enable" to true,
        "feature.message.to_server" to true,
        "feature.message.mode" to 0,
        "feature.message.prefix" to "#"
    ).also { if (owner != null) it["bot-ui.builtin-command-owner"] = owner }

    @Test
    fun `owner defaults to legacy and answers help without catalog-only config`() {
        // Only the prefix is configured: a catalog build would reject six empty trigger lists.
        val ctx = FakePlatformContext(mapOf("command.prefix" to "/"))
        val bot = FakeBot(ctx)
        DefaultBotHandler(ctx, bot).onGroupMessage("/help", "10000", "20000")
        assertTrue(bot.sentMessages.isNotEmpty(), "default owner must take the old help path")
    }

    @Test
    fun `unknown owner warns once and falls back to legacy`() {
        val ctx = FakePlatformContext(fullConfig("bogus"))
        val bot = FakeBot(ctx)
        val handler = DefaultBotHandler(ctx, bot)
        handler.onGroupMessage("/help", "10000", "20000")
        handler.onGroupMessage("/help", "10000", "20000")
        assertEquals(1, ctx.logs.count { it.contains("值无效") }, ctx.logs.toString())
        assertTrue(bot.sentMessages.isNotEmpty())
    }

    @Test
    fun `catalog owner takes the catalog path and catches a handler failure`() {
        val ctx = FakePlatformContext(fullConfig("catalog"))
        val bot = FakeBot(ctx)
        val handler = DefaultBotHandler(ctx, bot)
        // FakePlatformContext.playerService is TODO: the legacy path would throw this out, while
        // the catalog path catches handler Throwables and records an ERROR instead of forwarding.
        handler.onGroupMessage("/listcmd", "10000", "20000")
        assertTrue(ctx.logs.any { it.contains("内置命令执行失败") }, ctx.logs.toString())
        assertTrue(ctx.sentMessages.isEmpty(), "a matched catalog command must not fall through to chat")
    }

    @Test
    fun `owner is read again on every message without reload`() {
        val ctx = FakePlatformContext(fullConfig("legacy"))
        val bot = FakeBot(ctx)
        val handler = DefaultBotHandler(ctx, bot)
        assertFailsWith<NotImplementedError> { handler.onGroupMessage("/listcmd", "10000", "20000") }
        ctx.set("bot-ui.builtin-command-owner", "catalog")
        handler.onGroupMessage("/listcmd", "10000", "20000")
        assertTrue(ctx.logs.any { it.contains("内置命令执行失败") })
    }

    @Test
    fun `catalog owner reads reloaded aliases per message`() {
        val ctx = FakePlatformContext(fullConfig("catalog"))
        val bot = FakeBot(ctx)
        val handler = DefaultBotHandler(ctx, bot)
        handler.onGroupMessage("/avatarcmd", "10000", "20000")
        val afterFirst = bot.sentMessages.size
        assertTrue(afterFirst > 0)

        ctx.set("avatar", listOf("newavatar"))
        ctx.reload()
        handler.onGroupMessage("/avatarcmd", "10000", "20000")
        assertTrue(ctx.sentMessages.isNotEmpty(), "old alias after reload must fall through to chat")

        handler.onGroupMessage("/newavatar", "10000", "20000")
        assertTrue(bot.sentMessages.size > afterFirst, "new alias after reload must match")
    }
}