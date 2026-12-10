// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import org.ntqqrev.milky.OutgoingSegment
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 出站段构造（方案 §10）。
 *
 * @ 与 @全体必须各自是「Mention 段 + 空格 + 文本」两段：Milky 的 Mention 段不带文本，
 * 漏掉第二段会导致消息只有 @ 没有正文。
 */
class MilkySegmentBuilderTest {

    @Test
    fun textBuildsSingleTextSegment() {
        val segment = MilkySegmentBuilder.text("hello")
        assertTrue(segment is OutgoingSegment.Text)
        assertEquals("hello", (segment as OutgoingSegment.Text).data.text)
    }

    @Test
    fun atBuildsMentionThenSpacedText() {
        val segments = MilkySegmentBuilder.at(123456L, "来一下")
        assertEquals(2, segments.size)
        val mention = segments[0]
        assertTrue(mention is OutgoingSegment.Mention)
        assertEquals(123456L, (mention as OutgoingSegment.Mention).data.userId)
        val text = segments[1]
        assertTrue(text is OutgoingSegment.Text)
        assertEquals(" 来一下", (text as OutgoingSegment.Text).data.text)
    }

    @Test
    fun atAllBuildsMentionAllThenSpacedText() {
        val segments = MilkySegmentBuilder.atAll("集合")
        assertEquals(2, segments.size)
        assertTrue(segments[0] is OutgoingSegment.MentionAll)
        assertEquals(" 集合", (segments[1] as OutgoingSegment.Text).data.text)
    }

    @Test
    fun imageBase64EncodesUriAndKeepsSubType() {
        val bytes = byteArrayOf(1, 2, 3)
        val segment = MilkySegmentBuilder.imageBase64(bytes, "jpeg")
        assertTrue(segment is OutgoingSegment.Image)
        val data = (segment as OutgoingSegment.Image).data
        assertEquals("base64://" + Base64.getEncoder().encodeToString(bytes), data.uri)
        assertEquals("jpeg", data.subType)
        assertEquals("图片", data.summary)
    }

    @Test
    fun imageFileUsesFileScheme() {
        val segment = MilkySegmentBuilder.imageFile("/tmp/a.png", "png", "自定义")
        val data = (segment as OutgoingSegment.Image).data
        assertEquals("file:///tmp/a.png", data.uri)
        assertEquals("png", data.subType)
        assertEquals("自定义", data.summary)
    }

    @Test
    fun imageSubTypeFollowsFileName() {
        assertEquals("png", imageSubTypeOf("a.png"))
        assertEquals("jpeg", imageSubTypeOf("a.jpg"))
        assertEquals("jpeg", imageSubTypeOf("a.jpeg"))
        assertEquals("gif", imageSubTypeOf("a.GIF"))
        assertEquals("webp", imageSubTypeOf("a.webp"))
        assertEquals("bmp", imageSubTypeOf("a.bmp"))
        assertEquals("png", imageSubTypeOf("noext"))
    }
}
