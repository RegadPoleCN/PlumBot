// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformScheduler
import me.regadpole.plumbot.api.platform.PlatformType
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.nio.file.Paths

internal class FakeQqOfficialMessages : QqOfficialMessageApi {
    val groupSends = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val userSends = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val acks = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
    var groupResponse: JsonObject? = JsonObject().apply { addProperty("id", "m-1") }
    val groupResponseQueue = ArrayDeque<JsonObject?>()
    var userResponse: JsonObject? = JsonObject().apply { addProperty("id", "u-1") }
    var groupInfo: JsonObject? = null
    val groupInfoCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
    val groupInfoFailures = ArrayDeque<Throwable>()
    var botStateResponse: JsonObject? = null
    val botStateCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
    val botStateResponses = ArrayDeque<JsonObject?>()
    val botStateFailures = ArrayDeque<Throwable>()
    var memberListResponse: JsonObject? = null
    val memberListCalls = java.util.Collections.synchronizedList(mutableListOf<Triple<String, String?, Int?>>())
    val memberListResponses = ArrayDeque<JsonObject?>()
    val memberListFailures = ArrayDeque<Throwable>()
    var memberResponse: JsonObject? = null
    val memberCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    val memberResponses = ArrayDeque<JsonObject?>()
    val memberFailures = ArrayDeque<Throwable>()
    val panelListCalls = java.util.Collections.synchronizedList(mutableListOf<Triple<String, String?, Int?>>())
    val panelCreateCalls = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
    val panelUpdateCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val menuPutCalls = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
    var panelListResponse: JsonObject? = JsonObject().apply {
        addProperty("is_end", true)
        add("records", com.google.gson.JsonArray())
    }
    val panelListResponses = ArrayDeque<JsonObject?>()
    val panelListFailures = ArrayDeque<Throwable>()
    val panelCreateFailures = ArrayDeque<Throwable>()
    val panelUpdateFailures = ArrayDeque<Throwable>()
    val menuPutFailures = ArrayDeque<Throwable>()
    var sendFailure: Throwable? = null
    var ackFailure: Throwable? = null
    val groupSendAttempts = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val userSendAttempts = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val groupSendFailures = ArrayDeque<Throwable>()
    val userSendFailures = ArrayDeque<Throwable>()

    val groupUploadPrepares = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val userUploadPrepares = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val groupUploadPartFinishes = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val userUploadPartFinishes = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val groupFilesMerges = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val userFilesMerges = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
    val putPresignedCalls = java.util.Collections.synchronizedList(mutableListOf<FakeQqOfficialPresignedCall>())
    val mediaImagePrepares = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
    val mediaImageCompletes = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
    val mediaImageListCalls = java.util.Collections.synchronizedList(mutableListOf<String?>())
    val mediaImageDeletes = java.util.Collections.synchronizedList(mutableListOf<String>())

    var uploadPrepareResponse: JsonObject? = null
    var uploadPartFinishResponse: JsonObject? = null
    var mergeFilesResponse: JsonObject? = null
    var mediaImagePrepareResponse: JsonObject? = null
    var mediaImageCompleteResponse: JsonObject? = null
    val mediaImageListResponses = ArrayDeque<JsonObject>()
    var mediaImageListDefault: JsonObject = JsonObject().apply { add("images", com.google.gson.JsonArray()) }
    var putPresignedResponse: QqOfficialHttpResponse = response(headers = mapOf("ETag" to listOf("deadbeef")))
    val putPresignedFailures = ArrayDeque<Throwable>()
    val mediaImagePrepareFailures = ArrayDeque<Throwable>()
    val mediaImageCompleteFailures = ArrayDeque<Throwable>()
    var deleteMediaImageFailure: Throwable? = null

    override suspend fun sendGroup(groupOpenid: String, body: JsonObject): JsonObject? {
        groupSendAttempts += groupOpenid to body
        groupSendFailures.removeFirstOrNull()?.let { throw it }
        sendFailure?.let { throw it }
        groupSends += groupOpenid to body
        if (groupResponseQueue.isNotEmpty()) return groupResponseQueue.removeFirst()
        return groupResponse
    }

    override suspend fun sendC2C(userOpenid: String, body: JsonObject): JsonObject? {
        userSendAttempts += userOpenid to body
        userSendFailures.removeFirstOrNull()?.let { throw it }
        sendFailure?.let { throw it }
        userSends += userOpenid to body
        return userResponse
    }

    override suspend fun ackInteraction(interactionId: String, code: Int) {
        ackFailure?.let { throw it }
        acks += interactionId to code
    }

    override suspend fun groupInfo(groupOpenid: String): JsonObject? {
        groupInfoCalls += groupOpenid
        groupInfoFailures.removeFirstOrNull()?.let { throw it }
        return groupInfo
    }

    override suspend fun botState(groupOpenid: String): JsonObject? {
        botStateCalls += groupOpenid
        botStateFailures.removeFirstOrNull()?.let { throw it }
        if (botStateResponses.isNotEmpty()) return botStateResponses.removeFirst()
        return botStateResponse
    }

    override suspend fun listMembers(groupOpenid: String, cursor: String?, limit: Int?): JsonObject? {
        memberListCalls += Triple(groupOpenid, cursor, limit)
        memberListFailures.removeFirstOrNull()?.let { throw it }
        if (memberListResponses.isNotEmpty()) return memberListResponses.removeFirst()
        return memberListResponse
    }

