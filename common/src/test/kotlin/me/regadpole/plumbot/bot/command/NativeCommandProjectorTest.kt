// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.bot.command

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.bot.ui.spi.NativeCommandConstraints
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class NativeCommandProjectorTest {
    private val constraints = NativeCommandConstraints(
        maxNameLength = 32,
        nameRegex = "^[a-z0-9_-]+$",
        maxDescriptionLength = 20,
        supportsArgumentsOption = true
    )

    private fun spec(
        id: String,
        vararg triggers: String,
        displayName: String = id,
        description: String = "",
        nativeName: String? = null,
        nativeDescription: String? = null,
        argumentMode: CommandArgumentMode = CommandArgumentMode.OPTIONAL
    ): CommandSpec = CommandSpec(
        id = CommandId(id),
        displayName = displayName,
        triggers = triggers.toList(),
        description = description,
        nativeName = nativeName,
        nativeDescription = nativeDescription,
        argumentMode = argumentMode,
        handler = {}
    )

    @Test
    fun nativeNameThenNormalisedTriggerDeterminesTheName() {
        val specs = listOf(
            spec("demo:a", "Hello.World!", nativeName = "My Native_Name"),
            spec("demo:b", "Go"),
            spec("demo:c", "two  words")
        )
        val projected = NativeCommandProjector.project(specs, constraints)
        assertEquals(listOf("my-native_name", "go", "two-words"), projected.map { it.name })
    }

    @Test
    fun collisionsGetStableSuffixesAndDoNotReuseNames() {
        val specs = listOf(spec("demo:a", "go"), spec("demo:b", "go"), spec("demo:c", "go"))
        val first = NativeCommandProjector.project(specs, constraints).map { it.name }
        assertEquals(listOf("go", "go-2", "go-3"), first)
        assertEquals(first, NativeCommandProjector.project(specs, constraints).map { it.name })
        assertNotEquals(first[0], first[1])
    }

    @Test
    fun unusableNamesFallBackToHashOfCommandId() {
        val a = NativeCommandProjector.project(listOf(spec("demo:a", "!!!")), constraints).single().name
        val b = NativeCommandProjector.project(listOf(spec("demo:b", "")), constraints).single().name
        assertTrue(a.startsWith("cmd-"), a)
        assertTrue(a.matches(Regex("^[a-z0-9_-]+$")), a)
        assertTrue(b.startsWith("cmd-"), b)
        assertNotEquals(a, b)
        assertEquals(a, NativeCommandProjector.project(listOf(spec("demo:a", "!!!")), constraints).single().name)
    }

    @Test
    fun longNamesAreTruncatedAndSuffixedWithinTheConstraintLimit() {
        val tight = constraints.copy(maxNameLength = 8)
        val specs = listOf(spec("demo:a", "abcdefghijk"), spec("demo:b", "abcdefghijk"), spec("demo:c", "abcdefghijk"))
        val names = NativeCommandProjector.project(specs, tight).map { it.name }
        assertEquals(listOf("abcdefgh", "abcdef-2", "abcdef-3"), names)
        assertTrue(names.all { it.length <= 8 })
    }

    @Test
    fun descriptionFallsBackToDescriptionThenDisplayNameAndIsTruncated() {
        val specs = listOf(
            spec("demo:a", "a", displayName = "Display", description = "from desc", nativeDescription = "native"),
            spec("demo:b", "b", displayName = "DisplayB", description = "description b"),
            spec("demo:c", "c", displayName = "DisplayC"),
            spec("demo:d", "d", displayName = "DisplayD", description = "abcdefghijklmnopqrst")
        )
        val descriptions = NativeCommandProjector.project(specs, constraints).map { it.description }
        assertEquals("native", descriptions[0])
        assertEquals("description b", descriptions[1])
        assertEquals("DisplayC", descriptions[2])
        assertEquals("abcdefghijklmnopqrst".take(20), descriptions[3])
    }

    @Test
    fun textPromptReflectsArgumentModeAndPrefix() {
        val specs = listOf(
            spec("demo:none", "go", argumentMode = CommandArgumentMode.NONE),
            spec("demo:opt", "do", argumentMode = CommandArgumentMode.OPTIONAL),
            spec("demo:req", "need", argumentMode = CommandArgumentMode.REQUIRED)
        )
        val prompts = NativeCommandProjector.project(specs, constraints, "!").map { it.textPrompt }
        assertEquals(listOf("!go", "!do [参数]", "!need <参数>"), prompts)
    }

    @Test
    fun argumentsOptionRespectsSupportFlagAndCustomName() {
        val spec = spec("demo:go", "go")
        assertEquals("arguments", NativeCommandProjector.project(listOf(spec), constraints).single().argumentsOptionName)
        assertEquals("input", NativeCommandProjector.project(listOf(spec), constraints.copy(argumentsOptionName = "input")).single().argumentsOptionName)
        assertEquals("arguments", NativeCommandProjector.project(listOf(spec), constraints.copy(argumentsOptionName = " ")).single().argumentsOptionName)
        assertFalse(NativeCommandProjector.project(listOf(spec), constraints.copy(supportsArgumentsOption = false)).single().argumentsOptionName != null)
    }

    @Test
    fun insertTextAdminOnlyAndBuiltInMetadataAreProjected() {
        val ordinary = spec("demo:go", "go")
        val admin = spec("demo:admin", "admin").copy(access = CommandAccess.BOT_ADMIN)
        val projected = NativeCommandProjector.project(listOf(ordinary, admin), constraints)

        assertEquals(listOf("/go [参数]", "/admin [参数]"), projected.map { it.textPrompt })
        assertEquals(listOf("/go", "/admin"), projected.map { it.insertText })
        assertFalse(projected[0].adminOnly)
        assertTrue(projected[1].adminOnly)
        assertFalse(projected[0].builtIn)
        assertFalse(projected[1].builtIn)
    }
}
