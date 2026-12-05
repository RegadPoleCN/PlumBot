// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformPlayerService
import me.regadpole.plumbot.api.platform.PlatformScheduler
import me.regadpole.plumbot.api.platform.PlatformTaskHandle
import me.regadpole.plumbot.api.platform.PlatformType
import me.regadpole.plumbot.render.avatar.AvatarCache
import me.regadpole.plumbot.render.avatar.AvatarFetcher
import net.kyori.adventure.text.Component

/**
 * 抓取器的**内容类型**契约。
 *
 * 正版皮肤链路的第一跳（`sessionserver.mojang.com/.../<uuid>`）返回 JSON 而不是图片。
 * 抓取器此前只有"必须是图片"一条通道，于是会话服务的响应当场被当作坏图丢弃，
 * premium 级永远拿不到纹理属性 —— 现场日志就是那条"响应内容不是图片，已拒绝"。
 *
 * 这里同时锁死放宽的**边界**：只放宽内容类型，图片通道仍然必须拒绝 JSON，
 * 体积上限对两条通道一视同仁。
 */
class AvatarFetcherTest {

    private val json = """{"id":"1f09263cb78446daad78dd57360ba23e","name":"RegadPole","properties":[]}"""

    private class FakeConnection(
        uri: URI,
        private val body: ByteArray,
    ) : HttpURLConnection(URL(uri.toString())) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = 200
        override fun getHeaderField(name: String?): String? = null
        override fun getContentLengthLong(): Long = body.size.toLong()
        override fun getInputStream(): ByteArrayInputStream = ByteArrayInputStream(body)
    }

    private fun fetcher(
        body: ByteArray,
        maxBytes: Int = 256 * 1024,
        logs: MutableList<Pair<LogLevel, String>>? = null,
    ): AvatarFetcher {
        val dir = Files.createTempDirectory("plumbot-fetcher")
        return AvatarFetcher(
            context = TestContext(logs),
            cache = AvatarCache(dir.toFile(), 0L),
            allowedHosts = setOf("sessionserver.mojang.com"),
            maxBytes = maxBytes,
            userAgent = "PlumBot-test",
        ) { uri -> FakeConnection(uri, body) }
    }

    @Test
    fun `fetchText accepts a JSON body`() = runBlocking<Unit> {
        val logs = mutableListOf<Pair<LogLevel, String>>()
        val text = fetcher(json.toByteArray(), logs = logs)
            .fetchText("https://sessionserver.mojang.com/session/minecraft/profile/x")

        assertEquals(json, text, "会话服务的 JSON 必须原样取回")
        assertTrue(logs.none { it.first == LogLevel.WARN }, "正常响应不得产生 WARN：$logs")
    }

    @Test
    fun `fetchBytes still rejects a JSON body`() = runBlocking<Unit> {
        val logs = mutableListOf<Pair<LogLevel, String>>()
        val bytes = fetcher(json.toByteArray(), logs = logs)
            .fetchBytes(null, "https://sessionserver.mojang.com/session/minecraft/profile/x")

        assertNull(bytes, "图片通道不得接受 JSON —— 坏内容会以 PNG 名义写进缓存")
        assertTrue(
            logs.any { it.second.contains("响应内容不是图片") },
            "拒绝原因必须留日志，否则现场无从复盘：$logs",
        )
    }

    @Test
    fun `fetchText still honours the size cap`() = runBlocking<Unit> {
        val logs = mutableListOf<Pair<LogLevel, String>>()
        val big = ByteArray(4_096) { 'x'.code.toByte() }
        val text = fetcher(big, maxBytes = 1_024, logs = logs)
            .fetchText("https://sessionserver.mojang.com/session/minecraft/profile/x")

        assertNull(text, "文本通道不能绕开体积上限")
        assertTrue(logs.any { it.second.contains("超过上限") }, "超限必须留日志：$logs")
    }

    /**
     * 超时/取消不得被当成下载失败。
     *
     * 单级超时与总预算到点都表现为 `CancellationException`；若被 `catch (Exception)`
     * 吞掉，每次超时都会记一条"头像下载失败"并喂进熔断，把真正的网络故障淹没掉。
     */
    @Test
    fun `cancellation is rethrown instead of being reported as a failure`() = runBlocking<Unit> {
        val logs = mutableListOf<Pair<LogLevel, String>>()
        val dir = Files.createTempDirectory("plumbot-fetcher-cancel")
        val fetcher = AvatarFetcher(
            context = TestContext(logs),
            cache = AvatarCache(dir.toFile(), 0L),
            allowedHosts = setOf("sessionserver.mojang.com"),
            maxBytes = 256 * 1024,
            userAgent = "PlumBot-test",
        ) { uri -> ThrowingConnection(uri, kotlinx.coroutines.CancellationException("单级超时")) }

        val error = assertFailsWith<kotlinx.coroutines.CancellationException> {
            fetcher.fetchBytes(null, "https://sessionserver.mojang.com/session/minecraft/profile/x")
        }

        assertEquals("单级超时", error.message, "取消必须原样抛出，不能被改写成 null")
        assertTrue(
            logs.none { it.second.contains("头像下载失败") },
            "取消不是失败，不得留下载失败日志：$logs",
        )
    }

    private class ThrowingConnection(
        uri: URI,
        private val error: Throwable,
    ) : HttpURLConnection(URL(uri.toString())) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = 200
        override fun getHeaderField(name: String?): String? = null
        override fun getContentLengthLong(): Long = 16L
        override fun getInputStream(): java.io.InputStream = throw error
    }

    @Test
    fun `fetchText returns null for an empty body`() = runBlocking<Unit> {
        assertNull(
            fetcher(ByteArray(0)).fetchText("https://sessionserver.mojang.com/session/minecraft/profile/x")
        )
    }

    private class TestContext(
        private val logs: MutableList<Pair<LogLevel, String>>? = null,
    ) : PlatformContext {
        override val config: PlatformConfig = EmptyConfig()
        override val datasource: PlatformConfig get() = config
        override val dataDirectory: java.nio.file.Path = Files.createTempDirectory("plumbot-fetcher-ctx")
        override val scheduler: PlatformScheduler = object : PlatformScheduler {
            override fun runSync(task: () -> Unit) = PlatformTaskHandle { true }
            override fun runAsync(task: () -> Unit) = PlatformTaskHandle { true }
            override fun runLater(delay: kotlin.time.Duration, task: () -> Unit) = PlatformTaskHandle { true }
            override fun runLaterAsync(delay: kotlin.time.Duration, task: () -> Unit) = PlatformTaskHandle { true }
            override fun runRepeating(initialDelay: kotlin.time.Duration, period: kotlin.time.Duration, task: () -> Unit) = PlatformTaskHandle { true }
            override fun runRepeatingAsync(initialDelay: kotlin.time.Duration, period: kotlin.time.Duration, task: () -> Unit) = PlatformTaskHandle { true }
        }
        override val playerService: PlatformPlayerService get() = TODO("抓取器测试未使用玩家服务")
        override val platformType: PlatformType = PlatformType.BUKKIT
        override fun log(level: LogLevel, message: String) {
            logs?.add(level to message)
        }
        override fun sendMessage(message: Component) = Unit
        override fun isPluginAvailable(name: String): Boolean = false
    }

    private class EmptyConfig : PlatformConfig {
        override fun getString(vararg path: String?): String? = null
        override fun getLong(vararg path: String?): Long = 0L
        override fun getInteger(vararg path: String?): Int = 0
        override fun getBoolean(vararg path: String?): Boolean = false
        override fun getStringList(vararg path: String?): List<String?> = emptyList()
        override fun getSubConfig(vararg path: String?): PlatformConfig = this
    }
}
