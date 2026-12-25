// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.exception.UiUnsupportedException
import me.regadpole.plumbot.bot.ui.spi.AdapterAction
import me.regadpole.plumbot.bot.ui.spi.AdapterActionRow
import me.regadpole.plumbot.bot.ui.spi.AdapterBlock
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
}
