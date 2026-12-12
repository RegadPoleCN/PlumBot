// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot

import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.task.TaskProviderImpl
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把「读取新配置 → 异步重建 Bot → 回主线程回执」串成一次可单飞的流程。
 *
 * 命令层与平台 reload 入口都只调用这里，避免各自复制线程切换与异常兜底逻辑。
 * 重载本身是异步的（适配器可能要做网络/DNS/依赖装载），但回调保证经平台调度器回到
 * 主线程，且最多执行一次。
 */
object BotReloadService {

    private val inFlight = AtomicBoolean(false)

    fun reload(
        plugin: PlumBot,
        force: Boolean = false,
        onComplete: (BotReloadResult) -> Unit,
    ) {
        val previousType = BotProvider.getBot()?.metadata?.type

        // 必须在进入异步任务前把配置实例、类型和指纹固化；否则排队期间 reload 再次
        // 加载 config，会让回执里的类型与实际执行的类型不一致。
        val (config, type) = try {
            val cfg = plugin.config
            val rawType = cfg.getString("bot", "type") ?: "onebot"
            cfg to rawType.trim().lowercase().ifBlank { "onebot" }
        } catch (t: Throwable) {
            val message = firstLine(t)
            BotProvider.recordFailure(BotFailureSource.CONFIG, "onebot", message)
            onComplete(
                BotReloadResult.Failed(
                    type = "onebot",
                    message = message,
                    previousKept = true,
                    previousType = previousType,
                ),
            )
            return
        }

        val fingerprint = try {
            BotConfigSnapshot.fingerprint(config)
        } catch (t: Throwable) {
            val message = firstLine(t)
            BotProvider.recordFailure(BotFailureSource.CONFIG, type, message)
            onComplete(
                BotReloadResult.Failed(
                    type = type,
                    message = message,
                    previousKept = true,
                    previousType = previousType,
                ),
            )
            return
        }

        if (!inFlight.compareAndSet(false, true)) {
            onComplete(
                BotReloadResult.Failed(
                    type = type,
                    message = "已有 Bot 重载任务正在进行",
                    previousKept = true,
                    previousType = previousType,
                ),
            )
            return
        }

        val completionDelivered = AtomicBoolean(false)
        val completeOnce = { outcome: BotReloadResult ->
            if (completionDelivered.compareAndSet(false, true)) {
                onComplete(outcome)
            }
        }

        val future = try {
            TaskProviderImpl.launchFuture {
                BotProvider.reloadBot(plugin.platform, type, fingerprint, force)
            }
        } catch (t: Throwable) {
            val message = firstLine(t)
            BotProvider.recordFailure(BotFailureSource.CONFIG, type, message)
            inFlight.set(false)
            completeOnce(
                BotReloadResult.Failed(
                    type = type,
                    message = message,
                    previousKept = true,
                    previousType = previousType,
                ),
            )
            return
        }

        future.whenComplete { result, throwable ->
            val outcome = result ?: run {
                val message = firstLine(throwable)
                BotProvider.recordFailure(BotFailureSource.RELOAD, type, message)
                BotReloadResult.Failed(
                    type = type,
                    message = message,
                    previousKept = true,
                    previousType = previousType,
                )
            }
            inFlight.set(false)
            runCatching {
                plugin.platform.scheduler.runSync {
                    completeOnce(outcome)
                }
            }.onFailure {
                // 调度器在「已排队但未执行」与「未排队」两种失败下都可能走到这里；
                // completeOnce 保证回调至多一次。
                completeOnce(outcome)
            }
        }
    }

    /** 只复位单飞标志；由 PlumBot 每次启动调用，热重载路径不调用。 */
    internal fun reset() {
        inFlight.set(false)
    }

    private fun firstLine(t: Throwable?): String =
        (t?.message ?: t?.javaClass?.simpleName ?: "未知错误")
            .lineSequence()
            .firstOrNull()
            ?.trim()
            ?.take(200)
            ?.ifBlank { "未知错误" }
            ?: "未知错误"
}
