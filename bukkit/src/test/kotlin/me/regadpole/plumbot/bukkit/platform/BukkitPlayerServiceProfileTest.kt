// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bukkit.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * profile 级取纹理属性的**反射契约**。
 *
 * Leaf / Paper 的 `PlayerProfile` 只有无参 `getProperties()`（返回 `Set<ProfileProperty>`），
 * 没有 `getProperties(String)`。此前按后者反射，`NoSuchMethodException` 被外层
 * `runCatching` 吞掉，profile 级永远返回 null —— 现场表现就是"profile 级未命中"。
 *
 * 测试替身刻意只暴露真实类型有的两个方法（`getName` / `getValue`），
 * 用不到的任何额外方法都不提供，避免替身比真实实现"更宽容"而让回归无法被发现。
 */
class BukkitPlayerServiceProfileTest {

    /** 与 `ProfileProperty` 同形：只有 getName() / getValue()。 */
    private class FakeProperty(
        private val name: String,
        private val value: String,
    ) {
        fun getName(): String = name
        fun getValue(): String = value
    }

    /** 与 `PlayerProfile` 同形：只有**无参** getProperties()。 */
    private class FakeProfile(private val properties: Set<FakeProperty>) {
        fun getProperties(): Set<FakeProperty> = properties
    }

    @Test
    fun `picks the textures property`() {
        val profile = FakeProfile(
            linkedSetOf(
                FakeProperty("signature", "sig"),
                FakeProperty("textures", "base64-texture"),
            )
        )
        assertEquals("base64-texture", textureValueFromProfile(profile))
    }

    @Test
    fun `property order does not matter`() {
        val profile = FakeProfile(
            linkedSetOf(
                FakeProperty("textures", "base64-texture"),
                FakeProperty("signature", "sig"),
            )
        )
        assertEquals("base64-texture", textureValueFromProfile(profile))
    }

    @Test
    fun `falls back to the first property when no name matches`() {
        val profile = FakeProfile(linkedSetOf(FakeProperty("", "only-value")))
        assertEquals("only-value", textureValueFromProfile(profile))
    }

    @Test
    fun `without properties returns null`() {
        assertNull(textureValueFromProfile(FakeProfile(emptySet())))
    }

    @Test
    fun `malformed profile returns null instead of throwing`() {
        assertNull(textureValueFromProfile(null))
        // 没有任何 getProperties() 的对象必须被安全跳过，不能把异常抛给调用方
        assertNull(textureValueFromProfile(Any()))
        assertNull(textureValueFromProfile(object { fun getProperties(): String = "not-a-collection" }))
    }

    @Test
    fun `blank values are treated as a miss`() {
        assertNull(textureValueFromProfile(FakeProfile(linkedSetOf(FakeProperty("textures", "  ")))))
    }
}
