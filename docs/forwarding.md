# 消息转发与事件广播

PlumBot 在两个方向搬消息：**游戏 → 群**、**群 → 游戏**。两个方向各有独立开关，可以只开一个。

---

## 1. 两个方向

```yaml
feature:
    message:
        enable: true        # 总闸，false 时两个方向都停
        to_group: true      # 游戏聊天 → 群
        to_server: true     # 群消息 → 游戏
```

| 想要 | `enable` | `to_group` | `to_server` |
|---|---|---|---|
| 双向互通 | `true` | `true` | `true` |
| 只看游戏聊到群（群里禁言） | `true` | `true` | `false` |
| 只让群消息进游戏（游戏聊天不外泄） | `true` | `false` | `true` |
| 全关 | `false` | — | — |

---

## 2. 转发模式

```yaml
feature:
    message:
        mode: 0
        prefix: "#"
```

| `mode` | 行为 |
|---|---|
| `0` | 转发**全部**群消息 |
| `1` | 只转发以 `prefix` 开头的消息，且转发时会去掉前缀 |
| 其他值 | **不转发** |

**只转发 `#` 开头的完整示例**：

```yaml
feature:
    message:
        enable: true
        to_group: true
        to_server: true
        mode: 1
        prefix: "#"
```

群里发 `#大家好` → 游戏里看到 `大家好`；发 `随便聊聊` → 不进游戏。

> `mode: 1` 适合群里有大量闲聊、只想让部分内容进游戏的场景。

---

## 3. 消息模板

在 `messages.yml` 里改格式：

```yaml
# 群 → 游戏
ob2server: "[%group_name%] %user_name%: %message%"

# 游戏 → 群
server2ob: "[%server%] %player_name%: %message%"
```

可用变量：

| 变量 | 含义 | 适用 |
|---|---|---|
| `%group_name%` | 群名 | `ob2server` |
| `%user_name%` | 发消息的群成员昵称 | `ob2server` |
| `%server%` | 服务器名（`server.name`） | `server2ob` |
| `%player_name%` | 游戏内玩家名 | `server2ob` |
| `%message%` | 消息正文 | 两者 |

> 若机器人适配器拿不到群成员信息，群名会显示「未知群组」、昵称显示「未知用户」，日志里会 WARN 一次。

---

## 4. `console_echo`

```yaml
feature:
    message:
        console_echo: true
```

群消息转发进游戏时，**是否同时写进服务端控制台**。

| 平台 | 说明 |
|---|---|
| Paper / Spigot | 开启后控制台能看到群消息 |
| Velocity | 同上（打在代理控制台） |
| Hytale | **必须开启**——Hytale 的群体广播不会出现在宿主控制台，这是唯一可见手段 |

---

## 5. 事件广播

除聊天外，还有五类事件可以播报到群里。

```yaml
feature:
    joinAndLeave:
        enable: true
        joinProxy: true      # 进服播报
        leaveProxy: true     # 退服播报
        changeServer: false  # 切服播报（仅 Velocity）
    death:
        enable: true         # 死亡播报
    advancement:
        enable: true         # 成就播报
```

| 事件 | 开关 | 模板键 | Paper/Spigot | Velocity | Hytale |
|---|---|---|---|---|---|
| 进服 | `joinAndLeave.enable` + `joinProxy` | `joinProxy` | ✅ | ✅ | ✅ |
| 退服 | `joinAndLeave.enable` + `leaveProxy` | `leaveProxy` | ✅ | ✅ | ✅ |
| 切服 | `joinAndLeave.enable` + `changeServer` | `changeServer` | ❌ | ✅ | ❌ |
| 死亡 | `death.enable` | `death` | ✅ | ❌ | ❌ |
| 成就 | `advancement.enable` | `advancement` | ✅ | ❌ | ❌ |

> **平台差异**：切服只有代理层知道，所以仅 Velocity 支持；死亡/成就事件发生在后端，代理看不到，所以 Velocity 不支持。

模板示例：

```yaml
joinProxy: "%player_name% 加入了服务器"
leaveProxy: "%player_name% 离开了服务器"
changeServer: "%player_name% 从 %origin_server% 切换到了 %target_server%"
death: "[%server%] 玩家 %player_name% 遇难了：%death_message%"
advancement: "[%server%] 恭喜 %player_name% 达成了进度 [%advancement_title%]！"
```

