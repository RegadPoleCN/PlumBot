// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.Test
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
import me.regadpole.plumbot.render.avatar.AvatarResolver
import net.kyori.adventure.text.Component

/**
 * 皮肤漏斗的**端到端**契约：真实的 [AvatarResolver] + 真实的 [AvatarFetcher] + 真实的磁盘缓存，
 * 只把"建立连接"这一步换成假连接（本模块只允许 https，本地测试服务器进不来）。
 *
 * 补的是纯函数单测测不到的两件事：
 * 1. 缓存键的**命中 / 不命中** —— [AvatarResolverCacheKeyTest] 只比较字符串，
 *    真正要防的回归是"改了 `head_size` 仍读到旧尺寸的成品，改配置等于没改"；
 * 2. 单级超时在**整条链**上的表现 —— [AvatarFetcherTest] 直接抛 `CancellationException`，
 *    绕过了 `withTimeout` 机制本身。
 *
 * 两个用例都不需要为可测性改动生产代码：`AvatarResolver` 是 internal，构造器可直接调用。
 */
class AvatarResolverEndToEndTest {

    private val skinUrl = "https://textures.minecraft.net/texture/abc123"

    /** 64×64 皮肤，面部 8×8 像素不透明，其余透明 —— 裁切后不是全透明，能出图。 */
    private fun skinPng(): ByteArray {
        val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
        for (dy in 0 until 8) for (dx in 0 until 8) image.setRGB(8 + dx, 8 + dy, 0xFF3366CC.toInt())
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return out.toByteArray()
    }

    /** 平台层交付的 base64 纹理属性（三级来源统一形态）。 */
    private fun textureProperty(url: String = skinUrl): String {
        val json = """{"timestamp":1,"profileId":"x","textures":{"SKIN":{"url":"$url"}}}"""
        return Base64.getEncoder().encodeToString(json.toByteArray())
    }

    private fun decode(png: ByteArray): BufferedImage = ImageIO.read(ByteArrayInputStream(png))

    /**
     * 跑一次完整解析。
     *
     * 每次都新建 resolver / fetcher / cache，模拟**进程重启**：能命中就说明命中的是磁盘缓存，
     * 而不是某个对象里的内存状态。[requests] 统计真正发出的 HTTP 请求数。
     */
    private suspend fun resolve(
        dir: File,
        requests: AtomicInteger,
        headSize: Int,
        values: Map<String, Any> = emptyMap(),
        connection: ((URI) -> HttpURLConnection)? = null,
    ): AvatarResolver.Resolution {
        val context = FakeContext(FakeConfig(values), StubPlayerService())
        val fetcher = AvatarFetcher(
            context = context,
            cache = AvatarCache(dir, 0L),
            allowedHosts = setOf("textures.minecraft.net"),
            maxBytes = 256 * 1024,
            userAgent = "PlumBot-test",
        ) { uri -> connection?.invoke(uri) ?: FakeConnection(uri, skinPng(), requests) }
        return AvatarResolver(context, fetcher, headSize).resolve("RegadPole")
    }

    @Test
    fun `改 head_size 后不复用旧尺寸的成品`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("plumbot-resolver-headsize").toFile()
        val requests = AtomicInteger()

        val big = resolve(dir, requests, headSize = 128)
        assertIs<AvatarResolver.Resolution.Found>(big, "第一次解析应取到纹理并裁出成品")
        assertEquals(128, decode(big.png).width, "成品尺寸必须等于 head_size")
        assertEquals(1, requests.get())

