// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** QQ 官方 OpenAPI / 网关的轻量 JSON 读取工具；只接受对象与基本类型。 */
internal object QqOfficialJson {

    fun parseObject(text: String): JsonObject? =
        try {
            val element = JsonParser.parseString(text)
            if (element.isJsonObject) element.asJsonObject else null
        } catch (_: RuntimeException) {
            null
        }

    fun string(element: JsonElement?): String? {
        if (element == null || element is JsonNull || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        return if (primitive.isString) primitive.asString else null
    }

    fun long(element: JsonElement?): Long? {
        if (element == null || element is JsonNull || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        return when {
            primitive.isNumber -> primitive.asLong
            primitive.isString -> primitive.asString.trim().toLongOrNull()
            else -> null
        }
    }

    fun int(element: JsonElement?): Int? = long(element)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

    fun boolean(element: JsonElement?): Boolean? {
        if (element == null || element is JsonNull || !element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        return if (primitive.isBoolean) primitive.asBoolean else null
    }

    fun stringOrNull(obj: JsonObject, name: String): String? = string(obj.get(name))

    fun booleanOrNull(obj: JsonObject, name: String): Boolean? = boolean(obj.get(name))

    fun longOrNull(obj: JsonObject, name: String): Long? = long(obj.get(name))

    fun intOrNull(obj: JsonObject, name: String): Int? = int(obj.get(name))

    fun putIfNotNull(obj: JsonObject, name: String, value: String?) {
        if (value != null) obj.addProperty(name, value)
    }
}
