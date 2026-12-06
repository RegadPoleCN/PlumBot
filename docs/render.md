# 图片渲染

PlumBot 的「卡片」都是渲染出来的图片。这一篇讲**怎么让它出图、出得快、出得好看**；出不来时怎么修，见 [troubleshooting.md](troubleshooting.md)。

> 渲染是**可选**的。全部关掉 PlumBot 照常工作，只是所有回复变成纯文本。

---

## 1. 两个独立的概念

新手最容易混的是这两层：

```yaml
render:
    engine: "auto"        # ← 用什么画

    outputs:              # ← 哪些功能要画
        list: true
        bind: true
        status: true
```

| 层 | 作用 | 关掉的后果 |
|---|---|---|
| `render.engine` | 选择渲染引擎 | 所有出图功能一起降级成文字 |
| `render.outputs.*` | 逐功能开关 | 只影响该功能，其他功能照常出图 |

**判断出不出图，看 `outputs`，不看 `feature.enable`。**

`feature.list.enable` 管的是「/在线人数 这个指令能不能用」，`render.outputs.list` 管的是「回复是图还是字」。两个都要开，才有卡片。

---

## 2. 三个引擎

```yaml
render:
    engine: "auto"
```

| 值 | 是什么 | 速度 | 画质 | 需要额外安装 |
|---|---|---|---|---|
| `auto` | 按路由自动选（**推荐**） | — | — | 部分路由需要 |
| `awt` | Java 自带绘图，轻量 | 快 | 一般 | 不需要 |
| `playwright` | 无头 Chromium 渲染 HTML | 慢 | 高 | **需要下载浏览器** |
| `none` | 不出图 | — | — | 不需要 |

`auto` 的实际行为：

| 路由 | 首选引擎 |
|---|---|
| 头像 `avatar` | `playwright` |
| 其余全部 | `awt` |

想要「全部走浏览器」或「全部走 AWT」，显式写死即可：

```yaml
render:
    engine: "awt"          # 全部轻量，不下载浏览器
```

```yaml
render:
    engine: "playwright"   # 全部高清，需要先 install
```

### 2.1 按路由覆盖

某几个功能想单独用高清，其余保持轻量：

```yaml
render:
    engine: "auto"
    views:
        status: { engine: "playwright" }
        list:   { engine: "playwright" }
```

没写的路由继承全局设置。

---

## 3. 逐功能开关

```yaml
render:
    outputs:
        load: false
        message: false
        list: true
        bind: true
        joinAndLeave: false
        death: false
        advancement: false
        status: true
        remote_console: true
        help: true
        kick: false
        avatar: true
        text: false
```

| 键 | 对应功能 | 默认 | 建议 |
|---|---|---|---|
| `load` | 机器人上线/下线 | `false` | 保持文字，出图没意义 |
| `message` | 聊天转发 | `false` | **保持 `false`**——每句话都出图会拖垮渲染队列 |
| `list` | `/在线人数` | `true` | 保持 |
| `bind` | 白名单申请/查询 | `true` | 保持 |
| `joinAndLeave` | 进退服广播 | `false` | 高频事件，建议文字 |
| `death` | 死亡播报 | `false` | 同上 |
| `advancement` | 成就播报 | `false` | 同上 |
| `status` | `/status` | `true` | 保持 |
| `remote_console` | `/cmd` 回显 | `true` | 输出长时可考虑关掉 |
| `help` | 帮助列表 | `true` | 保持 |
| `kick` | 被踢提示 | `false` | **保持 `false`**——踢出界面根本显示不了图 |
| `avatar` | `/avatar` | `true` | 保持 |
| `text` | 通用文本卡片 | `false` | 保持 `false`，理由同 `message` |

> `kick` 即使设成 `true` 也基本看不到效果：玩家被踢时客户端只显示踢出原因文本。

---

## 4. 字体

```yaml
render:
    font: "%plugin_folder%/MiSans-Normal.ttf"
```

- 字体文件放在插件数据目录下，默认叫 `MiSans-Normal.ttf`
- **AWT 与浏览器页面共用同一个字体文件**
- 文件缺失时不会崩，会退回系统字体，但中文可能变成方块
- 换字体后执行 `/plumbot reload` 生效，不用重启

---

## 5. 首次安装浏览器（Playwright）

只有用到 `playwright` 引擎的路由才需要这一步。`engine: "awt"` 完全不需要。

### 5.1 一条命令搞定

```
/plumbot render install
```

会下载 Chromium 到 `render.playwright.browsers_path`（默认 `%plugin_folder%/playwright-browsers`），首次约 190 MB。

