// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject

internal data class QqOfficialGatewayEvent(
    val type: String,
    val data: JsonObject,
    val sequence: Long?,
    val eventId: String?,
    val receivedAtMillis: Long
)

internal sealed interface QqOfficialSessionAction {
    data class SendFrame(val frame: JsonObject) : QqOfficialSessionAction
    data class StartHeartbeat(val intervalMillis: Long) : QqOfficialSessionAction
    data object StopHeartbeat : QqOfficialSessionAction
    data class Dispatch(val event: QqOfficialGatewayEvent) : QqOfficialSessionAction
    data class Reconnect(val clearSession: Boolean, val reason: String) : QqOfficialSessionAction
    data class ProtocolWarning(val message: String) : QqOfficialSessionAction
}

/**
 * QQ 网关会话的纯状态机（不碰 Socket/时间/协程），便于确定性测试。
 *
 * 去重边界：
 * - 同一会话内按序号 s 单调递增，s <= lastSeq 的 dispatch 视为重投丢弃；
 * - 跨会话的重投（同一 msg_id、新序号）不在此处猜测，交给 adapter 的稳定 eventId
 *   与核心的 (botInstanceId,eventId) 去重边界处理。
 */
internal class QqOfficialGatewaySession(
    private val intents: Long,
    private val shard: Int = 0,
    private val shardCount: Int = 1
) {

    private var pendingToken: String? = null
    private var sessionId: String? = null
    private var lastSequence: Long? = null
    private var heartbeatIntervalMillis: Long? = null
    private var awaitingHeartbeatAck = false
    private var authSent = false

    val resumeAvailable: Boolean
        get() = sessionId != null && lastSequence != null

    fun prepareConnection(token: String) {
        require(token.isNotBlank()) { "网关 token 不能为空" }
        pendingToken = token
        authSent = false
        heartbeatIntervalMillis = null
        awaitingHeartbeatAck = false
    }

    /** op 9 或 4006/4007/4009 后清空会话，下次连接发送 identify。 */
    fun resetSession() {
        sessionId = null
        lastSequence = null
        heartbeatIntervalMillis = null
        awaitingHeartbeatAck = false
        authSent = false
    }

    fun handleFrame(text: String, nowMillis: Long): List<QqOfficialSessionAction> {
        val frame = QqOfficialJson.parseObject(text)
            ?: return listOf(QqOfficialSessionAction.ProtocolWarning("网关帧不是 JSON 对象"))
        val op = QqOfficialJson.intOrNull(frame, "op")
            ?: return listOf(QqOfficialSessionAction.ProtocolWarning("网关帧缺少 op"))
        return when (op) {
            OP_HELLO -> handleHello(frame)
            OP_HEARTBEAT_ACK -> {
                awaitingHeartbeatAck = false
                emptyList()
            }
            OP_HEARTBEAT -> {
                awaitingHeartbeatAck = true
                listOf(QqOfficialSessionAction.SendFrame(heartbeatFrame()))
            }
            OP_RECONNECT -> listOf(
                QqOfficialSessionAction.StopHeartbeat,
                QqOfficialSessionAction.Reconnect(clearSession = false, reason = "服务端要求重连")
            )
            OP_INVALID_SESSION -> {
                resetSession()
                listOf(
                    QqOfficialSessionAction.StopHeartbeat,
                    QqOfficialSessionAction.Reconnect(clearSession = true, reason = "服务端判定会话无效")
                )
            }
            OP_DISPATCH -> handleDispatch(frame, nowMillis)
            else -> listOf(QqOfficialSessionAction.ProtocolWarning("忽略未知网关 op=" + op))
        }
    }

    fun onHeartbeatTick(): List<QqOfficialSessionAction> {
        if (awaitingHeartbeatAck) {
            return listOf(
                QqOfficialSessionAction.StopHeartbeat,
                QqOfficialSessionAction.Reconnect(clearSession = false, reason = "心跳 ACK 超时")
            )
        }
        awaitingHeartbeatAck = true
        return listOf(QqOfficialSessionAction.SendFrame(heartbeatFrame()))
    }

    private fun handleHello(frame: JsonObject): List<QqOfficialSessionAction> {
        val data = frame.getAsJsonObject("d")
            ?: return listOf(QqOfficialSessionAction.ProtocolWarning("hello 缺少 d"))
        val interval = QqOfficialJson.longOrNull(data, "heartbeat_interval")
        if (interval == null || interval <= 0L) {
            return listOf(QqOfficialSessionAction.ProtocolWarning("hello 的 heartbeat_interval 无效"))
        }
        heartbeatIntervalMillis = interval
        val actions = ArrayList<QqOfficialSessionAction>(3)
        actions += QqOfficialSessionAction.StartHeartbeat(interval)
        if (!authSent) {
            val token = pendingToken
            if (token == null) {
                actions += QqOfficialSessionAction.ProtocolWarning("尚未准备 token，不能完成鉴权")
            } else {
                authSent = true
                actions += QqOfficialSessionAction.SendFrame(
                    if (resumeAvailable) resumeFrame(token) else identifyFrame(token)
                )
            }
        }
        return actions
    }

    private fun handleDispatch(frame: JsonObject, nowMillis: Long): List<QqOfficialSessionAction> {
        val type = QqOfficialJson.stringOrNull(frame, "t")?.trim().orEmpty()
        if (type.isEmpty()) {
            return listOf(QqOfficialSessionAction.ProtocolWarning("dispatch 缺少 t"))
        }
        val sequence = QqOfficialJson.longOrNull(frame, "s")
        val previous = lastSequence
        if (sequence != null && previous != null && sequence <= previous) {
            return listOf(
                QqOfficialSessionAction.ProtocolWarning(
                    "丢弃序号 " + sequence + " 的重复 dispatch（最后序号 " + previous + "）"
                )
            )
        }
        if (sequence != null) lastSequence = sequence
        val dataElement = frame.get("d")
        val data = if (dataElement != null && dataElement.isJsonObject) dataElement.asJsonObject else JsonObject()
        if (type == "READY") {
            val sid = QqOfficialJson.stringOrNull(data, "session_id")?.trim()
            if (!sid.isNullOrEmpty()) sessionId = sid
        }
        val eventId = QqOfficialJson.stringOrNull(frame, "id")?.takeIf { it.isNotBlank() }
            ?: QqOfficialJson.stringOrNull(data, "id")?.takeIf { it.isNotBlank() }
        return listOf(
            QqOfficialSessionAction.Dispatch(
                QqOfficialGatewayEvent(
                    type = type,
                    data = data,
                    sequence = sequence,
                    eventId = eventId,
                    receivedAtMillis = nowMillis
                )
            )
        )
    }

    private fun identifyFrame(token: String): JsonObject {
        val shardArray = JsonArray().apply {
            add(shard)
            add(shardCount)
        }
        val properties = JsonObject().apply {
            addProperty("\$os", "linux")
            addProperty("\$browser", "plumbot")
            addProperty("\$device", "plumbot")
        }
        val d = JsonObject().apply {
            addProperty("token", "QQBot " + token)
            addProperty("intents", intents)
            add("shard", shardArray)
            add("properties", properties)
        }
        return JsonObject().apply {
            addProperty("op", OP_IDENTIFY)
            add("d", d)
        }
    }

    private fun resumeFrame(token: String): JsonObject {
        val d = JsonObject().apply {
            addProperty("token", "QQBot " + token)
            addProperty("session_id", sessionId)
            addProperty("seq", lastSequence)
        }
        return JsonObject().apply {
            addProperty("op", OP_RESUME)
            add("d", d)
        }
    }

    private fun heartbeatFrame(): JsonObject {
        val seq = lastSequence
        return JsonObject().apply {
            addProperty("op", OP_HEARTBEAT)
            if (seq == null) add("d", JsonNull.INSTANCE) else addProperty("d", seq)
        }
    }

    private companion object {
        const val OP_DISPATCH = 0
        const val OP_HEARTBEAT = 1
        const val OP_IDENTIFY = 2
        const val OP_RESUME = 6
        const val OP_RECONNECT = 7
        const val OP_INVALID_SESSION = 9
        const val OP_HELLO = 10
        const val OP_HEARTBEAT_ACK = 11
    }
}

