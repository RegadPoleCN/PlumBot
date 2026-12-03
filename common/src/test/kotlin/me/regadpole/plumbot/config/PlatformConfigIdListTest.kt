// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import me.regadpole.plumbot.api.platform.PlatformConfig
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [PlatformConfig.getId] / [PlatformConfig.getIdList] 的默认实现契约：归一化与非法项过滤。
 */
class PlatformConfigIdListTest {

    private fun stub(values: Map<String, Any?>): PlatformConfig = object : PlatformConfig {
        override fun getString(vararg path: String?): String? = values[path.joinToString(".")] as? String
        override fun getLong(vararg path: String?): Long = 0L
        override fun getInteger(vararg path: String?): Int = 0
        override fun getBoolean(vararg path: String?): Boolean = false
        @Suppress("UNCHECKED_CAST")
        override fun getStringList(vararg path: String?): List<String?> =
            (values[path.joinToString(".")] as? List<String?>) ?: emptyList()
        override fun getSubConfig(vararg path: String?): PlatformConfig = this
    }

    @Test
    fun `getId 归一化并拒绝空值`() {
        val config = stub(mapOf("groups" to " 010000 "))
        assertEquals("10000", config.getId("groups"))
        assertNull(stub(emptyMap()).getId("groups"))
        assertNull(stub(mapOf("groups" to "   ")).getId("groups"))
    }

    private fun yamlConfig(yaml: String): PlatformConfig {
        val node = YamlConfigurationLoader.builder()
            .source { StringReader(yaml).buffered() }
            .build()
            .load()
        return YamlConfigurator(node)
    }

    @Test
    fun `真实 YAML 的 getIdList 过滤空项与超长项`() {
        val tooLong = "1".repeat(129)
        val config = yamlConfig(
            """
            groups:
                - ""
                - "  "
                - "$tooLong"
                - 10000
                - "010001"
            """.trimIndent()
        )

        assertEquals(listOf("10000", "10001"), config.getIdList("groups"))
    }

    @Test
    fun `getIdList 逐项归一化并丢弃非法项`() {
        val config = stub(mapOf("groups" to listOf<String?>("010000", null, "", "  ", "123")))
        assertEquals(listOf("10000", "123"), config.getIdList("groups"))
        assertEquals(emptyList(), stub(emptyMap()).getIdList("groups"))
    }
}
