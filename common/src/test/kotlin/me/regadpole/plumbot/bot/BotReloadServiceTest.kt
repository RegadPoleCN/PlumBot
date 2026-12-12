// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotFactory
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.config.YamlConfigurator
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.task.TaskProviderImpl
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakePlatformContext
import me.regadpole.plumbot.testing.RecordingScheduler
import net.kyori.adventure.text.Component
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.io.StringReader
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 重载服务的边界契约：单飞、配置快照、异步异常与回主线程回执。
 *
 * 真正的 Bot 生命周期已由 [BotProviderReloadTest] 覆盖；本类只钉住「服务层」的职责，
 * 避免命令层/平台入口各自复制一遍这些分支。
 */
class BotReloadServiceTest {

    private class StubPlugin(
        private val context: PlatformContext,
        private val configValue: YamlConfigurator,
        private val configError: Throwable? = null,
        private val platformError: Throwable? = null,
    ) : PlumBot {
        override lateinit var datasource: YamlConfigurator
        override var dataDirectory = Files.createTempDirectory("plumbot-reload-test")
        override var debugProvider: DebugProvider = DebugProvider(this)

        override var config: YamlConfigurator
            get() = configError?.let { throw it } ?: configValue
            set(value) {
                throw UnsupportedOperationException("测试不支持替换配置")
            }

        override val platform: PlatformContext
            get() = platformError?.let { throw it } ?: context

        override fun log(level: LogLevel, log: String) = Unit
        override fun sendMessage(message: Component) = Unit
        override fun kickPlayer(name: String) = Unit
        override fun listPlayers(): List<String> = emptyList()
        override fun listPlayerString(): String = ""
        override fun loadDependencies() = Unit
    }

    private fun configOf(type: String = "fake"): YamlConfigurator {
        val yaml = if (type == "fake") {
            "bot:\n    type: fake\n    fake:\n        base_url: ws://127.0.0.1:3001\n"
        } else {
            "bot:\n    type: " + type + "\n"
        }
        val node = YamlConfigurationLoader.builder()
            .source { StringReader(yaml).buffered() }
            .build()
            .load()
        return YamlConfigurator(node)
    }

    private fun factory(type: String, bot: () -> IBot): BotFactory = object : BotFactory {
        override val metadata = BotAdapterMetadata(type = type, displayName = "Test-" + type)
        override fun create(context: PlatformContext): IBot = bot()
    }

    @AfterTest
    fun cleanup() {
        BotProvider.unloadBot()
        BotProvider.clearFactories()
        BotReloadService.reset()
        TaskProviderImpl.shutdown()
    }

