// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.database

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `user_id` 列宽迁移的纯逻辑测试：不连 MySQL，只覆盖各分支决策。
 */
class WideUserIdSqlTest {

    @Test
    fun `TEXT is already wide enough`() {
        assertTrue(WideUserIdSql.isText("TEXT"))
        assertTrue(WideUserIdSql.isText("text"))
        assertFalse(WideUserIdSql.shouldAlter("TEXT", hasUserIdIndex = false))
    }

    @Test
    fun `VARCHAR without index needs ALTER`() {
        assertTrue(WideUserIdSql.shouldAlter("VARCHAR", hasUserIdIndex = false))
        assertEquals(
            "ALTER TABLE binding MODIFY COLUMN user_id TEXT NULL",
            WideUserIdSql.alterStatement("binding"),
        )
    }

    @Test
    fun `VARCHAR with user_id index is skipped`() {
        assertFalse(WideUserIdSql.shouldAlter("VARCHAR", hasUserIdIndex = true))
    }

    @Test
    fun `missing column is not altered`() {
        assertFalse(WideUserIdSql.shouldAlter(null, hasUserIdIndex = false))
    }
}
