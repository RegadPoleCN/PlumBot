// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.testing.FakePlatformConfig
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoggingConfigTest {

    private fun yaml(text: String): YamlConfigurator {
        val file = Files.createTempFile("plumbot-logging-config", ".yml")
        Files.writeString(file, text)
        return YamlConfigurator(YamlConfigurationLoader.builder().path(file).build().load())
    }

    @Test
    fun `missing logging section keeps legacy defaults`() {
        val config = FakePlatformConfig()
        val logging = LoggingConfig.from(config)
        assertEquals(LogLevel.INFO, logging.consoleLevel)
        assertFalse(logging.fileEnabled)
        assertFalse(logging.hytaleConsoleDebug)
    }

    @Test
    fun `legacy debug enable still turns on file sink and hytale console debug`() {
        val config = FakePlatformConfig(mapOf("debug.enable" to true))
        val logging = LoggingConfig.from(config)
        assertTrue(logging.fileEnabled)
        assertTrue(logging.hytaleConsoleDebug)
    }

    @Test
    fun `invalid level falls back to INFO and warns once`() {
        val config = FakePlatformConfig(mapOf("logging.console.level" to "verbose"))
        val warnings = mutableListOf<String>()
        val logging = LoggingConfig.from(config) { warnings += it }
        assertEquals(LogLevel.INFO, logging.consoleLevel)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("非法"))
    }

    @Test
    fun `module level overrides global console level`() {
        val config = FakePlatformConfig(mapOf(
            "logging.console.level" to "INFO",
            "logging.console.modules.render" to "DEBUG",
        ))
        val logging = LoggingConfig.from(config)
        assertTrue(logging.shouldLogToConsole(LogLevel.DEBUG, "[PlumBot-Render] draw"))
        assertFalse(logging.shouldLogToConsole(LogLevel.DEBUG, "[OneBot] connect"))
    }

    @Test
    fun `module prefix table covers every registered business prefix`() {
        val logging = LoggingConfig.DEFAULT
        assertEquals("render", logging.moduleOf("[PlumBot-Render] draw"))
        assertEquals("adapter", logging.moduleOf("[PlumBot-Adapter] send"))
        assertEquals("adapter", logging.moduleOf("[OneBot] connect"))
        assertEquals("adapter", logging.moduleOf("[MiraiMC] start"))
        assertEquals("adapter", logging.moduleOf("[Milky] connect"))
        assertEquals("filter", logging.moduleOf("[PlumBot-Filter] reject"))
        assertEquals("database", logging.moduleOf("[PlumBot-DB] index"))
        assertEquals("bind", logging.moduleOf("[PlumBot-Bind] bind"))
        assertEquals("config", logging.moduleOf("[PlumBot-Config] reload"))
        assertEquals("security", logging.moduleOf("[PlumBot-Security] audit"))
        assertEquals("forward", logging.moduleOf("[PlumBot-Forward] relay"))
        assertEquals("whitelist", logging.moduleOf("[PlumBot-Whitelist] login"))
        assertEquals("hytale", logging.moduleOf("[PlumBot-Hytale] tps"))
        assertEquals("debug", logging.moduleOf("[PlumBot-Debug] file"))
    }

    @Test
    fun `unregistered prefix and bare plumbot follow global console level`() {
        val logging = LoggingConfig.DEFAULT
        assertNull(logging.moduleOf("[PlumBot] enabled"))
        assertNull(logging.moduleOf("no prefix at all"))
        assertEquals(LogLevel.INFO, logging.consoleLevelFor("[PlumBot] enabled"))
        assertEquals(LogLevel.INFO, logging.consoleLevelFor("no prefix at all"))
    }

    @Test
    fun `database module can be widened independently`() {
        val config = FakePlatformConfig(mapOf(
            "logging.console.level" to "INFO",
            "logging.console.modules.database" to "DEBUG",
        ))
        val logging = LoggingConfig.from(config)
        assertTrue(logging.shouldLogToConsole(LogLevel.DEBUG, "[PlumBot-DB] slow query"))
        assertFalse(logging.shouldLogToConsole(LogLevel.DEBUG, "[PlumBot-Bind] bind"))
        assertFalse(logging.shouldLogToConsole(LogLevel.DEBUG, "[PlumBot] enabled"))
    }

    @Test
    fun `prefix match is case insensitive and tolerates leading whitespace`() {
        val logging = LoggingConfig.DEFAULT
        assertEquals("database", logging.moduleOf("  [plumbot-db] lower"))
        assertEquals("database", logging.moduleOf("[PLUMBOT-DB] upper"))
    }

    @Test
    fun `explicit file disabled wins over debug enable`() {
        val config = yaml("""
            debug:
              enable: true
            logging:
              file:
                enabled: false
                level: DEBUG
        """.trimIndent())
        val logging = LoggingConfig.from(config)
        assertFalse(logging.fileEnabled)
        assertEquals(LogLevel.DEBUG, logging.fileLevel)
    }

    @Test
    fun `built-in template has logging section and file sink enabled`() {
        val text = requireNotNull(javaClass.classLoader.getResourceAsStream("config.yml")) { "内置 config.yml 不在 classpath" }
            .use { it.readBytes().decodeToString() }
        val logging = LoggingConfig.from(yaml(text))
        assertEquals(LogLevel.INFO, logging.consoleLevel)
        assertTrue(logging.fileEnabled)
        assertEquals(LogLevel.DEBUG, logging.fileLevel)
        assertFalse(logging.hytaleConsoleDebug)
    }
}