# Changelog

本项目的显著变更记录在此。格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [SemVer](https://semver.org/lang/zh-CN/)。

## [Unreleased]

### Added
- 新增 **Milky 适配器**（`bot.type: milky`）：通过 [Saltify](https://saltify.ntqqrev.org) SDK 对接 [Milky](https://github.com/SaltifyDev/saltify) 协议端，支持群消息收发、@ / @全体成员、图片直发、群成员查询与成员进退群事件。Bukkit / Velocity / Hytale 三端并列注册，与 OneBot 同构、单类型生效，不并行运行。
  - Saltify 与 Ktor 运行时（26 条）**不随产物打包**：`compileOnly` 编译，首次建连时由 Libby 按 sha256 校验下载到 `plugins/PlumBot/libs/`。不启用 `milky` 就永远不会触发下载，产物体积不变。
  - 新增配置段 `bot.milky`（`base_url` / `access_token` / `event` / `auto_reconnect` / `request_timeout_ms` / `image_transport` / `image_max_bytes`），启动期由 `BotIdGuard` 做三项体检。
  - 图片默认走 base64（`image_transport: base64`），可切 `file` 由协议端读本地文件；超过 `image_max_bytes`（默认 2 MB）的图直接放弃并计数，不做降采样。
  - 启动时校验 Ktor 两个入口的实际版本与来源 jar（`MilkyRuntimeProbe`）：宿主父优先提供不匹配版本时拒绝启用并记录精确坐标，不把 `NoSuchMethodError` 拖到建连阶段。
- 新增面向服主的 `docs/` 文档（12 篇）：平台安装（Paper/Spigot、Velocity、Hytale）、接入与基础配置、指令手册、白名单与账号绑定、消息转发与事件广播、图片渲染、远程控制台、配置项参考、排障。根 README 的文档表与指令段同步指向新文档。
- `/plumbot reload` 现在会**重建 Bot 连接**，改 `bot.type` 或 `bot.<type>` 下的配置不再需要重启。重载走 `BotReloadService`：单飞（并发调用直接返回"正在重载"）、配置指纹比对（`bot.type` 与对应段落没变且连接在线就跳过，其余配置改动不会断线）、预检（工厂解析 / 平台支持 / 必需插件 / `create()`）全部通过才停旧连接。回执分四种：未变化、已重新加载、预检失败保留旧连接、旧连接已停止但新连接启动失败。
- `/plumbot status` 新增 **Bot 状态**与**最近失败**两行：显示适配器类型与显示名、`BotState`、最近一次失败来源（启动 / 重载 / 配置 / 运行时）、类型、时间与原因（单行、截断 200 字符）。`IBot` 增加只读 `lastFailure` / `lastFailureAt`（带默认实现，不破坏既有适配器）。
- 群内状态卡（`HealthSummary`）新增 `botLastFailure` 字段，Bot 侧失败不再只能靠翻日志发现。

### Fixed
- 修复 Bot 启动失败不留痕：`BotProvider.loadBot` 失败后 `getBot()` 为 null，`/plumbot status` 只能显示"未连接"，原因仅存在于当次日志。现在失败原因记入 `BotProvider` 状态快照并随 `status` 展示；适配器进入 `FAILED` 时也会把原因写进 `IBot.lastFailure`。
- 修复 Milky 日志噪音与两处配置误报：Ktor 运行期校验输出降为 DEBUG，连接地址日志隐去 userInfo/query/fragment，启动失败与 FAILED 状态改为 ERROR，事件解析异常与状态处理异常合并限流 WARN，群成员预热失败汇总为一条 WARN（逐群明细 DEBUG），图片超限降级不再逐条 WARN；`BotIdGuard` 不再把合法的 `host:port` 与自动回落默认值的 `image_max_bytes` 非正数误报为必然故障。
- 修复 Milky 适配器重启时未复位 load 广播标志：整体覆盖 `start()` 的子类不会执行基类的 `loadAnnounced.set(false)`，上一次生命周期留下的 true 会让新会话不再补发 load 广播；新增受保护的 `resetLoadAnnouncement()` 并由 Milky 在连接前调用。
- 修复 Playwright 渲染在注入大字体后出图超时（线上表现为 `Timeout 1ms / 68ms exceeded`）：`@font-face` 的 `format` 按真实文件类型输出（此前 `.woff` / `.woff2` 一律声明成 `truetype`，换字体格式必然加载失败），`font-display` 由 `block` 改为 `swap`（block 期间文字不可见，最长约 3 秒）。
- 字体就绪判定补上 `document.fonts.check()`：`document.fonts.status === 'loaded'` 只说明没有 pending 加载，已声明却从未被触发的 `@font-face` 同样满足它，据此截图会静默回退到系统字体。现在必须字族真的可用才继续，否则按超时路径摘样式出图；判定通过后会记录样式来源（`prewarm` / `installed` / `missing`）与 check 结果，供排查。
- 修复字体兜底路径：摘除注入的字体样式后最多等待 200ms 让 `document.fonts` 归位，避免 `page.screenshot()` 再次被 Playwright 内部的字体等待阻塞而吃掉截图预算。
- 修复 String ID 迁移的收尾缺口：绑定指令的空白/超长账号统一回复 `idInvalid` 模板，MiraiMC 的 `@` 消息在用户号非数字时记录 WARN 并放弃发送，配置迁移对空项/超长项逐项告警。
- 修复 MySQL 宽列迁移诊断：读取 `binding.user_id` 的 `DATA_TYPE` 与 `CHARACTER_MAXIMUM_LENGTH` 并记录日志，旧列宽度可复核（失败仍 fail-open）。
- 修复限流日志仍然逐条落盘：被 `logRateLimited` 抑制的条目此前以 DEBUG 写出，默认 `logging.file.level: DEBUG` 下等于每条失败都进 `plumbot.log`（100 次失败 = 1 条 WARN 摘要 + 99 行明细）。现在被抑制条目完全不进入日志管线，文件与控制台看到同一个结论；代价是窗口末尾若再无同类调用，该窗口剩余抑制条数不会被汇总输出。
- 修复日志限流器桶表无界增长：`LogRateLimiter` 的桶以 `module|event|target` 为 key，此前只判过期从不删除，历史上出现过的每个群号/用户号都留下一个空桶。现在按窗口惰性清理过期桶（清理放在 `compute` 之后，避免把窗口边界那条抑制摘要一起删掉），并加 `MAX_BUCKETS = 4096` 硬上限兜底（超限清空，代价仅是当前窗口的抑制摘要丢失）。
- 删除 `HytaleLogLine.appendToDebugFile` 死字段：该字段只被测试读取，`HytalePlatformLogger` 实际用 `logging.file.level` 决定是否写 `debug.log`。留着会让人误以为「写不写文件由它决定」，接上去用则会在 `file.level: INFO` 时反而不写 INFO，与配置冲突。
- 修复正版头像（premium 级）永远失败：会话服务 `sessionserver.mojang.com/session/minecraft/profile/<uuid>` 返回的是 **JSON**，而抓取器只有"必须是图片"一条通道，响应被 `looksLikeImage` 判为非图片后当场丢弃，日志即 `响应内容不是图片，已拒绝`。新增不校验内容类型的 `AvatarFetcher#fetchText`，premium 级改走该通道再解析 `properties[name=textures].value`；出口白名单、体积上限、逐跳校验对两条通道一视同仁。
- 修复 Bukkit / Paper / Leaf 上头像 profile 级永远取不到皮肤：`PlayerProfile` 只有无参 `getProperties()`，旧实现按 `getProperties(String)` 反射，`NoSuchMethodException` 被 `runCatching` 静默吞掉。改为取无参属性集合后按属性名（忽略大小写）匹配 `textures`，无名命中时回落首个属性。
- 修复头像白名单与自定义会话服务冲突：`render.avatar.session_server` 指向镜像 / 反代时其主机不在 `domains` 里，premium 第一跳会被建连前拒掉；`domains` 非空时内置清单又被整体替换，连默认 sessionserver 一起丢失。新增 `RenderSecurity.avatarHostsFrom`，在 `allowedHostsFrom` 之上并入会话服务主机（仅接受 https 且可解析）。
- 修复头像缓存键缺少裁切尺寸：`head_size` 不进键，改配置后旧尺寸成品仍命中，表现为"改了配置没生效，要等 `cache_ttl_hours` 过期"。键改为 `skin:<来源>:h<尺寸>:<玩家名>`。
- 修复超时被计成下载失败：单级超时与总预算到点都表现为 `CancellationException`，此前被 `catch (Exception)` 吞掉并记一条 `头像下载失败`、同时喂进熔断。现在取消原样抛出。

### Changed
- MiraiMC 桥接的注册条件由「当前 `bot.type` 是 `miraimc`」改为「MiraiMC 插件已安装」，监听器入口再按当前 `bot.type` 守卫。此前 `/plumbot reload` 把类型切到 `miraimc` 会找不到工厂而回落到 OneBot。
- Playwright 引擎改为**字体预热**：浏览器上下文创建时注册 init script 注入字体样式，字体加载与模板加载并行；字体变更后本次会话停止预热并回落逐页注入，避免追加第二份几十 MB 脚本。
- 页面稳定化（settle）只看几何，不再把 `document.fonts.status === 'loaded'` 写进判据；字体就绪改由渲染侧单独等待（`font_wait_ms`），超时摘掉注入的样式节点，让截图不再被 Playwright 内部的字体等待阻塞。
- 截图保留固定预算（`RenderBudget.RESERVED_SHOT_MS = 600` ms），稳定化与字体等待只能花「剩余额度减去保底」的部分；出图日志新增分阶段耗时（`page= / font= / settle= / shot=`）。
- `render.playwright.render_timeout_ms` 默认值由 3500 调整为 4000，新增 `font_prewarm`（默认 `true`）与 `font_wait_ms`（默认 `2000`）。
- `render.avatar.level_timeout_ms` 默认值由 800 调整为 1200：一级内可能串行发两次请求（会话服务取纹理属性 → 纹理服务器取 PNG），800ms 在跨境链路上会把本来能成的请求掐断，表现为"头像随机缺失"。
- 渲染日志分级：每图只保留一行 INFO（`出图完成（WxH，字体 ready）`），分阶段耗时（`page= / font= / settle= / shot= / total=`）与字体预热注册明细（样式 KB / 注册耗时）改为 DEBUG，避免逐图刷屏。
- **破坏性变更：标识类型 String 化**——公开 API（`PlumBotAPI` / `BotEvents` / `IBot` / `IDatabase`）的群号与账号 ID 由 `Long` 改为 `String`；`PlatformConfig.getLongList` 由 `getId` / `getIdList` 取代，新增 `BotIds.normalize` 与 128 字符上限。
- **配置升级到 `config_version: 3`**——`groups` / `admins` / `feature.remote_console.groups` / `bot.miraimc.botId` 统一写成字符串，旧配置在启动时自动迁移一次。
- **数据库**——MySQL 的 `binding.user_id` 由 `VARCHAR(64)` 改为 `TEXT`；启动时幂等探测并执行 `ALTER`，已有超长 ID 可正常保存。
- **文案与指令**——绑定相关指令前缀 `qq:` 改为 `user:`，面向用户的「QQ」措辞统一为「账号」。
- String ID 边界一致性：`OneBotSegmentBuilder.at` 改为 String 入参并返回 nullable，`MiraiCodeParser.cardResolver` 改为 `(String) -> String`，OneBot 群缓存预加载改走 `getGroups()`，各监听器入口显式 `BotIds.normalize`。
- 用户可见文案统一使用「玩家名」（README、help、绑定提示）；配置迁移记录每个 ID 列表的长度变化。
- 日志级别再收敛：16 处「目标 ID 不是数字」的发送拒绝日志由 WARN 降为 DEBUG（`OneBotAdapter` / `MiraiMCAdapter` 各 8 处）。这类日志与每次发送同源，放 WARN 会随消息量线性增长；配置侧写错的 ID 改由 `BotIdGuard` 在启动期统一提示一次（新增「不是纯数字」校验）。
- 三处级别按「计数兜底情况」分级而非一刀切：`TextToImg` 的 AWT 缺失保留 WARN（渲染整体不可用）、字体读取失败降 DEBUG；`HytaleAvatarResolver` 每部件首次 WARN、之后 DEBUG（hytale 模块无计数器，该日志是头像降级的唯一信号）；`CapacityGate` 容量满首次 INFO、之后 DEBUG（重复触发已由 `RenderMetrics.QUEUE_REJECTED` 计数）。
- `logging.console.modules` 从只认 `render` / `adapter` / `filter` 扩展到 11 个模块前缀（新增 `database` / `bind` / `config` / `security` / `forward` / `whitelist` / `hytale` / `debug`）。此前 `[PlumBot-DB]` / `[PlumBot-Config]` / `[PlumBot-Bind]` 等日志全部落到全局级别，无法单独降噪或放宽；未登记前缀与裸 `[PlumBot]` 仍跟随全局级别。

## [3.0.0] - 2026-12-02

v3 架构重写的首个正式版。完整的功能与配置清单见 [CHANGELOG.md 的 `3.0.0-beta2` / `3.0.0-beta1` 两段](https://github.com/RegadPoleCN/PlumBot/blob/v3/CHANGELOG.md)；本段概述 3.0 的主要变化、升级须知，以及 beta2 之后合入的稳定性与安全修复。

### 3.0 主要变化
- 独立 `:api` 契约模块与 Bukkit / Velocity / Hytale 三端宿主；OneBot v11 与 MiraiMC 两种协议适配。
- 新增独立 `:render` 渲染门户：AWT 与 Playwright 双引擎，17 条 route 以 `render-protocol.json` 为协议清单。
- 配置升级到 `config_version: 2`：图片开关收口到 `render.outputs.*`，指令配置收口到 `command` 段，旧配置在启动时自动迁移。
- 数据库的 `user_id` 统一按字符串处理；图片发送接口返回布尔结果，通过 `PlumBotAPI` 发送失败时抛 `BotMessageSendException`。
- 移除旧渲染实现与 `kotlin-reflect` 依赖；前端工作区不再随主仓库分发，`plumbot-web-sdk` 与官方模板由 PlumBot-Web 独立发布。

### 升级须知
- 升级前备份 `config.yml`、`messages.yml` 与数据库。旧配置会按 `config_version` 自动迁移，缺失的新键由内置模板补齐。
- 运行时必须为 JDK 25（产物 class 版本 69），JDK 21 及以下无法加载。
- 附属插件与外部实现：`Binding.bindingTime` 现在可为 `null`（仅表示库中时间字段损坏，应显示「未知」）；`PlatformContext.dispatchConsoleCommand` 已弃用，请迁移到 `dispatchConsoleCommandEcho`；新增的 `IDatabase.getBindsByNames` 与 `PlatformConfig.getDoubleOrNull` 均带默认实现，外部实现无需立即改动。
- 使用 Playwright 前先执行 `/plumbot render doctor`，缺浏览器时用 `/plumbot render install` 安装；官方模板的 Release 不能标记 prerelease，否则 `releases/latest` 不会指向它。

### Added
- 远程控制台可按群限制：`feature.remote_console.groups` 留空保持向后兼容，配置后仅名单内的群可执行指令。
- 远程控制台回显总超时 `feature.remote_console.echo_timeout_ms`（默认 10000 ms，`<=0` 按默认值处理），超时后释放并发额度并单独提示。
- `IDatabase.getBindsByNames` 批量查询绑定，在线列表不再逐名查询；`PlatformConfig.getDoubleOrNull` 区分「没配」与「配了非数值」。
- 运行库下载新增 sha256 完整性校验；词库下载校验 URL scheme，仅接受受支持的协议。
- 群成员缓存对确认不在群内的成员做确定性负缓存，并在成员入群事件时失效。

### Changed
- 远程控制台的拒绝、超时与执行异常改为独立文案，异常细节只写服务端日志；限流与并发额度的检查、占用改为原子操作。
- 绑定写入改为原子操作；解绑与踢出按规范化后的玩家名匹配，避免大小写不一致误踢；损坏的绑定时间显示「未知」，不再伪造当前时间。
- 白名单踢出模板由三端共用一份，变量与文案在各平台保持一致。
- 配置加载失败时输出可读错误与回退路径，不再静默使用默认值。
- 渲染模板中的指令用法展示真实前缀，用户可控值统一转义。

### Fixed
- 修复过滤器可被零宽字符、全角与组合字符绕过的问题：匹配前做长度保持的归一化，并缓存已编译的指令正则。
- 修复登录白名单校验阻塞事件线程的问题，校验改在异步线程完成，保持启动即校验的 fail-closed 行为。
- 修复渲染引擎关停与 Chromium 安装的并发问题：安装互斥（含跨进程锁）、关停状态机、页面池与线程池有界释放。
- 修复渲染缓存未计入尺寸、模板临时文件路径冲突、协程取消被吞、模板下载不受渲染预算约束等问题。
- 修复渲染诊断提示与实际行为不一致，以及未知引擎、空编码等场景的误导性提示。
- 修复 OneBot 适配器的发送异常处理、echo 路由与结果类型；断线不再抛出未捕获异常。
- 修复平台缺少图片发送或群成员查询能力时的静默失败，改为降级为纯文本并计数。
- 修复回显线程在禁用后未释放、日志尾部在磁盘故障时丢失调试信息的问题。
- 修复 Bot 生命周期、注册表与任务 scope 的并发竞态；任务 scope 取消后可重建，避免静默瘫痪。

## [3.0.0-beta2] - 2026-11-01

### Added
- 新增独立 `:render` 渲染门户模块：AWT 与 Playwright 双引擎，`render.engine: auto` 时由各 route 自选首选引擎；17 条 route 以 `render-protocol.json` 为协议清单，构建期 `checkRenderProtocol` 保证清单、`config.yml` 与引擎默认值三方一致。
- 新增群内头像查询（`avatar` 指令词、`render.outputs.avatar`）：解析正版皮肤档案、裁出头像层并落盘缓存，`render.avatar.*` 控制域名白名单、缓存目录与 TTL、头图尺寸、超时预算与失败冷却。
- 模板下载支持多镜像与完整性校验：`render.playwright.template_urls` 非空时完全覆盖候选，`template_sha256` 校验内容，`download_host` 指定 Chromium 安装镜像；`template_url` 以 github.com 为起点时自动追加 ghproxy.net / gh-proxy.com / ghfast.top，任一可用即停止。
- 新增 `/plumbot render stats|reset`：`stats` 列出出图 / 降级 / 失败、AWT 兜底、队列拒绝与引擎未就绪、配置关闭等分类计数及最近一次失败原因；`reset` 成对清零门户与业务层计数。
- 通用文本卡片路由 `render.outputs.text`：聊天转发、控制台回显等纯文本输出可选走渲染，默认关闭以免占满浏览器队列。
- 新增 `/plumbot render doctor|install` 子命令：前者列出浏览器、驱动与模板的缺失项，后者把 Chromium 安装到 `render.playwright.browsers_path`，`--force` 可强制重装。
- Playwright 不再隐式下载浏览器：按显式 `browser_channel`、自定义路径、系统 Chrome/Edge、托管 Chromium 的顺序解析，缺失时报 `PW_BROWSER_MISSING` 并给出手动安装命令。
- 新增 `/plumbot doctor echo`，只读探测远程控制台的各回显通道并输出诊断行，不会向服务器派发指令。
- 新增运行时健康计数：渲染关闭、引擎预热失败、图片发送失败、词库重载失败、数据库初始化失败等，均汇总到群内 `/status` 的健康行与 `/plumbot doctor render`。
- QQ 与玩家的绑定记录持久化来源群（`source_group`），退群解绑只处理本群来源的记录，来源未知的历史数据不受影响。
- 新增 bStats 指标上报，用于统计适配器类型等运行信息。

### Changed
- 配置升级到 `config_version: 2`：图片开关统一收口到 `render.outputs.<功能>`，旧版配置在启动时自动迁移。
- 指令配置整体收口到 `command` 段：`feature.cmdPrefix` → `command.prefix`，`keys` → `command.keys`，并新增 `avatar` 指令词；字体项 `feature.img.file` 移到 `render.font`。
- 远程控制台细化为可调项：`feature.remote_console.log_commands` / `rate_limit_per_minute` / `max_concurrent`；回显捕获由 `feature.remote_console.echo.*` 配置通道顺序、等待窗口与旁路日志源（log4j2 / JUL / latest.log），RCON、NMS 与代理端 sender 默认关闭。
- 新增若干可调项：`feature.message.console_echo`（群消息是否同时写入服务端控制台）、`feature.bind.login_cache_ttl_seconds` 与 `login_lookup_timeout_ms`（登录校验的进程内缓存与查询超时）、`render.limits.*`（载荷上限）、`render.playwright.{fallback_to_awt, install_shell, browsers_path, custom_chrome_path, browser_channel, dev_web_dir}`。
- 构建期新增结构化校验：`:api` 契约、渲染边界与包布局、运行库清单、单一来源定义，发布流水线逐项跑负例自检，`checkRelocation` 随 `dist` 一同执行。
- `render.views` 支持按路由覆盖 `engine` 与 `timeout_ms`；`render.engine` 默认 `auto`，显式值优先于路由首选引擎。
- 渲染下载允许任意 https 跳转目标，以兼容 CDN 与镜像站的 302；每一跳只要求 https，头像下载的起点还受 `render.avatar.domains` 白名单约束。
- 下载日志按等级拆分：拒绝记 WARN，逐跳跟随与连接失败记 DEBUG。
- 构建与 CI 工具链统一为 JDK 25。
- `/plumbot` 的 help、status、bind、reload 逻辑由三端共用一份实现，平台模块只保留指令注册。
- 运行期优先使用宿主提供的 Adventure/kyori，不再打包或重定位；不带 kyori 的宿主由 Libby 在启动时装入。
- `IBot` 的图片发送接口返回布尔结果，`PlumBotAPI` 在失败时抛 `BotMessageSendException`；适配器失败后回退纯文本并计数，不再只写日志。
- 数据库的 `user_id` 统一按字符串处理，SQLite 与 MySQL 共用同一套契约。

### Fixed
- 登录白名单校验改为 fail-closed：查询超时或数据库未就绪时拒绝登录，并区分「未绑定」与「暂时无法校验」的踢出原因。
- 服务器指标缺失时显示统一的 `N/A`，不再回落成看起来正常的 20.0 TPS。
- Bot 上下线提示只在连接建立后发送；连接过程由状态机建模，并体现在 `/status` 的 Bot 状态里。
- 修复 SQLite/MySQL 建表、既有表补列、绑定写入与配额并发问题。
- 修复卸载流程：有界排空渲染任务，释放线程池、数据库连接池与缓存。
- 修复远程控制台输出截断与请求限流，避免回显刷屏或阻塞主线程。
- 修复云端词库拉取无上限的问题，超限时降级读取本地快照。
- 修复 Bukkit 多日志后端的回显捕获，使游戏内回复与群聊回复保持一致。
- 配置关闭出图（`render.outputs.<功能>: false`）不再与引擎兜底降级混算：前者不计入降级指标，后者每次写 ERROR（5 分钟去重）并计数。

### Removed
- 移除旧渲染实现与 `kotlin-reflect` 依赖。
- 前端工作区不再随主仓库分发，`plumbot-web-sdk` 与官方模板由独立仓库发布。

## [3.0.0-beta1] - 2026-09-30
v3 架构重写的首个测试版：独立 `:api` 契约模块、Bukkit / Velocity / Hytale 三端宿主、Aho-Corasick 敏感词过滤与 AWT 渲染兜底。

## [1.3.3] - 2024-07-12
白名单管理增强（管理员不受数量限制，可查询与删除）。

## [1.3.2] - 2024-05-26
修复 Velocity 群聊数据读取，加入 BungeeCord 支持，并补充构建与文档维护。

## [1.3.1] - 2024-02-20
适配 Bukkit 1.7.10–1.20.x，修复自定义命令与 QQ 消息转发。

## [1.3.0] - 2024-02-09
集中修复已知缺陷。

[3.0.0]: https://github.com/RegadPoleCN/PlumBot/releases/tag/v3.0.0
[3.0.0-beta2]: https://github.com/RegadPoleCN/PlumBot/releases/tag/v3.0.0-beta2
[3.0.0-beta1]: https://github.com/RegadPoleCN/PlumBot/releases/tag/3.0.0-beta1
[1.3.3]: https://github.com/RegadPoleCN/PlumBot/releases/tag/1.3.3
[1.3.2]: https://github.com/RegadPoleCN/PlumBot/releases/tag/1.3.2
[1.3.1]: https://github.com/RegadPoleCN/PlumBot/releases/tag/1.3.1
[1.3.0]: https://github.com/RegadPoleCN/PlumBot/releases/tag/1.3.0
