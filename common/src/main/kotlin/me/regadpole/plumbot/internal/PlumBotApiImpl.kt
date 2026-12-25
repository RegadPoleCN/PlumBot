// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.internal

import kotlinx.coroutines.Dispatchers
import me.regadpole.plumbot.internal.PlayerNameRules
import kotlinx.coroutines.withContext
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.api.ListenerHandle
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.PlumBotAPI
import me.regadpole.plumbot.api.PlumBotApiProvider
import me.regadpole.plumbot.api.event.GroupMemberDecreaseEvent
import me.regadpole.plumbot.api.event.GroupMessageEvent
import me.regadpole.plumbot.api.exception.BotMessageSendException
import me.regadpole.plumbot.api.exception.BotNotReadyException
import me.regadpole.plumbot.bot.AbstractBotAdapter
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.api.bot.BotExtensionRegistry
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.bot.DefaultBotExtensionRegistry
import me.regadpole.plumbot.config.getGroups
import me.regadpole.plumbot.config.isAdminId
import me.regadpole.plumbot.api.bot.MemberInfo
import me.regadpole.plumbot.database.DatabaseProvider
import me.regadpole.plumbot.internal.ui.BotUiCore
import me.regadpole.plumbot.internal.ui.BotUiRuntime
import me.regadpole.plumbot.internal.ui.HandleKind
import me.regadpole.plumbot.internal.ui.PluginLifecycleRegistry
import me.regadpole.plumbot.internal.ui.UiSendPipeline
import me.regadpole.plumbot.task.TaskProviderImpl
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture

fun createPlumBotApi(plugin: PlumBot): PlumBotAPI = PlumBotApiImpl(plugin)

internal class PlumBotApiImpl(private val plugin: PlumBot) : PlumBotAPI {

    private val botUiRuntime = BotUiRuntime(plugin)

    init {
        BotUiCore.install(botUiRuntime)
        PlumBotApiProvider.registerBotUi { p -> botUiRuntime.resolve(p) }
        ShutdownRegistry.register(this) { botUiRuntime.close() }
    }

    override val extensionRegistry: BotExtensionRegistry by lazy {
        DefaultBotExtensionRegistry(BotProvider, plugin.platform)
    }

    override val boundGroupIds: Set<String>
        get() = plugin.config.getGroups().toSet()

    override val currentBotId: String
        get() = BotProvider.getBot()?.metadata?.type ?: "unknown"

    /** @deprecated 见 `PlumBotAPI.isBotConnected`；旧入口只保留一个发布周期。 */
    @Deprecated("语义含糊，请改用状态查询 API")
    override val isBotConnected: Boolean
        // R02：语义收紧为「**在线**」。此前只要 Bot 已加载就返回 true，
        // 于是"正在重连、消息发不出去"时对外仍报"已连接"，误导使用方。
        get() = BotProvider.getBot()?.state == me.regadpole.plumbot.api.bot.BotState.ONLINE

    // ================= 消息发送 =================

    override suspend fun sendGroupMessage(groupId: String, message: String, asImage: Boolean) = withContext(Dispatchers.IO) {
        val bot = BotProvider.getBot() ?: throw BotNotReadyException()
        try {
            UiSendPipeline.legacySendGroupMessage(bot, groupId, message, asImage)
        } catch (e: Throwable) {
            throw BotMessageSendException("发送群消息失败 (群: $groupId)", e)
        }
    }

    override suspend fun sendGroupMessageAt(groupId: String, userId: String, message: String) = withContext(Dispatchers.IO) {
        val bot = BotProvider.getBot() ?: throw BotNotReadyException()
        try {
            UiSendPipeline.legacySendGroupMessageAt(bot, groupId, userId, message)
        } catch (e: Throwable) {
            throw BotMessageSendException("发送群 At 消息失败 (群: $groupId, 用户: $userId)", e)
        }
    }

