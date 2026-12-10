// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

group = "me.regadpole"

/**
 * 边界规则的**逐行判定**（纯函数，便于用负例自检）。
 *
 * @param forbidRenderImport 适配层不得出现任何 `:render` 导入
 * @param forbidInternals 不得出现 `:render` 内部类型名（**包括注释中的提及**）
 * @return 违规描述列表（空表示通过）
 */
fun boundaryLineViolations(
    rel: String,
    lines: List<String>,
    forbidRenderImport: Boolean,
    forbidInternals: Boolean,
    renderInternals: List<String>,
    derivedInternals: List<String> = emptyList()
): List<String> {
    val found = mutableListOf<String>()
    lines.forEachIndexed { index, line ->
        val lineNo = index + 1
        if (forbidRenderImport && line.contains("import me.regadpole.plumbot.render")) {
            found += "$rel:$lineNo 适配层不得依赖 :render —— $line"
        }
        if (forbidInternals) {
            // 核心内部类型：连注释里提及都算违规（门户纪律的硬约束）。
            renderInternals.forEach { internal ->
                if (Regex("\\b$internal\\b").containsMatchIn(line)) {
                    found += "$rel:$lineNo 跨模块引用了 :render 内部类型 $internal —— $line"
                }
            }
            // 派生内部类型（随源码自动增减）：只判代码，避免外部模块 KDoc 的正常提及被误报。
            if (derivedInternals.isNotEmpty()) {
                val codePart = line.substringBefore("//").let { segment ->
                    val trimmed = segment.trim()
                    if (trimmed.startsWith("*") || trimmed.startsWith("/*")) "" else segment
                }
                derivedInternals.forEach { internal ->
                    if (Regex("\\b$internal\\b").containsMatchIn(codePart)) {
                        found += "$rel:$lineNo 跨模块引用了 :render 内部类型 $internal —— $line"
                    }
                }
            }
        }
    }
    return found
}

/**
 * 协议清单的**路由一致性判定**（纯函数，便于用负例自检）。
 *
 * 规则：① 清单 route 集合与 `RenderRoute` 枚举双向一致；
 * ② 每条 route 必须声明 `featureGate` / `defaultEngine` / 非空 `payload`。
 */
fun protocolRouteViolations(
    manifestRoutes: Map<String, Any?>,
    enumRoutes: Set<String>
): List<String> {
    val violations = mutableListOf<String>()

    if (enumRoutes != manifestRoutes.keys) {
        (enumRoutes - manifestRoutes.keys).forEach { violations += "枚举中存在但清单缺失的 route: $it" }
        (manifestRoutes.keys - enumRoutes).forEach { violations += "清单中存在但枚举缺失的 route: $it" }
    }

    manifestRoutes.forEach { (name, raw) ->
        val entry = raw as? Map<*, *> ?: run {
            violations += "route '$name' 的配置不是对象"
            return@forEach
        }
        val gate = entry["featureGate"]
        if (gate !is String || gate.isBlank()) {
            violations += "route '$name' 的 featureGate 必须是非空字符串"
        }
        val engine = entry["defaultEngine"]
        if (engine !is String || engine.isBlank()) {
            violations += "route '$name' 的 defaultEngine 必须是非空字符串"
        }
        val payload = entry["payload"]
        if (payload !is Map<*, *> || payload.isEmpty()) {
            violations += "route '$name' 缺少非空 payload 声明"
        }
    }

    return violations
}

/**
 * RenderCard 载荷形状的**逐路由判定**（纯函数，便于负例自检）。
 *
 * 所有 route 必须共用同一形状：`{ text:string, title:string?, data:{} }`。
 * 这里只校验清单里的声明，不校验运行期数据；目的是让"AWT 只读 text、浏览器只读 data"
 * 这两套投影永远建立在同一张卡片上，而不是各自维护一份字段表。
 */
fun renderCardPayloadViolations(manifestRoutes: Map<String, Any?>): List<String> {
    val violations = mutableListOf<String>()

    manifestRoutes.forEach { (name, raw) ->
        val entry = raw as? Map<*, *> ?: run {
            violations += "route '$name' 的配置不是对象"
            return@forEach
        }
        val payload = entry["payload"] as? Map<*, *> ?: run {
            violations += "route '$name' 的 payload 不是对象"
            return@forEach
        }

        if (payload["text"] != "string") {
            violations += "route '$name' 的 payload.text 必须声明为 string"
        }
        if (payload["title"] != "string?") {
            violations += "route '$name' 的 payload.title 必须声明为 string?"
        }
        val data = payload["data"]
        if (data !is Map<*, *>) {
            violations += "route '$name' 的 payload.data 必须声明为对象（无字段时写 {}）"
        } else {
            data.forEach { (key, type) ->
                if (key !is String || key.isBlank()) {
                    violations += "route '$name' 的 payload.data 含空字段名"
                } else if (type !is String || type.isBlank()) {
                    violations += "route '$name' 的 payload.data.$key 缺少类型声明"
                }
            }
        }
        (payload.keys.map { it.toString() } - setOf("text", "title", "data")).forEach { extra ->
            violations += "route '$name' 的 payload 含未声明字段 '$extra'（只允许 text/title/data）"
        }
    }

    return violations
}

val copyDist = tasks.register<Copy>("dist") {
    group = "distribution"
    description = "Collects distribution ShadowJars from all platform modules into /dist"
    destinationDir = file("dist")
}

/**
 * 模块边界机械校验。
 *
 * 1. **适配层零依赖 `:render`** —— 适配层只应"把字节发出去"，任何渲染引用都属越级；
 * 2. **`:render` 内部类型不得被跨模块引用** —— 门户是唯一入口；
 * 3. **`:api` 不得依赖渲染实现**。
 *
 * 与 `:api` 的 `checkApiContract` 互补，防止门户纪律回退。
 */
