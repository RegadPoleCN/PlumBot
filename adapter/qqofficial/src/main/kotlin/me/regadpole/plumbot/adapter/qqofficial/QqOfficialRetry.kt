// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * 有界指数退避 + 对称抖动。retryMaxAttempts 含首次调用（默认 3 = 首次 + 两次重试）。
 * 只重试 disposition == RETRY 的 API 错误与 QqOfficialTransportException；其它错误原样抛出。
 * 注入 sleep / random 以便测试完全不等待、不碰真实时间。
 */
internal class QqOfficialRetryPolicy(
    val maxAttempts: Int = QqOfficialConfig.DEFAULT_RETRY_MAX_ATTEMPTS,
    val baseDelayMs: Long = QqOfficialConfig.DEFAULT_RETRY_BASE_DELAY_MS,
    val maxDelayMs: Long = QqOfficialConfig.DEFAULT_RETRY_MAX_DELAY_MS,
    val jitterRatio: Double = QqOfficialConfig.DEFAULT_RETRY_JITTER_RATIO,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val random: () -> Double = { Random.nextDouble() }
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts 必须 >= 1" }
        require(baseDelayMs >= 0 && maxDelayMs >= baseDelayMs) { "退避参数非法" }
        require(jitterRatio in 0.0..1.0) { "jitterRatio 必须在 0..1" }
    }

    constructor(
        config: QqOfficialConfig,
        sleep: suspend (Long) -> Unit = { delay(it) },
        random: () -> Double = { Random.nextDouble() }
    ) : this(config.retryMaxAttempts, config.retryBaseDelayMs, config.retryMaxDelayMs, config.retryJitterRatio, sleep, random)

    /**
     * retryNumber 为 1 基重试序号（首次失败后要等的那次为 1）：
     * base * 2^(retryNumber-1)，受 maxDelayMs 限制，再乘 [1-jitter, 1+jitter]。
     * Retry-After 大于该退避值时直接取 Retry-After。
     */
    fun delayForRetry(retryNumber: Int, retryAfterMillis: Long? = null): Long {
        require(retryNumber >= 1) { "retryNumber 必须 >= 1" }
        val exponent = (retryNumber - 1).coerceAtMost(30)
        val capped = (baseDelayMs.toDouble() * 2.0.pow(exponent.toDouble())).coerceAtMost(maxDelayMs.toDouble())
        val factor = 1.0 + (random() * 2.0 - 1.0) * jitterRatio
        val jittered = (capped * factor).roundToLong().coerceAtLeast(0L)
        val after = (retryAfterMillis ?: 0L).coerceAtLeast(0L)
        return if (after > jittered) after else jittered
    }

    suspend fun sleepBeforeRetry(retryNumber: Int, retryAfterMillis: Long? = null) {
        sleep(delayForRetry(retryNumber, retryAfterMillis))
    }

    /** 执行 block；对可重试异常按次数退避。block 每次重试必须复用同一个已构建请求体与 seq。 */
    suspend fun <T> execute(block: suspend () -> T): T {
        var attempts = 0
        while (true) {
            attempts++
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val retryAfter = when (e) {
                    is QqOfficialApiException -> if (e.error.disposition == QqOfficialErrorDisposition.RETRY) e.error.retryAfterMillis else null
                    is QqOfficialTransportException -> null
                    else -> throw e
                }
                if (e is QqOfficialApiException && e.error.disposition != QqOfficialErrorDisposition.RETRY) throw e
                if (attempts >= maxAttempts) throw e
                sleep(delayForRetry(attempts, retryAfter))
            }
        }
    }
}
