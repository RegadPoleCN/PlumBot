// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BotIdsTest {

    @Test
    fun `normalize trims surrounding whitespace`() {
        assertEquals("123456", BotIds.normalize("  123456  "))
    }

    @Test
    fun `normalize strips leading zeros for numeric ids`() {
        assertEquals("123", BotIds.normalize("000123"))
        assertEquals("123456789012345678", BotIds.normalize("0123456789012345678"))
    }

    @Test
    fun `normalize keeps a single zero for all zero input`() {
        assertEquals("0", BotIds.normalize("0000"))
    }

    @Test
    fun `normalize rejects blank and null`() {
        assertNull(BotIds.normalize(null))
        assertNull(BotIds.normalize(""))
        assertNull(BotIds.normalize("   "))
    }

    @Test
    fun `normalize rejects ids longer than the column width`() {
        assertNull(BotIds.normalize("1".repeat(BotIds.MAX_ID_LENGTH + 1)))
        assertEquals(BotIds.MAX_ID_LENGTH, BotIds.normalize("1".repeat(BotIds.MAX_ID_LENGTH))?.length)
    }

    @Test
    fun `normalize keeps non numeric platform ids untouched`() {
        assertEquals("AbC#123", BotIds.normalize(" AbC#123 "))
        assertEquals("kook-channel-01", BotIds.normalize("kook-channel-01"))
    }

    @Test
    fun `isNumeric only accepts digits`() {
        assertTrue(BotIds.isNumeric("123456"))
        assertFalse(BotIds.isNumeric(""))
        assertFalse(BotIds.isNumeric("12a"))
        assertFalse(BotIds.isNumeric("-1"))
    }

    @Test
    fun `toLegacyLongOrNull converts 19 digit ids`() {
        assertEquals(9_223_372_036_854_775_807L, "9223372036854775807".toLegacyLongOrNull())
        assertEquals(1234567890123456789L, "1234567890123456789".toLegacyLongOrNull())
    }

    @Test
    fun `toLegacyLongOrNull rejects overflow and non numeric ids`() {
        assertNull("9223372036854775808".toLegacyLongOrNull())
        assertNull("12345678901234567890".toLegacyLongOrNull())
        assertNull("kook-user-01".toLegacyLongOrNull())
        assertNull("".toLegacyLongOrNull())
        assertNull("  ".toLegacyLongOrNull())
    }
}