> 安装过程**会阻塞**，控制台会打印进度。装完再执行 `/plumbot render doctor` 确认。

### 5.2 装不动怎么办

| 现象 | 处理 |
|---|---|
| 下载很慢 / 超时 | 换 `download_host` 镜像，见下 |
| 装到一半失败 | `/plumbot render install --force` 重装 |
| 提示模板缺失 | 见 [第 7 节](#7-模板) |
| 服务器没外网 | 手动把浏览器目录拷到 `browsers_path`，或用 `custom_chrome_path` 指向已有 Chromium |

```yaml
render:
    playwright:
        # 默认指向 npmmirror，国内一般够快
        download_host: "https://cdn.npmmirror.com/binaries/playwright"
        # 安装超时（秒）
        install_timeout_seconds: 600
        # no-shell：装完整 Chromium；only-shell：只装 headless shell
        install_shell: "no-shell"
```

> 默认镜像**没有** `only-shell` 需要的版本，写 `only-shell` 会 404。除非你换了自己的镜像，否则保持 `no-shell`。

### 5.3 已经有 Chrome

不想下载，直接复用系统里的：

```yaml
render:
    playwright:
        custom_chrome_path: "C:/Program Files/Google/Chrome/Application/chrome.exe"
        # 或者用通道名
        browser_channel: "chrome"
```

Linux 上 `custom_chrome_path` 写成 `/usr/bin/google-chrome` 之类。

---

## 6. 降级机制

出图失败**不会丢消息**，会按顺序退让：

```
要出图
   │
   ▼
主引擎渲染
   │
   ├── 成功 ──────────────→ 发图
   │
   └── 失败
        │
        ▼
   fallback_to_awt = true ?
        │
   ┌────┴─────┐
   ▼          ▼
  是          否
   │          │
   ▼          ▼
 AWT 重画   直接发纯文本
   │        （返回 PW 错误码）
   ├── 成功 → 发图（写 ERROR 日志 + 计入统计）
   └── 失败 → 发纯文本
```

```yaml
render:
    playwright:
        fallback_to_awt: true
```

| 值 | 行为 |
|---|---|
| `true`（默认） | 浏览器挂了也能出图，但**每次降级都写 ERROR**（5 分钟内同一条去重）并计入 `render stats` |
| `false` | 不悄悄出 AWT 图，直接降级纯文本并返回 `PW_` 错误码 |

> 想看真实画质就别用兜底：`fallback_to_awt: false` 能让问题暴露出来。日常运营建议保持 `true`。

---

## 7. 模板

浏览器引擎渲染的是一个 HTML 模板。模板有三种来源，优先级从高到低：

1. `render.playwright.dev_web_dir`——本地前端开发目录（改前端时用）
2. 本地缓存
3. `template_urls` / `template_url`——从网络下载

```yaml
render:
    playwright:
        # 非空时完全覆盖候选序列，只用这里列的地址
        template_urls: []
        # template_urls 为空时生效的单地址
        template_url: "https://github.com/RegadPoleCN/PlumBot-Web/releases/latest/download/index.html"
        template_protocol: 1
        template_sha256: ""
        template_max_bytes: 8388608
```

### 7.1 国内加速

`template_url` 的起点是 `github.com` 时，会**自动按顺序追加**三个公共加速站：

```
ghproxy.net → gh-proxy.com → ghfast.top
```

官方地址优先，国内失败自动换下一站。不需要手动改。

### 7.2 校验

| 配置 | 失败时的错误码 |
|---|---|
| `template_sha256` 非空且内容不匹配 | `PW_TEMPLATE_INVALID`（**不会换镜像重试**） |
| 所有候选地址都下不下来 | `PW_TEMPLATE_MISSING` |
| 超过 `template_max_bytes` | 视为下载失败 |

> 想锁定某个版本不被上游改动影响，填 `template_sha256`。填了之后上游一改就报错，这是预期行为。

---

## 8. 性能与限额

### 8.1 超时

```yaml
render:
    playwright:
        render_timeout_ms: 4000      # 单页渲染上限
        download_timeout_ms: 10000   # 模板下载上限
        font_wait_ms: 2000           # 等字体就绪的上限
```

`font_wait_ms` 超时后不会一直等——会摘掉字体样式、改用系统字体出图，把截图预算留给渲染本身。设 `<= 0` 表示完全不等。

### 8.2 字体预热

```yaml
render:
    playwright:
        font_prewarm: true
```

`true` 时在浏览器上下文创建阶段就注册字体，让字体加载与模板加载并行。关掉会退回「页面就绪后再逐页注入」，**仅供排障使用**。

### 8.3 缩放与格式

```yaml
render:
    playwright:
        scale_factor: 1.5        # 1.0 ~ 4.0
        image_format: "png"      # png / jpeg
        jpeg_quality: 85         # 仅 jpeg 生效
```

| 参数 | 调大的影响 |
|---|---|
| `scale_factor` | 图更清晰，渲染更慢、体积更大 |
| `jpeg_quality` | 画质更好、体积更大 |

> 群里图片多时用 `jpeg` + `scale_factor: 1.5`，体积能明显小一圈。

### 8.4 载荷上限

防止恶意请求打爆内存：

```yaml
render:
    limits:
        display_text_max: 1024       # 单个文本字段（字符）
        per_layer_max: 262144        # 单层二进制（字节）
        binary_total_max: 1048576    # 二进制总量（字节）
        layers_max: 16               # 图层数
        total_text_warn: 262144      # 文本总量告警阈值
        card_text_max: 8000          # 卡片正文上限
```

`card_text_max` 比较特别：**超限不出图，直接发纯文本**，而不是截断。因为截断会让图和文字变成两套内容。

---

## 9. 文本可读性

```yaml
render:
    text:
        base: "#1E2430"            # 底板色
        color: "#E6E6E6"           # 文字色
        auto_outline: true         # 自动描边
        contrast_threshold: 4.5    # 对比度阈值
        max_line_width: 960        # AWT 单行最大像素宽，0 = 不限
```

| 参数 | 说明 |
|---|---|
| `base` | 卡片底色，深色底配浅字最稳 |
| `color` | 正文颜色 |
| `auto_outline` | 对比度不足时自动加描边 |
| `contrast_threshold` | 低于该对比度就触发描边（4.5 是 WCAG AA 标准） |
| `max_line_width` | 超宽自动折行，防止长消息把卡片撑出屏幕 |

---

## 10. 头像

`/avatar` 走的是独立的抓取链路。

```yaml
render:
    avatar:
        domains: []                                        # 留空用内置白名单
        cache_dir: "%plugin_folder%/cache/avatars"
        cache_ttl_hours: 168                               # 7 天
        head_size: 128
        level_timeout_ms: 1200
        total_budget_ms: 3000
        session_server: "https://sessionserver.mojang.com/session/minecraft/profile"
        failure_cooldown_minutes: 10
```

| 参数 | 说明 |
|---|---|
| `domains` | 允许抓取的头像域名，留空用内置白名单 |
| `cache_ttl_hours` | 头像缓存时长，默认 7 天 |
| `head_size` | 头像像素尺寸 |
| `level_timeout_ms` | 单级超时。一级内可能串行发两次请求，跨境链路不宜低于 1000 |
| `total_budget_ms` | 整条链路的总预算 |
| `session_server` | 正版皮肤档案查询地址 |
| `failure_cooldown_minutes` | 连续失败后的冷却，避免每次请求都卡住 |

> 服务器在国内、玩家用正版皮肤时，`sessionserver.mojang.com` 可能很慢。把 `level_timeout_ms` 调到 2000 试试。

---

## 11. 观察与调优

### 11.1 看统计

```
/plumbot render stats
```

输出字段解读见 [commands.md](commands.md#26-plumbot-render)。

### 11.2 诊断

```
/plumbot render doctor
```

逐项检查引擎、浏览器、模板、字体，直接告诉你哪一环没就绪。

### 11.3 常见调优方向

| 症状 | 调什么 |
|---|---|
| 出图慢 | 高频功能（`message` / `joinAndLeave`）改回文字；`scale_factor` 降到 1.0 |
| 内存涨 | 降 `scale_factor`、改用 `jpeg` |
| 图糊 | `scale_factor` 提到 2.0，`image_format` 保持 `png` |
| 中文变方块 | 字体文件没放对，或 `render.font` 路径错 |
| 偶发降级 | 看 `render stats` 的「最近失败原因」列 |

---

## 12. 完全关掉渲染

只要纯文本，一行都不用装浏览器：

```yaml
render:
    engine: "none"
```

或者保留引擎但关掉所有输出：

```yaml
render:
    outputs:
        list: false
        bind: false
        status: false
        remote_console: false
        help: false
        avatar: false
```

改完 `/plumbot reload` 生效。

---

## 13. 相关配置

| 键 | 见 |
|---|---|
| `render.*` 全部 | [config-reference.md](config-reference.md#render) |
| `/plumbot render` 子命令 | [commands.md](commands.md#26-plumbot-render) |
| 渲染故障排查 | [troubleshooting.md](troubleshooting.md) |
