# 配置项参考

按「想改什么」查。每个键给**含义 + 默认值 + 什么时候需要动**，展开用法请点回对应功能篇。

> 所有键都在 `config.yml`（白名单文案等在 `messages.yml`，连接池在 `datasource.yml`）。改完执行 `/plumbot reload`：配置、字体、渲染、词库与 **Bot 连接**都会跟着重载；只有 **`database.mode`** 仍然必须重启。

---

## 顶层

| 键 | 默认 | 说明 |
|---|---|---|
| `config_version` | `3` | 配置结构版本，**程序自动维护，别手改** |
| `server.name` | `""` | 服务器标识，出现在状态卡片与跨服消息里 |

### server.name

留空时三端行为不同：

| 平台 | 留空时 `%server%` 的取值 |
|---|---|
| Paper / Spigot | 空字符串 |
| Velocity | 玩家当前所在子服名，取不到兜底 `Proxy` |
| Hytale | 空字符串 |

多服共用一群时**建议填上**，否则群消息分不清是哪个服。

---

## bot

```yaml
bot:
    type: "onebot"          # onebot | miraimc | milky | qqofficial
    onebot:
        address: "localhost:8080"
        token: ""
    miraimc:
        botId: "10000"
    milky:
        base_url: "http://127.0.0.1:3010"
        access_token: ""
        event: "websocket"
        auto_reconnect: true
        request_timeout_ms: 15000
        image_transport: "base64"
        image_max_bytes: 2097152
    qqofficial:
        app_id: ""
        app_secret: ""
        sandbox: false
        request_timeout_ms: 15000
        keyboard_enabled: false
        # 其余开关与默认值见下方 bot.qqofficial
```

| 键 | 默认 | 说明 |
|---|---|---|
| `type` | `onebot` | 用哪个适配器：`onebot` / `miraimc` / `milky` / `qqofficial` |
| `onebot.address` | `localhost:8080` | OneBot 11 WebSocket 地址，`host:port` 或 `ws://host:port` |
| `onebot.token` | `""` | 访问令牌，留空不鉴权 |
| `miraimc.botId` | `10000` | MiraiMC 的机器人账号 |
| `qqofficial.app_id` | `""` | QQ 开放平台机器人 AppID |
| `qqofficial.app_secret` | `""` | QQ 开放平台机器人 AppSecret；明文保存，注意配置文件权限 |
| `qqofficial.sandbox` | `false` | 仅摘要与默认域选择：`true` 且未配置 `api_base_url` 时回落历史兼容域 `https://sandbox.api.sgroup.qq.com` 并启动告警；正式环境为 `false` |
| `qqofficial.request_timeout_ms` | `15000` | 单次 HTTP API 调用超时（毫秒），非正数回落默认值 |
| `qqofficial.keyboard_enabled` | `false` | 是否发送内联键盘按钮（Link/回调按钮）。需要开放平台审核通过；未开启时不宣称按钮能力，带按钮的消息会明确失败 |

