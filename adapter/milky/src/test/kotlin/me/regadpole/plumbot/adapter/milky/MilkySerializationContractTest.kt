// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * R4 契约固化：Milky 的 JSON 模块必须忽略未知字段并省略显式 null。
 *
 * 协议端 1.3.0 会在事件里下发 1.2.2.1 SDK 不认识的段；如果 SDK 升级或有人
 * 改掉 milkyJsonModule 的配置，未知段会直接抛 SerializationException，适配器
 * 的兜底分支根本来不及执行。测试直接反射读 SDK 的 Json 配置，而不是复制一份
 * 自己的 Json 实例——复制品通过不代表 SDK 通过。
 */
class MilkySerializationContractTest {

    @Test
    fun sdkJsonModuleIgnoresUnknownKeysAndOmitsExplicitNulls() {
        val module = Class.forName("org.ntqqrev.milky.MilkyTypesKt")
            .getMethod("getMilkyJsonModule")
            .invoke(null)
        val configuration = module.javaClass.getMethod("getConfiguration").invoke(module)

        val ignoreUnknownKeys = configuration.javaClass
            .getMethod("getIgnoreUnknownKeys")
            .invoke(configuration) as Boolean
        val explicitNulls = configuration.javaClass
            .getMethod("getExplicitNulls")
            .invoke(configuration) as Boolean

        assertTrue(ignoreUnknownKeys, "Milky SDK 的 Json 必须忽略未来版本新增的未知字段")
        assertFalse(explicitNulls, "Milky SDK 的 Json 不应序列化显式 null（协议端会拒绝）")
    }
}
