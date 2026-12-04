// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `platform context is assignable to platform logger`() {
        assertTrue(PlatformLogger::class.java.isAssignableFrom(PlatformContext::class.java))
    }
}
