// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import java.security.MessageDigest

/** 富媒体上传支持的真实图片格式（按魔数识别，不信任扩展名）。 */
internal enum class QqOfficialMediaFormat(val contentType: String, val extension: String) {
    PNG("image/png", "png"),
    JPEG("image/jpeg", "jpg")
}

/** 已通过前置校验的富媒体图片；[bytes] 为原始文件字节。 */
internal class QqOfficialMediaPayload internal constructor(
    val bytes: ByteArray,
    val fileName: String,
    val format: QqOfficialMediaFormat,
    val md5: String,
    val sha1: String,
    val md5TenMegabytes: String
) {
    val contentType: String get() = format.contentType
    val fileSize: Long get() = bytes.size.toLong()
}

internal class QqOfficialMediaException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** 富媒体图片字节校验与摘要。 */
internal object QqOfficialMediaSupport {
    /** 素材文档只写 10MB；暂按二进制 10 MiB 计算，待真机确认（方案 §9）。 */
    const val MEDIA_IMAGE_MAX_BYTES: Long = 10_485_760L
    const val MD5_TEN_MEGABYTES_BYTES: Int = 10_002_432

    fun validate(image: AdapterImage, maxBytes: Int): QqOfficialMediaPayload {
        val effectiveMax = minOf(maxBytes.toLong(), Long.MAX_VALUE).coerceAtLeast(0L)
        return when (image) {
            is AdapterImage.LocalFile -> {
                val file = image.file
                if (!file.isFile) throw QqOfficialMediaException("QQ 富媒体图片文件不存在")
                if (file.length() <= 0L) throw QqOfficialMediaException("QQ 富媒体图片文件为空")
                if (file.length() > effectiveMax) throw QqOfficialMediaException("QQ 富媒体图片超过大小上限")
                val bytes = file.readBytes()
                if (bytes.size.toLong() > effectiveMax) throw QqOfficialMediaException("QQ 富媒体图片超过大小上限")
                fromBytes(bytes, file.name)
            }
            is AdapterImage.Bytes -> {
                if (image.bytes.isEmpty()) throw QqOfficialMediaException("QQ 富媒体图片为空")
                if (image.bytes.size.toLong() > effectiveMax) throw QqOfficialMediaException("QQ 富媒体图片超过大小上限")
                fromBytes(image.bytes, null)
            }
        }
    }

    private fun fromBytes(bytes: ByteArray, suppliedFileName: String?): QqOfficialMediaPayload {
        val format = detectFormat(bytes) ?: throw QqOfficialMediaException("QQ 富媒体图片仅支持 PNG 或 JPEG")
        val fileName = suppliedFileName?.takeIf { it.isNotBlank() } ?: ("image." + format.extension)
        return QqOfficialMediaPayload(
            bytes = bytes,
            fileName = fileName,
            format = format,
            md5 = md5Hex(bytes),
            sha1 = sha1Hex(bytes),
            md5TenMegabytes = md5Hex(bytes.copyOfRange(0, minOf(bytes.size, MD5_TEN_MEGABYTES_BYTES)))
        )
    }

    private fun detectFormat(bytes: ByteArray): QqOfficialMediaFormat? {
        if (bytes.size >= 4 && (bytes[0].toInt() and 0xff) == 0x89 &&
            (bytes[1].toInt() and 0xff) == 0x50 && (bytes[2].toInt() and 0xff) == 0x4e &&
            (bytes[3].toInt() and 0xff) == 0x47
        ) return QqOfficialMediaFormat.PNG
        if (bytes.size >= 3 && (bytes[0].toInt() and 0xff) == 0xff &&
            (bytes[1].toInt() and 0xff) == 0xd8 && (bytes[2].toInt() and 0xff) == 0xff
        ) return QqOfficialMediaFormat.JPEG
        return null
    }

    fun md5Hex(bytes: ByteArray): String = digestHex("MD5", bytes)

    fun sha1Hex(bytes: ByteArray): String = digestHex("SHA-1", bytes)

