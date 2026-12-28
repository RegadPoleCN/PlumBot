// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.api.bot.ui.UiLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiCapabilitiesResolverTest {
    @Test
    fun effectiveCapabilitiesAreIntersectionOfAllThreeScopes() {
        val adapter = testCapabilities()
        val configured = testCapabilities(text = false, fields = false, linkButtons = false)
        val target = testCapabilities(images = false)
        val r = UiCapabilitiesResolver.resolve(adapter, configured, target)
        assertFalse(r.text); assertFalse(r.fields); assertFalse(r.linkButtons); assertFalse(r.images)
        assertTrue(r.title); assertTrue(r.submitButtons); assertTrue(r.runCommandButtons); assertTrue(r.divider)
    }

    @Test
    fun missingScopesAreSkippedAndLimitsOnlyTighten() {
        val adapter = testCapabilities(limits = UiLimits(maxTextLength = 100))
        val configuredLimits = UiLimits(maxTextLength = 50, maxActionsPerRow = 2, maxImageBytes = 10)
        val r = UiCapabilitiesResolver.resolve(adapter, configuredLimits = configuredLimits)
        assertEquals(50, r.limits.maxTextLength)
        assertEquals(2, r.limits.maxActionsPerRow)
        assertEquals(10, r.limits.maxImageBytes)
        assertEquals(100, UiCapabilitiesResolver.resolve(adapter).limits.maxTextLength)
    }

    @Test
    fun grantStoreUnavailableDisablesBothCallbackCapabilities() {
        val r = UiCapabilitiesResolver.resolve(testCapabilities(), grantStoreAvailable = false)
        assertFalse(r.submitButtons)
        assertFalse(r.runCommandButtons)
        assertTrue(r.linkButtons)
        val ok = UiCapabilitiesResolver.resolve(testCapabilities())
        assertTrue(ok.submitButtons && ok.runCommandButtons)
    }

    @Test
    fun evaluationIsNotCachedAndReturnsFreshSnapshot() {
        val a = UiCapabilitiesResolver.resolve(testCapabilities())
        val b = UiCapabilitiesResolver.resolve(testCapabilities())
        assertNotSame(a, b)
        assertEquals(a, b)
    }

    @Test
    fun optionalCapabilitiesAlsoUseAndSemantics() {
        val allOn = testCapabilities(edit = true, delete = true, ephemeral = true)
        val r = UiCapabilitiesResolver.resolve(allOn, allOn.copy(edit = false), allOn)
        assertFalse(r.edit); assertTrue(r.delete); assertTrue(r.ephemeral)
    }

    @Test
    fun tightenedByTakesFieldWiseMinimumAndClampsNonNegative() {
        val a = UiLimits(maxTitleLength = 10, maxTextLength = 50)
        val b = UiLimits(maxTitleLength = 20, maxTextLength = 30)
        val t = a.tightenedBy(b)
        assertEquals(10, t.maxTitleLength)
        assertEquals(30, t.maxTextLength)
        assertEquals(0, UiLimits(maxTextLength = -5).tightenedBy(a).maxTextLength)
        assertNull(null)
    }
}

class UiInternalModelsTest {
    @Test
    fun referencesCompareIdentityFieldsAndHideRawIdsInToString() {
        val c1 = ConversationRefImpl("bot-1", ConversationKind.GROUP, "secret-group")
        val c2 = ConversationRefImpl("bot-1", ConversationKind.GROUP, "secret-group")
        val c3 = ConversationRefImpl("bot-2", ConversationKind.GROUP, "secret-group")
        assertEquals(c1, c2)
        assertEquals(c1.hashCode(), c2.hashCode())
        assertNotEquals(c1, c3)
        assertFalse(c1.toString().contains("secret-group"))
        assertEquals("GROUP", c1.kind.name)

        val a1 = ActorRefImpl("bot-1", "secret-user")
        assertEquals(a1, ActorRefImpl("bot-1", "secret-user"))
        assertFalse(a1.toString().contains("secret-user"))

        val m1 = MessageRefImpl("bot-1", c1, "secret-message")
        assertEquals(m1, MessageRefImpl("bot-1", c2, "secret-message"))
        assertFalse(m1.toString().contains("secret-message"))
        assertFalse(m1.toString().contains("secret-group"))
    }
}
