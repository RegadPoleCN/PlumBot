# 白名单与账号绑定

白名单是 PlumBot 最核心的功能：**玩家在群里申请 → 记录绑定 → 进服时校验，没绑定就踢出。**

---

## 1. 它怎么工作

```
玩家在群里发 /申请白名单 Steve
        │
        ▼
   校验玩家名格式 → 校验名额 → 写入绑定表（账号 ↔ Steve）
        │
        ▼
玩家进服 → PlumBot 拦截登录 → 查绑定表
        │
   ┌────┴────┐
   ▼         ▼
 已绑定     未绑定
  放行      踢出 + 群内通知
```

校验发生在**玩家进入服务器之前**，所以被拒的玩家看不到任何游戏画面。

---

## 2. 配置四件套

```yaml
feature:
    bind:
        enable: true                        # 总闸
        whitelist: true                     # 是否真的踢人
        maxNum: 1                           # 每账号可绑几个游戏 ID
        adminBypass: true                   # 管理员绑定跳过名额上限
        require_in_group: false             # 代绑时是否要求账号在群
        login_cache_ttl_seconds: 300        # 登录校验缓存（秒）
        login_lookup_timeout_ms: 500        # 单次查询等待上限（毫秒）
```

| 键 | 作用 | 关掉会怎样 |
|---|---|---|
| `enable` | 白名单功能总开关 | 群内申请指令、退群解绑、登录校验**全部停止**，谁都能进服 |
| `whitelist` | 是否强制校验 | 申请/查询仍可用，但进服**不拦人** |
| `maxNum` | 每个账号能绑几个游戏 ID | — |
| `adminBypass` | 管理员绑定是否受 `maxNum` 限制 | — |

> ⚠️ **最常见的误配**：把 `enable` 关了以为只是关掉「申请功能」，实际上白名单校验也一起停了。只想临时放行所有人，改 `whitelist` 而不是 `enable`。

---

## 3. 三层判定

玩家进服时的判定顺序：

```
① feature.bind.enable = false ?  → 放行（白名单整个不工作）
        ↓ 是 true
② feature.bind.whitelist = false ? → 放行（不拦人）
        ↓ 是 true
③ 查绑定表
        ├─ 已绑定        → 放行
        ├─ 未绑定        → 踢出（kickServer 文案）
        └─ 查询失败/超时 → 踢出（kickUnavailable 文案）
```

第 ③ 步是**故意设计成「查不到就不放人」**：宁可错踢已绑定玩家，也不给未绑定玩家留后门。这是安全默认值。

数据库抖动时可能误踢已绑定玩家。日志里会明确提示：

```
如需临时放行，把 feature.bind.whitelist 改成 false
```

改完执行 `/plumbot reload` 立即生效。

---

## 4. 上线前必改的三处文案

打开 `messages.yml`：

```yaml
# 给被拒玩家看的原因（显示在踢出界面上）
kickServer: "请加入服务器群:123456789申请白名单"    # ← 把 xxx 换成真实群号

# 群内通知：谁被踢了
kickPlatform: "%player_name%未在白名单内而被踢出服务器"

# 校验暂时不可用时的提示
kickUnavailable: "服务器暂时无法校验白名单（数据库繁忙或尚未就绪），请稍后重试；若持续失败请联系管理员。"
```

| 键 | 默认值 | 必须改吗 |
|---|---|---|
| `kickServer` | `请加入服务器群:xxx申请白名单` | **必须**——`xxx` 是占位符 |
| `kickPlatform` | 完整可用 | 可选 |
| `kickUnavailable` | 完整可用 | 可选 |

`kickServer` 里可以使用 `%groups%` 变量，代码会把该玩家所在互通群列表传进去：

```yaml
kickServer: "请加入服务器群 %groups% 申请白名单"
```

---

## 5. 绑定操作

### 5.1 玩家自助

```
/申请白名单 Steve
/查询白名单
/删除白名单 Steve
```

### 5.2 管理员代绑

在群里：

```
/申请白名单 user:12345678 Steve
/查询白名单 user:12345678
/查询白名单 id:Steve
```

在游戏内 / 控制台：

```
/plumbot bind add 12345678 Steve
/plumbot bind query user:12345678
/plumbot bind query Steve
/plumbot bind remove Steve
```

> `bind remove` 会**立即踢出**在线玩家。

