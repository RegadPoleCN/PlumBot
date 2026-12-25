// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.ui

import java.security.SecureRandom
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GrantTokensTest {
    @Test
    fun `new tokens are url safe 192 bit values with the g1 prefix`() {
        val tokens = List(200) { GrantTokens.newToken() }
        assertEquals(tokens.size, tokens.toSet().size)
        tokens.forEach { token ->
            assertTrue(GrantTokens.isValidFormat(token), token)
            assertTrue(token.startsWith("g1_"))
            assertEquals(35, token.length)
            assertTrue(token.substring(3).all { it.isLetterOrDigit() || it == '-' || it == '_' })
            val decoded = Base64.getUrlDecoder().decode(token.substring(3))
            assertEquals(24, decoded.size)
        }
    }

    @Test
    fun `format check rejects the wrong prefix length and alphabet`() {
        val ok = GrantTokens.newToken()
        assertTrue(GrantTokens.isValidFormat(ok))
        assertTrue(!GrantTokens.isValidFormat(ok.removePrefix("g1_")))
        assertTrue(!GrantTokens.isValidFormat("g2_" + ok.substring(3)))
        assertTrue(!GrantTokens.isValidFormat(ok.dropLast(1)))
        assertTrue(!GrantTokens.isValidFormat(ok + "a"))
        assertTrue(!GrantTokens.isValidFormat(ok.dropLast(1) + "!"))
        assertTrue(!GrantTokens.isValidFormat(""))
        assertNull(GrantTokens.hashOrNull("not-a-token"))
        assertEquals(GrantTokens.hash(ok), GrantTokens.hashOrNull(ok))
    }

    @Test
    fun `hash is lowercase sha256 hex and stable`() {
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", GrantTokens.hash("hello"))
        val token = GrantTokens.newToken(SecureRandom())
        val hash = GrantTokens.hash(token)
        assertEquals(64, hash.length)
        assertTrue(hash == hash.lowercase())
        assertEquals(hash, GrantTokens.hash(token))
        assertNotEquals(hash, GrantTokens.hash(token + "x"))
        assertTrue(GrantTokens.isValidFormat(token))
    }
}
