// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialErrorsTest {

    @Test
    fun everyDocumentedDispositionCodeGroupIsMapped() {
        val groups = mapOf(
            QqOfficialErrorDisposition.CLEAR_RELATION to listOf(40011028, 40054004, 40034101, 40011036),
            QqOfficialErrorDisposition.PROACTIVE_USER_DISABLED to listOf(40034102, 40054013, 40034145),
            QqOfficialErrorDisposition.PROACTIVE_GROUP_DISABLED to listOf(40034105, 40034146),
            QqOfficialErrorDisposition.PROACTIVE_QUIET_HOURS to listOf(40034111),
            QqOfficialErrorDisposition.AT_ALL_LIMITED to listOf(40034142, 40034143, 40034144, 40054009),
            QqOfficialErrorDisposition.PASSIVE_EXPIRED to listOf(40034005, 304103, 40034024, 40034025, 40034026, 40034027, 40034128),
            QqOfficialErrorDisposition.DUPLICATE to listOf(40054005, 40034136, 40034014)
        )
        for ((disposition, codes) in groups) for (code in codes) {
            assertEquals(disposition, QqOfficialErrorClassifier.dispositionOfCode(code), "code $code")
        }
        assertEquals(QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY, QqOfficialErrorClassifier.dispositionOfCode(40011027))
        for (code in listOf(100007, 100016, 10004)) assertEquals(QqOfficialErrorDisposition.AUTH_FAILED, QqOfficialErrorClassifier.dispositionOfCode(code))
        assertEquals(QqOfficialErrorDisposition.RETRY, QqOfficialErrorClassifier.dispositionOfCode(100001))
        assertEquals(QqOfficialErrorDisposition.RETRY, QqOfficialErrorClassifier.dispositionOfCode(50000000))
        assertEquals(QqOfficialErrorDisposition.RETRY, QqOfficialErrorClassifier.dispositionOfCode(59999999))
        for (code in listOf(49999999, 60000000, 90001, 11253)) assertEquals(QqOfficialErrorDisposition.PERMANENT, QqOfficialErrorClassifier.dispositionOfCode(code))
    }

    @Test
    fun conflictingRetryCodesFailClosedToPermanent() {
        val conflicts = listOf(40034004, 40034141, 40093001, 50095001, 40035006, 11281, 11252, 11263, 11242)
        for (code in conflicts) {
            val error = QqOfficialErrorClassifier.classify(200, """{"err_code":$code,"message":"请重试"}""")
            assertEquals(QqOfficialErrorDisposition.PERMANENT, error.disposition, "conflict $code")
            assertFalse(error.retryable)
        }
    }

    @Test
    fun statusFallbackOnlyRetriesTransportFaults() {
        for (status in listOf(408, 429, 500, 503)) assertEquals(QqOfficialErrorDisposition.RETRY, QqOfficialErrorClassifier.classify(status, "").disposition)
        for (status in listOf(400, 403, 404, 422)) assertEquals(QqOfficialErrorDisposition.PERMANENT, QqOfficialErrorClassifier.classify(status, "").disposition)
        assertEquals(QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY, QqOfficialErrorClassifier.classify(401, "").disposition)
        assertEquals(QqOfficialErrorDisposition.AUTH_FAILED, QqOfficialErrorClassifier.classify(401, "", afterTokenRefresh = true).disposition)
        assertTrue(QqOfficialTransportException("x").retryable)
    }

    @Test
    fun statusCodeNeverOverridesBusinessCodeDisposition() {
        assertEquals(QqOfficialErrorDisposition.PERMANENT, QqOfficialErrorClassifier.classify(503, """{"err_code":90001}""").disposition)
        assertEquals(QqOfficialErrorDisposition.RETRY, QqOfficialErrorClassifier.classify(400, """{"err_code":50000001}""").disposition)
        assertEquals(QqOfficialErrorDisposition.RETRY, QqOfficialErrorClassifier.classify(202, """{"err_code":50000001}""").disposition)
        assertEquals(QqOfficialErrorDisposition.PERMANENT, QqOfficialErrorClassifier.classify(201, """{"code":40034004}""").disposition)
        val json = json("""{"err_code":50000001,"err_msg":"x","trace_id":"body-trace"}""")
        val error = QqOfficialErrorClassifier.businessError(202, json)
        assertNotNull(error)
        assertEquals(QqOfficialErrorDisposition.RETRY, error.disposition)
        assertEquals("body-trace", error.traceId)
    }

    @Test
    fun messageTextNeverChangesDisposition() {
        assertEquals(QqOfficialErrorDisposition.RETRY, QqOfficialErrorClassifier.classify(200, """{"err_code":50000001,"message":"永久失败，请勿重试"}""").disposition)
        assertEquals(QqOfficialErrorDisposition.PERMANENT, QqOfficialErrorClassifier.classify(200, """{"err_code":40034004,"message":"请重试"}""").disposition)
    }

    @Test
    fun readsTraceFromBodyOrHeaderAndKeepsFieldShape() {
        val bodyTrace = QqOfficialErrorClassifier.classify(429, """{"err_code":22009,"message":"slow","traceId":"t-body"}""", traceHeader = "t-header")
        assertEquals("t-body", bodyTrace.traceId)
        assertEquals("slow", bodyTrace.message)
        val headerTrace = QqOfficialErrorClassifier.classify(429, "not json", traceHeader = "t-header")
        assertEquals("t-header", headerTrace.traceId)
        assertEquals("请求过于频繁", headerTrace.message)
        val summary = bodyTrace.logSummary(2)
        assertTrue(summary.contains("httpStatus=429") && summary.contains("errCode=22009") && summary.contains("attempt=2") && summary.contains("disposition=PERMANENT"))
    }

    @Test
    fun parsesRetryAfterSecondsAndHttpDate() {
        assertEquals(0L, QqOfficialErrorClassifier.classify(429, "", "0").retryAfterMillis)
        assertEquals(60000L, QqOfficialErrorClassifier.classify(429, "", "60").retryAfterMillis)
        val target = ZonedDateTime.of(2026, 12, 26, 12, 0, 0, 0, ZoneOffset.UTC)
        val header = DateTimeFormatter.RFC_1123_DATE_TIME.format(target)
        val parsed = QqOfficialErrorClassifier.classify(429, "", header, nowMillis = target.toInstant().toEpochMilli() - 60000)
        assertEquals(60000L, parsed.retryAfterMillis)
        assertNull(QqOfficialErrorClassifier.classify(429, "", "not-a-date").retryAfterMillis)
    }

    @Test
    fun exposesRetryableOnlyForRetryDisposition() {
        assertTrue(QqOfficialErrorClassifier.classify(200, """{"err_code":50000001}""").retryable)
        assertFalse(QqOfficialErrorClassifier.classify(200, """{"err_code":40011027}""").retryable)
        assertFalse(QqOfficialErrorClassifier.classify(200, """{"err_code":40054005}""").retryable)
    }
}
