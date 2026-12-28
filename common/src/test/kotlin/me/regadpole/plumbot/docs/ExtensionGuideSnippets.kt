// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.docs

import me.regadpole.plumbot.api.ListenerHandle
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.PlumBotAPI
import me.regadpole.plumbot.api.PlumBotApiProvider
import me.regadpole.plumbot.api.Plugin
import me.regadpole.plumbot.api.bot.BotCapability
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.api.platform.PlatformTaskHandle
import me.regadpole.plumbot.api.bot.ui.ActionBinding
import me.regadpole.plumbot.api.bot.ui.ActionId
import me.regadpole.plumbot.api.bot.ui.ActionRegistration
import me.regadpole.plumbot.api.bot.ui.ActionSpec
import me.regadpole.plumbot.api.bot.ui.ActionUsage
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.BotUi
import me.regadpole.plumbot.api.bot.ui.CommandAccess
import me.regadpole.plumbot.api.bot.ui.CommandArgumentMode
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.api.bot.ui.CommandRegistration
import me.regadpole.plumbot.api.bot.ui.CommandSpec
import me.regadpole.plumbot.api.bot.ui.ConversationRef
import me.regadpole.plumbot.api.bot.ui.Field
import me.regadpole.plumbot.api.bot.ui.SendResult
import me.regadpole.plumbot.api.bot.ui.UiElement
import me.regadpole.plumbot.api.bot.ui.UiMessage
import me.regadpole.plumbot.bot.BotEventDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 扩展开发手册（`coding-docs/extension-guide.md`）中示例的**可编译版本**：文档不会被编译，
 * 示例与源码脱节时错误长期无人发现；固化成本文件后，任何 API 改名/改签名都会让
 * `:common:compileTestKotlin` 直接失败，文档与代码不可能再各说各话。
 *
 * 维护约定：改**文档示例**时同步改这里；只引用公开契约（`:api` 与 `:common` 的 @PublicApi 面）。
 */
@Suppress("unused")
object ExtensionGuideSnippets {

    /** ① 可空获取 API 实例。 */
    fun apiOrNull(): PlumBotAPI? = PlumBotApiProvider.getInstanceOrNull()

    /** ② 能力位名称。 */
    fun declaredCapabilities(): Set<BotCapability> = setOf(
        BotCapability.GROUP_MESSAGE_SEND,
        BotCapability.IMAGE_SEND,
        BotCapability.GROUP_MESSAGE_RECEIVE,
        BotCapability.GROUP_MEMBER_QUERY,
    )

    /** ③ 绑定查询是 **suspend** 函数。 */
    suspend fun bindingOf(api: PlumBotAPI, playerName: String): String? = api.getBindingUser(playerName)

    suspend fun bindingOf(api: PlumBotAPI, uuid: UUID): String? = api.getBindingUser(uuid)

    suspend fun accountsOf(api: PlumBotAPI, qq: String): Map<String, UUID?> = api.getBindingAccounts(qq)

    /** ④ 事件订阅：返回句柄，用 `close()` 注销。 */
    fun subscribeGroupMessages(): ListenerHandle =
        BotEventDispatcher.registerGroupMessageHandler { event ->
            event.groupId
            event.userId
            event.message
        }

    /** ⑤ 调度：平台契约是 `runAsync` / `runLater(Duration)`。 */
    fun runAsync(context: PlatformContext, body: () -> Unit): PlatformTaskHandle =
        context.scheduler.runAsync(body)

    /** `Duration` 是 **`kotlin.time.Duration`**（`2.seconds`），不是 `java.time.Duration` —— 传错编译期即失败。 */
    fun runLater(context: PlatformContext, body: () -> Unit): PlatformTaskHandle =
        context.scheduler.runLater(2.seconds, body)

    /** ⑥ Bot UI：facade 绑定插件代际，重新启用要重新获取。 */
    @OptIn(ExperimentalApi::class)
    fun botUi(plugin: Plugin): BotUi = PlumBotApiProvider.getBotUi(plugin)

    /** ⑦ Bot UI 指令：id 必须是插件名小写 + 本地 ID。 */
    @OptIn(ExperimentalApi::class)
    fun registerPingCommand(ui: BotUi, plugin: Plugin): CommandRegistration =
        ui.registerCommand(
            CommandSpec(
                id = CommandId(plugin.name.lowercase(Locale.ROOT) + ":ping"),
                displayName = "延迟检测",
                triggers = listOf("ping"),
                access = CommandAccess.EVERYONE,
                argumentMode = CommandArgumentMode.NONE,
                caseInsensitive = true,
            ) { invocation ->
                invocation.respond(UiMessage(elements = listOf(UiElement.Text("pong"))))
            },
        )

    /** ⑧ Bot UI 动作：注册后才可发送回调按钮。 */
    @OptIn(ExperimentalApi::class)
    fun registerApproveAction(ui: BotUi): ActionRegistration =
        ui.registerAction(
            ActionSpec(
                actionId = ActionId("approve"),
                usage = ActionUsage.ONE_SHOT,
                binding = ActionBinding.REQUESTER_ONLY,
                access = CommandAccess.BOT_ADMIN,
                revision = 1,
            ),
        )

    /** ⑨ 按钮订阅：handler 非 suspend，耗时/挂起操作自行切协程。 */
    @OptIn(ExperimentalApi::class)
    fun subscribeApprovals(ui: BotUi, scope: CoroutineScope): ListenerHandle =
        ui.subscribeInteractions { event ->
            if (event.actionId == ActionId("approve")) {
                scope.launch {
                    event.context.respond(UiMessage(elements = listOf(UiElement.Text("已处理"))))
                }
            }
        }

    /** ⑩ 按能力选择字段或纯文本；helper 只演示签名，真实发送需从指令/交互上下文取 ref。 */
    @OptIn(ExperimentalApi::class)
    suspend fun sendStatus(ui: BotUi, target: ConversationRef, requester: ActorRef?): SendResult {
        val message = if (ui.capabilities(target).fields) {
            UiMessage(title = "状态", elements = listOf(UiElement.Fields(listOf(Field("TPS", "20.0")))))
        } else {
            UiMessage(elements = listOf(UiElement.Text("状态：TPS 20.0")))
        }
        return if (requester == null) ui.send(target, message) else ui.send(target, message, requester)
    }
}
