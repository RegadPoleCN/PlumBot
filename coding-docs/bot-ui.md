# Bot UI 开发手册（实验性）

Bot UI 是 `:api` 内 `me.regadpole.plumbot.api.bot.ui` 包的结构化消息与交互接口：插件可以发送标题、字段、图片、按钮，注册指令与一次性/可重复动作，并接收按钮点击。它和旧 `PlumBotAPI` 发送方法**并存**：旧方法继续走 Legacy lane，不经过 Bot UI 的消息校验、能力规划与 grant 存储。

> 状态：所有 `api.bot.ui` 类型都标注 `@ExperimentalApi`，需要 `@OptIn(ExperimentalApi::class)`；小版本可能调整。生产插件请在编译时固定 PlumBot 产物，并在升级后重新编译。

## 1. 能做什么，不能做什么

| 能做 | 说明 |
|---|---|
| 结构化消息 | `UiMessage` 包含标题、文本、字段、图片、分隔线与动作行；由核心统一校验、能力协商和降级 |
| 链接按钮 / 回调按钮 | 链接按钮直接跳转；回调按钮由核心签发不透明 grant，点击回到插件订阅 |
| 指令目录 | 文本指令、平台原生指令面共用同一 `CommandSpec` 与 handler |
| 单次/可重复动作 | `ONE_SHOT` 跨重启至多消费一次；`REUSABLE` 可多次点击 |
| 权限与归属 | 动作/指令绑定插件代际；`REQUESTER_ONLY` 绑定发送者；`BOT_ADMIN` 复用 `admins` 配置 |

| 不能做 | 替代方案 |
|---|---|
| 把 `ConversationRef`/`ActorRef` 还原成 QQ 号、群号、JSON 或 SDK 对象 | 引用只在核心内解释；插件只把它当作不透明句柄 |
| 自己构造引用，或把别的 bot 实例的引用拿来发送 | 从 `CommandInvocation`/`UiInteractionEvent` 获取；bot 重载后旧引用失效 |
| 在 `UiMessage` 里放平台专属卡片 JSON、选择菜单、模态框 | v1 不提供平台扩展；按公共语义表达，adapter 自行选择呈现 |
| 用 Bot UI 绕过旧 API 的权限或业务校验 | 业务权限仍由插件自己检查；核心只做 `EVERYONE`/`BOT_ADMIN` |
| 保证消息一定按原生样式显示 | 平台不支持时核心降级并返回 `DEGRADED`；无法保持语义时抛 `UiUnsupportedException` |

## 2. 入口与生命周期

入口是 `PlumBotApiProvider.getBotUi(plugin)`。它返回一个绑定该插件**当前代际**的 scoped facade，而不是全局单例。

```kotlin
@OptIn(ExperimentalApi::class)
class MyPlugin : JavaPlugin() {
    private lateinit var ui: BotUi
    private val pluginHandle = object : Plugin {
        override val name: String get() = this@MyPlugin.name
        override val version: String get() = this@MyPlugin.description.version
        override val isEnabled: Boolean get() = this@MyPlugin.isEnabled
    }

    override fun onEnable() {
        ui = PlumBotApiProvider.getBotUi(pluginHandle)
    }
}
```

要点：

- `getBotUi` 在 Bot UI runtime 未初始化/已停用时抛 `IllegalStateException`；插件被禁用时抛 `UiInteractionClosedException("插件未启用")`。
- `getBotUiOrNull` 只在 runtime 不存在时返回 `null`；插件无效仍抛异常。
- facade 捕获获取时的 `pluginKey` + generation。插件停用/重载后，旧 facade 的 `send`、`capabilities`、`register*`、`subscribe*` 抛 `UiInteractionClosedException`；重新启用要在 `onEnable` 重新获取。
- 持有 `BotUi` 不等于有 Bot 在线。没有当前 bot 时，`send`/`capabilities` 抛 `BotNotReadyException`；注册和订阅仍可建立，等 bot 上线后生效。
- 注册返回的 `CommandRegistration`/`ActionRegistration`、订阅返回的 `ListenerHandle` 都可以主动 `close()`；插件停用时统一生命周期也会关闭，不要重复依赖两条路径做业务副作用。

## 3. 发送结构化消息

