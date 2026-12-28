// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.Action
import me.regadpole.plumbot.api.bot.ui.ActionRow
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.Field
import me.regadpole.plumbot.api.bot.ui.ImageSource
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiElement
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.api.bot.ui.UiWarning
import me.regadpole.plumbot.api.bot.ui.UiWarningCode

/** Lookup supplied by the command catalog: the effective (conflict-free) text trigger for a command. */
internal data class UiPlannerPolicy(
    val commandPrefix: String = "/",
    val commandTrigger: (CommandId) -> String? = { null }
)

/** The platform-neutral block set produced after capability negotiation. */
internal sealed interface PlannedBlock {
    data class Title(val text: String) : PlannedBlock
    data class Text(val text: String) : PlannedBlock
    data class Fields(val fields: List<Field>) : PlannedBlock
    data class Image(val source: ImageSource, val alt: String?) : PlannedBlock
    data object Divider : PlannedBlock
}

internal data class PlannedMessage(
    val blocks: List<PlannedBlock>,
    val actionRows: List<ActionRow>,
    val fallbackText: String,
    val warnings: List<UiWarning>,
    val deliveryMode: DeliveryMode
) {
    /** True when the pipeline must mint callback grants before calling the adapter. */
    val needsGrant: Boolean
        get() = actionRows.any { row -> row.actions.any { it is Action.Submit || it is Action.RunCommand } }
}

/**
 * Applies the §6.3 degradation matrix after [UiValidator] has accepted the message.
 *
 * Contract: never silently truncate or drop a Submit. Everything that becomes text is measured
 * against the effective maxTextLength and a violation fails before any adapter call.
 */
internal object UiPlanner {
    private const val CORE_MAX_ACTIONS_PER_MESSAGE = 16

