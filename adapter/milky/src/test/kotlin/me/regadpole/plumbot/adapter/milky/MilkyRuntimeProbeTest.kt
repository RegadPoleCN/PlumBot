// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * R1 回归：Ktor 版本探测必须能读出实际版本与来源 jar，并在不符/不可见时给出可读原因。
 *
 * 这里用测试 classpath 上的真实 Ktor 3.5.1 做正例，用故意写错的期望版本做负例；
 * 不 mock ClassLoader，保证探测走的是与生产一致的 protectionDomain + manifest 路径。
 */
class MilkyRuntimeProbeTest {

    private val loader = javaClass.classLoader

    @Test
    fun pinnedKtorCoreAndCioPass() {
        assertNull(MilkyRuntimeProbe.check(loader), "测试 classpath 应带 Ktor 3.5.1")
        assertNull(MilkyRuntimeProbe.checkClass("io.ktor.client.HttpClient", "3.5.1", loader))
        assertNull(MilkyRuntimeProbe.checkClass("io.ktor.client.engine.cio.CIOEngineContainer", "3.5.1", loader))
    }

    @Test
    fun versionMismatchReportsActualVersionAndSourceJar() {
        val reason = MilkyRuntimeProbe.checkClass("io.ktor.client.HttpClient", "0.0.0", loader)
        assertNotNull(reason, "期望版本不符时必须返回原因")
        assertTrue(reason.contains("io.ktor.client.HttpClient"), "实际：" + reason)
        assertTrue(reason.contains("0.0.0"), "实际：" + reason)
        assertTrue(reason.contains("3.5.1"), "实际：" + reason)
        assertTrue(reason.contains("ktor-client-core"), "实际：" + reason)
    }

    @Test
    fun describeReportsVersionAndSource() {
        val description = MilkyRuntimeProbe.describe(loader)
        assertTrue(description.contains("io.ktor.client.HttpClient=3.5.1@"), "实际：" + description)
        assertTrue(description.contains("io.ktor.client.engine.cio.CIOEngineContainer=3.5.1@"), "实际：" + description)
    }

    @Test
    fun missingClassIsReportedAsInvisible() {
        val reason = MilkyRuntimeProbe.checkClass("io.ktor.client.DoesNotExist", "3.5.1", loader)
        assertNotNull(reason)
        assertTrue(reason.contains("不可见"), "实际：" + reason)
    }
}
