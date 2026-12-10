// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.bot.MemberInfo
import org.ntqqrev.milky.GroupMemberEntity

/**
 * Saltify 模型 → PlumBot 模型的转换。
 *
 * 只做字段搬运与空值兜底，不含任何业务判断：是否在群、是否白名单都由上层决定。
 */

/** 群成员实体 → MemberInfo；协议端未设置群名片时 card 为空串，按原样保留。 */
internal fun GroupMemberEntity.toMemberInfo(): MemberInfo = MemberInfo(
    userId = userId.toString(),
    name = nickname,
    card = card,
    role = role.ifBlank { "member" }
)

/** 图片子类型：Milky 的 Image.subType 用 MIME 子类型（png / jpeg / gif / webp），按扩展名推断。 */
internal fun imageSubTypeOf(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "png" -> "png"
        "jpg", "jpeg" -> "jpeg"
        "gif" -> "gif"
        "webp" -> "webp"
        "bmp" -> "bmp"
        else -> "png"
    }
}
