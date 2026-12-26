// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.api.exception.UiValidationException
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import me.regadpole.plumbot.bot.ui.spi.PlannedMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QqOfficialOutboundTest {

    private fun planned(
        blocks: List<AdapterBlock>,
        actions: List<AdapterActionRow> = emptyList(),
        fallback: String = "fallback"
    ) = PlannedMessage(blocks, actions, fallback, plainTextOnly = actions.isEmpty())

    @Test
    fun plainTextUsesMsgTypeZeroWithoutReplyReference() {
        val body = QqOfficialOutbound.buildText("hello", QqOfficialReplyTarget.Active)
        assertEquals(0, body.get("msg_type").asInt)
        assertEquals("hello", body.get("content").asString)
        assertFalse(body.has("msg_id"))
        assertFalse(body.has("event_id"))
    }

    @Test
    fun markdownTextIsNotEscapedButPlainTextIs() {
        val raw = QqOfficialOutbound.build(
            planned(listOf(AdapterBlock.Text("**bold**", markdown = true))),
            QqOfficialReplyTarget.Active,
            keyboardEnabled = false
        )
        assertEquals(2, raw.get("msg_type").asInt)
        assertEquals("**bold**", raw.getAsJsonObject("markdown").get("content").asString)

        val escaped = QqOfficialOutbound.build(
            planned(listOf(AdapterBlock.Text("a*b", markdown = false))),
            QqOfficialReplyTarget.Active,
            keyboardEnabled = false
        )
        assertEquals("a*b", escaped.get("content").asString)
    }

    @Test
    fun fieldsAndDividerHavePlainAndMarkdownProjection() {
        val blocks = listOf(
            AdapterBlock.Fields(listOf("人数" to "3")),
            AdapterBlock.Divider
        )
        val plain = QqOfficialOutbound.build(planned(blocks), QqOfficialReplyTarget.Active, false)
        assertEquals("人数：3\n———", plain.get("content").asString)

        val markdown = QqOfficialOutbound.build(
            planned(blocks + AdapterBlock.Text("x", markdown = true)),
            QqOfficialReplyTarget.Active,
            false
        )
        val content = markdown.getAsJsonObject("markdown").get("content").asString
        assertTrue(content.contains("**人数**：3"))
        assertTrue(content.contains("---"))
    }

    @Test
    fun linkAndCallbackButtonsUseQqKeyboardShape() {
        val actions = listOf(
            AdapterActionRow(
                listOf(
                    AdapterAction.Link("官网", "https://example.com"),
                    AdapterAction.Callback("确认", "g1_token")
                )
            )
        )
        val body = QqOfficialOutbound.build(planned(listOf(AdapterBlock.Text("hi", false)), actions), QqOfficialReplyTarget.Active, true)
        assertEquals(2, body.get("msg_type").asInt)
        val rows = body.getAsJsonObject("keyboard").getAsJsonObject("content").getAsJsonArray("rows")
        val buttons = rows[0].asJsonObject.getAsJsonArray("buttons")
        assertEquals(2, buttons.size())

        val link = buttons[0].asJsonObject
        assertEquals("b0_0", link.get("id").asString)
        assertEquals(0, link.getAsJsonObject("action").get("type").asInt)
        assertEquals("https://example.com", link.getAsJsonObject("action").get("data").asString)
        assertEquals(0, link.getAsJsonObject("render_data").get("style").asInt)

        val callback = buttons[1].asJsonObject
        assertEquals(1, callback.getAsJsonObject("action").get("type").asInt)
        assertEquals("g1_token", callback.getAsJsonObject("action").get("data").asString)
        assertEquals(1, callback.getAsJsonObject("render_data").get("style").asInt)
        assertEquals(2, callback.getAsJsonObject("action").getAsJsonObject("permission").get("type").asInt)
    }

    @Test
    fun callbackWithoutKeyboardPermissionFailsInsteadOfDroppingButtons() {
        val message = planned(
            listOf(AdapterBlock.Text("hi", false)),
            listOf(AdapterActionRow(listOf(AdapterAction.Callback("确认", "token"))))
        )
        assertFailsWith<UiUnsupportedException> {
            QqOfficialOutbound.build(message, QqOfficialReplyTarget.Active, keyboardEnabled = false)
        }
    }

    @Test
    fun passiveTargetsCarryMessageIdSequenceOrEventId() {
        val passiveMessage = QqOfficialOutbound.buildText("a", QqOfficialReplyTarget.PassiveMessage("m-1", 3))
        assertEquals("m-1", passiveMessage.get("msg_id").asString)
        assertEquals(3, passiveMessage.get("msg_seq").asInt)

        val passiveEvent = QqOfficialOutbound.buildText("b", QqOfficialReplyTarget.PassiveEvent("evt-1"))
        assertEquals("evt-1", passiveEvent.get("event_id").asString)
        assertFalse(passiveEvent.has("msg_id"))
    }

    @Test
    fun blankRenderedContentFallsBackToFallbackText() {
        val body = QqOfficialOutbound.build(planned(emptyList(), fallback = "兜底"), QqOfficialReplyTarget.Active, false)
        assertEquals("兜底", body.get("content").asString)
    }

    @Test
    fun textAndMarkdownShapesUseOnlyDocumentedTopLevelFields() {
        val text = QqOfficialOutbound.buildText("hello", QqOfficialReplyTarget.Active)
        assertEquals(setOf("msg_type", "content"), text.keySet())
        assertEquals(0, text.get("msg_type").asInt)

        val markdown = QqOfficialOutbound.buildMarkdown("# hi", QqOfficialReplyTarget.Active)
        assertEquals(setOf("msg_type", "markdown"), markdown.keySet())
        assertEquals(2, markdown.get("msg_type").asInt)
        assertFalse(markdown.has("content"))
        assertEquals(setOf("content"), markdown.getAsJsonObject("markdown").keySet())

        val bad = markdown.deepCopy()
        bad.addProperty("content", "duplicate")
        assertFailsWith<UiValidationException> { QqOfficialOutbound.validateOutbound(bad) }
    }

    @Test
    fun keyboardShapeIsExactAndCarriesConstantUnsupportedTips() {
        val actions = listOf(
            AdapterActionRow(
                listOf(
                    AdapterAction.Link("官网", "https://example.com"),
                    AdapterAction.Callback("确认", "g1_token")
                )
            )
        )
        val body = QqOfficialOutbound.build(planned(listOf(AdapterBlock.Text("hi", false)), actions), QqOfficialReplyTarget.Active, true)
        val keyboard = body.getAsJsonObject("keyboard")
        assertEquals(setOf("content"), keyboard.keySet())
        assertEquals(setOf("rows"), keyboard.getAsJsonObject("content").keySet())
        val row = keyboard.getAsJsonObject("content").getAsJsonArray("rows")[0].asJsonObject
        assertEquals(setOf("buttons"), row.keySet())
        val link = row.getAsJsonArray("buttons")[0].asJsonObject
        assertEquals(setOf("id", "render_data", "action"), link.keySet())
        assertEquals(setOf("label", "visited_label", "style"), link.getAsJsonObject("render_data").keySet())
        assertEquals("官网", link.getAsJsonObject("render_data").get("label").asString)
        assertEquals("官网", link.getAsJsonObject("render_data").get("visited_label").asString)
        assertEquals(setOf("type", "data", "permission", "unsupport_tips"), link.getAsJsonObject("action").keySet())
        assertEquals(QqOfficialOutbound.UNSUPPORT_TIPS, link.getAsJsonObject("action").get("unsupport_tips").asString)
        assertEquals(setOf("type"), link.getAsJsonObject("action").getAsJsonObject("permission").keySet())
        assertEquals(2, link.getAsJsonObject("action").getAsJsonObject("permission").get("type").asInt)
        assertFalse(body.has("content"))
        assertFalse(body.has("template_id"))
        assertFalse(body.has("click_limit"))
    }

    @Test
    fun labelLongerThanTenIsRejectedInsteadOfTruncated() {
        val action = AdapterAction.Callback("一二三四五六七八九十十一", "tok")
        val message = planned(listOf(AdapterBlock.Text("hi", false)), listOf(AdapterActionRow(listOf(action))))
        val error = assertFailsWith<UiValidationException> {
            QqOfficialOutbound.build(message, QqOfficialReplyTarget.Active, keyboardEnabled = true)
        }
        assertEquals(listOf("actions"), error.fields)
    }

    @Test
    fun fiveByFiveKeyboardPassesAndSixRowsOrSixButtonsAreRejected() {
        val fiveByFive = (0 until 5).map { r ->
            AdapterActionRow((0 until 5).map { i -> AdapterAction.Link("L$r$i", "https://example.com/$r/$i") })
        }
        val body = QqOfficialOutbound.build(
            planned(listOf(AdapterBlock.Text("hi", false)), fiveByFive),
            QqOfficialReplyTarget.Active,
            keyboardEnabled = true
        )
        val rows = body.getAsJsonObject("keyboard").getAsJsonObject("content").getAsJsonArray("rows")
        assertEquals(5, rows.size())
        assertEquals("b4_4", rows[4].asJsonObject.getAsJsonArray("buttons")[4].asJsonObject.get("id").asString)

        val sixRows = fiveByFive + AdapterActionRow(listOf(AdapterAction.Link("多余", "https://example.com/x")))
        assertFailsWith<UiValidationException> {
            QqOfficialOutbound.build(planned(listOf(AdapterBlock.Text("hi", false)), sixRows), QqOfficialReplyTarget.Active, true)
        }
        val sixButtons = listOf(AdapterActionRow((0 until 6).map { i -> AdapterAction.Link("B$i", "https://example.com/$i") }))
        val error = assertFailsWith<UiValidationException> {
            QqOfficialOutbound.build(planned(listOf(AdapterBlock.Text("hi", false)), sixButtons), QqOfficialReplyTarget.Active, true)
        }
        assertEquals(listOf("actions"), error.fields)
    }

    @Test
    fun replyLocatorsAreMutuallyExclusiveAndUnknownFieldsAreRejected() {
        val combined = QqOfficialOutbound.buildText("a", QqOfficialReplyTarget.PassiveMessage("m-1", 1))
        combined.addProperty("event_id", "e-1")
        assertFailsWith<UiValidationException> { QqOfficialOutbound.validateOutbound(combined) }

        val deprecated = QqOfficialOutbound.buildText("a", QqOfficialReplyTarget.Active)
        deprecated.addProperty("template_id", "old")
        assertFailsWith<UiValidationException> { QqOfficialOutbound.validateOutbound(deprecated) }

        assertFailsWith<UiValidationException> {
            QqOfficialOutbound.buildText("a", QqOfficialReplyTarget.PassiveMessage("m-1", 0))
        }
    }

    @Test
    fun mediaMessageUsesMsgTypeSevenWithFileInfoOnly() {
        val body = QqOfficialOutbound.buildMedia("file-info-1", QqOfficialReplyTarget.PassiveMessage("m-1", 2))
        assertEquals(setOf("msg_type", "media", "msg_id", "msg_seq"), body.keySet())
        assertEquals(7, body.get("msg_type").asInt)
        assertEquals(setOf("file_info"), body.getAsJsonObject("media").keySet())
        assertEquals("file-info-1", body.getAsJsonObject("media").get("file_info").asString)
        assertFalse(body.has("content"))
    }

    @Test
    fun directionAInlinesImagesInOneMarkdownMessageWithKeyboard() {
        val blocks = listOf(
            AdapterBlock.Text("看看这个", markdown = false),
            AdapterBlock.Image(AdapterImage.Bytes(byteArrayOf(1, 2, 3)), alt = "猫[1] #x\n cute")
        )
        val actions = listOf(AdapterActionRow(listOf(AdapterAction.Callback("确认", "tok"))))
        val body = QqOfficialOutbound.build(
            planned(blocks, actions),
            QqOfficialReplyTarget.PassiveMessage("m-1", 1),
            keyboardEnabled = true,
            inlineImageUrls = listOf("qqbot-media://image/v1/tok123")
        )
        assertEquals(2, body.get("msg_type").asInt)
        assertFalse(body.has("content"))
        val content = body.getAsJsonObject("markdown").get("content").asString
        assertTrue(content.contains("![猫\\[1\\] \\#x cute](qqbot-media://image/v1/tok123)"))
        assertTrue(body.has("keyboard"))
        assertEquals("m-1", body.get("msg_id").asString)
        assertEquals(1, body.get("msg_seq").asInt)
    }

    @Test
    fun validateOutboundOnlyAcceptsMediaUrlsFromThisUpload() {
        val blocks = listOf(
            AdapterBlock.Image(
                AdapterImage.Bytes(byteArrayOf(1)),
                alt = null
            )
        )
        val message = planned(blocks, listOf(AdapterActionRow(listOf(AdapterAction.Callback("确认", "tok")))))
        val body = QqOfficialOutbound.build(message, QqOfficialReplyTarget.Active, true, listOf("qqbot-media://image/v1/good"))
        assertTrue(body.getAsJsonObject("markdown").get("content").asString.contains("![图片](qqbot-media://image/v1/good)"))
        assertFailsWith<UiValidationException> { QqOfficialOutbound.validateOutbound(body, emptySet()) }

        val foreign = body.deepCopy()
        val md = foreign.getAsJsonObject("markdown")
        md.addProperty("content", md.get("content").asString.replace("good", "foreign"))
        assertFailsWith<UiValidationException> { QqOfficialOutbound.validateOutbound(foreign, setOf("qqbot-media://image/v1/good")) }

        assertFailsWith<UiValidationException> {
            QqOfficialOutbound.build(message, QqOfficialReplyTarget.Active, true, listOf("qqbot-media://image/v1/bad token"))
        }
    }

    @Test
    fun invalidLinkUrlAndEmptyRenderedContentFailBeforeSending() {
        val badLink = planned(
            listOf(AdapterBlock.Text("hi", false)),
            listOf(AdapterActionRow(listOf(AdapterAction.Link("坏", "javascript:alert(1)"))))
        )
        assertFailsWith<UiValidationException> { QqOfficialOutbound.build(badLink, QqOfficialReplyTarget.Active, true) }
        val error = assertFailsWith<UiValidationException> {
            QqOfficialOutbound.build(planned(emptyList(), fallback = ""), QqOfficialReplyTarget.Active, false)
        }
        assertEquals(listOf("elements"), error.fields)
    }

    @Test
    fun directionANullInlineUrlsKeepsLegacyImagePlaceholder() {
        val blocks = listOf(AdapterBlock.Text("hi", false), AdapterBlock.Image(
            AdapterImage.Bytes(byteArrayOf(1)), null))
        val body = QqOfficialOutbound.build(planned(blocks, listOf(AdapterActionRow(listOf(AdapterAction.Callback("确认", "tok"))))), QqOfficialReplyTarget.Active, true, null)
        val content = body.getAsJsonObject("markdown").get("content").asString
        assertTrue(content.contains("[图片]"))
        assertFalse(content.contains("qqbot-media://"))
    }

    @Test
    fun emptyActionRowsAreOmittedAndEmittedButtonIdsStayContiguous() {
        val actions = listOf(
            AdapterActionRow(listOf(AdapterAction.Link("一", "https://example.com/1"))),
            AdapterActionRow(emptyList()),
            AdapterActionRow(listOf(AdapterAction.Link("三", "https://example.com/3")))
        )
        val body = QqOfficialOutbound.build(planned(listOf(AdapterBlock.Text("hi", false)), actions), QqOfficialReplyTarget.Active, true)
        val rows = body.getAsJsonObject("keyboard").getAsJsonObject("content").getAsJsonArray("rows")
        assertEquals(2, rows.size())
        assertEquals("b0_0", rows[0].asJsonObject.getAsJsonArray("buttons")[0].asJsonObject.get("id").asString)
        assertEquals("b1_0", rows[1].asJsonObject.getAsJsonArray("buttons")[0].asJsonObject.get("id").asString)

        val noKeyboard = QqOfficialOutbound.build(
            planned(listOf(AdapterBlock.Text("hi", false)), listOf(AdapterActionRow(emptyList()))),
            QqOfficialReplyTarget.Active, true
        )
        assertFalse(noKeyboard.has("keyboard"))
    }
}
