// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.Action
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionRow
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.Field
import me.regadpole.plumbot.api.bot.ui.ImageSource
import me.regadpole.plumbot.api.bot.ui.JsonValue
import me.regadpole.plumbot.api.bot.ui.UiElement
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.api.bot.ui.UiMessage
import java.io.File
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UiValidatorTest {
    private val caps = testCapabilities()
    private val ctx = UiValidationContext(caps)

    private fun reject(message: UiMessage, context: UiValidationContext = ctx): UiValidationException =
        assertFailsWith<UiValidationException> { UiValidator.validate(message, context) }

    private fun text(t: String) = UiMessage(elements = listOf(UiElement.Text(t)))

    @Test
    fun emptyAndStyleOnlyMessagesAreRejected() {
        assertTrue(reject(UiMessage()).fields.isNotEmpty())
        assertTrue(reject(UiMessage(elements = listOf(UiElement.Divider))).fields.isNotEmpty())
        assertTrue(reject(UiMessage(fallbackText = "fallback only")).fields.isNotEmpty())
    }

    @Test
    fun titleValidationCoversBlankLengthAndControl() {
        reject(UiMessage(title = "   ", elements = listOf(UiElement.Text("x"))))
        reject(UiMessage(title = "x".repeat(101), elements = listOf(UiElement.Text("x"))))
        reject(UiMessage(title = "a\nb", elements = listOf(UiElement.Text("x"))))
        assertEquals("标题", UiValidator.validate(UiMessage(title = "标题"), ctx).title)
    }

    @Test
    fun textValidationCoversBlankLengthAndControls() {
        reject(text("   "))
        reject(text("x".repeat(2001)))
        reject(text("bad\u0000text"))
        assertTrue(UiValidator.validate(text("line1\nline2\ttab"), ctx).elements.isNotEmpty())
        val small = UiValidationContext(testCapabilities(limits = UiLimits(maxTextLength = 3)))
        assertFailsWith<UiValidationException> { UiValidator.validate(text("abcd"), small) }
    }

    @Test
    fun fieldsValidationCoversCountAndLengths() {
        reject(UiMessage(elements = listOf(UiElement.Fields(emptyList()))))
        reject(UiMessage(elements = listOf(UiElement.Fields(listOf(Field(" ", "v"))))))
        reject(UiMessage(elements = listOf(UiElement.Fields(listOf(Field("n", "v".repeat(513)))))))
        reject(UiMessage(elements = listOf(UiElement.Fields(listOf(Field("n", "v"), Field("n2", "v"))))),
            UiValidationContext(testCapabilities(limits = UiLimits(maxFields = 1))))
        assertEquals(1, UiValidator.validate(UiMessage(elements = listOf(UiElement.Fields(listOf(Field("名称", "值"))))), ctx).elements.size)
    }

    @Test
    fun actionRowShapeAndLabelValidation() {
        val good = Action.Link("按钮", "https://example.com/a")
        reject(UiMessage(actions = listOf(ActionRow(emptyList()))))
        reject(UiMessage(actions = listOf(ActionRow(List(5) { good }))))
        assertEquals(1, UiValidator.validate(UiMessage(actions = listOf(ActionRow(List(4) { good }))), ctx).actions.size)
        reject(UiMessage(actions = listOf(ActionRow(listOf(Action.Link(" ", "https://e.com"))))))
        reject(UiMessage(actions = listOf(ActionRow(listOf(Action.Link("x".repeat(33), "https://e.com"))))))
        reject(UiMessage(actions = listOf(ActionRow(listOf(Action.Link("a\u0007", "https://e.com"))))))
    }

    @Test
    fun totalActionLimitIsDeferredToPlannerNotValidation() {
        val link = Action.Link("ok", "https://example.com")
        val rows = (1..5).map { ActionRow(List(4) { link }) }
        // 20 > 默认 maxActionsPerMessage=16，但 §6.2 明确不在此处按有效总数拒绝。
        assertEquals(5, UiValidator.validate(UiMessage(actions = rows), ctx).actions.size)
    }

    @Test
    fun linkUrlSchemeHostAndUserInfoRules() {
        val bad = listOf("ftp://example.com", "javascript:alert(1)", "http:///path", "not a url", "https://user@example.com/x")
        for (url in bad) reject(UiMessage(actions = listOf(ActionRow(listOf(Action.Link("链接", url))))))
        assertTrue(UiValidator.validate(UiMessage(actions = listOf(ActionRow(listOf(Action.Link("链接", "https://example.com/a?q=1"))))), ctx).actions.isNotEmpty())
    }

    @Test
    fun localFileAndBytesImageValidation() {
        val missing = File(System.getProperty("java.io.tmpdir"), "no-such-ui-test-" + System.nanoTime())
        reject(UiMessage(elements = listOf(UiElement.Image(ImageSource.LocalFile(missing)))))
        val tmp = File.createTempFile("ui-validator-", ".png")
        try {
            tmp.writeBytes(byteArrayOf(1, 2, 3))
            UiValidator.validate(UiMessage(elements = listOf(UiElement.Image(ImageSource.LocalFile(tmp), "alt"))), ctx)
            val tiny = UiValidationContext(testCapabilities(limits = UiLimits(maxImageBytes = 1)))
            assertFailsWith<UiValidationException> { UiValidator.validate(UiMessage(elements = listOf(UiElement.Image(ImageSource.LocalFile(tmp)))), tiny) }
        } finally { tmp.delete() }
        reject(UiMessage(elements = listOf(UiElement.Image(ImageSource.Bytes(ByteArray(0))))))
        assertTrue(UiValidator.validate(UiMessage(elements = listOf(UiElement.Image(ImageSource.Bytes(byteArrayOf(1)), "x"))), ctx).elements.isNotEmpty())
    }

    @Test
    fun unknownRunCommandIsRejectedAndKnownCommandAccepted() {
        val id = CommandId("plug:cmd")
        reject(UiMessage(actions = listOf(ActionRow(listOf(Action.RunCommand("运行", id))))))
        val c = UiValidationContext(caps, commandExists = { it == id })
        assertTrue(UiValidator.validate(UiMessage(actions = listOf(ActionRow(listOf(Action.RunCommand("运行", id))))), c).actions.isNotEmpty())
    }

    @Test
    fun submitRequiresRegisteredActionAndRequesterOnlyNeedsRequester() {
        val id = ActionId("act")
        val row = listOf(ActionRow(listOf(Action.Submit("提交", id))))
        reject(UiMessage(actions = row))
        val anySpec = ActionSpec(id, binding = ActionBinding.ANY_MEMBER)
        assertTrue(UiValidator.validate(UiMessage(actions = row), UiValidationContext(caps, actionSpec = { anySpec })).actions.isNotEmpty())
        val reqSpec = ActionSpec(id) // 默认 REQUESTER_ONLY
        reject(UiMessage(actions = row), UiValidationContext(caps, actionSpec = { reqSpec }))
        assertTrue(UiValidator.validate(UiMessage(actions = row), UiValidationContext(caps, requester = testRequester(), actionSpec = { reqSpec })).actions.isNotEmpty())
    }

    @Test
    fun payloadByteLimitAndDepthAreCheckedAndCopied() {
        val id = ActionId("a")
        val spec = ActionSpec(id, binding = ActionBinding.ANY_MEMBER)
        val c = UiValidationContext(testCapabilities(limits = UiLimits(maxPayloadBytes = 8)), actionSpec = { spec })
        var deep: JsonValue = JsonValue.Str("x")
        repeat(33) { deep = JsonValue.Arr(listOf(deep)) }
        reject(UiMessage(actions = listOf(ActionRow(listOf(Action.Submit("s", id, deep))))), UiValidationContext(caps, actionSpec = { spec }))
        val oversized = UiMessage(actions = listOf(ActionRow(listOf(Action.Submit("s", id, JsonValue.Str("123456789"))))))
        reject(oversized, c)
        val m = mutableMapOf<String, JsonValue>("a" to JsonValue.Str("v"))
        val accepted = UiValidator.validate(UiMessage(actions = listOf(ActionRow(listOf(Action.Submit("s", id, JsonValue.Obj(m)))))), UiValidationContext(caps, actionSpec = { spec }))
        val payload = (accepted.actions[0].actions[0] as Action.Submit).payload as JsonValue.Obj
        m["a"] = JsonValue.Str("changed")
        assertEquals(JsonValue.Str("v"), payload.fields["a"])
    }
}
