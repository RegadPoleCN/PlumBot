// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.regadpole.plumbot.bot.ui.spi.AdapterImage

internal data class QqOfficialMarkdownImageKey(val md5: String, val sha1: String, val fileSize: Long)

internal data class QqOfficialMarkdownImageCached(
    val imageId: String,
    val url: String,
    val ttlSeconds: Long,
    val expiresAtMillis: Long
)

internal data class QqOfficialMarkdownImageReference(
    val key: QqOfficialMarkdownImageKey,
    val imageId: String,
    val url: String,
    val ttlSeconds: Long,
    val expiresAtMillis: Long,
    val reused: Boolean = false
) {
    fun markdown(alt: String?): String = QqOfficialMarkdownImageMarkup.render(alt, url)
}

internal class QqOfficialMarkdownImageException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Markdown 图片语法的最小渲染器；alt 的规范化与转义独立可测。 */
internal object QqOfficialMarkdownImageMarkup {
    val MEDIA_IMAGE_URL = Regex("^qqbot-media://image/v1/[^\\s()]+$")

    fun isValidUrl(url: String): Boolean = MEDIA_IMAGE_URL.matches(url)

    fun normalizedAlt(alt: String?): String =
        (alt ?: "").replace(Regex("\\s+"), " ").trim().ifEmpty { "图片" }

    fun escapeAlt(text: String): String = buildString {
        for (ch in text) {
            if (ch == '\\' || ch == '[' || ch == ']' || ch == '#') append('\\')
            append(ch)
        }
    }

    fun render(alt: String?, url: String): String {
        if (!isValidUrl(url)) throw QqOfficialMarkdownImageException("QQ Markdown 图片 URL 无效")
        return "![" + escapeAlt(normalizedAlt(alt)) + "](" + url + ")"
    }
}

/**
 * 进程内 Markdown 图片素材缓存。键是 (md5, sha1, file_size)，值是 image_id/url/ttl。
 * 只在到期前 24 小时以上的窗口内复用；不落盘、不进日志。clock 可注入。
 */
internal class QqOfficialMarkdownImageCache(
    private val clock: () -> Long = System::currentTimeMillis,
    private val safetyMarginMillis: Long = DEFAULT_SAFETY_MARGIN_MILLIS
) {
    private val entries = HashMap<QqOfficialMarkdownImageKey, QqOfficialMarkdownImageCached>()

    @Synchronized
    fun get(key: QqOfficialMarkdownImageKey): QqOfficialMarkdownImageCached? {
        val entry = entries[key] ?: return null
        if (clock() >= entry.expiresAtMillis - safetyMarginMillis) {
            entries.remove(key)
            return null
        }
        return entry
    }

    @Synchronized
    fun put(key: QqOfficialMarkdownImageKey, entry: QqOfficialMarkdownImageCached) {
        entries[key] = entry
    }

    @Synchronized
    fun invalidate(key: QqOfficialMarkdownImageKey) {
        entries.remove(key)
    }

    @Synchronized
    fun invalidateByImageId(imageId: String) {
        entries.entries.removeIf { it.value.imageId == imageId }
    }

    /** 消息成功引用后把 90 天有效期自当前时刻重新开始。 */
    @Synchronized
    fun markReferenced(key: QqOfficialMarkdownImageKey, ttlSeconds: Long) {
        val entry = entries[key] ?: return
        entries[key] = entry.copy(expiresAtMillis = clock() + ttlSeconds * 1000L)
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val DEFAULT_SAFETY_MARGIN_MILLIS: Long = 24L * 60L * 60L * 1000L
    }
}

/**
 * 方向 A 的 /v2/media-images 上传服务：校验真实 MIME、上传原图、校验 ETag、缓存与配额处理。
 *
 * 任何失败都抛异常，由调用方（BotUi 发送路径）在尚未发起消息发送前整条回退旧路。
 */
