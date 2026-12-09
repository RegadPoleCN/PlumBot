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
     * 桶数硬上限。key 含 `module|event|target`，`target` 可能是群号/用户号，
     * 历史上出现过的每个目标都会留下一个桶 —— 不设上限就是无界增长。
     * 4096 对应约 160 KB（桶对象 + 表项），远高于正常实例的活跃目标数。
     */
    private const val MAX_BUCKETS = 4096

    /** 上次过期清理的时间；`0` 表示尚未清理，首次调用即扫一遍。 */
    @Volatile
    private var lastSweepMillis: Long = 0L

    /**
     * 单调时钟（毫秒）。刻意不用 [System.currentTimeMillis]：系统时间被 NTP 或手工回拨时，
     * 墙钟会倒退，窗口判定 `now - windowStart >= windowMillis` 可能长时间不成立，
     * 限流会卡死在一个永不过期的窗口里；单调时钟不会倒退。
     *
     * 起点是**机器启动时刻**而非纪元，因此它的绝对值没有意义，只有差值有意义 ——
     * 测试若想跨窗口，必须注入时钟或直接调 [tryAcquireAt]，不能拿它与 `1_000L` 这类
     * 字面时间戳比较（那样在开机不足一个窗口的机器上必然失败）。
     */
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000L }

    /**
     * 尝试获取一次输出许可。
     *
     * @return 是否放行；[RateLimitResult.suppressed] 为**上一个窗口**被抑制的条数，
     *         调用方可在窗口边界输出一条摘要。
     */
    fun tryAcquire(key: String): RateLimitResult =
        tryAcquireAt(key, clock())

    /** 测试用：显式注入当前毫秒时间，避免 sleep。 */
    internal fun tryAcquireAt(key: String, nowMillis: Long): RateLimitResult {
        var allowed = false
        var previousSuppressed = 0
        val window = windowSeconds
        val first = firstN
        val windowMillis = window * 1_000L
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
        // 清理放在 compute 之后：窗口边界的第一次调用必须**先读到旧桶的 suppressed**
        // 才能输出摘要，先清理会把摘要一起删掉。
        // 按窗口节流，因为 tryAcquireAt 处在发送失败风暴的热路径上，不能每次都 O(n) 扫描
        // （沿用 CapacityGate.evictIdleLocks 的「攒到一定量再清」思路）。
        if (nowMillis - lastSweepMillis >= windowMillis) {
            lastSweepMillis = nowMillis
            sweepExpired(nowMillis, windowMillis)
        } else {
            enforceBucketCap()
        }
        return RateLimitResult(allowed, previousSuppressed, window, summaryIntervalSeconds)
    }

    /**
     * 删除本窗口已过期的桶。窗口长度即过期判据：超过一个窗口没再出现的 key，
     * 其计数与 `suppressed` 都已无意义（窗口边界本就会重置）。
     */
    private fun sweepExpired(nowMillis: Long, windowMillis: Long) {
        buckets.entries.removeIf { nowMillis - it.value.windowStartMillis >= windowMillis }
        enforceBucketCap()
    }

    /**
     * 硬上限兜底。超限直接清空而不是删最旧：删最旧要在热路径上排序，
     * 而 4096 个**活跃**桶时保留计数已无运维价值。副作用只是当前窗口的
     * `suppressed` 摘要丢失，而摘要本身就是 best-effort（见 [logRateLimited]）。
     */
    private fun enforceBucketCap() {
        if (buckets.size > MAX_BUCKETS) buckets.clear()
    }

    /** 测试/诊断用：当前保留的桶数。 */
    internal fun bucketCount(): Int = buckets.size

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
        lastSweepMillis = 0L
    }

    /** 当前窗口已抑制的条数（测试/诊断用）。 */
    fun suppressed(key: String): Int = buckets[key]?.suppressed ?: 0

    /** reload 时清空所有窗口，避免旧计数影响新配置；顺带把注入的时钟还原，避免测试间串味。 */
    fun reset() {
        buckets.clear()
        lastSweepMillis = 0L
        clock = { System.nanoTime() / 1_000_000L }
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
