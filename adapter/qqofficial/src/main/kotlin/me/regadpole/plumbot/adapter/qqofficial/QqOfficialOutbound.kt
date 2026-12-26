// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import java.net.URI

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
 * 字段、结构与数量上限逐项对齐 §4.4；构造完成后统一经过 [validateOutbound]，不发送文档
 * 未定义的字段，也不把超限交给平台去拒绝。
 */
internal object QqOfficialOutbound {
    private const val MSG_TYPE_TEXT = 0
    private const val MSG_TYPE_MARKDOWN = 2
    private const val MSG_TYPE_MEDIA = 7
    private const val ACTION_TYPE_LINK = 0
    private const val ACTION_TYPE_CALLBACK = 1
    private const val PERMISSION_EVERYONE = 2
    private const val MAX_KEYBOARD_ROWS = 5
    private const val MAX_BUTTONS_PER_ROW = 5
    private const val MAX_BUTTON_LABEL_LENGTH = 10

    const val UNSUPPORT_TIPS: String = "当前QQ版本过低，请升级QQ后使用"

    private val MEDIA_IMAGE_URL = Regex("^qqbot-media://image/v1/[^\\s()]+$")
    private val MEDIA_IMAGE_OCCURRENCE = Regex("qqbot-media://[^\\s()]+")

    /** 纯文本消息。 */
    fun buildText(text: String, target: QqOfficialReplyTarget): JsonObject {
        if (text.isBlank()) throw UiValidationException("QQ 文本消息内容不能为空", listOf("elements"))
        val body = JsonObject().apply {
            addProperty("msg_type", MSG_TYPE_TEXT)
            addProperty("content", text)
            applyReply(this, target)
        }
        validateOutbound(body)
        return body
    }

    /** 已由调用方拼好的 Markdown 内容（例如 @ 提及）；不再做转义。 */
    fun buildMarkdown(content: String, target: QqOfficialReplyTarget): JsonObject {
        if (content.isBlank()) throw UiValidationException("QQ Markdown 消息内容不能为空", listOf("elements"))
        val body = JsonObject().apply {
            addProperty("msg_type", MSG_TYPE_MARKDOWN)
            add("markdown", JsonObject().apply { addProperty("content", content) })
            applyReply(this, target)
        }
        validateOutbound(body)
        return body
    }

    /** 富媒体消息：msg_type=7 的 media.file_info 使用分片上传合并后的文件信息。 */
    fun buildMedia(fileInfo: String, target: QqOfficialReplyTarget): JsonObject {
        if (fileInfo.isBlank()) throw UiValidationException("QQ 富媒体 file_info 不能为空", listOf("media"))
        val body = JsonObject().apply {
            addProperty("msg_type", MSG_TYPE_MEDIA)
            add("media", JsonObject().apply { addProperty("file_info", fileInfo) })
            applyReply(this, target)
        }
        validateOutbound(body)
        return body
    }

    fun build(message: PlannedMessage, target: QqOfficialReplyTarget, keyboardEnabled: Boolean): JsonObject =
        build(message, target, keyboardEnabled, null)

    /**
     * @param inlineImageUrls 方向 A 命中时，与 PlannedMessage.blocks 中每个 AdapterBlock.Image
     *   一一对应的 /v2/media-images/complete 返回 URL。非 null 表示整条走 Markdown 内嵌图片。
     */
    fun build(
        message: PlannedMessage,
        target: QqOfficialReplyTarget,
        keyboardEnabled: Boolean,
        inlineImageUrls: List<String>?
    ): JsonObject {
        val hasActions = message.actions.any { it.actions.isNotEmpty() }
        if (hasActions && !keyboardEnabled) {
            throw UiUnsupportedException("当前 QQ 适配器未开启内联键盘按钮，不能发送回调按钮", "submitButtons")
        }
        val imageCount = message.blocks.count { it is AdapterBlock.Image }
        if (inlineImageUrls != null) {
            if (inlineImageUrls.size != imageCount) {
                throw UiValidationException("QQ 内嵌图片 URL 数量与图片块不一致", listOf("elements"))
            }
            inlineImageUrls.forEach(::requireMediaImageUrl)
        }
        val needsMarkdown = hasActions || message.blocks.any { it is AdapterBlock.Text && it.markdown } ||
            inlineImageUrls != null
        val body = JsonObject()
        if (needsMarkdown) {
            val content = renderMarkdown(message, inlineImageUrls).ifBlank { message.fallbackText }
            if (content.isBlank()) throw UiValidationException("QQ Markdown 消息内容不能为空", listOf("elements"))
            body.addProperty("msg_type", MSG_TYPE_MARKDOWN)
            body.add("markdown", JsonObject().apply { addProperty("content", content) })
        } else {
            val content = renderPlain(message).ifBlank { message.fallbackText }
            if (content.isBlank()) throw UiValidationException("QQ 文本消息内容不能为空", listOf("elements"))
            body.addProperty("msg_type", MSG_TYPE_TEXT)
            body.addProperty("content", content)
        }
        if (hasActions) body.add("keyboard", renderKeyboard(message.actions))
        applyReply(body, target)
        validateOutbound(body, inlineImageUrls?.toSet() ?: emptySet())
        return body
    }