val checkRenderBoundaries = tasks.register("checkRenderBoundaries") {
    group = "verification"
    description = "Validates module boundaries around :render (portal-only access)."

    val rootDir = rootProject.projectDir
    doLast {
        // 门户核心内部类型：白纸黑字的硬约束（连注释提及都算违规），不随重构漂移。
        val renderInternals = listOf(
            "TextToImg",
            "ThemeManager",
            "AwtImageRenderer",
            "PlaywrightImageRenderer",
            "PayloadGovernor",
            "RenderSecurity",
            "AvatarComposer",
            "ImageRenderManager",
            "ImageRenderer"
        )
        // 派生内部类型：从 :render 源码自动发现，新增 internal 类型立刻纳入覆盖（只判代码）。
        // 排除两类名字：① 其它模块自有同名声明（无法归因）；② 与核心清单重复。
        val separator = File.separator
        val internalDeclRe = Regex(
            """^\s*internal\s+(?:sealed\s+|data\s+|enum\s+|value\s+|abstract\s+|open\s+|const\s+|inline\s+)*(?:class|interface|object|typealias)\s+([A-Za-z_][A-Za-z0-9_]*)""",
            RegexOption.MULTILINE
        )
        val outsideDeclRe = Regex("""\b(?:class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        val outsideImportRe = Regex("""^import\s+([A-Za-z0-9_.]+)\.([A-Za-z_][A-Za-z0-9_]*)\s*$""", RegexOption.MULTILINE)
        val outsideDecls = mutableSetOf<String>()
        listOf("api", "common", "bukkit", "velocity", "hytale", "adapter").forEach { moduleName ->
            val moduleDir = File(rootDir, moduleName)
            if (!moduleDir.isDirectory) return@forEach
            moduleDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filterNot { it.path.contains(separator + "build" + separator) }
                .forEach { src ->
                    val text = src.readText()
                    outsideDeclRe.findAll(text).forEach { outsideDecls += it.groupValues[1] }
                    // 外部模块从第三方库导入的同名类型（如 gson 的 JsonParser）同样无法归因。
                    outsideImportRe.findAll(text).forEach { match ->
                        if (!match.groupValues[1].startsWith("me.regadpole.plumbot.render")) {
                            outsideDecls += match.groupValues[2]
                        }
                    }
                }
        }
        val boundaryRenderSrc = File(rootDir, "render/src/main/kotlin")
        val renderInternalNames = if (boundaryRenderSrc.isDirectory) {
            boundaryRenderSrc.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { src -> internalDeclRe.findAll(src.readText()).map { it.groupValues[1] } }
                .toSet()
        } else emptySet()
        if (renderInternalNames.isEmpty()) {
            throw GradleException("checkRenderBoundaries: 未从 :render 源码派生出任何内部类型 —— 判失败。")
        }
        val derivedInternals = (renderInternalNames - renderInternals.toSet() - outsideDecls).sorted()
        val violations = mutableListOf<String>()

        // 负例自检：规则引擎的每条判定都必须真的能拦住违规，否则"全绿"毫无意义。
        // 运行方式：gradlew checkRenderBoundaries -PrenderBoundarySelfTest=true
        if (providers.gradleProperty("renderBoundarySelfTest").map { it.toBoolean() }.getOrElse(false)) {
            val failures = mutableListOf<String>()

            val adapterImport = boundaryLineViolations(
                "adapter/x/A.kt", listOf("import me.regadpole.plumbot.render.RenderPortal"), true, true, renderInternals
            )
            if (adapterImport.isEmpty()) failures += "漏报：适配层 import :render 未被拦下"

            val internalInComment = boundaryLineViolations(
                "common/Y.kt", listOf("// 这里提到 ThemeManager 也算违规"), false, true, renderInternals
            )
            if (internalInComment.isEmpty()) failures += "漏报：注释中的内部类型提及未被拦下"

            val portalOnly = boundaryLineViolations(
                "common/Z.kt",
                listOf("import me.regadpole.plumbot.render.RenderPortal", "val portal: RenderPortal? = null"),
                false, true, renderInternals
            )
            if (portalOnly.isNotEmpty()) failures += "误报：门户契约类型被当成内部类型：$portalOnly"

            if (failures.isNotEmpty()) {
                throw GradleException(
                    "checkRenderBoundaries 自检失败（${failures.size} 项）：\n" + failures.joinToString("\n") { "  - $it" }
                )
            }
            println("checkRenderBoundaries: 自检通过（负例 2 项全部检出，正例 1 项无误报）。")
            return@doLast
        }

        fun scanModule(moduleName: String, forbidRenderImport: Boolean, forbidInternals: Boolean) {
            val moduleDir = File(rootDir, moduleName)
            if (!moduleDir.isDirectory) return
            moduleDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filterNot { it.path.contains("${File.separator}build${File.separator}") }
                .forEach { file ->
                    val rel = file.relativeTo(rootDir).path
                    violations += boundaryLineViolations(
                        rel = rel,
                        lines = file.readLines(),
                        forbidRenderImport = forbidRenderImport,
                        forbidInternals = forbidInternals,
                        renderInternals = renderInternals,
                        derivedInternals = derivedInternals
                    )
                }
        }

        // 适配层：零依赖 :render
        scanModule("adapter", forbidRenderImport = true, forbidInternals = true)
        // 其余模块：只能使用门户契约，不得触碰内部类型
        listOf("api", "common", "bukkit", "velocity", "hytale").forEach { module ->
            scanModule(module, forbidRenderImport = false, forbidInternals = true)
        }

        // 规则 4：:render 中任何非 internal 的顶层声明，其所在文件必须带契约注解
        val contractRe = Regex("""@(?:PublicApi|StableApi|ExperimentalApi)\b""")
        val topLevelDeclRe = Regex(
            """^(?:public\s+)?(?:class|interface|object|enum class|data class|sealed interface|sealed class|fun|val|const val)\s"""
        )
        val renderSrc = File(rootDir, "render/src/main/kotlin")
        if (renderSrc.isDirectory) {
            renderSrc.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val rel = file.relativeTo(rootDir).path
                    val lines = file.readLines()
                    val hasContract = lines.any { contractRe.containsMatchIn(it) }
                    lines.forEachIndexed { index, line ->
                        if (topLevelDeclRe.containsMatchIn(line) && !line.startsWith("internal") && !hasContract) {
                            violations += "$rel:${index + 1} :render 的公开声明缺少契约注解（@PublicApi/@StableApi）—— $line"
                        }
                    }
                }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "checkRenderBoundaries failed with ${violations.size} violation(s):\n" +
                    violations.joinToString("\n") { "  - $it" }
            )
        }
        println("checkRenderBoundaries: render portal boundaries verified successfully.")
    }
}

/**
 * 极简的缩进感知 YAML 取值（仅用于构建期校验，不追求通用性）。
 *
 * 按层级向下定位 `path` 指向的块，返回该块内**一层**的 `键 -> 值` 映射。
 * 之所以不用 SnakeYAML：它不在 Gradle 构建脚本的 classpath 上，
 * 而离线构建时也无法临时拉取依赖。
 */
fun yamlBlock(file: File, path: List<String>): Map<String, String>? {
    val lines = file.readLines()
    var index = 0
    var indent = -1

    for (segment in path) {
        var found = -1
        var foundIndent = -1
        var childIndent = -1
        while (index < lines.size) {
            val raw = lines[index]
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) { index++; continue }
            val currentIndent = raw.indexOfFirst { it != ' ' }
            if (indent >= 0 && currentIndent <= indent) break // 跳出当前块
            // 只认**当前层的第一个子缩进**：否则 render.outputs.text 会抢先命中
            // 后面的 render.text，导致 text 节点取到 output 的布尔值。
            if (childIndent < 0) childIndent = currentIndent
            if (currentIndent == childIndent && (trimmed == "$segment:" || trimmed.startsWith("$segment:"))) {
                found = index
                foundIndent = currentIndent
                break
            }
            index++
        }
        if (found < 0) return null
        indent = foundIndent
        index = found + 1
    }

    val result = mutableMapOf<String, String>()
    while (index < lines.size) {
        val raw = lines[index]
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) { index++; continue }
        val currentIndent = raw.indexOfFirst { it != ' ' }
        if (currentIndent <= indent) break
        val colon = trimmed.indexOf(':')
        if (colon > 0) {
            val key = trimmed.substring(0, colon).trim()
            val value = trimmed.substring(colon + 1).trim().trim('"', '\'')
            if (value.isNotEmpty()) result[key] = value
        }
        index++
    }
    return result
}

/**
 * `:render` 包结构的机械校验。
 *
 * 1. **单文件规模** —— 代码行（非空、非注释）超过阈值即失败，防止再长出千行文件；
 * 2. **单包规模** —— 同一包（目录）内 .kt 文件数超过阈值即失败，防止回归「一个包塞全部」；
 * 3. **根包即公开面** —— 直接位于 render 包根的文件必须携带契约注解，内部实现必须下沉到领域子包。
 *
 * 阈值衡量的是维护成本，不是美学：与 checkRenderBoundaries 的门户纪律互补，让结构回退在 CI 直接失败。
 */
val checkRenderLayout = tasks.register("checkRenderLayout") {
    group = "verification"
    description = "Validates :render package layout (file size, package size, public-surface root)."

    val rootDir = rootProject.projectDir
    val maxCodeLines = 600
    val maxFilesPerPackage = 8
    // 遗留豁免：结构整改尚未收口的超长文件。当前已收口（最大文件 < 600 代码行），保持空集，
    // 新增长文件必须真拆，不允许往这里加名字。
    val grandfatheredLongFiles = emptySet<String>()
    // 根包白名单由契约注解自动判定（见规则 3），因此这里不硬编码文件名。
    doLast {
        val renderSrc = File(rootDir, "render/src/main/kotlin/me/regadpole/plumbot/render")
        if (!renderSrc.isDirectory) throw GradleException("缺少 :render 源码目录: " + renderSrc.path)
        val violations = mutableListOf<String>()
        val contractRe = Regex("""@(?:PublicApi|StableApi|ExperimentalApi)\b""")
        val ktFiles = renderSrc.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

        // 1. 单文件规模
        ktFiles.forEach { file ->
            val codeLines = file.readLines().count { line ->
                val trimmed = line.trim()
                trimmed.isNotEmpty() && !trimmed.startsWith("//") && !trimmed.startsWith("/*") && !trimmed.startsWith("*")
            }
            if (codeLines > maxCodeLines && file.name !in grandfatheredLongFiles) {
                violations += file.relativeTo(rootDir).path + ": " + codeLines + " 代码行 > " + maxCodeLines
            }
        }

        // 2. 单包规模（按目录归组）
        ktFiles.groupBy { it.parentFile }.forEach { (dir, files) ->
            if (files.size > maxFilesPerPackage) {
                violations += dir.relativeTo(rootDir).path + ": " + files.size + " 个源文件 > " + maxFilesPerPackage +
                    " —— 请按职责拆分子包"
            }
        }

        // 3. 根包即公开面：根包文件必须是契约类型（带 @PublicApi/@StableApi/@ExperimentalApi）
        ktFiles.filter { it.parentFile == renderSrc }.forEach { file ->
            if (!file.readLines().any { contractRe.containsMatchIn(it) }) {
                violations += file.relativeTo(rootDir).path +
                    ": render 根包只放公开契约文件，内部实现请下沉到领域子包"
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "checkRenderLayout failed with " + violations.size + " violation(s):\n" +
                    violations.joinToString("\n") { "  - " + it }
            )
        }
        println("checkRenderLayout: " + ktFiles.size + " 个源文件、" +
            ktFiles.mapNotNull { it.parentFile }.distinct().size + " 个包，布局校验通过。")
    }
}
/**
 * 渲染协议清单一致性校验。
 *
 * 单一真源为 `render/src/main/resources/render-protocol.json`。本任务保证：
 * 1. 清单中的 route 集合与 Kotlin 的 [RenderRoute] 枚举**完全一致**（双向，防止任一侧漂移）；
 * 2. 每条 route 都声明了 `featureGate` / `defaultEngine` / `payload`，且 payload 统一为
 *    `{ text:string, title:string?, data:object }` 的 RenderCard 形状；
 * 3. 前端一致性**不在构建期读取前端源码**：协议号与 route 集合由运行时 manifest 握手保证
 *    （模板注入的 `__PLUMBOT_MANIFEST__` 的 protocol/routes 与 `render.playwright.template_protocol`
 *    不匹配即报 `PW_TEMPLATE_INVALID`），字段漂移由运行时字段自检兜底。
 * 4. 文本可读性规则需在协议清单、config.yml、AWT 引擎默认值与运行时载体之间四方一致。
 */
val checkRenderProtocol = tasks.register("checkRenderProtocol") {
    group = "verification"
    description = "Validates render-protocol.json against the Kotlin route registry, config.yml and the text-style carriers."

    val rootDir = rootProject.projectDir
    doLast {
        val manifestFile = File(rootDir, "render/src/main/resources/render-protocol.json")
        if (!manifestFile.isFile) throw GradleException("缺少协议清单: ${manifestFile.path}")

        @Suppress("UNCHECKED_CAST")
        val manifest = groovy.json.JsonSlurper().parse(manifestFile) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val routeEntries = manifest["routes"] as? Map<String, Any?>
            ?: throw GradleException("render-protocol.json 缺少 routes 节点")

        val violations = mutableListOf<String>()

        // 负例自检：路由一致性规则必须真的能拦住违规。
        // 运行方式：gradlew checkRenderProtocol -PrenderProtocolSelfTest=true
        if (providers.gradleProperty("renderProtocolSelfTest").map { it.toBoolean() }.getOrElse(false)) {
            val failures = mutableListOf<String>()
            val okPayload = mapOf<String, Any?>(
                "text" to "string", "title" to "string?", "data" to emptyMap<String, Any?>()
            )
            val okEntry = mapOf<String, Any?>(
                "featureGate" to "status", "defaultEngine" to "awt", "payload" to okPayload
            )

            val enumExtra = protocolRouteViolations(mapOf("status" to okEntry), setOf("status", "kick"))
            if (enumExtra.none { it.contains("清单缺失") }) failures += "漏报：枚举多出的 route 未被拦下"

            val manifestExtra = protocolRouteViolations(mapOf("status" to okEntry, "ghost" to okEntry), setOf("status"))
            if (manifestExtra.none { it.contains("枚举缺失") }) failures += "漏报：清单多出的 route 未被拦下"

            val missingFields = protocolRouteViolations(
                mapOf("status" to mapOf<String, Any?>("featureGate" to null, "payload" to emptyMap<String, Any?>())),
                setOf("status")
            )
            if (missingFields.none { it.contains("defaultEngine") }) failures += "漏报：缺少 defaultEngine 未被拦下"
            if (missingFields.none { it.contains("非空 payload") }) failures += "漏报：空 payload 未被拦下"

            val cardMissingText = renderCardPayloadViolations(
                mapOf("status" to mapOf<String, Any?>("payload" to mapOf("title" to "string?", "data" to emptyMap<String, Any?>())))
            )
            if (cardMissingText.none { it.contains("payload.text") }) failures += "漏报：payload 缺少 text 未被拦下"

            val cardMissingData = renderCardPayloadViolations(
                mapOf("status" to mapOf<String, Any?>("payload" to mapOf("text" to "string", "title" to "string?")))
            )
            if (cardMissingData.none { it.contains("payload.data") }) failures += "漏报：payload 缺少 data 未被拦下"

            val cardConsistent = renderCardPayloadViolations(mapOf("status" to okEntry))
            if (cardConsistent.isNotEmpty()) failures += "误报：RenderCard 形状被判违规：$cardConsistent"

            val consistent = protocolRouteViolations(mapOf("status" to okEntry), setOf("status"))
            if (consistent.isNotEmpty()) failures += "误报：一致输入被判违规：$consistent"

            if (failures.isNotEmpty()) {
                throw GradleException(
                    "checkRenderProtocol 自检失败（${failures.size} 项）：\n" + failures.joinToString("\n") { "  - $it" }
                )
            }
            println("checkRenderProtocol: 自检通过（负例 5 项全部检出，正例 2 项无误报）。")
            return@doLast
        }

        // 1. 与 Kotlin 枚举双向一致
        // 源码定位集中在此处：调整 :render 的包结构时只需要改这三行。
        val renderMainSrc = File(rootDir, "render/src/main/kotlin/me/regadpole/plumbot/render")
        val portalSourceFile = File(renderMainSrc, "RenderPortal.kt")
        val textEngineSourceFile = File(renderMainSrc, "engine/TextToImg.kt")
        if (!portalSourceFile.isFile) throw GradleException("缺少门户契约源码: ${portalSourceFile.path}")
        if (!textEngineSourceFile.isFile) throw GradleException("缺少文本引擎源码: ${textEngineSourceFile.path}")
        val enumSource = portalSourceFile.readText()
        val enumRoutes = Regex("""^\s*([A-Z][A-Z0-9_]*)\("([A-Za-z0-9_]+)",\s*("([A-Za-z0-9_]+)"|null)\)""", RegexOption.MULTILINE)
            .findAll(enumSource)
            .map { it.groupValues[2] }
            .toSet()

        violations += protocolRouteViolations(routeEntries, enumRoutes)
        violations += renderCardPayloadViolations(routeEntries)

        // 2.1 每个 featureGate 都必须在 config.yml 的 render.outputs 中真实存在，
        // 且不能留下无人使用的孤儿开关 —— 否则"配置里关不掉/开了没效果"会静默发生。
        val configYml = File(rootDir, "common/src/main/resources/config.yml")
        if (configYml.isFile) {
            val outputs = yamlBlock(configYml, listOf("render", "outputs"))
            if (outputs == null) {
                violations += "config.yml 缺少 render.outputs 节点"
            } else {
                val declaredGates = routeEntries.values.mapNotNull { entry ->
                    (entry as? Map<*, *>)?.get("featureGate") as? String
                }.toSet()
                (declaredGates - outputs.keys).forEach {
                    violations += "route 使用了 render.outputs.$it，但 config.yml 未声明该开关"
                }
                (outputs.keys - declaredGates).forEach {
                    violations += "config.yml 的 render.outputs.$it 没有任何 route 使用"
                }
            }
        }

        // 4. 文本可读性规则**四方一致**：协议清单 ↔ config.yml ↔ 引擎默认值 ↔ 运行时载体
        //
        // 这一条是补上的：此前清单与前端 SDK 都声明了底板色/描边阈值，但 AWT 引擎用的是
        // 写死的 Style.DEFAULT，配置里根本没有 text 节点 —— 三方数值只是"恰好一致"，
        // 改任何一处都不会同步，属"有声明、无消费者"的假契约。
        val manifestText = manifest["text"] as? Map<*, *>
        if (manifestText == null) {
            violations += "render-protocol.json 缺少 text 节点（文本可读性规则真源）"
        } else {
            fun normColor(raw: Any?): String? =
                raw?.toString()?.trim()?.removePrefix("#")?.uppercase()?.takeIf { it.length == 6 }

            fun normNum(raw: Any?): String? =
                raw?.toString()?.trim()?.toDoubleOrNull()?.let { if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString() }

            val expectBase = normColor(manifestText["base"])
            val expectColor = normColor(manifestText["color"])
            val expectThreshold = normNum(manifestText["threshold"])

            // 4.1 config.yml（无第三方依赖的缩进感知解析：render → text）
            val configYml = File(rootDir, "common/src/main/resources/config.yml")
            if (configYml.isFile) {
                val textNode = yamlBlock(configYml, listOf("render", "text"))
                if (textNode == null) {
                    violations += "config.yml 缺少 render.text 节点（文本可读性规则无处可配）"
                } else {
                    if (normColor(textNode["base"]) != expectBase) {
                        violations += "文本底板色不一致：清单=$expectBase 配置=${normColor(textNode["base"])}"
                    }
                    if (normColor(textNode["color"]) != expectColor) {
                        violations += "文本默认色不一致：清单=$expectColor 配置=${normColor(textNode["color"])}"
                    }
                    if (normNum(textNode["contrast_threshold"]) != expectThreshold) {
                        violations += "描边阈值不一致：清单=$expectThreshold 配置=${normNum(textNode["contrast_threshold"])}"
                    }
                }
            }

            // 4.2 引擎默认值（TextToImg.Style.DEFAULT）
            val engineSource = textEngineSourceFile.readText()
            val enginePlate = Regex("""plateColor\s*:\s*Color\s*=\s*Color\(0x([0-9A-Fa-f]{6})\)""")
                .find(engineSource)?.groupValues?.get(1)?.uppercase()
            val engineText = Regex("""textColor\s*:\s*Color\s*=\s*Color\(0x([0-9A-Fa-f]{6})\)""")
                .find(engineSource)?.groupValues?.get(1)?.uppercase()
            val engineThreshold = Regex("""contrastThreshold:\s*Double\s*=\s*([0-9.]+)""")
                .find(engineSource)?.groupValues?.get(1)

            if (enginePlate != expectBase) {
                violations += "引擎底板色默认值不一致：清单=$expectBase TextToImg=$enginePlate"
            }
            if (engineText != expectColor) {
                violations += "引擎文字色默认值不一致：清单=$expectColor TextToImg=$engineText"
            }
            if (normNum(engineThreshold) != expectThreshold) {
                violations += "引擎描边阈值默认值不一致：清单=$expectThreshold TextToImg=$engineThreshold"
            }

            // 4.3 运行时载体（RenderTextStyle 默认值，配置缺失时由它兜底）
            val portalSource = portalSourceFile.readText()
            val carrierBase = Regex("""baseColor:\s*String\s*=\s*"(#[0-9A-Fa-f]{6})"""")
                .find(portalSource)?.groupValues?.get(1)?.let { normColor(it) }
            if (carrierBase != expectBase) {
                violations += "运行时载体底板色默认值不一致：清单=$expectBase RenderTextStyle=$carrierBase"
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "checkRenderProtocol failed with ${violations.size} violation(s):\n" +
                    violations.joinToString("\n") { "  - $it" }
            )
        }
        println("checkRenderProtocol: protocol manifest verified successfully (${routeEntries.size} routes, protocol ${manifest["protocol"]}).")
    }
}

subprojects {
    group = "me.regadpole"

    plugins.withId("com.gradleup.shadow") {
        val shadowJarTask = tasks.named<ShadowJar>("shadowJar")
        copyDist.configure {
            from(shadowJarTask)
        }
    }
}

/**
 * 产物重定位断言（发布前必跑）。
 *
 * 需要 `dist` 产物，因此**不挂进 `check`**（否则每次 check 都要跑一遍 shadowJar）；
 * 单独运行：`gradlew checkRelocation`。
 *
 * 断言内容：
 * 1. **产物里不得出现任何 kyori（Adventure）类**——无论原前缀还是重定位前缀。
 *    Adventure 由宿主提供（Paper/Leaf、Velocity），缺失时由 Libby 按原包名回退装载；
 *    一旦打包，插件里的 `Component` 与宿主就不是同一个类，跨 API 传递必炸
 *    （Velocity `/plumbot status` 的 `NoClassDefFoundError` 即此因）。
 * 2. 不得出现 `top/` 命名空间（历史方案的回归防线）；
 * 3. `com/google/gson` **允许**保留原前缀（接受宿主自带 Gson，避免版本冲突）。
 */
val checkRelocation = tasks.register("checkRelocation") {
    group = "verification"
    description = "Asserts no kyori classes and no relocated prefixes leak into dist jars."
    dependsOn(copyDist)

    val distDir = layout.projectDirectory.dir("dist")
    val forbiddenPrefixes = listOf("top/", "net/kyori/", "me/regadpole/plumbot/lib/net/kyori/")

    doLast {
        val jars = distDir.asFile.listFiles { f -> f.isFile && f.extension == "jar" }?.toList().orEmpty()
        if (jars.isEmpty()) {
            throw GradleException("checkRelocation: dist/ 下没有产物，请先运行 gradlew dist")
        }

        val violations = mutableListOf<String>()
        jars.forEach { jar ->
            java.util.zip.ZipFile(jar).use { zip ->
                val names = zip.entries().toList().map { it.name }
                forbiddenPrefixes.forEach { prefix ->
                    val hits = names.count { it.startsWith(prefix) }
                    if (hits > 0) violations += "${jar.name}: 出现禁用命名空间前缀 $prefix（$hits 条）"
                }
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "checkRelocation failed with ${violations.size} violation(s):\n" + violations.joinToString("\n") { "  - $it" }
            )
        }
        println("checkRelocation: 产物重定位断言通过（${jars.size} 个包；无 kyori 类；com/google/gson 豁免）。")
    }
}

/**
 * A02：**「编译期依赖 − 运行期装载」差集校验**。
 *
 * ## 为什么需要
 * 这些库在构建期是 `compileOnly`（**不进产物**），只能由各平台启动时用 Libby 装入。
 * 若某个 `compileOnly` 依赖既没被 Shadow 打包、也不在 `RuntimeLibraries.ALL` 里，
 * 就到运行期才炸 `NoClassDefFoundError` —— 编译期毫无提示（N13/A02 的成因）。
 *
 * ## 防空转
 * 解析结果或 compileOnly 声明为空时**直接失败**：否则"解析不到 → 差集为空 → 通过"就是假绿。
 *
 * 负例自检：`gradlew checkRuntimeLibraries -PruntimeLibrarySelfTest=true`
 * 会注入一个必然缺失的坐标，并断言校验**确实能发现**它。
 */
val checkRuntimeLibraries = tasks.register("checkRuntimeLibraries") {
    group = "verification"
    description = "Asserts every compileOnly library that is not bundled is loaded at runtime via RuntimeLibraries."

    val sourceFile = layout.projectDirectory
        .file("common/src/main/kotlin/me/regadpole/plumbot/internal/RuntimeLibraries.kt")
    val selfTest = providers.gradleProperty("runtimeLibrarySelfTest").map { it.toBoolean() }.orElse(false)

    // 配置期读取（只看声明，不解析依赖、不触网）
    val compileOnlyByModule: Map<String, List<String>> = subprojects.associate { sub ->
        val declared = sub.configurations.findByName("compileOnly")
            ?.dependencies
            ?.filterIsInstance<org.gradle.api.artifacts.ModuleDependency>()
            ?.map { "${it.group}:${it.name}" }
            ?.sorted()
            .orEmpty()
        sub.path to declared
    }

    /** 豁免项：**必须带理由**，否则这个校验会退化成"看不懂就加白名单"。 */
    val exempt = mapOf(
        "org.spigotmc:spigot-api" to "宿主机 API（服务端自带）",
        "com.hypixel.hytale:Server" to "宿主机 API（Hytale 服务端自带）",
        "com.velocitypowered:velocity-api" to "宿主机 API（代理端自带）",
        // MiraiMC 是**宿主插件**：本适配器运行在它内部，由它提供这些类（不是我们要装载的库）
        "io.github.dreamvoid:MiraiMC-Bukkit" to "宿主插件 API（适配器运行于 MiraiMC 内）",
        "io.github.dreamvoid:MiraiMC-Velocity" to "宿主插件 API（适配器运行于 MiraiMC 内）",
        "io.github.dreamvoid:MiraiMC-Integration" to "宿主插件 API（适配器运行于 MiraiMC 内）",
        // Playwright 走**按需装载**（RenderLibraryLoader.ensurePlaywright），不在常驻清单里
        "com.microsoft.playwright:playwright" to "按需装载（RenderLibraryLoader.ensurePlaywright）",
    )

    doLast {
        val text = sourceFile.asFile.readText()
        val groups = Regex("""groupId\s*=\s*"([^"]+)"""").findAll(text).map { it.groupValues[1] }.toList()
        val artifacts = Regex("""artifactId\s*=\s*"([^"]+)"""").findAll(text).map { it.groupValues[1] }.toList()

        if (groups.isEmpty() || groups.size != artifacts.size) {
            throw GradleException(
                "checkRuntimeLibraries: 解析 RuntimeLibraries.kt 失败（groupId=${groups.size} artifactId=${artifacts.size}）" +
                    " —— 解析不到不等于没有问题，请检查声明格式。"
            )
        }

        val loaded = groups.zip(artifacts)
            .map { (g, a) -> "${g.replace("{}", ".")}:${a.replace("{}", ".")}" }
            .toSortedSet()

        val declaredAll = compileOnlyByModule.values.flatten().toSortedSet()
        if (declaredAll.isEmpty()) {
            throw GradleException("checkRuntimeLibraries: 未读到任何 compileOnly 声明 —— 校验会静默通过，判失败。")
        }

        val synthetic = if (selfTest.get()) listOf("com.example:definitely-missing") else emptyList()
        val missing = (declaredAll + synthetic).toSortedSet()
            .filterNot { it in loaded }
            .filterNot { it in exempt.keys }

        if (selfTest.get()) {
            if (missing.isEmpty()) {
                throw GradleException("checkRuntimeLibraries 自检失败：注入的缺失坐标未被发现（校验形同虚设）")
            }
            println("checkRuntimeLibraries: 负例自检通过（成功发现注入的缺失坐标）。")
            return@doLast
        }

        if (missing.isNotEmpty()) {
            val detail = missing.joinToString("\n") { coord ->
                val modules = compileOnlyByModule.filterValues { coord in it }.keys.sorted().joinToString(", ")
                "  - $coord（声明于 $modules）"
            }
            throw GradleException(
                "checkRuntimeLibraries failed: ${missing.size} 个 compileOnly 依赖既未打包、也未在 RuntimeLibraries 中装载，\n" +
                    "运行期会以 NoClassDefFoundError 形式爆炸：\n$detail\n" +
                    "修法：① 加入 RuntimeLibraries.ALL；或 ② 若由宿主/宿主插件提供、或随产物打包，" +
                    "则在本任务的 exempt 表里补充**带理由**的豁免。"
            )
        }

        println(
            "checkRuntimeLibraries: 差集校验通过（装载清单 ${loaded.size} 项；compileOnly 声明 ${declaredAll.size} 项；" +
                "豁免 ${exempt.size} 项）。"
        )
    }
}

/**
 * 把两个渲染纪律检查挂到每个模块的 `check` 上。
 *
 * 背景：这两个任务此前**只注册、未接入生命周期** —— `gradlew check` 不会执行它们，
 * 于是"本地全绿 / CI 全绿"并不包含模块边界与协议清单校验，纪律可以静默回退。
 * 与 `:api` 的 `checkApiContract`（已挂在 `:api:check`）保持一致。
 */
/**
 * 单一真源校验：某些"只应有一份"的定义不得在源码里出现第二份。
 *
 * 为什么放进构建期而不是 JVM 测试：这项断言原先写在 `PlayerNameRulesTest` 里（约 90 行，
 * 且依赖"测试工作目录"这一脆弱前提）。同样的事在构建期只需一次目录扫描 —— **校验位置越靠边越好**。
 *
 * 与"5 个校验冻结数量"的关系：本任务不是新增安全面，而是**把一处测试断言搬到更合适的位置**
 * （净减约 65 行），已按冻结规则说明理由。
 *
 * 防空转：源码目录缺失或没扫到任何 `.kt` 文件时**判失败**（否则"扫不到 → 通过"就是假绿）。
 */
val checkSingleDefinitions = tasks.register("checkSingleDefinitions") {
    group = "verification"
    description = "Asserts single-source definitions are not duplicated across modules."

    val roots = listOf(
        layout.projectDirectory.dir("common/src/main/kotlin"),
        layout.projectDirectory.dir("api/src/main/kotlin"),
    )
    val needles = mapOf(
        // 玩家名校验规则：只允许存在于 PlayerNameRules（A05）。两份副本会各自演化，
        // 造成"群里能绑、走 API 绑不上"这类静默不一致。
        "a-zA-Z0-9_.*]{3,16}" to "玩家名校验规则（应仅存在于 PlayerNameRules）",
    )

    doLast {
        val missing = roots.filterNot { it.asFile.isDirectory }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "checkSingleDefinitions: 源码目录缺失 —— 扫描会静默通过，判失败：\n" +
                    missing.joinToString("\n") { "  - ${it.asFile.path}" }
            )
        }

        var scanned = 0
        needles.forEach { (needle, label) ->
            val hits = mutableListOf<String>()
            roots.forEach { root ->
                root.asFile.walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .forEach { file ->
                        scanned++
                        file.readLines().forEachIndexed { index, line ->
                            if (line.contains(needle)) {
                                hits += "${file.relativeTo(layout.projectDirectory.asFile)}:${index + 1}"
                            }
                        }
                    }
            }
            if (scanned == 0) {
                throw GradleException("checkSingleDefinitions: 未扫描到任何 .kt 文件 —— 判失败。")
            }
            if (hits.size != 1) {
                throw GradleException(
                    "checkSingleDefinitions failed: 「$label」应有且仅有一处定义，实际 ${hits.size} 处：\n" +
                        hits.joinToString("\n") { "  - $it" }
                )
            }
        }

        println("checkSingleDefinitions: 单一真源校验通过（${needles.size} 条规则，扫描 $scanned 个文件）。")
    }
}

/**
 * CHANGELOG 与版本号的一致性：发布版本必须先在 CHANGELOG.md 里落段。
 *
 * 背景：release.yml 从 CHANGELOG.md 抽发布说明（body_path），一旦忘写对应段，
 * Release 会以空 body 发出去，而 check 全绿 —— 没人会发现。把这条纪律前移到构建期。
 *
 * 规则：取 CHANGELOG.md 里第一条非 Unreleased 的二级段标题（形如 "## [3.0.0-beta2]"），
 * 要求它逐字符等于 gradle.properties 的 version。开发期「版本号不动、往 Unreleased 里
 * 堆条目」不会误报；改了 version 却没补段则直接失败。
 */
val checkChangelog = tasks.register("checkChangelog") {
    group = "verification"
    description = "Asserts the newest released CHANGELOG section matches gradle.properties version."

    val changelog = layout.projectDirectory.file("CHANGELOG.md")
    val expected = version.toString()

    inputs.file(changelog)
    inputs.property("version", expected)

    doLast {
        val file = changelog.asFile
        if (!file.isFile) {
            throw GradleException("checkChangelog: 找不到 ${file.path}，校验会静默通过，判失败。")
        }
        val released = file.readLines()
            .filter { it.startsWith("## [") }
            .map { it.removePrefix("## [").substringBefore("]") }
            .firstOrNull { it != "Unreleased" }
            ?: throw GradleException(
                "checkChangelog: CHANGELOG.md 里没有已发布段（形如 ## [x.y.z] - YYYY-MM-DD）。"
            )
        if (released != expected) {
            throw GradleException(
                "checkChangelog failed: 最新已发布段是 [$released]，与 gradle.properties 的 version=$expected 不一致。\n" +
                    "发布前请把 CHANGELOG.md 顶部的 ## [Unreleased] 改成 ## [$expected] - YYYY-MM-DD，并补上底部的版本链接。"
            )
        }
        println("checkChangelog: 最新已发布段 [$released] 与 version 一致。")
    }
}


/**
 * A03：**「编译期 catalog ↔ 运行时下载清单」版本一致性校验**。
 *
 * RuntimeLibraryVersions 是 Libby 运行时下载清单的版本真源，而编译期依赖版本在
 * gradle/libs.versions.toml。两者是手工镜像：只升 catalog 而忘改常量（或反之）时，
 * 编译期与运行期会分叉 —— 编译全绿，行为差异与安全修复缺失只在部署后暴露。
 *
 * 规则：映射表逐个断言 (常量, catalog alias) 相等；常量缺失、alias 缺失或不一致都判失败
 * （解析不到 != 没问题）。EXAMINATION_API 与 CAFFEINE 无 catalog 来源，不在此表。
 *
 * 负例自检：gradlew checkRuntimeLibraryVersions -PruntimeLibraryVersionSelfTest=true
 * 会注入一个必然不一致的版本，并断言校验确实能发现它。
 */
fun catalogVersionTable(text: String): Map<String, String> {
    val table = linkedMapOf<String, String>()
    var inVersions = false
    text.lineSequence().forEach { raw ->
        val line = raw.substringBefore('#').trim()
        when {
            line == "[versions]" -> inVersions = true
            line.startsWith("[") -> inVersions = false
            inVersions && line.isNotEmpty() -> {
                val alias = line.substringBefore('=').trim()
                val value = line.substringAfter('=', "").trim().trim('"')
                if (alias.isNotEmpty() && value.isNotEmpty()) table[alias] = value
            }
        }
    }
    return table
}

fun runtimeVersionMismatches(
    catalog: Map<String, String>,
    constants: Map<String, String>,
    mappings: Map<String, String>,
): List<String> {
    val problems = mutableListOf<String>()
    mappings.forEach { (constant, alias) ->
        val constantValue = constants[constant]
        val catalogValue = catalog[alias]
        when {
            constantValue == null ->
                problems += "$constant 未在 RuntimeLibraryVersions 中定义（catalog 映射到 $alias）"
            catalogValue == null ->
                problems += "$alias 未在 gradle/libs.versions.toml 的 [versions] 中定义（映射到 $constant）"
            constantValue != catalogValue ->
                problems += "$constant=$constantValue，但 catalog 的 $alias=$catalogValue"
        }
    }
    return problems
}

val runtimeLibraryVersionMappings = mapOf(
    "SQLITE_JDBC" to "sqlite",
    "MYSQL_CONNECTOR" to "mysql",
    "HIKARI_CP" to "hikaricp",
    "GUAVA" to "guava",
    "SLF4J" to "slf4j",
    "TABOOLIB_DATABASE" to "taboolibDatabaseVersion",
    "AONE_BOT" to "aonebot",
    "GSON" to "gson",
    "CONFIGURATE_CORE" to "configurateVersion",
    "CONFIGURATE_YAML" to "configurateVersion",
    "GEANTYREF" to "geantyref",
    "KYORI_OPTION" to "kyoriOption",
    "JAVA_WEBSOCKET" to "javaWebsocket",
    "ADVENTURE" to "adventureVersion",
    "AEDILE" to "aedileVersion",
    "PLAYWRIGHT" to "playwrightVersion",
    "SALTIFY_CORE" to "saltifyCore",
    "KTOR" to "ktor",
    "KOTLINX_IO" to "kotlinxIo",
    "KOTLINX_SERIALIZATION_JSON" to "kotlinxSerializationJSON",
    "KOTLINX_COROUTINES" to "kotlinxCoroutines",
    // 不映射：EXAMINATION_API（catalog 无别名）；CAFFEINE（版本由 aedile 的 POM 决定，
    // 无 catalog 来源，目前靠 KDoc 注释 + 人工核对；RuntimeLibraries 的 sha256 在加载时校验字节）。
)

val checkRuntimeLibraryVersions = tasks.register("checkRuntimeLibraryVersions") {
    group = "verification"
    description = "Asserts RuntimeLibraryVersions mirrors gradle/libs.versions.toml for runtime libraries."

    val catalogFile = layout.projectDirectory.file("gradle/libs.versions.toml")
    val constantsFile = layout.projectDirectory.file(
        "common/src/main/kotlin/me/regadpole/plumbot/internal/RuntimeLibraryVersions.kt"
    )
    val selfTest = providers.gradleProperty("runtimeLibraryVersionSelfTest").map { it.toBoolean() }.orElse(false)

    inputs.file(catalogFile).withPropertyName("catalog")
    inputs.file(constantsFile).withPropertyName("runtimeLibraryVersions")
    inputs.property("selfTest", selfTest)

    doLast {
        val catalog = catalogVersionTable(catalogFile.asFile.readText())
        val constants = Regex("const val ([A-Z0-9_]+) = \"([^\"]+)\"")
            .findAll(constantsFile.asFile.readText())
            .associate { it.groupValues[1] to it.groupValues[2] }

        if (catalog.isEmpty() || constants.isEmpty()) {
            throw GradleException(
                "checkRuntimeLibraryVersions: 解析失败（catalog=" + catalog.size + " 项，常量=" + constants.size + " 项）" +
                    " —— 解析不到不等于没有问题。"
            )
        }

        val problems = runtimeVersionMismatches(catalog, constants, runtimeLibraryVersionMappings)

        if (selfTest.get()) {
            // 负例：把 sqlite 的 catalog 值改成必然不同的值，断言校验能发现。
            val injected = catalog + ("sqlite" to "0.0.0-self-test")
            val detected = runtimeVersionMismatches(injected, constants, runtimeLibraryVersionMappings)
            if (detected.size <= problems.size) {
                throw GradleException("checkRuntimeLibraryVersions 自检失败：注入的版本不一致未被发现（校验形同虚设）")
            }
            println("checkRuntimeLibraryVersions: 负例自检通过（成功发现注入的版本不一致）。")
            return@doLast
        }

        if (problems.isNotEmpty()) {
            throw GradleException(
                "checkRuntimeLibraryVersions failed: " + problems.size + " 处编译期版本与运行时下载版本不一致，\n" +
                    "编译期用新版本、运行期仍下载旧版本，会在部署后才暴露行为差异：\n" +
                    problems.joinToString("\n") { "  - $it" } + "\n" +
                    "修法：同步修改 gradle/libs.versions.toml 与 RuntimeLibraryVersions.kt；" +
                    "若版本确实应当不同，需在 RuntimeLibraryVersions 中写明理由并调整映射。"
            )
        }

        println("checkRuntimeLibraryVersions: " + runtimeLibraryVersionMappings.size + " 组版本一致。")
    }
}

/**
 * 与 `:api` 的 `checkApiContract`（已挂在 `:api:check`）保持一致。
 */
subprojects {
    plugins.withId("base") {
        tasks.named("check") {
            dependsOn(
                checkRenderBoundaries,
                checkRenderProtocol,
                checkRuntimeLibraries,
                checkRuntimeLibraryVersions,
                checkSingleDefinitions,
                checkRenderLayout,
                checkChangelog
            )
        }
    }
}
