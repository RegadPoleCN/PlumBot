// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [BotConfigIds] 语义访问器：YAML 数字节点按字符串读取、前导零归一化、非法项过滤。
 */
class BotConfigIdsTest {

    private fun configOf(yaml: String): YamlConfigurator {
        val node = YamlConfigurationLoader.builder()
            .source { StringReader(yaml).buffered() }
            .build()
            .load()
        return YamlConfigurator(node)
    }

    @Test
    fun `数字节点也能按字符串读取`() {
        val config = configOf("groups:\n    - 10000\n")
        assertEquals(listOf("10000"), config.getGroups())
    }

    @Test
    fun `前导零写法按归一化后命中`() {
        val config = configOf("groups:\n    - \"010000\"\n")
        assertTrue(config.isInteropGroup("10000"))
        assertEquals(listOf("10000"), config.getGroups())
    }

    @Test
    fun `非互通群返回 false`() {
        val config = configOf("groups:\n    - 10000\n")
        assertFalse(config.isInteropGroup("20000"))
        assertFalse(config.isInteropGroup(" "))
    }

    @Test
    fun `空白与超长项被过滤`() {
        val tooLong = "1".repeat(129)
        val config = configOf("groups:\n    - \"\"\n    - \"  \"\n    - \"$tooLong\"\n    - 10000\n")
        assertEquals(listOf("10000"), config.getGroups())
    }

    @Test
    fun `admins 与远程控制台列表语义一致`() {
        val config = configOf("""
            admins:
                - 10000
            feature:
                remote_console:
                    groups:
                        - "020000"
        """.trimIndent())
        assertTrue(config.isAdminId("010000"))
        assertFalse(config.isAdminId("10001"))
        assertTrue(config.isRemoteConsoleGroup("20000"))
        assertFalse(config.isRemoteConsoleGroup("30000"))
    }
}
