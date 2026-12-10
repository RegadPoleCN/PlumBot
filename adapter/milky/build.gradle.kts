// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(project(":common"))

    // 三条 compileOnly 全部由 Libby 在运行期下载（RuntimeLibraries.MILKY，26 条）。
    // 必须写 -jvm 坐标：checkRuntimeLibraries 用 group:name 与清单做差集，
    // 写成 io.ktor:ktor-client-core 会与 io.ktor:ktor-client-core-jvm 对不上而 fail build。
    compileOnly(libs.saltifyCore)
    compileOnly(libs.ktorClientCore)
    compileOnly(libs.ktorClientCio)

    testImplementation(kotlin("test"))
    // 单测要构造 MilkyAdapter 并实现 PlatformContext（adventure Component 签名）。
    testImplementation(libs.adventureApi)
    // 构造 AbstractBotAdapter 子类会初始化 DefaultBotCache，其缓存层依赖 aedile/caffeine（生产为 compileOnly）。
    testImplementation(libs.aedile)
    // 解析与段构造的用例要直接构造 Saltify 的模型类；运行期这些类由 Libby 提供。
    testImplementation(libs.saltifyCore)
    // 发送失败路径的用例要真正构造 SaltifyApplication：它的构造器按 ServiceLoader 找 HTTP 引擎，
    // 没有引擎会在构造期抛 "Failed to find HTTP client engine implementation"，与待验证逻辑无关。
    testImplementation(libs.ktorClientCore)
    testImplementation(libs.ktorClientCio)
}
