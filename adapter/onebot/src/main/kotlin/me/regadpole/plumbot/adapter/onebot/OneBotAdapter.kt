// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.onebot

import kotlinx.coroutines.*
import me.regadpole.plumbot.internal.HealthCounters
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.bot.MemberInfo
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.logRateLimited
import me.regadpole.plumbot.bot.AbstractBotAdapter
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.api.toLegacyLongOrNull
import me.regadpole.plumbot.config.getGroups
import me.regadpole.plumbot.listener.DefaultBotHandler
import top.alazeprt.aonebot.action.GetGroupInfo
import top.alazeprt.aonebot.action.GetGroupMemberInfo
import top.alazeprt.aonebot.action.GetGroupMemberList
import top.alazeprt.aonebot.client.websocket.WebsocketBotClient
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * OneBot（AOneBot WebSocket）协议适配器。
 *
 * 连接是异步建立的：[start] 只发起连接，由监控循环确认在线后 `markOnline()` 补发启动广播
 * 并预热群缓存；断线按指数退避自动重连。文本发送在断连窗口内记 WARN 后静默（文本方法
 * 无返回值，调用方无从兜底）；图片发送返回 `Boolean`，失败时由基类回落纯文本。
 */
class OneBotAdapter(
    override val context: PlatformContext,
    val client: WebsocketBotClient,
    override val metadata: BotAdapterMetadata
) : AbstractBotAdapter() {

    private fun log(level: LogLevel, message: String) = context.log(level, message)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val isRunning = AtomicBoolean(false)
    private val isPreloaded = AtomicBoolean(false)

    @Volatile
    private var connectionMonitorJob: Job? = null

    override fun start(): IBot {
        transitionTo(BotState.CONNECTING)
        handler = DefaultBotHandler(context, this)
        try {
            doStart()
        } catch (t: Throwable) {
            transitionTo(BotState.FAILED, "启动失败：${t.message}")
            throw t
        }

        // WebSocket 连接异步建立：此刻发 load 广播会调用 action() 并抛
        // WebsocketNotConnectedException（2026-10-18 Velocity/Hytale 实测）。广播与群缓存
        // 预热都等监控循环确认在线后再做，不能走基类 start() 里的同步 preloadGroupCaches()。
        return this
    }

    override fun doStart() {
        isRunning.set(true)
        isPreloaded.set(false)
        client.registerEvent(OneBotListener(this))

        startConnectionWorkflow()
    }

    override fun doShutdown() {
        isRunning.set(false)
        connectionMonitorJob?.cancel()
        scope.cancel()
        client.disconnect()
    }

    private fun startConnectionWorkflow() {
        scope.launch {
            try {
                log(LogLevel.DEBUG, "[OneBot] 正在建立 WebSocket 连接...")
                client.connect()
            } catch (e: Exception) {
                log(LogLevel.WARN, "[OneBot] 初始连接尝试失败: ${e.message}")
            }
            startConnectionMonitor()
        }
    }

    private fun startConnectionMonitor() {
        connectionMonitorJob?.cancel()
        connectionMonitorJob = scope.launch {
            var retryDelaySeconds = 5L
            while (isRunning.get() && isActive) {
                if (client.isConnected) {
                    markOnline()
                    // 连接就绪且首次/重连成功后触发预热
                    if (isPreloaded.compareAndSet(false, true)) {
                        log(LogLevel.INFO, "[OneBot] WebSocket 连接已建立，开始后台异步预热群组与成员缓存...")
                        preloadGroupCaches()
                    }
                    retryDelaySeconds = 5L
                    delay(3000L.milliseconds) // 正常在线时，每隔 3 秒检测一次连接心跳
                } else {
                    isPreloaded.set(false)
                    markRetrying("WebSocket 断开")
                    // 断线重连是"看起来还活着但一直在抖"的典型症状，只有计数才能从 /status
                    // 看出它一直在重连，而不是偶发一次。
                    HealthCounters.increment(HealthCounters.Key.BOT_RECONNECTS)
                    context.logRateLimited(
                        LogLevel.WARN, "adapter", "reconnect", "onebot",
                        "[OneBot] 检测到 WebSocket 未处于连接状态，${retryDelaySeconds} 秒后尝试自动重连..."
                    )
                    delay((retryDelaySeconds * 1000L).milliseconds)

                    if (!isRunning.get()) break
                    try {
                        log(LogLevel.DEBUG, "[OneBot] 正在尝试重新连接 WebSocket...")
                        client.connect()
                    } catch (e: Exception) {
                        context.logRateLimited(
                            LogLevel.WARN, "adapter", "reconnect", "onebot",
                            "[OneBot] 重连失败 (${e.message})"
                        )
                    }

                    // 指数退避：5s -> 10s -> 20s -> 40s -> 最大 60s
                    retryDelaySeconds = (retryDelaySeconds * 2).coerceAtMost(60L)
                }
            }
        }
    }

    override fun sendGroupMsg(targetId: String, message: String) {
        val gid = targetId.toLegacyLongOrNull()
        if (gid == null) {
            log(LogLevel.DEBUG, "[OneBot] 群号不是数字，消息未发送：$targetId")
            return
        }
        val segments = OneBotSegmentBuilder.buildArray(OneBotSegmentBuilder.text(message))
        // action() 在连接未建立时抛 WebsocketNotConnectedException / IllegalStateException（见 [start] 的实测说明）。
        // 文本方法无返回值，调用方无从兜底；与图片路径对齐：记 WARN 后吞掉，不中断当次事件处理。
        try {
            client.action(SendGroupMessageSegments(gid, segments))
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "onebot:group:$targetId:text",
                "[OneBot] 群消息发送失败 ($targetId): ${t.message}"
            )
        }
    }

    override fun sendUserMsg(targetId: String, message: String) {
        val uid = targetId.toLegacyLongOrNull()
        if (uid == null) {
            log(LogLevel.DEBUG, "[OneBot] 用户号不是数字，消息未发送：$targetId")
            return
        }
        val segments = OneBotSegmentBuilder.buildArray(OneBotSegmentBuilder.text(message))
        try {
            client.action(SendPrivateMessageSegments(uid, segments))
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "onebot:user:$targetId:text",
                "[OneBot] 私聊消息发送失败 ($targetId): ${t.message}"
            )
        }
    }

    override fun sendGroupImage(targetId: String, imageFile: File): Boolean =
        sendGroupImage(targetId, imageFile.readBytes())

    override fun sendGroupImage(targetId: String, imageBytes: ByteArray): Boolean {
        val gid = targetId.toLegacyLongOrNull() ?: run {
            log(LogLevel.DEBUG, "[OneBot] 群号不是数字，图片未发送：$targetId")
            return false
        }
        val segments = OneBotSegmentBuilder.buildArray(OneBotSegmentBuilder.image(imageBytes))
        // action() 在连接未建立时会抛 WebsocketNotConnectedException（见 [start] 的实测说明）。
        // 这里把异常收敛成 false 并补带群号的 WARN：基类据此回落纯文本，用户至少能收到文字版。
        return try {
            client.action(SendGroupMessageSegments(gid, segments))
            true
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "onebot:group:$targetId:image",
                "[OneBot] 群图片发送失败 ($targetId): ${t.message}"
            )
            false
        }
    }

    override fun sendUserImage(targetId: String, imageFile: File): Boolean =
        sendUserImage(targetId, imageFile.readBytes())

    override fun sendUserImage(targetId: String, imageBytes: ByteArray): Boolean {
        val uid = targetId.toLegacyLongOrNull() ?: run {
            log(LogLevel.DEBUG, "[OneBot] 用户号不是数字，图片未发送：$targetId")
            return false
        }
        val segments = OneBotSegmentBuilder.buildArray(OneBotSegmentBuilder.image(imageBytes))
        return try {
            client.action(SendPrivateMessageSegments(uid, segments))
            true
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "onebot:user:$targetId:image",
                "[OneBot] 私聊图片发送失败 ($targetId): ${t.message}"
            )
            false
        }
    }

    override fun sendGroupMsgAt(targetId: String, userId: String, message: String) {
        val gid = targetId.toLegacyLongOrNull()
        if (gid == null) {
            log(LogLevel.DEBUG, "[OneBot] 群号不是数字，@ 消息未发送：$targetId")
            return
        }
        val at = OneBotSegmentBuilder.at(userId) ?: run {
            log(LogLevel.DEBUG, "[OneBot] 用户号不是数字，@ 消息未发送：$userId")
            return
        }
        val segments = OneBotSegmentBuilder.buildArray(
            at,
            OneBotSegmentBuilder.text(" $message")
        )
        try {
            client.action(SendGroupMessageSegments(gid, segments))
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "onebot:group:$targetId:at",
                "[OneBot] 群消息发送失败 ($targetId): ${t.message}"
            )
        }
    }

    override fun sendGroupMsgAtAll(targetId: String, message: String) {
        val gid = targetId.toLegacyLongOrNull()
        if (gid == null) {
            log(LogLevel.DEBUG, "[OneBot] 群号不是数字，@全体 消息未发送：$targetId")
            return
        }
        val segments = OneBotSegmentBuilder.buildArray(
            OneBotSegmentBuilder.atAll(),
            OneBotSegmentBuilder.text(" $message")
        )
        try {
            client.action(SendGroupMessageSegments(gid, segments))
        } catch (t: Throwable) {
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "onebot:group:$targetId:at_all",
                "[OneBot] 群消息发送失败 ($targetId): ${t.message}"
            )
        }
    }

    override fun preloadGroupCaches() {
        context.config.getGroups().forEach { groupId ->
            val gid = groupId.toLegacyLongOrNull()
            if (gid == null) {
                log(LogLevel.DEBUG, "[OneBot] 群号不是数字，已跳过缓存预热：$groupId")
                return@forEach
            }
            client.action(GetGroupMemberList(gid)) { users ->
                users.forEach {
                    primeGroupMember(
                        groupId,
                        MemberInfo(it.member.userId.toString(), it.member.nickname, it.card, extractRole(it.role))
                    )
                }
            }
        }
    }

    override fun loadGroupName(groupId: String): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        val gid = groupId.toLegacyLongOrNull()
        if (gid == null) {
            future.completeExceptionally(IllegalArgumentException("群号不是数字：$groupId"))
            return future
        }
        client.action(GetGroupInfo(gid)) { group ->
            if (group == null) {
                // 与 fetchMember 同理：避免把 NPE 抛给缓存层，改为可读的"未找到"异常。
                future.completeExceptionally(NoSuchElementException("Group $groupId not found"))
                return@action
            }
            try {
                future.complete(group.groupName)
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    override fun fetchMember(groupId: String, userId: String): CompletableFuture<MemberInfo?> {
        val future = CompletableFuture<MemberInfo?>()
        val gid = groupId.toLegacyLongOrNull()
        val uid = userId.toLegacyLongOrNull()
        if (gid == null || uid == null) {
            future.completeExceptionally(IllegalArgumentException("群号或用户号不是数字：$groupId / $userId"))
            return future
        }
        client.action(GetGroupMemberInfo(gid, uid)) { result ->
            if (result == null) {
                // 目标不在该群或群号无效时 AOneBot 会回调 null（retcode != 0）。
                // 这属于正常数据状态，用 null 结果表达即可，不应以异常完成 future，
                // 否则会被缓存层当作加载失败并向日志刷 "Exception thrown during asynchronous load"。
                future.complete(null)
                return@action
            }
            try {
                future.complete(
                    MemberInfo(
                        result.member.userId.toString(),
                        result.member.nickname,
                        result.card,
                        extractRole(result.role)
                    )
                )
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    private fun extractRole(role: Any?): String {
        return try {
            role?.toString()
        } catch (_: Exception) {
            null
        } ?: "member"
    }
}
