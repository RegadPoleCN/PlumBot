// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject

/** 平台错误的可重试性分类；业务层只按此分类决定是否重试。 */
internal enum class QqOfficialErrorKind {
    AUTHENTICATION,
    PERMISSION,
    RATE_LIMITED,
    TRANSIENT,
    PERMANENT,
    UNKNOWN;

    val retryable: Boolean
        get() = this == RATE_LIMITED || this == TRANSIENT
}

internal data class QqOfficialApiError(
    val statusCode: Int,
    val code: Int?,
    val message: String,
    val kind: QqOfficialErrorKind,
    val traceId: String? = null,
    val retryAfterMillis: Long? = null
) {
    val retryable: Boolean
        get() = kind.retryable
}

internal class QqOfficialApiException(
    val error: QqOfficialApiError,
    cause: Throwable? = null
) : RuntimeException(
    "QQ 官方 API 调用失败（HTTP " + error.statusCode +
        (if (error.code != null) ", code " + error.code else "") + "）：" + error.message,
    cause
)

/** 网络层失败：没有拿到 HTTP 响应，按可重试处理，但不承诺请求未生效。 */
internal class QqOfficialTransportException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

internal object QqOfficialErrorClassifier {

    fun classify(statusCode: Int, body: String?, retryAfterHeader: String? = null): QqOfficialApiError {
        val json = body?.let(QqOfficialJson::parseObject)
        val code = json?.let { QqOfficialJson.intOrNull(it, "code") ?: QqOfficialJson.intOrNull(it, "err_code") }
        val message = json?.let {
            QqOfficialJson.stringOrNull(it, "message")
                ?: QqOfficialJson.stringOrNull(it, "msg")
                ?: QqOfficialJson.stringOrNull(it, "err_msg")
        }?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultMessage(statusCode)
        val traceId = json?.let {
            QqOfficialJson.stringOrNull(it, "trace_id") ?: QqOfficialJson.stringOrNull(it, "traceId")
        }
        return QqOfficialApiError(
            statusCode = statusCode,
            code = code,
            message = message.take(512),
            kind = kindOf(statusCode, code),
            traceId = traceId,
            retryAfterMillis = parseRetryAfter(retryAfterHeader)
        )
    }

    /**
     * QQ 部分接口会以 HTTP 200 返回业务错误。成功响应不应带非 0 的 code/err_code，
     * 因此这里把这种响应当作失败，交给调用方按 [QqOfficialApiError.retryable] 处理。
     */
    fun businessError(statusCode: Int, json: JsonObject): QqOfficialApiError? {
        val code = QqOfficialJson.intOrNull(json, "code")
            ?: QqOfficialJson.intOrNull(json, "err_code")
            ?: return null
        if (code == 0) return null
        val message = (QqOfficialJson.stringOrNull(json, "message")
            ?: QqOfficialJson.stringOrNull(json, "msg")
            ?: QqOfficialJson.stringOrNull(json, "err_msg"))
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultMessage(statusCode)
        return QqOfficialApiError(
            statusCode = statusCode,
            code = code,
            message = message.take(512),
            kind = kindOf(statusCode, code),
            traceId = QqOfficialJson.stringOrNull(json, "trace_id")
                ?: QqOfficialJson.stringOrNull(json, "traceId")
        )
    }

    private fun kindOf(statusCode: Int, code: Int?): QqOfficialErrorKind = when {
        statusCode == 401 -> QqOfficialErrorKind.AUTHENTICATION
        statusCode == 403 -> QqOfficialErrorKind.PERMISSION
        statusCode == 429 -> QqOfficialErrorKind.RATE_LIMITED
        statusCode == 408 || statusCode >= 500 -> QqOfficialErrorKind.TRANSIENT
        statusCode in 400..499 -> QqOfficialErrorKind.PERMANENT
        // 2xx 但 body 里带业务错误码时，按已知码保守分类。
        code == 11253 -> QqOfficialErrorKind.PERMISSION
        code == 22009 -> QqOfficialErrorKind.RATE_LIMITED
        code != null -> QqOfficialErrorKind.UNKNOWN
        else -> QqOfficialErrorKind.UNKNOWN
    }

    private fun parseRetryAfter(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val seconds = raw.trim().toLongOrNull()
        if (seconds != null) return (seconds * 1000L).coerceAtLeast(0L)
        return null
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
