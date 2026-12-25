// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

plugins {
    id("buildsrc.convention.platform-distribution")
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    implementation(project(":common"))
    // 显式依赖：平台层需要装配渲染门户（RenderProvider）并实现 RenderLibraryLoader SPI
    implementation(project(":render"))
    implementation(project(":adapter:onebot"))
    // Milky 适配器：与 OneBot 同构，Saltify/Ktor 走 compileOnly + 运行期 Libby 装载
    implementation(project(":adapter:milky"))
    implementation(project(":adapter:qqofficial"))
    testImplementation(kotlin("test"))

    compileOnly("com.hypixel.hytale:Server:+")
    // Hytale 宿主不带 kyori：运行期由 KyoriSupport 检测并交给 Libby 装载
    compileOnly(libs.adventureApi)
    implementation(libs.libbyHytale)
    implementation(libs.bstatsHytale)
}

tasks {
    processResources {
        withGroovyBuilder {
            "filesMatching"("manifest.json") {
                "expand"("version" to rootProject.version.toString())
            }
        }
    }
    
    shadowJar {
        archiveBaseName.set("PlumBot-Hytale")
        archiveVersion.set("")
    }
}
