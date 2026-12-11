// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.regadpole.plumbot.api.BotIds
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.BotState
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.bot.MemberInfo
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.logRateLimited
import me.regadpole.plumbot.api.toLegacyLongOrNull
import me.regadpole.plumbot.bot.AbstractBotAdapter
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.config.getGroups
import me.regadpole.plumbot.config.isInteropGroup
import me.regadpole.plumbot.internal.HealthCounters
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.listener.DefaultBotHandler
import me.regadpole.plumbot.task.TaskProviderImpl
import org.ntqqrev.milky.IncomingSegment
import org.ntqqrev.saltify.SaltifyApplication
import org.ntqqrev.saltify.getGroupInfo
import org.ntqqrev.saltify.getGroupMemberInfo
import org.ntqqrev.saltify.getGroupMemberList
import org.ntqqrev.saltify.sendGroupMessage
import org.ntqqrev.saltify.sendPrivateMessage
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Milky 协议适配器（Saltify SDK）。
 *
 * 与 OneBotAdapter 同构：整体覆盖 start()/doStart()/doShutdown()，因为事件通道是**异步**建立的
 * —— 此刻调用 announceLoaded() 会因连接未就绪而失败（OneBot 2026-10-18 实测同一问题）。
 *
 * 生命周期由 Saltify 的 EventConnectionState 驱动：Connecting → CONNECTING、
 * Connected → ONLINE（首次补发 load 广播）、Reconnecting → RETRYING、Disconnected → 判定
 * 是"运行中被断开"还是"正在关闭"。**不自己写重连循环**：SDK 的 EventConnectionConfig
 * 已内置指数退避（base 500ms / max 10s），工厂把 maxReconnectionAttempts 设为 Int.MAX_VALUE
 * 让它无限重试。
 */