### 3.1 目标引用从哪里来

插件**不能构造**合法 `ConversationRef`/`ActorRef`。v1 只有两个来源：

1. 指令 handler 的 `CommandInvocation.target` 与 `invocation.actor`（文本、原生指令、卡片按钮都走同一个 handler）。
2. 交互订阅的 `UiInteractionEvent.target` 与 `event.actor`。

如果只是给 `groups` 里的群发纯文本，继续用旧 `PlumBotAPI.sendGroupMessage`：它不需要引用，仍是 Legacy lane，没有卡片/按钮能力。需要主动给任意群发结构化消息的公共入口，v1 没有开放；这类需求先走旧 API 或等平台扩展。

引用只在当前 bot 实例内有效；`/plumbot reload` 或 Bot 重连产生新实例后，旧引用发送会抛 `BotNotReadyException`。引用不是权限凭据：拿到某个群的引用不会自动获得该群的管理权限。

### 3.2 能力、降级与结果

`capabilities(target)` 返回当前目标会话的实时能力；`send` 内部也每次重新解析，不会跨发送缓存。发送前按需检查，但不要把它当永久承诺：

```kotlin
val caps = ui.capabilities(target)
val message = if (caps.fields) {
    UiMessage(title = "服务器状态", elements = listOf(
        UiElement.Fields(listOf(Field("TPS", "20.0"), Field("在线", "12")))
    ))
} else {
    UiMessage(elements = listOf(UiElement.Text("服务器状态\nTPS：20.0\n在线：12")))
}
val result = ui.send(target, message)
```

`SendResult` 的语义：

- `deliveryMode = NATIVE`：所有元素/动作按请求原生呈现；`DEGRADED`：至少一处布局/样式/交互降级，`warnings` 说明原因。
- `messageRef` 可能为 `null`（平台没有消息 ID、旧 adapter、或结果不确定），**不等于失败**；不要用它判断是否发出。
- 失败通过异常表达，没有 `SendResult.FAILED`：
  - `UiValidationException`：结构、长度、URL、本地图片、动作注册/命令存在性等发送前校验失败；`fields` 指出位置。
  - `UiUnsupportedException`：平台无法保持必需语义（例如没有回调能力却要求 `Submit`，或数据库不可用无法签发 grant）。
  - `BotNotReadyException`：没有当前 bot、引用属于旧实例、bot 未在线。
  - `BotMessageSendException`：adapter 明确拒绝或协议层发送失败；平台异常原样透传，其他异常会被包装。
  - `UiInteractionClosedException`：facade 代际失效、上下文过期/已响应/已关闭。
  - `CancellationException` 原样抛出，不要吞掉；取消只停止等待，不撤回已交给协议层的消息。

核心不会静默丢弃动作或字段：无法保持语义时抛异常；能降级时返回 `DEGRADED` 并给出 warning。插件应把 `warnings` 记录到自己的日志，而不是假设发送完全按请求呈现。

### 3.3 消息构造

`UiMessage` 的元素按顺序排列；`fallbackText` 是纯文本兜底（没有元素时也可用，但不能单独构成消息）。示例：

```kotlin
val message = UiMessage(
    title = "封禁申请",
    elements = listOf(
        UiElement.Text("玩家 **Steve** 申请解封。"),
        UiElement.Fields(listOf(Field("原因", "误判"), Field("时间", "2026-12-25"))),
        UiElement.Divider
    ),
    actions = listOf(
        ActionRow(listOf(
            Action.Link("查看规则", "https://example.com/rules"),
            Action.Submit("同意", ActionId("ban.approve"), JsonValue.Obj(mapOf("id" to JsonValue.Str("42"))))
        ))
    )
)
```

标题/字段/图片/按钮是否原生呈现由 `UiCapabilities` 决定；图片 v1 只接受本地 `File` 或 `ByteArray`，不抓远程 URL。动作行超过单行上限时核心会重排并返回 `ACTION_REFLOWED`。

## 4. 按钮与交互

### 4.1 声明动作

回调按钮必须先在当前插件代际注册 `ActionSpec`，否则发送时 `UiValidationException`：

