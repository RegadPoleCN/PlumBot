// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformLoggerTest {

    private class RecordingLogger : PlatformLogger {
        val entries = mutableListOf<Pair<LogLevel, String>>()

        override fun log(level: LogLevel, message: String) {
            entries += level to message
        }
    }

    @Test
    fun `convenience methods forward to log`() {
        val logger = RecordingLogger()

        logger.debug("debug")
        logger.info("info")
        logger.warn("warn")
        logger.error("error")

        assertEquals(
            listOf(
                LogLevel.DEBUG to "debug",
                LogLevel.INFO to "info",
                LogLevel.WARN to "warn",
                LogLevel.ERROR to "error",
            ),
            logger.entries,
        )
    }

    @Test
    fun `rate limited logger drops suppressed entries instead of writing debug`() {
        LogRateLimiter.reset()
        try {
            val logger = RecordingLogger()
            val first = "adapter|send_fail|onebot:group:1"

            logger.logRateLimited(LogLevel.WARN, "adapter", "send_fail", "onebot:group:1", "boom 1")
            logger.logRateLimited(LogLevel.WARN, "adapter", "send_fail", "onebot:group:1", "boom 2")
            logger.logRateLimited(LogLevel.WARN, "adapter", "send_fail", "onebot:group:1", "boom 3")

            assertEquals(listOf(LogLevel.WARN to "boom 1"), logger.entries, "被抑制的条目不能以 DEBUG 落进文件 sink")
            assertEquals(2, LogRateLimiter.suppressed(first))
        } finally {
            LogRateLimiter.reset()
        }
    }

    @Test
    fun `rate limited logger reports suppression summary once per window`() {
        LogRateLimiter.reset()
        try {
            val logger = RecordingLogger()
            val target = "onebot:group:2"
            val key = "adapter|send_fail|" + target

            // 用显式时间戳造出「上一个窗口放行 1 条、抑制 2 条」的桶，避免 sleep 真实时间。
            assertTrue(LogRateLimiter.tryAcquireAt(key, 1_000L).allowed)
            assertFalse(LogRateLimiter.tryAcquireAt(key, 2_000L).allowed)
            assertFalse(LogRateLimiter.tryAcquireAt(key, 3_000L).allowed)

            // 真实时钟与 1_000 相差远超窗口长度，这次调用会切窗口并顺带输出上窗口摘要。
            logger.logRateLimited(LogLevel.WARN, "adapter", "send_fail", target, "boom after window")

            assertEquals(
                listOf(
                    LogLevel.WARN to "[PlumBot] 日志限流：adapter/send_fail/onebot:group:2 在最近 300 秒抑制了 2 条同类日志",
                    LogLevel.WARN to "boom after window",
                ),
                logger.entries,
            )
        } finally {
            LogRateLimiter.reset()
        }
    }

    @Test
    fun `platform context is assignable to platform logger`() {
        assertTrue(PlatformLogger::class.java.isAssignableFrom(PlatformContext::class.java))
    }
}
