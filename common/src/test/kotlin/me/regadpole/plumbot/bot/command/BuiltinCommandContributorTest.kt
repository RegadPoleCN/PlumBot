// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakePlatformContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BuiltinCommandContributorTest {
    private fun config(): MutableMap<String, Any> = linkedMapOf(
        "command.prefix" to "/",
        "list" to listOf("list"),
        "addBind" to listOf("addBind"),
        "deleteBind" to listOf("deleteBind"),
        "queryBind" to listOf("queryBind"),
        "status" to listOf("status"),
        "remote_console" to listOf("remote_console"),
        "avatar" to listOf("avatar"),
        "feature.list.enable" to true,
        "feature.bind.enable" to true,
        "feature.status.enable" to true,
        "feature.remote_console.enable" to true,
        "feature.avatar.enable" to true
    )

    private fun contributor(ctx: FakePlatformContext): BuiltinCommandContributor {
        val bot = FakeBot(ctx)
        return BuiltinCommandContributor(ctx, BotCommandService(ctx, bot))
    }

    @Test
    fun allBuiltInSpecsMatchTheContractedIdsModesAndAccess() {
        val ctx = FakePlatformContext(config())
        val contributor = contributor(ctx)
        val specs = contributor.buildSpecs()

        assertEquals(
            listOf(
                "plumbot:help",
                "plumbot:list",
                "plumbot:bind.apply",
                "plumbot:bind.remove",
                "plumbot:bind.query",
                "plumbot:status",
                "plumbot:remote-console",
                "plumbot:avatar"
            ),
            specs.map { it.id.value }
        )

        val byId = specs.associateBy { it.id.value }
        assertEquals(CommandArgumentMode.NONE, byId.getValue("plumbot:list").argumentMode)
        assertEquals(CommandArgumentMode.REQUIRED, byId.getValue("plumbot:bind.apply").argumentMode)
        assertEquals(CommandArgumentMode.REQUIRED, byId.getValue("plumbot:bind.remove").argumentMode)
        assertEquals(CommandArgumentMode.OPTIONAL, byId.getValue("plumbot:bind.query").argumentMode)
        assertEquals(CommandArgumentMode.NONE, byId.getValue("plumbot:status").argumentMode)
        assertEquals(CommandArgumentMode.OPTIONAL, byId.getValue("plumbot:remote-console").argumentMode)
        assertEquals(CommandArgumentMode.OPTIONAL, byId.getValue("plumbot:avatar").argumentMode)
        assertEquals(CommandArgumentMode.NONE, byId.getValue("plumbot:help").argumentMode)
        assertEquals(CommandAccess.BOT_ADMIN, byId.getValue("plumbot:remote-console").access)
        assertTrue(specs.filter { it.id.value != "plumbot:remote-console" }.all { it.access == CommandAccess.EVERYONE })
        assertEquals(listOf("help", "帮助"), byId.getValue("plumbot:help").triggers)
        assertTrue(byId.getValue("plumbot:help").caseInsensitive)
        assertTrue(specs.filter { it.id.value != "plumbot:help" }.none { it.caseInsensitive })
        assertTrue(specs.all { it.displayName.isNotBlank() && it.description.isNotBlank() })
    }

    @Test
    fun builtInDirectoryIsFullyInstalledAndHelpWinsCaseInsensitiveTies() {
        val ctx = FakePlatformContext(config())
        val contributor = contributor(ctx)
        val catalog = contributor.newCatalog()
        assertEquals(8, catalog.all().size)
        assertTrue(catalog.all().all { it.builtIn })
        assertEquals("plumbot:help", catalog.matchText("/HELP", "/")?.spec?.id?.value)
        assertEquals("plumbot:help", catalog.matchText("/help", "/")?.spec?.id?.value)
        assertEquals(null, catalog.matchText("/help with-args", "/"))
    }

    @Test
    fun triggersAreRebuiltFromCurrentConfigOnEveryBuild() {
        val ctx = FakePlatformContext(config())
        val contributor = contributor(ctx)
        assertEquals(listOf("list"), contributor.buildSpecs()[1].triggers)
        ctx.set("list", listOf("online", "在线"))
        assertEquals(listOf("online", "在线"), contributor.buildSpecs()[1].triggers)
    }

    @Test
    fun disabledFeatureConsumesWithoutCallingTheServiceOrForwarding() {
        val ctx = FakePlatformContext(config())
        ctx.set("feature.list.enable", false)
        val contributor = contributor(ctx)
        assertTrue(contributor.dispatch("plumbot:list", "", "g", "u", "/"))
        assertTrue(ctx.logs.any { it.contains("已关闭") })
        assertTrue(ctx.consoleCommands.isEmpty())
        assertFalse(contributor.dispatch("plumbot:missing", "", "g", "u", "/"))
    }

    @Test
    fun botAdminCommandIsConsumedAndAuditedForNonAdmin() {
        val ctx = FakePlatformContext(config())
        val contributor = contributor(ctx)
        val match = assertNotNull(contributor.newCatalog().matchText("/remote_console op test", "/"))
        assertTrue(contributor.dispatch(match, "g", "10001", "/"))
        assertTrue(ctx.logs.any { it.contains("命令被拒绝") })
        assertTrue(ctx.consoleCommands.isEmpty())
    }
}