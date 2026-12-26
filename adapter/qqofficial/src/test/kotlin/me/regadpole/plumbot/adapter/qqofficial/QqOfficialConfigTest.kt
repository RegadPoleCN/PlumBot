// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.platform.PlatformConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 点分键 → 值的桩配置；只覆盖 QqOfficialConfig 需要的读取能力。 */
private class MapConfig(private val values: Map<String, Any>) : PlatformConfig {
    private fun key(path: Array<out String?>): String = path.joinToString(".") { it ?: "" }

    override fun getString(vararg path: String?): String? = values[key(path)] as? String
    override fun getLong(vararg path: String?): Long = (values[key(path)] as? Number)?.toLong() ?: 0L
    override fun getInteger(vararg path: String?): Int = (values[key(path)] as? Number)?.toInt() ?: 0
    override fun getBoolean(vararg path: String?): Boolean = values[key(path)] as? Boolean ?: false
    override fun getStringList(vararg path: String?): List<String?> =
        (values[key(path)] as? List<*>)?.map { it as? String } ?: emptyList()

    override fun getDoubleOrNull(vararg path: String?): Double? = (values[key(path)] as? Number)?.toDouble()
    override fun contains(vararg path: String?): Boolean = values.containsKey(key(path))
    override fun getSubConfig(vararg path: String?): PlatformConfig = this
}

class QqOfficialConfigTest {

    private fun cfg(vararg pairs: Pair<String, Any>): QqOfficialConfig =
        QqOfficialConfig.from(MapConfig(mapOf(*pairs)))

    @Test
    fun defaultsAreSafeAndPointAtUnifiedProductionEndpoint() {
        val config = cfg()
        assertEquals("", config.appId)
        assertEquals("", config.appSecret)
        assertFalse(config.sandbox)
        assertEquals(15_000L, config.requestTimeoutMs)
        assertEquals(30_000L, config.uploadTimeoutMs)
        assertEquals("https://api.bot.qq.com", config.apiBaseUrl)
        assertEquals("https://api.bot.qq.com/app/getAppAccessToken", config.tokenUrl)
        assertEquals(listOf("app_id", "app_secret"), config.missingCredentials)
        assertFalse(config.redactedSummary.contains("app_secret"))
    }

    @Test
    fun newSwitchDefaultsMatchTheMatrix() {
        val config = cfg()
        assertFalse(config.keyboardEnabled)
        assertTrue(config.imagesEnabled)
        assertTrue(config.markdownImagesEnabled)
        assertEquals(5_242_880, config.imageMaxBytes)
        assertFalse(config.groupInfoEnabled)
        assertFalse(config.memberQueryEnabled)
        assertEquals(10, config.memberPreloadMaxPages)
        assertFalse(config.botStateEnabled)
        assertFalse(config.nativePanelsEnabled)
        assertFalse(config.c2cMenuEnabled)
        assertTrue(config.c2cCommandsEnabled)
        assertTrue(config.proactiveGovernanceEnabled)
        assertEquals(30, config.proactiveBotQpm)
        assertEquals(20, config.proactivePerRelationshipQpm)
        assertEquals(1000, config.proactivePerGroupDaily)
        assertEquals(1000, config.proactivePerFriendDaily)
        assertTrue(config.proactiveQuietHoursEnabled)
        assertEquals(1, config.atAllDailyLimit)
        assertEquals(3_600_000L, config.eventDedupeTtlMs)
        assertEquals(10_000, config.eventDedupeMaxEntries)
        assertEquals(3, config.retryMaxAttempts)
        assertEquals(1_000L, config.retryBaseDelayMs)
        assertEquals(30_000L, config.retryMaxDelayMs)
        assertEquals(0.2, config.retryJitterRatio)
    }

    @Test
    fun valuesAreReadAndTrimmed() {
        val config = cfg(
            "bot.qqofficial.app_id" to " 123456 ",
            "bot.qqofficial.app_secret" to " secret ",
            "bot.qqofficial.sandbox" to true,
            "bot.qqofficial.request_timeout_ms" to 5_000L,
            "bot.qqofficial.upload_timeout_ms" to 7_000L,
            "bot.qqofficial.api_base_url" to " https://api.example.test/base/ ",
            "bot.qqofficial.token_url" to " https://tokens.example.test/token/ ",
            "bot.qqofficial.keyboard_enabled" to true
        )
        assertEquals("123456", config.appId)
        assertEquals("secret", config.appSecret)
        assertTrue(config.sandbox)
        assertEquals(5_000L, config.requestTimeoutMs)
        assertEquals(7_000L, config.uploadTimeoutMs)
        assertEquals("https://api.example.test/base", config.apiBaseUrl)
        assertEquals("https://tokens.example.test/token", config.tokenUrl)
        assertTrue(config.keyboardEnabled)
        assertTrue(config.missingCredentials.isEmpty())
    }

    @Test
    fun allBooleanSwitchesCanBeTurnedOffIncludingDefaultTrueOnes() {
        val config = cfg(
            "bot.qqofficial.images_enabled" to false,
            "bot.qqofficial.markdown_images_enabled" to false,
            "bot.qqofficial.c2c_commands_enabled" to false,
            "bot.qqofficial.proactive_governance_enabled" to false,
            "bot.qqofficial.proactive_quiet_hours_enabled" to false
        )
        assertFalse(config.imagesEnabled)
        assertFalse(config.markdownImagesEnabled)
        assertFalse(config.c2cCommandsEnabled)
        assertFalse(config.proactiveGovernanceEnabled)
        assertFalse(config.proactiveQuietHoursEnabled)
    }

