# 排障

按**症状**查，不用通读。每节给：先看哪条日志 → 改哪个键 → 展开看哪篇。

---

## 0. 三个通用入口

排障前先跑这三个，多数问题当场定位：

| 入口 | 作用 |
|---|---|
| `/plumbot status` | Bot 类型与状态、最近失败、数据库连接、在线人数 |
| `/plumbot doctor` | 各子系统自检 |
| `/plumbot render stats` | 出图成功/降级/失败计数 |

再打开文件日志看全量（控制台默认只到 INFO）：

```yaml
logging:
    file:
        enabled: true
        level: DEBUG
        path: "%plugin_folder%/logs/plumbot.log"
```

### 0.1 计数项对照

插件运行时记录的计数，在指令输出里都有中文名：

| 显示名 | 出现位置 | 含义 |
|---|---|---|
| 出图 / 降级 / 失败 | `/status`、`/plumbot render stats` | 图片生成结果，来自渲染引擎自身。降级含 AWT 兜底救回的次数，失败是最终无图 |
| 队列拒绝 | `/status`（非 0 才显示）、`render stats` | 并发满了被拒的渲染请求 |
| 引擎未就绪 | `/status`（非 0 才显示）、`render stats` | 引擎还没预热好就来了请求 |
| 配置关闭 | `/status`、`render stats` | 按 `render.outputs` 主动不发图，**预期行为** |
| 预热失败 | `/status`、`render stats` | 本该出图却最终发了纯文本（引擎没预热起来、渲染报错、头像路由回退都算） |
| 发图失败 | `/status`（非 0 才显示）、`render stats` | 图生成了但发送失败（限流/断连） |
| 过滤命中 | `/status` | 敏感词拦截或替换的次数 |
| 词库失败 | `/status` | 敏感词库重载失败，看 `filter.cloud` 与网络 |
| Bot 启停 | `/status` | 斜杠前 = 启动成功次数，斜杠后 = 非正常结束次数 |
| 重连 | `/status` | 断线重连尝试次数 |
| 数据库失败 | `/status` | 数据库初始化失败次数 |
| 最近失败 | `/status`（有失败才显示）、`render stats` | 最近一次渲染失败的摘要，只留前 48 字 |

还有一项**不在上面**，只出现在日志里：白名单查库不通时拒绝玩家进入，日志会打一行

```
[PlumBot-Whitelist] 白名单校验暂时不可用，拒绝 <玩家名> 进入：<原因>；已计入 LOGIN_LOOKUP_UNAVAILABLE（同类告警每 60s 只留一条）；如需临时放行，把 feature.bind.whitelist 改成 false。
```

