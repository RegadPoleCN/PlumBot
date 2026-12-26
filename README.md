<div align="center">

# PlumBot

**Minecraft 服务端 ↔ QQ / IM 双向互通**

把游戏内聊天、进服退服、死亡、成就与状态查询同步到群，也能在群里查白名单、执行服务器指令。<br>
一套配置同时支持 **Paper / Spigot**、**Velocity** 与 **Hytale**。

[![License](https://img.shields.io/badge/license-AGPL--3.0--or--later-blue?style=flat-square)](LICENSE)
[![Build & Verify](https://github.com/RegadPoleCN/PlumBot/actions/workflows/build.yml/badge.svg?branch=v3)](https://github.com/RegadPoleCN/PlumBot/actions/workflows/build.yml)
[![CodeFactor](https://www.codefactor.io/repository/github/regadpolecn/plumbot/badge?style=flat-square)](https://www.codefactor.io/repository/github/regadpolecn/plumbot)
[![GitHub Downloads](https://img.shields.io/github/downloads/RegadPoleCN/PlumBot/total?style=flat-square&logo=github)](https://github.com/RegadPoleCN/PlumBot/releases)
[![Modrinth](https://img.shields.io/modrinth/dt/PlumBot?style=flat-square&logo=modrinth&label=modrinth)](https://modrinth.com/plugin/plumbot)
[![JDK](https://img.shields.io/badge/JDK-25-orange?style=flat-square)](https://adoptium.net/)

[快速开始](#快速开始) · [功能](#功能) · [指令](#指令) · [配置](#配置) · [文档](#文档)

插件 QQ 群 **825894832**

</div>

> [!IMPORTANT]
> 运行需要 **JDK 25**。升级插件前请先备份插件数据目录下的 `config.yml`、`datasource.yml`、`messages.yml` 与 `database.db`（使用 MySQL 时备份对应数据库）。

## 支持的平台

| 平台 | 产物 | 要求 |
|---|---|---|
| Paper / Spigot | `PlumBot-Bukkit.jar` | 服务端 1.13+（编译基线 Spigot API 1.13） |
| Velocity | `PlumBot-Velocity.jar` | Velocity 3.5+ |
| Hytale | `PlumBot-Hytale.jar` | 服务端 0.5.3+ |

聊天平台通过 **OneBot v11（正向 WebSocket）**、**MiraiMC**、**Milky** 或 **QQ 官方机器人**接入；使用 MiraiMC 时需先安装并启用 MiraiMC，使用 Milky 时需自备 Milky 协议端，使用 QQ 官方机器人时需在 QQ 开放平台创建机器人应用。

## 功能

- **双向消息互通**：群消息转发到游戏、游戏聊天转发回群，支持前缀过滤，转发前转义 MiniMessage，避免玩家输入被当成组件语法执行。
- **白名单管理**：群内申请、查询、删除绑定；进服强制校验，登录缓存 + 有界等待，数据库异常时拒绝放行而不是放人。
- **群内查询**：在线人数、TPS / MSPT、堆内存与运行状态。
- **远程控制台**：管理员在群内执行服务器指令，按 `admins` 鉴权、限流、截断输出并捕获回显。
- **事件通知**：进服、退服、换服、死亡、成就、踢出与机器人上下线。
- **图片卡片**：AWT 或 Playwright 渲染，统一 17 条路由、13 个出图开关；渲染失败自动降级 AWT / 纯文本，不丢消息。
- **敏感词过滤**：多模式匹配（Aho-Corasick），支持云端词库与本地快照回退。
- **可扩展**：`:api` 公开契约、OneBot / MiraiMC / Milky / QQ 官方机器人适配层，三个宿主共享同一套业务核心与渲染门户。
- **持久化**：SQLite 开箱即用，MySQL 可选。

## 快速开始

### 1. 下载

从 [Releases](https://github.com/RegadPoleCN/PlumBot/releases/latest) 或 [Modrinth](https://modrinth.com/plugin/plumbot) 下载对应端的 jar：

| 端 | 直链 |
|---|---|
| Bukkit | [PlumBot-Bukkit.jar](https://github.com/RegadPoleCN/PlumBot/releases/latest/download/PlumBot-Bukkit.jar) |
| Velocity | [PlumBot-Velocity.jar](https://github.com/RegadPoleCN/PlumBot/releases/latest/download/PlumBot-Velocity.jar) |
| Hytale | [PlumBot-Hytale.jar](https://github.com/RegadPoleCN/PlumBot/releases/latest/download/PlumBot-Hytale.jar) |

产物文件名不含版本号，上面的链接始终指向最新版；校验和见同页 `SHA256SUMS.txt`。

### 2. 安装并生成配置

把 jar 放入对应服务端的插件 / 模块目录，启动一次，插件会生成 `config.yml`（以及 `datasource.yml`、`messages.yml`）。

### 3. 填写最小配置

```yaml
bot:
  type: "onebot"          # onebot / miraimc / milky / qqofficial
  onebot:
    address: "127.0.0.1:8080"   # OneBot v11 正向 WebSocket 地址
    token: ""                   # 访问令牌，留空表示不鉴权

groups: ["123456789"]     # 机器人响应的群
admins: ["10001"]         # 可执行管理指令的账号
```

- `address` 填 OneBot 实现的 WebSocket 服务地址，支持 `host:port` 或 `ws://host:port`。
- `groups` 与 `admins` 必填；未列出的群不会收到任何消息。
- 使用 MiraiMC 时改 `bot.type: "miraimc"`，并配置 `bot.miraimc.botId`。
- 使用 Milky 时改 `bot.type: "milky"`，并配置 `bot.milky.base_url`（支持 `host:port` 或完整的 `http://` / `https://` URL）与 `bot.milky.access_token`。首次启用会下载约 5.4 MB 运行期依赖到 `plugins/PlumBot/libs/`，不启用就永远不会下载。
- 使用 QQ 官方机器人时改 `bot.type: "qqofficial"`，填写 `bot.qqofficial.app_id` / `app_secret`（默认 API 域为 `https://api.bot.qq.com`，可用 `api_base_url` 覆盖）。`sandbox: true` 且未配置 `api_base_url` 时只会回落历史兼容域并启动告警，请以开放平台当前文档为准。`keyboard_enabled` 只有开放平台审核通过内联键盘后才可开启；群资料、成员查询、`bot_state`、原生指令面板与单聊快捷菜单等受审核/白名单约束的开关默认关闭，开启前请先确认资格（`c2c_menu_enabled` 会整份覆盖机器人全局单聊菜单）。完整开关与默认值见 [docs/config-reference.md](docs/config-reference.md#botqqofficial)。

### 4. 重载并验证

```text
/plumbot reload
/plumbot status
```

`status` 会显示 Bot 连接与数据库状态；群内发一条消息即可确认转发链路。

## 指令

前缀默认为 `/`，触发词可在 `command.prefix` 与 `command.keys` 中修改。完整用法、参数规则与平台差异见 [docs/commands.md](docs/commands.md)。

### 群内指令

| 指令 | 作用 |
|---|---|
| `/在线人数` | 查询当前在线玩家 |
| `/申请白名单 <玩家名>` | 申请绑定白名单 |
| `/查询白名单` | 查询自己的绑定 |
| `/删除白名单 <玩家名>` | 删除自己的绑定 |
| `/status`、`/tps`、`/状态` | TPS、MSPT、内存与运行状态 |
| `/cmd <指令>`、`/console`、`/执行` | 管理员远程执行服务器指令 |
| `/avatar <玩家名>`、`/头像 <玩家名>` | 查询玩家头像 |

### 管理员指令

需要 `plumbot.admin` 权限（默认仅 OP）。

| 指令 | 作用 |
|---|---|
| `/plumbot reload` | 热重载配置、字体资源、敏感词库与 Bot 连接 |
| `/plumbot status` | 查看 Bot 状态、最近失败、数据库状态与在线人数 |
| `/plumbot bind query\|add\|remove` | 查询 / 新增 / 删除绑定 |
| `/plumbot render doctor\|install\|stats\|reset` | 渲染环境诊断、安装 Chromium、计数查看与清零 |
| `/plumbot doctor echo` | 诊断远程控制台回显通道 |

## 配置

配置文件位于插件数据目录，均带逐键注释：

| 文件 | 内容 |
|---|---|
| `config.yml` | 主要配置，见下方分段说明 |
| `datasource.yml` | SQLite / MySQL 连接参数 |
| `messages.yml` | 群消息与游戏内提示模板 |

`config.yml` 分段：

| 段 | 作用 |
|---|---|
| `server.name` | 状态卡片与跨服消息中显示的服务器名 |
| `bot.type` | `onebot` / `miraimc` / `milky` / `qqofficial`，对应 `bot.onebot.*` / `bot.miraimc.*` / `bot.milky.*` / `bot.qqofficial.*` |
| `groups` / `admins` / `command.*` | 响应的群、管理员账号、指令前缀与触发词 |
| `feature.*` | 功能开关：消息转发、白名单、进退服通知、状态、远程控制台 |
| `render.*` | 出图开关 `render.outputs.<功能>`、引擎、文本样式、头像缓存 |
| `filter.*` | 敏感词动作、云端词库地址、本地补充与豁免词 |
| `database.*` | `sqlite`（默认）或 `mysql`，连接参数在 `datasource.yml` |
| `bot-ui.*` | Bot UI 动作授权有效期、持久化作用域、交互上下文、去重与审计配置（见下） |

完整默认值与注释见 [config.yml](common/src/main/resources/config.yml)。`config_version` 由程序维护，缺失的键会在启动时自动补齐。

### Bot UI 配置（`bot-ui`）

| 键 | 默认 | 说明 |
|---|---|---|
| `bot-ui.builtin-command-owner` | `catalog` | 内置指令所有者：`catalog` 统一走命令目录；`legacy` 旧内置优先、未命中再走插件目录 |
| `bot-ui.action.default-ttl` | `15m` | `ActionSpec.ttl=null` 的 Submit 与 RunCommand 默认有效期（`s/m/h/d`） |
| `bot-ui.action.max-ttl` | `24h` | 动作有效期上限，超出截断并 warning/审计 |
| `bot-ui.action.max-active` | `10000` | 每个 botScope 的持久 ACTIVE 未过期 grant 上限，满时发送前失败 |
| `bot-ui.persistence.scope` | `default` | 与 `bot.type` 组成 botScope；同库多服务器/多 bot 必须各自唯一，修改后旧按钮失效 |
| `bot-ui.persistence.retention` | `24h` | 过期/终态 grant 的保留期，`0` 表示到期/终态即可删除 |
| `bot-ui.interaction.context-ttl` | `5m` | respond/followUp 上下文有效期 |
| `bot-ui.dedupe.ttl` | `1h` | 事件去重窗口 |
| `bot-ui.dedupe.max-entries` | `100000` | 去重表上限；满时淘汰最旧终态条目，无法淘汰则拒绝新事件并审计 |
| `bot-ui.audit.enabled` | `true` | 结构化审计/诊断日志开关（不影响安全校验） |
| `bot-ui.limits.*` | 未设置 | 可选，只可进一步收紧模型/核心上限，不得放宽；可用键见 [config.yml](common/src/main/resources/config.yml) |

## 图片渲染（可选）

出图统一由 `:render` 门户处理，功能是否出图由 `render.outputs.<功能>` 控制。可选引擎：

| 引擎 | 说明 |
|---|---|
| `none` | 纯文本 |
| `awt` | JVM 文本卡片，不需要浏览器 |
| `playwright` | 浏览器渲染 Vue 单页模板卡片，按需装载 |

`render.engine` 默认 `auto`：头像类路由走 `playwright`，其余走 `awt`；`render.views.<route>.engine` 可按路由覆盖，显式值优先。

```text
/plumbot render doctor           # 输出 PW_ 错误码、驱动与浏览器路径
/plumbot render install          # 下载 Chromium 到 browsers_path
/plumbot render install --force  # 强制重装
```

浏览器查找顺序：`render.playwright.custom_chrome_path` → `browser_channel`（`chrome` / `msedge`）→ 系统 Chrome / Edge → `browsers_path` 下的托管 Chromium。全部未命中报 `PW_BROWSER_MISSING`，按 `fallback_to_awt`（默认 true）降级 AWT，再失败降级纯文本。

页面字体在浏览器上下文创建时就通过 init script 预热（`font_prewarm`），与模板加载并行，不再等 READY 之后逐页注入几十 MB 的内联样式；`font_wait_ms`（默认 2000 ms）内仍未就绪就摘掉字体样式、改用系统字体出图。`render.playwright.render_timeout_ms` 是**整次渲染**的预算（默认 4000），各阶段共享，截图另有固定保底。

头像由服务端预取并合成为单张 `data:` URL，来源限 https 且按 `render.avatar.domains` 校验，结果写入 `render.avatar.cache_dir`，缓存时长由 `cache_ttl_hours` 控制（默认 168 小时）。完整规范见 [render.md](coding-docs/render.md)，安装与 `PW_` 排障见 [playwright.md](coding-docs/playwright.md)。

## 从源码构建

环境：JDK 25，使用仓库自带的 `./gradlew`。

```bash
./gradlew check                  # 单元测试 + 契约/边界/布局/协议/运行库/单一真源/CHANGELOG 校验
./gradlew dist checkRelocation   # 构建三个产物并断言重定位结果
```

构建后 `dist/` 输出 `PlumBot-Bukkit.jar`、`PlumBot-Velocity.jar`、`PlumBot-Hytale.jar`。发布流程见 [build-and-release.md](coding-docs/build-and-release.md)。

## 常见问题

<details>
<summary><b>启动报 <code>UnsupportedClassVersionError</code></b></summary>

服务端运行的 Java 版本低于 25。PlumBot 以 JDK 25 为目标编译，请升级 JRE / JDK，或改用 JDK 25 启动。
</details>

<details>
<summary><b>群里发消息没有反应</b></summary>

依次检查：机器人是否在线（`/plumbot status`）、群号是否在 `groups` 中、`feature.message.enable` 是否为 `true`、OneBot 实现是否与插件建立了连接。
</details>

<details>
<summary><b>图片没有出现，只收到文字</b></summary>

确认对应 `render.outputs.<功能>` 已开启；Playwright 报 `PW_BROWSER_MISSING` 时执行 `/plumbot render doctor` 查看原因，再用 `/plumbot render install` 安装 Chromium，或让 `fallback_to_awt` 继续兜底。
</details>

<details>
<summary><b>升级后配置丢失或行为变化</b></summary>

升级前备份配置与数据库；插件会通过 `config_version` 自动补齐缺失键，但已删除或改名的旧键不会恢复，白名单表的结构迁移也不可回退。必要时参考 [CHANGELOG.md](CHANGELOG.md) 的升级说明。
</details>

## 文档

| 文档 | 内容 |
|---|---|
| [服主文档](docs/README.md) | **面向服主与管理员**：安装、配置、指令、白名单、渲染、排障 |
| [文档索引](coding-docs/README.md) | 全部开发文档的导航 |
| [architecture.md](coding-docs/architecture.md) | 模块分层、启动时序、消息流与渲染管线 |
| [render.md](coding-docs/render.md) | 渲染门户、路由、模板协议与配置 |
| [playwright.md](coding-docs/playwright.md) | Playwright 安装、离线部署与错误码 |
| [adding-platform.md](coding-docs/adding-platform.md) | 接入新的宿主平台 |
| [extension-guide.md](coding-docs/extension-guide.md) | 附属插件与外部扩展 |
| [bot-ui.md](coding-docs/bot-ui.md) | 结构化消息、按钮交互与指令目录（实验性） |
| [internal-dev.md](coding-docs/internal-dev.md) | 核心开发约定与不变量 |
| [build-and-release.md](coding-docs/build-and-release.md) | 构建、校验与发布流程 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 贡献流程与提交规范 |
| [SECURITY.md](SECURITY.md) | 安全问题报告方式 |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更记录 |

## 贡献与安全

- 提交代码前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md)，并确保 `./gradlew check` 通过。
- 发现安全漏洞请勿公开 issue，按 [SECURITY.md](SECURITY.md) 走私密渠道。
- 使用问题与交流：QQ 群 **825894832**。

## 许可

本项目以 [GNU Affero General Public License v3.0 or later](LICENSE)（AGPL-3.0-or-later）开源。感谢所有提交 issue、PR 与使用反馈的贡献者。