```kotlin
val registration = ui.registerAction(
    ActionSpec(
        actionId = ActionId("ban.approve"),
        usage = ActionUsage.ONE_SHOT,
        binding = ActionBinding.REQUESTER_ONLY,
        access = CommandAccess.BOT_ADMIN,
        ttl = java.time.Duration.ofMinutes(30),
        revision = 1
    )
)
```

- `ActionId` 是插件命名空间内的本地 ID：`[a-z0-9][a-z0-9._-]{0,47}`，不要带插件前缀。
- `revision` 从 1 开始；payload 结构或语义变化时必须递增，否则旧按钮会按新契约解释旧 payload。只改文案/样式可不变。
- `ttl` 是 `java.time.Duration`；显式 `<= 0` 注册失败。实际有效期还会被 `bot-ui.action.max-ttl` 截断，截断时发送返回 `GRANT_TTL_CLAMPED`。
- `usage=ONE_SHOT` 跨重启至多成功消费一次；`REUSABLE` 可多次点击，但每次仍重新校验归属/权限/策略。
- `binding=REQUESTER_ONLY` 要求发送时用四参数 `send(target, message, requester)`；三参数发送这类消息会失败。`ANY_MEMBER` 允许同一会话内其他成员点击。
- `access=BOT_ADMIN` 复用 PlumBot 的 `admins` 配置；业务级权限（例如只能审批自己服务器的申请）必须由插件在 handler 里再查。

### 4.2 订阅点击

`registerAction` 只声明策略；点击处理由 `subscribeInteractions` 接收：

```kotlin
val sub = ui.subscribeInteractions { event ->
    if (event.actionId.value != "ban.approve") return@subscribeInteractions
    val id = (event.payload as? JsonValue.Obj)?.fields?.get("id")?.let { (it as? JsonValue.Str)?.value }
    if (id == null) {
        event.context.respond(UiMessage(elements = listOf(UiElement.Text("请求数据无效"))))
        return@subscribeInteractions
    }
    event.context.respond(UiMessage(elements = listOf(UiElement.Text("已同意：" + id))))
}
```

`UiInteractionEvent` 提供 `target`、`actor`、`actionId`、`payload`、`message`、`eventId` 和 `context`。`eventId` 是核心归一化后的稳定事件 ID（同一 bot 实例内平台重投相同 ID 会去重）；不要把它当业务主键，业务幂等仍由 `ONE_SHOT` 或插件自己的状态保证。

`payload` 来自数据库中的明文 JSON，最大 8192 字节/32 层容器；**不可信**，必须像外部输入一样校验，不能放密钥。

### 4.3 respond / followUp 语义

- 每次交互上下文最多一次首响 `respond`；成功后可用 `followUp` 追加消息，可多次。
- 首响失败（包括校验/不支持/平台失败）后上下文关闭，不能重试；`followUp` 在首响成功前调用会抛 `UiInteractionClosedException`。
- 上下文默认 `bot-ui.interaction.context-ttl=5m`；过期、插件停用/重载、Bot 停止都会关闭。关闭后旧 `context`/旧 facade 一律抛异常。
- 同一上下文的 `respond`/`followUp` 串行执行，await 顺序保持；不同上下文之间不保证顺序。
- 多个订阅者会收到同一次点击的**同一个**事件实例；只有一个能成功首响，其他 `respond` 得到 `UiInteractionClosedException`。handler 抛出的普通异常会被核心审计并隔离，不影响其他订阅者/线程。
- adapter 已按平台能力执行 ACK/defer；慢业务应尽快 `respond`，不要在 handler 里阻塞平台事件线程（handler 本身在核心协程中执行，可以 suspend）。

### 4.4 持久化、配额与失效

回调按钮需要持久 grant 存储，复用现有 SQLite/MySQL 数据源。行为：