`qqofficial` 的图片、群状态、原生面板、主动治理与重试等全部开关见下方 [bot.qqofficial](#botqqofficial)。

`type` 选哪个、怎么接协议端，见 [setup.md](setup.md#1-机器人接入)。

> 三端都支持 `onebot`、`milky` 与 `qqofficial`；`miraimc` 仅 Paper/Spigot 与 Velocity 支持，Hytale 写 `miraimc` 不生效。

### bot.milky

`type: "milky"` 时才读。协议端是 [Milky](https://github.com/SaltifyDev/saltify)，插件通过 Saltify SDK 以 HTTP + 事件通道对接。

| 键 | 默认 | 说明 |
|---|---|---|
| `base_url` | `http://127.0.0.1:3010` | 协议端 HTTP 地址，支持 `host:port`（自动补 `http://`）或完整的 `http://` / `https://` URL；显式写非 http/https 协议会告警 |
| `access_token` | `""` | 访问令牌，留空不鉴权；**不能含空白字符** |
| `event` | `websocket` | 事件通道：`websocket` 或 `sse`。填其他值按 `websocket` 处理 |
| `auto_reconnect` | `true` | 事件通道断线自动重连；插件侧固定为无限次，退避 0.5s 起、上限 10s |
| `request_timeout_ms` | `15000` | 单次 API 调用超时（毫秒），必须为正 |
| `image_transport` | `base64` | 图片传输方式：`base64` 内联进请求体，`file` 落盘后以 `file://` 让协议端读 |
| `image_max_bytes` | `2097152` | base64 直发的图片上限（字节，默认 2 MB）；非正数回落默认值 2 MB |

首次启用会从 Maven 仓库下载约 5.4 MB 运行期依赖（Saltify + Ktor + kotlinx 共 26 个 jar）到 `plugins/PlumBot/libs/`，**不启用 `milky` 就永远不会下载**，产物体积不受影响。离线环境可把 jar 预置进该目录——Libby 发现文件已存在即复用，不重下也不再校验摘要。

两处容易踩的边界：

- **图片超限直接放弃**，不降采样：超过 `image_max_bytes` 的图记一次 `RENDER_SEND_FAILED` 并回落纯文本，不会为了塞进去而重编码。
- **只处理群消息**：好友私聊与临时会话事件一律忽略，与 OneBot 适配器行为一致。

### bot.qqofficial

`type: "qqofficial"` 时才读。凭据来自 QQ 开放平台机器人详情页。敏感值只应通过本地配置注入，不要提交到仓库或写入日志。

连接与凭据：

| 键 | 默认 | 说明 |
|---|---|---|
| `app_id` | `""` | QQ 开放平台机器人 AppID（必填） |
| `app_secret` | `""` | QQ 开放平台机器人 AppSecret（必填）；明文保存，请限制配置文件权限 |
| `sandbox` | `false` | 仅用于摘要和默认域名选择：`true` 且未配置 `api_base_url` 时回落历史兼容域 `https://sandbox.api.sgroup.qq.com` 并启动告警（官方文档未给出沙箱域名） |
| `api_base_url` | `""` | HTTP API 根地址；留空使用 `https://api.bot.qq.com`。必须为 https URL（仅 `localhost` / `127.0.0.1` / `[::1]` 回环测试允许 http），不得含用户信息、查询串或片段，末尾 `/` 会被去掉；非法时 `create()` 抛 `IllegalStateException` |
| `token_url` | `""` | AppAccessToken 地址；留空为 `api_base_url + "/app/getAppAccessToken"`，校验规则同上 |
| `request_timeout_ms` | `15000` | 单次 HTTP API 调用超时（毫秒），非正数回落默认值 |
| `upload_timeout_ms` | `30000` | 上传文件（大图分片）单次请求超时（毫秒） |
| `keyboard_enabled` | `false` | 是否发送内联键盘按钮（Link / 回调按钮）。需开放平台审核通过；未开启时不报告按钮能力，带按钮的消息发送前明确失败 |

图片与平台受控能力（受审核/白名单约束的开关均默认关闭，未获权限时不要打开）：

| 键 | 默认 | 说明 |
|---|---|---|
| `images_enabled` | `true` | 富媒体图片（`msg_type=7`）与分片上传；关闭时不报告 `images` 能力，图片在发送前被拒绝 |
| `markdown_images_enabled` | `true` | 同条 Markdown + 键盘消息内嵌本地图片（需同时开启 `images_enabled` 与 `keyboard_enabled`，且消息含动作与本地图片）；图片经 `/v2/media-images` 上传后以 `qqbot-media://` 引用。任一上传阶段失败整条回退旧的分条路径，发送已开始后不回退；关闭时零 `/v2/media-images*` 请求 |
| `image_max_bytes` | `5242880` | 图片字节上限，范围 1..20971520（默认 5 MiB） |
| `group_info_enabled` | `false` | 群资料 `GET /v2/groups/{id}/info`（平台白名单，未获权限会返回 11253）。关闭时群名直接回落群 ID、零请求；开启后失败也回落群 ID |
| `member_query_enabled` | `false` | 群成员查询、成员缓存与 `GROUP_MEMBER_QUERY` / `GROUP_MEMBER_CHECK` 能力（内邀能力）；关闭时 `fetchMember` 直接完成 null |
| `member_preload_max_pages` | `10` | 成员预热最多翻页数，1..100（每页至多 30 人） |
| `bot_state_enabled` | `false` | 群 `bot_state`（被动次数上限、主动消息开关、管理员权限），平台白名单；失败按保守默认（每消息 5 次、不本地预检）且限流日志 |
| `native_panels_enabled` | `false` | QQ 群指令面板同步：只创建/更新 remark 为 `plumbot:<scope>` 的 PlumBot 自有面板，不碰其它面板、空期望不新建、不自动删；平台能力 |
| `c2c_menu_enabled` | `false` | 单聊快捷菜单同步。**整份覆盖机器人 QQ 开放平台全局单聊菜单**（最多 10 项，不足 1 项不 PUT）；平台能力，确认影响后再开 |
| `c2c_commands_enabled` | `true` | 单聊文本指令入口；内置指令在单聊不派发，插件指令可用 |

主动消息治理与可靠性：

| 键 | 默认 | 说明 |
|---|---|---|
| `proactive_governance_enabled` | `true` | 主动消息本地治理（本地配额与静默时段）；超限时本地拒绝发送 |
| `proactive_bot_qpm` | `30` | 主动消息 Bot 维度每分钟上限 |
| `proactive_per_relationship_qpm` | `20` | 主动消息单会话每分钟上限 |
| `proactive_per_group_daily` | `1000` | 主动消息单群每日上限 |
| `proactive_per_friend_daily` | `1000` | 主动消息单好友每日上限 |
| `proactive_quiet_hours_enabled` | `true` | 主动消息静默时段（Asia/Shanghai 00:00:00–05:59:59）内不主动发送 |
| `at_all_daily_limit` | `1` | 每群每日 @全体 次数上限，0 表示本地禁用 |
| `event_dedupe_ttl_ms` | `3600000` | 事件去重 TTL（毫秒） |
| `event_dedupe_max_entries` | `10000` | 事件去重条目上限 |
| `retry_max_attempts` | `3` | 失败重试最大尝试次数（含首次），1..10 |
| `retry_base_delay_ms` | `1000` | 指数退避基础延迟（毫秒） |
| `retry_max_delay_ms` | `30000` | 指数退避最大延迟（毫秒）；小于基础延迟时告警并回落默认值 |
| `retry_jitter_ratio` | `0.2` | 重试抖动比例，0..1 |

数值非法或越界时回落默认值并告警。审核/白名单类能力默认关闭：未获平台审批前保持关闭即可，关闭状态不发任何受控接口请求。真机/沙箱验收尚未执行，以上为当前实现事实。

---

## groups / admins

```yaml
groups:
    - "10000"
admins:
    - "10000"
```

| 键 | 说明 |
|---|---|
| `groups` | 机器人响应的群 / 频道 ID。不在列表里的群**完全没反应** |
| `admins` | 可执行管理指令与远程控制台的账号 |

填的都是**账号 ID**（QQ 号 / 频道 ID），不是昵称。

`admins` 同时是远程控制台的唯一权限来源——加进去就等于给了控制台，详见 [remote-console.md](remote-console.md#8-安全建议)。

---

## command

```yaml
command:
    prefix: "/"
    keys:
        list: ["在线人数"]
        addBind: ["申请白名单"]
        deleteBind: ["删除白名单"]
        queryBind: ["查询白名单"]
        status: ["status", "tps", "状态"]
        remote_console: ["cmd", "console", "执行"]
        avatar: ["avatar", "头像"]
```

| 键 | 说明 |
|---|---|
| `prefix` | 群指令前缀，默认 `/` |
| `keys.*` | 每个功能的触发词列表（**不含前缀**），可写多个同义词 |

改触发词后记得同步改 `messages.yml` 的 `help` 数组，否则帮助列表和实际指令对不上。

完整用法见 [commands.md](commands.md)。

---

## feature

### feature.load

```yaml
feature:
    load:
        enable: true
```

机器人上线 / 下线时是否在群里广播。

---

### feature.message

```yaml
feature:
    message:
        enable: true
        to_group: true
        to_server: true
        mode: 0
        prefix: "#"
        console_echo: true
```

| 键 | 默认 | 说明 |
|---|---|---|
| `enable` | `true` | 消息转发总闸 |
| `to_group` | `true` | 游戏聊天 → 群 |
| `to_server` | `true` | 群消息 → 游戏 |
| `mode` | `0` | `0` 全转发；`1` 只转发 `prefix` 开头；其他值不转发 |
| `prefix` | `"#"` | `mode: 1` 时的前缀 |
| `console_echo` | `true` | 转发到游戏时是否同时写控制台（**Hytale 必须开**） |

展开见 [forwarding.md](forwarding.md#1-两个方向)。

---

### feature.list

```yaml
feature:
    list:
        enable: true
```

`/在线人数` 是否可用。**注意**：这只是「指令能不能用」，回图还是回文字看 `render.outputs.list`。

---

### feature.bind

白名单核心配置。

```yaml
feature:
    bind:
        enable: true
        whitelist: true
        login_cache_ttl_seconds: 300
        login_lookup_timeout_ms: 500
        maxNum: 1
        adminBypass: true
        require_in_group: false
```

| 键 | 默认 | 范围 | 说明 |
|---|---|---|---|
| `enable` | `true` | — | 白名单功能总开关。**关掉后申请、退群解绑、登录校验全部停止** |
| `whitelist` | `true` | — | 是否真的拦截登录。只想临时放行所有人，改这个而不是 `enable` |
| `login_cache_ttl_seconds` | `300` | 1–3600 | 登录校验缓存时长。命中不查库；过期后最长再复用 60 秒陈旧结果 |
| `login_lookup_timeout_ms` | `500` | 50–5000 | 单次查询等待上限。超时按「校验不可用」拒绝（查不到就不放人） |
| `maxNum` | `1` | — | 每账号可绑游戏 ID 数 |
| `adminBypass` | `true` | — | 管理员绑定跳过 `maxNum` |
| `require_in_group` | `false` | — | 代绑时校验对方在群内（自助申请不重复校验） |

**最常见误配**：把 `enable` 当「申请功能开关」关掉，结果白名单校验也一起停了。详见 [whitelist.md](whitelist.md#3-三层判定)。

---

### feature.joinAndLeave

```yaml
feature:
    joinAndLeave:
        enable: true
        joinProxy: true
        leaveProxy: true
        changeServer: false
```

| 键 | 默认 | 说明 | 平台 |
|---|---|---|---|
| `enable` | `true` | 总开关 | 全部 |
| `joinProxy` | `true` | 进服播报 | 全部 |
| `leaveProxy` | `true` | 退服播报 | 全部 |
| `changeServer` | `false` | 切服播报 | **仅 Velocity** |

> 进服时 PlumBot 会**先补写玩家 UUID** 再决定是否播报，所以关掉 `joinProxy` 不影响 UUID 补写。

---

### feature.death

```yaml
feature:
    death:
        enable: true
```

死亡播报。**仅 Paper / Spigot**——代理端和 Hytale 没有这个事件，开了也不生效。

---

### feature.advancement

```yaml
feature:
    advancement:
        enable: true
```

成就播报。平台限制同 `feature.death`。

---

### feature.status

```yaml
feature:
    status:
        enable: true
```

`/status` 是否可用。Velocity 上会返回「当前服务端平台不支持性能指标监控或尚未就绪。」

---

### feature.remote_console

```yaml
feature:
    remote_console:
        enable: false
        log_commands: true
        groups: []
        rate_limit_per_minute: 10
        max_concurrent: 4
        max_output_length: 1500
        echo_timeout_ms: 10000
        echo:
            channels: ["paper_feedback", "plugin_command", "console"]
            forced: []
            dispatch_timeout_ms: 1500
            capture_window_ms: 400
            max_capture_ms: 2000
            include_log_prefix: false
            failure_patterns: [...]
            paper_feedback: true
            log:
                log4j2: true
                jul: true
                latest_log: true
            rcon:
                enabled: false
                host: "127.0.0.1"
                port: 25575
                password: ""
                timeout_ms: 3000
            nms:
                enabled: false
            proxy_sender:
                enabled: false
```

| 键 | 默认 | 说明 |
|---|---|---|
| `enable` | `false` | 总开关 |
| `log_commands` | `true` | `false` 时日志只留指令名 + 参数个数 |
| `groups` | `[]` | 允许执行的群；**留空 = 所有互通群** |
| `rate_limit_per_minute` | `10` | 每管理员每分钟上限（令牌桶） |
| `max_concurrent` | `4` | 全局并发上限 |
| `max_output_length` | `1500` | 回传截断长度 |
| `echo_timeout_ms` | `10000` | 等回显总超时；`<= 0` 视为 10000 |

`echo.*` 是回显捕获通道配置，逐项含义见 [remote-console.md](remote-console.md#6-回显是怎么拿到的)。

---

### feature.avatar

```yaml
feature:
    avatar:
        enable: true
```

`/avatar` 是否可用。抓取与缓存参数在 `render.avatar`。

---

## render

出图相关的全部配置。逐项用法见 [render.md](render.md)。

```yaml
render:
    engine: "auto"              # auto | awt | playwright | none
    font: "%plugin_folder%/MiSans-Normal.ttf"
    outputs: {...}
    text: {...}
    views: {}
    limits: {...}
    avatar: {...}
    playwright: {...}
```

### render.engine

| 值 | 说明 |
|---|---|
| `auto` | 按路由自动选：头像走 `playwright`，其余走 `awt` |
| `awt` | 全部轻量，不下载浏览器 |
| `playwright` | 全部高清，需先 `/plumbot render install` |
| `none` | 不出图 |

### render.outputs

| 键 | 默认 | 键 | 默认 |
|---|---|---|---|
| `load` | `false` | `remote_console` | `true` |
| `message` | `false` | `help` | `true` |
| `list` | `true` | `kick` | `false` |
| `bind` | `true` | `avatar` | `true` |
| `joinAndLeave` | `false` | `text` | `false` |
| `death` | `false` | `status` | `true` |
| `advancement` | `false` | | |

`death` / `advancement` 只有 Bukkit 有对应事件，其他平台开了也不生效。

### render.text

| 键 | 默认 | 说明 |
|---|---|---|
| `base` | `#1E2430` | 底板色 |
| `color` | `#E6E6E6` | 文字色 |
| `auto_outline` | `true` | 对比度不足时自动描边 |
| `contrast_threshold` | `4.5` | 触发描边的对比度阈值 |
| `max_line_width` | `960` | AWT 单行最大像素宽，`0` = 不限 |

### render.views

按路由覆盖 `engine` / `timeout_ms`。没写的继承全局。

```yaml
render:
    views:
        status: { engine: "playwright" }
```

### render.limits

| 键 | 默认 | 说明 |
|---|---|---|
| `display_text_max` | `1024` | 单个文本字段上限（字符） |
| `per_layer_max` | `262144` | 单层二进制上限（字节） |
| `binary_total_max` | `1048576` | 二进制总量上限（字节） |
| `layers_max` | `16` | 图层数上限 |
| `total_text_warn` | `262144` | 文本总量告警阈值 |
| `card_text_max` | `8000` | 卡片正文上限，**超限不出图、直接发纯文本** |

### render.avatar

| 键 | 默认 | 说明 |
|---|---|---|
| `domains` | `[]` | 允许的头像域名，留空用内置白名单 |
| `cache_dir` | `%plugin_folder%/cache/avatars` | 缓存目录 |
| `cache_ttl_hours` | `168` | 缓存 7 天 |
| `head_size` | `128` | 头像像素 |
| `level_timeout_ms` | `1200` | 单级超时，跨境链路不宜低于 1000 |
| `total_budget_ms` | `3000` | 整链路总预算 |
| `session_server` | Mojang 档案地址 | 正版皮肤查询 |
| `failure_cooldown_minutes` | `10` | 连续失败冷却 |

### render.playwright

| 键 | 默认 | 说明 |
|---|---|---|
| `theme` | `default` | 模板主题 |
| `template_urls` | `[]` | **非空时完全覆盖**候选序列 |
| `template_url` | GitHub release | `template_urls` 为空时生效的单地址 |
| `template_protocol` | `1` | 模板协议版本 |
| `template_sha256` | `""` | 非空则强制校验；不匹配报 `PW_TEMPLATE_INVALID` 且不换镜像 |
| `template_max_bytes` | `8388608` | 模板大小上限 |
| `download_timeout_ms` | `10000` | 模板下载超时 |
| `render_timeout_ms` | `4000` | 单页渲染超时 |
| `scale_factor` | `1.5` | 页面缩放 1.0–4.0 |
| `disable_sandbox` | `false` | 关闭 Chromium 沙箱，仅容器已隔离时用 |
| `image_format` | `png` | `png` / `jpeg` |
| `jpeg_quality` | `85` | 仅 jpeg 生效 |
| `font_max_bytes` | `16777216` | 字体大小上限 |
| `font_prewarm` | `true` | 字体预热；关掉退回逐页注入，仅供排障 |
| `font_wait_ms` | `2000` | 等字体就绪上限，超时摘样式改用系统字体 |
| `fallback_to_awt` | `true` | 主引擎失败是否用 AWT 兜底 |
| `dev_web_dir` | `""` | 前端开发目录，改前端时用 |
| `custom_chrome_path` | `""` | 自定义 Chromium 路径 |
| `browser_channel` | `""` | 如 `chrome` / `msedge` |
| `browsers_path` | `%plugin_folder%/playwright-browsers` | 浏览器安装位置 |
| `download_host` | npmmirror | 浏览器下载镜像 |
| `install_timeout_seconds` | `600` | 安装超时 |
| `install_shell` | `no-shell` | `no-shell` 装完整 Chromium；`only-shell` 只装 headless shell |

> 默认镜像没有 `only-shell` 需要的版本，写 `only-shell` 会 404。

---

## filter

```yaml
filter:
    enable: true
    action: "replace"
    replacement: "***"
    admin_bypass: true
    log_matches: false
    cloud:
        enable: true
        urls: [...]
        cache_dir: "%plugin_folder%/filter_cache"
        timeout_ms: 5000
    local_words: [...]
    ignored_words: [...]
```

| 键 | 默认 | 说明 |
|---|---|---|
| `enable` | `true` | 总开关 |
| `action` | `replace` | `replace` 替换命中词；`block` 丢弃整条消息 |
| `replacement` | `***` | `replace` 模式的替换文本 |
| `admin_bypass` | `true` | `admins` 名单发言不过滤 |
| `log_matches` | `false` | 记录命中（调试用，量很大） |
| `cloud.enable` | `true` | 是否使用云端词库 |
| `cloud.urls` | 官方词库 | 云端地址，可多个 |
| `cloud.cache_dir` | `%plugin_folder%/filter_cache` | 缓存目录 |
| `cloud.timeout_ms` | `5000` | 下载超时 |
| `local_words` | 3 个示例词 | 本地补充词 |
| `ignored_words` | 3 个示例词 | 误报豁免词 |

展开见 [forwarding.md](forwarding.md#6-敏感词过滤)。

---

## database

```yaml
database:
    mode: "sqlite"          # sqlite | mysql
    sqlite:
        path: "%plugin_folder%/database.db"
    mysql:
        host: localhost
        port: 3306
        database: plumbot
        user: plumbot
        password: plumbot
```

| 键 | 默认 | 说明 |
|---|---|---|
| `mode` | `sqlite` | **改了必须重启** |
| `sqlite.path` | `%plugin_folder%/database.db` | 单机文件库 |
| `mysql.*` | 见上 | 多服 / 多代理共享时用 |

选型建议见 [setup.md](setup.md#5-数据库)。

> 跨服部署（多个 Velocity 或多个后端）必须用 MySQL，SQLite 各存各的会导致白名单不同步。

---

## libraries

```yaml
libraries:
    use_aliyun_mirror: true
    use_papermc_repo: true
    custom_repositories: []
```

| 键 | 默认 | 说明 |
|---|---|---|
| `use_aliyun_mirror` | `true` | 用阿里云镜像加速 Maven 依赖 |
| `use_papermc_repo` | `true` | 用 PaperMC 仓库（Bukkit / Velocity） |
| `custom_repositories` | `[]` | 额外仓库地址 |

依赖下载失败时先关掉镜像试试，见 [troubleshooting.md](troubleshooting.md)。

---

## logging

```yaml
logging:
    console:
        level: INFO
        modules:
            render: INFO
            adapter: INFO
            filter: INFO
            database: INFO
            bind: INFO
            config: INFO
    file:
        enabled: true
        level: DEBUG
        path: "%plugin_folder%/logs/plumbot.log"
        max_size_mb: 20
        max_files: 5
    rate_limit:
        window_seconds: 300
        first_n: 1
        summary_interval_seconds: 300
    hytale:
        console_debug: false
```

| 键 | 默认 | 说明 |
|---|---|---|
| `console.level` | `INFO` | 控制台最低级别：TRACE / DEBUG / INFO / WARN / ERROR / FATAL |
| `console.modules.*` | `INFO` | 按模块覆盖控制台级别 |
| `file.enabled` | `true` | 是否写文件 |
| `file.level` | `DEBUG` | 文件独立于控制台，默认留全量 DEBUG |
| `file.path` | `%plugin_folder%/logs/plumbot.log` | 日志路径 |
| `file.max_size_mb` | `20` | 单文件上限 |
| `file.max_files` | `5` | 保留份数 |
| `rate_limit.window_seconds` | `300` | 同类日志去重窗口 |
| `rate_limit.first_n` | `1` | 窗口内完整输出的条数 |
| `rate_limit.summary_interval_seconds` | `300` | 汇总输出间隔 |
| `hytale.console_debug` | `false` | **仅 Hytale**：DEBUG/TRACE 是否直接显示在宿主控制台 |

可用模块名：`render` / `adapter` / `filter` / `database` / `bind` / `config` / `security` / `forward` / `whitelist` / `hytale` / `debug`。

排障时把对应模块调成 `DEBUG`：

```yaml
logging:
    console:
        modules:
            whitelist: DEBUG
            database: DEBUG
```

---

## debug

```yaml
debug:
    enable: false
    file: "%plugin_folder%/debug.log"
    save_interval: 0
```

| 键 | 默认 | 说明 |
|---|---|---|
| `enable` | `false` | 开启详细调试日志 |
| `file` | `%plugin_folder%/debug.log` | 输出文件 |
| `save_interval` | `0` | 刷新间隔（秒），`0` 实时写入 |

> `debug.log` 增长很快，**排障完记得关**。

---

## datasource.yml

MySQL 连接池（HikariCP）参数。只有 `database.mode: "mysql"` 时才读这个文件。

```yaml
DefaultSettings:
  DriverClassName: 'com.mysql.jdbc.Driver'
  AutoCommit: true
  MinimumIdle: 10
  MaximumPoolSize: 10
  ValidationTimeout: 5000
  ConnectionTimeout: 30000
  IdleTimeout: 600000
  MaxLifetime: 1800000
  ConnectionTestQuery: ~
  DataSourceProperty:
    prepStmtCacheSize: 250
    prepStmtCacheSqlLimit: 2048
    cachePrepStmts: true
    useServerPrepStmts: true
```

| 键 | 默认 | 说明 |
|---|---|---|
| `DriverClassName` | `com.mysql.jdbc.Driver` | 现代驱动可由 jdbcUrl 推断，报「driver not found」时才需要显式指定 |
| `MinimumIdle` / `MaximumPoolSize` | `10` / `10` | 两者相等 = 固定大小池，行为最可预测 |
| `ValidationTimeout` | `5000` | 连接存活校验超时，**必须小于 `ConnectionTimeout`**，最低 250ms |
| `ConnectionTimeout` | `30000` | 取连接等待上限，超时抛 SQLException，最低 250ms |
| `IdleTimeout` | `600000` | 空闲回收阈值，仅 `MinimumIdle < MaximumPoolSize` 时生效；`0` 不回收 |
| `MaxLifetime` | `1800000` | 连接最长寿命，应比数据库侧上限短几十秒 |
| `ConnectionTestQuery` | `~` | 仅 JDBC4 前的老驱动需要；支持 `isValid()` 的留空 |
| `DataSourceProperty.*` | 见上 | MySQL 预编译缓存参数 |

一般**不用改**。只有连接数不够（`MaximumPoolSize`）或连接被服务端踢掉（`MaxLifetime`）时才动。

---

## messages.yml

所有对外文案。改完 `/plumbot reload` 生效。

### 顶部

| 键 | 默认 | 说明 |
|---|---|---|
| `ver` | `1.0` | 文案版本，程序维护 |

### 消息格式

| 键 | 变量 | 说明 |
|---|---|---|
| `ob2server` | `group_name` `user_name` `message` | 群 → 游戏 |
| `server2ob` | `server` `player_name` `message` | 游戏 → 群 |
| `playerList` | `player_list` `player_num` | 在线名单文字版 |
| `serverStatus` | `tps_1m` `tps_5m` `tps_15m` `mspt` `used_mem` `max_mem` `online` `health` | 状态卡片文字版 |
| `statusUnavailable` | 无 | 平台不支持性能指标时的提示 |

### 事件播报

| 键 | 变量 |
|---|---|
| `load` / `unload` | 无 |
| `joinProxy` | `player_name` |
| `leaveProxy` | `player_name` `server` |
| `changeServer` | `player_name` `origin_server` `target_server` |
| `death` | `server` `player_name` `death_message` |
| `advancement` | `server` `player_name` `advancement_title` |

### 白名单

| 键 | 变量 | 备注 |
|---|---|---|
| `kickServer` | `groups` | **默认含 `xxx` 占位，上线前必须改** |
| `kickPlatform` | `player_name` | 群内踢人通知 |
| `kickUnavailable` | 无 | 校验不可用时的提示 |
| `notInGroup` | `user_id` | `require_in_group` 校验失败 |
| `playerAddBind` | `user_id` `target_player` `num` `current` | |
| `playerDeleteBind` | 同上 | |
| `playerQueryBind` | `user_id` `num` `current` | |
| `fullBind` | `whitelist_limit` `num` `players` `user_id` `user_name` `user_nick` | 名额已满 |
| `bindTimeLine` | `bind_time` | 卡片正文补出的绑定时间 |
| `bindLimitLine` | `limit` | 卡片正文补出的上限 |
| `bindPlayersLine` | `players` | 卡片正文补出的名单 |
| `userEmptyBind` | `user_id` `user_name` `user_nick` | 代查时对方未绑定 |
| `idEmptyBind` | `player` | 按玩家名查未绑定 |
| `bindDataInvalid` | `player` | 绑定记录缺账号字段，需人工修库 |
| `idInvalid` | `id` `max` | 账号为空或超长 |
| `existsBind` | `player_name` | 已被他人绑定 |
| `notExistsBind` | `player_name` | 从未被绑定 |
| `notBelongToYou` | `player_name` | 不是你绑的 |

`kickServer` 默认值 `请加入服务器群:xxx申请白名单` 里的 `xxx` **不参与变量替换**，必须手动改成真实群号。想用变量：

```yaml
kickServer: "请加入服务器群 %groups% 申请白名单"
```

### 管理指令

| 键 | 变量 |
|---|---|
| `adminAddBind` | `origin_id` `user_id` `target_player` `num` `current` |
| `adminDeleteBind` | 同上 |
| `adminQueryUserBind` | `user_id` `num` `current` |
| `adminQueryIdBind` | `player` `user_id` |

### 通用

| 键 | 说明 |
|---|---|
| `wrongUsage` | 参数不对 |
| `internalError` | 内部异常兜底 |
| `help` | 帮助列表（数组，与 `command.keys` 同步） |
| `avatarCard` / `avatarUsage` | 头像卡片标题 / 用法提示 |

### 远程控制台

| 键 | 变量 | 场景 |
|---|---|---|
| `remoteCommandDenied` | 无 | 不是管理员 / 群不在允许名单 |
| `remoteCommandDisabled` | 无 | `enable: false` |
| `remoteCommandExecuted` | `output` | 成功拿到回显 |
| `remoteCommandNoOutput` | `channel` `duration` | 执行了但没抓到输出 |
| `remoteCommandUnknown` | `channel` `output` | 指令未识别/被拒 |
| `remoteCommandFailed` | `channel` `code` `output` | 通道报错 |
| `remoteCommandTimeout` | 无 | 超时 |
| `remoteCommandError` | 无 | 执行时异常 |
| `consoleMetaLine` | `state` `channel` | 卡片的状态/通道行 |

---

## 相关

| 我想…… | 看这篇 |
|---|---|
| 从零配置一个能跑的实例 | [setup.md](setup.md) |
| 白名单怎么工作 | [whitelist.md](whitelist.md) |
| 转发与过滤 | [forwarding.md](forwarding.md) |
| 出图 | [render.md](render.md) |
| 远程控制台 | [remote-console.md](remote-console.md) |
| 出问题了 | [troubleshooting.md](troubleshooting.md) |
