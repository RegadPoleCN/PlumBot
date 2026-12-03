// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api

/**
 * 平台账号 ID 的字符串语义与归一化工具。
 *
 * **为什么不是 Long**：QQ 号是 64 位整数，但 KOOK 等平台的用户/频道 ID 超出 signed long
 * 上限（Koook 的 ID 可达 1.84e19），用 `Long` 会在解析层静默截断或溢出。因此 PlumBot 的
 * 公开契约统一使用平台字符串 ID（[botId]、groupId、userId 等），由各适配器负责与平台 SDK
 * 的原生类型相互转换。
 *
 * **归一化规则**（[normalize]）：
 * 1. 去除首尾空白；空串或超过 [MAX_ID_LENGTH] 返回 `null`。
 * 2. 纯数字账号去除前导零（`"000123"` -> `"123"`），全零保留 `"0"`。
 * 3. 非纯数字的平台 ID 原样返回（大小写敏感，不做大小写折叠）。
 *
 * 受控的内置平台在回调适配器时已经保证 ID 已归一化；**外部调用方（第三方插件、指令输入、
 * 配置读取）必须先调用 [normalize]，否则可能因前导零/空白匹配不到库内记录**。
 */
@PublicApi
object BotIds {

    /** 单个平台 ID 的最大长度（也是数据库列宽）；超长会被 [normalize] 拒绝。 */
    const val MAX_ID_LENGTH: Int = 128

    /** 按类 KDoc 的归一化规则处理一个平台 ID；非法输入返回 `null`。 */
    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_ID_LENGTH) return null
        if (!isNumeric(trimmed)) return trimmed
        val stripped = trimmed.trimStart('0')
        return stripped.ifEmpty { "0" }
    }

    /** 是否为纯数字串（空串视为非数字）。非数字的平台 ID 不做任何数值化处理。 */
    fun isNumeric(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '0'..'9' }

}

/**
 * 把纯数字平台 ID 转成旧版 `Long`：越界、非数字、空白全部返回 `null`，
 * 供迁移期兼容"只认 QQ 号"的平台侧签名使用。
 */
@PublicApi
fun String.toLegacyLongOrNull(): Long? {
    val trimmed = trim()
    return if (BotIds.isNumeric(trimmed)) trimmed.toLongOrNull() else null
}
