// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.api.bot.ui.Action
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionRow
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.DeliveryMode
import me.regadpole.plumbot.api.bot.ui.Field
import me.regadpole.plumbot.api.bot.ui.ImageSource
import me.regadpole.plumbot.api.bot.ui.UiElement
import me.regadpole.plumbot.api.bot.ui.UiLimits
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.api.bot.ui.UiWarningCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UiPlannerTest {
    private val caps = testCapabilities()
    private val policy = UiPlannerPolicy(commandTrigger = { if (it.value == "plug:go") "go" else null })

    private fun plan(m: UiMessage, c: me.regadpole.plumbot.api.bot.ui.UiCapabilities = caps, p: UiPlannerPolicy = policy) =
        UiPlanner.plan(m, c, p)

    @Test
    fun allNativeMessageStaysNative() {
        val msg = UiMessage(
            title = "标题",
            elements = listOf(
                UiElement.Text("正文"),
                UiElement.Fields(listOf(Field("名", "值"))),
                UiElement.Image(ImageSource.Bytes(byteArrayOf(1)), "图"),
                UiElement.Divider
            ),
            actions = listOf(ActionRow(listOf(Action.Link("链接", "https://example.com"))))
        )
        val planned = plan(msg)
        assertEquals(DeliveryMode.NATIVE, planned.deliveryMode)
        assertTrue(planned.warnings.isEmpty())
        assertEquals(5, planned.blocks.size)
        assertEquals(ActionRow(listOf(Action.Link("链接", "https://example.com"))), planned.actionRows.single())
        assertFalse(planned.needsGrant)
        assertTrue(planned.blocks[0] is PlannedBlock.Title)
    }

    @Test
    fun missingTitleFlattensToTopTextBlockAndWarns() {
        val p = plan(UiMessage(title = "标题", elements = listOf(UiElement.Text("正文"))), testCapabilities(title = false))
        assertEquals(DeliveryMode.DEGRADED, p.deliveryMode)
        assertEquals(listOf(UiWarningCode.TITLE_FLATTENED), p.warnings.map { it.code })
        assertEquals(PlannedBlock.Text("【标题】"), p.blocks.first())
        assertTrue(p.blocks.any { it == PlannedBlock.Text("正文") })
    }

    @Test
    fun missingFieldsFlattenWithChineseColon() {
        val p = plan(UiMessage(elements = listOf(UiElement.Fields(listOf(Field("甲", "一"), Field("乙", "二"))))), testCapabilities(fields = false))
        assertEquals(listOf(UiWarningCode.FIELDS_FLATTENED), p.warnings.map { it.code })
        assertEquals(PlannedBlock.Text("甲：一\n乙：二"), p.blocks.single())
        assertEquals(DeliveryMode.DEGRADED, p.deliveryMode)
    }

    @Test
    fun missingImagesBecomeAltPreservingPlaceholders() {
        val p = plan(UiMessage(elements = listOf(
            UiElement.Image(ImageSource.Bytes(byteArrayOf(1)), "猫"),
            UiElement.Image(ImageSource.Bytes(byteArrayOf(2)))
        )), testCapabilities(images = false))
        assertEquals(listOf(UiWarningCode.IMAGE_DEGRADED), p.warnings.map { it.code })
        assertEquals(listOf(PlannedBlock.Text("[图片：猫]"), PlannedBlock.Text("[图片]")), p.blocks)
    }

    @Test
    fun imageCountAboveEffectiveLimitOnlyDegradesOverflow() {
        val p = plan(UiMessage(elements = listOf(
            UiElement.Image(ImageSource.Bytes(byteArrayOf(1)), "一"),
            UiElement.Image(ImageSource.Bytes(byteArrayOf(2)), "二")
        )), testCapabilities(limits = UiLimits(maxImagesPerMessage = 1)))
        assertTrue(p.blocks[0] is PlannedBlock.Image)
        assertEquals(PlannedBlock.Text("[图片：二]"), p.blocks[1])
        assertTrue(p.warnings.any { it.code == UiWarningCode.IMAGE_DEGRADED })
    }

    @Test
    fun missingDividerIsDroppedWithWarning() {
        val p = plan(UiMessage(elements = listOf(UiElement.Text("正文"), UiElement.Divider)), testCapabilities(divider = false))
        assertEquals(listOf(PlannedBlock.Text("正文")), p.blocks)
        assertEquals(listOf(UiWarningCode.DIVIDER_DROPPED), p.warnings.map { it.code })
    }

    @Test
    fun missingLinkButtonsBecomeTextAndWarningsAreUnique() {
        val m = UiMessage(actions = listOf(ActionRow(listOf(
            Action.Link("甲", "https://a.example"), Action.Link("乙", "https://b.example")
        ))))
        val p = plan(m, testCapabilities(linkButtons = false))
        assertTrue(p.actionRows.isEmpty())
        assertEquals(listOf(UiWarningCode.LINK_AS_TEXT), p.warnings.map { it.code })
        assertTrue((p.blocks.single() as PlannedBlock.Text).text.contains("甲：https://a.example"))
        assertTrue(p.fallbackText.contains("乙：https://b.example"))
    }

    @Test
    fun missingRunCommandButtonsUseEffectiveTriggerPrompt() {
        val m = UiMessage(actions = listOf(ActionRow(listOf(Action.RunCommand("执行", CommandId("plug:go"))))))
        val p = plan(m, testCapabilities(runCommandButtons = false))
        assertTrue(p.actionRows.isEmpty())
        assertEquals(listOf(UiWarningCode.RUN_COMMAND_AS_TEXT), p.warnings.map { it.code })
        assertTrue((p.blocks.single() as PlannedBlock.Text).text.contains("请发送：/go"))
        val noTrigger = assertFailsWith<UiUnsupportedException> { plan(m, testCapabilities(runCommandButtons = false), UiPlannerPolicy()) }
        assertEquals("runCommandButtons", noTrigger.capability)
    }

    @Test
    fun submitWithoutButtonsFailsEvenWithFallbackText() {
        val m = UiMessage(actions = listOf(ActionRow(listOf(Action.Submit("提交", ActionId("a"))))), fallbackText = "备用")
        val e = assertFailsWith<UiUnsupportedException> { plan(m, testCapabilities(submitButtons = false)) }
        assertEquals("submitButtons", e.capability)
        assertFailsWith<UiUnsupportedException> { plan(m, testCapabilities(limits = UiLimits(maxActionsPerRow = 0))) }
    }

    @Test
    fun rowReflowKeepsOrderAndWarnsEvenWithNoContentLoss() {
        val actions = List(3) { Action.Link("l$it", "https://e.com/$it") }
        val original = listOf(ActionRow(actions))
        val p = plan(UiMessage(actions = original), testCapabilities(limits = UiLimits(maxActionsPerRow = 2)))
        assertEquals(listOf(2, 1), p.actionRows.map { it.actions.size })
        assertEquals(actions, p.actionRows.flatMap { it.actions })
        assertTrue(p.warnings.any { it.code == UiWarningCode.ACTION_REFLOWED })
        assertEquals(DeliveryMode.DEGRADED, p.deliveryMode)
    }

    @Test
    fun totalActionOverflowDegradesLinksAndCommandsButKeepsOneSubmitWithinCapacity() {
        val link = Action.Link("链接", "https://e.com")
        val submit = Action.Submit("提交", ActionId("a"))
        val m = UiMessage(actions = listOf(ActionRow(listOf(link, submit, link))))
        val p = plan(m, testCapabilities(limits = UiLimits(maxActionsPerMessage = 2)))
        assertEquals(listOf(submit), p.actionRows.flatMap { it.actions })
        assertTrue(p.warnings.any { it.code == UiWarningCode.LINK_AS_TEXT })
        assertTrue(p.needsGrant)
    }

    @Test
    fun totalActionOverflowWithTooManySubmitsThrowsValidationException() {
        val subs = List(3) { Action.Submit("提交$it", ActionId("a$it")) }
        val e = assertFailsWith<UiValidationException> {
            plan(UiMessage(actions = listOf(ActionRow(subs))), testCapabilities(limits = UiLimits(maxActionsPerMessage = 2)))
        }
        assertTrue(e.fields.contains("actions"))
    }

    @Test
    fun textLimitAfterDegradationIsEnforcedInsteadOfSilentTruncation() {
        val c = testCapabilities(limits = UiLimits(maxTextLength = 10), fields = false)
        val m = UiMessage(elements = listOf(UiElement.Text("123456"), UiElement.Fields(listOf(Field("名名", "值值值")))))
        val e = assertFailsWith<UiValidationException> { plan(m, c) }
        assertTrue(e.fields.any { it == "elements" || it == "actions" })
    }

    @Test
    fun textFalseThrowsOnlyWhenTextFallbackIsNeeded() {
        val e = assertFailsWith<UiUnsupportedException> { plan(UiMessage(elements = listOf(UiElement.Text("x"))), testCapabilities(text = false)) }
        assertEquals("text", e.capability)
        assertFailsWith<UiUnsupportedException> { plan(UiMessage(title = "t"), testCapabilities(title = false, text = false)) }
        val nativeFields = plan(UiMessage(elements = listOf(UiElement.Fields(listOf(Field("n", "v"))))), testCapabilities(text = false))
        assertTrue(nativeFields.blocks.single() is PlannedBlock.Fields)
    }

    @Test
    fun fallbackAutoBuildsInSpecifiedOrder() {
        val m = UiMessage(
            title = "T",
            elements = listOf(UiElement.Text("正文"), UiElement.Fields(listOf(Field("名", "值"))), UiElement.Image(ImageSource.Bytes(byteArrayOf(1)), "图"), UiElement.Divider),
            actions = listOf(ActionRow(listOf(Action.Link("链接", "https://example.com"), Action.RunCommand("运行", CommandId("plug:go")))))
        )
        val p = plan(m)
        assertEquals("T\n正文\n名：值\n[图片：图]\n链接：https://example.com\n请发送：/go", p.fallbackText)
    }

    @Test
    fun fallbackOverrideKeepsOnlyDegradedLinksAndCommandPrompts() {
        val m = UiMessage(elements = listOf(UiElement.Text("正文")), actions = listOf(ActionRow(listOf(Action.Link("L", "https://e.com")))), fallbackText = "自定义正文")
        val p = plan(m, testCapabilities(linkButtons = false))
        assertEquals("自定义正文\nL：https://e.com", p.fallbackText)
        val native = plan(m)
        assertEquals("自定义正文", native.fallbackText)
    }

    @Test
    fun needsGrantDetectsSubmitAndRunCommandOnly() {
        val link = UiMessage(actions = listOf(ActionRow(listOf(Action.Link("l", "https://e.com")))))
        assertFalse(plan(link).needsGrant)
        val run = UiMessage(actions = listOf(ActionRow(listOf(Action.RunCommand("r", CommandId("plug:go"))))))
        assertTrue(plan(run).needsGrant)
        assertTrue(plan(UiMessage(actions = listOf(ActionRow(listOf(Action.Submit("s", ActionId("a"))))))).needsGrant)
    }
}
