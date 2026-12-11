// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import me.regadpole.plumbot.api.PublicApi

/**
 * Milky 运行期依赖的装载钩子。
 *
 * 适配器的 26 条依赖由三端各自的 DependencyLoader.ensureMilky() 用 Libby 下载到
 * plugins/PlumBot/libs/，**不在**插件 jar 内。而 adapter/milky 模块是 compileOnly
 * 编译的：工厂被 BotProvider.loadBot 调用时若直接 new SaltifyApplication，会抛
 * NoClassDefFoundError —— BotProvider 只 catch (Exception)，捕不到 Error，
 * 结果会是整个插件加载失败，而不是"Milky 不可用"。
 *
 * 因此三端在 loadDependencies() 成功后注册一个委托；工厂侧先 ensure() 再构造适配器。
 * ensure() 保证三件事：装载器确实执行过、执行后 Saltify 入口类在当前类加载器可见、
 * 且 Ktor 两个入口的实际版本与清单钉定的版本一致。任何一步不满足都转成
 * IllegalStateException（**不是 Error**），由 BotProvider 正常回落到 bot = null，服务器不崩。
 */
@PublicApi
object MilkyLibraryLoader {

    @Volatile
    private var delegate: (() -> Boolean)? = null

    @Volatile
    private var failureOf: (() -> String?)? = null

    /**
     * 三端接线点：loader 返回 26 条是否全部装载成功，failure 返回首条失败原因（成功时为 null）。
     * 重复注册以最后一次为准（reload 场景）。
     */
    @JvmStatic
    fun register(loader: () -> Boolean, failure: () -> String?) {
        delegate = loader
        failureOf = failure
    }

    /** 仅供测试：清空已注册的委托，模拟"平台未接线"。 */
    @JvmStatic
    fun clear() {
        delegate = null
        failureOf = null
    }

    /**
     * 探测 Ktor 两个入口的实际版本与来源 jar（方案 §14 R1）。
     *
     * @return null 表示版本匹配；否则返回包含类名、期望/实际版本与 jar 位置的原因。
     */
    @JvmStatic
    fun verifyRuntime(): String? = MilkyRuntimeProbe.check(javaClass.classLoader)

    /**
     * 成功路径的 Ktor 入口快照（类名=版本@来源 jar），供启动日志留痕。
     */
    @JvmStatic
    fun describeRuntime(): String = MilkyRuntimeProbe.describe(javaClass.classLoader)

    /**
     * 确认依赖可用；不可用时抛出带原因的 IllegalStateException。
     *
     * @throws IllegalStateException 平台未接线、装载失败、装载后类不可见、或 Ktor 版本不符。
     */
    @JvmStatic
    fun ensure() {
        val loader = delegate
            ?: throw IllegalStateException("Milky 运行期装载器未注册（平台未接线）")
        if (!loader()) {
            val reason = failureOf?.invoke() ?: "未知原因"
            throw IllegalStateException("Milky 运行期依赖装载失败：" + reason)
        }
        try {
            Class.forName("org.ntqqrev.saltify.SaltifyApplication", false, javaClass.classLoader)
        } catch (t: Throwable) {
            throw IllegalStateException("Milky 依赖已下载但类不可见：" + t.javaClass.simpleName, t)
        }
        verifyRuntime()?.let { reason ->
            throw IllegalStateException("Milky 运行期依赖版本不匹配：" + reason)
        }
    }
}
