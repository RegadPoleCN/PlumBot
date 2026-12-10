// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 运行期装载钩子（方案 §6.2）。
 *
 * 这个类的唯一职责是把"依赖没装好"翻译成 **IllegalStateException**：BotProvider 只
 * catch (Exception)，如果这里漏出 NoClassDefFoundError，整个插件加载会失败而不是
 * 优雅降级。
 */
class MilkyLibraryLoaderTest {

    @AfterTest
    fun cleanup() {
        MilkyLibraryLoader.clear()
    }

    @Test
    fun ensureFailsWhenNoDelegateRegistered() {
        MilkyLibraryLoader.clear()
        val error = assertFailsWith<IllegalStateException> { MilkyLibraryLoader.ensure() }
        assertTrue(error.message!!.contains("未注册"), "实际消息：" + error.message)
    }

    @Test
    fun ensureFailsWithReasonWhenLoaderReturnsFalse() {
        MilkyLibraryLoader.register(loader = { false }, failure = { "ktor-client-cio-jvm: 连接超时" })
        val error = assertFailsWith<IllegalStateException> { MilkyLibraryLoader.ensure() }
        assertTrue(error.message!!.contains("装载失败"), "实际消息：" + error.message)
        assertTrue(error.message!!.contains("ktor-client-cio-jvm: 连接超时"), "实际消息：" + error.message)
    }

    @Test
    fun ensureReportsUnknownReasonWhenFailureSupplierIsSilent() {
        MilkyLibraryLoader.register(loader = { false }, failure = { null })
        val error = assertFailsWith<IllegalStateException> { MilkyLibraryLoader.ensure() }
        assertTrue(error.message!!.contains("未知原因"), "实际消息：" + error.message)
    }

    /** saltify-core 是 testImplementation，测试 classpath 上真实可见，成功路径可以真跑。 */
    @Test
    fun ensureSucceedsWhenLoaderReturnsTrueAndClassVisible() {
        var calls = 0
        MilkyLibraryLoader.register(loader = { calls++; true }, failure = { null })
        MilkyLibraryLoader.ensure()
        assertEquals(1, calls)
    }

    @Test
    fun ensurePropagatesLoaderExceptionAsIs() {
        MilkyLibraryLoader.register(loader = { throw IllegalStateException("boom") }, failure = { null })
        val error = assertFailsWith<IllegalStateException> { MilkyLibraryLoader.ensure() }
        assertEquals("boom", error.message)
    }

    @Test
    fun registerOverwritesPreviousDelegate() {
        MilkyLibraryLoader.register(loader = { false }, failure = { "旧" })
        MilkyLibraryLoader.register(loader = { true }, failure = { null })
        MilkyLibraryLoader.ensure()
        assertNull(null)
    }
}