    private fun digestHex(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

/** 富媒体合并成功后的 file_info 及其附带信息。 */
internal data class QqOfficialUploadedMedia(
    val fileInfo: String,
    val fileUuid: String? = null,
    val ttlSeconds: Long? = null
)

internal sealed interface QqOfficialMediaTarget {
    data class Group(val groupOpenid: String) : QqOfficialMediaTarget
    data class C2C(val userOpenid: String) : QqOfficialMediaTarget
}

/**
 * QQ 官方富媒体分片上传：upload_prepare → 各分片 PUT → upload_part_finish → files 合并。
 *
 * 单聊与群聊走完全隔离的路径，且不跨会话缓存 file_info。整体受 upload_timeout_ms 约束；
 * 分片 PUT 与 part_finish 对可重试错误按 [QqOfficialRetryPolicy] 有界重试。
 */
internal class QqOfficialMediaService(
    private val api: QqOfficialMessageApi,
    private val config: QqOfficialConfig,
    private val retryPolicy: QqOfficialRetryPolicy = QqOfficialRetryPolicy(config)
) {
    suspend fun uploadGroup(groupOpenid: String, image: AdapterImage): QqOfficialUploadedMedia {
        val payload = QqOfficialMediaSupport.validate(image, config.imageMaxBytes)
        return uploadWithinTimeout(QqOfficialMediaTarget.Group(groupOpenid), payload)
    }

    suspend fun uploadC2C(userOpenid: String, image: AdapterImage): QqOfficialUploadedMedia {
        val payload = QqOfficialMediaSupport.validate(image, config.imageMaxBytes)
        return uploadWithinTimeout(QqOfficialMediaTarget.C2C(userOpenid), payload)
    }

    private suspend fun uploadWithinTimeout(target: QqOfficialMediaTarget, payload: QqOfficialMediaPayload): QqOfficialUploadedMedia {
        val timeout = config.uploadTimeoutMs
        if (timeout <= 0L) throw QqOfficialMediaException("QQ 富媒体上传超时")
        return withTimeoutOrNull(timeout) { upload(target, payload) }
            ?: throw QqOfficialMediaException("QQ 富媒体上传超时")
    }

    private suspend fun upload(target: QqOfficialMediaTarget, payload: QqOfficialMediaPayload): QqOfficialUploadedMedia {
        val prepareBody = JsonObject().apply {
            addProperty("file_type", 1)
            addProperty("file_size", payload.fileSize.toString())
            addProperty("file_name", payload.fileName)
            addProperty("md5", payload.md5)
            addProperty("sha1", payload.sha1)
            addProperty("md5_10m", payload.md5TenMegabytes)
        }
        val prepared = when (target) {
            is QqOfficialMediaTarget.Group -> api.uploadPrepare(target.groupOpenid, prepareBody)
            is QqOfficialMediaTarget.C2C -> api.uploadPrepareC2C(target.userOpenid, prepareBody)
        } ?: throw QqOfficialMediaException("QQ 富媒体 upload_prepare 响应为空")
        val uploadId = QqOfficialJson.stringOrNull(prepared, "upload_id")?.takeIf { it.isNotBlank() }
            ?: throw QqOfficialMediaException("QQ 富媒体 upload_prepare 缺少 upload_id")
        val blockSize = QqOfficialJson.longOrNull(prepared, "block_size")?.takeIf { it > 0 }
            ?: throw QqOfficialMediaException("QQ 富媒体 upload_prepare 缺少 block_size")
        val partsJson = prepared.get("parts")
        if (partsJson == null || !partsJson.isJsonArray) throw QqOfficialMediaException("QQ 富媒体 upload_prepare 缺少 parts")
        val parsedParts = partsJson.asJsonArray.mapIndexedNotNull { position, element ->
            if (!element.isJsonObject) throw QqOfficialMediaException("QQ 富媒体 upload_prepare 的 parts 项无效")
            val part = element.asJsonObject
            val index = QqOfficialJson.intOrNull(part, "index") ?: throw QqOfficialMediaException("QQ 富媒体 upload_prepare 缺少 part index")
            val url = QqOfficialJson.stringOrNull(part, "presigned_url")?.takeIf { it.isNotBlank() }
                ?: throw QqOfficialMediaException("QQ 富媒体 upload_prepare 缺少 presigned_url")
            val partSize = QqOfficialJson.longOrNull(part, "block_size") ?: blockSize
            if (index < 0 || partSize <= 0) throw QqOfficialMediaException("QQ 富媒体 upload_prepare 的 part 无效")
            QqOfficialMediaPart(index, url, partSize)
        }
        if (parsedParts.isEmpty()) throw QqOfficialMediaException("QQ 富媒体 upload_prepare 没有分片")
        val parts = parsedParts.sortedBy { it.index }
        if (parts.map { it.index } != (0 until parts.size).toList()) throw QqOfficialMediaException("QQ 富媒体 upload_prepare 的 part index 不连续")
        val uploadConfig = prepared.getAsJsonObject("upload_config")
        val concurrency = (uploadConfig?.let { QqOfficialJson.intOrNull(it, "concurrency") } ?: 1).coerceAtLeast(1)

        val chunks = sliceParts(payload.bytes, parts, blockSize)
        val semaphore = Semaphore(concurrency)
        coroutineScope {
            chunks.map { chunk ->
                async { semaphore.withPermit { uploadPart(target, uploadId, chunk) } }
            }.awaitAll()
        }

        val mergeBody = JsonObject().apply {
            addProperty("file_type", 1)
            addProperty("srv_send_msg", false)
            addProperty("file_name", payload.fileName)
            addProperty("upload_id", uploadId)
        }
        val merged = when (target) {
            is QqOfficialMediaTarget.Group -> api.mergeFiles(target.groupOpenid, mergeBody)
            is QqOfficialMediaTarget.C2C -> api.mergeFilesC2C(target.userOpenid, mergeBody)
        } ?: throw QqOfficialMediaException("QQ 富媒体 files 合并响应为空")
        val fileInfo = QqOfficialJson.stringOrNull(merged, "file_info")?.takeIf { it.isNotBlank() }
            ?: throw QqOfficialMediaException("QQ 富媒体 files 合并响应缺少 file_info")
        return QqOfficialUploadedMedia(
            fileInfo = fileInfo,
            fileUuid = QqOfficialJson.stringOrNull(merged, "file_uuid"),
            ttlSeconds = QqOfficialJson.longOrNull(merged, "ttl")
        )
    }

    private data class QqOfficialMediaPart(val index: Int, val presignedUrl: String, val size: Long)

    private fun sliceParts(bytes: ByteArray, parts: List<QqOfficialMediaPart>, blockSize: Long): List<Pair<QqOfficialMediaPart, ByteArray>> {
        var offset = 0L
        return parts.map { part ->
            val expected = if (part.size > 0) part.size else blockSize
            val end = minOf(offset + expected, bytes.size.toLong())
            if (end <= offset) throw QqOfficialMediaException("QQ 富媒体分片大小与文件不一致")
            val chunk = bytes.copyOfRange(offset.toInt(), end.toInt())
            offset = end
            part to chunk
        }.also {
            if (offset != bytes.size.toLong()) throw QqOfficialMediaException("QQ 富媒体分片大小与文件不一致")
        }
    }

    private suspend fun uploadPart(target: QqOfficialMediaTarget, uploadId: String, entry: Pair<QqOfficialMediaPart, ByteArray>) {
        val (part, chunk) = entry
        val partMd5 = QqOfficialMediaSupport.md5Hex(chunk)
        retryPolicy.execute {
            api.putPresigned(
                url = part.presignedUrl,
                bytes = chunk,
                contentType = "application/octet-stream",
                timeoutMillis = config.uploadTimeoutMs
            )
        }
        val finishBody = JsonObject().apply {
            addProperty("upload_id", uploadId)
            addProperty("part_index", part.index)
            addProperty("block_size", chunk.size.toString())
            addProperty("md5", partMd5)
        }
        retryPolicy.execute {
            when (target) {
                is QqOfficialMediaTarget.Group -> api.uploadPartFinish(target.groupOpenid, finishBody)
                is QqOfficialMediaTarget.C2C -> api.uploadPartFinishC2C(target.userOpenid, finishBody)
            }
        }
    }
}
