// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.regadpole.plumbot.internal.HealthCounters
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal sealed interface QqOfficialGatewayState {
    data object CONNECTING : QqOfficialGatewayState
    data object ONLINE : QqOfficialGatewayState
    data class RETRYING(val attempt: Int, val reason: String) : QqOfficialGatewayState
    data class FAILED(val reason: String) : QqOfficialGatewayState
    data object STOPPED : QqOfficialGatewayState
}

internal interface QqOfficialSocket {
    fun sendText(text: String): Boolean
    fun close(code: Int, reason: String)
}

internal sealed interface QqOfficialSocketEvent {
    data object Open : QqOfficialSocketEvent
    data class Text(val text: String) : QqOfficialSocketEvent
    data class Closed(val code: Int, val reason: String) : QqOfficialSocketEvent
    data class Failed(val cause: Throwable) : QqOfficialSocketEvent
}

internal fun interface QqOfficialSocketFactory {
    suspend fun connect(url: String, onEvent: (QqOfficialSocketEvent) -> Unit): QqOfficialSocket

    /** 释放工厂持有的共享资源；默认无操作，供测试 fake 使用。 */
    fun close() {}
}

/** JDK WebSocket 实现；只支持 wss（网关 url 已由 OpenApi 校验）。 */
internal class JdkQqOfficialSocketFactory(
    private val connectTimeoutMillis: Long
) : QqOfficialSocketFactory {

    /** 一个工厂只建一个 HttpClient，所有重连复用同一实例。 */
    internal val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(connectTimeoutMillis))
        .build()
    private val closed = AtomicBoolean(false)

    override suspend fun connect(
        url: String,
        onEvent: (QqOfficialSocketEvent) -> Unit
    ): QqOfficialSocket = withContext(Dispatchers.IO) {
        if (closed.get()) throw QqOfficialTransportException("网关 SocketFactory 已关闭")
        try {
            val listener = JdkListener(onEvent)
            val webSocket = httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMillis))
                .buildAsync(URI(url), listener)
                .get()
            JdkSocket(webSocket)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("连接 QQ 网关被中断")
        } catch (e: Exception) {
            throw QqOfficialTransportException("连接 QQ 网关失败：" + (e.message ?: e.javaClass.simpleName), e)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            httpClient.close()
        }
    }

    private class JdkListener(
        private val onEvent: (QqOfficialSocketEvent) -> Unit
    ) : WebSocket.Listener {

        private val textBuffer = StringBuilder()
        private val terminated = AtomicBoolean(false)

        override fun onOpen(webSocket: WebSocket) {
            onEvent(QqOfficialSocketEvent.Open)
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            textBuffer.append(data)
            if (last) {
                val text = textBuffer.toString()
                textBuffer.setLength(0)
                onEvent(QqOfficialSocketEvent.Text(text))
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            if (terminated.compareAndSet(false, true)) {
                onEvent(QqOfficialSocketEvent.Closed(statusCode, reason))
            }
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            if (terminated.compareAndSet(false, true)) {
                onEvent(QqOfficialSocketEvent.Failed(error))
            }
        }
    }

    private class JdkSocket(private val webSocket: WebSocket) : QqOfficialSocket {
        override fun sendText(text: String): Boolean =
            try {
                webSocket.sendText(text, true)
                true
            } catch (_: RuntimeException) {
                false
            }

        override fun close(code: Int, reason: String) {
            try {
                webSocket.sendClose(code, reason).exceptionally { _ ->
                    webSocket.abort()
                    null
                }
            } catch (_: RuntimeException) {
                webSocket.abort()
            }
        }
    }
}

/**
 * 网关连接循环：hello/心跳/ACK/identify/resume/op7/op9/close code 分类与指数退避。
 *
 * 状态机本身在 [QqOfficialGatewaySession]；这里只负责 Socket 生命周期与协程调度。
 * 事件回调在网关协程内串行执行，回调异常被隔离，不影响后续连接。
 */
