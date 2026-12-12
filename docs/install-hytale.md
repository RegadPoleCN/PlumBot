# 在 Hytale 上安装 PlumBot

> 本文只讲 Hytale。Paper/Spigot 见 [install-bukkit.md](install-bukkit.md)，Velocity 见 [install-velocity.md](install-velocity.md)。

---

## 1. 前置条件

| 项 | 要求 |
|---|---|
| Hytale 服务端 | **0.5.3 及以上**（插件清单声明 `ServerVersion: ">=0.5.3"`） |
| Java | **JDK 25**（硬要求，class 文件版本 69） |

用 `java -version` 确认是 `25.x`。

---

## 2. 下载

从 [Releases](https://github.com/RegadPoleCN/PlumBot/releases/latest) 下载 `PlumBot-Hytale.jar`。

---

## 3. 放到 mods 目录

Hytale 的插件**不是**放在 `plugins/`，而是放在 `mods/`：

```
<Hytale 服务端根目录>/
└── mods/
    ├── PlumBot-Hytale.jar
    └── RegadPole_PlumBot/        ← 首次启动后自动生成
        ├── config.yml
        ├── messages.yml
        ├── datasource.yml
        ├── database.db
        ├── logs/plumbot.log
        ├── cache/avatars/
        ├── playwright-browsers/
        └── assets/characters/     ← 头像覆盖目录
```

**配置目录固定在 `mods/RegadPole_PlumBot/`**（由插件清单的 `Group: RegadPole` + `Name: PlumBot` 决定），不要手动改名或移动，改名后插件找不到配置会重新生成一份空配置。

| 系统 | 数据目录 |
|---|---|
| Windows | `C:\你的服务端\mods\RegadPole_PlumBot\` |
| Linux | `/opt/hytale/mods/RegadPole_PlumBot/` |

---

## 4. 可用适配器：OneBot 与 Milky

Hytale 端装配 **OneBot 与 Milky** 两个适配器，**没有 MiraiMC 适配器**。

| 配置 | 结果 |
|---|---|
| `bot.type: onebot` | ✅ 正常工作 |
| `bot.type: milky` | ✅ 正常工作，首次启用会下载约 5.4 MB 运行期依赖 |
| `bot.type: miraimc` | ❌ 不可用，没有对应适配器 |

所以 Hytale 上不用装 MiraiMC，装了也不起作用。

Milky 的依赖落在 `mods/RegadPole_PlumBot/libs/` 下，**不配置 `milky` 就永远不会下载**。若下载失败，日志会指明是哪个 jar、什么原因；离线环境可以把 jar 预置进该目录，已存在即复用。

---

## 5. 最小可用配置

编辑 `mods/RegadPole_PlumBot/config.yml`：

```yaml
server:
    name: "Hytale 主服"

bot:
    type: "onebot"
    onebot:
        address: "localhost:8080"   # ← 你的 OneBot 实现地址
        token: ""

groups:
    - "123456789"            # ← 改成你的群号

admins:
    - "10000001"             # ← 改成你的 QQ 号
```

> ⚠️ `groups` / `admins` 默认值 `"10000"` 是占位符，不改机器人不会响应任何群。

---

## 6. 重载并验证

管理员指令与 Bukkit 端一致，另外提供短别名 `/pb`：

```
/plumbot reload
/pb reload
```

| 检查 | 命令 | 预期 |
|---|---|---|
| 插件状态 | `/plumbot status` | Bot 类型非「未连接」、数据库「已连接」 |
| 群内响应 | 群里发 `/在线人数` | 收到回复 |
| 聊天转发 | 在游戏里说话 | 群里出现 `[Hytale 主服] 玩家名: 内容` |

---

## 7. Hytale 端特有的行为

| 项 | 说明 |
|---|---|
| 命令别名 | `/plumbot` 或 `/pb` |
| 权限 | `plumbot.admin`，由服务端权限系统校验 |
| 死亡 / 成就广播 | **不支持** |
| 切服广播 | **不支持**（没有代理层概念） |
| TPS / MSPT | **支持** |
| 机器人适配器 | OneBot / Milky |
| 头像覆盖 | `mods/RegadPole_PlumBot/assets/characters/` |

### 群体广播不进宿主控制台

Hytale 的群体广播**不会出现在宿主控制台**里。如果想让「群消息转发进游戏」时在控制台也能看到，靠这一项：

```yaml
feature:
    message:
        console_echo: true   # 群消息转发到游戏时，同时写入服务端控制台
```

### 控制台调试输出

```yaml
logging:
    hytale:
        console_debug: false   # true 时把 DEBUG/TRACE 直接打到宿主控制台
```

默认 `false`，DEBUG 只进 `logs/plumbot.log`。排查问题时临时改 `true`，会非常吵，查完记得改回。

---

## 8. 热重载的边界

`/plumbot reload` 重载配置项、字体、渲染引擎、敏感词库，以及 **Bot 连接**（`bot.type` 与 `bot.<type>` 段变化时重建；未变化则保持连接不断线）。

**必须重启服务端**才生效：`database.mode`。

`bot.type` 可在运行期切换（`onebot` ↔ `milky`），前提是对应适配器可用；切到 `milky` 首次会下载运行期依赖，回执可能稍慢。Hytale 不支持 MiraiMC。

---

## 9. 卸载

1. 停服
2. 删除 `mods/PlumBot-Hytale.jar`
3. `mods/RegadPole_PlumBot/` 默认保留（含白名单绑定数据），确认不要了再删

---

## 常见问题

**找不到配置文件**
在 `mods/RegadPole_PlumBot/` 里，不是 `plugins/`，也不是 `mods/PlumBot/`。

**`bot.type` 写成 miraimc 没反应**
Hytale 只有 OneBot 与 Milky 适配器，改成 `onebot` 或 `milky`。

**群里发的消息在控制台看不到**
Hytale 群体广播不进宿主控制台，这是平台行为。需要可见就开 `feature.message.console_echo`。

**没有切服/死亡/成就播报**
Hytale 端不支持这三类事件，配置里开着也不会生效。
