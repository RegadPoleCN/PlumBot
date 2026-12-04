// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import me.regadpole.plumbot.api.StableApi
import net.kyori.adventure.text.Component
import java.nio.file.Path

@StableApi
interface PlatformContext : PlatformLogger {
    val config: PlatformConfig
    val datasource: PlatformConfig
    val dataDirectory: Path
    val scheduler: PlatformScheduler
    val playerService: PlatformPlayerService
    val platformType: PlatformType

    /** 当前运行平台所声明支持的全部特性能力集合 */
    val supportedCapabilities: Set<PlatformCapability>
        get() = emptySet()

    /**
     * 配置加载后刷新平台日志适配器的日志策略（控制台级别、模块级别、文件 sink）。
     *
     * 默认空实现让测试/第三方 PlatformContext 无需关心日志配置；真实平台适配器覆盖它，
     * 由 [me.regadpole.plumbot.PlumBot.loadConfig] 在每次配置加载后统一调用。
     */
    fun configureLogging(config: PlatformConfig) {}

    /**
     * 向全服控制台与在线玩家广播 Adventure 富文本消息
     */
    fun sendMessage(message: Component)

    fun isPluginAvailable(name: String): Boolean

    /**
     * 获取最近的 TPS 采样数组（通常为 1m, 5m, 15m）。
     * 若平台不支持 [PlatformCapability.SERVER_TPS_METRICS] 则返回 null。
     */
    fun getRecentTps(): DoubleArray? = null

    /**
     * 获取当前平均每 Tick 耗时 (MSPT, Milliseconds Per Tick)。
     * 若平台不支持或无法采样则返回 null。
     */
    fun getMspt(): Double? = null

    /**
     * 旧字符串契约：在平台控制台异步执行指令，并返回执行后的控制台文本回显内容。
     * 需受 [PlatformCapability.COMMAND_DISPATCH] 约束。
     *
     * 已由 [dispatchConsoleCommandEcho] 取代：字符串契约靠前缀文案分类结果，任一侧改
     * 文案就静默失准；新实现与调用方都应迁移到结构化的 [EchoResult]。
     */
    @Deprecated(
        "字符串契约已由 dispatchConsoleCommandEcho 的结构化结果取代",
        ReplaceWith("dispatchConsoleCommandEcho(command)")
    )
    fun dispatchConsoleCommand(command: String): java.util.concurrent.CompletableFuture<String> =
        java.util.concurrent.CompletableFuture.completedFuture("当前平台不支持指令执行回显。")

    /**
     * 在平台控制台异步执行指令，并返回结构化的执行/回显结果。
     *
     * 默认实现把旧 [dispatchConsoleCommand] 的字符串包装为 [EchoResult]，
     * 因此未迁移的平台仍可工作；具备多通道捕获能力的平台应覆盖本方法。
     */
    @Suppress("DEPRECATION")
    fun dispatchConsoleCommandEcho(command: String): java.util.concurrent.CompletableFuture<EchoResult> =
        dispatchConsoleCommand(command).thenApply { EchoResult.fromLegacyOutput(it) }

    /**
     * 远程控制台回显的诊断信息（供 `/plumbot doctor echo` 展示）。
     *
     * 默认实现说明"当前平台未提供结构化诊断"，具备多通道捕获能力的平台覆盖后
     * 应返回通道可用性、最近一次结果等**不含密码/敏感配置**的行。
     */
    fun echoDiagnostics(): List<String> =
        listOf("当前平台未提供远程控制台回显诊断（使用默认回显实现）。")

    /** 校验当前平台是否具备某个能力 */
    fun hasCapability(capability: PlatformCapability): Boolean =
        capability in supportedCapabilities
}
