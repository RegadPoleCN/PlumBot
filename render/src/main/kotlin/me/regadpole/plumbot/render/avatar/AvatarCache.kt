// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render.avatar

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.render.support.SafeHttp

/**
 * 头像磁盘缓存。
 *
 * 列表类 route 一张卡片要 N 个玩家头像，若由无头浏览器在渲染时逐张去取，全部耗时都落在
 * 渲染超时窗口内。服务端预取 + 磁盘缓存后浏览器只收到成品 `data:` URL，渲染耗时与外部
 * 服务抖动被解耦。
 */
internal class AvatarCache(
    private val dir: File,
    private val ttlMillis: Long,
    /** 磁盘缓存的文件数上限；超出后按最旧优先清理。 */
    private val maxFiles: Int = DEFAULT_MAX_FILES
) {

    /** 上次清理时间：写操作高频，清理需节流，避免每次都列目录。 */
    @Volatile
    private var lastPruneAt = 0L

    fun read(cacheKey: String): ByteArray? {
        val file = fileFor(cacheKey)
        if (!file.isFile) return null
        val age = System.currentTimeMillis() - file.lastModified()
        if (ttlMillis > 0 && age > ttlMillis) return null
        return runCatching { file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun write(cacheKey: String, bytes: ByteArray) {
        runCatching {
            dir.mkdirs()
            val target = fileFor(cacheKey)
            // 临时名必须**每次唯一**：固定用 "<name>.tmp" 时并发写同一个 key 会交错写同一文件，
            // ATOMIC_MOVE 会把半个文件换进正式位置（表现为损坏的 PNG）。
            val temp = File.createTempFile("${target.name}.", ".tmp", dir)
            try {
                temp.writeBytes(bytes)
                runCatching {
                    Files.move(
                        temp.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                    )
                }.onFailure {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                runCatching { if (temp.exists()) temp.delete() }
            }
        }
        pruneIfDue()
    }

    /**
     * 清理过期条目并在超出 [maxFiles] 时按最旧优先删除。
     *
     * `ttlMillis` 只能让读取落空，不删除则过期文件永久堆积（一次列表出图就产生 N 个文件）。
     *
     * @return 本次删除的文件数
     */
    fun prune(now: Long = System.currentTimeMillis()): Int {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".png") } ?: return 0
        var removed = 0
        val survivors = ArrayList<File>(files.size)
        for (file in files) {
            // 判据只有"过期"与"超容量"两条，都与 lastPruneAt 解耦：
            // 任何"按上次清理时间"的额外语义都会让两次清理之间新写的文件幸存，反直觉。
            val expired = ttlMillis > 0 && now - file.lastModified() > ttlMillis
            if (expired) {
                if (file.delete()) removed++
            } else {
                survivors += file
            }
        }
        if (survivors.size > maxFiles) {
            survivors.sortBy { it.lastModified() }
            survivors.take(survivors.size - maxFiles).forEach { if (it.delete()) removed++ }
        }
        lastPruneAt = now
        return removed
    }

    private fun pruneIfDue() {
        val now = System.currentTimeMillis()
        if (now - lastPruneAt < PRUNE_INTERVAL_MS) return
        runCatching { prune(now) }
    }

    private fun fileFor(cacheKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) }
        return File(dir, "$name.png")
    }

    private companion object {
        /** 磁盘缓存文件数上限（约 2048 × 单张头像，量级为几十 MB）。 */
        const val DEFAULT_MAX_FILES = 2048

        /** 清理节流间隔：写操作高频，不必每次都列目录。 */
        const val PRUNE_INTERVAL_MS = 60_000L
    }
}

/**
 * 同类失败的日志节流。
 *
 * 头像抓取是**逐玩家**的：某个头像源整体不可用时每次渲染都会对每个玩家各打一行 WARN，
 * 现场就是刷屏。这里保留「第一次看得见」，之后同类明细降为 DEBUG（`debug.enable=true`
 * 时才出现），与模板下载「开始/完成一行 INFO、逐跳 DEBUG」同一套口径。
 */
internal class FirstFailureWarn(private val log: (LogLevel, String) -> Unit) {
    private val warned = AtomicBoolean(false)

    fun report(message: String) {
        if (warned.compareAndSet(false, true)) {
            log(LogLevel.WARN, "$message（后续同类明细降为 DEBUG）")
        } else {
            log(LogLevel.DEBUG, message)
        }
    }
}

/**
 * 头像抓取器：校验来源 → 命中缓存直接返回 → 否则下载并落盘，最终以 `data:` URL 交付。
 *
 * 相比浏览器侧取图，这里能做浏览器做不到的事：**出口白名单 + 解析后 IP 判定 + 体积上限 + 磁盘缓存**。
 */
