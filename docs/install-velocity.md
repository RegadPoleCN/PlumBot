# 在 Velocity 上安装 PlumBot

> 本文只讲 Velocity 代理端。后端子服（Paper/Spigot）见 [install-bukkit.md](install-bukkit.md)，Hytale 见 [install-hytale.md](install-hytale.md)。

---

## 1. 前置条件

| 项 | 要求 |
|---|---|
| Velocity | **3.5 及以上** |
| Java | **JDK 25**（硬要求，class 文件版本 69） |
| 后端子服 | 不限，且**不需要装 PlumBot** |

用 `java -version` 确认是 `25.x`。低版本会抛 `UnsupportedClassVersionError`，代理直接加载失败。

---

## 2. 只在代理端安装

这是 Velocity 部署最容易搞错的一点：

```
✅ 正确                        ❌ 错误
┌──────────────┐              ┌──────────────┐
│  Velocity    │              │  Velocity    │
│  + PlumBot   │              │  + PlumBot   │
└──────┬───────┘              └──────┬───────┘
       │                             │
   ┌───┴───┐                     ┌───┴───┐
   │ 子服 A │  ← 不装             │ 子服 A │  ← 也装了
   │ 子服 B │  ← 不装             │ 子服 B │  ← 也装了
   └───────┘                     └───────┘
                                 重复响应、重复踢人
```

**后端子服一个都不要装 PlumBot。** 白名单校验、消息转发、事件广播全部在代理层完成；后端再装一份会导致：

- 同一条群消息被转发进游戏两次
- 玩家被两个插件同时判定，踢出文案重复
- 白名单查两次数据库，登录更慢

后端子服增减、换周目、重装，都**不需要**改 PlumBot 配置。

---

## 3. 下载与放置

从 [Releases](https://github.com/RegadPoleCN/PlumBot/releases/latest) 下载 `PlumBot-Velocity.jar`。

```
<Velocity 根目录>/
└── plugins/
    └── PlumBot-Velocity.jar
```

首次启动后生成数据目录（插件 id 是 `plumbot`，全小写）：

| 系统 | 数据目录 |
|---|---|
| Windows | `C:\你的代理\plugins\plumbot\` |
| Linux | `/opt/velocity/plugins/plumbot/` |

> 注意与 Bukkit 的区别：Bukkit 端是 `plugins/PlumBot/`（大写 P），Velocity 端是 `plugins/plumbot/`（全小写）。找配置文件时别走错。

目录结构：

```
plugins/plumbot/
├── config.yml
├── messages.yml
├── datasource.yml
├── database.db
├── logs/plumbot.log
├── cache/avatars/
└── playwright-browsers/
```

---

## 4. 可选依赖：MiraiMC

**只有用 Mirai 机器人时才需要，且必须装在代理端。**

| 场景 | 要不要装 MiraiMC |
|---|---|
| `bot.type: onebot` | 不需要 |
| `bot.type: milky` | 不需要（协议端独立部署，插件侧无额外插件依赖） |
| `bot.type: miraimc` | **需要**，装在本 Velocity 代理上 |

PlumBot 在 `@Plugin` 里把 MiraiMC 声明为可选依赖（`optional = true`），不装不影响加载。但如果 `bot.type: miraimc` 而代理端没加载 MiraiMC，控制台会打印：

```
[PlumBot] MiraiMC 插件未加载！若要使用 Mirai bot，请在 Velocity 代理端安装 MiraiMC。
插件将保持未激活状态，安装 MiraiMC 并重启代理后恢复。
```

此时插件完全不工作，装上 MiraiMC 并**重启代理**（不是 reload）后恢复。

---

## 5. 最小可用配置

编辑 `plugins/plumbot/config.yml`：

```yaml
server:
    # 留空时：聊天里的 %server% 取玩家当前所在子服名，进退服显示 Proxy
    name: ""

bot:
    type: "onebot"
    onebot:
        address: "localhost:8080"   # ← 你的 OneBot 实现地址
        token: ""

groups:
    - "123456789"            # ← 改成你的群号

admins:
    - "10000001"             # ← 改成你的 QQ 号

feature:
    joinAndLeave:
        changeServer: true   # ← 代理端独有，建议开启：玩家换子服时在群里播报
```

> ⚠️ `groups` / `admins` 默认值 `"10000"` 是占位符，不改机器人不会响应任何群。

---

## 6. 重载并验证

```
/plumbot reload
```

| 检查 | 命令 | 预期 |
|---|---|---|
| 插件状态 | `/plumbot status` | Bot 类型非「未连接」、数据库「已连接」 |
| 群内响应 | 群里发 `/在线人数` | 收到回复 |
| 聊天转发 | 在任一子服说话 | 群里出现 `[子服名] 玩家名: 内容` |
| 切服播报 | 从一个子服跳到另一个 | 群里出现换服提示 |

---

## 7. 代理端特有的行为

| 项 | 说明 |
|---|---|
| 切服播报 | 仅 Velocity 支持，由 `feature.joinAndLeave.changeServer` 控制 |
| 死亡 / 成就 | **不支持**，开了也不会生效（事件发生在后端，代理看不到） |
| TPS / MSPT | **不支持**，`/status` 会返回「当前服务端平台不支持性能指标监控」 |
| `%server%` 取值 | `server.name` 留空时取玩家当前子服名；进退服无子服上下文时用 `Proxy` |
| 白名单校验时机 | 在 `PreLoginEvent` 阶段，玩家还没进入任何子服就被拦下 |

---

## 8. 热重载的边界

`/plumbot reload` 重载配置项、字体、渲染引擎、敏感词库，以及 **Bot 连接**（`bot.type` 与 `bot.<type>` 段变化时重建；未变化则保持连接不断线）。

**必须重启代理**才生效：

- `database.mode`

`bot.type` 可以在运行期切换（`onebot` ↔ `milky` ↔ `miraimc`）：切到 `miraimc` 需要 MiraiMC 已加载（后装 MiraiMC 仍需重启一次）；切到 `milky` 首次会下载运行期依赖。

> `/velocity reload` 会连带触发一次 Bot 重载，结果只写控制台；回执文案请用 `/plumbot reload` 看。

---

## 9. 卸载

1. 停代理
2. 删除 `plugins/PlumBot-Velocity.jar`
3. `plugins/plumbot/` 数据目录默认保留（含白名单绑定），确认不要了再删

后端子服不受影响（本来就没装）。

---

## 常见问题

**后端子服也装了 PlumBot 会怎样**
群消息重复、玩家被重复踢出、数据库压力翻倍。删掉后端的 jar 即可。

**`/status` 提示「不支持」**
Velocity 拿不到 TPS/MSPT，这是正常的，不是故障。

**群里没有切服播报**
确认 `feature.joinAndLeave.enable` 和 `changeServer` 都为 `true`。

**聊天转发里 `%server%` 显示 Proxy**
说明当时没有子服上下文。想固定显示，把 `server.name` 填上。

**MiraiMC 装了还是提示未加载**
确认 MiraiMC 是 **Velocity 版本**、放在代理端 `plugins/`，并且已经重启代理。
