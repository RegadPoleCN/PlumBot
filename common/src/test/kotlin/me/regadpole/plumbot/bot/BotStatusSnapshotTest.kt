// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.api.bot.BotState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Bot 状态快照的纯模型契约：供命令层与群卡共享，不依赖真实 Bot 实例。 */
class BotStatusSnapshotTest {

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