- 发送带 `Submit`/`RunCommand` 的消息前先写库；写库失败直接失败，不会出现“消息有按钮但服务端没有授权”。
- adapter 明确未接受/抛错：本次新铸 grant 回滚；adapter 已受理或结果不确定：保留 grant（按钮应可点）。
- 点击时条件消费；`ONE_SHOT` 并发点击只有一个成功，跨重启也不会复活。
- 数据库不可用：`capabilities` 报告 `submitButtons=false`/`runCommandButtons=false`；`Submit` 发送失败，`RunCommand` 降级为文本；点击 fail-closed。
- 插件停用/重载、关闭注册句柄、Bot 重载只让按钮**暂时不可用**，不删除数据库记录。重新启用并注册同一 `pluginKey`+`pluginVersion`+`actionId`+`revision`+策略快照后，旧按钮恢复；要永久失效，递增插件版本或 `revision`，或等 TTL。
- 每个 `botScope` 默认最多 10000 个 ACTIVE 未过期 grant；满时发送前失败。过期/终态记录按 `persistence.retention` 清理。
- `botScope = bot.type + ":" + bot-ui.persistence.scope`。同一数据库接多个服务器/多个 bot 时，每个实例必须用不同 scope；修改 scope 会让旧按钮失效。

## 5. 指令

### 5.1 注册文本指令

```kotlin
val cmd = ui.registerCommand(
    CommandSpec(
        id = CommandId("myplugin:ping"),
        displayName = "延迟检测",
        triggers = listOf("ping", "延迟"),
        description = "检测服务器延迟",
        usage = "/ping",
        access = CommandAccess.EVERYONE,
        argumentMode = CommandArgumentMode.NONE,
        caseInsensitive = true
    ) { invocation ->
        invocation.respond(UiMessage(elements = listOf(UiElement.Text("pong"))))
    }
)
```

- `CommandId` 必须是 `pluginKey + ":" + 本地 ID`，`pluginKey` 是插件名小写（`Locale.ROOT`）；本地部分 `[a-z0-9][a-z0-9._-]{0,47}`。
- `triggers` 不含 `command.prefix`；第一个是主触发名。`argumentMode` 只约束文本匹配：`NONE` 不接受参数，`OPTIONAL` 接受 0/1 段，`REQUIRED` 必须有非空参数；不解析/不校验参数格式，handler 自己校验 `invocation.arguments`。
- `caseInsensitive=true` 只影响触发名匹配，不改变 `CommandId`/显示名/参数。
- 文本指令按 `bot-ui.builtin-command-owner` 选择执行所有者：`catalog`（默认）先走统一目录（内置+插件）；`legacy` 先走旧内置命令，未命中再尝试核心插件目录。两种模式都不会双回复。原生指令/按钮回调不受该开关影响。
- 内置命令优先级高于插件；触发名冲突时目录会产生遮蔽 warning，插件命令可能永远匹配不到。选触发名时避开 `command.keys.*` 和 `help`/`帮助`。
- `commands` 属性可枚举当前目录；`CommandDescriptor` 是只读视图，不暴露 handler。

### 5.2 原生指令面

adapter 若实现 `NativeCommandSurface`，核心会把目录投影为平台原生命令（名称净化、长度截断、非法字符替换、重名去重）。`nativeName`/`nativeDescription` 只是偏好，平台约束可能改写；别名不会全部投影。

`NativeCommandProjection` 除 `textPrompt`（展示提示，含参数占位符）外，还携带 `insertText`（用户点击后实际填入的文本：prefix + 首个触发词，不含参数占位符）、`adminOnly`（对应 `CommandAccess.BOT_ADMIN`）与 `builtIn`（目录中的内置命令）。平台约束可能按 `insertText` 的显示宽度过滤或截断。

QQ 官方 adapter 原生指令面默认关闭：只有 `bot.qqofficial.native_panels_enabled=true` 或 `c2c_menu_enabled=true` 时 `nativeCommands` 才非空，否则为 `null` 且零请求。开启后：

- `native_panels_enabled`：经 `/v2/panels` 对账，只创建/更新 remark 为 `plumbot:<scope>` 的 PlumBot 自有面板（空期望不新建、已有其它面板不碰、不自动删）。群 scope 含内置+插件命令，单聊 scope 只含插件命令；面板最多 20 项，`insertText` 为空/含空白/显示宽度超过 14（CJK/全角按 2、ASCII 按 1）的投影跳过，描述按显示宽度截断 30。
- `c2c_menu_enabled`：经 `PUT /v2/menu` 整份覆盖机器人 QQ 开放平台全局单聊菜单，`send_message` 菜单项只取非内置且 `insertText` 显示宽度 ≤10 的投影，最多 10 项，不足 1 项不 PUT。开启前确认它会影响该机器人的全局单聊菜单。
- 两者受平台能力约束、默认关闭；关闭不改动平台已有面板/菜单。以上真机行为未验证，未获平台资格前保持关闭。

