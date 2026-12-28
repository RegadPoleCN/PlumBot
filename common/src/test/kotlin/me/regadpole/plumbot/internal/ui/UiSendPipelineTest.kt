// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.ImageSource
import me.regadpole.plumbot.api.bot.ui.UiElement
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.api.bot.ui.UiWarning
import me.regadpole.plumbot.api.bot.ui.UiWarningCode
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterSendResult
import me.regadpole.plumbot.bot.ui.spi.BotUiAdapter
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import me.regadpole.plumbot.bot.ui.spi.UiConversationHandle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UiSendPipelineTest {

    private class RecordingAdapter(
        var caps: UiCapabilities = testCapabilities(),
        var result: AdapterSendResult = AdapterSendResult(accepted = true, rawMessageId = "raw-1")
    ) : BotUiAdapter {
        var calls = 0
        var lastTarget: UiConversationHandle? = null
        var lastMessage: PlannedMessage? = null
        var failure: Throwable? = null

        override fun capabilities(target: UiConversationHandle): UiCapabilities = caps

        override suspend fun send(target: UiConversationHandle, message: PlannedMessage): AdapterSendResult {
            calls++
            lastTarget = target
            lastMessage = message
            failure?.let { throw it }
            return result
        }
    }

    private fun handle(): UiConversationHandle {
        val ref = ConversationRefImpl("bot-1", me.regadpole.plumbot.api.bot.ui.ConversationKind.GROUP, "g-1")
        return UiConversationHandle(ref, ref.kind, "g-1", "bot-1")
    }

    @Test
    fun sendUiMessage_returns_native_result_and_builds_message_ref() = runBlocking {
        val adapter = RecordingAdapter()
        val target = handle()
        val message = UiMessage(title = "Hi", elements = listOf(UiElement.Text("body")))

        val result = UiSendPipeline.sendUiMessage(adapter, target, message)

        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
        assertTrue(result.warnings.isEmpty())
        assertEquals(1, adapter.calls)
        assertSame(target, adapter.lastTarget)
        val blocks = adapter.lastMessage!!.blocks
        assertEquals(listOf<AdapterBlock>(AdapterBlock.Text("Hi", false), AdapterBlock.Text("body", false)), blocks)
        val ref = result.messageRef as MessageRefImpl
        assertEquals("raw-1", ref.rawMessageId)
        assertEquals(target.ref, ref.conversation)
        assertEquals("bot-1", ref.botInstanceId)
    }

    @Test
    fun sendUiMessage_accepts_null_raw_message_id() = runBlocking {
        val adapter = RecordingAdapter(result = AdapterSendResult(accepted = true, rawMessageId = null))
        val result = UiSendPipeline.sendUiMessage(adapter, handle(), UiMessage(elements = listOf(UiElement.Text("x"))))
        assertNull(result.messageRef)
        assertEquals(DeliveryMode.NATIVE, result.deliveryMode)
    }

    @Test
    fun sendUiMessage_merges_adapter_degraded_warning_with_planner_warnings() = runBlocking {
        val adapter = RecordingAdapter(
            caps = testCapabilities(title = false),
            result = AdapterSendResult(
                accepted = true,
                rawMessageId = null,
                deliveryMode = DeliveryMode.DEGRADED,
                warnings = listOf(UiWarning(UiWarningCode.GRANT_TTL_CLAMPED, "adapter says degraded"))
            )
        )
        val result = UiSendPipeline.sendUiMessage(
            adapter,
            handle(),
            UiMessage(title = "Hi", elements = listOf(UiElement.Text("body")))
        )
        assertEquals(DeliveryMode.DEGRADED, result.deliveryMode)
        assertTrue(result.warnings.any { it.code == UiWarningCode.TITLE_FLATTENED })
        assertTrue(result.warnings.any { it.message == "adapter says degraded" })
    }

    @Test
    fun adapter_returning_not_accepted_becomes_BotMessageSendException() = runBlocking {
        val adapter = RecordingAdapter(result = AdapterSendResult(accepted = false))
        val ex = assertFailsWith<BotMessageSendException> {
            UiSendPipeline.sendUiMessage(adapter, handle(), UiMessage(elements = listOf(UiElement.Text("x"))))
        }
        assertEquals("适配器未接受 UI 消息", ex.message)
        assertEquals(1, adapter.calls)
    }

    @Test
    fun adapter_BotMessageSendException_is_rethrown_as_same_instance() = runBlocking {
        val sentinel = BotMessageSendException("platform down")
        val adapter = RecordingAdapter().also { it.failure = sentinel }
        val ex = assertFailsWith<BotMessageSendException> {
            UiSendPipeline.sendUiMessage(adapter, handle(), UiMessage(elements = listOf(UiElement.Text("x"))))
        }
        assertSame(sentinel, ex)
    }

    @Test
    fun adapter_other_exception_is_wrapped_with_cause() = runBlocking {
        val cause = IllegalStateException("boom")
        val adapter = RecordingAdapter().also { it.failure = cause }
        val ex = assertFailsWith<BotMessageSendException> {
            UiSendPipeline.sendUiMessage(adapter, handle(), UiMessage(elements = listOf(UiElement.Text("x"))))
        }
        assertEquals("boom", ex.message)
        assertSame(cause, ex.cause)
    }

    @Test
    fun adapter_CancellationException_is_rethrown_not_wrapped() = runBlocking {
        val cancel = CancellationException("cancelled")
        val adapter = RecordingAdapter().also { it.failure = cancel }
        val ex = assertFailsWith<CancellationException> {
            UiSendPipeline.sendUiMessage(adapter, handle(), UiMessage(elements = listOf(UiElement.Text("x"))))
        }
        assertSame(cancel, ex)
    }

    @Test
    fun validation_failure_happens_before_adapter_is_called() = runBlocking {
        val adapter = RecordingAdapter()
        assertFailsWith<UiValidationException> {
            UiSendPipeline.sendUiMessage(adapter, handle(), UiMessage())
        }
        assertEquals(0, adapter.calls)
    }
    @Test
    fun image_alt_is_forwarded_to_adapter_block_and_defaults_to_null() = runBlocking {
        val adapter = RecordingAdapter()
        val message = UiMessage(elements = listOf(UiElement.Image(ImageSource.Bytes(byteArrayOf(1)), "猫")))
        UiSendPipeline.sendUiMessage(adapter, handle(), message)
        val image = adapter.lastMessage!!.blocks.filterIsInstance<AdapterBlock.Image>().single()
        assertEquals("猫", image.alt)

        val defaultAdapter = RecordingAdapter()
        UiSendPipeline.sendUiMessage(
            defaultAdapter,
            handle(),
            UiMessage(elements = listOf(UiElement.Image(ImageSource.Bytes(byteArrayOf(1)))))
        )
        assertNull(defaultAdapter.lastMessage!!.blocks.filterIsInstance<AdapterBlock.Image>().single().alt)
    }

}
