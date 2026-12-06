# 远程控制台

在 QQ 群里直接执行服务端控制台指令，不用开面板、不用 SSH。

> ⚠️ 这是**以服务器身份执行任意指令**的能力。管理员账号被盗、或群里被诱导刷指令，都可能直接打坏服务器。本篇的安全建议请务必看完。

---

## 1. 打开它

默认是关的，需要手动开启：

```yaml
feature:
    remote_console:
        enable: true
```

改完 `/plumbot reload` 生效，不用重启。

---

## 2. 怎么用

在群里发：

```
/cmd say 服务器 10 分钟后维护
```

也可以用它配置的别名：`/console`、`/执行`。

```
/console list
/执行 save-all
```

**开头的 `/` 会被自动去掉**，所以 `/cmd /list` 和 `/cmd list` 等价。

回显会以图片卡片（`render.outputs.remote_console: true` 时）或纯文本发回群里。

---

## 3. 五道闸门

一条指令要穿过全部五道才会真的执行：

```
① feature.remote_console.enable = true ?
        │ 否 → 「远程控制台通道当前处于关闭状态」
        ▼ 是
② 发送者在 admins 名单里 ?
        │ 否 → 「权限不足」（并记 WARN 日志）
        ▼ 是
③ 该群在 remote_console.groups 允许名单里 ?
        │ 否 → 「权限不足」（并记 WARN 日志）
        ▼ 是
④ 平台支持指令派发 ?
        │ 否 → 「当前平台不支持远程指令调度执行」
        ▼ 是
⑤ 限流 + 并发闸门
        ├ 超频 → 「操作过于频繁，请稍后再试」
        └ 并发满 → 「当前并发执行的指令过多，请稍后再试」
        ▼
      执行 + 捕获回显
```

**注意第 ② 步**：`admins` 是唯一的管理员名单，远程控制台没有独立的权限体系。把某人加进 `admins` 就等于把控制台交给他。

---

## 4. 配置项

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
```

| 键 | 默认 | 说明 |
|---|---|---|
| `enable` | `false` | 总开关 |
| `log_commands` | `true` | `true` 记完整指令；`false` 只记指令名与参数个数 |
| `groups` | `[]` | 允许使用控制台的群；**留空 = 所有互通群** |
| `rate_limit_per_minute` | `10` | 每个管理员每分钟上限（令牌桶，允许短时突发） |
| `max_concurrent` | `4` | 全局同时在跑的指令数上限 |
| `max_output_length` | `1500` | 回传输出截断长度（字符） |
| `echo_timeout_ms` | `10000` | 等回显的总超时；`<= 0` 视为 10000 |

### 4.1 `groups` 建议填上

`groups: []` 表示**任何**互通群都能用。群里混进不熟的人时，管理员可能被话术诱导执行危险指令。

填上之后，只有列出的群能用：

```yaml
feature:
    remote_console:
        groups: ["123456789", "987654321"]
```

在别的群执行会收到「权限不足」，日志里同时留下 WARN 记录。

### 4.2 `log_commands` 怎么选

| 值 | 日志内容 | 适用 |
|---|---|---|
| `true`（默认） | `[PlumBot-Security] 远程控制台 正在执行指令: /give Steve diamond 64` | 需要事后追责 |
| `false` | `[PlumBot-Security] 远程控制台 执行指令: give（参数 3 个，明细已按 log_commands=false 隐藏）` | 指令里常带密码/敏感参数 |

`false` 时指令名和参数个数仍然记录，**不会完全无痕**。

---

## 5. 限流与并发

两道闸门，防止「账号被盗后瞬间打满服务器」。

### 5.1 令牌桶（`rate_limit_per_minute`）

- 容量 = 每分钟允许次数，按时间匀速补充
- **允许短时突发**（比如连续发 3 条），但持续刷屏会被拦
- 按**账号**独立计数，不是按群
- 设为 `0` 或负数 = 不限流（不建议）

### 5.2 全局并发（`max_concurrent`）

同时在跑的指令数封顶。防止一串阻塞型指令（`save-all`、`reload`）把执行队列和输出缓冲吃光。

设 `0` = 不限制。

### 5.3 超时与额度释放

`echo_timeout_ms` 到了还没拿到回显，会**主动释放并发额度**并回一条提示，不会一直占着名额。

```
远程指令执行超时，请稍后重试或查看服务端日志。
```

---

## 6. 回显是怎么拿到的

不同平台能用的通道不一样，PlumBot 会**按顺序尝试，拿到第一份非空回显就停**。

```yaml
feature:
    remote_console:
        echo:
            channels: ["paper_feedback", "plugin_command", "console"]
            forced: []
