# PlumBot 服主文档

PlumBot 把 Minecraft 服务器和 QQ / IM 群连起来：群消息进游戏、游戏聊天进群、群内申请白名单、卡片式图片消息。

这份文档面向**服主与管理员**——会装插件、会改 yml、看得懂日志就够了，不需要读源码。想改代码请去 [开发者文档](../coding-docs/README.md)。

---

## 30 秒上手

1. **选平台**：Paper/Spigot、Velocity 代理端、Hytale，三选一
2. **装 jar**：下载对应平台的 jar 放进插件目录（[Paper/Spigot](install-bukkit.md) / [Velocity](install-velocity.md) / [Hytale](install-hytale.md)）
3. **填 4 个必填项**：`bot.type`、协议端地址（`bot.onebot.address` 或 `bot.milky.base_url`）、`groups`、`admins`（[接入与基础配置](setup.md)）
4. **重载**：控制台执行 `/plumbot reload`（改 `bot.type` 或 `bot.<type>` 也会顺带重建 Bot 连接，不用重启）
5. **验证**：在群里发 `/在线人数`，能收到回复就通了

---

## 支持的平台

| 平台 | 最低版本 | 装在哪 | 数据目录 |
|---|---|---|---|
| Paper / Spigot | 1.13+ | `plugins/` | `plugins/PlumBot/` |
| Velocity | 3.5+ | `plugins/`（**仅代理端**） | `plugins/plumbot/` |
| Hytale | 0.5.3+ | `mods/` | `mods/RegadPole_PlumBot/` |

三端都要求 **JDK 25**。低于 25 会直接报 `UnsupportedClassVersionError`，没有别的表现。

---

## 平台能力速查

这份表是全文的锚点，其他章节只引用、不重复。

| 能力 | Paper/Spigot | Velocity | Hytale |
|---|---|---|---|
| 群消息转发到游戏 | ✅ | ✅ | ✅ |
| 游戏聊天转发到群 | ✅ | ✅ | ✅ |
| 白名单拦截登录 | ✅ | ✅ | ✅ |
| 进服 / 退服广播 | ✅ | ✅ | ✅ |
| 切服广播 | ❌ | ✅ | ❌ |
| 死亡 / 成就广播 | ✅ | ❌ | ❌ |
| TPS / MSPT 状态卡片 | ✅ | ❌ 返回「不支持」 | ✅ |
| 远程控制台 | ✅ | ✅ | ✅ |
| 机器人适配器 | OneBot / MiraiMC / Milky | OneBot / MiraiMC / Milky | OneBot / Milky |
| 管理指令 | `/plumbot` | `/plumbot` | `/plumbot`（别名 `/pb`） |

标 ❌ 的能力开着也不会生效，不会有报错——这是设计，不是故障。

---

## 文档地图

| 我想…… | 看这篇 |
|---|---|
| 装到 Paper / Spigot 上 | [install-bukkit.md](install-bukkit.md) |
| 装到 Velocity 代理上 | [install-velocity.md](install-velocity.md) |
| 装到 Hytale 上 | [install-hytale.md](install-hytale.md) |
| 接上机器人、改群号、选数据库 | [setup.md](setup.md) |
| 查群内指令 / 管理指令怎么用 | [commands.md](commands.md) |
| 配白名单、处理「玩家进不来」 | [whitelist.md](whitelist.md) |
| 消息转发、事件广播、敏感词 | [forwarding.md](forwarding.md) |
| 让消息变成图片卡片 | [render.md](render.md) |
| 在群里远程执行控制台指令 | [remote-console.md](remote-console.md) |
| 查某个配置项到底干什么 | [config-reference.md](config-reference.md) |
| 出问题了不知道从哪查 | [troubleshooting.md](troubleshooting.md) |

---

## 术语

| 词 | 含义 |
|---|---|
| **群会话** | 机器人工作的 QQ 群或频道，由 `groups` 指定 |
| **账号** | 申请白名单时用的 IM 账号（QQ 号），由 `admins` / 绑定表识别 |
| **绑定** | 「账号 ↔ 游戏 ID」的一条记录，白名单校验的依据 |
| **互通群** | 允许机器人收发消息的群，即 `groups` 列表 |
| **卡片** | PlumBot 渲染出来的图片消息，可被 `render.outputs` 逐项开关 |
| **降级** | 出图失败时自动改发纯文本，不丢消息 |

---

## 相关文档

- [开发者文档索引](../coding-docs/README.md)——架构、渲染管线、扩展开发
- [README](../README.md)——项目门面与快速开始
- [CHANGELOG](../CHANGELOG.md)——版本变更与升级说明

---

## 获取帮助

- 使用问题与交流：QQ 群 **825894832**
- 安全漏洞请勿公开 issue，按 [SECURITY.md](../SECURITY.md) 走私密渠道
