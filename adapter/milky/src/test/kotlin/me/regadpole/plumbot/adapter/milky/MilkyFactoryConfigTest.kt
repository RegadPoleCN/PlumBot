// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.bot.BotCapability
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformPlayerService
import me.regadpole.plumbot.api.platform.PlatformScheduler
import me.regadpole.plumbot.api.platform.PlatformTaskHandle
import me.regadpole.plumbot.api.platform.PlatformType
import net.kyori.adventure.text.Component
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/** 点分键 → 值的桩配置，用来验证 MilkyConfig.from 的读取与回落。 */
internal class MapConfig(private val values: Map<String, Any>) : PlatformConfig {
    private fun key(path: Array<out String?>): String = path.joinToString(".") { it ?: "" }

    override fun getString(vararg path: String?): String? = values[key(path)] as? String
    override fun getLong(vararg path: String?): Long = (values[key(path)] as? Number)?.toLong() ?: 0L
    override fun getInteger(vararg path: String?): Int = (values[key(path)] as? Number)?.toInt() ?: 0
    override fun getBoolean(vararg path: String?): Boolean = values[key(path)] as? Boolean ?: false
    override fun getStringList(vararg path: String?): List<String?> =
        (values[key(path)] as? List<*>)?.map { it as? String } ?: emptyList()

    override fun getSubConfig(vararg path: String?): PlatformConfig = this
}

private class StubScheduler : PlatformScheduler {
    private val handle = PlatformTaskHandle { true }
    override fun runSync(task: () -> Unit): PlatformTaskHandle { task(); return handle }
    override fun runAsync(task: () -> Unit): PlatformTaskHandle { task(); return handle }
    override fun runLater(delay: Duration, task: () -> Unit): PlatformTaskHandle = handle
    override fun runLaterAsync(delay: Duration, task: () -> Unit): PlatformTaskHandle = handle
    override fun runRepeating(initialDelay: Duration, period: Duration, task: () -> Unit): PlatformTaskHandle = handle
    override fun runRepeatingAsync(initialDelay: Duration, period: Duration, task: () -> Unit): PlatformTaskHandle = handle
}

private class StubPlayers : PlatformPlayerService {
    override fun kickPlayer(name: String) {}
    override fun listPlayers(): List<String> = emptyList()
    override fun listPlayerString(): String = ""
}

internal class MilkyRecordingContext(private val values: Map<String, Any> = emptyMap()) : PlatformContext {
    private val logs = ConcurrentLinkedQueue<Pair<LogLevel, String>>()
    override val config: PlatformConfig = MapConfig(values)
    override val datasource: PlatformConfig = MapConfig(emptyMap())
    override val dataDirectory = Files.createTempDirectory("plumbot-milky-test")
    override val scheduler: PlatformScheduler = StubScheduler()
    override val playerService: PlatformPlayerService = StubPlayers()
    override val platformType: PlatformType = PlatformType.STANDALONE

    override fun log(level: LogLevel, message: String) {
        logs.add(level to message)
    }

    fun messages(): List<String> = logs.map { it.second }
    override fun sendMessage(message: Component) {}
    override fun isPluginAvailable(name: String): Boolean = false
}

/**
 * bot.milky 段读取（方案 §11）。
 *
 * 关键点是**配错不崩**：枚举式取值（event / image_transport）配错必须回落到默认值，
 * 否则一个拼写错误就让整个适配器无法创建。
 */
class MilkyFactoryConfigTest {

    private fun cfg(vararg pairs: Pair<String, Any>): MilkyConfig =
        MilkyConfig.from(MapConfig(mapOf(*pairs)))

    @Test
    fun defaultsMatchDocumentedConfig() {
        val config = cfg()
        assertEquals("http://127.0.0.1:3010", config.baseUrl)
        assertEquals("", config.accessToken)
        assertFalse(config.useSse)
        assertFalse(config.autoReconnect)
        assertEquals(15_000L, config.requestTimeoutMs)
        assertEquals("base64", config.imageTransport)
        assertFalse(config.imageTransportIsFile)
        assertEquals(2_097_152L, config.imageMaxBytes)
    }