```

| 通道 | 说明 | 平台 |
|---|---|---|
| `paper_feedback` | Paper 的反馈转发器，最干净 | Paper |
| `plugin_command` | 插件指令直连 | 全部 |
| `console` | 控制台派发 + 日志旁路 | 全部 |
| `rcon` | RCON 连接，需要服务端开启 rcon | 全部 |
| `nms` | NMS 直连，版本差异大 | Bukkit |
| `proxy_sender` | 代理端 sender 注入 | Velocity |

`forced` 非空时**只用列出的通道**，其余全部跳过——排障时用来隔离问题。未知通道名会被忽略并告警。

### 6.1 控制台派发的日志旁路

`console` 通道会同时挂三个日志源补拿异步输出：

```yaml
            log:
                log4j2: true        # log4j2 根 Appender
                jul: true           # java.util.logging Handler
                latest_log: true    # 尾读 latest.log
```

三者可独立关闭。全部关掉时只能拿到同步回显。

### 6.2 时间预算

```yaml
            dispatch_timeout_ms: 1500    # 派发等待上限
            capture_window_ms: 400       # 派发后继续等日志的窗口
            max_capture_ms: 2000         # 单次执行的总捕获上限
```

总等待上限 = `dispatch_timeout_ms` + `min(capture_window_ms, max_capture_ms)`。

> `capture_window_ms` 是**从派发时刻起**继续等待，不是「拿到回显后再等这么久」。别理解错。

### 6.3 失败判定

```yaml
            failure_patterns:
                - "Unknown or incomplete command"
                - "Unknown command"
                - "未知的命令"
                - "未知命令"
                - "You do not have permission"
                - "你没有权限"
```

派发返回 `false` 且回显命中这些片段时，判定为「未识别/被拒绝」，回：

```
服务器未识别或拒绝了该指令（通道: console）。
服务器返回:
...
请确认指令名称与参数；若指令确实存在，可执行 /plumbot doctor echo 检查捕获通道。
```

### 6.4 其他通道

```yaml
            paper_feedback: true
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

| 通道 | 何时开 |
|---|---|
| `rcon` | 服务端已开 rcon 且知道密码；控制台通道拿不到输出时 |
| `nms` | 明确知道版本兼容；失败会记 WARN 并跳过 |
| `proxy_sender` | **仅**在明确知道服务端会原样透传 sender 时开 |

> `nms` 和 `proxy_sender` 默认关闭是有原因的：前者跨版本容易炸，后者依赖服务端行为。别为了「多一条通道」乱开。

---

## 7. 回显结果怎么看

| 回显文案 | 含义 | 下一步 |
|---|---|---|
| `控制台执行回显: …` | 成功拿到输出 | — |
| `指令已由服务器执行（通道: X，耗时 Nms），但未捕获到控制台回显` | 指令跑了，但没抓到输出 | 可能该指令本来就没输出；或输出只进了异步日志 → `/plumbot doctor echo` |
| `服务器未识别或拒绝了该指令` | 指令名错，或被服务端拒绝 | 核对指令名与权限 |
| `远程指令执行失败（…错误码: X）` | 通道报错 | 看错误码与日志 |
| `远程指令执行超时` | 超过 `echo_timeout_ms` | 调大超时，或换通道 |

---

## 8. 安全建议

按重要性排序：

1. **`admins` 越短越好**。名单里的人等于拥有控制台。
2. **填上 `groups`**。别让任意互通群都能执行。
3. **把 `rate_limit_per_minute` 保持在 10 左右**。正常运维够用，被盗号时损失可控。
4. **不要在这个群里讨论敏感内容**。管理员被社工是这类事故最常见的起点。
5. **考虑 `log_commands: false`**。如果指令里常带密码或密钥。
6. **用完就关**。平时 `enable: false`，需要时临时开、用完关。

```yaml
feature:
    remote_console:
        enable: false          # 默认关，要用再开
        groups: ["123456789"]  # 只允许主群
        rate_limit_per_minute: 5
        max_concurrent: 2
```

---

## 9. 排障

| 现象 | 首查 |
|---|---|
| 「权限不足」但我是管理员 | `admins` 里填的是不是**IM 账号**（QQ 号），不是昵称 |
| 「权限不足」但我确实是管理员 | 该群在不在 `remote_console.groups` 里 |
| 「通道当前处于关闭状态」 | `enable` 还是 `false` |
| 「当前平台不支持」 | 平台缺 `COMMAND_DISPATCH` 能力 |
| 指令执行了但没回显 | `/plumbot doctor echo` 看通道状态 |
| 一直「操作过于频繁」 | `rate_limit_per_minute` 太小 |
| 一直「并发执行过多」 | 有指令卡住了，看 `echo_timeout_ms`；或调大 `max_concurrent` |
| 回显被截断 | `max_output_length`（上限受平台捕获缓冲约束） |

`/plumbot doctor echo` **只探测通道，不执行任何指令**，是安全的排障入口。

---

## 10. 相关配置

| 键 | 见 |
|---|---|
| `feature.remote_console.*` | [config-reference.md](config-reference.md#featureremote_console) |
| `remoteCommand*` 文案 | [config-reference.md](config-reference.md#messagesyml) |
| `/cmd` 指令说明 | [commands.md](commands.md#17-cmd-指令--console--执行) |
| 渲染回显卡片 | [render.md](render.md) |
