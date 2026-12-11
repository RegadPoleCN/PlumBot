// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.bot.AbstractBotAdapter
import org.ntqqrev.saltify.SaltifyApplication
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 断线语义：任何一次"连接不再健康"都必须把预热标记复位。
 *
 * 复位本身不做任何事，它只是允许下一次 Connected 重新跑一遍 preloadGroupCaches()。
 * 漏掉复位的后果是掉线期间换过的名片、退群的成员一直留在缓存里，
 * 直到有人手动 /plumbot reload —— 而 OneBot 适配器在同一位置是会复位的。
 */
class MilkyAdapterLifecycleTest {

    private val apps = mutableListOf<SaltifyApplication>()

    @AfterTest
    fun closeApps() {
        apps.forEach { runCatching { it.close() } }
        apps.clear()
    }

    private fun adapter(context: MilkyRecordingContext): MilkyAdapter {
        val app = SaltifyApplication {
            connection {
                baseUrl = "http://127.0.0.1:1"
                apiRequestTimeout = 1_000L
            }
        }
        apps.add(app)
        return MilkyAdapter(context, app, MilkyConfig.from(context.config), MilkyFactory.metadata)
    }

    private fun preloadedOf(adapter: MilkyAdapter): AtomicBoolean = field(adapter, "isPreloaded")

    private fun runningOf(adapter: MilkyAdapter): AtomicBoolean = field(adapter, "isRunning")

    private fun field(adapter: MilkyAdapter, name: String): AtomicBoolean =
        MilkyAdapter::class.java.getDeclaredField(name).apply { isAccessible = true }.get(adapter) as AtomicBoolean

    private fun loadAnnouncedOf(adapter: MilkyAdapter): AtomicBoolean =
        AbstractBotAdapter::class.java.getDeclaredField("loadAnnounced")
            .apply { isAccessible = true }.get(adapter) as AtomicBoolean

    @Test
    fun startResetsLoadAnnouncementFlag() {
        // Milky 整体覆盖 start()，基类不会替它复位 load 广播标志；上一次生命周期留下的 true
        // 会让新会话（例如 reload 后重启）永远不再补发 load 广播。
        val adapter = adapter(MilkyRecordingContext())
        val flag = loadAnnouncedOf(adapter)
        flag.set(true)

        try {
            adapter.start()
            assertFalse(flag.get(), "覆盖 start 时必须在连接前复位 load 广播标志")
        } finally {
            runCatching { adapter.shutdown() }
        }
    }

    @Test
    fun reconnectingResetsPreloadFlag() {
        val adapter = adapter(MilkyRecordingContext())
        preloadedOf(adapter).set(true)

        adapter.onReconnecting()

        assertFalse(preloadedOf(adapter).get(), "重连后必须允许重新预热成员缓存")
    }

    @Test
    fun disconnectedResetsPreloadFlag() {
        val adapter = adapter(MilkyRecordingContext())
        preloadedOf(adapter).set(true)

        adapter.onDisconnected()

        assertFalse(preloadedOf(adapter).get(), "断开后必须允许重新预热成员缓存")
    }

    @Test
    fun botOfflineResetsPreloadFlag() {
        val adapter = adapter(MilkyRecordingContext())
        preloadedOf(adapter).set(true)

        adapter.onBotOffline("被踢下线")

        assertFalse(preloadedOf(adapter).get(), "协议端下线后必须允许重新预热成员缓存")
    }

    @Test
    fun initialDisconnectedSnapshotDoesNotLookLikeAnOutage() {
        // eventConnectionStateFlow 是 StateFlow，订阅立刻回放当前值 Disconnected(null)，
        // 而 SDK 的初始值就是它。若把它当成掉线，每次启动都会先报一次 RETRYING。
        val adapter = adapter(MilkyRecordingContext())
        runningOf(adapter).set(true)

        adapter.onDisconnected()

        assertEquals(BotState.INIT, adapter.state, "从未连上过就收到 Disconnected，不应迁移到 RETRYING")
    }

    @Test
    fun realOutageAfterConnectingIsReportedAsRetrying() {
        val adapter = adapter(MilkyRecordingContext())
        runningOf(adapter).set(true)
        adapter.onConnected()

        adapter.onDisconnected()

        assertEquals(BotState.RETRYING, adapter.state, "真的连上过之后再断开，必须报 RETRYING")
    }

    @Test
    fun connectedKeepsSinglePreloadUntilNextDisconnect() {
        val adapter = adapter(MilkyRecordingContext())
        val flag = preloadedOf(adapter)

        adapter.onConnected()
        assertTrue(flag.get(), "首次 Connected 必须置位并触发预热")

        adapter.onDisconnected()
        adapter.onConnected()
        assertTrue(flag.get(), "重新连上后必须再次置位")
    }
}
