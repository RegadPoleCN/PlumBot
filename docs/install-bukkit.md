# 在 Paper / Spigot 上安装 PlumBot

> 本文只讲 Bukkit 系服务端（Paper、Spigot、Purpur 等）。代理端见 [install-velocity.md](install-velocity.md)，Hytale 见 [install-hytale.md](install-hytale.md)。

---

## 1. 前置条件

| 项 | 要求 |
|---|---|
| 服务端 | Paper / Spigot **1.13 及以上** |
| Java | **JDK 25**（硬要求） |
| 内存 | 建议服务端至少留 512 MB 给渲染 |

**关于 JDK 25**：PlumBot 的 class 文件版本是 69，用 Java 17/21 启动会直接抛 `UnsupportedClassVersionError: class file version 69.0`，插件不会加载。这不是配置问题，换 JDK 才能解决。

用 `java -version` 确认版本号是 `25.x`。

---

## 2. 下载

从 [Releases](https://github.com/RegadPoleCN/PlumBot/releases/latest) 下载：

| 文件 | 说明 |
|---|---|
| `PlumBot-Bukkit.jar` | 本平台的插件本体 |
| `SHA256SUMS.txt` | 校验和，可选 |

也可从 [Modrinth](https://modrinth.com/plugin/plumbot) 下载。

---

## 3. 放到哪

把 jar 放进服务端的 `plugins/` 目录，**文件名保持 `PlumBot-Bukkit.jar` 以外的任意名字都不影响加载**，但建议不改名，方便对照文档。

```
<服务端根目录>/
└── plugins/
    └── PlumBot-Bukkit.jar
```

启动一次服务端后，会生成数据目录：

| 系统 | 数据目录 |
|---|---|
| Windows | `C:\你的服务端\plugins\PlumBot\` |
| Linux | `/opt/minecraft/plugins/PlumBot/` |

目录结构：

```
plugins/PlumBot/
├── config.yml          主配置
├── messages.yml        所有对外文案
├── datasource.yml      数据库连接池参数
├── database.db         SQLite 数据库（默认）
├── logs/
│   └── plumbot.log     独立日志，默认 DEBUG 全量
├── cache/avatars/      头像缓存
└── playwright-browsers/ Playwright 浏览器（用到才生成）
```

---

## 4. 可选依赖：MiraiMC

**只有用 Mirai 机器人时才需要。** 用 OneBot（推荐）或 Milky 完全不用装。

| 场景 | 要不要装 MiraiMC |
|---|---|
| `bot.type: onebot` | 不需要 |
| `bot.type: milky` | 不需要（协议端独立部署，插件侧无额外插件依赖） |
| `bot.type: miraimc` | **需要**，且必须装在本服务端 |

`plugin.yml` 里 MiraiMC 是 `softdepend`，所以不装也能启动；但把 `bot.type` 设成 `miraimc` 而 MiraiMC 没启用时，控制台会打印：

```
MiraiMC is not enabled! Please install MiraiMC to use Mirai bot.
```

此时插件保持未激活，装上 MiraiMC 并重启即可恢复。

---

## 5. 最小可用配置

打开 `plugins/PlumBot/config.yml`，改这 4 处就能跑起来：

```yaml
server:
    name: "生存一区"          # ← 状态卡片与跨服消息里显示的名字

bot:
    type: "onebot"           # ← 用 OneBot 就保持默认
    onebot:
        address: "localhost:8080"   # ← 你的 OneBot 实现监听的地址
        token: ""                   # ← 有访问令牌就填，没有留空

groups:
    - "123456789"            # ← 改成你的群号，可以写多个

admins:
    - "10000001"             # ← 改成你的 QQ 号（可执行管理指令）
```

> ⚠️ `groups` 和 `admins` 的默认值 `"10000"` 是占位符。不改的话机器人不会响应任何群，这是最常见的「装了没反应」原因。

完整的配置说明见 [config-reference.md](config-reference.md)，机器人接入细节见 [setup.md](setup.md)。

---

## 6. 重载并验证

```
/plumbot reload
```

看到 `配置已重载；Bot 连接未变化（onebot）。` 或 `配置已重载；Bot 已重新加载（…）` 即成功。

然后验证三件事：

| 检查 | 命令 | 预期 |
|---|---|---|
| 插件状态 | `/plumbot status` | Bot 类型不是「未连接」、数据库「已连接」 |
| 群内响应 | 在群里发 `/在线人数` | 收到在线人数卡片或文字 |
| 转发方向 | 游戏里说句话 | 群里出现 `[生存一区] 玩家名: 内容` |

---

## 7. 热重载的边界

`/plumbot reload` 重载：配置项、字体资源、渲染引擎、敏感词库，以及 **Bot 连接**（`bot.type` 与 `bot.<type>` 段变化时重建；未变化则保持连接不断线）。

**必须重启服务端**才生效的改动：

| 改动 | 原因 |
|---|---|
| `database.mode`（sqlite ↔ mysql） | 数据库连接池在启动时初始化 |

`bot.type` 可以在运行期切换（`onebot` ↔ `milky` ↔ `miraimc`），前提是对应的适配器可用：切到 `miraimc` 需要 MiraiMC 已安装；切到 `milky` 首次会下载运行期依赖，回执可能稍慢。

> 装了 MiraiMC 之后再启用 `bot.type: miraimc` 仍需重启一次——MiraiMC 是 `softdepend`，只在启动时探测。

---

## 8. 卸载

1. 停服
2. 删除 `plugins/PlumBot-Bukkit.jar`
3. 数据目录 `plugins/PlumBot/` **默认保留**（白名单绑定数据在里面），确认不要了再手动删

如果之前用 MiraiMC，MiraiMC 本身不受影响。

---

## 常见问题

**启动就报 `UnsupportedClassVersionError`**
JDK 不是 25。用 `java -version` 确认，换 JDK 后重启。

**插件加载了，但群里没反应**
先看 `groups` 是否还是默认的 `"10000"`，再看 OneBot 是否连上（`/plumbot status` 的 Bot 类型）。详见 [troubleshooting.md](troubleshooting.md)。

**没有图，只有文字**
`render.outputs` 里对应项没开。默认只开了 `list / bind / status / remote_console / help / avatar`。见 [render.md](render.md)。
