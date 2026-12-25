// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage

/** QQ 官方消息的被动回复定位。 */
internal sealed interface QqOfficialReplyTarget {
    data object Active : QqOfficialReplyTarget

    /** 普通消息的被动回复：msg_id + 递增的 msg_seq。 */
    data class PassiveMessage(val messageId: String, val seq: Int) : QqOfficialReplyTarget

    /** 按钮交互的被动回复：event_id 使用 INTERACTION_CREATE 外层的完整事件 ID。 */
    data class PassiveEvent(val eventId: String) : QqOfficialReplyTarget
}

/**
 * 把 BotUi 的计划结果编码为 QQ Bot v2 请求体。
 *
 * 只做传输格式转换，不再做能力降级：降级由核心 UiPlanner 依据 [QqOfficialAdapter.capabilities]
 * 完成。这里若收到动作但键盘未开启，说明能力上报与计划器不一致，直接拒绝而不是静默丢按钮。
 */
internal object QqOfficialOutbound {
    private const val MSG_TYPE_TEXT = 0
    private const val MSG_TYPE_MARKDOWN = 2
    private const val ACTION_TYPE_LINK = 0
    private const val ACTION_TYPE_CALLBACK = 1
    private const val PERMISSION_EVERYONE = 2

    fun buildText(text: String, target: QqOfficialReplyTarget): JsonObject =
        JsonObject().apply {
            addProperty("msg_type", MSG_TYPE_TEXT)
            addProperty("content", text)
            applyReply(this, target)
        }

    /** 已由调用方拼好的 Markdown 内容（例如 @ 提及）；不再做转义。 */
    fun buildMarkdown(content: String, target: QqOfficialReplyTarget): JsonObject =
        JsonObject().apply {
            addProperty("msg_type", MSG_TYPE_MARKDOWN)
            add("markdown", JsonObject().apply { addProperty("content", content) })
            applyReply(this, target)
        }

    fun build(message: PlannedMessage, target: QqOfficialReplyTarget, keyboardEnabled: Boolean): JsonObject {
        val hasActions = message.actions.any { it.actions.isNotEmpty() }
        if (hasActions && !keyboardEnabled) {
            throw UiUnsupportedException("当前 QQ 适配器未开启内联键盘按钮，不能发送回调按钮", "submitButtons")
        }
        val needsMarkdown = hasActions || message.blocks.any { it is AdapterBlock.Text && it.markdown }
        val body = JsonObject()
        if (needsMarkdown) {
            val markdown = JsonObject().apply {
                addProperty("content", renderMarkdown(message).ifBlank { message.fallbackText })
            }
            body.addProperty("msg_type", MSG_TYPE_MARKDOWN)
            body.add("markdown", markdown)
        } else {
            body.addProperty("msg_type", MSG_TYPE_TEXT)
            body.addProperty("content", renderPlain(message).ifBlank { message.fallbackText })
        }
        if (hasActions) body.add("keyboard", renderKeyboard(message.actions))
        applyReply(body, target)
        return body
    }

    private fun applyReply(body: JsonObject, target: QqOfficialReplyTarget) {
        when (target) {
            QqOfficialReplyTarget.Active -> Unit
            is QqOfficialReplyTarget.PassiveMessage -> {
                body.addProperty("msg_id", target.messageId)
                body.addProperty("msg_seq", target.seq)
            }
            is QqOfficialReplyTarget.PassiveEvent -> body.addProperty("event_id", target.eventId)
        }
    }

    private fun renderPlain(message: PlannedMessage): String = buildString {
        message.blocks.forEachIndexed { index, block ->
            if (index > 0) append('\n')
            when (block) {
                is AdapterBlock.Text -> append(block.text)
                is AdapterBlock.Fields -> append(block.fields.joinToString("\n") { it.first + "：" + it.second })
                is AdapterBlock.Image -> append("[图片]")
                AdapterBlock.Divider -> append("———")
            }
        }
    }

    private fun renderMarkdown(message: PlannedMessage): String = buildString {
        message.blocks.forEachIndexed { index, block ->
            if (index > 0) append("\n\n")
            when (block) {
                is AdapterBlock.Text -> append(if (block.markdown) block.text else escapeMarkdown(block.text))
                is AdapterBlock.Fields -> append(
                    block.fields.joinToString("\n") { field ->
                        "**" + escapeMarkdown(field.first) + "**：" + escapeMarkdown(field.second)
                    }
                )
                is AdapterBlock.Image -> append("[图片]")
                AdapterBlock.Divider -> append("---")
            }
        }
    }

    private fun renderKeyboard(rows: List<AdapterActionRow>): JsonObject {
        val content = JsonObject()
        val jsonRows = JsonArray()
        rows.forEachIndexed { rowIndex, row ->
            if (row.actions.isEmpty()) return@forEachIndexed
            val jsonRow = JsonObject()
            val buttons = JsonArray()
            row.actions.forEachIndexed { buttonIndex, action ->
                buttons.add(renderButton(rowIndex, buttonIndex, action))
            }
            jsonRow.add("buttons", buttons)
            jsonRows.add(jsonRow)
        }
        content.add("rows", jsonRows)
        return JsonObject().apply { add("content", content) }
    }

    private fun renderButton(rowIndex: Int, buttonIndex: Int, action: AdapterAction): JsonObject {
        val isCallback = action is AdapterAction.Callback
        val data = when (action) {
            is AdapterAction.Link -> action.url
            is AdapterAction.Callback -> action.token
        }
        val renderData = JsonObject().apply {
            addProperty("label", action.label)
            addProperty("visited_label", action.label)
            addProperty("style", if (isCallback) 1 else 0)
        }
        val permission = JsonObject().apply { addProperty("type", PERMISSION_EVERYONE) }
        val actionJson = JsonObject().apply {
            addProperty("type", if (isCallback) ACTION_TYPE_CALLBACK else ACTION_TYPE_LINK)
            addProperty("data", data)
            add("permission", permission)
        }
        return JsonObject().apply {
            addProperty("id", "b" + rowIndex + "_" + buttonIndex)
            add("render_data", renderData)
            add("action", actionJson)
        }
    }

    private fun escapeMarkdown(text: String): String = buildString {
        for (ch in text) {
            if (ch in "\\`*_{}[]()#+-.!|>~") append('\\')
            append(ch)
        }
    }
}
