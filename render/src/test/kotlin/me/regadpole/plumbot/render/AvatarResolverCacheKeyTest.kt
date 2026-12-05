// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.Test
import me.regadpole.plumbot.render.avatar.AvatarResolver

/**
 * 皮肤缓存键的**分键**契约。
 *
 * 缓存里存的是**已裁切**的头像（省掉重复抓取与裁切），因此键必须带上所有会改变成品的输入：
 * - `head_size`：改配置后旧尺寸的成品不能命中，否则"改配置不生效，要等 168 小时过期"；
 * - 来源：换源后不得脏读上一级的皮肤；
 * - 玩家名：显然。
 *
 * 旧实现把这三段直接拼在 `level()` 里，测不到；抽成纯函数后可以逐项断言。
 */
class AvatarResolverCacheKeyTest {

    private fun key(headSize: Int = 128, name: String = "RegadPole") =
        AvatarResolver.skinCacheKey(AvatarResolver.Source.PREMIUM, headSize, name)

    @Test
    fun `缓存键包含来源、尺寸与玩家名`() {
        assertEquals("skin:premium:h128:RegadPole", key())
    }

    @Test
    fun `裁切尺寸不同则键不同`() {
        assertNotEquals(
            key(headSize = 128),
            key(headSize = 64),
            "head_size 不进键 → 改配置后旧成品仍命中，改配置等于没改"
        )
    }

    @Test
    fun `来源不同则键不同`() {
        assertNotEquals(
            AvatarResolver.skinCacheKey(AvatarResolver.Source.PLUGIN, 128, "RegadPole"),
            AvatarResolver.skinCacheKey(AvatarResolver.Source.PREMIUM, 128, "RegadPole"),
            "不同来源必须分键，否则换源后会脏读上一级的皮肤"
        )
    }

    @Test
    fun `玩家名大小写敏感且不互相覆盖`() {
        assertNotEquals(key(name = "RegadPole"), key(name = "regadpole"))
    }
}
