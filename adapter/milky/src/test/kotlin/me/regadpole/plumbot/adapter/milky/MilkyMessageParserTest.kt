// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import org.ntqqrev.milky.IncomingSegment
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 入站渲染表（方案 §9）逐条覆盖。
 *
 * 这些断言是适配器对业务层的**唯一**契约面：业务层只认纯文本，渲染表一旦漂移，
 * 过滤词、命令解析、日志全部跟着错。
 */
class MilkyMessageParserTest {

    private val noCard: (Long) -> String = { "" }

    private fun render(vararg segments: IncomingSegment): String =
        MilkyMessageParser.parse(segments.toList(), noCard)

    @Test
    fun textIsRenderedVerbatim() {
        assertEquals("你好世界", render(IncomingSegment.Text(IncomingSegment.Text.Data("你好世界"))))
    }

    @Test
    fun imageBecomesPlaceholder() {
        assertEquals(
            "[图片]",
            render(IncomingSegment.Image(IncomingSegment.Image.Data("res", "http://t", 10, 10, "图", "png")))
        )
    }

    @Test
    fun mentionUsesSegmentNameWhenPresent() {
        assertEquals("@小明", render(IncomingSegment.Mention(IncomingSegment.Mention.Data(1L, "小明"))))
    }

    @Test
    fun mentionFallsBackToCardResolverWhenNameBlank() {
        val segments = listOf(IncomingSegment.Mention(IncomingSegment.Mention.Data(42L, "")))
        val text = MilkyMessageParser.parse(segments) { uid -> "卡片" + uid }
        assertEquals("@卡片42", text)
    }

    @Test
    fun mentionFallsBackToEmptyCardWhenResolverReturnsBlank() {
        assertEquals("@", render(IncomingSegment.Mention(IncomingSegment.Mention.Data(7L, ""))))
    }

    @Test
    fun mentionAllIsLiteral() {
        assertEquals("@全体成员", render(IncomingSegment.MentionAll(IncomingSegment.MentionAll.Data())))
    }

    @Test
    fun faceShowsFaceId() {
        assertEquals("[表情: 14]", render(IncomingSegment.Face(IncomingSegment.Face.Data("14", false))))
    }

    @Test
    fun replyIsCollapsed() {
        assertEquals(
            "[回复消息]",
            render(IncomingSegment.Reply(IncomingSegment.Reply.Data(1L, 2L, "某人", 0L, emptyList())))
        )
    }

    @Test
    fun recordShowsDuration() {
        assertEquals(
            "[语音: 7秒]",
            render(IncomingSegment.Record(IncomingSegment.Record.Data("r", "http://t", 7)))
        )
    }

    @Test
    fun videoBecomesPlaceholder() {
        assertEquals(
            "[视频]",
            render(IncomingSegment.Video(IncomingSegment.Video.Data("r", "http://t", 640, 480, 3)))
        )
    }

    @Test
    fun forwardPrefersSummaryThenTitle() {
        assertEquals(
            "[转发: 聊天记录]",
            render(IncomingSegment.Forward(IncomingSegment.Forward.Data("f", "标题", emptyList(), "聊天记录")))
        )
        assertEquals(
            "[转发: 标题]",
            render(IncomingSegment.Forward(IncomingSegment.Forward.Data("f", "标题", emptyList(), "")))
        )
        assertEquals(
            "[转发消息]",
            render(IncomingSegment.Forward(IncomingSegment.Forward.Data("f", "", emptyList(), "")))
        )
    }

    @Test
    fun lightAppShowsAppName() {
        assertEquals(
            "[卡片: 小程序]",
            render(IncomingSegment.LightApp(IncomingSegment.LightApp.Data("小程序", "{}")))
        )
    }

    @Test
    fun fileShowsNameAndSize() {
        assertEquals(
            "[文件: a.zip (1024)]",
            render(IncomingSegment.File(IncomingSegment.File.Data("fid", "a.zip", 1024L, "hash")))
        )
    }

    @Test
    fun marketFaceShowsSummary() {
        assertEquals(
            "[动画表情: 滑稽]",
            render(
                IncomingSegment.MarketFace(
                    IncomingSegment.MarketFace.Data(1, "eid", "key", "滑稽", "http://u")
                )
            )
        )
    }

    @Test
    fun xmlBecomesCard() {
        assertEquals("[卡片]", render(IncomingSegment.Xml(IncomingSegment.Xml.Data(35, "<xml/>"))))
    }

    @Test
    fun mixedSegmentsAreConcatenatedInOrder() {
        val text = MilkyMessageParser.parse(
            listOf(
                IncomingSegment.Mention(IncomingSegment.Mention.Data(1L, "小明")),
                IncomingSegment.Text(IncomingSegment.Text.Data(" 看图")),
                IncomingSegment.Image(IncomingSegment.Image.Data("r", "t", 1, 1, "s", "png"))
            )
        ) { "" }
        assertEquals("@小明 看图[图片]", text)
    }

    @Test
    fun emptySegmentsRenderEmptyString() {
        assertEquals("", MilkyMessageParser.parse(emptyList()) { "" })
    }
}
