// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

plugins {
    id("buildsrc.convention.kotlin-jvm")
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    implementation(project(":common"))
    compileOnly(libs.miraimcIntegration)
    compileOnly(libs.gson)
    testImplementation(kotlin("test"))
    // 单测要构造 MiraiMCAdapter 并实现 PlatformContext（adventure Component 签名）。
    testImplementation(libs.adventureApi)
    testImplementation(libs.miraimcIntegration)
    // 构造 AbstractBotAdapter 子类会初始化 DefaultBotCache，其缓存层依赖 aedile/caffeine（生产为 compileOnly）。
    testImplementation(libs.aedile)
}