    /**
     * 发送前统一校验最终的 QQ 出站 JSON。只允许 §4.4 列出的字段；allowedMediaUrls 是本次
     * 上传返回的 URL 集合，Markdown 中嵌的任何 qqbot-media URL 都必须逐字来自该集合。
     */
    fun validateOutbound(body: JsonObject, allowedMediaUrls: Set<String> = emptySet()) {
        val msgType = intValue(body.get("msg_type")) ?: fail("msg_type", "msg_type 缺失或不是数字")
        val allowedTop = when (msgType) {
            MSG_TYPE_TEXT -> setOf("msg_type", "content", "msg_id", "msg_seq", "event_id")
            MSG_TYPE_MARKDOWN -> setOf("msg_type", "markdown", "keyboard", "msg_id", "msg_seq", "event_id")
            MSG_TYPE_MEDIA -> setOf("msg_type", "media", "msg_id", "msg_seq", "event_id")
            else -> fail("msg_type", "不支持的 QQ 消息类型: $msgType")
        }
        val extraTop = body.keySet().filterNot { it in allowedTop }
        if (extraTop.isNotEmpty()) fail("payload", "QQ 出站 JSON 含不允许的字段: " + extraTop.joinToString())

        when (msgType) {
            MSG_TYPE_TEXT -> validateTextContent(body)
            MSG_TYPE_MARKDOWN -> {
                validateMarkdownContent(body.get("markdown"), allowedMediaUrls)
                body.get("keyboard")?.let { validateKeyboard(it) }
            }
            MSG_TYPE_MEDIA -> validateMediaContent(body.get("media"))
        }
        validateReplyTarget(body)
    }

    private fun validateTextContent(body: JsonObject) {
        val content = stringValue(body.get("content"))
        if (content == null || content.isBlank()) fail("elements", "QQ 文本消息内容不能为空")
    }

    private fun validateMarkdownContent(element: com.google.gson.JsonElement?, allowedMediaUrls: Set<String>) {
        if (element == null || !element.isJsonObject) fail("markdown", "markdown 必须是对象")
        val markdown = element.asJsonObject
        val extra = markdown.keySet().filterNot { it == "content" }
        if (extra.isNotEmpty()) fail("markdown", "markdown 含不允许的字段: " + extra.joinToString())
        val content = stringValue(markdown.get("content"))
        if (content == null || content.isBlank()) fail("elements", "QQ Markdown 消息内容不能为空")
        for (url in allowedMediaUrls) requireMediaImageUrl(url)
        for (match in MEDIA_IMAGE_OCCURRENCE.findAll(content)) {
            if (match.value !in allowedMediaUrls) {
                fail("markdown", "Markdown 内嵌图片 URL 不是本次上传返回的地址")
            }
        }
    }

    private fun validateMediaContent(element: com.google.gson.JsonElement?) {
        if (element == null || !element.isJsonObject) fail("media", "media 必须是对象")
        val media = element.asJsonObject
        if (media.keySet() != setOf("file_info")) fail("media", "media 只允许 file_info")
        val fileInfo = stringValue(media.get("file_info"))
        if (fileInfo == null || fileInfo.isBlank()) fail("media", "media.file_info 不能为空")
    }

