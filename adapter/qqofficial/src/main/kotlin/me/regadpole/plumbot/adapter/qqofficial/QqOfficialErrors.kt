// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * 官方 err_code 的处置分类。调用方只按本枚举行动，不再按 HTTP 状态或 message 文案猜。
 * 规则来自 2026-12-26 的 v1.55.1 文档快照；冲突码按总则 fail-closed（见方案 §9 R18）。
 */
internal enum class QqOfficialErrorDisposition {
    RETRY,
    REFRESH_TOKEN_RETRY,
    CLEAR_RELATION,
    PROACTIVE_USER_DISABLED,
    PROACTIVE_GROUP_DISABLED,
    PROACTIVE_QUIET_HOURS,
    AT_ALL_LIMITED,
    PASSIVE_EXPIRED,
    DUPLICATE,
    AUTH_FAILED,
    PERMANENT;

    /** 只有总则白名单允许自动退避重试；REFRESH_TOKEN_RETRY 由 OpenAPI 单独做一次性刷新。 */
    val retryable: Boolean
        get() = this == RETRY
}

internal data class QqOfficialApiError(
    val statusCode: Int,
    val code: Int?,
    val message: String,
    val disposition: QqOfficialErrorDisposition,
    val traceId: String? = null,
    val retryAfterMillis: Long? = null
) {
    val retryable: Boolean
        get() = disposition.retryable

    /** 日志统一字段（不含消息正文/凭据）。 */
    fun logSummary(attempt: Int): String =
        "httpStatus=" + statusCode + ", errCode=" + (code ?: "-") + ", traceId=" + (traceId ?: "-") +
            ", attempt=" + attempt + ", disposition=" + disposition
}

internal class QqOfficialApiException(
    val error: QqOfficialApiError,
    cause: Throwable? = null
) : RuntimeException(
    "QQ 官方 API 调用失败（HTTP " + error.statusCode +
        (if (error.code != null) ", code " + error.code else "") +
        ", disposition=" + error.disposition +
        (if (error.traceId != null) ", traceId=" + error.traceId else "") + "）",
    cause
)

/** 网络层失败：没有拿到 HTTP 响应，按可重试处理，但不承诺请求未生效。 */
internal class QqOfficialTransportException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause) {
    val retryable: Boolean = true
}

internal object QqOfficialErrorClassifier {

    private val CLEAR_RELATION_CODES = setOf(40011028, 40054004, 40034101, 40011036)
    private val PROACTIVE_USER_DISABLED_CODES = setOf(40034102, 40054013, 40034145)
    private val PROACTIVE_GROUP_DISABLED_CODES = setOf(40034105, 40034146)
    private val AT_ALL_LIMITED_CODES = setOf(40034142, 40034143, 40034144, 40054009)
    private val PASSIVE_EXPIRED_CODES = setOf(40034005, 304103, 40034024, 40034025, 40034026, 40034027, 40034128)
    private val DUPLICATE_CODES = setOf(40054005, 40034136, 40034014)
    private val AUTH_FAILED_TOKEN_CODES = setOf(100007, 100016, 10004)

    /** 逐接口表写“请重试”但与总则冲突：v1 按总则优先，不自动重试（只记 WARN + errCode/traceId）。 */
    private val CONFLICT_NO_RETRY_CODES = setOf(40034004, 40034141, 40093001, 50095001, 40035006, 11281, 11252, 11263, 11242)

    fun classify(
        statusCode: Int,
        body: String?,
        retryAfterHeader: String? = null,
        traceHeader: String? = null,
        afterTokenRefresh: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): QqOfficialApiError {
        val json = body?.let(QqOfficialJson::parseObject)
        val rawCode = json?.let { QqOfficialJson.intOrNull(it, "code") ?: QqOfficialJson.intOrNull(it, "err_code") }
        val code = rawCode?.takeIf { it != 0 }
        val message = json?.let {
            QqOfficialJson.stringOrNull(it, "message")
                ?: QqOfficialJson.stringOrNull(it, "msg")
                ?: QqOfficialJson.stringOrNull(it, "err_msg")
        }?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultMessage(statusCode)
        val traceId = json?.let {
            QqOfficialJson.stringOrNull(it, "trace_id") ?: QqOfficialJson.stringOrNull(it, "traceId")
        }?.takeIf { it.isNotBlank() }
            ?: traceHeader?.trim()?.takeIf { it.isNotEmpty() }
        return QqOfficialApiError(
            statusCode = statusCode,
            code = code,
            message = message.take(512),
            disposition = dispositionOf(statusCode, code, afterTokenRefresh),
            traceId = traceId,
            retryAfterMillis = parseRetryAfter(retryAfterHeader, nowMillis)
        )
    }

