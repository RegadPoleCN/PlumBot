// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.platform.PlatformConfig
import kotlin.test.Test
import kotlin.test.assertEquals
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

    override fun getSubConfig(vararg path: String?): PlatformConfig = this
}

class QqOfficialConfigTest {

    private fun cfg(vararg pairs: Pair<String, Any>): QqOfficialConfig =
        QqOfficialConfig.from(MapConfig(mapOf(*pairs)))

    @Test
    fun defaultsAreSafeAndPointAtProduction() {
        val config = cfg()
        assertEquals("", config.appId)
        assertEquals("", config.appSecret)
        assertFalse(config.sandbox)
        assertEquals(15_000L, config.requestTimeoutMs)
        assertEquals("https://api.sgroup.qq.com", config.apiBaseUrl)
        assertEquals(listOf("app_id", "app_secret"), config.missingCredentials)
        assertFalse(config.redactedSummary.contains("app_secret"))
    }

    @Test
    fun valuesAreReadAndTrimmed() {
        val config = cfg(
            "bot.qqofficial.app_id" to " 123456 ",
            "bot.qqofficial.app_secret" to " secret ",
            "bot.qqofficial.sandbox" to true,
            "bot.qqofficial.request_timeout_ms" to 5_000L
        )
        assertEquals("123456", config.appId)
        assertEquals("secret", config.appSecret)
        assertTrue(config.sandbox)
        assertEquals(5_000L, config.requestTimeoutMs)
        assertEquals("https://sandbox.api.sgroup.qq.com", config.apiBaseUrl)
        assertTrue(config.missingCredentials.isEmpty())
    }

    @Test
    fun nonPositiveTimeoutFallsBackToDefault() {
        assertEquals(15_000L, cfg("bot.qqofficial.request_timeout_ms" to 0L).requestTimeoutMs)
        assertEquals(15_000L, cfg("bot.qqofficial.request_timeout_ms" to -1L).requestTimeoutMs)
    }

    @Test
    fun missingCredentialsAreReportedWithoutLeakingSecret() {
        val config = cfg("bot.qqofficial.app_id" to "123456")
        assertEquals(listOf("app_secret"), config.missingCredentials)
        assertEquals("production, app_id=123456", config.redactedSummary)
    }
}
