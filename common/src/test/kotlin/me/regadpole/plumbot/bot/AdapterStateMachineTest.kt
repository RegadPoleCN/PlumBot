// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.testing.FakeBot
import me.regadpole.plumbot.testing.FakePlatformContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **连接状态机**：固定迁移路径与"失败不留中间态"。
 *
 * 布尔值无法表达"已加载但正在重连"，曾让"消息发不出去"时对外仍报"已连接"。
 */
class AdapterStateMachineTest {

    @Test
    fun `starts in INIT and becomes ONLINE for a synchronous adapter`() {
        val bot = FakeBot(FakePlatformContext())
        assertEquals(BotState.INIT, bot.state, "构造后应为 INIT")
        assertFalse(bot.isOnline())

        bot.start()

        assertEquals(BotState.ONLINE, bot.state)
        assertTrue(bot.isOnline(), "isOnline 必须基于状态推导")
    }

    @Test
    fun `an adapter that never confirms stays CONNECTING`() {
        val bot = FakeBot(FakePlatformContext()).apply { onlineAfterStart = false }
        bot.start()

        assertEquals(BotState.CONNECTING, bot.state, "未确认连接的适配器不得被当作在线")
        assertFalse(bot.isOnline())
    }

    @Test
    fun `retrying is not usable and can return to online`() {
        val bot = FakeBot(FakePlatformContext())
        bot.start()

        bot.markRetryingForTest("连接中断")
        assertEquals(BotState.RETRYING, bot.state)
        assertFalse(bot.isOnline(), "重连期间必须报不可用（否则调用方会以为消息能发出去）")

        bot.markOnlineForTest()
        assertEquals(BotState.ONLINE, bot.state)
        assertTrue(bot.isOnline())
    }

    @Test
    fun `a failed start ends in FAILED and does not swallow the error`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context).apply {
            failOnStart = IllegalStateException("凭据无效")
        }

        assertFailsWith<IllegalStateException> { bot.start() }

        assertEquals(BotState.FAILED, bot.state, "启动失败不得停在 CONNECTING")
        assertTrue(bot.state.isTerminal)
        assertTrue(
            context.logs.any { it.startsWith("ERROR ") && it.contains("FAILED") },
            "不可恢复的 FAILED 必须以 ERROR 落日志，实际：" + context.logs
        )
    }

    @Test
    fun `shutdown reaches STOPPED and a failed shutdown reaches FAILED`() {
        val healthy = FakeBot(FakePlatformContext())
        healthy.start()
        healthy.shutdown()
        assertEquals(BotState.STOPPED, healthy.state)

        val broken = FakeBot(FakePlatformContext()).apply {
            failOnShutdown = IllegalStateException("断开失败")
        }
        broken.start()
        assertFailsWith<IllegalStateException> { broken.shutdown() }
        assertEquals(BotState.FAILED, broken.state, "关闭失败不得停在 STOPPING")
    }

    @Test
    fun `a runtime failure is recorded on the adapter and cleared when it recovers`() {
        val bot = FakeBot(FakePlatformContext())
        bot.start()
        assertNull(bot.lastFailure, "正常在线时不应有失败原因")
        assertNull(bot.lastFailureAt)

        bot.markFailedForTest("WebSocket 已关闭\n堆栈第二行")

        assertEquals("WebSocket 已关闭", bot.lastFailure, "运行时失败只保留首行")
        assertTrue((bot.lastFailureAt ?: 0L) > 0L, "失败时间戳必须可读，供 status 展示")

        bot.markOnlineForTest()

        assertNull(bot.lastFailure, "恢复在线后必须清空失败原因")
        assertNull(bot.lastFailureAt)
    }

    @Test
    fun `a start failure is recorded on the adapter and cleared by the next successful start`() {
        val bot = FakeBot(FakePlatformContext()).apply {
            failOnStart = IllegalStateException("凭据无效")
        }
        assertFailsWith<IllegalStateException> { bot.start() }
        assertEquals("启动失败：凭据无效", bot.lastFailure, "启动失败必须带上下文前缀，便于和运行时失败区分")

        bot.failOnStart = null
        bot.start()

        assertNull(bot.lastFailure, "重新启动成功必须清空上一次失败")
        assertEquals(BotState.ONLINE, bot.state)
    }

    @Test
    fun `transitions are logged once per change`() {
        val context = FakePlatformContext()
        val bot = FakeBot(context)

        val before = context.logs.size
        bot.markOnlineForTest() // INIT → ONLINE：有变化，应记录
        val afterFirst = context.logs.size
        bot.markOnlineForTest() // 同状态：不应重复记录
        val afterSecond = context.logs.size

        assertTrue(afterFirst > before, "状态变化必须留下可诊断的日志")
        assertEquals(afterFirst, afterSecond, "同状态迁移不得打日志（热路径会被刷满）")
        assertTrue(context.logs.any { it.contains("INIT → ONLINE") }, "日志应写明迁移方向：${context.logs}")
    }
}
