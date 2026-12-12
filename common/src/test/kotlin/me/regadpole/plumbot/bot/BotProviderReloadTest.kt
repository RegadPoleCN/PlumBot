// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotFactory
import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformType
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakeBotFactory
import me.regadpole.plumbot.testing.FakePlatformContext
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * Bot 热重载生命周期契约：
 * 1. 指纹未变时不断线；
 * 2. 预检失败时旧实例必须原样保留；
 * 3. 旧实例已停止后新实例启动失败，previousKept 必须为 false；
 * 4. 热重载保留 Public-API 监听器，只有插件停用才清理；
 * 5. 失败原因必须能被 /plumbot status 读到。
 */
class BotProviderReloadTest {

    @AfterTest
    fun cleanup() {
        BotProvider.unloadBot()
        BotProvider.clearFactories()
        BotEventDispatcher.clearAllListeners()
    }

    private fun factory(
        type: String,
        bot: () -> IBot,
        supported: Set<PlatformType> = emptySet(),
        requiredPlugins: Set<String> = emptySet(),
    ): BotFactory = object : BotFactory {
        override val metadata = BotAdapterMetadata(
            type = type,
            displayName = "Test-" + type,
            supportedPlatforms = supported,
            requiredPlugins = requiredPlugins,
        )

        override fun create(context: PlatformContext): IBot = bot()
    }