internal class MilkyAdapter(
    override val context: PlatformContext,
    private val app: SaltifyApplication,
    private val config: MilkyConfig,
    override val metadata: BotAdapterMetadata
) : AbstractBotAdapter(), MilkyEventSink {

    private fun log(level: LogLevel, message: String) = context.log(level, message)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val isRunning = AtomicBoolean(false)
    private val isPreloaded = AtomicBoolean(false)

    /** 是否已经成功连上过：用于区分"初始的 Disconnected 快照"与"真的掉线"。 */
    private val hasConnected = AtomicBoolean(false)
    private val bridge = MilkyEventBridge(this)

    // ---------------------------------------------------------------- 生命周期

    /**
     * 覆盖基类：事件通道异步建立，此处不能 announceLoaded()/preloadGroupCaches()，
     * 否则会在未连接时发消息并抛异常。改为在首次 Connected 时由 markOnline() 补发。
     */
    override fun start(): IBot {
        transitionTo(BotState.CONNECTING)
        // 整个 start() 是覆盖实现，基类不会替我们执行这一句；漏掉会导致重启后不再补发 load。
        resetLoadAnnouncement()
        handler = DefaultBotHandler(context, this)
        try {
            doStart()
        } catch (t: Throwable) {
            transitionTo(
                BotState.FAILED,
                "启动失败：" + (t.message ?: t.javaClass.simpleName) + "\n" + t.stackTraceToString()
            )
            throw t
        }
        return this
    }

    override fun doStart() {
        isRunning.set(true)
        isPreloaded.set(false)
        hasConnected.set(false)
        scope.launch {
            try {
                val started = app.start()
                // 顺序不可颠倒：eventFlow 是 replay=0 的 SharedFlow，先订阅再连接，
                // 否则首批事件直接丢失。
                launchEventCollectors(started)
                started.connectEvent()
            } catch (t: Throwable) {
                // FAILED 是终态：BotProvider 此时已返回，这里必须留下 ERROR（含堆栈），且不能只打限流 WARN。
                val reason = "Milky 启动失败：" + (t.message ?: t.javaClass.simpleName) +
                    "\n" + t.stackTraceToString()
                if (isRunning.get()) {
                    markFailed(reason)
                } else {
                    log(LogLevel.ERROR, reason)
                }
            }
        }
    }

    private fun launchEventCollectors(started: SaltifyApplication) {
        scope.launch {
            started.eventFlow.collect { event ->
                runCatching { bridge.handleEvent(event) }
                    .onFailure { t ->
                        context.logRateLimited(
                            LogLevel.WARN, "adapter", "event_fail", "milky",
                            "[Milky] 事件处理异常：" + (t.message ?: t.javaClass.simpleName)
                        )
                        log(LogLevel.DEBUG, "[Milky] 事件处理异常堆栈：\n" + t.stackTraceToString())
                    }
            }
        }
        scope.launch {
            started.eventConnectionStateFlow.collect { state ->
                runCatching { bridge.handleState(state) }
                    .onFailure { t ->
                        context.logRateLimited(
                            LogLevel.WARN, "adapter", "state_fail", "milky",
                            "[Milky] 连接状态处理异常：" + (t.message ?: t.javaClass.simpleName)
                        )
                        log(LogLevel.DEBUG, "[Milky] 连接状态处理异常堆栈：\n" + t.stackTraceToString())
                    }
            }
        }
        scope.launch {
            started.exceptionFlow.collect { (_, throwable) ->
                context.logRateLimited(
                    LogLevel.WARN, "adapter", "milky_error", "milky",
                    "[Milky] 协议端异常：" + (throwable.message ?: throwable.javaClass.simpleName)
                )
            }
        }
    }

    override fun doShutdown() {
        isRunning.set(false)
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(3_000L) { runCatching { app.disconnectEvent() } }
            runCatching { app.close() }
        }
        scope.cancel()
    }

    // ---------------------------------------------------------------- 事件映射

    override fun onConnecting() {
        // start() 已置 CONNECTING；SDK 每次重连都会再报一次，不必重复迁移。
        log(LogLevel.DEBUG, "[Milky] 事件通道连接中")
    }

    override fun onConnected() {
        hasConnected.set(true)
        markOnline()
        if (isPreloaded.compareAndSet(false, true)) {
            // 重连也会走到这里；markOnline() 的 ONLINE INFO 已足够，预热细节降 DEBUG。
            log(LogLevel.DEBUG, "[Milky] 事件通道已连接，开始预热群成员缓存")
            preloadGroupCaches()
        }
    }

    override fun onReconnecting() {
        // 与 OneBot 的断线语义对齐：重连成功后要重新预热一次成员缓存，
        // 否则掉线期间换过的名片/退群成员会一直留在缓存里。
        isPreloaded.set(false)
        markRetrying("Milky 事件连接重连中")
        HealthCounters.increment(HealthCounters.Key.BOT_RECONNECTS)
        context.logRateLimited(
            LogLevel.WARN, "adapter", "reconnect", "milky",
            "[Milky] 事件通道断开，SDK 正在自动重连..."
        )
    }

    override fun onDisconnected() {
        isPreloaded.set(false)
        if (!isRunning.get()) {
            transitionTo(BotState.STOPPING)
            return
        }
        // eventConnectionStateFlow 是 StateFlow（replay=1），初始值就是 Disconnected(null)。
        // 订阅即收到一次"断开"，此时根本没连过 —— 若照单全收，每次启动都会先打一条
        // "CONNECTING → RETRYING（事件连接已断开）"，看起来像启动失败。
        // 只有真的连上过再断开才算掉线。
        if (hasConnected.get()) {
            markRetrying("Milky 事件连接已断开")
        }
    }

    override fun onBotOffline(reason: String) {
        // 下线后再上线等同一次重连：成员缓存需要重新预热。
        isPreloaded.set(false)
        markRetrying("Milky 报告机器人下线：" + reason)
        context.logRateLimited(
            LogLevel.WARN, "adapter", "bot_offline", "milky",
            "[Milky] 协议端报告机器人下线：" + reason
        )
    }

    override fun onGroupMessage(groupId: String, senderId: String, segments: List<IncomingSegment>) {
        val gid = BotIds.normalize(groupId) ?: return
        if (!context.config.isInteropGroup(gid)) return
        val uid = BotIds.normalize(senderId) ?: return
        TaskProviderImpl.submitAsync {
            val text = runCatching {
                MilkyMessageParser.parse(segments) { target ->
                    getGroupUserCard(gid, target.toString())
                }
            }.getOrElse { t ->
                context.logRateLimited(
                    LogLevel.WARN, "adapter", "parse_fail", "milky",
                    "[Milky] 消息解析失败，已跳过：" + (t.message ?: t.javaClass.simpleName)
                )
                log(LogLevel.DEBUG, "[Milky] 消息解析失败堆栈：\n" + t.stackTraceToString())
                return@submitAsync
            }
            BotEventDispatcher.dispatchGroupMessage(text, gid, uid)
        }
    }

    override fun onUserDecrease(groupId: String, userId: String) {
        val gid = BotIds.normalize(groupId) ?: return
        if (!context.config.isInteropGroup(gid)) return
        val uid = BotIds.normalize(userId) ?: return
        TaskProviderImpl.submitAsync { BotEventDispatcher.dispatchUserDecrease(gid, uid) }
    }

    override fun onUserIncrease(groupId: String, userId: String) {
        val gid = BotIds.normalize(groupId) ?: return
        if (!context.config.isInteropGroup(gid)) return
        val uid = BotIds.normalize(userId) ?: return
        TaskProviderImpl.submitAsync { BotEventDispatcher.dispatchUserIncrease(gid, uid) }
    }

    // ---------------------------------------------------------------- 缓存回源

    override fun preloadGroupCaches() {
        val groups = context.config.getGroups().mapNotNull { rawId ->
            val gid = rawId.toLegacyLongOrNull() ?: run {
                log(LogLevel.DEBUG, "[Milky] 群号不是数字，跳过成员缓存预热：" + rawId)
                null
            }
            gid?.let { rawId to it }
        }
        if (groups.isEmpty()) return
        scope.launch {
            val failures = groups.map { (rawId, gid) ->
                async {
                    runCatching { app.getGroupMemberList(gid, false).members }
                        .onSuccess { members ->
                            // 用归一化后的群号做缓存键：与 dispatchGroupMessage 的路径一致，
                            // 否则配置里带前导零时预热结果查不到。
                            members.forEach { primeGroupMember(gid.toString(), it.toMemberInfo()) }
                        }
                        .exceptionOrNull()
                        ?.let { rawId to it }
                }
            }.awaitAll().filterNotNull()
            if (failures.isNotEmpty()) {
                // 预热是 best-effort：多群同时失败只汇总一条 WARN，避免 N 个群刷 N 行。
                val first = failures.first()
                context.logRateLimited(
                    LogLevel.WARN, "adapter", "preload_fail", "milky",
                    "[Milky] 群成员缓存预热失败 " + failures.size + "/" + groups.size +
                        " 个群，首个 (" + first.first + ")：" +
                        (first.second.message ?: first.second.javaClass.simpleName)
                )
                failures.forEach { (rawId, error) ->
                    log(
                        LogLevel.DEBUG,
                        "[Milky] 群成员缓存预热失败 (" + rawId + ")：" +
                            (error.message ?: error.javaClass.simpleName)
                    )
                }
            }
        }
    }

    override fun fetchMember(groupId: String, userId: String): CompletableFuture<MemberInfo?> {
        val gid = groupId.toLegacyLongOrNull()
        val uid = userId.toLegacyLongOrNull()
        if (gid == null || uid == null) {
            val failed = CompletableFuture<MemberInfo?>()
            failed.completeExceptionally(
                IllegalArgumentException("群号或用户号不是数字：" + groupId + " / " + userId)
            )
            return failed
        }
        // 不在群 / 查询失败一律以 null **正常完成**：以异常完成会让缓存层打印
        // "Exception thrown during asynchronous load"（OneBot 同类问题）。
        return TaskProviderImpl.launchFuture {
            runCatching { app.getGroupMemberInfo(gid, uid, false).member.toMemberInfo() }.getOrNull()
        }
    }

    override fun loadGroupName(groupId: String): CompletableFuture<String> {
        val gid = groupId.toLegacyLongOrNull()
        if (gid == null) {
            val failed = CompletableFuture<String>()
            failed.completeExceptionally(IllegalArgumentException("群号不是数字：" + groupId))
            return failed
        }
        return TaskProviderImpl.launchFuture {
            val group = app.getGroupInfo(gid, false).group
            group.groupName.ifBlank { groupId }
        }
    }

    // ---------------------------------------------------------------- 发送

    /**
     * suspend → 阻塞的发送桥接，返回 true 表示已交给协议层。
     *
     * 不直接用 [awaitWithTimeout]：它走 `future.get(...)` 的 catch-all，异常细节被吞成默认值，
     * 只剩"没发出去"这一个事实。OneBot 适配器在这里会打出具体原因（连接断、API 报错、
     * 被风控），Milky 沿用同一可见性，否则用户只能看到消息凭空消失。
     */
    private fun send(key: String, block: suspend CoroutineScope.() -> Unit): Boolean = try {
        TaskProviderImpl.launchFuture(block).get(DEFAULT_ADAPTER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        true
    } catch (t: Throwable) {
        val cause = t.cause ?: t
        context.logRateLimited(
            LogLevel.WARN, "adapter", "send_fail", key,
            "[Milky] 消息发送失败（" + key + "）：" + (cause.message ?: cause.javaClass.simpleName)
        )
        false
    }

    override fun sendGroupMsg(targetId: String, message: String) {
        val gid = targetId.toLegacyLongOrNull() ?: run {
            log(LogLevel.DEBUG, "[Milky] 群号不是数字，消息未发送：" + targetId)
            return
        }
        send("milky:group:" + targetId + ":text") {
            app.sendGroupMessage(gid, listOf(MilkySegmentBuilder.text(message)))
        }
    }

    override fun sendUserMsg(targetId: String, message: String) {
        val uid = targetId.toLegacyLongOrNull() ?: run {
            log(LogLevel.DEBUG, "[Milky] 用户号不是数字，消息未发送：" + targetId)
            return
        }
        send("milky:user:" + targetId + ":text") {
            app.sendPrivateMessage(uid, listOf(MilkySegmentBuilder.text(message)))
        }
    }

    override fun sendGroupMsgAt(targetId: String, userId: String, message: String) {
        val gid = targetId.toLegacyLongOrNull() ?: run {
            log(LogLevel.DEBUG, "[Milky] 群号不是数字，@消息未发送：" + targetId)
            return
        }
        val uid = userId.toLegacyLongOrNull()
        if (uid == null) {
            // 非数字 ID 无法构造 Mention 段，退回纯文本 @，避免整条消息丢失。
            sendGroupMsg(targetId, "@" + userId + " " + message)
            return
        }
        send("milky:group:" + targetId + ":at") {
            app.sendGroupMessage(gid, MilkySegmentBuilder.at(uid, message))
        }
    }

    override fun sendGroupMsgAtAll(targetId: String, message: String) {
        val gid = targetId.toLegacyLongOrNull() ?: run {
            log(LogLevel.DEBUG, "[Milky] 群号不是数字，@全体消息未发送：" + targetId)
            return
        }
        send("milky:group:" + targetId + ":at_all") {
            app.sendGroupMessage(gid, MilkySegmentBuilder.atAll(message))
        }
    }

    override fun sendGroupImage(targetId: String, imageFile: File): Boolean =
        sendImage(targetId, imageFile, isGroup = true)

    override fun sendUserImage(targetId: String, imageFile: File): Boolean =
        sendImage(targetId, imageFile, isGroup = false)

    /**
     * 图片直发。返回 true 表示已交给协议层；false 表示**明确失败**（由基类回落纯文本）。
     *
     * 三条约束（方案 §10）：
     * 1. 超过 bot.milky.image_max_bytes 直接判失败并计入 RENDER_SEND_FAILED，**不做降采样**；
     * 2. image_transport = file 时落盘到 dataDirectory/milky-tmp，用 file:// 发送，发后即删；
     * 3. 不做 http(s):// 直链（协议端不一定能访问 PlumBot 所在主机）。
     */
    private fun sendImage(targetId: String, imageFile: File, isGroup: Boolean): Boolean {
        val target = targetId.toLegacyLongOrNull() ?: run {
            log(LogLevel.DEBUG, "[Milky] 目标号不是数字，图片未发送：" + targetId)
            return false
        }
        val key = "milky:" + (if (isGroup) "group:" else "user:") + targetId + ":image"
        val bytes = runCatching { imageFile.readBytes() }.getOrElse {
            context.logRateLimited(LogLevel.WARN, "adapter", "send_fail", key, "[Milky] 读取图片失败：" + it.message)
            return false
        }
        if (bytes.size > config.imageMaxBytes) {
            HealthCounters.increment(HealthCounters.Key.RENDER_SEND_FAILED)
            // 预期降级：RENDER_SEND_FAILED 已计数，控制台不再每条图片留 WARN。
            log(
                LogLevel.DEBUG,
                "[Milky] 图片 " + bytes.size + " 字节超过上限 " + config.imageMaxBytes + "，已回落纯文本"
            )
            return false
        }
        val subType = imageSubTypeOf(imageFile.name)
        // file 传输需要让文件在"发送期间"真实存在，因此落盘与清理必须包住整个 send()。
        val staged: java.nio.file.Path? = if (config.imageTransport.equals("file", ignoreCase = true)) {
            runCatching { stageImageFile(imageFile) }.getOrElse {
                context.logRateLimited(LogLevel.WARN, "adapter", "send_fail", key, "[Milky] 图片落盘失败：" + it.message)
                return false
            }
        } else {
            null
        }
        try {
            val segment = if (staged != null) {
                MilkySegmentBuilder.imageFile(staged.toAbsolutePath().toString(), subType)
            } else {
                MilkySegmentBuilder.imageBase64(bytes, subType)
            }
            return send(key) {
                if (isGroup) app.sendGroupMessage(target, listOf(segment))
                else app.sendPrivateMessage(target, listOf(segment))
            }
        } finally {
            staged?.let { runCatching { java.nio.file.Files.deleteIfExists(it) } }
        }
    }

    /** 把待发图片复制到 dataDirectory/milky-tmp，返回落盘路径；调用方负责在发送后删除。 */
    private fun stageImageFile(source: File): java.nio.file.Path {
        val dir = context.dataDirectory.resolve("milky-tmp")
        java.nio.file.Files.createDirectories(dir)
        val staged = dir.resolve("plumbot_milky_" + System.nanoTime() + "_" + source.name)
        java.nio.file.Files.copy(
            source.toPath(), staged,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING
        )
        return staged
    }
}
