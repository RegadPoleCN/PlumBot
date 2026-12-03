// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal.config

import org.spongepowered.configurate.yaml.NodeStyle
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.io.File
import java.io.StringReader
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * config_version 2 -> 3：标识类配置从数字改写为字符串，且重复执行幂等。
 */
class StringIdConfigMigrationTest {

    private fun tempConfig(content: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "plumbot-string-id-${System.nanoTime()}")
        dir.mkdirs()
        return File(dir, "config.yml").apply { writeText(content) }
    }

    private fun load(file: File) = YamlConfigurationLoader.builder()
        .file(file)
        .nodeStyle(NodeStyle.BLOCK)
        .build()
        .load()

    private fun nodeOf(yaml: String) = YamlConfigurationLoader.builder()
        .source { StringReader(yaml).buffered() }
        .build()
        .load()

    @Test
    fun `v2 的四类标识配置迁移为字符串`() {
        val file = tempConfig(
            """
            config_version: 2
            bot:
                miraimc:
                    botId: 10000
            groups:
                - 10000
            admins:
                - 10000
            feature:
                remote_console:
                    groups:
                        - 10000
            """.trimIndent()
        )

        assertTrue(ConfigMigrator.completeMissingDefaults(file, "/config.yml"))

        val root = load(file)
        assertEquals(CONFIG_VERSION, root.node(CONFIG_VERSION_KEY).int)
        assertEquals("10000", root.node("bot", "miraimc", "botId").string)
        assertTrue(root.node("bot", "miraimc", "botId").raw() is String)
        assertEquals(listOf("10000"), root.node("groups").childrenList().map { it.string })
        assertEquals(listOf("10000"), root.node("admins").childrenList().map { it.string })
        assertEquals(listOf("10000"), root.node("feature", "remote_console", "groups").childrenList().map { it.string })
    }

    @Test
    fun `空与超长项被移除并逐项告警`() {
        val tooLong = "1".repeat(129)
        val file = tempConfig(
            """
            config_version: 2
            groups:
                - ""
                - "  "
                - "$tooLong"
                - 10000
            """.trimIndent()
        )
        val logger = Logger.getLogger("PlumBot")
        val records = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { records += record }
            override fun flush() {}
            override fun close() {}
        }
        val previousLevel = logger.level
        logger.addHandler(handler)
        logger.level = Level.ALL
        try {
            assertTrue(ConfigMigrator.completeMissingDefaults(file, "/config.yml"))
        } finally {
            logger.removeHandler(handler)
            logger.level = previousLevel
        }

        val messages = records.map { it.message }
        assertTrue(messages.any { it.contains("groups") && it.contains("第 1 项") && it.contains("为空") }, messages.toString())
        assertTrue(messages.any { it.contains("第 2 项") && it.contains("为空") }, messages.toString())
        assertTrue(messages.any { it.contains("第 3 项") && it.contains("超过 128") }, messages.toString())
        assertTrue(messages.any { it.contains("迁移前 4 项") && it.contains("迁移后 1 项") }, messages.toString())
        assertEquals(listOf("10000"), load(file).node("groups").childrenList().map { it.string })
    }

    @Test
    fun `迁移后重复执行不再改动`() {
        val file = tempConfig(
            """
            config_version: 2
            groups:
                - 10000
            """.trimIndent()
        )

        assertTrue(ConfigMigrator.completeMissingDefaults(file, "/config.yml"))
        assertFalse(ConfigMigrator.completeMissingDefaults(file, "/config.yml"), "第二次执行必须无改动")
    }

    @Test
    fun `v3 已全部为字符串时迁移不触发`() {
        val root = nodeOf(
            """
            config_version: 3
            bot:
                miraimc:
                    botId: "10000"
            groups:
                - "10000"
            admins:
                - "10000"
            feature:
                remote_console:
                    groups: []
            """.trimIndent()
        )

        assertFalse(StringIdConfigMigration.migrate(root))
    }

    @Test
    fun `缺失版本按 1 到 2 到 3 逐级迁移`() {
        val file = tempConfig(
            """
            groups:
                - 10000
            """.trimIndent()
        )

        assertTrue(ConfigMigrator.completeMissingDefaults(file, "/config.yml"))

        val root = load(file)
        assertEquals(CONFIG_VERSION, root.node(CONFIG_VERSION_KEY).int)
        assertEquals(listOf("10000"), root.node("groups").childrenList().map { it.string })
    }
}