    override suspend fun sendGroupMessageAtAll(groupId: String, message: String) = withContext(Dispatchers.IO) {
        val bot = BotProvider.getBot() ?: throw BotNotReadyException()
        try {
            UiSendPipeline.legacySendGroupMessageAtAll(bot, groupId, message)
        } catch (e: Throwable) {
            throw BotMessageSendException("发送群 At全体 消息失败 (群: $groupId)", e)
        }
    }

    override suspend fun sendGroupImage(groupId: String, imageFile: File): Unit = withContext(Dispatchers.IO) {
        val bot = BotProvider.getBot() ?: throw BotNotReadyException()
        if (!imageFile.exists() || !imageFile.isFile) {
            throw IllegalArgumentException("指定图片文件不存在: ${imageFile.absolutePath}")
        }
        try {
            // 适配器在明确未送达时返回 false（不再静默吞异常）；对外 API 语义仍是"抛异常"，保持一致。
            if (!UiSendPipeline.legacySendGroupImage(bot, groupId, imageFile)) {
                throw BotMessageSendException("发送群图片失败 (群: $groupId)：协议层未送达", null)
            }
        } catch (e: BotMessageSendException) {
            throw e
        } catch (e: Throwable) {
            throw BotMessageSendException("发送群图片失败 (群: $groupId)", e)
        }
    }

    override suspend fun sendGroupImage(groupId: String, imageBytes: ByteArray): Unit = withContext(Dispatchers.IO) {
        if (imageBytes.isEmpty()) {
            throw IllegalArgumentException("图片字节为空")
        }
        val bot = BotProvider.getBot() ?: throw BotNotReadyException()
        try {
            if (!UiSendPipeline.legacySendGroupImage(bot, groupId, imageBytes)) {
                throw BotMessageSendException("发送群图片失败 (群: $groupId)：协议层未送达", null)
            }
        } catch (e: BotMessageSendException) {
            throw e
        } catch (e: Throwable) {
            throw BotMessageSendException("发送群图片失败 (群: $groupId)", e)
        }
    }

    override suspend fun broadcastToAllGroups(message: String, asImage: Boolean) {
        for (groupId in boundGroupIds) {
            runCatching { sendGroupMessage(groupId, message, asImage) }
        }
    }

    override suspend fun sendUserMessage(userId: String, message: String, asImage: Boolean) = withContext(Dispatchers.IO) {
        val bot = BotProvider.getBot() ?: throw BotNotReadyException()
        try {
            UiSendPipeline.legacySendUserMessage(bot, userId, message, asImage)
        } catch (e: Throwable) {
            throw BotMessageSendException("发送私聊消息失败 (用户: $userId)", e)
        }
    }

    // ================= 强制绑定宿主生命周期的事件注册 =================

    override fun subscribeGroupMessage(plugin: Plugin, handler: (GroupMessageEvent) -> Unit): ListenerHandle {
        val handle = BotEventDispatcher.registerGroupMessageHandler(handler)
        return PluginLifecycleRegistry.register(plugin, HandleKind.EVENT) { handle.close() }
    }

    override fun subscribeGroupMemberDecrease(plugin: Plugin, handler: (GroupMemberDecreaseEvent) -> Unit): ListenerHandle {
        val handle = BotEventDispatcher.registerMemberDecreaseHandler(handler)
        return PluginLifecycleRegistry.register(plugin, HandleKind.EVENT) { handle.close() }
    }

    // ================= 账号绑定与白名单 =================

    override suspend fun getBindingUser(playerName: String): String? = withContext(Dispatchers.IO) {
        DatabaseProvider.getBindByName(playerName)
    }

    override suspend fun getBindingUser(uuid: UUID): String? = withContext(Dispatchers.IO) {
        // 按 player_uuid 查询：此前把 UUID 当 user_id 再当 player_name 查，两个分支都不可能命中，
        // 结果对外恒为 null（UUID 反查形同未实现）。
        DatabaseProvider.getDatabase()
            ?.getByPlayerUuid(uuid.toString())
            ?.userId
    }

