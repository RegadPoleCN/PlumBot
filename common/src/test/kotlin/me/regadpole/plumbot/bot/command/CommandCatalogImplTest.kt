// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CommandCatalogImplTest {
    private fun spec(
        id: String,
        vararg triggers: String,
        displayName: String = id,
        description: String = "",
        usage: String? = null,
        access: CommandAccess = CommandAccess.EVERYONE,
        argumentMode: CommandArgumentMode = CommandArgumentMode.OPTIONAL,
        caseInsensitive: Boolean = false
    ): CommandSpec = CommandSpec(
        id = CommandId(id),
        displayName = displayName,
        triggers = triggers.toList(),
        description = description,
        usage = usage,
        access = access,
        argumentMode = argumentMode,
        caseInsensitive = caseInsensitive,
        handler = {}
    )

    @Test
    fun allAndFindProjectDescriptorsWithoutHandlers() {
        val catalog = CommandCatalogImpl()
        val registered = catalog.registerPluginCommand(
            "Demo",
            spec("demo:hello", "hello", "hi", displayName = "打招呼", description = "desc", usage = "hello [name]", access = CommandAccess.BOT_ADMIN)
        )
        assertEquals(CommandId("demo:hello"), registered.commandId)
        val all = catalog.all()
        assertEquals(1, all.size)
        assertEquals("demo:hello", all.single().id.value)
        assertEquals("打招呼", all.single().displayName)
        assertEquals(listOf("hello", "hi"), all.single().triggers)
        assertEquals("desc", all.single().description)
        assertEquals("hello [name]", all.single().usage)
        assertEquals(CommandAccess.BOT_ADMIN, all.single().access)
        assertEquals(false, all.single().builtIn)
        assertEquals(all.single(), catalog.find(CommandId("demo:hello")))
        assertNull(catalog.find(CommandId("demo:missing")))
        assertEquals("demo", catalog.ownerKeyOf(CommandId("demo:hello")))
    }

    @Test
    fun pluginIdMustBeLowercasedPluginKeyColonLowercaseLocal() {
        val catalog = CommandCatalogImpl()
        assertEquals(CommandId("myplugin:hello"), catalog.registerPluginCommand("MyPlugin", spec("myplugin:hello", "hello")).commandId)
        val bad = listOf("MyPlugin:hello", "myplugin:", "myplugin:-bad", "myplugin:UPPER", "myplugin:has space", "other:hello")
        for (id in bad) {
            assertFailsWith<UiValidationException>(id) { catalog.registerPluginCommand("MyPlugin", spec(id, "x" + id.length)) }
        }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("MyPlugin", spec("myplugin:" + "a".repeat(49), "long")) }
        assertEquals(CommandId("myplugin:" + "a".repeat(48)), catalog.registerPluginCommand("MyPlugin", spec("myplugin:" + "a".repeat(48), "oklong")).commandId)
    }

    @Test
    fun blankPluginNameIsRejected() {
        val error = assertFailsWith<UiValidationException> { CommandCatalogImpl().registerPluginCommand("   ", spec("demo:go", "go")) }
        assertTrue(error.fields.contains("pluginName"))
    }

    @Test
    fun pluginKeyUsesLocaleRootAndAllowsNonAsciiAndColons() {
        val catalog = CommandCatalogImpl()
        catalog.registerPluginCommand("I", spec("i:go", "go1"))
        catalog.registerPluginCommand("插件A", spec("插件a:go", "go2"))
        catalog.registerPluginCommand("My:Plug", spec("my:plug:go", "go3"))
        assertNotNull(catalog.find(CommandId("i:go")))
        assertNotNull(catalog.find(CommandId("插件a:go")))
        assertNotNull(catalog.find(CommandId("my:plug:go")))
    }

    @Test
    fun duplicateCommandIdIsRejected() {
        val catalog = CommandCatalogImpl()
        catalog.registerPluginCommand("Demo", spec("demo:go", "go"))
        val error = assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:go", "other")) }
        assertTrue(error.fields.contains("id"))
        assertEquals(1, catalog.all().size)
    }

    @Test
    fun invalidTriggersAreRejected() {
        val catalog = CommandCatalogImpl()
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:empty")) }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:blank", "   ")) }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:space", "a b")) }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:ctrl", "a" + 1.toChar() + "b")) }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:dup", "go", "go")) }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:dupi", "Go", "go", caseInsensitive = true)) }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("", "go")) }
        assertFailsWith<UiValidationException> { catalog.registerPluginCommand("Demo", spec("demo:nodisplay", "go", displayName = " ")) }
        assertTrue(catalog.all().isEmpty())
    }

    @Test
    fun aliasesAllMatchAndReturnTheSameSpec() {
        val catalog = CommandCatalogImpl()
        val command = spec("demo:go", "go", "g", "go!")
        catalog.registerPluginCommand("Demo", command)
        for (trigger in listOf("go", "g", "go!")) {
            assertSame(command, catalog.match(trigger, "")?.spec)
        }
        assertNull(catalog.match("missing", ""))
    }

    @Test
    fun builtInPriorityBeatsPluginAndCloseFallsBack() {
        val warnings = mutableListOf<String>()
        val catalog = CommandCatalogImpl { warnings.add(it) }
        catalog.registerPluginCommand("Demo", spec("demo:go", "go"))
        val builtin = catalog.registerBuiltin(spec("plumbot:go", "go"))
        assertEquals("plumbot:go", catalog.match("go", "")?.spec?.id?.value)
        assertTrue(warnings.any { it.contains("commandId=demo:go") && it.contains("winner=plumbot:go") })
        assertTrue(catalog.find(CommandId("demo:go")) != null)
        builtin.close()
        assertEquals("demo:go", catalog.match("go", "")?.spec?.id?.value)
    }

    @Test
    fun samePriorityFirstRegisteredWinsAndCloseFallsBack() {
        val warnings = mutableListOf<String>()
        val catalog = CommandCatalogImpl { warnings.add(it) }
        val first = catalog.registerPluginCommand("One", spec("one:go", "go"))
        val second = catalog.registerPluginCommand("Two", spec("two:go", "go"))
        assertEquals("one:go", catalog.match("go", "")?.spec?.id?.value)
        assertTrue(warnings.any { it.contains("commandId=two:go") && it.contains("winner=one:go") })
        first.close()
        assertEquals("two:go", catalog.match("go", "")?.spec?.id?.value)
        first.close()
        assertEquals("two:go", catalog.match("go", "")?.spec?.id?.value)
        assertEquals(1, catalog.all().size)
    }

    @Test
    fun closingAnOldHandleDoesNotRemoveANewRegistrationWithSameId() {
        val catalog = CommandCatalogImpl()
        val old = catalog.registerPluginCommand("Demo", spec("demo:go", "go", displayName = "old"))
        old.close()
        val fresh = catalog.registerPluginCommand("Demo", spec("demo:go", "go", displayName = "new"))
        old.close()
        assertEquals("new", catalog.find(CommandId("demo:go"))?.displayName)
        assertEquals("new", catalog.match("go", "")?.spec?.displayName)
        fresh.close()
        assertNull(catalog.find(CommandId("demo:go")))
    }

    @Test
    fun caseSensitiveCommandsWithDifferentCaseDoNotShadowEachOther() {
        val warnings = mutableListOf<String>()
        val catalog = CommandCatalogImpl { warnings.add(it) }
        catalog.registerPluginCommand("Demo", spec("demo:upper", "Hello"))
        catalog.registerPluginCommand("Demo", spec("demo:lower", "hello"))
        assertEquals("demo:upper", catalog.match("Hello", "")?.spec?.id?.value)
        assertEquals("demo:lower", catalog.match("hello", "")?.spec?.id?.value)
        assertNull(catalog.match("HELLO", ""))
        assertTrue(warnings.isEmpty())
        assertEquals(2, catalog.all().size)
    }

    @Test
    fun caseInsensitiveCommandSharesCandidatesWithExactCommand() {
        val catalog = CommandCatalogImpl()
        catalog.registerPluginCommand("Demo", spec("demo:exact", "Hello"))
        catalog.registerPluginCommand("Other", spec("other:any", "hello", caseInsensitive = true))
        assertEquals("demo:exact", catalog.match("Hello", "")?.spec?.id?.value)
        assertEquals("other:any", catalog.match("HELLO", "")?.spec?.id?.value)
        assertEquals("other:any", catalog.match("hello", "")?.spec?.id?.value)
    }

    @Test
    fun argumentModeFiltersCandidatesAndFallsThrough() {
        val catalog = CommandCatalogImpl()
        catalog.registerBuiltin(spec("plumbot:help", "help", argumentMode = CommandArgumentMode.NONE, caseInsensitive = true))
        catalog.registerPluginCommand("Demo", spec("demo:helpme", "help", argumentMode = CommandArgumentMode.OPTIONAL))
        assertEquals("plumbot:help", catalog.match("help", "")?.spec?.id?.value)
        assertEquals("demo:helpme", catalog.match("help", "foo")?.spec?.id?.value)

        val catalog2 = CommandCatalogImpl()
        catalog2.registerPluginCommand("Demo", spec("demo:needarg", "need", argumentMode = CommandArgumentMode.REQUIRED))
        assertNull(catalog2.match("need", ""))
        assertEquals("demo:needarg", catalog2.match("need", "x")?.spec?.id?.value)

        val catalog3 = CommandCatalogImpl()
        catalog3.registerPluginCommand("Demo", spec("demo:opt", "opt", argumentMode = CommandArgumentMode.OPTIONAL))
        assertEquals("demo:opt", catalog3.match("opt", "")?.spec?.id?.value)
        assertEquals("demo:opt", catalog3.match("opt", "anything")?.spec?.id?.value)
    }

    @Test
    fun matchTextHandlesPrefixAndWhitespace() {
        val catalog = CommandCatalogImpl()
        catalog.registerPluginCommand("Demo", spec("demo:go", "go", argumentMode = CommandArgumentMode.OPTIONAL))
        assertEquals("demo:go", catalog.matchText("  /go  a b  ")?.spec?.id?.value)
        assertEquals("demo:go", catalog.matchText("/go")?.spec?.id?.value)
        assertNull(catalog.matchText("go a"))
        assertNull(catalog.matchText("/"))
        assertNull(catalog.matchText("   "))
        assertNull(catalog.matchText("/unknown"))
        assertEquals("demo:go", catalog.matchText("!!go x", "!!")?.spec?.id?.value)
    }

    @Test
    fun replaceBuiltinsIsAtomicAndLeavesPluginsAlone() {
        val catalog = CommandCatalogImpl()
        val oldBuiltin = catalog.registerBuiltin(spec("plumbot:old", "old"))
        catalog.registerPluginCommand("Demo", spec("demo:go", "go"))
        val made = catalog.replaceBuiltins(listOf(spec("plumbot:new", "new"), spec("plumbot:other", "other")))
        assertEquals(2, made.size)
        assertNull(catalog.find(CommandId("plumbot:old")))
        assertNotNull(catalog.find(CommandId("plumbot:new")))
        assertTrue(catalog.find(CommandId("plumbot:new"))!!.builtIn)
        assertNotNull(catalog.find(CommandId("demo:go")))
        assertEquals("plumbot:new", catalog.match("new", "")?.spec?.id?.value)
        oldBuiltin.close()
        assertNotNull(catalog.find(CommandId("plumbot:new")))

        val beforeAll = catalog.all()
        assertFailsWith<UiValidationException> { catalog.replaceBuiltins(listOf(spec("plumbot:temp", "temp"), spec("plumbot:temp", "temp2"))) }
        assertEquals(beforeAll, catalog.all())
        assertFailsWith<UiValidationException> { catalog.replaceBuiltins(listOf(spec("demo:go", "go"))) }
        assertEquals(beforeAll, catalog.all())
    }

    @Test
    fun nativeSyncVersionAdvancesOnEveryDirectoryChange() {
        val catalog = CommandCatalogImpl()
        val v0 = catalog.nativeSyncVersion
        val registration = catalog.registerPluginCommand("Demo", spec("demo:go", "go"))
        val v1 = catalog.nativeSyncVersion
        assertTrue(v1 > v0)
        registration.close()
        val v2 = catalog.nativeSyncVersion
        assertTrue(v2 > v1)
        registration.close()
        assertEquals(v2, catalog.nativeSyncVersion)
        catalog.replaceBuiltins(listOf(spec("plumbot:one", "one")))
        assertTrue(catalog.nativeSyncVersion > v2)
    }

    @Test
    fun descriptorsAreOrderedBuiltinsFirstThenRegistrationOrder() {
        val catalog = CommandCatalogImpl()
        catalog.registerPluginCommand("Demo", spec("demo:b", "b"))
        catalog.registerBuiltin(spec("plumbot:a", "a"))
        catalog.registerPluginCommand("Demo", spec("demo:a", "aa"))
        assertEquals(listOf("plumbot:a", "demo:b", "demo:a"), catalog.all().map { it.id.value })
        assertTrue(catalog.all().first().builtIn)
        assertNotNull(catalog.find(CommandId("demo:b")))
        assertNotEquals(catalog.all()[0], catalog.all()[1])
    }
}
