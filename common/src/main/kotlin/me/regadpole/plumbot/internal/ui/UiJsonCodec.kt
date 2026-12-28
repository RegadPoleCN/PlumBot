// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.JsonValue
import java.math.BigDecimal

/**
 * Small JSON codec for [JsonValue]. It is deliberately internal and dependency free: the :api
 * model must not depend on Gson or kotlinx.serialization.
 */
internal object UiJsonCodec {
    const val MAX_DEPTH: Int = 32

    /** Deep copies [value] and enforces the payload byte and nesting limits. */
    fun validateAndCopy(value: JsonValue?, maxBytes: Int, maxDepth: Int = MAX_DEPTH): JsonValue? {
        if (value == null) return null
        val copy = copyValue(value, 1, maxDepth, java.util.IdentityHashMap())
        val size = encode(copy).toByteArray(Charsets.UTF_8).size
        if (size > maxBytes) {
            throw UiValidationException("Submit payload 超过 maxPayloadBytes（$size > $maxBytes）", listOf("payload"))
        }
        return copy
    }

    fun encode(value: JsonValue?): String = buildString { appendValue(this, value) }

    fun decodeAndValidate(text: String, maxBytes: Int, maxDepth: Int = MAX_DEPTH): JsonValue {
        if (text.toByteArray(Charsets.UTF_8).size > maxBytes) {
            throw UiValidationException("payloadJson 超过 maxPayloadBytes", listOf("payload"))
        }
        val parsed = Parser(text).parse()
        val depth = depthOf(parsed)
        if (depth > maxDepth) throw UiValidationException("payloadJson 嵌套深度超过 $maxDepth", listOf("payload"))
        return parsed
    }

    fun depthOf(value: JsonValue): Int = when (value) {
        is JsonValue.Arr -> 1 + (value.values.maxOfOrNull { depthOf(it) } ?: 0)
        is JsonValue.Obj -> 1 + (value.fields.values.maxOfOrNull { depthOf(it) } ?: 0)
        else -> 0
    }

    private fun copyValue(value: JsonValue, depth: Int, maxDepth: Int, visiting: java.util.IdentityHashMap<Any, Boolean>): JsonValue {
        return when (value) {
            JsonValue.Null -> JsonValue.Null
            is JsonValue.Bool -> JsonValue.Bool(value.value)
            is JsonValue.Num -> JsonValue.Num(value.value)
            is JsonValue.Str -> JsonValue.Str(value.value)
            is JsonValue.Arr -> {
                if (depth > maxDepth) throw UiValidationException("Submit payload 嵌套深度超过 $maxDepth", listOf("payload"))
                val marker = value.values
                if (visiting.put(marker, true) != null) throw UiValidationException("Submit payload 存在循环引用", listOf("payload"))
                try {
                    JsonValue.Arr(java.util.Collections.unmodifiableList(value.values.map { copyValue(it, depth + 1, maxDepth, visiting) }))
                } finally { visiting.remove(marker) }
            }
            is JsonValue.Obj -> {
                if (depth > maxDepth) throw UiValidationException("Submit payload 嵌套深度超过 $maxDepth", listOf("payload"))
                val marker = value.fields
                if (visiting.put(marker, true) != null) throw UiValidationException("Submit payload 存在循环引用", listOf("payload"))
                try {
                    val copy = LinkedHashMap<String, JsonValue>(value.fields.size)
                    for ((k, v) in value.fields) copy[k] = copyValue(v, depth + 1, maxDepth, visiting)
                    JsonValue.Obj(java.util.Collections.unmodifiableMap(copy))
                } finally { visiting.remove(marker) }
            }
        }
    }

    private fun appendValue(out: StringBuilder, value: JsonValue?) {
        when (value) {
            null, JsonValue.Null -> out.append("null")
            is JsonValue.Bool -> out.append(if (value.value) "true" else "false")
            is JsonValue.Num -> out.append(value.value.toString())
            is JsonValue.Str -> appendString(out, value.value)
            is JsonValue.Arr -> {
                out.append('[')
                value.values.forEachIndexed { i, v -> if (i > 0) out.append(','); appendValue(out, v) }
                out.append(']')
            }
            is JsonValue.Obj -> {
                out.append('{')
                value.fields.entries.forEachIndexed { i, (k, v) ->
                    if (i > 0) out.append(',')
                    appendString(out, k); out.append(':'); appendValue(out, v)
                }
                out.append('}')
            }
        }
    }