> 注意：进服时 PlumBot 会**先补写玩家 UUID** 到绑定表，再决定要不要播报。所以即使关了 `joinProxy`，UUID 补写照常进行。

---

## 6. 敏感词过滤

```yaml
filter:
    enable: true
    action: "replace"        # replace 或 block
    replacement: "***"
    admin_bypass: true       # 管理员发言不过滤
    log_matches: false       # 是否记录命中日志
    cloud:
        enable: true
        urls: ["https://raw.githubusercontent.com/Yurinann/Filter-Thesaurus-Cloud/main/database.json"]
        cache_dir: "%plugin_folder%/filter_cache"
        timeout_ms: 5000
    local_words: ["私服拉人", "发卡网", "外挂买卖"]
    ignored_words: ["sb", "vape", "nt"]
```

| 键 | 说明 |
|---|---|
| `action` | `replace` 替换命中词；`block` 整条消息丢弃 |
| `replacement` | `replace` 模式下的替换文本 |
| `admin_bypass` | `true` 时 `admins` 名单里的人发言不过滤 |
| `log_matches` | `true` 时把命中记录写进日志（调试用，会很多） |
| `cloud.urls` | 云端词库地址，支持多个；下载后缓存在 `cache_dir` |
| `local_words` | 本地补充词，与云端词库合并 |
| `ignored_words` | 误报豁免词，命中这些词不替换 |

### 6.1 过滤与转发的先后

```
消息进来 → 剥掉颜色代码 → 过滤
                              │
                    ┌─────────┴─────────┐
                    ▼                   ▼
              action=block         action=replace
              整条丢弃              替换后继续
                                        │
                                        ▼
                                   mode / prefix 判断 → 转发
```

**过滤先于转发**：被 `block` 的消息不会进游戏；被 `replace` 的消息以替换后的文本转发。

### 6.2 云端词库

- 首次启动会尝试下载，失败不影响本地词库
- 下载结果缓存在 `filter_cache/`，重载词库用 `/plumbot reload`
- 网络不通时可以把 `cloud.enable` 设成 `false`，只用 `local_words`

### 6.3 常见误配

| 现象 | 原因 |
|---|---|
| 消息被吞了 | `action: block` 且命中词库 |
| 正常词被替换 | 词库误报，加进 `ignored_words` |
| 管理员发言也被替换 | `admin_bypass` 设成了 `false`，或该账号不在 `admins` 里 |
| 群里消息不进游戏但也没报错 | 命中了 `block`，看 `log_matches` |

---

## 7. 完整示例

一个典型配置：双向互通、只让 `#` 开头进游戏、播报进退服、过滤敏感词。

```yaml
feature:
    message:
        enable: true
        to_group: true
        to_server: true
        mode: 1
        prefix: "#"
        console_echo: true
    joinAndLeave:
        enable: true
        joinProxy: true
        leaveProxy: true
        changeServer: false
    death:
        enable: false
    advancement:
        enable: false

filter:
    enable: true
    action: "replace"
    replacement: "***"
```

---

## 8. 排障

| 现象 | 首查 |
|---|---|
| 游戏聊天不进群 | `message.enable` + `to_group` |
| 群消息不进游戏 | `message.enable` + `to_server` + `mode`/`prefix` |
| 消息进了游戏但控制台看不到 | `console_echo`（Hytale 必看） |
| 进服播报不出现 | `joinAndLeave.enable` 和 `joinProxy` 都要 `true` |
| 切服播报不出现 | 只有 Velocity 支持；确认 `changeServer: true` |
| 消息被吞 | `filter.action` 是否为 `block` |
| 群名显示「未知群组」 | 适配器拿不到成员信息，检查机器人协议端 |

---

## 9. 相关配置

| 键 | 见 |
|---|---|
| `feature.message.*` / `feature.joinAndLeave.*` / `feature.death.*` / `feature.advancement.*` | [config-reference.md](config-reference.md#feature) |
| `filter.*` 全部 | [config-reference.md](config-reference.md#filter) |
| `server2ob` / `ob2server` / `joinServer` 等文案 | [config-reference.md](config-reference.md#messagesyml) |
| 转发指令与权限 | [commands.md](commands.md) |
| 转发不工作、刷屏 | [troubleshooting.md](troubleshooting.md#6-转发不工作--转发太多) |