internal class AvatarFetcher(
    private val context: PlatformContext,
    private val cache: AvatarCache,
    private val allowedHosts: Set<String>,
    private val maxBytes: Int,
    private val userAgent: String,
    /**
     * 连接工厂 —— **仅供测试注入**（默认走真实网络）。
     *
     * 与 [SafeHttp.openValidated] 的注入点同源：本模块只允许 https，本地测试服务器
     * （`http://127.0.0.1:port`）在建连前就会被拒，只能替换连接建立这一步。
     */
    private val connectionFactory: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpURLConnection }
) {

    /** 逐玩家失败只让**第一次**以 WARN 出现，其余走 DEBUG。 */
    private val failures = FirstFailureWarn { level, message -> context.log(level, message) }

    suspend fun fetchAsDataUrl(cacheKey: String, url: String): String? {
        cache.read(cacheKey)?.let { return toDataUrl(it) }
        val bytes = download(url) ?: return null
        cache.write(cacheKey, bytes)
        return toDataUrl(bytes)
    }

    /**
     * 取原始字节（不做 data URL 编码）：皮肤漏斗需要原始 PNG 去裁头，不能复用 [fetchAsDataUrl]。
     * [cacheKey] 为空则不读写缓存。
     *
     * **内容必须是图片**：会话服务那类返回 JSON 的地址请走 [fetchText]。
     */
    suspend fun fetchBytes(cacheKey: String?, url: String): ByteArray? {
        if (cacheKey != null) cache.read(cacheKey)?.let { return it }
        val bytes = download(url) ?: return null
        if (cacheKey != null) cache.write(cacheKey, bytes)
        return bytes
    }

    /**
     * 取文本响应，**不做图片内容校验**。
     *
     * 正版皮肤链路的第一跳是 `sessionserver.mojang.com/.../<uuid>`，它返回 JSON 而非图片：
     * 沿用 [fetchBytes] 会让 [SafeHttp.looksLikeImage] 必然判定"不是图片"并丢弃响应，
     * premium 级因此永远拿不到纹理属性。这里只放宽**内容类型**，出口白名单、体积上限、
     * 逐跳校验全部照旧。
     */
    suspend fun fetchText(url: String): String? =
        download(url, requireImage = false, accepted = "application/json")
            ?.toString(Charsets.UTF_8)

    /** 只读缓存：漏斗把**已裁切**的头像也存在这里，命中时连抓取与裁切都省掉。 */
    fun readCached(cacheKey: String): ByteArray? = cache.read(cacheKey)

    /** 写入缓存。 */
    fun writeCache(cacheKey: String, bytes: ByteArray) = cache.write(cacheKey, bytes)

    /**
     * 下载并做体积校验。
     *
     * @param requireImage 是否要求内容能被识别为图片（[fetchText] 传 false）
     * @param accepted 随请求发送的 `Accept` 头，null 表示不发
     */
    private suspend fun download(
        url: String,
        requireImage: Boolean = true,
        accepted: String? = null
    ): ByteArray? = withContext(Dispatchers.IO) {
        // 逐跳校验的重定向跟随：自动跳转会让白名单只作用于初始 URL，被放行的主机
        // 再 302 到内网地址即可绕过（SSRF）。
        val conn = SafeHttp.openValidated(
            url = url,
            allowedHosts = allowedHosts,
            userAgent = userAgent,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
            accepted = accepted,
            log = { level, message -> context.log(level, message) },
            connectionFactory = connectionFactory
        ) ?: return@withContext null

        try {
            val declared = conn.contentLengthLong
            if (declared > maxBytes) {
                failures.report("[PlumBot-Render] 头像体积 ${declared}B 超过上限 ${maxBytes}B，已拒绝。")
                return@withContext null
            }

            val buffer = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val chunk = ByteArray(8192)
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    if (buffer.size() + read > maxBytes) throw IOException("头像体积超过上限 ${maxBytes}B")
                    buffer.write(chunk, 0, read)
                }
            }
            val bytes = buffer.toByteArray()
            if (bytes.isEmpty()) return@withContext null
            // 内容校验：200 也可能是 HTML 错误页/占位页，必须拒绝 —— 否则坏内容会以 PNG
            // 名义写进缓存并被浏览器当作图片使用。文本通道（会话服务 JSON）不适用。
            if (requireImage && !SafeHttp.looksLikeImage(bytes)) {
                failures.report("[PlumBot-Render] 响应内容不是图片，已拒绝：$url")
                return@withContext null
            }
            bytes
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程取消（单级超时 / 总预算到点）不是"下载失败"：必须原样抛出，
            // 否则会被记成一次失败日志，熔断也会被无关的超时污染。
            throw e
        } catch (e: Exception) {
            failures.report("[PlumBot-Render] 头像下载失败 ($url): ${e.message}")
            null
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** data URL 前缀按**实际内容**给出的 MIME 决定（嗅探允许 JPEG/GIF/WEBP，不能一律写 image/png）。 */
    private fun toDataUrl(bytes: ByteArray): String =
        "data:" + (SafeHttp.mimeOf(bytes) ?: "image/png") + ";base64," +
            Base64.getEncoder().encodeToString(bytes)

    private companion object {
        const val CONNECT_TIMEOUT_MS = 3000
        const val READ_TIMEOUT_MS = 3000
    }
}
