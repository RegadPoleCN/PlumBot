// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.bot.ui.ConversationKind
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage

/**
 * 统一发送出口：被动租约、主动治理、重试脱敏与方向 A 都只在这里决策。
 * 构造它的适配器保证 [keyboardEnabled] 与能力快照一致。
 */
internal class QqOfficialSender(
    private val config: QqOfficialConfig,
    private val messages: QqOfficialMessageApi,
    private val passiveWindow: QqOfficialPassiveWindow,
    private val proactiveGuard: QqOfficialProactiveGuard,
    private val keyboardEnabled: Boolean = config.keyboardEnabled,
    private val mediaService: QqOfficialMediaService = QqOfficialMediaService(messages, config),
    private val markdownImages: QqOfficialMarkdownImageService = QqOfficialMarkdownImageService(messages, config),
    private val retryPolicy: QqOfficialRetryPolicy = QqOfficialRetryPolicy(config),
    private val onWarning: (String) -> Unit = {},
    private val groupMaxReplies: (String) -> Int = { QqOfficialPassiveWindow.GROUP_MAX_REPLIES }
) {

    suspend fun sendText(kind: ConversationKind, rawConversationId: String, text: String): AdapterSendResult =
        sendBodyWithReply(kind, rawConversationId, null) { target -> QqOfficialOutbound.buildText(text, target) }

    suspend fun sendMarkdown(kind: ConversationKind, rawConversationId: String, content: String): AdapterSendResult =
        sendBodyWithReply(kind, rawConversationId, null) { target -> QqOfficialOutbound.buildMarkdown(content, target) }

    suspend fun sendPlanned(kind: ConversationKind, rawConversationId: String, message: PlannedMessage): AdapterSendResult {
        ensureSupportedKind(kind)
        // Validate the cheapest, reply-independent projection before any upload or lease.
        QqOfficialOutbound.build(message, QqOfficialReplyTarget.Active, keyboardEnabled)
        return if (usesDirectionA(message)) {
            sendDirectionA(kind, rawConversationId, null, message)
        } else {
            sendLegacyMessage(kind, rawConversationId, message)
        }
    }

    suspend fun sendInteraction(
        kind: ConversationKind,
        rawConversationId: String,
        eventId: String,
        message: PlannedMessage
    ): AdapterSendResult {
        ensureSupportedKind(kind)
        QqOfficialOutbound.build(message, QqOfficialReplyTarget.PassiveEvent(eventId), keyboardEnabled)
        return if (usesDirectionA(message)) {
            sendDirectionA(kind, rawConversationId, eventId, message)
        } else {
            sendLegacyMessage(kind, rawConversationId, message, eventId)
        }
    }

    suspend fun sendImage(kind: ConversationKind, rawConversationId: String, image: AdapterImage): AdapterSendResult {
        ensureSupportedKind(kind)
        val uploaded = try {
            uploadImage(kind, rawConversationId, image)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BotMessageSendException) {
            throw e
        } catch (t: Throwable) {
            // 上传阶段失败时尚未发送任何消息，必须保持“明确失败”语义，交给旧接口返回 false。
            throw BotMessageSendException("QQ 图片上传失败：" + describeFailure(t), t)
        }
        return sendBodyWithReply(kind, rawConversationId, null) { target -> QqOfficialOutbound.buildMedia(uploaded.fileInfo, target) }
    }

    private fun usesDirectionA(message: PlannedMessage): Boolean =
        config.imagesEnabled && config.markdownImagesEnabled && keyboardEnabled &&
            message.actions.any { it.actions.isNotEmpty() } && message.blocks.any { it is AdapterBlock.Image }

    private suspend fun sendDirectionA(
        kind: ConversationKind,
        rawConversationId: String,
        eventId: String?,
        message: PlannedMessage
    ): AdapterSendResult {
        val images = message.blocks.filterIsInstance<AdapterBlock.Image>()
        val references = ArrayList<QqOfficialMarkdownImageReference>(images.size)
        try {
            for (block in images) references += markdownImages.resolve(block.image, block.alt)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            for (reference in references) {
                try {
                    markdownImages.deleteQuietly(reference)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
            onWarning("[QQ] Markdown 图片素材上传失败，整条回退旧发送路径：phase=media-image-upload, " + describeFailure(t))
            return sendLegacyMessage(kind, rawConversationId, message, eventId)
        }
        val urls = references.map { it.url }
        val result = sendBodyWithReply(kind, rawConversationId, eventId) { target ->
            QqOfficialOutbound.build(message, target, keyboardEnabled, urls)
        }
        references.forEach { markdownImages.markReferenced(it) }
        return result
    }

    private suspend fun sendLegacyMessage(
        kind: ConversationKind,
        rawConversationId: String,
        message: PlannedMessage,
        eventId: String? = null
    ): AdapterSendResult {
        if (!config.imagesEnabled) {
            return sendBodyWithReply(kind, rawConversationId, eventId) { target ->
                QqOfficialOutbound.build(message, target, keyboardEnabled)
            }
        }
        val images = message.blocks.filterIsInstance<AdapterBlock.Image>()
        if (images.isEmpty()) {
            return sendBodyWithReply(kind, rawConversationId, eventId) { target ->
                QqOfficialOutbound.build(message, target, keyboardEnabled)
            }
        }
        var lastMessageId: String? = null
        for (block in images) {
            val uploaded = try {
                uploadImage(kind, rawConversationId, block.image)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                throw BotMessageSendException("QQ 图片上传失败：" + describeFailure(t), t)
            }
            val result = sendBodyWithReply(kind, rawConversationId, eventId) { target ->
                QqOfficialOutbound.buildMedia(uploaded.fileInfo, target)
            }
            lastMessageId = result.rawMessageId ?: lastMessageId
            if (result.accepted && result.rawMessageId == null) return result.copy(rawMessageId = lastMessageId)
        }
        val remainingBlocks = message.blocks.filterNot { it is AdapterBlock.Image }
        val hasTextSegment = remainingBlocks.isNotEmpty() || message.actions.any { it.actions.isNotEmpty() }
        if (!hasTextSegment) return AdapterSendResult(accepted = true, rawMessageId = lastMessageId)
        val remainder = message.copy(blocks = remainingBlocks)
        val result = sendBodyWithReply(kind, rawConversationId, eventId) { target ->
            QqOfficialOutbound.build(remainder, target, keyboardEnabled)
        }
        return if (result.rawMessageId == null && lastMessageId != null) result.copy(rawMessageId = lastMessageId) else result
    }

    private suspend fun uploadImage(kind: ConversationKind, rawConversationId: String, image: AdapterImage): QqOfficialUploadedMedia =
        when (kind) {
            ConversationKind.GROUP -> mediaService.uploadGroup(rawConversationId, image)
            ConversationKind.DIRECT -> mediaService.uploadC2C(rawConversationId, image)
            else -> throw BotMessageSendException("QQ 官方适配器不支持频道会话")
        }

    private suspend fun sendBodyWithReply(
        kind: ConversationKind,
        rawConversationId: String,
        eventId: String?,
        builder: (QqOfficialReplyTarget) -> JsonObject
    ): AdapterSendResult {
        ensureSupportedKind(kind)
        if (eventId != null) {
            val body = builder(QqOfficialReplyTarget.PassiveEvent(eventId))
            return sendWithoutLease(kind, rawConversationId, body)
        }
        val activeBody = builder(QqOfficialReplyTarget.Active)
        val lease = passiveWindow.acquire(rawConversationId, maxReplies(kind, rawConversationId))
        if (lease == null) {
            val denied = proactiveGuard.check(audienceOf(kind), rawConversationId)
            if (denied != null) throw BotMessageSendException("主动消息被本地治理拦截：" + denied.description)
            return sendWithoutLease(kind, rawConversationId, activeBody)
        }
        val passiveBody = try {
            builder(QqOfficialReplyTarget.PassiveMessage(lease.messageId, lease.seq))
        } catch (t: Throwable) {
            passiveWindow.refund(lease)
            throw t
        }
        return sendWithLease(kind, rawConversationId, lease, passiveBody, activeBody)
    }

    private suspend fun sendWithLease(
        kind: ConversationKind,
        rawConversationId: String,
        lease: PassiveLease,
        body: JsonObject,
        activeBody: JsonObject
    ): AdapterSendResult {
        try {
            val response = retryPolicy.execute { sendRequest(kind, rawConversationId, body) }
            passiveWindow.commit(lease)
            return success(response)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val disposition = (t as? QqOfficialApiException)?.error?.disposition
            if (disposition == QqOfficialErrorDisposition.DUPLICATE) {
                passiveWindow.commit(lease)
                return AdapterSendResult(accepted = true, rawMessageId = null)
            }
            if (disposition == QqOfficialErrorDisposition.PASSIVE_EXPIRED) {
                passiveWindow.drop(lease)
                val denied = proactiveGuard.check(audienceOf(kind), rawConversationId)
                if (denied != null) throw BotMessageSendException("主动消息被本地治理拦截：" + denied.description)
                return sendWithoutLease(kind, rawConversationId, activeBody)
            }
            if (isUncertainFailure(t)) {
                passiveWindow.commit(lease)
                reportUncertain(t)
                return AdapterSendResult(accepted = true, rawMessageId = null)
            }
            passiveWindow.refund(lease)
            recordDisposition(disposition, kind, rawConversationId)
            throw toSendException(t)
        }
    }

    private suspend fun sendWithoutLease(kind: ConversationKind, rawConversationId: String, body: JsonObject): AdapterSendResult {
        try {
            val response = retryPolicy.execute { sendRequest(kind, rawConversationId, body) }
            return success(response)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val disposition = (t as? QqOfficialApiException)?.error?.disposition
            if (disposition == QqOfficialErrorDisposition.DUPLICATE) {
                return AdapterSendResult(accepted = true, rawMessageId = null)
            }
            if (isUncertainFailure(t)) {
                reportUncertain(t)
                return AdapterSendResult(accepted = true, rawMessageId = null)
            }
            recordDisposition(disposition, kind, rawConversationId)
            throw toSendException(t)
        }
    }

    private suspend fun sendRequest(kind: ConversationKind, rawConversationId: String, body: JsonObject): JsonObject? =
        when (kind) {
            ConversationKind.GROUP -> messages.sendGroup(rawConversationId, body)
            ConversationKind.DIRECT -> messages.sendC2C(rawConversationId, body)
            else -> throw BotMessageSendException("QQ 官方适配器不支持频道会话")
        }

    private fun success(response: JsonObject?): AdapterSendResult =
        AdapterSendResult(accepted = true, rawMessageId = response?.let { QqOfficialJson.stringOrNull(it, "id") })

    private fun maxReplies(kind: ConversationKind, rawConversationId: String): Int =
        if (kind == ConversationKind.GROUP) groupMaxReplies(rawConversationId) else QqOfficialPassiveWindow.C2C_MAX_REPLIES

    private fun audienceOf(kind: ConversationKind): QqOfficialProactiveAudience =
        if (kind == ConversationKind.GROUP) QqOfficialProactiveAudience.GROUP else QqOfficialProactiveAudience.FRIEND

    private fun recordDisposition(disposition: QqOfficialErrorDisposition?, kind: ConversationKind, conversationId: String) {
        if (disposition != null) proactiveGuard.applyErrorDisposition(disposition, audienceOf(kind), conversationId)
    }

    private fun isUncertainFailure(t: Throwable): Boolean =
        t is QqOfficialTransportException ||
            (t is QqOfficialApiException && (t.error.disposition == QqOfficialErrorDisposition.RETRY ||
                t.error.disposition == QqOfficialErrorDisposition.REFRESH_TOKEN_RETRY))

    private fun reportUncertain(t: Throwable) {
        onWarning("[QQ] 消息发送结果不确定，按已受理处理：" + describeFailure(t))
    }

    private fun describeFailure(t: Throwable): String = when (t) {
        is QqOfficialApiException -> "disposition=" + t.error.disposition + ", errCode=" + (t.error.code ?: "-") +
            ", httpStatus=" + t.error.statusCode + ", traceId=" + (t.error.traceId ?: "-")
        is QqOfficialTransportException -> "transport=" + t.javaClass.simpleName
        else -> "error=" + t.javaClass.simpleName
    }

    private fun toSendException(t: Throwable): BotMessageSendException =
        t as? BotMessageSendException ?: BotMessageSendException("QQ 消息发送失败：" + describeFailure(t), t)

    private fun ensureSupportedKind(kind: ConversationKind) {
        if (kind == ConversationKind.CHANNEL) throw BotMessageSendException("QQ 官方适配器不支持频道会话")
    }
}