    private fun appendString(out: StringBuilder, value: String) {
        out.append('"')
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c.code < 0x20) out.append("\\u").append(c.code.toString(16).padStart(4, '0')) else out.append(c)
            }
        }
        out.append('"')
    }

    private class Parser(private val source: String) {
        private var index = 0

        fun parse(): JsonValue {
            val value = parseValue(1)
            skipWs()
            if (index != source.length) fail("JSON 末尾有多余内容")
            return value
        }

        private fun parseValue(depth: Int): JsonValue {
            skipWs()
            if (index >= source.length) fail("JSON 意外结束")
            val ch = source[index]
            if ((ch == '[' || ch == '{') && depth > MAX_DEPTH) fail("JSON 嵌套过深")
            return when (ch) {
                'n' -> { expectWord("null"); JsonValue.Null }
                't' -> { expectWord("true"); JsonValue.Bool(true) }
                'f' -> { expectWord("false"); JsonValue.Bool(false) }
                '"' -> JsonValue.Str(parseString())
                '[' -> parseArray(depth)
                '{' -> parseObject(depth)
                '-', in '0'..'9' -> JsonValue.Num(parseNumber())
                else -> fail("JSON 非法字符 '${source[index]}'")
            }
        }

        private fun parseArray(depth: Int): JsonValue.Arr {
            index++
            val out = ArrayList<JsonValue>()
            skipWs()
            if (peek() == ']') { index++; return JsonValue.Arr(out) }
            while (true) {
                out.add(parseValue(depth + 1))
                skipWs()
                when (peek()) {
                    ',' -> index++
                    ']' -> { index++; return JsonValue.Arr(out) }
                    else -> fail("JSON 数组缺少逗号或右括号")
                }
            }
        }

        private fun parseObject(depth: Int): JsonValue.Obj {
            index++
            val out = LinkedHashMap<String, JsonValue>()
            skipWs()
            if (peek() == '}') { index++; return JsonValue.Obj(out) }
            while (true) {
                skipWs()
                if (peek() != '"') fail("JSON 对象键必须是字符串")
                val key = parseString()
                skipWs()
                if (peek() != ':') fail("JSON 对象缺少冒号")
                index++
                out[key] = parseValue(depth + 1)
                skipWs()
                when (peek()) {
                    ',' -> index++
                    '}' -> { index++; return JsonValue.Obj(out) }
                    else -> fail("JSON 对象缺少逗号或右括号")
                }
            }
        }

        private fun parseString(): String {
            if (peek() != '"') fail("JSON 字符串缺少引号")
            index++
            val out = StringBuilder()
            while (index < source.length) {
                val c = source[index++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (index >= source.length) fail("JSON 转义不完整")
                        when (val e = source[index++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (index + 4 > source.length) fail("JSON Unicode 转义不完整")
                                val hex = source.substring(index, index + 4)
                                val code = hex.toIntOrNull(16) ?: fail("JSON Unicode 转义非法")
                                out.append(code.toChar()); index += 4
                            }
                            else -> fail("JSON 非法转义 \\$e")
                        }
                    }
                    else -> if (c.code < 0x20) fail("JSON 字符串含控制字符") else out.append(c)
                }
            }
            fail("JSON 字符串未结束")
        }

        private fun parseNumber(): BigDecimal {
            val start = index
            if (peek() == '-') index++
            while (index < source.length && source[index].isDigit()) index++
            if (index < source.length && source[index] == '.') {
                index++
                while (index < source.length && source[index].isDigit()) index++
            }
            if (index < source.length && (source[index] == 'e' || source[index] == 'E')) {
                index++
                if (index < source.length && (source[index] == '+' || source[index] == '-')) index++
                while (index < source.length && source[index].isDigit()) index++
            }
            return try { BigDecimal(source.substring(start, index)) } catch (e: NumberFormatException) { fail("JSON 数字非法") }
        }

        private fun expectWord(word: String) {
            if (!source.startsWith(word, index)) fail("JSON 期望 $word")
            index += word.length
        }

        private fun peek(): Char = if (index < source.length) source[index] else fail("JSON 意外结束")
        private fun skipWs() { while (index < source.length && source[index].isWhitespace()) index++ }
        private fun fail(message: String): Nothing = throw UiValidationException("Submit payload 不是合法 JSON：$message", listOf("payload"))
    }
}