其他 adapter 支持时，文本与原生共用同一 handler；`source` 只用于审计/呈现，不能改变业务语义。

## 6. 配置与依赖

Bot UI 复用现有 `config.yml` 与 `datasource.yml`，不新增运行期库。关键配置：

```yaml
bot-ui:
  builtin-command-owner: "catalog"   # legacy 仅临时兼容
  action:
    default-ttl: "15m"
    max-ttl: "24h"
    max-active: 10000
  persistence:
    scope: "default"                # 同库多服务器必须各自唯一
    retention: "24h"
  interaction:
    context-ttl: "5m"
  dedupe:
    ttl: "1h"
    max-entries: 100000
  audit:
    enabled: true
  # limits 可选，只可收紧，不能放宽；见 common/src/main/resources/config.yml
```

完整默认值与逐键注释见 [`common/src/main/resources/config.yml`](../common/src/main/resources/config.yml)；服主视角说明见根 [README 的 Bot UI 配置节](../README.md#bot-ui-配置bot-ui)。

## 7. 从旧 API 迁移

旧 `PlumBotAPI` 不需要迁移：它仍是 `@PublicApi`，继续走 Legacy lane，行为、异常与旧 adapter 兼容性不变。Bot UI 是**增量**入口，不是旧 API 的替代品。

| 需求 | 建议入口 |
|---|---|
| 群/私聊纯文本、图片、@、广播 | 继续用旧 `PlumBotAPI.send*`，不要为了“统一”改写成 `BotUi.send` |
| 需要标题/字段/按钮/一次性授权 | 用 `BotUi.send`，目标引用来自指令/交互上下文 |
| 已有旧指令/监听器 | 不改；新功能再注册新的 `CommandSpec`/`ActionSpec` |
| 旧 adapter（OneBot/MiraiMC/Milky） | 继续工作；Bot UI 经 `LegacyUiAdapter` 只能发规划后的纯文本，字段/图片/按钮会降级或明确失败 |

迁移时不要同时用旧 API 和新 `BotUi` 发同一条业务消息：那会产生两条独立消息，且都不具备对方的语义。由业务选择一个入口。

## 8. 平台支持与 QQ 官方注意事项

能力以 `ui.capabilities(target)` 为准，文档只给当前实现事实：

| 能力 | 旧 adapter（OneBot/MiraiMC/Milky） | QQ 官方（v1） |
|---|---|---|
| 纯文本 | ✅ | ✅ |
| 标题/字段/分隔线 | 降级为文本或丢弃 warning | 标题/字段/分隔线支持 |
| 图片 | 旧 API 支持；Bot UI 不支持 | `images_enabled=true`（默认）时报告 `images`，`image_max_bytes` 默认 5 MiB（上限 20 MiB） |
| 链接/回调按钮 | ❌ | `bot.qqofficial.keyboard_enabled=true` 且平台审核通过后开放 |
| 原生指令面 | ❌ | `native_panels_enabled` / `c2c_menu_enabled` 为 true 时提供，默认关闭（见 5.2） |

QQ 官方额外约束：

- `keyboard_enabled` 默认 `false`。QQ 自定义键盘需要平台审核；未审核就上报按钮能力会把平台拒绝伪装成发送失败，所以默认关闭。开启前先确认机器人资格与审核状态。
- `images_enabled` 默认 `true`（富媒体 `msg_type=7` 分片上传）；关闭时 `ui.capabilities.images=false`，图片在发送前被拒绝。`markdown_images_enabled` 默认 `true`，仅在同时开启 `images_enabled` 与 `keyboard_enabled`、且消息含动作和本地图片时，把图片经 `/v2/media-images` 上传后以 `qqbot-media://` 内嵌到同一条 `msg_type=2` Markdown + 键盘消息；任一上传阶段失败整条回退旧的分条路径（不混用），发送已开始后不回退；关闭时零 `/v2/media-images*` 请求。
- 群被动回复窗口 60 分钟、每条消息最多 5 次回复（管理员为群主/管理员时 50 次）；主动消息有独立配额且用户可关闭。适配器内部维护窗口，插件不要假设无限回复。
- 按钮点击走 QQ 交互回调；`ONE_SHOT` 的消费与 `respond` 语义不变。没有键盘能力时 `Submit` 发送前失败，`RunCommand` 按核心规则降级为“请发送：/xxx”文本。
- 群 @ 用 `<qqbot-at-user id="..." />`，@全体用 `<qqbot-at-everyone />`；这些是 adapter 的呈现细节，不要写进 `UiMessage` 的平台字段。
- 平台受控能力默认关闭：`group_info_enabled`（群资料，白名单 11253）、`member_query_enabled`（成员查询内邀）、`bot_state_enabled`（群状态，影响 5/50 次被动上限与 @全体/主动本地预检）、`native_panels_enabled` / `c2c_menu_enabled`（面板/菜单）。获授权前不要开启；关闭时零受控接口请求且不报告对应能力。
- 真机/沙箱验收尚未执行：群/单聊权限、被动回复窗口与 `msg_seq`、按钮回调实际可用性、指令面板开放条件、Markdown/图片/长度限制、平台重投 eventId、ACK/首响截止。未验证项不得在能力表里报告为可用。

## 9. 禁做清单

1. 不要构造/强转 `ConversationRef`、`ActorRef`、`MessageRef`；不要从引用反推平台 ID、token 或 JSON。
2. 不要把 grant token、按钮 payload、原始平台 ID 写入日志、审计、消息或第三方存储。
3. 不要假设 `capabilities` 永远为真；每次发送前按目标会话检查，并处理 `DEGRADED`/异常。
4. 不要静默丢弃动作/字段来“让它发出去”；要么按能力降级，要么让核心抛 `UiUnsupportedException`/`UiValidationException`。
5. 不要在 `UiMessage` 里塞平台专属按钮/卡片结构；平台扩展是后置路线，v1 不开放。
6. 不要在 `respond` 成功后再次 `respond`；后续消息用 `followUp`。
7. 不要用 `eventId` 当业务幂等键；用 `ONE_SHOT` 或插件自己的事务/状态。
8. 不要用 `ActionId`/grant token 当权限凭据；每次点击核心都会重查归属、动作策略和权限，业务权限仍要插件自己查。
9. 不要在自己的 `onDisable` 里对已关闭的 facade 做有业务副作用的清理；生命周期已统一关闭注册/订阅，业务状态用幂等清理。
10. 不要在旧 adapter 上声称按钮/富消息可用；能力表由 adapter 报告，插件不要自己补。

## 10. 排障

| 现象 | 先查 |
|---|---|
| `BotNotReadyException` | 当前 bot 是否在线；引用是否来自旧 bot 实例（重载后需重新获取） |
| `UiInteractionClosedException` | facade 是否来自已停用代际；上下文是否已响应/过期/插件重载 |
| `UiValidationException(fields=...)` | 字段值/URL/本地图片/动作是否注册/命令是否存在；按 `fields` 定位 |
| `UiUnsupportedException(capability=...)` | 目标平台是否支持该能力；QQ 键盘是否开启并通过审核；数据库是否可用 |
| 按钮发了但点不动 | `keyboard_enabled`、平台审核、`capabilities.submitButtons`、grant 是否被 TTL/版本/scope 判失效 |
| 文本指令没反应 | `bot-ui.builtin-command-owner` 是否为 `catalog`；触发名是否被内置命令遮蔽；prefix 是否正确 |
| 旧按钮在插件升级后失效 | 插件版本或 `ActionSpec.revision` 变了；这是有意的 `ACTION_CHANGED`，重新发送消息 |

相关源码：[`BotUi.kt`](../api/src/main/kotlin/me/regadpole/plumbot/api/bot/ui/BotUi.kt)、[`UiMessage.kt`](../api/src/main/kotlin/me/regadpole/plumbot/api/bot/ui/UiMessage.kt)、[`UiModels.kt`](../api/src/main/kotlin/me/regadpole/plumbot/api/bot/ui/UiModels.kt)、[`config.yml`](../common/src/main/resources/config.yml)。
