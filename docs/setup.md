# 接入与基础配置

装好 jar 之后，把机器人接上、把群号填对，PlumBot 才算真正跑起来。本文覆盖：机器人接入、群与管理员、指令前缀、数据库、服务器名、依赖镜像。

逐项含义见 [config-reference.md](config-reference.md)。

---

## 1. 机器人接入

`bot.type` 决定用哪种机器人协议：

| 值 | 协议 | 需要额外插件 | 推荐度 |
|---|---|---|---|
| `onebot` | OneBot 11（WebSocket） | 不需要 | ⭐ 推荐 |
| `miraimc` | MiraiMC | 需要 MiraiMC | 已有 Mirai 生态时用 |
| `milky` | Milky | 不需要 | 协议端用 Milky 时 |

### 1.1 OneBot（推荐）

```yaml
bot:
    type: "onebot"
    onebot:
        address: "localhost:8080"
        token: ""
```

| 键 | 说明 |
|---|---|
| `address` | OneBot 实现的 **正向 WebSocket** 地址，支持 `host:port` 或 `ws://host:port` 两种写法 |
| `token` | 访问令牌。留空表示不鉴权；实现端配了 token 就必须在这里填一样的 |

常见 OneBot 实现（NapCat、LLOneBot、Lagrange 等）需要开启 **WebSocket 服务端**，并把监听端口填进 `address`。

示例：

```yaml
# 本机，端口 8080
address: "localhost:8080"

# 显式协议写法
address: "ws://localhost:8080"

# 另一台机器
address: "192.168.1.50:3001"
```

### 1.2 MiraiMC

```yaml
bot:
    type: "miraimc"
    miraimc:
        botId: "10000"       # ← 改成 MiraiMC 里配置的机器人 QQ 号
```

MiraiMC 必须**与 PlumBot 装在同一端**：

| 平台 | MiraiMC 装在哪 |
|---|---|
| Paper / Spigot | 后端子服（与 PlumBot 同一服务端） |
| Velocity | 代理端（与 PlumBot 同一代理） |
| Hytale | **不支持** |

未安装或未启用时的报错见各平台安装文档。

### 1.3 Milky

```yaml
bot:
    type: "milky"
    milky:
        base_url: "http://127.0.0.1:3010"   # ← 协议端 HTTP 地址，host:port 会自动补 http://
        access_token: ""                     # 与协议端配置一致，留空表示不鉴权
```