### 5.3 `require_in_group`

```yaml
require_in_group: false
```

| 值 | 管理员代绑时 |
|---|---|
| `false`（默认） | 不检查对方账号在不在群里 |
| `true` | 要求账号在本群，否则拒绝并提示 `notInGroup` 文案 |

玩家自助申请**不受此项影响**（人在群里才能发指令）。

---

## 6. 名额上限

```yaml
maxNum: 1
```

- 每个 IM 账号最多绑定 N 个游戏 ID
- 超额提示：`你能申请的白名单数额已满: 1`
- `adminBypass: true` 时，**管理员**发起的绑定不受此限制

名额检查与写入在**同一个事务**里完成，不会出现并发申请导致超额。

---

## 7. 缓存与超时

这两个参数决定「登录校验有多快、有多稳」。

```yaml
login_cache_ttl_seconds: 300      # 缓存 5 分钟
login_lookup_timeout_ms: 500      # 单次查询最多等 500ms
```

| 参数 | 默认 | 允许范围 | 调大的效果 | 调小的效果 |
|---|---|---|---|---|
| `login_cache_ttl_seconds` | 300 | 1–3600 | 少查库、登录快；解绑后最多 5 分钟才生效 | 解绑立即生效，但每次登录都查库 |
| `login_lookup_timeout_ms` | 500 | 50–5000 | 慢库不易误踢；登录可能变慢 | 登录快；慢库容易误踢 |

**缓存过期后还有一层兜底**：最长复用 60 秒的陈旧结果，避免数据库短暂抖动把已绑定玩家锁在门外。

> 玩家抱怨「卡在登录界面」→ 先看 `login_lookup_timeout_ms`；玩家抱怨「解绑了还能进」→ 是缓存，等 5 分钟或重启。

---

## 8. 退群自动解绑

玩家退出互通群时，PlumBot 会自动解绑他**在这个群里**申请的白名单。

- 只解绑**来源是该群**的记录
- 在别的群申请的绑定不受影响
- 由 `feature.bind.enable` 控制，关了就不解绑

---

## 9. 跨服部署（Velocity）

Velocity 场景下白名单**统一在代理层校验**，后端子服不装 PlumBot。

```
        ┌─────────────────────────┐
        │  Velocity + PlumBot     │
        │  PreLoginEvent 拦截      │
        └───────────┬─────────────┘
                    │ 校验通过才放行
        ┌───────────┴───────────┐
        ▼                       ▼
   ┌─────────┐             ┌─────────┐
   │ 子服 A  │             │ 子服 B  │
   │ 不装插件 │             │ 不装插件 │
   └─────────┘             └─────────┘
```

**多代理 / 多服共享白名单**时用 MySQL：

```yaml
database:
    mode: "mysql"
    mysql:
        host: "10.0.0.10"
        port: 3306
        database: "plumbot"
        user: "plumbot"
        password: "***"
```

所有代理连同一个库，绑定数据实时一致。

> 注意：SQLite 只能单机共享。多个代理各用各的 `database.db` 会导致白名单不同步。

---

## 10. 排障

| 现象 | 首查 |
|---|---|
| 所有人都进不来 | `bind.whitelist` 是否为 `true` 且数据库连不上 |
| 已绑定玩家被踢 | 看 `logs/plumbot.log` 是否有 `LOGIN_LOOKUP_UNAVAILABLE`；调大 `login_lookup_timeout_ms` |
| 白名单完全没反应 | `bind.enable` 是不是被关了 |
| 申请提示「请正确输入命令」 | 玩家名不符合 3–16 位 / 字符规则 |
| 申请提示名额已满 | `maxNum` 太小，或该账号已绑满 |
| 删不掉别人的绑定 | 只能删自己绑的；用管理员指令 |
| 解绑后还能进 | 缓存未过期，等 `login_cache_ttl_seconds` 秒或重启 |
| 群里看不到踢人通知 | `feature.bind.enable` 关了；或该群不在 `groups` 里 |

---

## 11. 相关配置

| 键 | 见 |
|---|---|
| `feature.bind.*` | [config-reference.md](config-reference.md#featurebind) |
| `kickServer` / `kickPlatform` / `kickUnavailable` | [config-reference.md](config-reference.md#messagesyml) |
| 数据库 | [setup.md](setup.md#5-数据库) |