    fun plan(message: UiMessage, capabilities: UiCapabilities, policy: UiPlannerPolicy = UiPlannerPolicy()): PlannedMessage {
        val warnings = LinkedHashMap<UiWarningCode, UiWarning>()
        fun warn(code: UiWarningCode, text: String) {
            if (code !in warnings) warnings[code] = UiWarning(code, text)
        }
        val blocks = mutableListOf<PlannedBlock>()
        val limits = capabilities.limits

        fun requireText(capability: String = "text") {
            if (!capabilities.text) throw UiUnsupportedException("该消息需要文本化兜底，但 text 能力不可用", capability)
        }

        val title = message.title
        if (title != null) {
            if (capabilities.title) {
                blocks += PlannedBlock.Title(title)
            } else {
                requireText()
                blocks += PlannedBlock.Text("【" + title + "】")
                warn(UiWarningCode.TITLE_FLATTENED, "标题已降级为文本")
            }
        }

        var seenImages = 0
        for (element in message.elements) {
            when (element) {
                is UiElement.Text -> {
                    if (!capabilities.text) throw UiUnsupportedException("消息含文本元素，但 text 能力不可用", "text")
                    blocks += PlannedBlock.Text(element.text)
                }
                is UiElement.Fields -> {
                    if (capabilities.fields) {
                        blocks += PlannedBlock.Fields(element.fields)
                    } else {
                        requireText()
                        blocks += PlannedBlock.Text(element.fields.joinToString("\n") { it.name + "：" + it.value })
                        warn(UiWarningCode.FIELDS_FLATTENED, "字段已降级为文本")
                    }
                }
                is UiElement.Image -> {
                    seenImages += 1
                    val fits = capabilities.images && seenImages <= limits.maxImagesPerMessage.coerceAtLeast(0)
                    if (fits) {
                        blocks += PlannedBlock.Image(element.source, element.alt)
                    } else {
                        requireText()
                        val alt = element.alt
                        blocks += PlannedBlock.Text(if (alt.isNullOrEmpty()) "[图片]" else "[图片：" + alt + "]")
                        warn(UiWarningCode.IMAGE_DEGRADED, "图片已降级为文本占位")
                    }
                }
                UiElement.Divider -> {
                    if (capabilities.divider) blocks += PlannedBlock.Divider
                    else warn(UiWarningCode.DIVIDER_DROPPED, "分隔线已省略")
                }
            }
        }

        val allActions = ArrayList<Action>()
        val actionOrigRow = ArrayList<Int>()
        message.actions.forEachIndexed { rowIndex, row ->
            row.actions.forEach { a -> allActions += a; actionOrigRow += rowIndex }
        }
        val hasSubmit = allActions.any { it is Action.Submit }
        val maxPerRow = minOf(4, limits.maxActionsPerRow).coerceAtLeast(0)
        val maxPerMessage = minOf(CORE_MAX_ACTIONS_PER_MESSAGE, limits.maxActionsPerMessage).coerceAtLeast(0)
        val actionCapacity = if (maxPerRow == 0) 0 else maxPerMessage

        if (hasSubmit && (!capabilities.submitButtons || actionCapacity == 0)) {
            throw UiUnsupportedException("消息含 Submit 动作，但 submitButtons 不可用或动作容量为 0", "submitButtons")
        }

        val degraded = ArrayList<String>()
        val degradedLinks = ArrayList<String>()
        val degradedCommands = ArrayList<String>()
        val retainedActions = ArrayList<Action>()
        val retainedRows = ArrayList<Int>()

        fun runCommandPrompt(id: CommandId): String {
            val trigger = policy.commandTrigger(id) ?: throw UiUnsupportedException("RunCommand 无可用文本触发，无法降级", "runCommandButtons")
            return "请发送：" + policy.commandPrefix + trigger
        }
        fun degradeLink(a: Action.Link) {
            val line = a.label + "：" + a.url
            degraded += line
            degradedLinks += line
            warn(UiWarningCode.LINK_AS_TEXT, "链接按钮已降级为文本")
        }
        fun degradeRun(a: Action.RunCommand) {
            val line = runCommandPrompt(a.commandId)
            degraded += line
            degradedCommands += line
            warn(UiWarningCode.RUN_COMMAND_AS_TEXT, "命令按钮已降级为文本")
        }

        for (i in allActions.indices) {
            val a = allActions[i]
            val keepForCapability = when (a) {
                is Action.Link -> capabilities.linkButtons && actionCapacity > 0
                is Action.RunCommand -> capabilities.runCommandButtons && actionCapacity > 0
                is Action.Submit -> true
            }
            if (keepForCapability) {
                retainedActions += a
                retainedRows += actionOrigRow[i]
            } else {
                when (a) {
                    is Action.Link -> degradeLink(a)
                    is Action.RunCommand -> degradeRun(a)
                    is Action.Submit -> error("Submit gate is handled above")
                }
            }
        }

        if (retainedActions.size > actionCapacity) {
            val survivors = ArrayList<Action>()
            val survivorRows = ArrayList<Int>()
            for (i in retainedActions.indices) {
                when (val a = retainedActions[i]) {
                    is Action.Link -> degradeLink(a)
                    is Action.RunCommand -> degradeRun(a)
                    is Action.Submit -> { survivors += a; survivorRows += retainedRows[i] }
                }
            }
            if (survivors.count { it is Action.Submit } > actionCapacity) {
                throw UiValidationException("动作总数超过 maxActionsPerMessage，Submit 不可降级/丢弃", listOf("actions"))
            }
            retainedActions.clear(); retainedActions.addAll(survivors)
            retainedRows.clear(); retainedRows.addAll(survivorRows)
        }

        val preReflowSizes = message.actions.indices.map { i -> retainedRows.count { it == i } }.filter { it > 0 }
        val reflowed = retainedActions.chunked(maxPerRow.takeIf { it > 0 } ?: 1)
        val changedLayout = reflowed.size != preReflowSizes.size || reflowed.indices.any { reflowed[it].size != preReflowSizes[it] }
        if (changedLayout) warn(UiWarningCode.ACTION_REFLOWED, "动作行已按 maxActionsPerRow 重排")

        if (degraded.isNotEmpty()) {
            blocks += PlannedBlock.Text(degraded.joinToString("\n"))
        }

        val textLength = blocks.filterIsInstance<PlannedBlock.Text>().sumOf { it.text.length }
        if (textLength > limits.maxTextLength) {
            val threshold = limits.maxTextLength
            throw UiValidationException("规划降级后文本合计 " + textLength + " 超过 maxTextLength " + threshold, listOf("elements", "actions"))
        }

        val fallback = buildFallback(message, degradedLinks, degradedCommands, policy)
        val rowObjects = reflowed.filter { it.isNotEmpty() }.map { ActionRow(it) }
        val warningList = warnings.values.toList()
        return PlannedMessage(
            blocks = blocks.toList(),
            actionRows = rowObjects,
            fallbackText = fallback,
            warnings = warningList,
            deliveryMode = if (warningList.isEmpty()) DeliveryMode.NATIVE else DeliveryMode.DEGRADED
        )
    }

    private fun buildFallback(
        message: UiMessage,
        degradedLinks: List<String>,
        degradedCommands: List<String>,
        policy: UiPlannerPolicy
    ): String {
        val override = message.fallbackText
        if (!override.isNullOrBlank()) {
            val extras = degradedLinks + degradedCommands
            return if (extras.isEmpty()) override else override + "\n" + extras.joinToString("\n")
        }

        val out = ArrayList<String>()
        message.title?.let { out += it }
        for (element in message.elements) {
            when (element) {
                is UiElement.Text -> out += element.text
                is UiElement.Fields -> element.fields.forEach { out += it.name + "：" + it.value }
                is UiElement.Image -> out += if (element.alt.isNullOrEmpty()) "[图片]" else "[图片：" + element.alt + "]"
                UiElement.Divider -> {}
            }
        }
        for (row in message.actions) for (a in row.actions) {
            when (a) {
                is Action.Link -> out += a.label + "：" + a.url
                is Action.RunCommand -> policy.commandTrigger(a.commandId)?.let { out += "请发送：" + policy.commandPrefix + it }
                is Action.Submit -> {}
            }
        }
        return out.joinToString("\n")
    }
}
