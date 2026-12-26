// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QqOfficialMediaTest {

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6, 7, 8)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3, 4)

    private fun service(api: FakeQqOfficialMessages, config: QqOfficialConfig = apiConfig()) =
        QqOfficialMediaService(api, config, QqOfficialRetryPolicy(config, { }, { 0.5 }))

    private fun prepare(uploadId: String, blockSize: Long, parts: List<Triple<Int, String, Long>>, concurrency: Int = 1): JsonObject {
        val root = JsonObject()
        root.addProperty("upload_id", uploadId)
        root.addProperty("block_size", blockSize.toString())
        val arr = com.google.gson.JsonArray()
        for ((index, url, size) in parts) {
            val p = JsonObject()
            p.addProperty("index", index)
            p.addProperty("presigned_url", url)
            p.addProperty("block_size", size.toString())
            arr.add(p)
        }
        root.add("parts", arr)
        val cfg = JsonObject()
        cfg.addProperty("concurrency", concurrency)
        root.add("upload_config", cfg)
        return root
    }

    private fun happyApi(bytes: ByteArray = png): FakeQqOfficialMessages {
        val api = FakeQqOfficialMessages()
        api.uploadPrepareResponse = prepare("up-1", bytes.size.toLong(), listOf(Triple(0, "https://upload.example/p0", bytes.size.toLong())))
        api.mergeFilesResponse = json("""{"file_info":"file-info-1","file_uuid":"fu-1","ttl":7200}""")
        return api
    }

    @Test
    fun pngAndJpegAreDetectedByMagicNotExtension() {
        val p = QqOfficialMediaSupport.validate(AdapterImage.Bytes(png), 1024)
        assertEquals(QqOfficialMediaFormat.PNG, p.format)
        assertEquals("image/png", p.contentType)
        assertEquals("png", p.format.extension)
        assertEquals("image.png", p.fileName)
        assertEquals(png.size.toLong(), p.fileSize)

        val j = QqOfficialMediaSupport.validate(AdapterImage.Bytes(jpeg), 1024)
        assertEquals(QqOfficialMediaFormat.JPEG, j.format)
        assertEquals("image/jpeg", j.contentType)
        assertEquals("image.jpg", j.fileName)
    }

    @Test
    fun localFileKeepsItsNameAndBytes() {
        val dir = Files.createTempDirectory("qq-media-test")
        val file = dir.resolve("photo.png").toFile()
        file.writeBytes(png)
        try {
            val p = QqOfficialMediaSupport.validate(AdapterImage.LocalFile(file), 1024)
            assertEquals("photo.png", p.fileName)
            assertContentEquals(png, p.bytes)
        } finally {
            file.delete()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsEmptyNonImageAndOversize() {
        assertFailsWith<QqOfficialMediaException> { QqOfficialMediaSupport.validate(AdapterImage.Bytes(byteArrayOf()), 1024) }
        assertFailsWith<QqOfficialMediaException> { QqOfficialMediaSupport.validate(AdapterImage.Bytes(byteArrayOf(1, 2, 3, 4, 5)), 1024) }
        assertFailsWith<QqOfficialMediaException> { QqOfficialMediaSupport.validate(AdapterImage.Bytes(png), png.size - 1) }
        // 边界：= 上限通过，+1 拒绝。
        val exact = QqOfficialMediaSupport.validate(AdapterImage.Bytes(png), png.size)
        assertEquals(png.size, exact.bytes.size)
        assertFailsWith<QqOfficialMediaException> { QqOfficialMediaSupport.validate(AdapterImage.Bytes(png + 0), png.size) }
    }

    @Test
    fun hashesIncludeMd5TenMegabytesPrefix() {
        val big = ByteArray(QqOfficialMediaSupport.MD5_TEN_MEGABYTES_BYTES + 17)
        big[0] = 0x89.toByte(); big[1] = 0x50; big[2] = 0x4E; big[3] = 0x47
        for (i in 4 until big.size) big[i] = (i % 251).toByte()
        val p = QqOfficialMediaSupport.validate(AdapterImage.Bytes(big), QqOfficialConfig.MAX_IMAGE_MAX_BYTES)
        assertEquals(QqOfficialMediaSupport.md5Hex(big), p.md5)
        assertEquals(QqOfficialMediaSupport.sha1Hex(big), p.sha1)
        assertEquals(QqOfficialMediaSupport.md5Hex(big.copyOfRange(0, QqOfficialMediaSupport.MD5_TEN_MEGABYTES_BYTES)), p.md5TenMegabytes)
        assertEquals(32, p.md5.length)
        assertEquals(40, p.sha1.length)
        assertTrue(p.md5.all { it in "0123456789abcdef" })
        assertTrue(p.sha1.all { it in "0123456789abcdef" })
    }

    @Test
    fun uploadPrepareHasExactShapeAndHashes(): Unit = runBlocking {
        val bytes = png + ByteArray(5)
        val api = happyApi(bytes)
        val result = service(api).uploadGroup("group-open-1", AdapterImage.Bytes(bytes))
        assertEquals("file-info-1", result.fileInfo)
        assertEquals("fu-1", result.fileUuid)
        assertEquals(7200L, result.ttlSeconds)

        val (target, body) = api.groupUploadPrepares.single()
        assertEquals("group-open-1", target)
        assertEquals(setOf("file_type", "file_size", "file_name", "md5", "sha1", "md5_10m"), body.keySet())
        assertEquals(1, body.get("file_type").asInt)
        assertTrue(body.get("file_size").asJsonPrimitive.isString)
        assertEquals(bytes.size.toString(), body.get("file_size").asString)
        assertEquals("image.png", body.get("file_name").asString)
        assertEquals(QqOfficialMediaSupport.md5Hex(bytes), body.get("md5").asString)
        assertEquals(QqOfficialMediaSupport.sha1Hex(bytes), body.get("sha1").asString)
        assertEquals(QqOfficialMediaSupport.md5Hex(bytes.copyOfRange(0, minOf(bytes.size, QqOfficialMediaSupport.MD5_TEN_MEGABYTES_BYTES))), body.get("md5_10m").asString)
        assertTrue(api.userUploadPrepares.isEmpty())
    }

    @Test
    fun multipartUploadSlicesBytesAndSendsPartFinishAndMerge(): Unit = runBlocking {
        val bytes = png + ByteArray(5) // 17 bytes, 6 + 6 + 5
        val api = FakeQqOfficialMessages()
        api.uploadPrepareResponse = prepare(
            "up-multi", 6,
            listOf(Triple(0, "https://upload.example/a", 6), Triple(1, "https://upload.example/b", 6), Triple(2, "https://upload.example/c", 6)),
            concurrency = 2
        )
        api.mergeFilesResponse = json("""{"file_info":"fi","ttl":1}""")
        service(api).uploadGroup("g1", AdapterImage.Bytes(bytes))

        assertEquals(3, api.putPresignedCalls.size)
        val got = api.putPresignedCalls.map { it.bytes.toList() }.toSet()
        assertEquals(setOf(bytes.copyOfRange(0, 6).toList(), bytes.copyOfRange(6, 12).toList(), bytes.copyOfRange(12, 17).toList()), got)
        assertTrue(api.putPresignedCalls.all { it.contentType == "application/octet-stream" })
        assertTrue(api.putPresignedCalls.all { it.timeoutMillis == apiConfig().uploadTimeoutMs })
        assertTrue(api.putPresignedCalls.map { it.url }.toSet() == setOf("https://upload.example/a", "https://upload.example/b", "https://upload.example/c"))

        assertEquals(3, api.groupUploadPartFinishes.size)
        for ((_, body) in api.groupUploadPartFinishes) {
            assertEquals(setOf("upload_id", "part_index", "block_size", "md5"), body.keySet())
            assertEquals("up-multi", body.get("upload_id").asString)
            assertTrue(body.get("block_size").asJsonPrimitive.isString)
            val idx = body.get("part_index").asInt
            assertTrue(body.get("md5").asString == QqOfficialMediaSupport.md5Hex(api.putPresignedCalls.first { it.url.endsWith("abc"[idx].toString()) }.bytes))
        }
        val merge = api.groupFilesMerges.single().second
        assertEquals(setOf("file_type", "srv_send_msg", "file_name", "upload_id"), merge.keySet())
        assertEquals(1, merge.get("file_type").asInt)
        assertFalse(merge.get("srv_send_msg").asBoolean)
        assertEquals("image.png", merge.get("file_name").asString)
        assertEquals("up-multi", merge.get("upload_id").asString)
    }

    @Test
    fun c2cUsesItsOwnPathAndOpenid(): Unit = runBlocking {
        val api = happyApi()
        service(api).uploadC2C("user-open-2", AdapterImage.Bytes(png))
        assertEquals("user-open-2", api.userUploadPrepares.single().first)
        assertEquals("user-open-2", api.userUploadPartFinishes.single().first)
        assertEquals("user-open-2", api.userFilesMerges.single().first)
        assertTrue(api.groupUploadPrepares.isEmpty())
        assertTrue(api.groupUploadPartFinishes.isEmpty())
        assertTrue(api.groupFilesMerges.isEmpty())
    }

    @Test
    fun aPartFailureStopsBeforeMerge(): Unit = runBlocking {
        val api = happyApi()
        api.putPresignedFailures.add(QqOfficialApiException(QqOfficialApiError(400, 850018, "bad", QqOfficialErrorDisposition.PERMANENT)))
        assertFailsWith<QqOfficialApiException> { service(api).uploadGroup("g", AdapterImage.Bytes(png)) }
        assertTrue(api.groupFilesMerges.isEmpty())
        assertTrue(api.groupUploadPartFinishes.isEmpty())
    }

    @Test
    fun missingFileInfoFailsLoudly(): Unit = runBlocking {
        val api = happyApi()
        api.mergeFilesResponse = JsonObject()
        val e = assertFailsWith<QqOfficialMediaException> { service(api).uploadGroup("g", AdapterImage.Bytes(png)) }
        assertTrue(e.message.orEmpty().contains("file_info"))
    }

    @Test
    fun transientPutFailureIsRetriedWithSamePartBytes(): Unit = runBlocking {
        val api = happyApi()
        api.putPresignedFailures.add(QqOfficialTransportException("flaky"))
        val config = apiConfig().copy(retryMaxAttempts = 3, retryBaseDelayMs = 1, retryMaxDelayMs = 1, retryJitterRatio = 0.0)
        service(api, config).uploadGroup("g", AdapterImage.Bytes(png))
        assertEquals(2, api.putPresignedCalls.size)
        assertContentEquals(png, api.putPresignedCalls[0].bytes)
        assertContentEquals(png, api.putPresignedCalls[1].bytes)
        assertEquals(1, api.groupUploadPartFinishes.size)
    }

    @Test
    fun mediaErrorCodesAreTerminalUnderGeneralRule() {
        for (code in listOf(850018, 850019, 850026, 850031, 850027, 40093001, 40093002)) {
            assertEquals(QqOfficialErrorDisposition.PERMANENT, QqOfficialErrorClassifier.dispositionOfCode(code), "code $code")
        }
    }

    @Test
    fun uploadTimeoutIsReportedAsMediaException(): Unit = runBlocking {
        val api = FakeQqOfficialMessages()
        val config = apiConfig().copy(uploadTimeoutMs = 0)
        val e = assertFailsWith<QqOfficialMediaException> { service(api, config).uploadGroup("g", AdapterImage.Bytes(png)) }
        assertTrue(e.message.orEmpty().contains("超时"))
    }
}