internal enum class QqOfficialDisconnectAction {
    RESUME,
    RESET_SESSION,
    REFRESH_TOKEN,
    FATAL
}

/** QQ 网关 close code 分类（官方 ws 表）；未知码保守 RESET_SESSION，不再默认 RESUME。 */
internal object QqOfficialCloseCodes {
    fun classify(code: Int): QqOfficialDisconnectAction = when {
        code == 4009 || code == 4008 -> QqOfficialDisconnectAction.RESUME
        code == 4006 || code == 4007 -> QqOfficialDisconnectAction.RESET_SESSION
        code in 4900..4913 -> QqOfficialDisconnectAction.RESET_SESSION
        code == 4001 || code == 4002 || code in 4010..4014 || code == 4914 || code == 4915 || code == 4916 -> QqOfficialDisconnectAction.FATAL
        code == 4004 -> QqOfficialDisconnectAction.REFRESH_TOKEN
        else -> QqOfficialDisconnectAction.RESET_SESSION
    }
}

/**
 * 平台重投边界：同一个稳定平台 ID 只放行一次。核心仍会按 (botInstanceId,eventId)
 * 去重，这里是 adapter 侧第二道保护，避免事件对象在平台重投时被重复处理。
 */
internal class QqOfficialEventDeduper(
    private val ttlMillis: Long = 60 * 60 * 1000L,
    private val maxEntries: Int = 10_000,
    private val clock: () -> Long = System::currentTimeMillis
) {
    init {
        require(ttlMillis > 0L) { "ttlMillis 必须为正数" }
        require(maxEntries > 0) { "maxEntries 必须为正数" }
    }

    private val entries = LinkedHashMap<String, Long>()

    /** true 表示首次出现；空 key 永远返回 false，避免把所有无 ID 事件误判为重复。 */
    fun claim(key: String?): Boolean {
        if (key.isNullOrBlank()) return false
        synchronized(entries) {
            val now = clock()
            purge(now)
            if (entries.containsKey(key)) return false
            if (entries.size >= maxEntries) {
                val oldest = entries.entries.minByOrNull { it.value }
                if (oldest != null) entries.remove(oldest.key)
            }
            entries[key] = now + ttlMillis
            return true
        }
    }

    fun size(): Int = synchronized(entries) { entries.size }

    /** Gives back a reservation whose callback was synchronously refused by the BotUi core. */
    fun release(key: String): Boolean = synchronized(entries) { entries.remove(key) != null }

    fun clear() {
        synchronized(entries) { entries.clear() }
    }

    private fun purge(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= now) iterator.remove()
        }
    }
}

/** 指数退避 + 对称抖动；attempt 从 1 开始。 */
internal class QqOfficialReconnectBackoff(
    private val baseMillis: Long = 1_000L,
    private val maxMillis: Long = 60_000L,
    private val jitterRatio: Double = 0.2,
    private val random: () -> Double = { Math.random() }
) {
    init {
        require(baseMillis > 0L) { "baseMillis 必须为正数" }
        require(maxMillis >= baseMillis) { "maxMillis 不能小于 baseMillis" }
        require(jitterRatio in 0.0..1.0) { "jitterRatio 必须在 0..1" }
    }

    fun delayMillis(attempt: Int): Long {
        val exponent = (attempt - 1).coerceIn(0, 30)
        val raw = (baseMillis.toDouble() * (1L shl exponent).toDouble()).coerceAtMost(maxMillis.toDouble())
        val jitter = 1.0 + ((random().coerceIn(0.0, 1.0) * 2.0 - 1.0) * jitterRatio)
        return (raw * jitter).toLong().coerceAtLeast(0L)
    }
}