它不进健康行，因为它是「登录被挡」而不是「Bot 状态」。处置办法见 [whitelist.md](whitelist.md#10-排障)。

健康行「状态」显示的是 `INIT` / `CONNECTING` / `ONLINE` / `RETRYING` / `STOPPING` / `STOPPED` / `FAILED`，只有 `ONLINE` 才代表能收发消息。逐项含义见 [commands.md](commands.md#健康行怎么读)。

---

## 1. 插件起不来

### 1.1 日志说 `UnsupportedClassVersionError`

**JDK 版本不够。** PlumBot 编译目标是 Java 25，低于 25 的 JVM 直接拒绝加载类。

```
java.lang.UnsupportedClassVersionError: ... class file version 69.0
```

装 JDK 25，并确认**服务端实际用的是它**：

```bash
java -version     # 必须是 25.x
```

启动脚本里写死 `JAVA_HOME` 的服最容易踩这条。详见 [install-bukkit.md](install-bukkit.md#1-前置条件)。

### 1.2 日志说 `<文件> 解析失败：<原因>`

```
config.yml 解析失败：while parsing a block mapping ... 。请修复该文件后重启插件。
```

（前面是平台自己加的日志前缀，Paper 是 `[Server thread/ERROR]:`，Velocity 是 `[plumbot] ERROR` 之类。）紧接着还会抛一行 `IllegalStateException: config.yml 无法解析（...），插件拒绝以损坏的配置启动`，看到这两行就是本节的问题。

YAML 写坏了（缩进、Tab、中文冒号、未加引号的 `#`）。**插件会拒绝启动**，不会带着半坏配置跑。

定位方法：拿报错里的行号附近去看，或用在线 YAML 校验器过一遍。最常见的三个坑：

| 坑 | 错 | 对 |
|---|---|---|
| 用了 Tab | `→` 缩进 | 只用空格 |
| 中文冒号 | `key：value` | `key: value` |
| 值里有 `#` 没引号 | `prefix: ##` | `prefix: "##"` |

### 1.3 日志说 `<文件> 加载失败：无法创建或读取文件`

文件权限或路径问题。看上方紧邻的 `[PlumBot-Config]` 日志，那里有具体原因。

常见于：数据目录只读、SELinux/AppArmor 拦了写入、磁盘满。

### 1.4 什么都没打印，插件没加载

| 检查 | 说明 |
|---|---|
| jar 放对了吗 | Bukkit 是 `plugins/`，Velocity 是 `plugins/`，Hytale 是 `mods/` |
| 文件名对吗 | 别改成 `plumbot.jar` 之外还带版本号乱序，正常 `PlumBot-Bukkit.jar` 即可 |
| 服务端版本够吗 | Bukkit 需 `api-version 1.13` 以上 |
| 装错端了吗 | **Velocity 后端服不装插件**，见 [install-velocity.md](install-velocity.md#2-只在代理端安装) |

### 1.5 `Unknown database type! Using SQLite...`

`database.mode` 拼错了，已自动退回 SQLite。

```yaml
database:
    mode: "sqlite"    # 只能是 sqlite 或 mysql，小写
```

---

## 2. 机器人连不上

### 2.1 `/plumbot status` 里 Bot 显示 `未连接`

先看**最近失败**那一行：它记录最近一次 Bot 失败（启动 / 重载 / 配置 / 运行时）、失败的协议类型与原因（单行、最长 200 字符）。多数情况下原因直接写在那里，比如「启动 · 未知的 bot.type: xxx」「运行时 · 握手被拒」；显示 `无` 才说明确实没记录到失败，再往下按适配器排查。

按适配器分两条路。

#### OneBot

| 检查 | 说明 |
|---|---|
| 协议端在跑吗 | NapCat / LLOneBot / Lagrange 之类是否已启动并登录 |
| 地址对吗 | `bot.onebot.address` 形如 `127.0.0.1:8080` 或 `ws://127.0.0.1:8080` |
| 端口通吗 | `telnet 127.0.0.1 8080` 或 `curl` 一下 |
| token 一致吗 | 协议端配了 token，这边 `bot.onebot.token` 必须一样，否则握手被拒 |
| 跨机了吗 | 协议端在另一台机器时，地址不能写 `localhost` |

```yaml
bot:
    type: "onebot"
    onebot:
        address: "127.0.0.1:8080"
        token: ""
```

#### Milky

| 检查 | 说明 |
|---|---|
| 协议端在跑吗 | Milky 协议端是否已启动并登录 |
| 地址对吗 | `bot.milky.base_url` 支持 `host:port`（自动补 `http://`）或完整的 `http://` / `https://` URL；显式写 `ws://` 等非 http/https 协议会告警 |
| 端口通吗 | `curl http://127.0.0.1:3010` 应能连上 |
| token 一致吗 | 协议端配了 token，这边 `bot.milky.access_token` 必须一样 |
| 事件通道对吗 | 协议端只开了 SSE 时把 `bot.milky.event` 改成 `sse` |

依赖没下来时会抛「Milky 运行期依赖装载失败：<artifactId>: <原因>」或「Milky 运行期装载器未注册（平台未接线）」——前者看网络与镜像，后者说明平台装配漏了接线，属于 bug。

#### MiraiMC

日志会直接告诉你缺什么：

| 平台 | 日志原文 |
|---|---|
| Bukkit | `MiraiMC is not enabled! Please install MiraiMC to use Mirai bot.` |
| Velocity | `[PlumBot] MiraiMC 插件未加载！若要使用 Mirai bot，请在 Velocity 代理端安装 MiraiMC。插件将保持未激活状态，安装 MiraiMC 并重启代理后恢复。` |

装 MiraiMC 后**必须重启一次**——MiraiMC 是 `softdepend`，只在启动时探测，重启之后才能用 `/plumbot reload` 把 `bot.type` 切到 `miraimc`。

还要确认 `bot.miraimc.botId` 是**纯数字**，否则启动时会有：

```
[PlumBot-Config] bot.miraimc.botId「xxx」无法解析为数字，MiraiMC 机器人将保持离线。
```

> Hytale **不支持 MiraiMC**，只有 OneBot 与 Milky。见 [install-hytale.md](install-hytale.md#4-可用适配器onebot-与-milky)。

### 2.2 连上了但群里没反应

| 检查 | 说明 |
|---|---|
| 群号在 `groups` 里吗 | 不在列表的群**完全没反应**，这是设计如此 |
| 群号是纯数字吗 | 启动日志会告警「不是纯数字，发送时会被拒绝」 |
| 指令前缀对吗 | 默认 `/`，改了 `command.prefix` 就要用新前缀 |
| 触发词对吗 | `command.keys` 改过的话，原词不再生效 |
| 机器人被禁言/被踢了吗 | 去 QQ 里看 |

启动期 `groups` / `admins` 的格式问题会在日志里逐项列出：

```
[PlumBot-Config] groups 第 1 项「xxx」不是纯数字，发送时会被拒绝。
[PlumBot-Config] admins 第 1 项为空，读取时会被忽略。
```

### 2.3 反复断线重连

看日志里的重连计数（`BOT_RECONNECTS` 健康计数）。常见原因：

- 协议端自身掉线（QQ 被踢下线、风控）
- 网络抖动 / 反代超时
- 同一账号被两处登录，互相挤

---

## 3. 白名单把人踢了

### 3.1 所有人都被踢

**先看踢出提示的原文**，它直接说明是哪一层拒绝的：

| 踢出提示 | 含义 | 处理 |
|---|---|---|
| 你配置的 `kickServer` 文案 | 没绑定白名单 | 让玩家去群里申请 |
| `kickUnavailable` 文案 | 校验不可用（数据库超时等） | 见 3.2 |
| 玩家名重复 / 已有他人绑定 | 数据冲突 | `/plumbot bind query <玩家名>` 查 |

`kickServer` 默认值里有个 `xxx` 占位，**上线前必须改成真实群号**，否则玩家看到的是 `请加入服务器群:xxx申请白名单`。见 [whitelist.md](whitelist.md#4-上线前必改的三处文案)。

### 3.2 提示「校验不可用」

这是**故意设计成「查不到就不放人」**：宁可误踢已绑定玩家，也不给未绑定玩家留后门。

```
[PlumBot-Whitelist] 白名单校验暂时不可用，拒绝 Steve 进入：<原因>；已计入 LOGIN_LOOKUP_UNAVAILABLE（同类告警每 60s 只留一条）；如需临时放行，把 feature.bind.whitelist 改成 false。
```

按顺序查：

| 步骤 | 动作 |
|---|---|
| 1 | `/plumbot status` 看数据库是否 `已连接` |
| 2 | 数据库连不上 → 看第 7 节 |
| 3 | 数据库正常但查询超时 → 调大 `feature.bind.login_lookup_timeout_ms`（默认 500，跨境链路可到 2000） |
| 4 | 还是不行 → `logging.console.modules.database: DEBUG` 看具体 SQL 报错 |

### 3.3 个别人被踢，别人正常

| 现象 | 原因 |
|---|---|
| 该玩家从没绑过 | 正常，去群里 `/申请白名单 <玩家名>` |
| 绑了但名字大小写不对 | 查询忽略大小写，但**下划线/点**必须完全一致 |
| 刚在别的服绑的 | 多服部署没用 MySQL → 见第 7 节 |
| 玩家改了名 | 绑定的是旧名，需管理员 `/plumbot bind add` 重绑 |

### 3.4 该放行的没放行

`feature.bind.whitelist` 是「是否真的拦截」的开关。如果你只想停掉申请功能但保留校验，**别关 `enable`**——那会把校验一起关掉。

```yaml
feature:
    bind:
        enable: true       # 白名单功能总开关，关掉 = 申请+校验全停
        whitelist: true    # 只想临时放行所有人，改这个
```

---

## 4. 不出图 / 出图难看

### 4.1 完全没有图，只有文字

先分清是**主动关的**还是**降级**的。`/plumbot render stats` 里三个计数含义完全不同：

| 计数 | 含义 | 是不是故障 |
|---|---|---|
| `RENDER_DISABLED` | 配置里关了（`render.outputs.X: false` 或 `engine: none`） | 不是，预期行为 |
| `RENDER_FALLBACK` | 引擎没起来，退纯文本 | **是** |
| `RENDER_SEND_FAILED` | 图生成了但发送失败 | **是**，但问题在发送通道 |

配置侧先自查：

```yaml
render:
    engine: "auto"        # none 就完全不出图
    outputs:
        status: true      # 逐功能开关
```

`feature.list.enable` 控制**指令能不能用**，`render.outputs.list` 控制**回图还是回文字**，两个别混。

### 4.2 日志里有 `PW_` 错误码

| 错误码 | 含义 | 处理 |
|---|---|---|
| `PW_BROWSER_MISSING` | 浏览器没装 | `/plumbot render install` |
| `PW_INSTALL_FAILED` | 安装失败 | 换 `download_host`，见 [render.md](render.md#52-装不动怎么办) |
| `PW_DEPENDENCY_MISSING` | 缺系统依赖（常见于精简版 Linux） | 装 Chromium 运行库；Leaf 1.21.11 上曾误报，见下 |
| `PW_DRIVER_START_FAILED` | 驱动进程起不来 | 看是否被安全软件拦、`browsers_path` 是否可写 |
| `PW_LAUNCH_FAILED` | 浏览器启动失败 | 容器里常见 → 试 `disable_sandbox: true` |
| `PW_CONFIG_INVALID` | 配置值非法 | 检查 `scale_factor`（1.0–4.0）、`image_format` |
| `PW_TEMPLATE_MISSING` | 模板没下载到 | 检查网络；换 `template_urls` |
| `PW_TEMPLATE_INVALID` | 模板校验失败 | `template_sha256` 不符或协议号不对；**不会自动换镜像** |
| `PW_NAVIGATION_FAILED` | 页面加载失败 | 调大 `render_timeout_ms` |
| `PW_SCREENSHOT_FAILED` | 截图失败 | 多为内存/显存不足 |
| `PW_RENDER_TIMEOUT` | 渲染超时 | 调大 `render_timeout_ms`（默认 4000） |

> `PW_DEPENDENCY_MISSING` 在 Leaf 1.21.11 上出现过**误报**（实际依赖齐全）。遇到先确认系统库，再考虑是误报。

### 4.3 `fallback_to_awt` 把问题藏起来了

`fallback_to_awt: true`（默认）时，Playwright 失败会**静默退到 AWT**——图还是出来了，只是变丑了。日志里是一条去重后的 ERROR（5 分钟内只打一次）。

**排障时先关掉它**，让错误直接暴露：

```yaml
render:
    playwright:
        fallback_to_awt: false
```

这样失败会直接返回 `PW_` 错误码，定位快得多。

### 4.4 中文变成方块

字体没找到，退到了系统字体。

```yaml
render:
    font: "%plugin_folder%/MiSans-Normal.ttf"
```

- 确认该文件**真的存在**（相对 `%plugin_folder%` 解析）
- Linux 精简镜像里常没有中文字体，把 ttf 一起放进去
- 改完 `/plumbot reload`

### 4.5 图糊 / 字小

调大缩放：

```yaml
render:
    playwright:
        scale_factor: 2.0     # 1.0–4.0，默认 1.5
```

代价是渲染更慢、图更大。QQ 侧对图片大小有限制，别一味往上加。

### 4.6 卡片正文被截断

`render.limits.card_text_max`（默认 8000）**超限不出图、直接发纯文本**，不是截断。

```yaml
render:
    limits:
        card_text_max: 16000
```

### 4.7 头像加载不出来

| 检查 | 说明 |
|---|---|
| `render.avatar.domains` | 留空用内置白名单；自定义源必须加进去 |
| `level_timeout_ms` | 默认 1200，跨境链路建议 ≥ 1000 |
| `total_budget_ms` | 整链路预算，默认 3000 |
| `failure_cooldown_minutes` | 连续失败会冷却，默认 10 分钟 |

详见 [render.md](render.md#10-头像)。

---

## 5. 远程控制台

| 现象 | 首查 |
|---|---|
| 「通道当前处于关闭状态」 | `feature.remote_console.enable` 还是 `false` |
| 「权限不足」 | 你的 QQ 号在不在 `admins`；该群在不在 `remote_console.groups` |
| 「当前平台不支持」 | 平台缺指令派发能力 |
| 指令跑了但没回显 | `/plumbot doctor echo` 探通道；见 5.1 |
| 「操作过于频繁」 | `rate_limit_per_minute` 太小 |
| 「并发执行过多」 | 有指令卡住；看 `echo_timeout_ms` 或调大 `max_concurrent` |
| 回显被截断 | `max_output_length`；注意平台捕获缓冲有硬上限 |

### 5.1 指令执行了但抓不到输出

PlumBot 按 `echo.channels` 顺序尝试，拿到第一份非空就停。抓不到时：

1. 跑 `/plumbot doctor echo` ——**只探测通道，不执行指令**，安全
2. 用 `forced` 逐个隔离：

```yaml
feature:
    remote_console:
        echo:
            forced: ["console"]     # 只用这一个通道
```

3. `console` 通道依赖三个日志旁路，全关就只剩同步回显：

```yaml
            log:
                log4j2: true
                jul: true
                latest_log: true
```

完整机制见 [remote-console.md](remote-console.md#6-回显是怎么拿到的)。

---

## 6. 转发不工作 / 转发太多

### 6.1 完全没转发

```yaml
feature:
    message:
        enable: true
        to_group: true
        to_server: true
        mode: 0
```

| 检查 | 说明 |
|---|---|
| `enable` | 总闸，`false` 就全停 |
| `to_group` / `to_server` | 两个方向独立开关 |
| `mode` | `0` 全转发；`1` 只转发 `prefix` 开头；**其他值一律不转发** |
| `mode: 1` 时 | 群消息必须带 `#`（或你配的 prefix） |

### 6.2 游戏里看不到群消息

**Hytale 特有**：群体广播默认不进宿主控制台，必须开 `console_echo`。

```yaml
feature:
    message:
        console_echo: true
```

其他平台这是「是否同时写控制台」的可选项，Hytale 上是**唯一手段**。见 [install-hytale.md](install-hytale.md#群体广播不进宿主控制台)。

### 6.3 消息被打了码

敏感词过滤生效了。

```yaml
filter:
    enable: true
    action: "replace"      # replace 替换；block 整条丢弃
    admin_bypass: true     # admins 发言不过滤
```

| 现象 | 处理 |
|---|---|
| 正常词被误伤 | 加进 `ignored_words` |
| 该拦的没拦 | 检查 `cloud.enable` 与网络；看 `FILTER_HITS` 计数 |
| 想临时关掉 | `filter.enable: false` |

误配排查见 [forwarding.md](forwarding.md#63-常见误配)。

### 6.4 群名/用户名显示「未知群组」「未知用户」

机器人拿不到该群的资料（未入群、被限制、或协议端没返回）。不影响功能，只是显示。

---

## 7. 数据库

### 7.1 `/plumbot status` 里数据库 `未连接`

看启动日志的报错原文。分两种：

**SQLite**

| 检查 | 说明 |
|---|---|
| 目录可写吗 | `database.sqlite.path` 所在目录必须可写 |
| 磁盘满了吗 | 常见于小硬盘 VPS |
| 文件被锁 | 别用两个进程开同一个 db 文件 |

**MySQL**

| 检查 | 说明 |
|---|---|
| 主机端口 | `database.mysql.host` / `port` |
| 库存在吗 | 先手动 `CREATE DATABASE plumbot` |
| 账号权限 | 至少 SELECT/INSERT/UPDATE/DELETE/CREATE |
| 远程访问 | MySQL 默认只监听 `127.0.0.1`，跨机要改 `bind-address` 并授权 |
| 驱动 | `datasource.yml` 的 `DriverClassName` 报 driver not found 时才需显式指定 |

### 7.2 多服白名单不同步

**必须用 MySQL。** SQLite 是各服各存一个文件，天然不同步。

```yaml
database:
    mode: "mysql"
    mysql:
        host: 10.0.0.10
        port: 3306
        database: plumbot
        user: plumbot
        password: "***"
```

`database.mode` **改了必须重启**，reload 不生效。

### 7.3 连接被数据库踢掉

```yaml
# datasource.yml
DefaultSettings:
  MaxLifetime: 1800000     # 应比数据库侧 wait_timeout 短几十秒
```

MySQL 默认 `wait_timeout` 是 28800 秒，一般不用改；但如果服务端调小了，这里也要跟着降。

### 7.4 连接数不够

```yaml
DefaultSettings:
  MinimumIdle: 10
  MaximumPoolSize: 10      # 两者相等 = 固定池，行为最可预测
```

报 `Connection is not available, request timed out` 时先确认没有连接泄漏，再考虑调大。

---

## 8. 依赖下载失败

`libraries` 段控制依赖镜像。

```yaml
libraries:
    use_aliyun_mirror: true
    use_papermc_repo: true
    custom_repositories: []
```

| 症状 | 处理 |
|---|---|
| 启动卡在下载依赖 | 网络问题；试关 `use_aliyun_mirror` |
| 阿里云镜像 404 | 该构件不在镜像里 → 关掉镜像走官方源 |
| 内网环境 | 加 `custom_repositories` 指向内网 Nexus |

---

## 9. 性能问题

| 症状 | 首查 |
|---|---|
| TPS 掉 | `/status` 看 MSPT；关掉不用的 `render.outputs.*` |
| 内存涨 | 关 `debug.enable`；降 `render.limits.*`；检查 `render.avatar.cache_ttl_hours` |
| 日志刷屏 | `logging.rate_limit.*` 去重；调高 `console.level` |
| 磁盘涨得快 | `debug.log` 和 `plumbot.log` 轮转；`debug.enable: false` |

> `debug.log` 增长非常快，**排障完记得关掉**。

---

## 10. 还是不行

按这个顺序收集信息，再去提问：

1. `/plumbot status` 的输出
2. `/plumbot doctor` 的输出
3. `%plugin_folder%/logs/plumbot.log` 里报错前后 50 行
4. 服务端类型与版本、Java 版本、PlumBot 版本
5. 相关配置段（**记得抹掉密码和 token**）

提问渠道见 [README.md](README.md#获取帮助)。

---

## 相关

| 我想…… | 看这篇 |
|---|---|
| 逐键查配置 | [config-reference.md](config-reference.md) |
| 装不上 | [install-bukkit.md](install-bukkit.md) / [install-velocity.md](install-velocity.md) / [install-hytale.md](install-hytale.md) |
| 白名单细节 | [whitelist.md](whitelist.md) |
| 出图细节 | [render.md](render.md) |
| 远程控制台 | [remote-console.md](remote-console.md) |
| 转发与过滤 | [forwarding.md](forwarding.md) |
