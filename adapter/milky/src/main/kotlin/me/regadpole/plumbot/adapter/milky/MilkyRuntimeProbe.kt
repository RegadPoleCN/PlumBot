// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.internal.RuntimeLibraryVersions
import java.io.File
import java.net.URI
import java.util.jar.Attributes
import java.util.jar.JarFile

/**
 * Ktor 运行期版本探测（方案 §14 R1）。
 *
 * Milky 的依赖由 Libby 在运行期下载到插件自己的 classloader，但父优先加载意味着
 * 宿主插件可能已经带了一份 Ktor。版本不符时症状通常是建连阶段的
 * NoSuchMethodError / ClassNotFoundException，很难与业务错误区分，所以在
 * ensureMilky() 成功返回前就把实际版本和来源 jar 打出来并拒绝不匹配的组合。
 *
 * 只探测 Ktor：Saltify 的 jar 没有 Implementation-Version，无法可靠判断版本；
 * Ktor 的两个入口足够覆盖 SDK 真正依赖的兼容面。
 */
internal object MilkyRuntimeProbe {

    private const val KTOR_CLIENT_CORE = "io.ktor.client.HttpClient"
    private const val KTOR_CLIENT_CIO = "io.ktor.client.engine.cio.CIOEngineContainer"

    /** 返回 null 表示两个 Ktor 入口都存在且版本等于 [RuntimeLibraryVersions.KTOR]；否则返回可读的失败原因。 */
    fun check(classLoader: ClassLoader): String? {
        val problems = listOf(
            checkClass(KTOR_CLIENT_CORE, RuntimeLibraryVersions.KTOR, classLoader),
            checkClass(KTOR_CLIENT_CIO, RuntimeLibraryVersions.KTOR, classLoader)
        ).filterNotNull()
        return problems.takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    /** 成功路径的可读快照：两个入口的实际版本与来源 jar，用于启动日志留痕。 */
    fun describe(classLoader: ClassLoader): String = listOf(
        inspect(KTOR_CLIENT_CORE, classLoader),
        inspect(KTOR_CLIENT_CIO, classLoader)
    ).joinToString("；") { probe ->
        if (probe.failure != null) {
            probe.className + "=不可见（" + probe.failure + "）"
        } else {
            probe.className + "=" + (probe.version ?: "未知") + "@" + (probe.location ?: "未知")
        }
    }

    /** 单类探测；测试直接调用，便于构造"期望版本不符"的负例。 */
    internal fun checkClass(className: String, expectedVersion: String, classLoader: ClassLoader): String? {
        val probe = inspect(className, classLoader)
        if (probe.failure != null) return className + " 不可见（" + probe.failure + "）"
        if (probe.version == expectedVersion) return null
        return className + " 期望 " + expectedVersion +
            "，实际 " + (probe.version ?: "未知") +
            "（来源：" + (probe.location ?: "未知") + "）"
    }

    private fun inspect(className: String, classLoader: ClassLoader): ClassProbe {
        val clazz = try {
            Class.forName(className, false, classLoader)
        } catch (t: Throwable) {
            return ClassProbe(className, null, null, t.javaClass.simpleName)
        }
        val location = runCatching {
            clazz.protectionDomain?.codeSource?.location?.toURI()?.toString()
        }.getOrNull()
        return ClassProbe(className, implementationVersionOf(clazz, location), location, null)
    }

    private fun implementationVersionOf(clazz: Class<*>, location: String?): String? {
        clazz.getPackage()?.implementationVersion?.takeIf { it.isNotBlank() }?.let { return it }
        val file = location?.let { runCatching { File(URI(it)) }.getOrNull() }
        if (file != null && file.isFile) {
            runCatching {
                JarFile(file).use { jar ->
                    jar.manifest?.mainAttributes?.getValue(Attributes.Name.IMPLEMENTATION_VERSION)
                }
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return location?.let { Regex("""-([0-9][0-9A-Za-z.+-]*).jar$""").find(it)?.groupValues?.get(1) }
    }

    private data class ClassProbe(
        val className: String,
        val version: String?,
        val location: String?,
        val failure: String?
    )
}
