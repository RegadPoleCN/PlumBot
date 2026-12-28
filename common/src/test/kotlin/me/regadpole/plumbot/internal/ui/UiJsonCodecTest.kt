// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.JsonValue
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class UiJsonCodecTest {
    @Test
    fun encodesEveryJsonValueKindWithCompactJson() {
        val v = JsonValue.Obj(linkedMapOf(
            "s" to JsonValue.Str("a\"b\\c\n\u0001"),
            "n" to JsonValue.Num(BigDecimal("1.50")),
            "b" to JsonValue.Bool(true),
            "z" to JsonValue.Null,
            "a" to JsonValue.Arr(listOf(JsonValue.Bool(false), JsonValue.Str("中")))
        ))
        assertEquals("{\"s\":\"a\\\"b\\\\c\\n\\u0001\",\"n\":1.50,\"b\":true,\"z\":null,\"a\":[false,\"中\"]}", UiJsonCodec.encode(v))
    }

    @Test
    fun validateAndCopyRejectsOversizePayloadAndDetachesMutableMap() {
        val mutable = linkedMapOf<String, JsonValue>("a" to JsonValue.Str("x"))
        val src = JsonValue.Obj(mutable)
        val copy = UiJsonCodec.validateAndCopy(src, 100) as JsonValue.Obj
        mutable["a"] = JsonValue.Str("changed")
        assertEquals(JsonValue.Str("x"), copy.fields["a"])
        assertNotSame(src, copy)

        assertFailsWith<UiValidationException> { UiJsonCodec.validateAndCopy(JsonValue.Str("12345"), 4) }
    }

    @Test
    fun depthLimitIsHardAt32() {
        var v: JsonValue = JsonValue.Str("leaf")
        repeat(32) { v = JsonValue.Arr(listOf(v)) }
        assertEquals(32, UiJsonCodec.depthOf(v))
        UiJsonCodec.validateAndCopy(v, 100000)
        val tooDeep = JsonValue.Arr(listOf(v))
        assertFailsWith<UiValidationException> { UiJsonCodec.validateAndCopy(tooDeep, 100000) }
    }

    @Test
    fun decodeParsesEscapesNumbersAndRejectsBadSyntax() {
        val parsed = UiJsonCodec.decodeAndValidate("{\"a\":[true,null,\"x\\n\\u4e2d\"],\"n\":-1.25e2}", 10000)
        assertEquals(JsonValue.Obj(linkedMapOf(
            "a" to JsonValue.Arr(listOf(JsonValue.Bool(true), JsonValue.Null, JsonValue.Str("x\n中"))),
            "n" to JsonValue.Num(BigDecimal("-1.25e2"))
        )), parsed)
        assertFailsWith<UiValidationException> { UiJsonCodec.decodeAndValidate("{bad}", 100) }
        assertFailsWith<UiValidationException> { UiJsonCodec.decodeAndValidate("[1,] trailing", 100) }
        assertFailsWith<UiValidationException> { UiJsonCodec.decodeAndValidate("a".repeat(1000), 10) }
    }

    @Test
    fun roundTripPreservesValue() {
        val value = JsonValue.Obj(mapOf("k" to JsonValue.Arr(listOf(JsonValue.Num(BigDecimal.ONE), JsonValue.Bool(false)))))
        assertEquals(value, UiJsonCodec.decodeAndValidate(UiJsonCodec.encode(value), 1000))
    }
}