插件通过 [Saltify](https://saltify.ntqqrev.org) SDK 对接 Milky 协议端：HTTP 调用 API，WebSocket（或 SSE）接收事件。协议端与插件**可以不在同一台机器**，填对 `base_url` 即可。

| 键 | 说明 |
|---|---|
| `base_url` | 协议端的 HTTP 地址，支持 `host:port`（自动补 `http://`）或完整的 `http://` / `https://` URL；显式写非 http/https 协议会告警 |
| `access_token` | 与协议端配置的令牌一致；留空表示不鉴权。**不能含空白字符** |
| `event` | 事件通道，默认 `websocket`；协议端只开了 SSE 时改 `sse` |
| `image_transport` | 图片怎么发：默认 `base64` 内联，或 `file` 落盘后让协议端按路径读（同机部署时更省带宽） |

首次启用会下载约 5.4 MB 运行期依赖到 `plugins/PlumBot/libs/`，**不启用 `milky` 就永远不会下载**。下载失败时日志会给出具体是哪个 jar、什么原因；离线环境可以把 jar 预置进该目录（已存在即复用）。

> Milky 与 OneBot 是**并列注册、单类型生效**：`bot.type` 只能选一个，两者不并行运行。切换类型执行 `/plumbot reload` 即可，不需要重启；首次切到 `milky` 会下载运行期依赖，回执可能稍慢。

### 1.4 怎么选

| 你的情况 | 建议 |
|---|---|
| 从零开始 | OneBot，生态更活跃、配置更简单 |
| 已有 MiraiMC 在跑 | MiraiMC，避免再起一个协议端 |
| 协议端已经是 Milky | Milky，不用再套一层 OneBot 桥接 |
| Hytale | OneBot 或 Milky（`miraimc` 不支持） |

---

## 2. 群与管理员

### 2.1 `groups`：机器人响应哪些群

```yaml
groups:
    - "123456789"
    - "987654321"
```

- 填 QQ 群号；频道场景填频道 ID
- 可写多个，机器人只在这些会话里收发消息
- **默认值 `"10000"` 是占位符，必须改**，否则机器人不响应任何群

### 2.2 `admins`：谁能执行管理操作

```yaml
admins:
    - "10000001"
```

管理员在群里能做的事：

| 操作 | 说明 |
|---|---|
| `/cmd <指令>` | 远程执行控制台指令（需 `feature.remote_console.enable`） |
| `/申请白名单 user:<账号> <玩家名>` | 代他人绑定 |
| `/查询白名单 user:<账号>` | 查他人绑定情况 |

管理员发言还默认**跳过敏感词过滤**（`filter.admin_bypass: true`）。

> 这里的「管理员」是 **IM 账号**，与游戏内的 OP 是两套体系。游戏内 `/plumbot` 指令走 `plumbot.admin` 权限（默认 OP）。

---

## 3. 指令前缀与触发词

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

- `prefix` 是群消息的开头字符，默认 `/`
- `keys` 是触发词（不含前缀），一个功能可以配多个别名
- 改成中文触发词后，记得同步 `messages.yml` 的 `help` 列表，否则帮助里显示的还是旧的

例：把前缀改成 `!`，群里就要发 `!在线人数`。

---

## 4. 服务器名

```yaml
server:
    name: "生存一区"
```

这个值出现在：

- 状态卡片标题
- 聊天转发的 `%server%` 变量
- 跨服播报的起点 / 终点

| 平台 | 留空时的行为 |
|---|---|
| Paper / Spigot | 用服务端默认名 |
| Velocity | 聊天时取玩家**当前子服名**；进退服无子服上下文时用 `Proxy` |
| Hytale | 用服务端默认名 |

想统一显示，就显式填。

---

## 5. 数据库

```yaml
database:
    mode: "sqlite"           # sqlite 或 mysql
```

| 模式 | 适用 | 说明 |
|---|---|---|
| `sqlite` | 单服 | 零配置，数据在 `database.db`，默认 |
| `mysql` | 多服共享白名单 | 需要单独的 MySQL 实例 |

### 5.1 SQLite（默认）

```yaml
database:
    mode: "sqlite"
    sqlite:
        path: "%plugin_folder%/database.db"
```

开箱即用，备份就是把 `database.db` 复制走。

### 5.2 MySQL

```yaml
database:
    mode: "mysql"
    mysql:
        host: "localhost"
        port: 3306
        database: "plumbot"
        user: "plumbot"
        password: "改成你的密码"
```

> 建议给 PlumBot 建**独立的低权限账号**（只授权 `plumbot` 库），不要用 root。配置里是明文口令，注意 `config.yml` 的文件权限。

切换 `mode` **必须重启**，热重载不生效。

### 5.3 连接池参数

`datasource.yml` 是 HikariCP 参数（`MinimumIdle`、`MaximumPoolSize`、`ConnectionTimeout` 等），默认值适合绝大多数场景，**一般不用改**。

---

## 6. 依赖下载镜像

```yaml
libraries:
    use_aliyun_mirror: true      # 阿里云 Maven 镜像
    use_papermc_repo: true       # PaperMC 仓库（Bukkit / Velocity）
    custom_repositories: []      # 额外仓库
```

国内网络建议保持默认开启。若你有内网 Maven 仓库，填进 `custom_repositories`。

---

## 7. 最小可用配置（完整示例）

```yaml
config_version: 3

server:
    name: "生存一区"

bot:
    type: "onebot"
    onebot:
        address: "localhost:8080"
        token: ""

groups:
    - "123456789"

admins:
    - "10000001"

command:
    prefix: "/"

feature:
    message:
        enable: true
        to_group: true
        to_server: true
    list:
        enable: true
    bind:
        enable: true
        whitelist: true
    joinAndLeave:
        enable: true
    status:
        enable: true

render:
    engine: "auto"
    outputs:
        list: true
        bind: true
        status: true
        help: true
        avatar: true

filter:
    enable: true

database:
    mode: "sqlite"
```

粘进 `config.yml` 后执行 `/plumbot reload`。

---

## 8. 下一步

| 想做的事 | 看这篇 |
|---|---|
| 搞清楚每个指令 | [commands.md](commands.md) |
| 配白名单 | [whitelist.md](whitelist.md) |
| 配消息转发 | [forwarding.md](forwarding.md) |
| 让消息变成图片 | [render.md](render.md) |
| 在群里执行控制台指令 | [remote-console.md](remote-console.md) |