    @Test
    fun `unchanged fingerprint keeps the live bot and avoids shutdown`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(bot))
        BotProvider.loadBot(context, "fake", "fingerprint-a")

        val result = BotProvider.reloadBot(context, "fake", "fingerprint-a")

        assertTrue(result is BotReloadResult.Unchanged, "实际：" + result)
        assertEquals("fake", result.type)
        assertFalse(bot.doShutdownCalled, "指纹未变不得断开旧连接")
        assertSame(bot, BotProvider.getBot())
    }

    @Test
    fun `changed fingerprint replaces the old bot`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        val fresh = FakeBot(context, type = "fake")
        var calls = 0
        BotProvider.registerFactory(factory("fake", { if (calls++ == 0) old else fresh }))
        BotProvider.loadBot(context, "fake", "fingerprint-a")

        val result = BotProvider.reloadBot(context, "fake", "fingerprint-b")

        assertTrue(result is BotReloadResult.Reloaded, "实际：" + result)
        assertEquals("fake", result.previousType)
        assertEquals("fake", result.type)
        assertTrue(old.doShutdownCalled, "旧实例必须先停止，才能避免同账号双连")
        assertTrue(fresh.doStartCalled, "新实例必须启动")
        assertSame(fresh, BotProvider.getBot())
    }

    @Test
    fun `unknown type keeps the previous bot running`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(old))
        BotProvider.loadBot(context, "fake", "fp")

        val result = BotProvider.reloadBot(context, "missing", "fp2")

        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.previousKept, "未知类型属于预检失败，旧连接必须保留")
        assertEquals("fake", result.previousType)
        assertFalse(old.doShutdownCalled)
        assertSame(old, BotProvider.getBot())
    }

    @Test
    fun `incompatible platform keeps the previous bot running`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(old))
        BotProvider.loadBot(context, "fake", "fp")
        BotProvider.registerFactory(
            factory("future", { FakeBot(context, type = "future") }, supported = setOf(PlatformType.VELOCITY))
        )

        val result = BotProvider.reloadBot(context, "future", "fp2")

        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.previousKept)
        assertFalse(old.doShutdownCalled)
        assertSame(old, BotProvider.getBot())
    }

    @Test
    fun `missing required plugin keeps the previous bot running`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(old))
        BotProvider.loadBot(context, "fake", "fp")
        BotProvider.registerFactory(
            factory("needs-plugin", { FakeBot(context, type = "needs-plugin") }, requiredPlugins = setOf("MiraiMC"))
        )

        val result = BotProvider.reloadBot(context, "needs-plugin", "fp2")

        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.previousKept)
        assertFalse(old.doShutdownCalled)
        assertSame(old, BotProvider.getBot())
    }

    @Test
    fun `factory create exception keeps the previous bot running`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(old))
        BotProvider.loadBot(context, "fake", "fp")
        BotProvider.registerFactory(factory("broken", { throw IllegalStateException("create failed") }))

        val result = BotProvider.reloadBot(context, "broken", "fp2")

        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.previousKept, "factory.create 属于预检阶段")
        assertFalse(old.doShutdownCalled)
        assertSame(old, BotProvider.getBot())
    }

    @Test
    fun `new start failure reports previousKept false and releases the fresh instance`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        val broken = FakeBot(context, type = "fake").apply {
            failOnStart = IllegalStateException("start failed")
        }
        var calls = 0
        BotProvider.registerFactory(factory("fake", { if (calls++ == 0) old else broken }))
        BotProvider.loadBot(context, "fake", "fp")

        val result = BotProvider.reloadBot(context, "fake", "fp2")

        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertFalse(result.previousKept, "旧实例已经停止，不能声称旧连接仍然保留")
        assertEquals("fake", result.previousType)
        assertTrue(old.doShutdownCalled)
        assertTrue(broken.doShutdownCalled, "启动失败的新实例必须被释放")
        assertNull(BotProvider.getBot())
        val status = BotProvider.getStatus()
        assertEquals(BotFailureSource.RELOAD, status.lastFailure?.source)
        assertEquals("start failed", status.lastFailure?.message)
    }

    @Test
    fun `old shutdown exception does not block the new connection`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake").apply {
            failOnShutdown = IllegalStateException("close failed")
        }
        val fresh = FakeBot(context, type = "fake")
        var calls = 0
        BotProvider.registerFactory(factory("fake", { if (calls++ == 0) old else fresh }))
        BotProvider.loadBot(context, "fake", "fp")

        val result = BotProvider.reloadBot(context, "fake", "fp2")

        assertTrue(result is BotReloadResult.Reloaded, "实际：" + result)
        assertTrue(old.doShutdownCalled)
        assertTrue(fresh.doStartCalled)
        assertSame(fresh, BotProvider.getBot())
    }

    @Test
    fun `reload preserves public api listeners`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        val fresh = FakeBot(context, type = "fake")
        var calls = 0
        BotProvider.registerFactory(factory("fake", { if (calls++ == 0) old else fresh }))
        BotProvider.loadBot(context, "fake", "fp")
        var delivered = 0
        BotEventDispatcher.registerGroupMessageHandler { delivered++ }

        BotProvider.reloadBot(context, "fake", "fp2")
        BotEventDispatcher.dispatchGroupMessage("hello", "10000", "20000")

        assertEquals(1, delivered, "热重载必须保留已注册的 Public-API 监听器")
    }

    @Test
    fun `concurrent reloads are serialized and only change the bot once`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        var created = 0
        BotProvider.registerFactory(factory("fake", {
            if (created++ == 0) old else FakeBot(context, type = "fake")
        }))
        BotProvider.loadBot(context, "fake", "fp")

        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<BotReloadResult>())
        val threads = (1..2).map {
            Thread {
                start.await()
                results += BotProvider.reloadBot(context, "fake", "fp2")
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join(10_000) }

        assertEquals(2, results.size, "两个并发请求都必须返回结果")
        assertEquals(1, results.count { it is BotReloadResult.Reloaded }, "只能有一个请求真正替换连接")
        assertEquals(1, results.count { it is BotReloadResult.Unchanged }, "后到的请求应看到指纹已一致")
        assertTrue(BotProvider.getBot() != null)
    }

    @Test
    fun `unload rejects subsequent reload`() {
        val context = FakePlatformContext()
        BotProvider.registerFactory(FakeBotFactory(FakeBot(context, type = "fake")))
        BotProvider.loadBot(context, "fake", "fp")
        BotProvider.unloadBot(context)

        val result = BotProvider.reloadBot(context, "fake", "fp2")

        assertTrue(result is BotReloadResult.Failed, "实际：" + result)
        assertTrue(result.previousKept)
        assertTrue(result.message.contains("正在停用"), "实际：" + result.message)
    }

    @Test
    fun `unchanged reload does not clear a previous failure`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(bot))
        BotProvider.loadBot(context, "fake", "fp")
        BotProvider.recordFailure(BotFailureSource.CONFIG, "fake", "stale config")

        val result = BotProvider.reloadBot(context, "fake", "fp")

        assertTrue(result is BotReloadResult.Unchanged, "实际：" + result)
        assertEquals(BotFailureSource.CONFIG, BotProvider.getStatus().lastFailure?.source)
        assertEquals("stale config", BotProvider.getStatus().lastFailure?.message)
    }

    @Test
    fun `startup failure is visible through status`() {
        val context = FakePlatformContext()
        val broken = FakeBot(context, type = "fake").apply {
            failOnStart = IllegalStateException("boot failed\nsecond line")
        }
        BotProvider.registerFactory(FakeBotFactory(broken))

        assertFailsWith<IllegalStateException> { BotProvider.loadBot(context, "fake", "fp") }

        val status = BotProvider.getStatus()
        assertNull(status.type)
        assertEquals(BotState.INIT, status.state)
        assertEquals(BotFailureSource.STARTUP, status.lastFailure?.source)
        assertEquals("boot failed", status.lastFailure?.message, "失败消息只保留首行")
    }

    @Test
    fun `runtime failure wins over startup failure and repeated failures keep the latest reason`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(bot))
        BotProvider.loadBot(context, "fake", "fp")

        bot.markFailedForTest("runtime one")
        val first = BotProvider.getStatus()
        assertEquals(BotFailureSource.RUNTIME, first.lastFailure?.source)
        assertEquals("runtime one", first.lastFailure?.message)
        assertEquals("fake", first.type)
        assertEquals("Fake-fake", first.displayName)

        bot.markFailedForTest("runtime two")
        assertEquals("runtime two", BotProvider.getStatus().lastFailure?.message)
    }

    @Test
    fun `reload after a failed startup can recover`() {
        val context = FakePlatformContext()
        val broken = FakeBot(context, type = "fake").apply {
            failOnStart = IllegalStateException("boot failed")
        }
        BotProvider.registerFactory(FakeBotFactory(broken))
        assertFailsWith<IllegalStateException> { BotProvider.loadBot(context, "fake", "fp") }

        val good = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(good))
        val result = BotProvider.reloadBot(context, "fake", "fp2")

        assertTrue(result is BotReloadResult.Reloaded, "实际：" + result)
        assertNull(result.previousType)
        assertSame(good, BotProvider.getBot())
        assertNull(BotProvider.getStatus().lastFailure, "成功重载必须清空旧失败")
    }

    @Test
    fun `connecting bot with an unchanged fingerprint is not restarted`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context, type = "fake").apply { onlineAfterStart = false }
        BotProvider.registerFactory(FakeBotFactory(bot))
        BotProvider.loadBot(context, "fake", "fp")
        assertEquals(BotState.CONNECTING, bot.state, "前置条件：异步适配器仍在建连")

        val result = BotProvider.reloadBot(context, "fake", "fp")

        assertTrue(result is BotReloadResult.Unchanged, "实际：" + result)
        assertFalse(bot.doShutdownCalled, "建连中的连接同样不能被打断（否则每次 reload 都白等一次握手）")
        assertSame(bot, BotProvider.getBot())
    }

    @Test
    fun `retrying bot with an unchanged fingerprint is rebuilt`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        val fresh = FakeBot(context, type = "fake")
        var calls = 0
        BotProvider.registerFactory(factory("fake", { if (calls++ == 0) old else fresh }))
        BotProvider.loadBot(context, "fake", "fp")
        old.markRetryingForTest("连接中断")

        val result = BotProvider.reloadBot(context, "fake", "fp")

        assertTrue(result is BotReloadResult.Reloaded, "重连中的实例不可信，指纹相同也要重建：" + result)
        assertTrue(old.doShutdownCalled)
        assertSame(fresh, BotProvider.getBot())
        assertEquals(BotState.ONLINE, fresh.state)
    }

    @Test
    fun `failed bot with an unchanged fingerprint is rebuilt`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        val fresh = FakeBot(context, type = "fake")
        var calls = 0
        BotProvider.registerFactory(factory("fake", { if (calls++ == 0) old else fresh }))
        BotProvider.loadBot(context, "fake", "fp")
        old.markFailedForTest("不可恢复")

        val result = BotProvider.reloadBot(context, "fake", "fp")

        assertTrue(result is BotReloadResult.Reloaded, "FAILED 是终态，reload 是唯一恢复手段：" + result)
        assertTrue(old.doShutdownCalled)
        assertSame(fresh, BotProvider.getBot())
        assertNull(BotProvider.getStatus().lastFailure, "恢复成功后旧失败必须清空")
    }

    @Test
    fun `successful initial load clears a previous failure`() {
        val context = FakePlatformContext()
        val broken = FakeBot(context, type = "fake").apply {
            failOnStart = IllegalStateException("boot failed")
        }
        BotProvider.registerFactory(FakeBotFactory(broken))
        assertFailsWith<IllegalStateException> { BotProvider.loadBot(context, "fake", "fp") }
        assertEquals(BotFailureSource.STARTUP, BotProvider.getStatus().lastFailure?.source)

        val good = FakeBot(context, type = "fake")
        BotProvider.registerFactory(FakeBotFactory(good))
        BotProvider.loadBot(context, "fake", "fp2")

        assertNull(BotProvider.getStatus().lastFailure, "重新加载成功必须清空上一次启动失败")
        assertSame(good, BotProvider.getBot())
        assertEquals(BotState.ONLINE, BotProvider.getStatus().state)
    }

    @Test
    fun `force reload bypasses the unchanged fingerprint shortcut`() {
        val context = FakePlatformContext()
        val old = FakeBot(context, type = "fake")
        val fresh = FakeBot(context, type = "fake")
        var calls = 0
        BotProvider.registerFactory(factory("fake", { if (calls++ == 0) old else fresh }))
        BotProvider.loadBot(context, "fake", "fp")

        val result = BotProvider.reloadBot(context, "fake", "fp", force = true)

        assertTrue(result is BotReloadResult.Reloaded, "实际：" + result)
        assertTrue(old.doShutdownCalled)
        assertSame(fresh, BotProvider.getBot())
    }
}
