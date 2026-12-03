// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.api.platform

import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.api.PublicApi

@PublicApi
interface PlatformConfig {
    fun getString(vararg path: String?): String?
    fun getLong(vararg path: String?): Long
    fun getInteger(vararg path: String?): Int
    fun getBoolean(vararg path: String?): Boolean
    fun getStringList(vararg path: String?): List<String?>

    /**
     * 读取单个平台 ID（群号 / 账号 ID），已按 [BotIds.normalize] 归一化；缺失或非法返回 `null`。
     *
     * 默认实现基于 [getString] + [BotIds.normalize]，外部实现无需额外覆写。
     * **不要**再用数值化读取做 ID：KOOK 等平台的 20 位 ID 会超出 signed long。
     */
    fun getId(vararg path: String?): String? {
        val raw = getString(*path) ?: return null
        return BotIds.normalize(raw)
    }

    /**
     * 读取平台 ID 列表，逐项按 [BotIds.normalize] 归一化；非法项被丢弃（不会返回 `null` 元素）。
     */
    fun getIdList(vararg path: String?): List<String> =
        getStringList(*path).mapNotNull { BotIds.normalize(it) }

    fun getSubConfig(vararg path: String?): PlatformConfig

    /**
     * 读取浮点配置项；缺失或非数值时返回 [Double.NaN]。
     *
     * 默认实现返回 NaN，由具体实现覆写（`AbstractConfigurator` 已覆写）。
     * 之所以需要它：YAML 的 `4.5` 是浮点节点，`getInteger` 会截断、`getString` 取不到值。
     */
    fun getDouble(vararg path: String?): Double = Double.NaN

    /**
     * 读取浮点配置项；**缺失或非数值时返回 `null`**，供调用方显式判断"没配"。
     *
     * 默认实现基于 [getDouble] 的 NaN 哨兵（未覆写 [getDouble] 的外部实现由此兼容）；
     * `AbstractConfigurator` 覆写为纯读（复用 `getNumberOrNull`），缺失/非数值统一 `null`。
     */
    fun getDoubleOrNull(vararg path: String?): Double? = getDouble(*path).takeUnless { it.isNaN() }

    /**
     * 键是否存在（未被缺失）。
     *
     * 默认实现用 [getString] 判空 —— **纯读**，不会改变配置树；具体实现若有更精确的判据
     * （`AbstractConfigurator` 用 `node.virtual()`）应覆写。
     *
     * 之所以需要它：「显式配成 `false`」与「压根没配」必须能区分开，而 configurate 的
     * `getBoolean` / `boolean` 属性是**带默认值拷贝**的读法，会把缺失键实体化成 `false`，
     * 正好抹掉这个差别（详见 `AbstractConfigurator.getBoolean` 的 KDoc）。
     */
    fun contains(vararg path: String?): Boolean = getString(*path) != null

    /**
     * 键的**原始标量类型名**（`String` / `Boolean` / `Integer` / `Double` / `missing` / `null`）。
     *
     * 只用于诊断输出，默认 null = 未知。存在的意义是让「配置树被就地写坏」一眼可见：
     * 曾出现 `render.engine` 被布尔读取写回成 `Boolean false`，doctor 里所有值都成了 `false`。
     */
    fun rawTypeOf(vararg path: String?): String? = null
}