internal class QqOfficialGateway(
    private val session: QqOfficialGatewaySession,
    private val socketFactory: QqOfficialSocketFactory,
    private val gatewayUrlProvider: suspend () -> String,
    private val tokenProvider: suspend (forceRefresh: Boolean) -> String,
    private val onEvent: (QqOfficialGatewayEvent) -> Unit,
    private val onState: (QqOfficialGatewayState) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val backoff: QqOfficialReconnectBackoff = QqOfficialReconnectBackoff(),
    private val delayMillis: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> Long = System::currentTimeMillis,
    private val maxAuthFailures: Int = 3
) {

    private val gson = Gson()
    private val stopped = AtomicBoolean(true)
    private val socketFactoryClosed = AtomicBoolean(false)
    private val socketRef = AtomicReference<QqOfficialSocket?>(null)
    private var job: Job? = null

    fun start(scope: CoroutineScope): Job {
        if (!stopped.compareAndSet(true, false)) {
            return job ?: scope.launch { }
        }
        val started = scope.launch { runLoop(this) }
        job = started
        return started
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        socketRef.getAndSet(null)?.close(1000, "PlumBot stopping")
        closeSocketFactory()
        job?.cancel()
    }

    private fun closeSocketFactory() {
        if (socketFactoryClosed.compareAndSet(false, true)) {
            try { socketFactory.close() } catch (_: Exception) { }
        }
    }

    private sealed interface LoopSignal {
        data class Socket(val event: QqOfficialSocketEvent) : LoopSignal
        data object HeartbeatTick : LoopSignal
    }

    private suspend fun runLoop(scope: CoroutineScope) {
        var attempts = 0
        var authFailures = 0
        var forceTokenRefresh = false
        try {
            while (!stopped.get()) {
                notifyState(QqOfficialGatewayState.CONNECTING)
                var socket: QqOfficialSocket? = null
                var heartbeatJob: Job? = null
                var reconnectRequested = false
                var fatal = false
                var clearSession = false
                var refreshToken = forceTokenRefresh
                var reason = "连接已关闭"
                forceTokenRefresh = false
                val channel = Channel<LoopSignal>(Channel.UNLIMITED)

                fun stopHeartbeat() {
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                }

                fun startHeartbeat(intervalMillis: Long) {
                    stopHeartbeat()
                    heartbeatJob = scope.launch {
                        while (isActive) {
                            delay(intervalMillis)
                            channel.trySend(LoopSignal.HeartbeatTick)
                        }
                    }
                }

                try {
                    val gatewayUrl = gatewayUrlProvider()
                    val token = tokenProvider(refreshToken)
                    session.prepareConnection(token)
                    try {
                        socket = socketFactory.connect(gatewayUrl) { event ->
                            channel.trySend(LoopSignal.Socket(event))
                        }
                    } catch (e: QqOfficialTransportException) {
                        reconnectRequested = true
                        reason = e.message ?: "网关连接失败"
                    }
                    if (socket != null) {
                        socketRef.set(socket)
                        while (!stopped.get() && !reconnectRequested) {
                            val signal = channel.receive()
                            val actions: List<QqOfficialSessionAction> = when (signal) {
                                LoopSignal.HeartbeatTick -> session.onHeartbeatTick()
                                is LoopSignal.Socket -> when (val event = signal.event) {
                                    QqOfficialSocketEvent.Open -> emptyList()
                                    is QqOfficialSocketEvent.Text -> session.handleFrame(event.text, now())
                                    is QqOfficialSocketEvent.Closed -> {
                                        reconnectRequested = true
                                        when (QqOfficialCloseCodes.classify(event.code)) {
                                            QqOfficialDisconnectAction.RESUME ->
                                                reason = "网关连接关闭（" + event.code + "）"
                                            QqOfficialDisconnectAction.RESET_SESSION -> {
                                                clearSession = true
                                                reason = "网关会话失效（" + event.code + "），重新 identify"
                                            }
                                            QqOfficialDisconnectAction.REFRESH_TOKEN -> {
                                                refreshToken = true
                                                authFailures++
                                                if (authFailures >= maxAuthFailures) {
                                                    fatal = true
                                                    reason = "网关鉴权连续失败（" + event.code + "）"
                                                } else {
                                                    reason = "网关鉴权失效（" + event.code + "），刷新 token"
                                                }
                                            }
                                            QqOfficialDisconnectAction.FATAL -> {
                                                fatal = true
                                                reason = "网关关闭码 " + event.code + " 不可恢复"
                                            }
                                        }
                                        stopHeartbeat()
                                        emptyList()
                                    }
                                    is QqOfficialSocketEvent.Failed -> {
                                        reconnectRequested = true
                                        reason = "网关连接失败：" + safeMessage(event.cause)
                                        stopHeartbeat()
                                        emptyList()
                                    }
                                }
                            }
                            for (action in actions) {
                                when (action) {
                                    is QqOfficialSessionAction.SendFrame -> {
                                        if (!socket.sendText(gson.toJson(action.frame))) {
                                            reconnectRequested = true
                                            reason = "发送网关帧失败"
                                        }
                                    }
                                    is QqOfficialSessionAction.StartHeartbeat -> {
                                        startHeartbeat(action.intervalMillis)
                                    }
                                    QqOfficialSessionAction.StopHeartbeat -> stopHeartbeat()
                                    is QqOfficialSessionAction.Dispatch -> {
                                        when (action.event.type) {
                                            "READY" -> {
                                                attempts = 0
                                                authFailures = 0
                                                notifyState(QqOfficialGatewayState.ONLINE)
                                                notifyEvent(action.event)
                                            }
                                            "RESUMED" -> {
                                                // 续传成功也代表在线恢复；RESUMED 是网关层信号，不进入业务事件分发。
                                                attempts = 0
                                                authFailures = 0
                                                notifyState(QqOfficialGatewayState.ONLINE)
                                            }
                                            else -> notifyEvent(action.event)
                                        }
                                    }
                                    is QqOfficialSessionAction.Reconnect -> {
                                        reconnectRequested = true
                                        clearSession = action.clearSession
                                        reason = action.reason
                                        stopHeartbeat()
                                    }
                                    is QqOfficialSessionAction.ProtocolWarning -> notifyDiagnostic(action.message)
                                }
                            }
                        }
                    }
                } catch (e: QqOfficialApiException) {
                    if (e.error.retryable) {
                        reason = e.error.message
                    } else {
                        fatal = true
                        reason = e.error.message
                    }
                } catch (e: QqOfficialTransportException) {
                    reason = e.message ?: "网关连接失败"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reason = "网关循环异常：" + safeMessage(e)
                } finally {
                    stopHeartbeat()
                    socketRef.compareAndSet(socket, null)
                    socket?.close(1000, "reconnect")
                }

                if (stopped.get()) break
                if (clearSession) session.resetSession()
                if (fatal) {
                    notifyState(QqOfficialGatewayState.FAILED(reason))
                    return
                }
                forceTokenRefresh = refreshToken
                attempts++
                HealthCounters.increment(HealthCounters.Key.BOT_RECONNECTS)
                if (attempts == 1 || attempts % 20 == 0) {
                    notifyDiagnostic("QQ 网关重连：attempt=" + attempts + ", reason=" + reason)
                }
                notifyState(QqOfficialGatewayState.RETRYING(attempts, reason))
                try {
                    delayMillis(backoff.delayMillis(attempts))
                } catch (_: CancellationException) {
                    break
                }
            }
        } finally {
            closeSocketFactory()
            notifyState(QqOfficialGatewayState.STOPPED)
            stopped.set(true)
        }
    }

    private fun notifyEvent(event: QqOfficialGatewayEvent) {
        try {
            onEvent(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notifyDiagnostic("网关事件处理器异常：" + safeMessage(e))
        }
    }

    private fun notifyState(state: QqOfficialGatewayState) {
        try {
            onState(state)
        } catch (_: Exception) {
            // 状态回调失败不能拖垮连接循环。
        }
    }

    private fun notifyDiagnostic(message: String) {
        try {
            onDiagnostic(message)
        } catch (_: Exception) {
            // 诊断回调失败同样隔离。
        }
    }

    private fun safeMessage(t: Throwable): String = t.message?.take(256) ?: t.javaClass.simpleName
}