    private fun reload(plugin: PlumBot): BotReloadResult {
        val latch = CountDownLatch(1)
        val result = AtomicReference<BotReloadResult>()
        BotReloadService.reload(plugin) { value ->
            result.compareAndSet(null, value)
            latch.countDown()
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS), "重载回调未在超时内返回")
        return result.get() ?: error("重载没有回调结果")
    }

    @Test
    fun `successful reload reports result and allows a following reload`() {
        val context = FakePlatformContext()
        BotProvider.registerFactory(factory("fake") { FakeBot(context, type = "fake") })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf())

        val first = reload(plugin)
        assertTrue(first is BotReloadResult.Reloaded, "实际：" + first)
        assertEquals("fake", first.type)
        assertEquals("fake", first.previousType)

        val second = reload(plugin)
        assertTrue(second is BotReloadResult.Unchanged, "第二次应被指纹判为未变化：" + second)
    }

    @Test
    fun `second reload while one is in flight is rejected immediately`() {
        val context = FakePlatformContext()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BotProvider.registerFactory(factory("fake") {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            FakeBot(context, type = "fake")
        })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf())

        val firstLatch = CountDownLatch(1)
        val firstResult = AtomicReference<BotReloadResult>()
        BotReloadService.reload(plugin) { value ->
            firstResult.set(value)
            firstLatch.countDown()
        }
        assertTrue(entered.await(3, TimeUnit.SECONDS), "首个重载未进入工厂创建")

        val second = reload(plugin)
        assertTrue(second is BotReloadResult.Failed, "实际：" + second)
        assertTrue(second.message.contains("已有 Bot 重载任务正在进行"), second.message)

        release.countDown()
        assertTrue(firstLatch.await(3, TimeUnit.SECONDS), "首个重载未完成")
        assertTrue(firstResult.get() is BotReloadResult.Reloaded, "实际：" + firstResult.get())
    }

    @Test
    fun `unknown type keeps the previous bot snapshot in result`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        BotProvider.registerFactory(factory("fake") { old })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf(type = "missing"))

        val result = reload(plugin)
        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.previousKept, "预检失败必须保留旧连接")
        assertEquals("fake", result.previousType)
        assertTrue(!old.doShutdownCalled, "预检失败不得停旧实例")
    }

    @Test
    fun `config read failure becomes a config failure without touching the bot`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        BotProvider.registerFactory(factory("fake") { old })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf(), configError = IllegalStateException("bad config"))

        val result = reload(plugin)
        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.message.contains("bad config"), result.message)
        assertEquals(BotFailureSource.CONFIG, BotProvider.getStatus().lastFailure?.source)
    }

    @Test
    fun `platform failure inside async task is converted to a reload failure`() {
        val context = FakePlatformContext()
        val plugin = StubPlugin(context, configOf(), platformError = IllegalStateException("no platform"))

        val result = reload(plugin)
        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.message.contains("no platform"), result.message)
        assertEquals(BotFailureSource.RELOAD, BotProvider.getStatus().lastFailure?.source)
    }

    @Test
    fun `receipt is delivered through the platform scheduler`() {
        val scheduler = RecordingScheduler()
        val context = FakePlatformContext(scheduler = scheduler)
        BotProvider.registerFactory(factory("fake") { FakeBot(context, type = "fake") })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf())

        val latch = CountDownLatch(1)
        val result = AtomicReference<BotReloadResult>()
        BotReloadService.reload(plugin) { value ->
            result.compareAndSet(null, value)
            latch.countDown()
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS), "重载回调未在超时内返回")

        assertEquals(1, scheduler.syncCalls, "回执必须经平台调度器回到主线程，而不是在完成线程里直接调用")
        assertTrue(scheduler.syncThreads.isNotEmpty())
        assertTrue(result.get() is BotReloadResult.Reloaded, "实际：" + result.get())
    }

    @Test
    fun `a closed scheduler still delivers the receipt exactly once`() {
        val scheduler = RecordingScheduler().apply { closed = true }
        val context = FakePlatformContext(scheduler = scheduler)
        BotProvider.registerFactory(factory("fake") { FakeBot(context, type = "fake") })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf())

        val latch = CountDownLatch(1)
        val delivered = AtomicInteger(0)
        val result = AtomicReference<BotReloadResult>()
        BotReloadService.reload(plugin) { value ->
            delivered.incrementAndGet()
            result.compareAndSet(null, value)
            latch.countDown()
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS), "调度器已关闭时也必须回执，否则命令层永远收不到结果")

        assertEquals(1, delivered.get(), "兜底路径只能回执一次")
        assertTrue(result.get() is BotReloadResult.Reloaded, "实际：" + result.get())
        assertEquals(1, scheduler.syncCalls)
    }

    @Test
    fun `a task enqueued before the scheduler throws is not delivered twice`() {
        val scheduler = RecordingScheduler().apply { failAfterEnqueue = true }
        val context = FakePlatformContext(scheduler = scheduler)
        BotProvider.registerFactory(factory("fake") { FakeBot(context, type = "fake") })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf())

        val latch = CountDownLatch(1)
        val delivered = AtomicInteger(0)
        BotReloadService.reload(plugin) {
            delivered.incrementAndGet()
            latch.countDown()
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS), "排队失败也必须回执")

        scheduler.drainQueued()

        assertEquals(1, delivered.get(), "排队任务稍后执行时不得产生第二次回执")
    }

    @Test
    fun `reset allows a new reload after a previous service run`() {
        val context = FakePlatformContext()
        BotProvider.registerFactory(factory("fake") { FakeBot(context, type = "fake") })
        BotProvider.loadBot(context, "fake", "old")
        val plugin = StubPlugin(context, configOf())

        BotReloadService.reset()
        val result = reload(plugin)
        assertTrue(result is BotReloadResult.Reloaded, "实际：" + result)
    }
}