    @Test
    fun nonPositiveTimeoutFallsBackToDefault() {
        assertEquals(15_000L, cfg("bot.qqofficial.request_timeout_ms" to 0L).requestTimeoutMs)
        assertEquals(15_000L, cfg("bot.qqofficial.request_timeout_ms" to -1L).requestTimeoutMs)
        assertEquals(30_000L, cfg("bot.qqofficial.upload_timeout_ms" to 0L).uploadTimeoutMs)
        assertEquals(30_000L, cfg("bot.qqofficial.upload_timeout_ms" to -1L).uploadTimeoutMs)
    }

    @Test
    fun missingCredentialsAreReportedWithoutLeakingSecret() {
        val config = cfg("bot.qqofficial.app_id" to "123456")
        assertEquals(listOf("app_secret"), config.missingCredentials)
        assertTrue(config.redactedSummary.startsWith("production, app_id=12***56, intents="))
        assertFalse(config.redactedSummary.contains("secret"))
        assertFalse(config.redactedSummary.contains("123456"))
    }

    @Test
    fun redactedSummaryContainsSwitchState() {
        val summary = cfg("bot.qqofficial.app_id" to "a").redactedSummary
        assertTrue(summary.contains("keyboard=false"))
        assertTrue(summary.contains("images=true"))
        assertTrue(summary.contains("markdownImages=true"))
        assertTrue(summary.contains("groupInfo=false"))
        assertTrue(summary.contains("memberQuery=false"))
        assertTrue(summary.contains("botState=false"))
        assertTrue(summary.contains("panels=false"))
        assertTrue(summary.contains("menu=false"))
        assertTrue(summary.contains("intents=" + QqOfficialConfig.DEFAULT_GATEWAY_INTENTS))
    }

    @Test
    fun sandboxWithoutExplicitBaseFallsBackToLegacyWithWarning() {
        val warnings = mutableListOf<String>()
        val config = QqOfficialConfig.from(MapConfig(mapOf("bot.qqofficial.sandbox" to true))) { warnings += it }
        assertEquals("https://sandbox.api.sgroup.qq.com", config.apiBaseUrl)
        assertEquals("https://sandbox.api.sgroup.qq.com/app/getAppAccessToken", config.tokenUrl)
        assertTrue(config.usesLegacySandboxDefault)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("历史兼容"))
    }

    @Test
    fun explicitBaseOverridesSandboxAndTokenUrlFollowsBase() {
        val warnings = mutableListOf<String>()
        val config = QqOfficialConfig.from(MapConfig(mapOf(
            "bot.qqofficial.sandbox" to true,
            "bot.qqofficial.api_base_url" to "https://api.example.test/"
        ))) { warnings += it }
        assertEquals("https://api.example.test", config.apiBaseUrl)
        assertEquals("https://api.example.test/app/getAppAccessToken", config.tokenUrl)
        assertFalse(config.usesLegacySandboxDefault)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun loopbackHttpAllowedForLocalMockOnly() {
        for (host in listOf("localhost", "127.0.0.1", "[::1]")) {
            val config = cfg("bot.qqofficial.api_base_url" to "http://" + host + ":8080/")
            assertEquals("http://" + host + ":8080", config.apiBaseUrl)
        }
    }

    @Test
    fun invalidEndpointIsRejected() {
        for (value in listOf("http://api.example.test", "https://", "ftp://example.test", "https://example.test/?x=1")) {
            assertFailsWith<IllegalArgumentException> { cfg("bot.qqofficial.api_base_url" to value) }
        }
        assertFailsWith<IllegalArgumentException> { cfg("bot.qqofficial.token_url" to "http://evil.example.test/token") }
    }

    @Test
    fun invalidNumbersFallBackToDefaultsWithOneWarningEach() {
        val warnings = mutableListOf<String>()
        val config = QqOfficialConfig.from(MapConfig(mapOf(
            "bot.qqofficial.image_max_bytes" to 0,
            "bot.qqofficial.member_preload_max_pages" to 101,
            "bot.qqofficial.retry_max_attempts" to 11,
            "bot.qqofficial.retry_base_delay_ms" to -1L,
            "bot.qqofficial.retry_jitter_ratio" to 1.5
        ))) { warnings += it }
        assertEquals(5_242_880, config.imageMaxBytes)
        assertEquals(10, config.memberPreloadMaxPages)
        assertEquals(3, config.retryMaxAttempts)
        assertEquals(1_000L, config.retryBaseDelayMs)
        assertEquals(0.2, config.retryJitterRatio)
        assertEquals(5, warnings.size)
    }

    @Test
    fun boundaryValuesAreAccepted() {
        val config = cfg(
            "bot.qqofficial.image_max_bytes" to 20_971_520,
            "bot.qqofficial.member_preload_max_pages" to 1,
            "bot.qqofficial.retry_max_attempts" to 1,
            "bot.qqofficial.retry_jitter_ratio" to 1.0,
            "bot.qqofficial.at_all_daily_limit" to 0
        )
        assertEquals(20_971_520, config.imageMaxBytes)
        assertEquals(1, config.memberPreloadMaxPages)
        assertEquals(1, config.retryMaxAttempts)
        assertEquals(1.0, config.retryJitterRatio)
        assertEquals(0, config.atAllDailyLimit)
    }
}
