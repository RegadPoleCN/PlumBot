// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.api.bot.ui

import me.regadpole.plumbot.api.ExperimentalApi

@JvmInline
@ExperimentalApi
value class CommandId(val value: String)

@JvmInline
@ExperimentalApi
value class ActionId(val value: String)

/** :api 自带的最小 JSON 值模型；不引入 Gson / kotlinx.serialization 到 :api。 */
@ExperimentalApi
sealed interface JsonValue {
    @ExperimentalApi
    data object Null : JsonValue

    @ExperimentalApi
    data class Bool(val value: Boolean) : JsonValue

    @ExperimentalApi
    data class Num(val value: java.math.BigDecimal) : JsonValue

    @ExperimentalApi
    data class Str(val value: String) : JsonValue

    @ExperimentalApi
    data class Arr(val values: List<JsonValue>) : JsonValue

    @ExperimentalApi
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue
}

@ExperimentalApi
sealed interface ImageSource {
    @ExperimentalApi
    data class LocalFile(val file: java.io.File) : ImageSource

    @ExperimentalApi
    data class Bytes(val bytes: ByteArray) : ImageSource
}

@ExperimentalApi
data class Field(val name: String, val value: String)

@ExperimentalApi
sealed interface UiElement {
    @ExperimentalApi
    data class Text(val text: String) : UiElement

    @ExperimentalApi
    data class Fields(val fields: List<Field>) : UiElement

    @ExperimentalApi
    data class Image(val source: ImageSource, val alt: String? = null) : UiElement

    @ExperimentalApi
    data object Divider : UiElement
}

@ExperimentalApi
sealed interface Action {
    val label: String

    @ExperimentalApi
    data class Link(override val label: String, val url: String) : Action

    @ExperimentalApi
    data class RunCommand(override val label: String, val commandId: CommandId) : Action

    @ExperimentalApi
    data class Submit(override val label: String, val actionId: ActionId, val payload: JsonValue? = null) : Action
}

@ExperimentalApi
data class ActionRow(val actions: List<Action>)

@ExperimentalApi
data class UiMessage(
    val title: String? = null,
    val elements: List<UiElement> = emptyList(),
    val actions: List<ActionRow> = emptyList(),
    val fallbackText: String? = null
)
