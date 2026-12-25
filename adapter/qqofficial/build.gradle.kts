// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    implementation(project(":common"))

    // C12 起的 HTTP/WebSocket 客户端直接使用 JDK 25 的 java.net.http，只复用已有的 gson。
    // gson 由 RuntimeLibraries 在运行期装载，因此这里必须 compileOnly、不能打包。
    compileOnly(libs.gson)

    testImplementation(kotlin("test"))
    testImplementation(libs.gson)
    // PlatformContext 的 sendMessage 形参是 adventure Component；单测用动态代理构造上下文。
    testImplementation(libs.adventureApi)
    // AbstractBotAdapter 的成员/群名缓存依赖 aedile（生产为 common 的 compileOnly）。
    testImplementation(libs.aedile)
}
