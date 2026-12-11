// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import me.regadpole.plumbot.api.BotIds
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [BotIdGuard] 的启动期体检：非纯数字 ID 一次性提示、空项与超长项各守原有文案。
 *
 * 这三类问题都在「读取时被静默丢弃 / 发送时必然失败」这条线上，测试锁住的是**告警条数**与
 * **文案能否定位到具体配置行**，不是日志格式。
 */
class BotIdGuardTest {

    private fun configOf(yaml: String): YamlConfigurator {
        val node = YamlConfigurationLoader.builder()
            .source { StringReader(yaml).buffered() }
            .build()
            .load()
        return YamlConfigurator(node)
    }

    private fun warningsOf(yaml: String): List<String> {
        val warnings = ArrayList<String>()
        BotIdGuard.validate(configOf(yaml)) { warnings += it }
        return warnings
    }

    @Test
    fun `numeric ids produce no warnings`() {
        val warnings = warningsOf("groups:\n    - 10000\n    - \"020000\"\nadmins:\n    - 30000\n")
        assertTrue(warnings.isEmpty(), "纯数字 ID 不应产生任何告警，实际：" + warnings)
    }

    @Test
    fun `non numeric group id is warned once`() {
        val warnings = warningsOf("groups:\n    - \"kook:123\"\n")
        assertEquals(1, warnings.size, "非数字群号应恰好告警一次，实际：" + warnings)
        val text = warnings.single()
        assertTrue(text.contains("groups"), "告警必须指明配置路径，实际：" + text)
        assertTrue(text.contains("不是纯数字"), "告警必须说明原因，实际：" + text)
        assertTrue(text.contains("kook:123"), "告警必须带上原值，实际：" + text)
    }

    @Test
    fun `non numeric admin and remote console group are warned`() {
        val warnings = warningsOf(
            "admins:\n    - abc\nfeature:\n    remote_console:\n        groups:\n            - \"x:1\"\n"
        )
        assertEquals(2, warnings.size, "两张列表各一个非法项应各告警一次，实际：" + warnings)
        assertTrue(warnings.any { it.contains("admins") }, "应指明 admins，实际：" + warnings)
        assertTrue(
            warnings.any { it.contains("feature.remote_console.groups") },
            "应指明远程控制台分组路径，实际：" + warnings
        )
    }

    @Test
    fun `milky base url without scheme is accepted`() {
        // MilkyConfig.normalizeBaseUrl() 会自动补 http://，裸 host:port 是合法写法。
        val warnings = warningsOf("bot:\n    milky:\n        base_url: \"127.0.0.1:3010\"\n")
        assertTrue(warnings.isEmpty(), "裸 host:port 不应告警，实际：" + warnings)
    }

    @Test
    fun `milky base url with non http scheme is warned`() {
        val warnings = warningsOf("bot:\n    milky:\n        base_url: \"ws://127.0.0.1:3010\"\n")
        assertEquals(1, warnings.size, "非 http/https 协议应恰好告警一次，实际：" + warnings)
        val text = warnings.single()
        assertTrue(text.contains("bot.milky.base_url"), "告警必须指明配置路径，实际：" + text)
        assertTrue(text.contains("http/https"), "告警必须说明合法协议，实际：" + text)
    }

    @Test
    fun `milky access token with whitespace is warned`() {
        val warnings = warningsOf("bot:\n    milky:\n        access_token: \"abc def\"\n")
        assertEquals(1, warnings.size, "含空白的 token 应恰好告警一次，实际：" + warnings)
        assertTrue(warnings.single().contains("access_token"), "告警必须指明配置路径，实际：" + warnings)
    }

    @Test
    fun `milky non positive image max bytes is warned`() {
        val warnings = warningsOf("bot:\n    milky:\n        image_max_bytes: \"0\"\n")
        assertEquals(1, warnings.size, "0 上限应恰好告警一次，实际：" + warnings)
        val text = warnings.single()
        assertTrue(text.contains("image_max_bytes"), "告警必须指明配置路径，实际：" + text)
        assertTrue(text.contains("默认值"), "告警必须说明会回落默认值，而不是误报全部图片超限，实际：" + text)
    }

    @Test
    fun `well formed milky config produces no warnings`() {
        val warnings = warningsOf(
            "bot:\n    milky:\n        base_url: \"https://milky.example.com\"\n" +
                "        access_token: \"token\"\n        image_max_bytes: \"2097152\"\n"
        )
        assertTrue(warnings.isEmpty(), "合法 milky 配置不应产生告警，实际：" + warnings)
    }

    @Test
    fun `blank and oversized items keep their existing messages`() {
        val tooLong = "1".repeat(BotIds.MAX_ID_LENGTH + 1)
        val warnings = warningsOf(
            "groups:\n    - \"\"\n    - \"  \"\n    - \"$tooLong\"\n    - 10000\n"
        )
        assertEquals(3, warnings.size, "空项两条 + 超长一条，实际：" + warnings)
        assertEquals(2, warnings.count { it.contains("为空") }, "两个空项各一条，实际：" + warnings)
        assertEquals(1, warnings.count { it.contains("超过") }, "超长项一条，实际：" + warnings)
        assertTrue(
            warnings.none { it.contains("不是纯数字") },
            "空项与超长项不应再叠加「不是纯数字」告警，实际：" + warnings
        )
    }
}
