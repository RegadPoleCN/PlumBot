// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.hytale.platform

import me.regadpole.plumbot.api.platform.LogLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Hytale 控制台与 debug 文件分离的契约：console_debug=false 时 DEBUG/TRACE 只能落到宿主
 * FINE/FINEST，不能抬成 INFO；开启后才允许以带前缀的 INFO 显示。
 */
class HytaleConsoleSeparationTest {

    @Test
    fun `console debug off keeps debug and trace below info`() {
        val debug = HytaleLogMapping.map(LogLevel.DEBUG, "渲染完成", debugEnabled = false)
        val trace = HytaleLogMapping.map(LogLevel.TRACE, "请求头", debugEnabled = false)

        assertEquals(HytaleConsoleLevel.FINE, debug.level)
        assertEquals(HytaleConsoleLevel.FINEST, trace.level)
        assertTrue(debug.appendToDebugFile)
        assertTrue(trace.appendToDebugFile)
    }

    @Test
    fun `console debug on maps debug and trace to prefixed info`() {
        val debug = HytaleLogMapping.map(LogLevel.DEBUG, "渲染完成", debugEnabled = true)
        val trace = HytaleLogMapping.map(LogLevel.TRACE, "请求头", debugEnabled = true)

        assertEquals(HytaleConsoleLevel.INFO, debug.level)
        assertEquals("[DEBUG] 渲染完成", debug.text)
        assertEquals(HytaleConsoleLevel.INFO, trace.level)
        assertEquals("[TRACE] 请求头", trace.text)
    }
}