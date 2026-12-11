// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.LogRateLimiter
import me.regadpole.plumbot.internal.HealthCounters
import org.ntqqrev.saltify.SaltifyApplication
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 图片直发的三条失败路径。
 *
 * 三条都不依赖可用的协议端：一条在发送前被体积上限拦下，一条打向必然拒绝的端口，
 * 一条连目标号都解析不了。重点是**失败必须可观测**——返回 false（让基类回落纯文本）
 * 并且留下可读日志（真正失败为 WARN，预期降级为 DEBUG），而不是让消息凭空消失。
 */
class MilkyAdapterSendTest {

    /**
     * 限流器是进程级单例，key 相同就会把后一个用例的日志抑制掉。
     * 这里每个用例前清空窗口，否则断言"失败必须有日志"会随执行顺序飘。
     */
    @BeforeTest
    fun resetRateLimiter() {
        LogRateLimiter.reset()
    }

    /**
     * 直接构造适配器。SaltifyApplication 的构造器在 Kotlin 侧是 internal，
     * 唯一入口是 Companion.invoke；这里不调用 start()/connectEvent()，只借它的 httpClient 发请求。
     */
    private fun adapter(context: MilkyRecordingContext): Pair<MilkyAdapter, SaltifyApplication> {
        val app = SaltifyApplication {
            connection {
                baseUrl = "http://127.0.0.1:1"
                apiRequestTimeout = 1_000L
            }
        }
        return MilkyAdapter(context, app, MilkyConfig.from(context.config), MilkyFactory.metadata) to app
    }

    @Test
    fun oversizedImageIsRejectedBeforeSending() {
        val context = MilkyRecordingContext(mapOf("bot.milky.image_max_bytes" to 8L))
        val (adapter, app) = adapter(context)
        val image = Files.createTempFile("plumbot-milky-send", ".png").toFile()
        image.writeBytes(ByteArray(64) { 1 })
        val before = HealthCounters.get(HealthCounters.Key.RENDER_SEND_FAILED)

        try {
            assertFalse(adapter.sendGroupImage("1001", image))
            assertTrue(HealthCounters.get(HealthCounters.Key.RENDER_SEND_FAILED) > before)
            assertTrue(
                context.messages().any { it.contains("超过上限") },
                "超限必须留下可读原因，实际日志：" + context.messages()
            )
            assertTrue(
                context.entries().any { it.first == LogLevel.DEBUG && it.second.contains("超过上限") },
                "预期降级应记为 DEBUG，实际日志：" + context.entries()
            )
            assertFalse(
                context.entries().any { it.first == LogLevel.WARN && it.second.contains("超过上限") },
                "预期降级不应产生 WARN，实际日志：" + context.entries()
            )
        } finally {
            image.delete()
            app.close()
        }
    }

    @Test
    fun unreachableProtocolEndReportsFalseAndLogsCause() {
        val context = MilkyRecordingContext()
        val (adapter, app) = adapter(context)
        val image = Files.createTempFile("plumbot-milky-send", ".png").toFile()
        image.writeBytes(ByteArray(16) { 1 })

        try {
            assertFalse(adapter.sendGroupImage("1001", image))
            assertTrue(
                context.messages().any { it.contains("消息发送失败") },
                "发送失败必须留下 WARN，实际日志：" + context.messages()
            )
        } finally {
            image.delete()
            app.close()
        }
    }

    @Test
    fun nonNumericTargetSkipsSendingQuietly() {
        val context = MilkyRecordingContext()
        val (adapter, app) = adapter(context)
        val image = Files.createTempFile("plumbot-milky-send", ".png").toFile()
        image.writeBytes(ByteArray(16) { 1 })

        try {
            assertFalse(adapter.sendGroupImage("not-a-number", image))
            assertEquals(1, context.messages().count { it.contains("目标号不是数字") })
        } finally {
            image.delete()
            app.close()
        }
    }
}
