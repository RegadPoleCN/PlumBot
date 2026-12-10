// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.PublicApi
import org.ntqqrev.milky.IncomingSegment

/**
 * Milky 入站消息段 → PlumBot 纯文本。
 *
 * 与 OneBotMessageParser 同构：把结构化消息压成一行可读文本交给业务层，业务层只认字符串。
 * **必须有兜底分支**：协议端 Milky 1.3 已比 SDK 1.2.2.1 新，未来还会加新段类型，
 * 未知段不能抛异常，也不能丢消息。
 */
@PublicApi
object MilkyMessageParser {

    /**
     * @param segments 消息段列表
     * @param cardResolver 取群名片（协议端 Mention 段不带 name 时兜底），返回空串表示未知
     */
    @JvmStatic
    fun parse(segments: List<IncomingSegment>, cardResolver: (Long) -> String): String =
        segments.joinToString("") { render(it, cardResolver) }

    // else 分支在当前 SDK 版本下不可达（IncomingSegment 是密封类，编译器已判穷尽），
    // 保留它是为了协议端升级后 SDK 跟进新增段时不至于把整条消息吞掉：
    // 那时多出来的类型会落到 "[未知消息]"，而不是让 parse 抛异常、消息凭空消失。
    @Suppress("REDUNDANT_ELSE_IN_WHEN")
    private fun render(segment: IncomingSegment, cardResolver: (Long) -> String): String = when (segment) {
        is IncomingSegment.Text -> segment.data.text
        is IncomingSegment.Image -> "[图片]"
        is IncomingSegment.Mention -> {
            val name = segment.data.name
            if (name.isNotBlank()) "@" + name else "@" + cardResolver(segment.data.userId)
        }
        is IncomingSegment.MentionAll -> "@全体成员"
        is IncomingSegment.Face -> "[表情: " + segment.data.faceId + "]"
        is IncomingSegment.Reply -> "[回复消息]"
        is IncomingSegment.Record -> "[语音: " + segment.data.duration + "秒]"
        is IncomingSegment.Video -> "[视频]"
        is IncomingSegment.Forward -> {
            val summary = segment.data.summary.ifBlank { segment.data.title }
            if (summary.isBlank()) "[转发消息]" else "[转发: " + summary + "]"
        }
        is IncomingSegment.LightApp -> "[卡片: " + segment.data.appName + "]"
        is IncomingSegment.File -> "[文件: " + segment.data.fileName + " (" + segment.data.fileSize + ")]"
        is IncomingSegment.MarketFace -> "[动画表情: " + segment.data.summary + "]"
        is IncomingSegment.Xml -> "[卡片]"
        else -> "[未知消息]"
    }
}