    /**
     * QQ 部分接口会以 HTTP 200 返回业务错误。成功响应不应带非 0 的 code/err_code，
     * 因此这里把这种响应当作失败，交给调用方按 disposition 处理。
     */
    fun businessError(
        statusCode: Int,
        json: JsonObject,
        traceHeader: String? = null,
        afterTokenRefresh: Boolean = false
    ): QqOfficialApiError? {
        val rawCode = QqOfficialJson.intOrNull(json, "code")
            ?: QqOfficialJson.intOrNull(json, "err_code")
            ?: return null
        if (rawCode == 0) return null
        val message = (QqOfficialJson.stringOrNull(json, "message")
            ?: QqOfficialJson.stringOrNull(json, "msg")
            ?: QqOfficialJson.stringOrNull(json, "err_msg"))
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultMessage(statusCode)
        return QqOfficialApiError(
            statusCode = statusCode,
            code = rawCode,
            message = message.take(512),
            disposition = dispositionOf(statusCode, rawCode, afterTokenRefresh),
            traceId = (QqOfficialJson.stringOrNull(json, "trace_id")
                ?: QqOfficialJson.stringOrNull(json, "traceId"))?.takeIf { it.isNotBlank() }
                ?: traceHeader?.trim()?.takeIf { it.isNotEmpty() }
        )
    }

    /** err_code 的纯码值映射（不依赖 HTTP 状态或 message）。未知业务码一律 PERMANENT。 */
    fun dispositionOfCode(code: Int): QqOfficialErrorDisposition {
        if (code in CONFLICT_NO_RETRY_CODES) return QqOfficialErrorDisposition.PERMANENT
        if (code in 50_000_000..59_999_999) return QqOfficialErrorDisposition.RETRY
        if (code == 40011027) return QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY
        if (code in CLEAR_RELATION_CODES) return QqOfficialErrorDisposition.CLEAR_RELATION
        if (code in PROACTIVE_USER_DISABLED_CODES) return QqOfficialErrorDisposition.PROACTIVE_USER_DISABLED
        if (code in PROACTIVE_GROUP_DISABLED_CODES) return QqOfficialErrorDisposition.PROACTIVE_GROUP_DISABLED
        if (code == 40034111) return QqOfficialErrorDisposition.PROACTIVE_QUIET_HOURS
        if (code in AT_ALL_LIMITED_CODES) return QqOfficialErrorDisposition.AT_ALL_LIMITED
        if (code in PASSIVE_EXPIRED_CODES) return QqOfficialErrorDisposition.PASSIVE_EXPIRED
        if (code in DUPLICATE_CODES) return QqOfficialErrorDisposition.DUPLICATE
        if (code in AUTH_FAILED_TOKEN_CODES) return QqOfficialErrorDisposition.AUTH_FAILED
        if (code == 100001) return QqOfficialErrorDisposition.RETRY
        return QqOfficialErrorDisposition.PERMANENT
    }

    private fun dispositionOf(statusCode: Int, code: Int?, afterTokenRefresh: Boolean): QqOfficialErrorDisposition {
        if (code != null) {
            if (afterTokenRefresh && (statusCode == 401 || code == 40011027)) return QqOfficialErrorDisposition.AUTH_FAILED
            val byCode = dispositionOfCode(code)
            // HTTP 401 带任何业务码都按刷新一次处理（真实 token 错误常为 11244 等未列表码）。
            if (statusCode == 401 && byCode != QqOfficialErrorDisposition.AUTH_FAILED) {
                return if (afterTokenRefresh) QqOfficialErrorDisposition.AUTH_FAILED else QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY
            }
            return byCode
        }
        if (statusCode == 401) {
            return if (afterTokenRefresh) QqOfficialErrorDisposition.AUTH_FAILED else QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY
        }
        if (statusCode == 408 || statusCode == 429 || statusCode in 500..599) return QqOfficialErrorDisposition.RETRY
        return QqOfficialErrorDisposition.PERMANENT
    }

    private fun parseRetryAfter(raw: String?, nowMillis: Long): Long? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val seconds = trimmed.toLongOrNull()
        if (seconds != null) return (seconds * 1000L).coerceAtLeast(0L)
        return try {
            val instant = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            (instant - nowMillis).coerceAtLeast(0L)
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun defaultMessage(statusCode: Int): String = when (statusCode) {
        401 -> "鉴权失败"
        403 -> "没有权限"
        408 -> "请求超时"
        429 -> "请求过于频繁"
        in 500..599 -> "服务端错误"
        else -> "HTTP " + statusCode
    }
}