        // 同一个缓存目录、同一个玩家，只改 head_size
        val small = resolve(dir, requests, headSize = 64)
        assertIs<AvatarResolver.Resolution.Found>(small)
        assertEquals(64, decode(small.png).width, "改配置后必须按新尺寸重裁")
        assertEquals(2, requests.get(), "head_size 不进缓存键 → 这里会命中 128 的旧成品，改配置等于没改")
    }

    @Test
    fun `相同尺寸第二次直接命中磁盘缓存`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("plumbot-resolver-cachehit").toFile()
        val requests = AtomicInteger()

        val first = resolve(dir, requests, headSize = 128)
        assertIs<AvatarResolver.Resolution.Found>(first)
        assertEquals(1, requests.get())

        val second = resolve(dir, requests, headSize = 128)
        assertIs<AvatarResolver.Resolution.Found>(second)
        assertEquals(1, requests.get(), "命中磁盘缓存时不得再发起任何请求")
        assertTrue(first.png.contentEquals(second.png), "缓存读回的成品必须与写入的一致")
        assertEquals(AvatarResolver.Source.PLUGIN, second.source, "缓存命中仍归属原来的来源")
    }

    /**
     * 单级超时的**真实**链路：阻塞的 `getInputStream` → `withTimeout` 取消 → 整条漏斗降级。
     *
     * 若超时机制失效，假连接最终会吐出合法皮肤并让漏斗返回 Found，因此本用例能区分
     * "超时降级"与"链路本身就不通"。
     */
    @Test
    fun `单级超时降级为 Miss 且不落盘`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("plumbot-resolver-timeout").toFile()
        val requests = AtomicInteger()

        val result = resolve(
            dir = dir,
            requests = requests,
            headSize = 128,
            values = mapOf("render.avatar.level_timeout_ms" to 100L),
        ) { uri -> BlockingConnection(uri, skinPng(), requests) }

        assertIs<AvatarResolver.Resolution.Miss>(result, "超时后应降级，而不是把阻塞读的结果当成头像")
        assertEquals(1, requests.get(), "请求确实发出过（否则本用例测不到超时），但成品不得落盘")
        val cached = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        assertTrue(cached.isEmpty(), "超时不得写入任何缓存文件：$cached")
    }

    private class FakeConnection(
        uri: URI,
        private val body: ByteArray,
        private val requests: AtomicInteger,
    ) : HttpURLConnection(uri.toURL()) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = 200
        override fun getHeaderField(name: String?): String? = null
        override fun getContentLengthLong(): Long = body.size.toLong()

        override fun getInputStream(): InputStream {
            requests.incrementAndGet()
            return ByteArrayInputStream(body)
        }
    }

    /**
     * 读取时**阻塞**超过单级超时的连接：模拟跨境链路卡在纹理服务器上。
     * 若超时机制失效，它会正常吐出皮肤字节并让漏斗返回 Found。
     */
    private class BlockingConnection(
        uri: URI,
        private val body: ByteArray,
        private val requests: AtomicInteger,
    ) : HttpURLConnection(uri.toURL()) {
        private var sent = false

        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = 200
        override fun getHeaderField(name: String?): String? = null
        override fun getContentLengthLong(): Long = body.size.toLong()

        override fun getInputStream(): InputStream {
            requests.incrementAndGet()
            return blockingStream()
        }

        private fun blockingStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                Thread.sleep(BLOCK_MS)
                if (sent) return -1
                sent = true
                return body[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                Thread.sleep(BLOCK_MS)
                if (sent) return -1
                val n = minOf(len, body.size)
                System.arraycopy(body, 0, b, off, n)
                sent = true
                return n
            }
        }

        private companion object {
            /**
             * 远大于用例里的 level_timeout_ms（100ms），确保走的是超时分支。
             *
             * 不能太长：`runBlocking` 会等这个阻塞读跑完才返回（协程取消不会打断
             * `Thread.sleep`），2s 会让单条用例占到 4s，白拖慢整套测试。
             */
            const val BLOCK_MS = 400L
        }
    }

    /** 只提供 plugin 级纹理属性的平台替身：profile / premium 返回 null，让漏斗继续下降。 */
    private inner class StubPlayerService : PlatformPlayerService {
        override fun kickPlayer(name: String) = Unit
        override fun listPlayers(): List<String> = emptyList()
        override fun listPlayerString(): String = ""
        override fun skinTextureFromPlugin(playerName: String): String? = textureProperty()
    }

    private class FakeConfig(private val values: Map<String, Any>) : PlatformConfig {
        private fun key(path: Array<out String?>): String = path.filterNotNull().joinToString(".")

        override fun getString(vararg path: String?): String? = values[key(path)] as? String
        override fun getLong(vararg path: String?): Long = (values[key(path)] as? Long) ?: 0L
        override fun getInteger(vararg path: String?): Int = (values[key(path)] as? Int) ?: 0
        override fun getBoolean(vararg path: String?): Boolean = (values[key(path)] as? Boolean) ?: false
        override fun getStringList(vararg path: String?): List<String?> = emptyList()
        override fun getSubConfig(vararg path: String?): PlatformConfig = this
    }

    private class FakeContext(
        override val config: PlatformConfig,
        override val playerService: PlatformPlayerService,
        val logs: MutableList<Pair<LogLevel, String>> = mutableListOf(),
    ) : PlatformContext {
        override val datasource: PlatformConfig get() = config
        override val dataDirectory: java.nio.file.Path = Files.createTempDirectory("plumbot-resolver-ctx")
        override val scheduler: PlatformScheduler = object : PlatformScheduler {
            override fun runSync(task: () -> Unit) = PlatformTaskHandle { true }
            override fun runAsync(task: () -> Unit) = PlatformTaskHandle { true }
            override fun runLater(delay: kotlin.time.Duration, task: () -> Unit) = PlatformTaskHandle { true }
            override fun runLaterAsync(delay: kotlin.time.Duration, task: () -> Unit) = PlatformTaskHandle { true }
            override fun runRepeating(initialDelay: kotlin.time.Duration, period: kotlin.time.Duration, task: () -> Unit) =
                PlatformTaskHandle { true }
            override fun runRepeatingAsync(initialDelay: kotlin.time.Duration, period: kotlin.time.Duration, task: () -> Unit) =
                PlatformTaskHandle { true }
        }
        override val platformType: PlatformType = PlatformType.BUKKIT

        override fun log(level: LogLevel, message: String) {
            logs += level to message
        }

        override fun sendMessage(message: Component) = Unit
        override fun isPluginAvailable(name: String): Boolean = false
    }
}
