// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.api.bot.BotState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Bot 状态快照的纯模型契约：供命令层与群卡共享，不依赖真实 Bot 实例。 */
class BotStatusSnapshotTest {

    @AfterTest
    fun cleanup() {
        BotProvider.unloadBot()
        BotProvider.clearFactories()
    }

    @Test
    fun `failure sources expose stable labels`() {
        assertEquals("启动", BotFailureSource.STARTUP.label)
        assertEquals("重载", BotFailureSource.RELOAD.label)
        assertEquals("配置", BotFailureSource.CONFIG.label)
        assertEquals("运行时", BotFailureSource.RUNTIME.label)
    }

    @Test
    fun `failure info keeps source type message and timestamp`() {
        val info = BotFailureInfo(
            source = BotFailureSource.RUNTIME,
            type = "milky",
            message = "websocket closed",
            atMillis = 1234L,
        )
        assertEquals(BotFailureSource.RUNTIME, info.source)
        assertEquals("milky", info.type)
        assertEquals("websocket closed", info.message)
        assertEquals(1234L, info.atMillis)
    }

    @Test
    fun `no bot snapshot uses INIT and null identity`() {
        val snapshot = BotStatusSnapshot(
            type = null,
            displayName = null,
            state = BotState.INIT,
            lastFailure = null,
        )
        assertNull(snapshot.type)
        assertNull(snapshot.displayName)
        assertEquals(BotState.INIT, snapshot.state)
        assertNull(snapshot.lastFailure)
    }

    @Test
    fun `recorded failure keeps only the first line and truncates to 200 chars`() {
        val longLine = "x".repeat(400)
        BotProvider.recordFailure(
            BotFailureSource.STARTUP,
            "onebot",
            "第一行\n第二行\n第三行",
        )
        assertEquals("第一行", BotProvider.getStatus().lastFailure?.message, "多行异常只保留首行")

        BotProvider.recordFailure(BotFailureSource.STARTUP, "onebot", longLine)
        val message = BotProvider.getStatus().lastFailure?.message
        assertEquals(200, message?.length, "超长原因必须截断到 200 字符，避免把整段堆栈塞进命令回执")
        assertTrue(message!!.all { it == 'x' }, message)

        BotProvider.recordFailure(BotFailureSource.STARTUP, "onebot", "   \n ")
        assertEquals("未知错误", BotProvider.getStatus().lastFailure?.message, "空白原因必须有兜底文案")

        BotProvider.unloadBot()
    }

    @Test
    fun `snapshot carries failure independently from identity`() {
        val failure = BotFailureInfo(BotFailureSource.CONFIG, "onebot", "bad url", 9L)
        val snapshot = BotStatusSnapshot("onebot", "OneBot", BotState.FAILED, failure)
        assertEquals("onebot", snapshot.type)
        assertEquals("OneBot", snapshot.displayName)
        assertEquals(BotState.FAILED, snapshot.state)
        assertEquals(failure, snapshot.lastFailure)
        assertTrue(snapshot.lastFailure != null)
    }
}
