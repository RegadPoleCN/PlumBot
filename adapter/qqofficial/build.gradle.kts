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
}