    private fun validateReplyTarget(body: JsonObject) {
        val hasMessageId = body.has("msg_id")
        val hasSeq = body.has("msg_seq")
        val hasEventId = body.has("event_id")
        if (hasMessageId != hasSeq) fail("msg_seq", "msg_id 与 msg_seq 必须同时出现")
        if (hasSeq && !hasMessageId) fail("msg_id", "msg_seq 必须与 msg_id 一起出现")
        if (hasMessageId && hasEventId) fail("event_id", "msg_id 与 event_id 互斥，不能同时发送")
        if (hasMessageId) {
            val id = stringValue(body.get("msg_id"))
            if (id == null || id.isBlank()) fail("msg_id", "msg_id 不能为空")
            val seq = intValue(body.get("msg_seq"))
            if (seq == null || seq <= 0) fail("msg_seq", "msg_seq 必须是正整数")
        }
        if (hasEventId) {
            val event = stringValue(body.get("event_id"))
            if (event == null || event.isBlank()) fail("event_id", "event_id 不能为空")
        }
    }

    private fun validateKeyboard(element: com.google.gson.JsonElement) {
        if (!element.isJsonObject) fail("actions", "keyboard 必须是对象")
        val keyboard = element.asJsonObject
        if (keyboard.keySet() != setOf("content")) fail("actions", "keyboard 只允许 content")
        val content = keyboard.get("content")
        if (content == null || !content.isJsonObject) fail("actions", "keyboard.content 必须是对象")
        val contentObj = content.asJsonObject
        if (contentObj.keySet() != setOf("rows")) fail("actions", "keyboard.content 只允许 rows")
        val rows = contentObj.get("rows")
        if (rows == null || !rows.isJsonArray) fail("actions", "keyboard.content.rows 必须是数组")
        val rowArray = rows.asJsonArray
        if (rowArray.size() !in 1..MAX_KEYBOARD_ROWS) fail("actions", "键盘行数必须在 1..5 之间")
        val seenIds = HashSet<String>()
        for (rowElement in rowArray) {
            if (!rowElement.isJsonObject) fail("actions", "键盘行必须是对象")
            val row = rowElement.asJsonObject
            if (row.keySet() != setOf("buttons")) fail("actions", "键盘行只允许 buttons")
            val buttons = row.get("buttons")
            if (buttons == null || !buttons.isJsonArray) fail("actions", "buttons 必须是数组")
            val buttonArray = buttons.asJsonArray
            if (buttonArray.size() !in 1..MAX_BUTTONS_PER_ROW) fail("actions", "每行按钮数必须在 1..5 之间")
            for (buttonElement in buttonArray) validateButton(buttonElement, seenIds)
        }
    }