    override suspend fun getMember(groupOpenid: String, memberOpenid: String): JsonObject? {
        memberCalls += groupOpenid to memberOpenid
        memberFailures.removeFirstOrNull()?.let { throw it }
        if (memberResponses.isNotEmpty()) return memberResponses.removeFirst()
        return memberResponse
    }

    override suspend fun listPanels(scope: String, cursor: String?, limit: Int?): JsonObject? {
        panelListCalls += Triple(scope, cursor, limit)
        panelListFailures.removeFirstOrNull()?.let { throw it }
        if (panelListResponses.isNotEmpty()) return panelListResponses.removeFirst()
        return panelListResponse
    }

    override suspend fun createPanel(body: JsonObject): JsonObject? {
        panelCreateCalls += body
        panelCreateFailures.removeFirstOrNull()?.let { throw it }
        return JsonObject().apply { addProperty("panel_id", "p-created") }
    }

    override suspend fun updatePanel(panelId: String, body: JsonObject): JsonObject? {
        panelUpdateCalls += panelId to body
        panelUpdateFailures.removeFirstOrNull()?.let { throw it }
        return JsonObject().apply { addProperty("version", 2) }
    }

    override suspend fun putMenu(body: JsonObject): JsonObject? {
        menuPutCalls += body
        menuPutFailures.removeFirstOrNull()?.let { throw it }
        return JsonObject()
    }

    override suspend fun uploadPrepare(groupOpenid: String, body: JsonObject): JsonObject? {
        groupUploadPrepares += groupOpenid to body
        return uploadPrepareResponse
    }

    override suspend fun uploadPartFinish(groupOpenid: String, body: JsonObject): JsonObject? {
        groupUploadPartFinishes += groupOpenid to body
        return uploadPartFinishResponse
    }

    override suspend fun mergeFiles(groupOpenid: String, body: JsonObject): JsonObject? {
        groupFilesMerges += groupOpenid to body
        return mergeFilesResponse
    }

    override suspend fun uploadPrepareC2C(userOpenid: String, body: JsonObject): JsonObject? {
        userUploadPrepares += userOpenid to body
        return uploadPrepareResponse
    }

    override suspend fun uploadPartFinishC2C(userOpenid: String, body: JsonObject): JsonObject? {
        userUploadPartFinishes += userOpenid to body
        return uploadPartFinishResponse
    }

    override suspend fun mergeFilesC2C(userOpenid: String, body: JsonObject): JsonObject? {
        userFilesMerges += userOpenid to body
        return mergeFilesResponse
    }

    override suspend fun putPresigned(url: String, bytes: ByteArray, contentType: String, timeoutMillis: Long): QqOfficialHttpResponse {
        putPresignedCalls += FakeQqOfficialPresignedCall(url, bytes.copyOf(), contentType, timeoutMillis)
        putPresignedFailures.removeFirstOrNull()?.let { throw it }
        return putPresignedResponse
    }

    override suspend fun mediaImagePrepare(body: JsonObject): JsonObject? {
        mediaImagePrepares += body
        mediaImagePrepareFailures.removeFirstOrNull()?.let { throw it }
        return mediaImagePrepareResponse
    }

    override suspend fun mediaImageComplete(body: JsonObject): JsonObject? {
        mediaImageCompletes += body
        mediaImageCompleteFailures.removeFirstOrNull()?.let { throw it }
        return mediaImageCompleteResponse
    }

    override suspend fun listMediaImages(cursor: String?): JsonObject? {
        mediaImageListCalls += cursor
        return if (mediaImageListResponses.isEmpty()) mediaImageListDefault else mediaImageListResponses.removeFirst()
    }

    override suspend fun deleteMediaImage(imageId: String) {
        deleteMediaImageFailure?.let { throw it }
        mediaImageDeletes += imageId
    }
}

internal class FakeQqOfficialPresignedCall(
    val url: String,
    val bytes: ByteArray,
    val contentType: String,
    val timeoutMillis: Long
)


internal class FakeQqOfficialGatewayLoop : QqOfficialGatewayLoop {
    var starts = 0
    var stops = 0

    override fun start(scope: CoroutineScope): Job {
        starts++
        return scope.launch { }
    }

    override fun stop() {
        stops++
    }
}

/** 只实现适配器实际会触及的成员；其余由代理返回类型默认值。 */
internal fun fakePlatformContext(logs: MutableList<String> = mutableListOf(), groups: List<String> = emptyList(), config: PlatformConfig? = null): PlatformContext {
    val emptyConfig = proxyOf<PlatformConfig> { method, _ ->
        when (method.name) {
            "getIdList", "getStringList" -> groups
            else -> when (method.returnType) {
            java.lang.String::class.java -> null
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            else -> null
            }
        }
    }
    return proxyOf<PlatformContext> { method, args ->
        when (method.name) {
            "getConfig", "getDatasource", "config", "datasource" -> config ?: emptyConfig
            "dataDirectory" -> Paths.get("build/tmp/qqofficial-test")
            "platformType" -> PlatformType.BUKKIT
            "log" -> { logs += (args?.getOrNull(1) as? String).orEmpty(); null }
            "isPluginAvailable" -> true
            "toString" -> "FakePlatformContext"
            "hashCode" -> 0
            "equals" -> false
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Double.TYPE -> 0.0
                else -> null
            }
        }
    }
}

private inline fun <reified T> proxyOf(
    crossinline resolve: (java.lang.reflect.Method, Array<out Any?>?) -> Any?
): T {
    val handler = java.lang.reflect.InvocationHandler { _, method, args -> resolve(method, args) }
    @Suppress("UNCHECKED_CAST")
    return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler) as T
}
