// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.exception

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.PublicApi

@PublicApi
sealed class PlumBotApiException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

@PublicApi
class BotNotReadyException(message: String = "No bot instance is currently available") : PlumBotApiException(message)

@PublicApi
class BotMessageSendException(message: String, cause: Throwable? = null) : PlumBotApiException(message, cause)

@PublicApi
class AdapterRegistrationException(message: String) : PlumBotApiException(message)

@ExperimentalApi
class UiValidationException(
    message: String,
    val fields: List<String> = emptyList(),
    cause: Throwable? = null
) : PlumBotApiException(message, cause)

@ExperimentalApi
class UiUnsupportedException(
    message: String,
    val capability: String? = null,
    cause: Throwable? = null
) : PlumBotApiException(message, cause)

@ExperimentalApi
class UiInteractionClosedException(
    message: String = "交互上下文已关闭",
    cause: Throwable? = null
) : PlumBotApiException(message, cause)