    private fun validateButton(element: com.google.gson.JsonElement, seenIds: MutableSet<String>) {
        if (!element.isJsonObject) fail("actions", "按钮必须是对象")
        val button = element.asJsonObject
        if (button.keySet() != setOf("id", "render_data", "action")) fail("actions", "按钮含不允许的字段")
        val id = stringValue(button.get("id"))
        if (id == null || !Regex("b\\d+_\\d+").matches(id)) fail("actions", "按钮 id 格式不正确")
        if (!seenIds.add(id)) fail("actions", "同一键盘内按钮 id 必须唯一")
        val renderData = button.get("render_data")
        if (renderData == null || !renderData.isJsonObject) fail("actions", "render_data 必须是对象")
        val rd = renderData.asJsonObject
        if (rd.keySet() != setOf("label", "visited_label", "style")) fail("actions", "render_data 含不允许的字段")
        val label = stringValue(rd.get("label"))
        if (label == null || label.isBlank()) fail("actions", "按钮 label 不能为空")
        if (label.length > MAX_BUTTON_LABEL_LENGTH) fail("actions", "按钮 label 超过 10 字符")
        val visited = stringValue(rd.get("visited_label"))
        if (visited != label) fail("actions", "visited_label 必须与 label 相同")
        val style = intValue(rd.get("style")) ?: fail("actions", "style 必须是数字")
        val action = button.get("action")
        if (action == null || !action.isJsonObject) fail("actions", "action 必须是对象")
        val ac = action.asJsonObject
        if (ac.keySet() != setOf("type", "data", "permission", "unsupport_tips")) {
            fail("actions", "action 只允许 type/data/permission/unsupport_tips")
        }
        val type = intValue(ac.get("type")) ?: fail("actions", "action.type 必须是数字")
        if (type !in setOf(ACTION_TYPE_LINK, ACTION_TYPE_CALLBACK)) fail("actions", "不支持的按钮动作类型")
        if (style != type) fail("actions", "style 与 action.type 不匹配")
        val data = stringValue(ac.get("data"))
        if (data == null || data.isBlank()) fail("actions", "按钮 action.data 不能为空")
        if (type == ACTION_TYPE_LINK && !isHttpUrl(data)) fail("actions", "链接按钮 URL 必须是 http/https")
        if (ac.get("unsupport_tips")?.let { stringValue(it) } != UNSUPPORT_TIPS) {
            fail("actions", "action.unsupport_tips 必须为固定兼容提示")
        }
        val permission = ac.get("permission")
        if (permission == null || !permission.isJsonObject) fail("actions", "permission 必须是对象")
        val perm = permission.asJsonObject
        if (perm.keySet() != setOf("type") || intValue(perm.get("type")) != PERMISSION_EVERYONE) {
            fail("actions", "permission 只允许全部用户 type=2")
        }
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

    private fun renderMarkdown(message: PlannedMessage, inlineImageUrls: List<String>?): String {
        var imageIndex = 0
        return buildString {
            message.blocks.forEachIndexed { index, block ->
                if (index > 0) append("\n\n")
                when (block) {
                    is AdapterBlock.Text -> append(if (block.markdown) block.text else escapeMarkdown(block.text))
                    is AdapterBlock.Fields -> append(
                        block.fields.joinToString("\n") { field ->
                            "**" + escapeMarkdown(field.first) + "**：" + escapeMarkdown(field.second)
                        }
                    )
                    is AdapterBlock.Image -> {
                        if (inlineImageUrls == null) append("[图片]")
                        else append(renderInlineImage(block.alt, inlineImageUrls[imageIndex++]))
                    }
                    AdapterBlock.Divider -> append("---")
                }
            }
        }
    }

    private fun renderInlineImage(alt: String?, url: String): String {
        val collapsed = (alt ?: "").replace(Regex("\\s+"), " ").trim().ifEmpty { "图片" }
        val escaped = buildString {
            for (ch in collapsed) {
                if (ch == '\\' || ch == '\u0060' || ch == '[' || ch == ']' || ch == '#') append('\\')
                append(ch)
            }
        }
        return "![$escaped]($url)"
    }

    private fun renderKeyboard(rows: List<AdapterActionRow>): JsonObject {
        val content = JsonObject()
        val jsonRows = JsonArray()
        var emittedRow = 0
        rows.forEach { row ->
            if (row.actions.isEmpty()) return@forEach
            val jsonRow = JsonObject()
            val buttons = JsonArray()
            row.actions.forEachIndexed { buttonIndex, action ->
                buttons.add(renderButton(emittedRow, buttonIndex, action))
            }
            jsonRow.add("buttons", buttons)
            jsonRows.add(jsonRow)
            emittedRow++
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
            addProperty("unsupport_tips", UNSUPPORT_TIPS)
        }
        return JsonObject().apply {
            addProperty("id", "b" + rowIndex + "_" + buttonIndex)
            add("render_data", renderData)
            add("action", actionJson)
        }
    }

    private fun requireMediaImageUrl(url: String) {
        if (!MEDIA_IMAGE_URL.matches(url)) {
            throw UiValidationException("QQ 内嵌图片 URL 必须是本次 /v2/media-images 返回的 qqbot-media:// 地址", listOf("elements"))
        }
    }

    private fun isHttpUrl(url: String): Boolean = try {
        val uri = URI(url)
        uri.isAbsolute && (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
            uri.userInfo == null && !uri.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    private fun stringValue(element: com.google.gson.JsonElement?): String? =
        if (element != null && element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else null

    private fun intValue(element: com.google.gson.JsonElement?): Int? =
        if (element != null && element.isJsonPrimitive && element.asJsonPrimitive.isNumber) {
            try { element.asInt } catch (_: Exception) { null }
        } else null

    private fun fail(field: String, message: String): Nothing = throw UiValidationException(message, listOf(field))

    private fun escapeMarkdown(text: String): String = buildString {
        for (ch in text) {
            if (ch in "\\`*_{}[]()#+-.!|>~") append('\\')
            append(ch)
        }
    }
}
