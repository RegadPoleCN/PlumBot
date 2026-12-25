// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bot.command

/** A whole chat message split into a typed trigger candidate and raw arguments. */
internal data class ParsedCommandText(val trigger: String, val arguments: String)

/** Pure text parser for §7.4; holds no state and never invokes a command handler. */
internal object CommandTextParser {
    fun parse(message: String, prefix: String = "/"): ParsedCommandText? {
        if (prefix.isEmpty()) return null
        val trimmed = message.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith(prefix)) return null
        val body = trimmed.substring(prefix.length).trim()
        if (body.isEmpty()) return null
        var cut = -1
        for (i in body.indices) {
            if (body[i].isWhitespace()) { cut = i; break }
        }
        if (cut < 0) return ParsedCommandText(body, "")
        val trigger = body.substring(0, cut)
        val arguments = body.substring(cut + 1).trim()
        return ParsedCommandText(trigger, arguments)
    }
}
