// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActionId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UiAuditTest {
    @Test
    fun `formatter is one line, bounded and carries only structured fields`() {
        val record = UiAuditRecord(
            code = UiAuditCode.ACTION_REJECT,
            reason = UiRejectionReason.EXPIRED,
            actionId = ActionId("poll:vote"),
            pluginKey = "poll",
            pluginVersion = "1.2.3",
            detail = "first\nsecond\tthird " + "x".repeat(1000)
        )
        val line = UiAuditFormatter.format(record)
        assertFalse(line.contains('\n'))
        assertFalse(line.contains('\r'))
        assertFalse(line.contains('\t'))
        assertTrue(line.startsWith("[PlumBot] [BotUi] ACTION_REJECT reason=EXPIRED actionId=poll:vote plugin=poll version=1.2.3 detail="))
        assertTrue(line.length < 600, "line must be bounded: " + line.length)
    }

    @Test
    fun `audit switch silences and sink failure is isolated`() {
        val seen = mutableListOf<UiAuditRecord>()
        val audit = UiAudit(sink = { seen += it })
        audit.emit(UiAuditRecord(UiAuditCode.SEND))
        assertEquals(1, seen.size)
        audit.enabled = false
        audit.emit(UiAuditRecord(UiAuditCode.SEND))
        assertEquals(1, seen.size)

        val throwing = UiAudit(sink = { throw IllegalStateException("sink is down") })
        throwing.emit(UiAuditRecord(UiAuditCode.COMMAND_ERROR))
        throwing.enabled = true
        throwing.emit(UiAuditRecord(UiAuditCode.COMMAND_ERROR))
    }
}
