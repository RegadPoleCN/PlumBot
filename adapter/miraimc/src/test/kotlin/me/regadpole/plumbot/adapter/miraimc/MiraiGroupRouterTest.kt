// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.miraimc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MiraiGroupRouterTest {

    @Test
    fun `非互通群被跳过`() {
        assertNull(MiraiGroupRouter.route(123456789012345678L) { false })
    }

    @Test
    fun `18 位雪花群号命中且不被截断`() {
        val snowflake = 123456789012345678L
        assertEquals(snowflake.toString(), MiraiGroupRouter.route(snowflake) { it == snowflake.toString() })
    }
}
