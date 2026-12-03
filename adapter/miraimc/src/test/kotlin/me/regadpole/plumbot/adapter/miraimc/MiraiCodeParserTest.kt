// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.miraimc

import kotlin.test.Test
import kotlin.test.assertEquals

class MiraiCodeParserTest {

    @Test
    fun `at 段把原始字符串账号交给 cardResolver`() {
        var seen = ""
        val result = MiraiCodeParser.parse("[mirai:at:00123] hi") { raw ->
            seen = raw
            "card-$raw"
        }

        assertEquals("00123", seen, "cardResolver 必须收到原始参数，前导零由上层/平台自己处理")
        assertEquals("@card-00123 hi", result)
    }

    @Test
    fun `at 段在 cardResolver 返回空时保留原参数`() {
        val result = MiraiCodeParser.parse("[mirai:at:kook:123] hi") { "" }

        assertEquals("@kook:123 hi", result, "非数字账号也应原样展示，不能被吞掉")
    }

    @Test
    fun `at all 不调用 cardResolver`() {
        val result = MiraiCodeParser.parse("[mirai:at:all] hi") { error("不应调用") }

        assertEquals("@全体成员 hi", result)
    }
}
