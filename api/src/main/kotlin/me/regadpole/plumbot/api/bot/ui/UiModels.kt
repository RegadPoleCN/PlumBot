// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.api.bot.ui

import me.regadpole.plumbot.api.ExperimentalApi

@ExperimentalApi
enum class ConversationKind { GROUP, CHANNEL, DIRECT }

/** 不透明会话引用：只能由核心构造，equals/hashCode 由核心按 bot 实例与会话标识定义。 */
@ExperimentalApi
interface ConversationRef { val kind: ConversationKind }

@ExperimentalApi
interface ActorRef

@ExperimentalApi
interface MessageRef

@ExperimentalApi
enum class DeliveryMode { NATIVE, DEGRADED }

@ExperimentalApi
enum class UiWarningCode {
    TITLE_FLATTENED,
    FIELDS_FLATTENED,
    DIVIDER_DROPPED,
    IMAGE_DEGRADED,
    LINK_AS_TEXT,
    RUN_COMMAND_AS_TEXT,
    ACTION_REFLOWED,
    GRANT_TTL_CLAMPED
}

@ExperimentalApi
data class UiWarning(val code: UiWarningCode, val message: String)

@ExperimentalApi
data class SendResult(
    val deliveryMode: DeliveryMode,
    val messageRef: MessageRef?,
    val warnings: List<UiWarning> = emptyList()
)

@ExperimentalApi
data class UiLimits(
    val maxTitleLength: Int = 100,
    val maxTextLength: Int = 2000,
    val maxFields: Int = 20,
    val maxFieldNameLength: Int = 64,
    val maxFieldValueLength: Int = 512,
    val maxImagesPerMessage: Int = 8,
    val maxImageBytes: Long = 5L * 1024 * 1024,
    val maxActionsPerRow: Int = 4,
    val maxActionsPerMessage: Int = 16,
    val maxButtonLabelLength: Int = 32,
    val maxUrlLength: Int = 2048,
    val maxPayloadBytes: Int = 8192
)

@ExperimentalApi
data class UiCapabilities(
    val title: Boolean,
    val text: Boolean,
    val fields: Boolean,
    val images: Boolean,
    val divider: Boolean,
    val linkButtons: Boolean,
    val submitButtons: Boolean,
    val runCommandButtons: Boolean,
    val limits: UiLimits,
    val edit: Boolean = false,
    val delete: Boolean = false,
    val ephemeral: Boolean = false
)