    @Test
    fun valuesAreReadFromConfig() {
        val config = cfg(
            "bot.milky.base_url" to "http://10.0.0.2:3010",
            "bot.milky.access_token" to "token",
            "bot.milky.event" to "sse",
            "bot.milky.auto_reconnect" to true,
            "bot.milky.request_timeout_ms" to 5_000L,
            "bot.milky.image_transport" to "file",
            "bot.milky.image_max_bytes" to 1_048_576L
        )
        assertEquals("http://10.0.0.2:3010", config.baseUrl)
        assertEquals("token", config.accessToken)
        assertTrue(config.useSse)
        assertTrue(config.autoReconnect)
        assertEquals(5_000L, config.requestTimeoutMs)
        assertTrue(config.imageTransportIsFile)
        assertEquals(1_048_576L, config.imageMaxBytes)
    }

    @Test
    fun unknownEnumValuesFallBackToDefaults() {
        val config = cfg(
            "bot.milky.event" to "webhook",
            "bot.milky.image_transport" to "http"
        )
        assertFalse(config.useSse)
        assertEquals("base64", config.imageTransport)
        assertFalse(config.imageTransportIsFile)
    }

    @Test
    fun nonPositiveNumbersFallBackToDefaults() {
        val config = cfg(
            "bot.milky.request_timeout_ms" to 0L,
            "bot.milky.image_max_bytes" to -1L
        )
        assertEquals(15_000L, config.requestTimeoutMs)
        assertEquals(2_097_152L, config.imageMaxBytes)
    }

    @Test
    fun hostOnlyBaseUrlGetsHttpScheme() {
        assertEquals("http://127.0.0.1:3010", MilkyConfig.normalizeBaseUrl("127.0.0.1:3010"))
        assertEquals("https://m.example.com", MilkyConfig.normalizeBaseUrl("https://m.example.com"))
    }

    @Test
    fun blankBaseUrlFallsBackToDefault() {
        assertEquals(MilkyConfig.DEFAULT_BASE_URL, cfg("bot.milky.base_url" to "   ").baseUrl)
    }

    @Test
    fun metadataDeclaresMilkyTypeAndAllCapabilities() {
        assertEquals("milky", MilkyFactory.metadata.type)
        assertEquals("Milky", MilkyFactory.metadata.displayName)
        assertEquals(
            setOf(PlatformType.BUKKIT, PlatformType.VELOCITY, PlatformType.HYTALE),
            MilkyFactory.metadata.supportedPlatforms
        )
        assertEquals(
            setOf(
                BotCapability.GROUP_MESSAGE_SEND,
                BotCapability.USER_MESSAGE_SEND,
                BotCapability.IMAGE_SEND,
                BotCapability.GROUP_MEMBER_QUERY,
                BotCapability.GROUP_MEMBER_CHECK,
                BotCapability.GROUP_MESSAGE_RECEIVE,
                BotCapability.GROUP_MEMBER_DECREASE_RECEIVE
            ),
            MilkyFactory.metadata.capabilities
        )
    }

    /**
     * 平台未接线时工厂必须抛 IllegalStateException（**不是 NoClassDefFoundError**），
     * 这样 BotProvider 的 catch (Exception) 才能接住并回落 bot = null。
     */
    @Test
    fun createFailsWithIllegalStateWhenLoaderNotRegistered() {
        MilkyLibraryLoader.clear()
        val context = MilkyRecordingContext()
        val error = assertFailsWith<IllegalStateException> { MilkyFactory.create(context) }
        assertTrue(error.message!!.contains("未注册"), "实际消息：" + error.message)
        assertTrue(context.messages().isEmpty(), "装载失败前不应打印连接日志")
    }
}
