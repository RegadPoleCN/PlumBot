// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot.command

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CommandTextParserTest {
    @Test
    fun rejectsBlankNonPrefixedAndPrefixOnlyMessages() {
        assertNull(CommandTextParser.parse(""))
        assertNull(CommandTextParser.parse("   "))
        assertNull(CommandTextParser.parse("hello"))
        assertNull(CommandTextParser.parse("hi /go"))
        assertNull(CommandTextParser.parse("/"))
        assertNull(CommandTextParser.parse("/   "))
        assertNull(CommandTextParser.parse("/go", ""))
    }

    @Test
    fun splitsTriggerAndArgumentsAndTrimsOuterWhitespace() {
        assertEquals(ParsedCommandText("go", ""), CommandTextParser.parse("/go"))
        assertEquals(ParsedCommandText("go", "a b"), CommandTextParser.parse("  /go  a b  "))
        assertEquals(ParsedCommandText("go", "a   b   c"), CommandTextParser.parse("/go   a   b   c  "))
    }

    @Test
    fun supportsCustomPrefixesAndTabOrNewlineSeparators() {
        assertEquals(ParsedCommandText("go", "x"), CommandTextParser.parse("!!go x", "!!"))
        assertEquals(ParsedCommandText("go", "a\nb"), CommandTextParser.parse("/go\ta\nb "))
        assertEquals(ParsedCommandText("g", ""), CommandTextParser.parse("/g\n"))
    }
}
