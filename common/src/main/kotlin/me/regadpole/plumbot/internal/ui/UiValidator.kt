// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.Action
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionRow
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.ImageSource
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiElement
import me.regadpole.plumbot.api.bot.ui.UiMessage

/** Inputs the planner supplies to structural validation for one send. */
internal class UiValidationContext(
    val capabilities: UiCapabilities,
    val requester: ActorRef? = null,
    val commandExists: (CommandId) -> Boolean = { false },
    val actionSpec: (ActionId) -> ActionSpec? = { null }
)

/**
 * Checks a UiMessage against the resolved capability snapshot before planning.
 * The checks are structural only: no platform encoding, no token issuance and no I/O.
 */
internal object UiValidator {
    fun validate(message: UiMessage, context: UiValidationContext): UiMessage {
        val limits = context.capabilities.limits

        val title = message.title
        if (title != null) {
            if (title.isBlank()) invalid("title", "标题不能为空白")
            if (title.length > limits.maxTitleLength) invalid("title", "标题超过 maxTitleLength")
            if (hasForbiddenControl(title, allowLineBreaks = false)) invalid("title", "标题不能含换行或控制字符")
        }

        val elements = message.elements.mapIndexed { i, element -> validateElement(element, i, limits) }

        val rows = message.actions.mapIndexed { ri, row ->
            if (row.actions.isEmpty()) invalid("actions[$ri]", "动作行不能为空")
            // 每行最多 4 个是模型硬上限；有效 maxActionsPerRow 由 UiPlanner 重排处理。
            if (row.actions.size > 4) invalid("actions[$ri]", "动作行超过每行 4 个的模型硬上限")
            val checked = row.actions.mapIndexed { ai, action ->
                validateAction(action, "actions[$ri].actions[$ai]", context, limits)
            }
            ActionRow(checked)
        }

        val meaningful = !title.isNullOrBlank() || elements.any { it !is UiElement.Divider } || rows.any { it.actions.isNotEmpty() }
        if (!meaningful) invalid("message", "消息至少需要一个非空标题、元素或动作")

        return UiMessage(
            title = title,
            elements = elements,
            actions = rows,
            fallbackText = message.fallbackText
        )
    }

    private fun validateElement(element: UiElement, index: Int, limits: me.regadpole.plumbot.api.bot.ui.UiLimits): UiElement {
        val path = "elements[$index]"
        return when (element) {
            is UiElement.Text -> {
                if (element.text.isBlank()) invalid("$path.text", "文本不能为空白")
                if (element.text.length > limits.maxTextLength) invalid("$path.text", "文本超过 maxTextLength")
                if (hasForbiddenControl(element.text, allowLineBreaks = true)) invalid("$path.text", "文本含控制字符")
                element
            }
            is UiElement.Fields -> {
                if (element.fields.isEmpty()) invalid("$path.fields", "Fields 不能为空")
                if (element.fields.size > limits.maxFields) invalid("$path.fields", "字段数超过 maxFields")
                val fields = element.fields.mapIndexed { fi, field ->
                    if (field.name.isBlank()) invalid("$path.fields[$fi].name", "字段名不能为空白")
                    if (field.name.length > limits.maxFieldNameLength) invalid("$path.fields[$fi].name", "字段名超过 maxFieldNameLength")
                    if (hasForbiddenControl(field.name, allowLineBreaks = false)) invalid("$path.fields[$fi].name", "字段名含控制字符")
                    if (field.value.isBlank()) invalid("$path.fields[$fi].value", "字段值不能为空白")
                    if (field.value.length > limits.maxFieldValueLength) invalid("$path.fields[$fi].value", "字段值超过 maxFieldValueLength")
                    if (hasForbiddenControl(field.value, allowLineBreaks = true)) invalid("$path.fields[$fi].value", "字段值含控制字符")
                    field
                }
                UiElement.Fields(fields)
            }
            is UiElement.Image -> {
                val alt = element.alt
                if (alt != null) {
                    if (alt.length > limits.maxTextLength) invalid("$path.alt", "图片替代文字超过 maxTextLength")
                    if (hasForbiddenControl(alt, allowLineBreaks = true)) invalid("$path.alt", "图片替代文字含控制字符")
                }
                when (val source = element.source) {
                    is ImageSource.LocalFile -> {
                        if (!isReadableFile(source)) invalid("$path.image", "图片文件不存在或不可读")
                        if (source.file.length() > limits.maxImageBytes) invalid("$path.image", "图片超过 maxImageBytes")
                    }
                    is ImageSource.Bytes -> {
                        if (source.bytes.isEmpty()) invalid("$path.image", "图片字节为空")
                        if (source.bytes.size.toLong() > limits.maxImageBytes) invalid("$path.image", "图片超过 maxImageBytes")
                    }
                }
                element
            }
            UiElement.Divider -> element
        }
    }

    private fun validateAction(action: Action, path: String, context: UiValidationContext, limits: me.regadpole.plumbot.api.bot.ui.UiLimits): Action {
        validateLabel(action.label, "$path.label", limits)
        return when (action) {
            is Action.Link -> {
                if (action.url.length > limits.maxUrlLength) invalid("$path.url", "URL 超过 maxUrlLength")
                if (hasForbiddenControl(action.url, allowLineBreaks = false)) invalid("$path.url", "URL 含控制字符")
                if (!isHttpUrl(action.url)) invalid("$path.url", "URL 必须是合法的 http/https 地址")
                action
            }
            is Action.RunCommand -> {
                if (!context.commandExists(action.commandId)) invalid("$path.commandId", "RunCommand 指向未注册的命令")
                action
            }
            is Action.Submit -> {
                val spec = context.actionSpec(action.actionId) ?: invalid("$path.actionId", "Submit 指向未注册的 ActionId")
                if (spec.binding == ActionBinding.REQUESTER_ONLY && context.requester == null) invalid("$path.actionId", "REQUESTER_ONLY 动作需要 requester")
                val payload = UiJsonCodec.validateAndCopy(action.payload, limits.maxPayloadBytes)
                action.copy(payload = payload)
            }
        }
    }

    private fun validateLabel(label: String, path: String, limits: me.regadpole.plumbot.api.bot.ui.UiLimits) {
        if (label.isBlank()) invalid(path, "按钮文字不能为空白")
        if (label.length > limits.maxButtonLabelLength) invalid(path, "按钮文字超过 maxButtonLabelLength")
        if (hasForbiddenControl(label, allowLineBreaks = false)) invalid(path, "按钮文字含控制字符")
    }

    private fun isReadableFile(source: ImageSource.LocalFile): Boolean = try {
        source.file.isFile && source.file.canRead()
    } catch (_: SecurityException) {
        false
    }

    private fun isHttpUrl(url: String): Boolean = try {
        val uri = java.net.URI(url)
        uri.isAbsolute && (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && uri.userInfo == null && !uri.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    private fun hasForbiddenControl(text: String, allowLineBreaks: Boolean): Boolean = text.any { ch ->
        (ch.code < 0x20 && !(allowLineBreaks && (ch == '\n' || ch == '\t'))) || ch.code == 0x7F
    }

    private fun invalid(field: String, message: String): Nothing =
        throw UiValidationException(message, listOf(field))
}
