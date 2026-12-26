// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import me.regadpole.plumbot.bot.ui.spi.AdapterImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialMarkdownImageTest {

    private val clock0 = 1_800_000_000_000L
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6, 7, 8, 9)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3, 4, 5)
    private val gif = "GIF89a".toByteArray() + byteArrayOf(1, 2, 3)
    private val webp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray() + byteArrayOf(1, 2)

    private val tokenUrl = "qqbot-media://image/v1/token-1"

    private fun smallConfig(maxBytes: Int = 4096) = apiConfig().copy(imageMaxBytes = maxBytes)

    private fun newService(
        api: QqOfficialMessageApi,
        config: QqOfficialConfig = smallConfig(),
        clock: () -> Long = { clock0 },
        cache: QqOfficialMarkdownImageCache = QqOfficialMarkdownImageCache(clock),
        warnings: MutableList<String> = mutableListOf()
    ): QqOfficialMarkdownImageService = QqOfficialMarkdownImageService(
        api, config, clock, cache,
        QqOfficialRetryPolicy(config, { }, { 0.5 }),
        onWarning = { warnings += it }
    )

    private fun successfulApi(bytes: ByteArray): FakeQqOfficialMessages = FakeQqOfficialMessages().also {
        it.mediaImagePrepareResponse = json("""{"upload_id":"upload-1","presigned_url":"https://upload.example/pre","expires_in":600}""")
        it.putPresignedResponse = response(headers = mapOf("ETag" to listOf(QqOfficialMediaSupport.md5Hex(bytes))))
        it.mediaImageCompleteResponse = json("""{"image_id":"img-1","url":"$tokenUrl","ttl":7776000}""")
    }

    private fun apiError(code: Int) = QqOfficialApiException(
        QqOfficialApiError(400, code, "error", QqOfficialErrorDisposition.PERMANENT)
    )

    @Test
    fun recognizesPngJpegGifWebpByMagicAndSetsContentType(): Unit = runBlocking {
        val cases = listOf(png to "image/png" to "png", jpeg to "image/jpeg" to "jpg", gif to "image/gif" to "gif", webp to "image/webp" to "webp")
        for ((pair, ext) in cases) {
            val (bytes, contentType) = pair
            val api = successfulApi(bytes)
            val reference = newService(api).resolve(AdapterImage.Bytes(bytes))
            assertEquals("qqbot-media://image/v1/token-1", reference.url)
            val body = api.mediaImagePrepares.single()
            assertEquals(contentType, body.get("content_type").asString)
            assertEquals("plumbot-mdimg-" + QqOfficialMediaSupport.md5Hex(bytes) + "." + ext, body.get("file_name").asString)
        }
    }

    @Test
    fun prepareBodyHasExactKeysAndLowercaseHashesAsNumberSize(): Unit = runBlocking {
        val api = successfulApi(png)
        newService(api).resolve(AdapterImage.Bytes(png))
        val body = api.mediaImagePrepares.single()
        assertEquals(setOf("file_name", "file_size", "content_type", "md5", "sha1"), body.keySet())
        assertTrue(body.get("file_size").asJsonPrimitive.isNumber)
        assertEquals(png.size, body.get("file_size").asInt)
        assertEquals(QqOfficialMediaSupport.md5Hex(png), body.get("md5").asString)
        assertEquals(QqOfficialMediaSupport.sha1Hex(png), body.get("sha1").asString)
        assertTrue(body.get("md5").asString.all { it in "0123456789abcdef" })
        assertTrue(body.get("sha1").asString.all { it in "0123456789abcdef" })
    }

    @Test
    fun sizeBoundaryUsesMinOfConfiguredAndTenMiB(): Unit = runBlocking {
        val exact = png + ByteArray(4096 - png.size) { 1 }
        val api = successfulApi(exact)
        newService(api, smallConfig(4096)).resolve(AdapterImage.Bytes(exact))
        assertEquals(1, api.mediaImagePrepares.size)
        assertFailsWith<QqOfficialMarkdownImageException> { newService(successfulApi(exact), smallConfig(4095)).resolve(AdapterImage.Bytes(exact)) }

        val overTenMiB = ByteArray((QqOfficialMediaSupport.MEDIA_IMAGE_MAX_BYTES + 1).toInt())
        overTenMiB[0] = 0x89.toByte(); overTenMiB[1] = 0x50; overTenMiB[2] = 0x4E; overTenMiB[3] = 0x47
        val tooBigApi = successfulApi(overTenMiB)
        assertFailsWith<QqOfficialMarkdownImageException> {
            newService(tooBigApi, apiConfig().copy(imageMaxBytes = QqOfficialConfig.MAX_IMAGE_MAX_BYTES)).resolve(AdapterImage.Bytes(overTenMiB))
        }
        assertTrue(tooBigApi.mediaImagePrepares.isEmpty())
    }

    @Test
    fun rejectsUnsupportedMagic(): Unit = runBlocking {
        val api = successfulApi(png)
        assertFailsWith<QqOfficialMarkdownImageException> { newService(api).resolve(AdapterImage.Bytes(byteArrayOf(1, 2, 3, 4))) }
        assertTrue(api.mediaImagePrepares.isEmpty())
    }

    @Test
    fun presignedPutSendsOriginalBytesContentTypeAndTimeout(): Unit = runBlocking {
        val api = successfulApi(png)
        newService(api).resolve(AdapterImage.Bytes(png))
        val call = api.putPresignedCalls.single()
        assertEquals("https://upload.example/pre", call.url)
        assertTrue(call.bytes.contentEquals(png))
        assertEquals("image/png", call.contentType)
        assertEquals(smallConfig().uploadTimeoutMs, call.timeoutMillis)
    }

    @Test
    fun etagMustMatchMd5AndAcceptQuotesOrWeakPrefix(): Unit = runBlocking {
        val bad = successfulApi(png)
        bad.putPresignedResponse = response(headers = mapOf("ETag" to listOf("not-the-md5")))
        val e = assertFailsWith<QqOfficialMarkdownImageException> { newService(bad).resolve(AdapterImage.Bytes(png)) }
        assertTrue(e.message.orEmpty().contains("ETag"))
        assertTrue(bad.mediaImageCompletes.isEmpty())

        val md5 = QqOfficialMediaSupport.md5Hex(png)
        val quoted = successfulApi(png)
        quoted.putPresignedResponse = response(headers = mapOf("ETag" to listOf("\"" + md5 + "\"")))
        newService(quoted).resolve(AdapterImage.Bytes(png))

        val weak = successfulApi(png)
        weak.putPresignedResponse = response(headers = mapOf("ETag" to listOf("W/\"" + md5 + "\"")))
        assertFalse(newService(weak).resolve(AdapterImage.Bytes(png)).reused)
    }

    @Test
    fun completeSendsOnlyUploadIdAndMd5AndValidatesResult(): Unit = runBlocking {
        val api = successfulApi(png)
        val ref = newService(api).resolve(AdapterImage.Bytes(png))
        val body = api.mediaImageCompletes.single()
        assertEquals(setOf("upload_id", "md5"), body.keySet())
        assertEquals("upload-1", body.get("upload_id").asString)
        assertEquals(QqOfficialMediaSupport.md5Hex(png), body.get("md5").asString)
        assertEquals("img-1", ref.imageId)
        assertEquals(clock0 + 7_776_000_000L, ref.expiresAtMillis)
        assertFalse(ref.reused)

        val badUrl = successfulApi(png)
        badUrl.mediaImageCompleteResponse = json("""{"image_id":"img-1","url":"https://evil.example/x","ttl":7776000}""")
        assertFailsWith<QqOfficialMarkdownImageException> { newService(badUrl).resolve(AdapterImage.Bytes(png)) }

        val noTtl = successfulApi(png)
        noTtl.mediaImageCompleteResponse = json("""{"image_id":"img-1","url":"$tokenUrl"}""")
        assertFailsWith<QqOfficialMarkdownImageException> { newService(noTtl).resolve(AdapterImage.Bytes(png)) }
    }

    @Test
    fun markdownAltNormalizationAndEscaping() {
        assertEquals("![图片]($tokenUrl)", QqOfficialMarkdownImageMarkup.render(null, tokenUrl))
        assertEquals("![图片]($tokenUrl)", QqOfficialMarkdownImageMarkup.render("  ", tokenUrl))
        assertEquals("a b", QqOfficialMarkdownImageMarkup.normalizedAlt(" a\n\t b "))
        assertEquals("a\\[b\\]\\#c\\\\d", QqOfficialMarkdownImageMarkup.escapeAlt("a[b]#c\\d"))
        assertEquals("![a\\[b\\]\\#c\\\\d]($tokenUrl)", QqOfficialMarkdownImageMarkup.render("a[b]#c\\d", tokenUrl))
        assertFailsWith<QqOfficialMarkdownImageException> { QqOfficialMarkdownImageMarkup.render("x", "https://example.com/a.png") }
        assertTrue(QqOfficialMarkdownImageMarkup.isValidUrl(tokenUrl))
        assertFalse(QqOfficialMarkdownImageMarkup.isValidUrl("qqbot-media://image/v1/a b"))
    }

    @Test
    fun cacheHasTwentyFourHourSafetyMarginAndSlidingReference() {
        var now = 0L
        val cache = QqOfficialMarkdownImageCache({ now }, safetyMarginMillis = 100)
        val key = QqOfficialMarkdownImageKey("m", "s", 1)
        cache.put(key, QqOfficialMarkdownImageCached("i", tokenUrl, 1000, 1000))
        now = 899
        assertNotNull(cache.get(key))
        now = 900
        assertNull(cache.get(key))
        assertEquals(0, cache.size())

        now = 0
        cache.put(key, QqOfficialMarkdownImageCached("i", tokenUrl, 10, 10_000))
        now = 500
        cache.markReferenced(key, 10)
        assertEquals(10_500, cache.get(key)?.expiresAtMillis)
    }

    @Test
    fun cacheKeyIncludesAllThreeComponents() {
        val cache = QqOfficialMarkdownImageCache({ 0 }, safetyMarginMillis = 0)
        val k = QqOfficialMarkdownImageKey("m", "s", 1)
        cache.put(k, QqOfficialMarkdownImageCached("i", tokenUrl, 60, 60_000))
        assertNotNull(cache.get(k))
        assertNull(cache.get(k.copy(md5 = "x")))
        assertNull(cache.get(k.copy(sha1 = "x")))
        assertNull(cache.get(k.copy(fileSize = 2)))
    }

    @Test
    fun claimExistingMatchesOwnFilePrefixWithoutPrepare(): Unit = runBlocking {
        val md5 = QqOfficialMediaSupport.md5Hex(png)
        val now = clock0
        val image = JsonObject().apply {
            addProperty("image_id", "img-old")
            addProperty("url", "qqbot-media://image/v1/old-token")
            addProperty("file_name", "plumbot-mdimg-" + md5 + ".png")
            addProperty("expires_at", now / 1000 + 7_776_000)
        }
        val api = FakeQqOfficialMessages()
        api.mediaImageListDefault = JsonObject().apply { add("images", JsonArray().apply { add(image) }) }
        val ref = newService(api).resolve(AdapterImage.Bytes(png))
        assertTrue(ref.reused)
        assertEquals("img-old", ref.imageId)
        assertEquals("qqbot-media://image/v1/old-token", ref.url)
        assertTrue(api.mediaImagePrepares.isEmpty())
        assertEquals(listOf<String?>(null), api.mediaImageListCalls)
    }

    @Test
    fun expiredClaimFallsBackToFreshUpload(): Unit = runBlocking {
        val md5 = QqOfficialMediaSupport.md5Hex(png)
        val image = JsonObject().apply {
            addProperty("image_id", "img-expired")
            addProperty("url", "qqbot-media://image/v1/old")
            addProperty("file_name", "plumbot-mdimg-" + md5 + ".png")
            addProperty("expires_at", clock0 / 1000 - 1)
        }
        val api = successfulApi(png)
        api.mediaImageListDefault = JsonObject().apply { add("images", JsonArray().apply { add(image) }) }
        val ref = newService(api).resolve(AdapterImage.Bytes(png))
        assertFalse(ref.reused)
        assertEquals(1, api.mediaImagePrepares.size)
    }

    @Test
    fun mediaImageErrorsAreTerminalAndDoNotRetry(): Unit = runBlocking {
        for (code in listOf(40035001, 40035002, 40035003, 40035006, 40035007, 40035008, 40035009, 40035010)) {
            assertEquals(QqOfficialErrorDisposition.PERMANENT, QqOfficialErrorClassifier.dispositionOfCode(code), "code " + code)
        }
        val api = successfulApi(png)
        api.mediaImagePrepareFailures.add(apiError(40035006))
        assertFailsWith<QqOfficialApiException> { newService(api).resolve(AdapterImage.Bytes(png)) }
        assertEquals(1, api.mediaImagePrepares.size)
    }

    @Test
    fun invalidCachedImageCodeLeavesCacheEmpty(): Unit = runBlocking {
        val api = successfulApi(png)
        api.mediaImagePrepareFailures.add(apiError(40035008))
        assertFailsWith<QqOfficialApiException> { newService(api).resolve(AdapterImage.Bytes(png)) }
        assertEquals(1, api.mediaImagePrepares.size)
        assertEquals(0, newService(api).cache.size())
    }

    @Test
    fun quotaErrorDeletesOnlyOwnOldestAndRetriesOnce(): Unit = runBlocking {
        val now = clock0
        fun entry(id: String, name: String, createdAt: Long) = JsonObject().apply {
            addProperty("image_id", id)
            addProperty("url", tokenUrl)
            addProperty("file_name", name)
            addProperty("created_at", createdAt)
            addProperty("expires_at", now / 1000 + 100000)
        }
        val api = successfulApi(png)
        api.mediaImagePrepareFailures.add(apiError(40035007))
        api.mediaImageListDefault = JsonObject().apply {
            add("images", JsonArray().apply {
                add(entry("img-other", "other.png", 1))
                add(entry("img-own-new", "plumbot-mdimg-new.png", 20))
                add(entry("img-own-old", "plumbot-mdimg-old.png", 10))
            })
        }
        val ref = newService(api).resolve(AdapterImage.Bytes(png))
        assertEquals("img-1", ref.imageId)
        assertEquals(listOf("img-own-old"), api.mediaImageDeletes)
        assertEquals(2, api.mediaImagePrepares.size)
    }

    @Test
    fun quotaReclaimIsAttemptedAtMostOnce(): Unit = runBlocking {
        fun entry(id: String) = JsonObject().apply {
            addProperty("image_id", id)
            addProperty("url", tokenUrl)
            addProperty("file_name", "plumbot-mdimg-old.png")
            addProperty("created_at", 1)
        }
        val api = successfulApi(png)
        api.mediaImagePrepareFailures.add(apiError(40035007))
        api.mediaImagePrepareFailures.add(apiError(40035007))
        api.mediaImageListDefault = JsonObject().apply { add("images", JsonArray().apply { add(entry("img-own-old")) }) }
        assertFailsWith<QqOfficialApiException> { newService(api).resolve(AdapterImage.Bytes(png)) }
        assertEquals(2, api.mediaImagePrepares.size)
        assertEquals(1, api.mediaImageDeletes.size)
    }

    @Test
    fun deleteQuietlyInvalidatesCacheAndSwallowsFailuresWithWarning(): Unit = runBlocking {
        val api = successfulApi(png)
        val service = newService(api)
        val ref = service.resolve(AdapterImage.Bytes(png))
        assertEquals(1, service.cache.size())
        service.deleteQuietly(ref)
        assertEquals(listOf("img-1"), api.mediaImageDeletes)
        assertEquals(0, service.cache.size())

        val warnings = mutableListOf<String>()
        val service2 = newService(api, warnings = warnings)
        val ref2 = service2.resolve(AdapterImage.Bytes(png))
        api.deleteMediaImageFailure = RuntimeException("boom")
        service2.deleteQuietly(ref2)
        assertTrue(warnings.single().contains("清理失败"))
        assertEquals(0, service2.cache.size())
    }
}
