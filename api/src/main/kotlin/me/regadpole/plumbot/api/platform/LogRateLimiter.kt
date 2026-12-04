// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import me.regadpole.plumbot.api.StableApi
import java.util.concurrent.ConcurrentHashMap

/**
 * 热路径日志限流器：同一 `module|event|target` 在窗口内只放行前 [DEFAULT_FIRST_N] 条。
 *
 * 实现放在 `:api` 而不是 `:common`：`:render` 只依赖 `:api`，但同样需要 4 个按路由限流的
 * WARN-RL 点；放在 common 会让 render 反向依赖 common，形成模块环。
 */
@StableApi
object LogRateLimiter {

    /** 默认 300 秒窗口。 */
    const val DEFAULT_WINDOW_SECONDS: Long = 300L

    /** 默认每个 key、每个窗口只放行 1 条。 */
    const val DEFAULT_FIRST_N: Int = 1

    /** 默认摘要间隔与窗口一致。 */
    const val DEFAULT_SUMMARY_INTERVAL_SECONDS: Long = 300L

    @Volatile
    private var windowSeconds: Long = DEFAULT_WINDOW_SECONDS

    @Volatile
    private var firstN: Int = DEFAULT_FIRST_N

    @Volatile
    private var summaryIntervalSeconds: Long = DEFAULT_SUMMARY_INTERVAL_SECONDS

    private data class Bucket(
        val windowStartMillis: Long,
        var count: Int = 0,
        var suppressed: Int = 0
    )

    private val buckets = ConcurrentHashMap<String, Bucket>()

    /**
     * 尝试获取一次输出许可。
     *
     * @return 是否放行；[RateLimitResult.suppressed] 为**上一个窗口**被抑制的条数，
     *         调用方可在窗口边界输出一条摘要。
     */
    fun tryAcquire(key: String): RateLimitResult =
        tryAcquireAt(key, System.nanoTime() / 1_000_000L)

    /** 测试用：显式注入当前毫秒时间，避免 sleep。 */
    internal fun tryAcquireAt(key: String, nowMillis: Long): RateLimitResult {
        var allowed = false
        var previousSuppressed = 0
        val window = windowSeconds
        val first = firstN
        buckets.compute(key) { _, existing ->
            val expired = existing == null ||
                nowMillis - existing.windowStartMillis >= window * 1_000L
            val bucket = if (expired) {
                previousSuppressed = existing?.suppressed ?: 0
                Bucket(nowMillis)
            } else {
                existing!!
            }
            if (bucket.count < first) {
                bucket.count++
                allowed = true
            } else {
                bucket.suppressed++
                allowed = false
            }
            bucket
        }
        return RateLimitResult(allowed, previousSuppressed, window, summaryIntervalSeconds)
    }

    /**
     * 应用 logging.rate_limit 配置。配置值非法时回退默认值；reload 时清空窗口。
     */
    fun configure(
        windowSeconds: Long,
        firstN: Int,
        summaryIntervalSeconds: Long = windowSeconds,
    ) {
        this.windowSeconds = windowSeconds.coerceAtLeast(1L)
        this.firstN = firstN.coerceAtLeast(1)
        this.summaryIntervalSeconds = summaryIntervalSeconds.coerceAtLeast(1L)
        buckets.clear()
    }

    /** 当前窗口已抑制的条数（测试/诊断用）。 */
    fun suppressed(key: String): Int = buckets[key]?.suppressed ?: 0

    /** reload 时清空所有窗口，避免旧计数影响新配置。 */
    fun reset() {
        buckets.clear()
    }
}

/** 一次限流判定结果。 */
@StableApi
data class RateLimitResult(
    val allowed: Boolean,
    val suppressed: Int,
    val windowSeconds: Long,
    val summaryIntervalSeconds: Long = windowSeconds
)

/**
 * 按 `module|event|target` 限流后输出日志。
 *
 * 允许时输出原级别；**被抑制的条目完全不进入 `log()`** —— 既不进控制台，也不进文件 sink，
 * 否则默认 `logging.file.level: DEBUG` 下「限流」只会把控制台噪音搬进 `plumbot.log`。
 * 抑制条数只以两种方式可见：[RateLimitResult.suppressed]（诊断用）与窗口切换后第一次调用
 * 输出的那条 WARN 摘要。
 *
 * 已知取舍：窗口末尾若没有后续调用，该窗口剩余的抑制条数不会被汇总输出（不额外引入定时器）。
 */
@StableApi
fun PlatformLogger.logRateLimited(
    level: LogLevel,
    module: String,
    event: String,
    target: String,
    message: String
) {
    val key = module + "|" + event + "|" + target
    val result = LogRateLimiter.tryAcquire(key)
    if (result.suppressed > 0) {
        log(
            LogLevel.WARN,
            "[PlumBot] 日志限流：$module/$event/$target 在最近 ${result.summaryIntervalSeconds} 秒抑制了 " +
                "${result.suppressed} 条同类日志"
        )
    }
    if (result.allowed) {
        log(level, message)
    }
    // 被抑制时不输出任何条目：文件 sink 与限流必须看到同一个结论，否则日志会线性增长。
}
