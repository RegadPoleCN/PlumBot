// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialErrorsTest {

    @Test
    fun classifiesHttpStatusAndReadsBusinessCode() {
        val unauthorized = QqOfficialErrorClassifier.classify(401, """{"code":100016,"message":"invalid appid"}""")
        assertEquals(QqOfficialErrorKind.AUTHENTICATION, unauthorized.kind)
        assertEquals(100016, unauthorized.code)
        assertFalse(unauthorized.retryable)

        val forbidden = QqOfficialErrorClassifier.classify(403, """{"code":11253,"message":"no permission","trace_id":"t1"}""")
        assertEquals(QqOfficialErrorKind.PERMISSION, forbidden.kind)
        assertEquals(11253, forbidden.code)
        assertEquals("t1", forbidden.traceId)

        val rate = QqOfficialErrorClassifier.classify(429, """{"message":"slow down"}""", "2")
        assertEquals(QqOfficialErrorKind.RATE_LIMITED, rate.kind)
        assertEquals(2000L, rate.retryAfterMillis)
        assertTrue(rate.retryable)

        assertTrue(QqOfficialErrorClassifier.classify(503, "").retryable)
        assertEquals(QqOfficialErrorKind.PERMANENT, QqOfficialErrorClassifier.classify(404, "").kind)
        assertEquals("没有权限", QqOfficialErrorClassifier.classify(403, "").message)
    }

    @Test
    fun classifiesBusinessCodesOnSuccessfulHttp() {
        assertEquals(
            QqOfficialErrorKind.PERMISSION,
            QqOfficialErrorClassifier.classify(200, """{"code":11253}""").kind
        )
        assertEquals(
            QqOfficialErrorKind.RATE_LIMITED,
            QqOfficialErrorClassifier.classify(200, """{"code":22009}""").kind
        )
        assertEquals(
            QqOfficialErrorKind.UNKNOWN,
            QqOfficialErrorClassifier.classify(200, """{"code":90001}""").kind
        )
        assertEquals(
            QqOfficialErrorKind.PERMANENT,
            QqOfficialErrorClassifier.classify(400, "not json").kind
        )
    }

    @Test
    fun parsesRetryAfterOnlyWhenNumeric() {
        assertNull(QqOfficialErrorClassifier.classify(429, "", "Wed, 21 Oct 2015 07:28:00 GMT").retryAfterMillis)
        assertEquals(0L, QqOfficialErrorClassifier.classify(429, "", "0").retryAfterMillis)
        assertEquals(60000L, QqOfficialErrorClassifier.classify(429, "", "60").retryAfterMillis)
    }
}
