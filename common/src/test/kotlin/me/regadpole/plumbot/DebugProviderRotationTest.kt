// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot

import me.regadpole.plumbot.api.platform.LogLevel
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** debug.log 文件轮转：超 max_size_mb 后生成 .1，且总文件数不超过 max_files。 */
class DebugProviderRotationTest {

    private fun stubPlugin(): PlumBot = Proxy.newProxyInstance(
        PlumBot::class.java.classLoader,
        arrayOf<Class<*>>(PlumBot::class.java)
    ) { _, _, _ -> null } as PlumBot

    private fun setField(provider: DebugProvider, name: String, value: Any?) {
        val field = DebugProvider::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(provider, value)
    }

    @Test
    fun `writing over max size rotates files and keeps only max files`() {
        val dir = Files.createTempDirectory("plumbot-debug-rotation-test")
        try {
            val base = dir.resolve("debug.log").toFile()
            base.writeText("seed")
            val provider = DebugProvider(stubPlugin())
            setField(provider, "initialized", true)
            setField(provider, "loggerFile", base)
            setField(provider, "maxSizeBytes", 10L)
            setField(provider, "maxFiles", 3)

            provider.log(LogLevel.INFO, "a".repeat(20))
            assertTrue(File(base.path + ".1").exists(), "第一次超限应生成 .1")

            provider.log(LogLevel.INFO, "b".repeat(20))
            provider.log(LogLevel.INFO, "c".repeat(20))

            assertTrue(File(base.path + ".2").exists(), "第二次轮转应生成 .2")
            assertFalse(File(base.path + ".3").exists(), "max_files=3 时不得生成 .3")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}