// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.onebot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OneBotSegmentBuilderTest {

    @Test
    fun `at 段把数字账号归一化为协议数字`() {
        val segment = OneBotSegmentBuilder.at("00123")

        assertEquals("at", segment!!.get("type").asString)
        assertEquals("123", segment.getAsJsonObject("data").get("qq").asString)
    }

    @Test
    fun `at 段拒绝非纯数字账号`() {
        assertNull(OneBotSegmentBuilder.at("kook:123"), "OneBot 协议只接受数字 qq，非数字必须由调用方降级 WARN")
        assertNull(OneBotSegmentBuilder.at(""))
    }
}
