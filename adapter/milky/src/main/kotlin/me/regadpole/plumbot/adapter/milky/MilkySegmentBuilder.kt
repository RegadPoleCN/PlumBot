// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.PublicApi
import org.ntqqrev.milky.OutgoingSegment
import java.util.Base64

/**
 * PlumBot 出站意图 → Milky 出站消息段。
 *
 * 与 OneBotSegmentBuilder 同构：只构造段，不做发送。所有 ID 参数都已在调用方归一化，
 * 这里的 toLongOrNull 失败返回 null 由调用方转成"未发送"日志。
 */
@PublicApi
object MilkySegmentBuilder {

    @JvmStatic
    fun text(text: String): OutgoingSegment = OutgoingSegment.Text(OutgoingSegment.Text.Data(text))

    /** @ 某人：Milky 的 Mention 段只带 userId，文本单独跟一段。 */
    @JvmStatic
    fun at(userId: Long, text: String): List<OutgoingSegment> = listOf(
        OutgoingSegment.Mention(OutgoingSegment.Mention.Data(userId)),
        OutgoingSegment.Text(OutgoingSegment.Text.Data(" " + text))
    )

    @JvmStatic
    fun atAll(text: String): List<OutgoingSegment> = listOf(
        OutgoingSegment.MentionAll(OutgoingSegment.MentionAll.Data()),
        OutgoingSegment.Text(OutgoingSegment.Text.Data(" " + text))
    )

    /** base64 内联图片。subType 是 MIME 子类型（png / jpeg / gif / webp）。 */
    @JvmStatic
    fun imageBase64(bytes: ByteArray, subType: String, summary: String = "图片"): OutgoingSegment {
        val b64 = Base64.getEncoder().encodeToString(bytes)
        return OutgoingSegment.Image(OutgoingSegment.Image.Data("base64://" + b64, subType, summary))
    }

    /** file:// 本地图片（image_transport = file 时走这条）。 */
    @JvmStatic
    fun imageFile(absolutePath: String, subType: String, summary: String = "图片"): OutgoingSegment =
        OutgoingSegment.Image(OutgoingSegment.Image.Data("file://" + absolutePath, subType, summary))
}
