// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test
import me.regadpole.plumbot.render.engine.playwright.RenderTargetBox
import me.regadpole.plumbot.render.engine.playwright.TargetSettler

/**
 * 收敛判据只看几何：字体是否就绪不再参与，否则十几 MB 内联字体解码期间
 * settle 会一直等到上限，把返回后截图的预算吃成 1ms。
 */
class TargetSettlerTest {

    private fun box(
        width: Double = 600.0,
        height: Double = 195.0,
        fontsReady: Boolean = true
    ): RenderTargetBox = RenderTargetBox(
        x = 340.0,
        y = 24.0,
        width = width,
        height = height,
        fontsReady = fontsReady,
        diagnostics = "box=${width}x${height}"
    )

    @Test
    fun `geometry alone settles even while fonts are still loading`() {
        val first = box(width = 600.0)
        val second = box(width = 601.0, fontsReady = false)

        assertFalse(TargetSettler.isSettled(first, second), "几何变化时不算稳定")

        val third = box(width = 601.0, fontsReady = false)
        assertTrue(
            TargetSettler.isSettled(second, third),
            "连续两帧几何一致即可返回：字体未就绪也必须放行，不能把字体等待塞回 settle"
        )
    }

    @Test
    fun `zero sized target is never usable`() {
        val zero = box(width = 0.0, height = 0.0)

        assertFalse(TargetSettler.hasUsableSize(zero), "0 尺寸说明模板还没绘制 #render-target")
        assertFalse(TargetSettler.hasUsableSize(box(width = 0.5)))
        assertTrue(TargetSettler.hasUsableSize(box()))
    }
}