    override suspend fun getBindingAccounts(userId: String): Map<String, UUID?> = withContext(Dispatchers.IO) {
        val database = DatabaseProvider.getDatabase() ?: return@withContext emptyMap()
        database.getByUser(userId).associate { binding ->
            val uuid = binding.playerUUID?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            binding.playerName to uuid
        }
    }

    override suspend fun isPlayerWhitelisted(playerName: String): Boolean = withContext(Dispatchers.IO) {
        DatabaseProvider.getBindByName(playerName) != null
    }

    override suspend fun addBinding(userId: String, playerName: String, uuid: UUID?): Boolean = withContext(Dispatchers.IO) {
        val database = DatabaseProvider.getDatabase() ?: return@withContext false
        val cleanName = playerName.trim()
        if (!PlayerNameRules.isValid(cleanName)) return@withContext false

        // 原子写入：此前"先查再写"在并发调用下两个请求都可能通过预检，
        // 依赖唯一索引兜底会以 SQLException 的形式砸给调用方。addBindIfAbsent
        // 把存在性检查挪进写入路径，冲突时安静地返回 false（视为已绑定）。
        if (!database.addBindIfAbsent(userId, cleanName)) return@withContext false
        if (uuid != null) {
            database.setUUID(cleanName, uuid)
        }
        true
    }

    override suspend fun removeBinding(playerName: String): Boolean = withContext(Dispatchers.IO) {
        val database = DatabaseProvider.getDatabase() ?: return@withContext false
        // N12：**匹配与踢人统一走规范化名**。
        // DB 侧一律存 lowercase（`AbstractBindingDatabase.normalize`），而踢人此前用原始大小写，
        // 造成"库里是 steve、踢人时传 Steve"这类不对称 —— 在三端宿主上是否都能踢掉并无保证。
        // 规范化后两侧同名；对外展示若需要原始大小写，应由调用方或宿主在线玩家名提供。
        val normalized = playerName.trim().lowercase()
        if (!isPlayerWhitelisted(normalized)) return@withContext false

        database.removeBind(normalized)
        plugin.kickPlayer(normalized)
        true
    }

    // ================= 权限与群成员资料 =================

    override fun isBotAdmin(userId: String): Boolean =
        plugin.config.isAdminId(userId)

    override suspend fun getGroupMemberInfo(groupId: String, userId: String): MemberInfo? {
        val adapter = BotProvider.getBot() as? AbstractBotAdapter ?: return null
        return adapter.groupMemberCache.getAsync(groupId, userId)
    }

    override suspend fun isGroupAdmin(groupId: String, userId: String): Boolean {
        val info = getGroupMemberInfo(groupId, userId) ?: return false
        return info.role.equals("owner", ignoreCase = true) || info.role.equals("admin", ignoreCase = true)
    }

    // ================= Java 异步互操作实现 =================

    override fun sendGroupMessageAsync(groupId: String, message: String): CompletableFuture<Unit> =
        TaskProviderImpl.launchFuture { sendGroupMessage(groupId, message) }

    override fun broadcastToAllGroupsAsync(message: String): CompletableFuture<Unit> =
        TaskProviderImpl.launchFuture { broadcastToAllGroups(message) }

    override fun getBindingUserAsync(playerName: String): CompletableFuture<String?> =
        TaskProviderImpl.launchFuture { getBindingUser(playerName) }

    override fun getBindingAccountsAsync(userId: String): CompletableFuture<Map<String, UUID?>> =
        TaskProviderImpl.launchFuture { getBindingAccounts(userId) }

    override fun isPlayerWhitelistedAsync(playerName: String): CompletableFuture<Boolean> =
        TaskProviderImpl.launchFuture { isPlayerWhitelisted(playerName) }
}