internal class QqOfficialMarkdownImageService(
    private val api: QqOfficialMessageApi,
    private val config: QqOfficialConfig,
    private val clock: () -> Long = System::currentTimeMillis,
    internal val cache: QqOfficialMarkdownImageCache = QqOfficialMarkdownImageCache(clock),
    private val retryPolicy: QqOfficialRetryPolicy = QqOfficialRetryPolicy(config),
    private val onWarning: (String) -> Unit = {}
) {
    private val resolveMutex = Mutex()

    private data class Input(
        val bytes: ByteArray,
        val contentType: String,
        val extension: String,
        val fileName: String,
        val md5: String,
        val sha1: String,
        val fileSize: Long
    )

    suspend fun resolve(image: AdapterImage, alt: String? = null): QqOfficialMarkdownImageReference =
        resolveMutex.withLock {
            val input = validate(image)
            val key = QqOfficialMarkdownImageKey(input.md5, input.sha1, input.fileSize)
            cache.get(key)?.let { cached ->
                return QqOfficialMarkdownImageReference(key, cached.imageId, cached.url, cached.ttlSeconds, cached.expiresAtMillis, reused = true)
            }
            claimExisting(input, key)?.let { return it }
            uploadWithQuota(input, key)
        }

    /** 消息成功发出且确实引用了该素材后调用，滑动 90 天有效期（进程内缓存）。 */
    fun markReferenced(reference: QqOfficialMarkdownImageReference) {
        cache.markReferenced(reference.key, reference.ttlSeconds)
    }

    fun invalidate(reference: QqOfficialMarkdownImageReference) {
        cache.invalidate(reference.key)
    }

    /** 本次新上传成功但整条消息最终回退时，对已 complete 的 image_id 尽力 DELETE。 */
    suspend fun deleteQuietly(reference: QqOfficialMarkdownImageReference) {
        cache.invalidate(reference.key)
        cache.invalidateByImageId(reference.imageId)
        try {
            api.deleteMediaImage(reference.imageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onWarning("QQ Markdown 图片清理失败：stage=delete, imageId=" + reference.imageId + ", " + errorFields(e))
        }
    }

    private fun validate(image: AdapterImage): Input {
        val maxBytes = minOf(config.imageMaxBytes.toLong(), QqOfficialMediaSupport.MEDIA_IMAGE_MAX_BYTES)
        val bytes: ByteArray
        val originalName: String?
        when (image) {
            is AdapterImage.LocalFile -> {
                val file = image.file
                if (!file.isFile) throw QqOfficialMarkdownImageException("QQ Markdown 图片文件不存在")
                if (file.length() <= 0L) throw QqOfficialMarkdownImageException("QQ Markdown 图片为空")
                if (file.length() > maxBytes) throw QqOfficialMarkdownImageException("QQ Markdown 图片超过大小上限")
                bytes = file.readBytes()
                originalName = file.name
            }
            is AdapterImage.Bytes -> {
                if (image.bytes.isEmpty()) throw QqOfficialMarkdownImageException("QQ Markdown 图片为空")
                if (image.bytes.size.toLong() > maxBytes) throw QqOfficialMarkdownImageException("QQ Markdown 图片超过大小上限")
                bytes = image.bytes
                originalName = null
            }
        }
        if (bytes.size.toLong() > maxBytes) throw QqOfficialMarkdownImageException("QQ Markdown 图片超过大小上限")
        val detected = detect(bytes) ?: throw QqOfficialMarkdownImageException("QQ Markdown 图片格式不支持")
        val md5 = QqOfficialMediaSupport.md5Hex(bytes)
        val sha1 = QqOfficialMediaSupport.sha1Hex(bytes)
        val fileName = "plumbot-mdimg-" + md5 + "." + detected.extension
        return Input(bytes, detected.contentType, detected.extension, fileName, md5, sha1, bytes.size.toLong())
    }

    private data class Detected(val contentType: String, val extension: String)

    private fun detect(bytes: ByteArray): Detected? {
        fun at(index: Int): Int = bytes[index].toInt() and 0xff
        if (bytes.size >= 4 && at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4e && at(3) == 0x47) {
            return Detected("image/png", "png")
        }
        if (bytes.size >= 3 && at(0) == 0xff && at(1) == 0xd8 && at(2) == 0xff) {
            return Detected("image/jpeg", "jpg")
        }
        if (bytes.size >= 6 && bytes.copyOfRange(0, 6).contentEquals("GIF87a".toByteArray(Charsets.US_ASCII)) ||
            bytes.size >= 6 && bytes.copyOfRange(0, 6).contentEquals("GIF89a".toByteArray(Charsets.US_ASCII))
        ) return Detected("image/gif", "gif")
        if (bytes.size >= 12 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray(Charsets.US_ASCII)) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray(Charsets.US_ASCII))
        ) return Detected("image/webp", "webp")
        return null
    }

    private suspend fun uploadWithQuota(input: Input, key: QqOfficialMarkdownImageKey): QqOfficialMarkdownImageReference {
        var quotaRetryUsed = false
        while (true) {
            try {
                return uploadFresh(input, key)
            } catch (e: QqOfficialApiException) {
                val code = e.error.code
                if (code == 40035007 && !quotaRetryUsed) {
                    quotaRetryUsed = true
                    if (!reclaimOneQuota()) throw e
                    continue
                }
                if (code == 40035008 || code == 40035009 || code == 40035010) cache.invalidate(key)
                throw e
            } catch (e: QqOfficialMarkdownImageException) {
                throw e
            }
        }
    }

    private suspend fun uploadFresh(input: Input, key: QqOfficialMarkdownImageKey): QqOfficialMarkdownImageReference {
        val prepareBody = JsonObject().apply {
            addProperty("file_name", input.fileName)
            addProperty("file_size", input.fileSize)
            addProperty("content_type", input.contentType)
            addProperty("md5", input.md5)
            addProperty("sha1", input.sha1)
        }
        val prepared = api.mediaImagePrepare(prepareBody)
            ?: throw QqOfficialMarkdownImageException("QQ 图片素材 prepare 响应为空")
        val uploadId = QqOfficialJson.stringOrNull(prepared, "upload_id")?.takeIf { it.isNotBlank() }
            ?: throw QqOfficialMarkdownImageException("QQ 图片素材 prepare 缺少 upload_id")
        val presignedUrl = QqOfficialJson.stringOrNull(prepared, "presigned_url")?.takeIf { it.isNotBlank() }
            ?: throw QqOfficialMarkdownImageException("QQ 图片素材 prepare 缺少 presigned_url")
        val expiresIn = QqOfficialJson.longOrNull(prepared, "expires_in")?.takeIf { it > 0 }
            ?: throw QqOfficialMarkdownImageException("QQ 图片素材 prepare 缺少 expires_in")

        val putResponse = retryPolicy.execute {
            api.putPresigned(presignedUrl, input.bytes, input.contentType, config.uploadTimeoutMs)
        }
        val etag = putResponse.header("ETag")?.trim()?.removePrefix("W/")?.trim()?.trim('"')
        if (etag == null || !etag.equals(input.md5, ignoreCase = true)) {
            throw QqOfficialMarkdownImageException("QQ 图片素材 PUT ETag 与 md5 不一致")
        }

        val completed = api.mediaImageComplete(JsonObject().apply {
            addProperty("upload_id", uploadId)
            addProperty("md5", input.md5)
        }) ?: throw QqOfficialMarkdownImageException("QQ 图片素材 complete 响应为空")
        val imageId = QqOfficialJson.stringOrNull(completed, "image_id")?.takeIf { it.isNotBlank() }
            ?: throw QqOfficialMarkdownImageException("QQ 图片素材 complete 缺少 image_id")
        val url = QqOfficialJson.stringOrNull(completed, "url")?.takeIf { QqOfficialMarkdownImageMarkup.isValidUrl(it) }
            ?: throw QqOfficialMarkdownImageException("QQ 图片素材 complete 缺少合法 url")
        val ttl = QqOfficialJson.longOrNull(completed, "ttl")?.takeIf { it > 0 }
            ?: throw QqOfficialMarkdownImageException("QQ 图片素材 complete 缺少 ttl")
        val expiry = clock() + ttl * 1000L
        val cached = QqOfficialMarkdownImageCached(imageId, url, ttl, expiry)
        cache.put(key, cached)
        return QqOfficialMarkdownImageReference(key, imageId, url, ttl, expiry, reused = false)
    }

    private suspend fun claimExisting(input: Input, key: QqOfficialMarkdownImageKey): QqOfficialMarkdownImageReference? {
        val all = try {
            allMediaImages()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onWarning("QQ Markdown 图片素材认领列表失败：stage=claim, " + errorFields(e))
            return null
        }
        val now = clock()
        for (entry in all) {
            if (QqOfficialJson.stringOrNull(entry, "file_name") != input.fileName) continue
            val imageId = QqOfficialJson.stringOrNull(entry, "image_id") ?: continue
            val url = QqOfficialJson.stringOrNull(entry, "url") ?: continue
            if (!QqOfficialMarkdownImageMarkup.isValidUrl(url)) continue
            val expiresAt = parseEpochMillis(QqOfficialJson.longOrNull(entry, "expires_at")) ?: (now + DEFAULT_TTL_SECONDS * 1000L)
            val ttlSeconds = ((expiresAt - now) / 1000L).coerceAtLeast(1L)
            if (expiresAt <= now) continue
            val cached = QqOfficialMarkdownImageCached(imageId, url, DEFAULT_TTL_SECONDS.coerceAtLeast(ttlSeconds), expiresAt)
            cache.put(key, cached)
            return QqOfficialMarkdownImageReference(key, imageId, url, cached.ttlSeconds, expiresAt, reused = true)
        }
        return null
    }

    private fun parseEpochMillis(raw: Long?): Long? {
        if (raw == null || raw <= 0L) return null
        return if (raw < 10_000_000_000L) raw * 1000L else raw
    }

    private suspend fun allMediaImages(): List<JsonObject> {
        val result = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        while (pages++ < MAX_LIST_PAGES) {
            val page = api.listMediaImages(cursor) ?: break
            val images = page.getAsJsonArray("images")
            if (images != null) for (element in images) if (element.isJsonObject) result += element.asJsonObject
            val next = QqOfficialJson.stringOrNull(page, "next_cursor")?.takeIf { it.isNotBlank() } ?: break
            if (!seen.add(next)) break
            cursor = next
        }
        return result
    }

    private suspend fun reclaimOneQuota(): Boolean {
        val candidates = try {
            allMediaImages().filter {
                QqOfficialJson.stringOrNull(it, "file_name")?.startsWith("plumbot-mdimg-") == true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onWarning("QQ Markdown 图片素材配额清理失败：stage=quota-list, " + errorFields(e))
            return false
        }
        val oldest = candidates.minWithOrNull(compareBy<JsonObject> { QqOfficialJson.longOrNull(it, "created_at") ?: Long.MAX_VALUE })
            ?: return false
        val imageId = QqOfficialJson.stringOrNull(oldest, "image_id") ?: return false
        return try {
            api.deleteMediaImage(imageId)
            cache.invalidateByImageId(imageId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onWarning("QQ Markdown 图片素材配额清理失败：stage=quota-delete, imageId=" + imageId + ", " + errorFields(e))
            false
        }
    }

    private fun errorFields(e: Exception): String = when (e) {
        is QqOfficialApiException -> "errCode=" + e.error.code + ", traceId=" + e.error.traceId
        else -> "error=" + e.javaClass.simpleName
    }

    companion object {
        const val DEFAULT_TTL_SECONDS: Long = 7_776_000L
        private const val MAX_LIST_PAGES = 200
    }
}
