// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.miraimc

import me.dreamvoid.miraimc.api.MiraiBot
import me.regadpole.plumbot.api.bot.IBot
import me.regadpole.plumbot.api.toLegacyLongOrNull
import me.regadpole.plumbot.bot.AbstractBotAdapter
import me.regadpole.plumbot.config.getGroups
import me.regadpole.plumbot.api.bot.BotAdapterMetadata
import me.regadpole.plumbot.api.bot.MemberInfo
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.logRateLimited
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MiraiMC 直连适配器：消息经 MiraiBot 会话发出，不走 OneBot HTTP。
 *
 * 在线状态由 [isRunning] 单点表达；离线时发送接口静默丢弃（图片返回 false），
 * 因此调用方不能只凭"没有异常"判断送达。
 */
class MiraiMCAdapter(
    override val context: PlatformContext,
    override val metadata: BotAdapterMetadata
) : AbstractBotAdapter() {

    private lateinit var bot: MiraiBot
    private val isRunning = AtomicBoolean(false)

    override fun start(): IBot {
        super.start()
        return this
    }

    override fun doStart() {
        if (!isRunning.compareAndSet(false, true)) return
        val rawBotId = context.config.getId("bot", "miraimc", "botId")
        val botId = rawBotId?.toLegacyLongOrNull()
        if (botId == null) {
            isRunning.set(false)
            throw IllegalStateException("MiraiMC botId 配置缺失或不是数字：$rawBotId")
        }
        bot = try {
            MiraiBot.getBot(botId)
        } catch (e: Exception) {
            isRunning.set(false)
            throw IllegalStateException("MiraiMC bot $botId is not logged in or does not exist", e)
        }
        // 取到 bot 即视为在线；MiraiMC 没有重连循环，掉线只能靠后续调用失败暴露。
        markOnline()
    }

    override fun doShutdown() {
        isRunning.set(false)
    }

    override fun sendGroupMsg(targetId: String, message: String) {
        if (!isRunning.get()) return
        val gid = targetId.toLegacyLongOrNull()
        if (gid == null) {
            context.log(LogLevel.DEBUG, "[MiraiMC] 群号不是数字，消息未发送：$targetId")
            return
        }
        runCatching {
            bot.getGroup(gid).sendMessage(message)
        }.onFailure { e ->
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "mirai:group:$targetId:text",
                "[MiraiMC] 发送群消息失败 ($targetId): ${e.message}"
            )
        }
    }

    override fun sendUserMsg(targetId: String, message: String) {
        if (!isRunning.get()) return
        val uid = targetId.toLegacyLongOrNull()
        if (uid == null) {
            context.log(LogLevel.DEBUG, "[MiraiMC] 用户号不是数字，消息未发送：$targetId")
            return
        }
        runCatching {
            bot.getFriend(uid).sendMessage(message)
        }.onFailure { e ->
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "mirai:user:$targetId:text",
                "[MiraiMC] 发送私聊消息失败 ($targetId): ${e.message}"
            )
        }
    }

    // 发图返回布尔：连接未就绪与上传失败都必须以 false 上报 —— 只记日志会让调用方
    // 误以为已发出；这两类失败仍记 WARN 并带群号与原因，便于定位。
    // 目标 ID 非数字属调用方传参问题（预期降级，调用方拿到 false），记 DEBUG；
    // 配置里写错的 ID 由启动期 BotIdGuard 统一提示。
    override fun sendGroupImage(targetId: String, imageFile: File): Boolean {
        if (!isRunning.get()) return false
        val gid = targetId.toLegacyLongOrNull() ?: run {
            context.log(LogLevel.DEBUG, "[MiraiMC] 群号不是数字，图片未发送：$targetId")
            return false
        }
        return runCatching {
            val group = bot.getGroup(gid)
            val imageId = group.uploadImage(imageFile)
            group.sendMessageMirai("[mirai:image:$imageId]")
        }.onFailure { e ->
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "mirai:group:$targetId:image",
                "[MiraiMC] 上传并发送群图片失败 ($targetId): ${e.message}"
            )
        }.isSuccess
    }

    override fun sendUserImage(targetId: String, imageFile: File): Boolean {
        if (!isRunning.get()) return false
        val uid = targetId.toLegacyLongOrNull() ?: run {
            context.log(LogLevel.DEBUG, "[MiraiMC] 用户号不是数字，图片未发送：$targetId")
            return false
        }
        return runCatching {
            val friend = bot.getFriend(uid)
            val imageId = friend.uploadImage(imageFile)
            friend.sendMessageMirai("[mirai:image:$imageId]")
        }.onFailure { e ->
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "mirai:user:$targetId:image",
                "[MiraiMC] 上传并发送私聊图片失败 ($targetId): ${e.message}"
            )
        }.isSuccess
    }

    override fun sendUserImage(targetId: String, imageBytes: ByteArray): Boolean {
        if (!isRunning.get()) return false
        val temp = File.createTempFile("plumbot_mirai_", ".png")
        try {
            temp.writeBytes(imageBytes)
            return sendUserImage(targetId, temp)
        } finally {
            runCatching { temp.delete() }
        }
    }

    override fun sendGroupImage(targetId: String, imageBytes: ByteArray): Boolean {
        if (!isRunning.get()) return false
        val temp = File.createTempFile("plumbot_mirai_", ".png")
        try {
            temp.writeBytes(imageBytes)
            return sendGroupImage(targetId, temp)
        } finally {
            runCatching { temp.delete() }
        }
    }

    override fun sendGroupMsgAt(targetId: String, userId: String, message: String) {
        if (!isRunning.get()) return
        val gid = targetId.toLegacyLongOrNull()
        if (gid == null) {
            context.log(LogLevel.DEBUG, "[MiraiMC] 群号不是数字，@ 消息未发送：$targetId")
            return
        }
        val uid = userId.toLegacyLongOrNull()
        if (uid == null) {
            context.log(LogLevel.DEBUG, "[MiraiMC] 用户号不是数字，@ 消息未发送：$userId")
            return
        }
        runCatching {
            val group = bot.getGroup(gid)
            group.sendMessageMirai(formatMiraiGroupAtMessage(uid, message))
        }.onFailure { e ->
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "mirai:group:$targetId:at",
                "[MiraiMC] 发送群 @ 消息失败 ($targetId): ${e.message}"
            )
        }
    }

    override fun sendGroupMsgAtAll(targetId: String, message: String) {
        if (!isRunning.get()) return
        val gid = targetId.toLegacyLongOrNull()
        if (gid == null) {
            context.log(LogLevel.DEBUG, "[MiraiMC] 群号不是数字，@全体 消息未发送：$targetId")
            return
        }
        runCatching {
            val group = bot.getGroup(gid)
            group.sendMessageMirai("[mirai:at:all] $message")
        }.onFailure { e ->
            context.logRateLimited(
                LogLevel.WARN, "adapter", "send_fail", "mirai:group:$targetId:at_all",
                "[MiraiMC] 发送群 @全体 消息失败 ($targetId): ${e.message}"
            )
        }
    }

    override fun preloadGroupCaches() {
        if (!isRunning.get()) return
        runCatching {
            context.config.getGroups().forEach { groupId ->
                val gid = groupId.toLegacyLongOrNull()
                if (gid == null) {
                    context.log(LogLevel.DEBUG, "[MiraiMC] 群号不是数字，已跳过缓存预热：$groupId")
                    return@forEach
                }
                bot.getGroup(gid).members.forEach {
                    primeGroupMember(
                        groupId,
                        MemberInfo(it.id.toString(), it.nick, it.nameCard, permissionToRole(it.permission))
                    )
                }
            }
        }.onFailure { e ->
            context.log(LogLevel.WARN, "[MiraiMC] 预热群成员缓存时出现异常: ${e.message}")
        }
    }

    override fun loadGroupName(groupId: String): CompletableFuture<String> {
        val future = CompletableFuture<String>()
        try {
            val gid = groupId.toLegacyLongOrNull()
            if (gid == null) {
                future.completeExceptionally(IllegalArgumentException("群号不是数字：$groupId"))
                return future
            }
            future.complete(bot.getGroup(gid).name)
        } catch (e: Exception) {
            future.completeExceptionally(e)
        }
        return future
    }

    override fun fetchMember(groupId: String, userId: String): CompletableFuture<MemberInfo?> {
        val future = CompletableFuture<MemberInfo?>()
        try {
            val gid = groupId.toLegacyLongOrNull()
            val uid = userId.toLegacyLongOrNull()
            if (gid == null || uid == null) {
                future.completeExceptionally(IllegalArgumentException("群号或用户号不是数字：$groupId / $userId"))
                return future
            }
            val member = bot.getGroup(gid).getMember(uid)
            if (member == null) {
                // 目标不在群内是正常数据状态：以 null 表达，避免缓存层当作加载失败刷 WARN。
                future.complete(null)
            } else {
                future.complete(MemberInfo(member.id.toString(), member.nick, member.nameCard, permissionToRole(member.permission)))
            }
        } catch (e: Throwable) {
            future.completeExceptionally(e)
        }
        return future
    }

    private fun permissionToRole(permission: Int): String = when (permission) {
        2 -> "owner"
        1 -> "admin"
        else -> "member"
    }
}

/** 单条 @ 消息的 Mirai 码构造；抽成纯函数以便测试直接校验数字账号的拼接结果。 */
internal fun formatMiraiGroupAtMessage(userId: Long, message: String): String =
    "[mirai:at:$userId] $message"
