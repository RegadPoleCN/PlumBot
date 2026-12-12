// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.config.YamlConfigurator
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 配置指纹只覆盖 Bot 类型与对应类型的配置段，避免无关配置变化触发断线重连。 */
class BotConfigSnapshotTest {

    private fun configOf(yaml: String): YamlConfigurator {
        val node = YamlConfigurationLoader.builder()
            .source { StringReader(yaml).buffered() }
            .build()
            .load()
        return YamlConfigurator(node)
    }

    @Test
    fun `same content produces same fingerprint`() {
        val first = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
        """.trimIndent())
        val second = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
        """.trimIndent())
        assertEquals(BotConfigSnapshot.fingerprint(first), BotConfigSnapshot.fingerprint(second))
    }

    @Test
    fun `changing the active bot section changes the fingerprint`() {
        val before = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
        """.trimIndent())
        val after = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3999
        """.trimIndent())
        assertNotEquals(BotConfigSnapshot.fingerprint(before), BotConfigSnapshot.fingerprint(after))
    }

    @Test
    fun `unrelated config changes do not affect the fingerprint`() {
        val before = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
            groups:
                - 10000
        """.trimIndent())
        val after = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
            groups:
                - 20000
        """.trimIndent())
        assertEquals(BotConfigSnapshot.fingerprint(before), BotConfigSnapshot.fingerprint(after))
    }

    @Test
    fun `inactive bot sections are ignored`() {
        val before = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
                milky:
                    base_url: http://127.0.0.1:3010
        """.trimIndent())
        val after = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
                milky:
                    base_url: http://127.0.0.1:9999
        """.trimIndent())
        assertEquals(BotConfigSnapshot.fingerprint(before), BotConfigSnapshot.fingerprint(after))
    }

    @Test
    fun `bot type is trimmed and lowercased`() {
        val config = configOf("""
            bot:
                type: "  Milky  "
                milky:
                    base_url: http://127.0.0.1:3010
        """.trimIndent())
        val fingerprint = BotConfigSnapshot.fingerprint(config)
        assertTrue(fingerprint.startsWith("milky|"), fingerprint)
        assertTrue(fingerprint.contains("3010"), fingerprint)
    }

    @Test
    fun `switching the bot type changes the fingerprint`() {
        val onebot = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
        """.trimIndent())
        val milky = configOf("""
            bot:
                type: milky
                milky:
                    base_url: http://127.0.0.1:3010
        """.trimIndent())

        assertNotEquals(BotConfigSnapshot.fingerprint(onebot), BotConfigSnapshot.fingerprint(milky))
        assertTrue(BotConfigSnapshot.fingerprint(milky).startsWith("milky|"))
        assertTrue(BotConfigSnapshot.fingerprint(onebot).startsWith("onebot|"))
    }

    @Test
    fun `comments and blank lines do not change the fingerprint`() {
        val plain = configOf("""
            bot:
                type: onebot
                onebot:
                    base_url: ws://127.0.0.1:3001
        """.trimIndent())
        val commented = configOf("""
            # 顶部注释
            bot:
                # 类型注释
                type: onebot

                onebot:
                    base_url: ws://127.0.0.1:3001   # 行尾注释
        """.trimIndent())

        assertEquals(BotConfigSnapshot.fingerprint(plain), BotConfigSnapshot.fingerprint(commented))
    }

    @Test
    fun `mixed case types produce the same fingerprint`() {
        val lower = configOf("""
            bot:
                type: milky
                milky:
                    base_url: http://127.0.0.1:3010
        """.trimIndent())
        val upper = configOf("""
            bot:
                type: MILKY
                milky:
                    base_url: http://127.0.0.1:3010
        """.trimIndent())

        assertEquals(BotConfigSnapshot.fingerprint(lower), BotConfigSnapshot.fingerprint(upper))
    }

    @Test
    fun `missing bot section falls back to onebot with empty payload`() {
        val config = configOf("groups:\n    - 10000\n")
        assertEquals("onebot|", BotConfigSnapshot.fingerprint(config))
    }
}
