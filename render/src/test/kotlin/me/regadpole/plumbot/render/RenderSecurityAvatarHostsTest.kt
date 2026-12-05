// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.render.support.RenderSecurity

/**
 * 头像出口白名单的**自定义会话服务**契约。
 *
 * `render.avatar.session_server` 指向国内镜像 / 自建反代时，该主机通常不在 `domains` 里。
 * 不并进白名单，premium 级的第一跳会在建连前被拒；更糟的是 `domains` 非空时内置清单
 * 被**整体替换**，连默认的 sessionserver 一起没了 —— 表现为"改了镜像地址，正版头像全灭"。
 */
class RenderSecurityAvatarHostsTest {

    private class Config(
        private val domains: List<String?> = emptyList(),
        private val sessionServer: String? = null,
    ) : PlatformConfig {
        override fun getString(vararg path: String?): String? =
            if (path.filterNotNull() == listOf("render", "avatar", "session_server")) sessionServer else null
        override fun getLong(vararg path: String?): Long = 0L
        override fun getInteger(vararg path: String?): Int = 0
        override fun getBoolean(vararg path: String?): Boolean = false
        override fun getStringList(vararg path: String?): List<String?> =
            if (path.filterNotNull() == listOf("render", "avatar", "domains")) domains else emptyList()
        override fun getSubConfig(vararg path: String?): PlatformConfig = this
    }

    @Test
    fun `未配置时使用内置清单且并入自定义会话服务`() {
        val hosts = RenderSecurity.avatarHostsFrom(Config(sessionServer = "https://skin.example.cn/session"))

        assertTrue("textures.minecraft.net" in hosts, "内置清单不得因自定义会话服务而丢失：$hosts")
        assertTrue("sessionserver.mojang.com" in hosts, "内置清单不得因自定义会话服务而丢失：$hosts")
        assertTrue("skin.example.cn" in hosts, "自定义会话服务主机必须并入，否则 premium 第一跳被拒：$hosts")
    }

    @Test
    fun `显式配置 domains 时仍保留替换语义并追加会话服务`() {
        val hosts = RenderSecurity.avatarHostsFrom(
            Config(domains = listOf("crafatar.com"), sessionServer = "https://mirror.example.cn/session")
        )

        assertEquals(setOf("crafatar.com", "mirror.example.cn"), hosts)
    }

    @Test
    fun `未配置会话服务时白名单与原来完全一致`() {
        assertEquals(RenderSecurity.DEFAULT_AVATAR_HOSTS, RenderSecurity.avatarHostsFrom(Config()))
    }

    @Test
    fun `非 https 或不可解析的会话服务不会被并入`() {
        listOf("http://skin.example.cn/session", "   ", "not a url").forEach { value ->
            val hosts = RenderSecurity.avatarHostsFrom(Config(sessionServer = value))
            assertFalse(
                hosts.any { it.contains("skin.example.cn") },
                "只接受 https 且能解析出主机名的地址：$value → $hosts"
            )
        }
    }

    @Test
    fun `会话服务主机名会规范化小写`() {
        val hosts = RenderSecurity.avatarHostsFrom(Config(sessionServer = "https://Skin.Example.CN/session"))
        assertTrue(
            hosts.any { it.equals("skin.example.cn", ignoreCase = true) },
            "主机名比较不区分大小写，写入时统一小写：$hosts"
        )
    }
}
