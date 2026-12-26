// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.regadpole.plumbot.bot.ui.spi.NativeCommandConstraints
import me.regadpole.plumbot.bot.ui.spi.NativeCommandProjection
import me.regadpole.plumbot.bot.ui.spi.NativeCommandSurface

/**
 * QQ 原生指令面板（/v2/panels）与单聊自定义菜单（/v2/menu）的受门控同步面。
 *
 * sync 只保存最新期望快照并在 ioScope 中异步、合并执行；失败不抛出，下一次 sync 会重试全量对账。
 * 只认 remark = plumbot:<scope> 的自有面板，绝不删除未知面板，也不在空快照时覆盖现有菜单。
 */
internal class QqOfficialNativeSurface(
    private val config: QqOfficialConfig,
    private val messages: QqOfficialMessageApi,
    private val scope: CoroutineScope,
    private val onWarning: (String) -> Unit = {},
    private val onDebug: (String) -> Unit = {}
) : NativeCommandSurface {

    override val constraints: NativeCommandConstraints = NativeCommandConstraints(
        maxNameLength = 14,
        nameRegex = ".*",
        maxDescriptionLength = 30,
        supportsArgumentsOption = false,
        argumentsOptionName = ""
    )

    private val lock = Any()
    private var latest: List<NativeCommandProjection> = emptyList()
    private var version = 0L
    private var workerRunning = false

    override fun sync(commands: List<NativeCommandProjection>) {
        synchronized(lock) {
            latest = commands.toList()
            version++
            if (workerRunning) return
            workerRunning = true
        }
        try {
            scope.launch { workerLoop() }
        } catch (t: Throwable) {
            synchronized(lock) { workerRunning = false }
            onWarning("原生指令面板同步无法启动：" + describeFailure(t))
        }
    }

    private suspend fun workerLoop() {
        while (true) {
            val (snapshot, snapshotVersion) = synchronized(lock) { latest to version }
            try {
                reconcile(snapshot)
            } catch (e: CancellationException) {
                synchronized(lock) { workerRunning = false }
                throw e
            } catch (t: Throwable) {
                onWarning("原生指令面板同步失败：" + describeFailure(t))
            }
            val rerun = synchronized(lock) {
                if (version == snapshotVersion) {
                    workerRunning = false
                    false
                } else {
                    true
                }
            }
            if (!rerun) return
        }
    }

    private suspend fun reconcile(commands: List<NativeCommandProjection>) {
        try {
            if (config.nativePanelsEnabled) {
                reconcilePanelScope("group", commands)
                reconcilePanelScope("c2c", commands)
            }
            if (config.c2cMenuEnabled) reconcileMenu(commands)
        } catch (e: QqOfficialApiException) {
            if (e.error.code == 40030013) {
                onWarning("原生指令面板同步停止：超出数量限制 errCode=40030013")
                return
            }
            throw e
        }
    }

    private suspend fun reconcilePanelScope(scope: String, commands: List<NativeCommandProjection>) {
        val items = buildPanelItems(scope, commands)
        if (items.isEmpty()) return
        val owned = findOwnedPanel(scope)
        if (owned == null) {
            val panel = JsonObject().apply {
                add("items", items.toJsonArray())
                addProperty("remark", "plumbot:" + scope)
            }
            val body = JsonObject().apply {
                addProperty("scope", scope)
                addProperty("target_type", "all")
                add("panel", panel)
            }
            messages.createPanel(body)
        } else {
            val panel = JsonObject().apply {
                add("items", items.toJsonArray())
                addProperty("remark", "plumbot:" + scope)
                owned.version?.let { addProperty("version", it) }
            }
            messages.updatePanel(owned.panelId, JsonObject().apply { add("panel", panel) })
        }
    }

    private suspend fun findOwnedPanel(scope: String): OwnedPanel? {
        val remark = "plumbot:" + scope
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        while (true) {
            val page = messages.listPanels(scope, cursor, 50) ?: return null
            val records = page.get("records")?.takeIf { it.isJsonArray }?.asJsonArray
            if (records != null) {
                for (element in records) {
                    if (!element.isJsonObject) continue
                    val record = element.asJsonObject
                    val panel = record.objectOrNull("panel") ?: continue
                    if (QqOfficialJson.stringOrNull(panel, "remark") != remark) continue
                    val panelId = QqOfficialJson.stringOrNull(record, "panel_id") ?: continue
                    val panelVersion = QqOfficialJson.intOrNull(record, "version")
                        ?: QqOfficialJson.intOrNull(panel, "version")
                    return OwnedPanel(panelId, panelVersion)
                }
            }
            if (QqOfficialJson.booleanOrNull(page, "is_end") == true) return null
            val next = QqOfficialJson.stringOrNull(page, "next_cursor")?.takeIf { it.isNotBlank() } ?: return null
            if (!seen.add(next)) return null
            cursor = next
        }
    }

    private fun buildPanelItems(scope: String, commands: List<NativeCommandProjection>): List<JsonObject> {
        val candidates = commands.filter { scope == "group" || !it.builtIn }
        val valid = ArrayList<JsonObject>()
        for (projection in candidates) {
            val insertText = projection.insertText
            if (insertText.isBlank() || insertText.any { it.isWhitespace() } || qqDisplayWidth(insertText) > 14) {
                onDebug("跳过无法在 QQ 指令面板显示的投影：commandId=" + projection.commandId.value)
                continue
            }
            val description = projection.description.trim().ifEmpty { insertText }
            valid += JsonObject().apply {
                addProperty("type", "command")
                addProperty("name", insertText)
                addProperty("desc", truncateQqDisplayWidth(description, 30))
                addProperty("only_admin", projection.adminOnly)
            }
        }
        if (valid.size > 20) {
            onWarning("QQ 指令面板超过 20 项，已跳过 " + (valid.size - 20) + " 项：scope=" + scope)
            return valid.take(20)
        }
        return valid
    }

    private suspend fun reconcileMenu(commands: List<NativeCommandProjection>) {
        val items = ArrayList<JsonObject>()
        for (projection in commands) {
            if (projection.builtIn) continue
            val insertText = projection.insertText
            if (insertText.isBlank() || insertText.any { it.isWhitespace() } || qqDisplayWidth(insertText) > 10) {
                onDebug("跳过无法在 QQ 单聊菜单显示的投影：commandId=" + projection.commandId.value)
                continue
            }
            items += JsonObject().apply {
                addProperty("name", insertText)
                addProperty("type", "send_message")
                addProperty("send_message", insertText)
            }
        }
        if (items.size > 10) {
            onWarning("QQ 单聊自定义菜单超过 10 项，已跳过 " + (items.size - 10) + " 项")
        }
        val bounded = items.take(10)
        if (bounded.isEmpty()) return
        val menu = JsonObject().apply { add("items", bounded.toJsonArray()) }
        messages.putMenu(JsonObject().apply { add("menu", menu) })
    }

    private fun List<JsonObject>.toJsonArray(): JsonArray = JsonArray().also { array -> forEach(array::add) }

    private fun JsonObject.objectOrNull(name: String): JsonObject? {
        val element = get(name) ?: return null
        return if (element.isJsonObject) element.asJsonObject else null
    }

    private fun describeFailure(t: Throwable): String = when (t) {
        is QqOfficialApiException ->
            "httpStatus=" + t.error.statusCode + ", errCode=" + (t.error.code ?: "-") +
                ", traceId=" + (t.error.traceId ?: "-")
        else -> "error=" + t.javaClass.simpleName + (t.message?.let { ": " + it.take(200) } ?: "")
    }

    private data class OwnedPanel(val panelId: String, val version: Int?)
}

/** QQ 的显示宽度：CJK/全角按 2，ASCII/其他按 1（一个 code point 计）。 */
internal fun qqDisplayWidth(text: String): Int {
    var width = 0
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        width += if (isQqWide(codePoint)) 2 else 1
        index += Character.charCount(codePoint)
    }
    return width
}

internal fun truncateQqDisplayWidth(text: String, maxWidth: Int): String {
    var width = 0
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val next = width + if (isQqWide(codePoint)) 2 else 1
        if (next > maxWidth) break
        width = next
        index += Character.charCount(codePoint)
    }
    return text.substring(0, index)
}

private fun isQqWide(codePoint: Int): Boolean =
    codePoint in 0x1100..0x115F ||
        codePoint in 0x2E80..0xA4CF ||
        codePoint in 0xAC00..0xD7A3 ||
        codePoint in 0xF900..0xFAFF ||
        codePoint in 0xFE10..0xFE19 ||
        codePoint in 0xFE30..0xFE6F ||
        codePoint in 0xFF00..0xFF60 ||
        codePoint in 0xFFE0..0xFFE6 ||
        codePoint in 0x1F300..0x1FAFF ||
        codePoint in 0x20000..0x3FFFD