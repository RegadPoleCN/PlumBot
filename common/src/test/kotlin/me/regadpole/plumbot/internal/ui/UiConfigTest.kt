// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.testing.FakePlatformConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiConfigTest {
    @Test
    fun `defaults match section 10_1`() {
        val c = UiConfig.read(FakePlatformConfig())
        assertEquals(BuiltinCommandOwner.CATALOG, c.builtinCommandOwner)
        assertEquals(15 * 60 * 1000L, c.actionDefaultTtlMillis)
        assertEquals(24 * 60 * 60 * 1000L, c.actionMaxTtlMillis)
        assertEquals(10_000, c.actionMaxActive)
        assertEquals("default", c.persistenceScope)
        assertEquals(24 * 60 * 60 * 1000L, c.persistenceRetentionMillis)
        assertEquals(5 * 60 * 1000L, c.interactionContextTtlMillis)
        assertEquals(60 * 60 * 1000L, c.dedupeTtlMillis)
        assertEquals(100_000, c.dedupeMaxEntries)
        assertEquals(true, c.auditEnabled)
        assertEquals(UiLimits(), c.limits)
    }

    @Test
    fun `all keys parse in duration spellings and limit fields tighten`() {
        val raw = mapOf(
            "bot-ui.builtin-command-owner" to "legacy",
            "bot-ui.action.default-ttl" to "30s",
            "bot-ui.action.max-ttl" to "2h",
            "bot-ui.action.max-active" to "120",
            "bot-ui.persistence.scope" to "my-scope",
            "bot-ui.persistence.retention" to "0",
            "bot-ui.interaction.context-ttl" to "90s",
            "bot-ui.dedupe.ttl" to "2m",
            "bot-ui.dedupe.max-entries" to "50",
            "bot-ui.audit.enabled" to false,
            "bot-ui.limits.max-text-length" to "500",
            "bot-ui.limits.max-image-bytes" to "1024",
            "bot-ui.limits.max-actions-per-message" to "3",
            "bot-ui.limits.max-payload-bytes" to "600"
        )
        val warnings = mutableListOf<String>()
        val c = UiConfig.read(FakePlatformConfig(raw)) { warnings += it }
        assertTrue(warnings.isEmpty(), warnings.toString())
        assertEquals(BuiltinCommandOwner.LEGACY, c.builtinCommandOwner)
        assertEquals(30_000L, c.actionDefaultTtlMillis)
        assertEquals(7_200_000L, c.actionMaxTtlMillis)
        assertEquals(120, c.actionMaxActive)
        assertEquals("my-scope", c.persistenceScope)
        assertEquals(0L, c.persistenceRetentionMillis)
        assertEquals(90_000L, c.interactionContextTtlMillis)
        assertEquals(120_000L, c.dedupeTtlMillis)
        assertEquals(50, c.dedupeMaxEntries)
        assertEquals(false, c.auditEnabled)
        assertEquals(UiLimits().copy(maxTextLength = 500, maxImageBytes = 1024, maxActionsPerMessage = 3, maxPayloadBytes = 600), c.limits)
    }

    @Test
    fun `invalid values warn and keep defaults`() {
        val raw = mapOf(
            "bot-ui.action.default-ttl" to "15minutes",
            "bot-ui.action.max-ttl" to "0",
            "bot-ui.action.max-active" to "abc",
            "bot-ui.interaction.context-ttl" to "-1s",
            "bot-ui.dedupe.ttl" to "",
            "bot-ui.dedupe.max-entries" to "0",
            "bot-ui.audit.enabled" to "yes",
            "bot-ui.limits.max-text-length" to "999999",
            "bot-ui.limits.max-image-bytes" to "-5"
        )
        val warnings = mutableListOf<String>()
        val c = UiConfig.read(FakePlatformConfig(raw)) { warnings += it }
        val d = UiConfig()
        assertEquals(d.actionDefaultTtlMillis, c.actionDefaultTtlMillis)
        assertEquals(d.actionMaxTtlMillis, c.actionMaxTtlMillis)
        assertEquals(d.actionMaxActive, c.actionMaxActive)
        assertEquals(d.interactionContextTtlMillis, c.interactionContextTtlMillis)
        assertEquals(d.dedupeTtlMillis, c.dedupeTtlMillis)
        assertEquals(d.dedupeMaxEntries, c.dedupeMaxEntries)
        assertEquals(d.auditEnabled, c.auditEnabled)
        assertEquals(d.limits, c.limits)
        assertTrue(warnings.any { it.contains("bot-ui.action.default-ttl") }, warnings.toString())
        assertTrue(warnings.any { it.contains("只能收紧不能放宽") }, warnings.toString())
        assertEquals(9, warnings.size, warnings.toString())
    }

    @Test
    fun `unknown owner warns and falls back to catalog`() {
        val warnings = mutableListOf<String>()
        val c = UiConfig.read(FakePlatformConfig(mapOf("bot-ui.builtin-command-owner" to "BOGUS"))) { warnings += it }
        assertEquals(BuiltinCommandOwner.CATALOG, c.builtinCommandOwner)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("按 catalog 处理"))
    }

    @Test
    fun `duration parser accepts only documented spellings`() {
        assertEquals(0L, parseUiDurationMillis("0"))
        assertEquals(1000L, parseUiDurationMillis("1s"))
        assertEquals(86_400_000L, parseUiDurationMillis(" 1d "))
        assertEquals(3_600_000L, parseUiDurationMillis("1H"))
        assertNull(parseUiDurationMillis("1w"))
        assertNull(parseUiDurationMillis("1.5h"))
        assertNull(parseUiDurationMillis(""))
        assertNull(parseUiDurationMillis("abc"))
    }
}
