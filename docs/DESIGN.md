# CalWidget 技术架构与开发方案

> 本文是 **CalWidget**（`cn.vectory.calwidget`）的工程设计与实施蓝图。
> 需求基线见 [`REQUIREMENTS.md`](./REQUIREMENTS.md)，环境与设备硬约束见 [`../AGENTS.md`](../AGENTS.md)。

---

## 1. 复盘：`caldesk` 新增 / 修改 / 同步不可用的根因与 `CalWidget` 重构方案

在设计 CalWidget 前，我们逐行排查了本机兄弟项目 `caldesk`（`~/home_projects/caldesk`）的源码，确认了导致「新增/修改难以正常使用、状态容易卡死、写入破坏远端数据」的 **6 个直接根因**。CalWidget 在协议层与数据层逐一从设计根上彻底重构：

| # | `caldesk` 中的真实问题（源码实证） | 对使用造成的影响 | `CalWidget` 的重构硬规约 |
|---|---|---|---|
| **1** | **更新忽略已存 `RemoteHref` 且破坏跨日历移动**<br>`CalDavClient.cs:170-175` 的 `PutEventAsync` 永远用 `UidToFilename(evt.Uid).ics` 拼接路径；改选所属日历时直接把旧 `ETag` 发往新日历 `PUT`，且不删旧日历原件。 | 其他客户端创建的事件若文件名不等于 `<uid>.ics`，编辑必报 **412** 或产生重复事件；把事件从一个日历移到另一个日历必报 412 且双日历残留。 | 同日历更新**严格使用事件记录的规范化 `remote_href`** 发 `PUT`；修改所属日历建模为显式 **`MOVE` 两阶段事务**：先对目标日历 `PUT If-None-Match: *`，确认 2xx 后再对源 `old_remote_href` 发 `DELETE If-Match: old_etag`（404/410 视为已清理）。 |
| **2** | **有损 iCalendar 序列化与缺失的字段/提醒**<br>`QuickAddViewModel.cs:364` 写入 Windows 非 IANA 时区 ID（如 `China Standard Time`）且缺 `VTIMEZONE`；`IcalMapper.BuildICalendar` 未写 `PRODID` 且**根本不写 `VALARM`**（`QuickAddViewModel.cs:384-388` 只改了全局默认提醒设置，未写入事件本身）；`EditInPlace` 写入 `DTEND` 时未清除原有 `DURATION`（违反 RFC 5545 §3.6.1）。 | 跨端（Radicale / 手机 / macOS）时区解析错误、提醒丢失；带 `DURATION` 的远端事件编辑回传后被严格服务端拒绝（400/403）；历史 CQ-001/CQ-004 还会销毁复杂 `RRULE` 与同资源 `RECURRENCE-ID`。 | 自研**行保留式（line-preserving）RFC 5545 `IcsDocument` 外科编辑引擎**：仅定点增删改受影响属性；写入 `DTEND` 时必移除 `DURATION`；一律使用标准 IANA `TZID`（如 `Asia/Shanghai`）并附带 `VTIMEZONE`（或 UTC `Z`）；完整读写 `VALARM`；每次修改更新 `DTSTAMP`、`LAST-MODIFIED` 并递增 `SEQUENCE`；未修改的 `X-*`、`ATTENDEE`、复杂 `RRULE` 与 `RECURRENCE-ID` 组件逐字原样保留。 |
| **3** | **死胡同式 `Conflict`/`Error` 状态机与零恢复 UI**<br>`SyncEngine.cs:518-532` 遇到 `412` 直接删除 `sync_operations` 并标记 `Conflict`，`CalDesk.App` 中只有一条状态计数文案而**无任何冲突解决界面**；`CREATE` 遇网络超时实际已写上服务器时，重试带 `If-None-Match: *` 也会吃 `412` 永久锁死。 | 一旦出现 412 或服务端拒收，事件从此处于死态，无法重试也无法恢复，用户只能在困惑中放弃操作。 | ① `CREATE` 遇 412 先 `GET` 目标 href：若远端 UID 一致且主体等价（上次超时已落盘），自动采纳远端 `ETag` 收敛为 `CLEAN`。<br>② `UPDATE`/`DELETE` 遇 412 先 `GET` 最新远端版本：若远端已 404/410（删除场景直接完成；编辑场景记为远端已删冲突）；若 200 先做**语义等价比对**，一致则自愈为 `CLEAN`，确实分叉才保存 `conflict_remote_ics` + `conflict_remote_etag` 置 `CONFLICT`，提供**一等冲突解决弹窗**（「保留本地覆盖远端」「采用远端覆盖本地」「另存为副本」）。<br>③ 瞬态错误保留队列指数退避；永久 4xx 保留可读错误并提供「编辑后重试 / 放弃本地修改还原远端」。 |
| **4** | **ETag 解析脆弱、PUT 无返回 ETag 留脏值、Href 未归一化**<br>`CalDavClient.cs:189` 直接 `new EntityTagHeaderValue(ifMatchEtag)`（弱/未加引号 ETag 抛 `FormatException`）；`PUT` 响应若不含 `ETag` 头（`204 No Content` 常见）则本地 `ETag` 维持 null/旧值；`SyncEngine.cs:307` 仅做原始字符串比对 `remote_href`。 | 未加引号 ETag 直接导致推送崩溃；无 ETag 响应使下一次编辑必然失败；URL 编码差异（`%40` vs `@`）引发重复条目。 | 宽容解析并规范化强/弱/无引号 ETag（保留精确比对 token 并按 HTTP 语法输出 `If-Match`）；若 `PUT` 返回 2xx 但缺少 ETag 或为弱 ETag，立即补发 `PROPFIND Depth:0 (getetag)`（再兜底 `GET`）取回权威 ETag 后落库；所有 `remote_href` 统一规范化为 decoded/canonical origin-relative 路径，按 `remote_href` 优先 + `(calendar_id, uid)` 兜底去重合并。 |
| **5** | **Pull 先于 Push 与触发丢失**<br>`SyncEngine.cs:41-71` 先 Pull 后 Push；`SyncRunner.cs:148` 在同步进行中遇到新触发直接 `return` 丢弃。 | 本地新建/修改在同步窗口内无法立即触发补传，状态在先拉后推中反复闪烁。 | `SyncCoordinator` 在同一临界区合并排队请求：同步中收到触发绝不丢弃，当前轮结束后自动补跑一轮；`SyncEngine` 固定**先 Push Outbox，再逐日历 Pull**（单日历错误隔离，互不连坐）。 |
| **6** | **本地写操作未同步更新 `icalendar_data`**<br>`EventService` 与 `QuickAddViewModel` 修改字段后 `ICalendarData` 为空或仍保留旧 ICS 原文。 | 推送前本地重复展开、提醒 `VALARM` 读取与二次编辑均基于过期或空 ICS 运作。 | 本地写入事务中**即时调用 `IcsEditor`** 生成/修补最新完整的 `icalendar_data` 随行落库，保证本地展示、提醒调度、二次编辑与待上传报文 100% 同源一致。 |

---

## 2. 技术栈与开发环境（对齐 `dshdroid`）

全部版本基线与 `~/home_projects/dshdroid/gradle/libs.versions.toml` 及 `dshdroid/app/build.gradle.kts` 保持一致（桌面挂件补充对齐 `miwidget`）：

| 维度 | 版本 / 约定 | 说明 |
|---|---|---|
| **Gradle Wrapper** | `9.8.2` + `foojay-resolver-convention 0.8.0` | 与 `dshdroid` 一致 |
| **AGP / Kotlin** | AGP `9.4.1` / Kotlin `2.4.21` | `gradle.properties` 钉死 `android.builtInKotlin=false` 与 `android.newDsl=false` |
| **JDK & Bytecode** | `jvmToolchain(21)` / `jvmTarget = JVM_17` | 编译器加 `-Xannotation-default-target=param-property`（KSP2 + Hilt 必需） |
| **Android SDK** | `compileSdk = 35`、`minSdk = 34`、`targetSdk = 34` | 面向 HyperOS 4（Android 14+），无旧版历史包袱 |
| **DI & 编译插件** | KSP `2.3.12`、Hilt `2.60.1`、`hilt-navigation-compose 1.2.0` | 与 `dshdroid` 相同 |
| **Compose & AndroidX** | Compose BOM `2025.12.00`、`material3`、`material-icons-extended`、`foundation`、`navigation-compose 2.8.5`、`activity-compose 1.9.3`、`lifecycle 2.8.7`、`core-ktx 1.15.0`、`appcompat 1.7.0`、`core-splashscreen 1.0.1` | 与 `dshdroid` 相同 |
| **桌面挂件** | 原生 `AppWidgetProvider` + `RemoteViews` + `RemoteViewsService`，不引入第三方库（0.6.7 移除 Jetpack Glance） | 见 §8：Glance 的列表在 HyperOS 上不渲染 |
| **网络 / 序列化 / 调度 / 存储** | `okhttp 4.12.0`、`kotlinx-coroutines 1.9.0`、`kotlinx-serialization-json 1.7.3`、`datastore-preferences 1.1.1`、`work-runtime-ktx 2.10.0`、`security-crypto 1.1.0` | 凭据放 `EncryptedSharedPreferences`，用户偏好放 DataStore |
| **SQLite 引擎策略** | 生产：`android.database.sqlite.SQLiteOpenHelper`；JVM 单测：`org.xerial:sqlite-jdbc:3.41.2.2` | 借鉴 `dshdroid` `LedgerSql` 抽象：同一套 SQL DDL/DAO 在真机与纯 JVM 单测跑真 SQLite |
| **测试库** | `junit 4.13.2`、`kotlinx-coroutines-test 1.9.0`、`mockwebserver 4.12.0`、`okhttp-tls 4.12.0`、`androidx-junit 1.3.0`、`espresso-core 3.7.0`、`androidx-test-runner 1.7.0` | `:core` 可 100% 离线模拟 Radicale 与真实 SQLite |
| **构建变体 & 签名** | `debug`（`.debug` 后缀，`x86_64`）；`release`（`isMinifyEnabled = true`、`isShrinkResources = true`、`arm64-v8a`、`zh`/`en` 资源过滤） | Release 使用 `~/.android/app-release-shared.keystore`（`alias=release`，凭据来自 `pass android/release-shared/*`），缺失凭据时 fail-loud |

---

## 3. 多模块与分层架构

```text
calwidget/
├─ build-logic/                 # Gradle 约定插件（calw-jvm-library：toolchain 21 / bytecode 17）
├─ core/                        # 纯 JVM Kotlin 模块（零 Android SDK 依赖，可独立单测）
│  ├─ model/                    # Account / CalendarMeta / CalendarEvent / EventOccurrence / OutboxOp / Defaults
│  ├─ ical/                     # 无损行保留 IcsDocument / IcsParser / IcsEditor / IcsFolder / ValarmCodec / RruleExpander
│  ├─ caldav/                   # OkHttp CalDavClient / DavXmlParser / DavRequestBodies / HrefNormalizer / EtagNormalizer / OriginGuard
│  ├─ storage/                  # SqlDatabase 抽象 / DDL Migrations / DAOs / Outbox 合并队列
│  ├─ sync/                     # SyncEngine / SyncCoordinator / EventMutationService / ConflictResolver
│  └─ domain/                   # CalendarProjection(按日投影/周行跨列排布/空间裁剪) / AgendaWindow / WidgetAgendaProjector / ReminderPlanner / QuickTimeInputParser
└─ app/                         # Android 应用壳（package: cn.vectory.calwidget）
   ├─ di/                       # Hilt 模块
   ├─ data/                     # AndroidSqlDatabase / CredentialStore / SettingsDataStore / InvalidationBus
   ├─ sync/                     # HourlySyncWorker (WorkManager 1h) / SyncManager
   ├─ reminder/                 # ReminderAlarmScheduler / ReminderReceiver / SnoozeReceiver / BootAndTimeReceiver
   ├─ lunar/                    # ChineseLunarFormatter (android.icu.util.ChineseCalendar)
   ├─ ui/                       # MainActivity / 月·周·列表三视图 / EventDetailSheet / QuickCreateSheet + 数字键盘 / FullEditor / ConflictSheet / Settings
   └─ widget/                   # AgendaWidgetProvider（Widget2x2/4x2Receiver）/ AgendaWidgetRenderer / AgendaListService / AgendaRow / WidgetQuickCreateActivity / WidgetEventDetailActivity / RerenderScheduler
```

依赖方向硬规则：`:app → :core`，`:core` **严禁**引入任何 `android.*` 或 `androidx.*` 类。

---

## 4. 本地 SQLite Schema 与事务设计

生产端（`AndroidSqlDatabase`，开启 `WAL` 与 `PRAGMA foreign_keys=ON`）与测试端（`JdbcSqlDatabase`）共享同一套 SQL DDL 与 `user_version` 迁移脚本。

### 4.1 核心表结构（v1）

```sql
CREATE TABLE accounts (
    id TEXT PRIMARY KEY,
    server_url TEXT NOT NULL,
    username TEXT NOT NULL,
    display_name TEXT,
    principal_url TEXT,
    home_set_url TEXT,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE calendars (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    remote_url TEXT NOT NULL UNIQUE,      -- 规范化远端集合 URL
    display_name TEXT NOT NULL,
    remote_color TEXT,                    -- #AARRGGBB 或 #RRGGBB
    local_color TEXT,                     -- 非空则覆盖 remote_color
    is_visible INTEGER NOT NULL DEFAULT 1,
    is_local_readonly INTEGER NOT NULL DEFAULT 0,
    remote_readonly INTEGER NOT NULL DEFAULT 0,
    supports_sync_token INTEGER NOT NULL DEFAULT 0,
    ctag TEXT,
    sync_token TEXT,
    sort_order INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL,
    FOREIGN KEY (account_id) REFERENCES accounts(id) ON DELETE CASCADE
);

CREATE TABLE events (
    id TEXT PRIMARY KEY,                  -- 本地 UUID
    calendar_id TEXT NOT NULL,
    uid TEXT NOT NULL,                    -- RFC 5545 UID
    remote_href TEXT,                     -- 规范化 origin-relative 路径，新建未上传时为 NULL
    etag TEXT,                            -- 规范化 ETag
    icalendar_data TEXT NOT NULL,         -- 完整 VCALENDAR 原文（本地写时同步更新）
    summary TEXT NOT NULL DEFAULT '',
    description TEXT,
    location TEXT,
    is_all_day INTEGER NOT NULL DEFAULT 0,
    start_epoch_ms INTEGER NOT NULL,      -- 定时=精确UTC毫秒；全天=本地00:00对应毫秒（仅用于快速索引）
    end_epoch_ms INTEGER NOT NULL,        -- exclusive end
    all_day_start_date TEXT,              -- 全天事件 YYYY-MM-DD（防时区漂移权威字段）
    all_day_end_date_excl TEXT,           -- 全天事件 exclusive end YYYY-MM-DD
    timezone_id TEXT,                     -- IANA TZID，floating/all-day 可为空
    is_floating INTEGER NOT NULL DEFAULT 0,
    rrule TEXT,                           -- 主规则规范串（仅展示与预设匹配参考，原文在 icalendar_data）
    recurrence_id TEXT,                   -- 若远端独立资源是 RECURRENCE-ID 例外，存其标识
    reminder_minutes INTEGER,             -- 主 VALARM 提前分钟数，NULL=不提醒
    sync_status TEXT NOT NULL DEFAULT 'CLEAN', -- CLEAN / NEW_LOCAL / MODIFIED_LOCAL / DELETED_LOCAL / CONFLICT / ERROR
    conflict_remote_ics TEXT,             -- CONFLICT 时保存的服务器最新 ICS
    conflict_remote_etag TEXT,            -- CONFLICT 时服务器最新 ETag
    conflict_remote_deleted INTEGER NOT NULL DEFAULT 0, -- 1=远端已被删除但本地改过
    last_error TEXT,
    deleted_at_ms INTEGER,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    FOREIGN KEY (calendar_id) REFERENCES calendars(id) ON DELETE CASCADE
);

CREATE TABLE sync_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    event_id TEXT NOT NULL UNIQUE,        -- 每条事件最多一条合并后的待推送操作
    op_kind TEXT NOT NULL,                -- CREATE / UPDATE / MOVE / DELETE
    target_calendar_id TEXT NOT NULL,     -- MOVE 的目标日历
    target_href TEXT,                     -- 预期写入路径（CREATE 在入队时即按 <cal>/<uid>.ics 确定，保障幂等重试）
    old_calendar_id TEXT,                 -- MOVE 原日历
    old_remote_href TEXT,                 -- MOVE 原资源路径（待 DELETE）
    old_etag TEXT,                        -- MOVE 原 ETag
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    next_attempt_at_ms INTEGER,
    created_at_ms INTEGER NOT NULL,
    FOREIGN KEY (event_id) REFERENCES events(id) ON DELETE CASCADE
);

CREATE TABLE fired_reminders (
    reminder_key TEXT PRIMARY KEY,        -- "<eventId>|<seriesDate 或 seriesStart>|<triggerMin 或 abs>"
    fired_at_ms INTEGER NOT NULL
);

CREATE INDEX idx_events_range ON events(calendar_id, start_epoch_ms, end_epoch_ms);
CREATE INDEX idx_events_recurring ON events(calendar_id, start_epoch_ms) WHERE rrule IS NOT NULL;
CREATE INDEX idx_events_href ON events(remote_href);
CREATE INDEX idx_events_uid ON events(calendar_id, uid);
CREATE INDEX idx_outbox_due ON sync_outbox(next_attempt_at_ms, created_at_ms);
CREATE UNIQUE INDEX uniq_events_cal_href ON events(calendar_id, remote_href) WHERE remote_href IS NOT NULL;
```

### 4.2 Outbox 合并状态机（同一事件未推送期间的连续操作）

| 已有 Pending Op | 新本地操作 | 合并后结果 |
|---|---|---|
| 无 | `CREATE` | 插入 `CREATE`（预先固定 `target_href = <calPath>/<uid>.ics`） |
| `CREATE` | `UPDATE`（含改日历） | 保持 **`CREATE`**，更新 `target_calendar_id` 与新 `target_href` |
| `CREATE` | `DELETE` | 删除 `sync_outbox` 记录并物理删除 `events` 行（从未上云） |
| 无 | `UPDATE`（同日历） | 插入 `UPDATE` |
| 无 | `UPDATE`（跨日历） | 插入 `MOVE`，记录 `old_calendar_id / old_remote_href / old_etag` 与新 `target_calendar_id / target_href` |
| `UPDATE` | `UPDATE`（同日历） | 保持 `UPDATE`，清零重试退避计时 |
| `UPDATE` | `UPDATE`（换新日历） | 升级为 **`MOVE`**（保留最初远端的 `old_*` 以便清理旧日历） |
| `MOVE` | `UPDATE`（再换日历或改字段） | 保持 **`MOVE`**，若换回原 `old_calendar_id` 则退化回 `UPDATE` 并恢复 `remote_href = old_remote_href`；否则更新 `target_*` 且保留原始 `old_*` |
| `UPDATE` / `MOVE` | `DELETE` | 转为 **`DELETE`**（若为 `MOVE`，删除对象是仍在服务器上的 `old_remote_href` 与 `old_etag`！） |

---

## 5. 无损 RFC 5545 解析、编辑与重复展开引擎

所有逻辑位于 `core/ical/`，纯 Kotlin 实现，不依赖外部 iCalendar DOM 库：

1. **行展开与折行（RFC 5545 §3.1）**：
   - 解析时按 `\r\n[ \t]` / `\n[ \t]` 无损展开续行；保留未知属性行、未知参数与完整组件树。
   - 序列化时使用 `\r\n`，每行严格按 **UTF-8 75 字节（octets）上限**折行，避免截断多字节中文字符。
2. **行保留式外科编辑（`IcsEditor`）**：
   - 新建：生成规范 `VCALENDAR`（`VERSION:2.0`、`PRODID:-//CalWidget//Android Calendar//ZH`、若使用带 `TZID` 的时间则嵌入标准 `VTIMEZONE`、主 `VEVENT` 含 `UID`、`DTSTAMP`、`CREATED`、`LAST-MODIFIED`、`SEQUENCE:0`、`DTSTART`、`DTEND`、`SUMMARY`、可选 `LOCATION`/`DESCRIPTION`/`RRULE`/`VALARM`）。
   - 编辑：定位目标 `VEVENT`（按 `UID` 且非 `RECURRENCE-ID` 优先），只修改用户变更了的属性行；
     - 写入 `DTEND` 时**必须删除同 VEVENT 内原有 `DURATION` 行**；
     - 时间类型（全天 `VALUE=DATE` ↔ 带时间 `TZID=` / `Z`）变更时整体替换 `DTSTART`/`DTEND` 参数；
     - `RRULE` 仅当用户显式改动了重复规则时才重写或删除；处于「自定义（保留原规则）」态时原封不动保留原 `RRULE`；
     - `VALARM` 仅更新/增删本应用管理的显示提醒块（`ACTION:DISPLAY`），不破坏邮件或其他扩展 `VALARM`；
     - 递增 `SEQUENCE`，刷新 `DTSTAMP` 与 `LAST-MODIFIED`。
   - 删除单次重复实例：向主 `VEVENT` 追加规范化的 `EXDATE`（Value 类型与 `DTSTART` 一致）。
3. **三层时区解析（`TimezoneResolver`）**：
   - ① `VALUE=DATE` → 民用日期 `LocalDate`；
   - ② `Z` 后缀 → UTC `Instant`；
   - ③ 浮动时间（无 `Z` 无 `TZID`）→ 按当前设备时区 `ZoneId.systemDefault()` 墙上时间解释；
   - ④ `TZID` → 按「系统 `ZoneId` → 剥离 `/domain/build/` 前缀 → 资源内嵌 `VTIMEZONE` 固定偏移兜底」三级查找（兼容常见 Windows/Legacy ID 映射如 `China Standard Time` → `Asia/Shanghai`）。
4. **重复规则展开器（`RruleExpander`）**：
   - 支持 RFC 5545 全部常用频率（`YEARLY` / `MONTHLY` / `WEEKLY` / `DAILY` / `HOURLY` / `MINUTELY` 等）与 `INTERVAL`、`COUNT`、`UNTIL`（正确处理 `DATE` 与 `DATE-TIME` 类型匹配，避免丢失最后一次）、`BYDAY`（含第 N 个星期几如 `1MO` / `-1FR`）、`BYMONTHDAY`、`BYMONTH`、`BYYEARDAY`、`BYSETPOS`、`WKST`；
   - 支持合并同 UID 组的 `RDATE`、`EXDATE` 以及同资源或分离资源的 `RECURRENCE-ID` 例外覆盖（以 `RecurrenceId` 替换同原起始时刻的 master 实例，确保视图不重复显示）；
   - 单 UID 展开默认每个「周期起点存在」的周期最多 `100_000` 个，跳时推进按一次跳跃单独限幅，并有 CPU 超时保护；带窗口的有限 `COUNT` 查询可临时放宽总周期预算，仅 `BYDAY` 过滤的规则放宽连续空周期上限。两者都只用于避免畸形规则卡死，不改变正常规则的实例集合。

---

## 6. CalDAV 客户端与双向同步引擎

### 6.1 安全 HTTP 与协议适配（`CalDavClient`）
- 基于 OkHttp 4.12.0，关闭自动重定向（`followRedirects(false)`），手动实现同源重定向守卫（参照 `caldesk` 与 `miscreen` 安全策略）：
  - 严禁跨源（`scheme + host + port` 必须同源）与 HTTPS → HTTP 降级；
  - `PROPFIND`/`REPORT` 在 301/302/303/307/308 时保留原 HTTP 方法与请求体；
  - `PUT`/`DELETE` 仅允许跟随 307/308 同源重定向；
  - Basic Auth 凭据绝不发往非同源主机。
- **ETag 与 Href 规范化**：
  - `EtagNormalizer`：统一解析 `"abc"`、`W/"abc"` 与无引号 `abc`，在发 `If-Match` 时按 HTTP 规范带引号；
  - `HrefNormalizer`：把服务器返回的相对路径、未编码中文或绝对同源 URL 统一转为规范化的 origin-relative 路径。

### 6.2 同步主流程（`SyncCoordinator` + `SyncEngine`）

`SyncCoordinator` 在同一临界区排队、合并强制拉取和重置标志、提交空闲状态，并以排他锁保护整轮同步及账户更换。它通过 `StateFlow` 发布空闲、同步中和重置中。调用 `syncNow` 可等待自己所加入轮次的报告。账户更换或清除会使旧账户轮次失效并清空诊断。

`AppGraph` 在每轮内依序写入尝试时间、成功时间、结果、来源和结构化问题。一次 DataStore 编辑同时维护旧版摘要。问题按阶段、原因、级别、可重试性和 HTTP 状态合并，至多保存 5 组。鉴权、证书及冲突使用独立分类。前台恢复依据成功时间（15 分钟）、瞬时失败时间（60 秒）和进程内单调时钟节流，需要用户处理的失败不自动重试（仅剩冲突时按 15 分钟例行刷新），待处理重置只受 3 秒防抖。Worker 仅对可重试结果退避。

重置先持久化 `reset_pending` 并清理旧失败摘要，再以 SQLite 单事务清空账户的 `ctag` 和 `sync_token`。联网后按原顺序处理到期 outbox，再强制拉取。重置轮次实际执行后，无论结果如何都原子更新诊断并删除重置标记：游标已清空，之后任何一轮同步都会按需全量拉取，冲突等事件级问题不应让每次同步重复重置。轮次因离线或进程退出而未执行时标记保留，续跑仍按重置处理。事件、ETag、outbox（含 MOVE 中间态）、墓碑、冲突及本地日历设置不受清游标操作影响。

单轮 `SyncEngine.sync()` 固定按以下顺序执行：

1. **阶段 A：日历集合元信息刷新与自动发现**
   - 向导与同步共用发现实现，包括两级 well-known、同源落地 URL 和 Depth 1 / Depth 0 兜底。401 / 407 停止探测；路径失败但兜底成功时本轮无需记录问题。
   - 发现时仅更新远端名称、颜色及已知的远端权限。UNKNOWN 保留已有权限，新日历暂按只读处理。游标由拉取阶段提交。
   - 发现耗尽后，若各已有目标均已实际拉取或验证未变且上传无异常，则路径受限仅作提示；已无有效目标时报告「未发现可同步日历」。
2. **阶段 B：先 Push（处理 `sync_outbox` 到期队列）**
   - **`CREATE`**：对 `op.target_href` 发 `PUT` + `If-None-Match: *`。
     - 若返回 **2xx**：取得 ETag（响应头缺失则立即 `PROPFIND Depth:0 getetag`，再兜底 `GET`），更新为 `CLEAN` 并删除 outbox。
     - 若返回 **412**：`GET` 该 `target_href`；若存在且 `UID` 相同（上次超时成功写入），直接采纳远端 ETag 收敛为 `CLEAN`；否则转为真冲突进入冲突记录。
   - **`UPDATE`**：使用 `evt.remote_href`（为空才退回 `<cal>/<uid>.ics`）发 `PUT` + `If-Match`（若远端从未给过 ETag 则先查一次 ETag）。
     - 返回 **2xx**：补查/记录新 ETag，仅当本行 `updated_at_ms` 在 PUT 期间未被用户再次改动时才置 `CLEAN` 并删 outbox（复刻并固化 `caldesk` CQ-003 并发编辑防覆盖护栏）。
     - 返回 **412**：执行「412 自愈与分叉判定」（拉取最新远端 ICS，若语义一致则自动收敛 `CLEAN`，确实不同或远端 404 则保存 `conflict_remote_*` 并置 `CONFLICT`，清除该 outbox 以停止无效重试）。
   - **`MOVE`（跨日历移动）**：
     - Step 1：向目标日历 `op.target_href` 发 `PUT` + `If-None-Match: *`；
     - Step 2：确认目标 2xx 并取回新 ETag 后，向原 `op.old_remote_href` 发 `DELETE`（带 `If-Match: old_etag`，若返回 404/410 视为已清理）；
     - 若 Step 1 成功但 Step 2 因网络失败，本地事务把该事件主键切换为目标位置，并将 outbox 原子降级为一条仅清理 `old_remote_href` 的补偿清理任务，避免下次重试重复 `PUT` 到目标。拉取时按源、目标所属日历保护对应 href，防止重新导入待删的源资源。
   - **`DELETE`**：对 `remote_href` 发 `DELETE`（带 `If-Match` 若有 ETag；404/410 视为已删除成功），成功后物理删除本地行（级联删除 outbox）；若 412 则 `GET` 远端版本让用户在冲突面板决定「强制删除远端」或「放弃删除并恢复本地事件」。
   - **错误处理**：网络/超时/429/5xx 使用指数退避（30s → 2m → 5m → 15m）保留队列；鉴权或证书错误保留本地操作等待处理；永久资源错误标记 `ERROR`。队列错误使用固定文案，避免把服务器返回和异常原文写入数据或展示。
3. **阶段 C：后 Pull（逐日历独立隔离）**
   - 对每个日历：先通过 `ctag` 快速比对（支持且 `ctag` 未变且本地无强制全量标志时可跳过 `REPORT`，但当本地事件数异常或用户触发「重置同步状态」时强制跳过 `ctag` 短路）；
   - 优先使用 `REPORT sync-collection`：
     - 携带 `sync-token` 增量拉取；若服务器返回 `403`/`409`/`412(valid-sync-token)`，清零 token 并在本轮立即执行空 token 全量拉取；
     - 对空 token 全量结果执行成员对账（仅清扫 `CLEAN` 且已知 `remote_href` 但本次未出现且未解析失败的本地行）；
     - 若 `sync-collection` 条目缺失 `calendar-data`，逐条 `GET` 补全后再推进 `sync-token`。
   - 若服务器不支持 `sync-collection`（405/501），回退到宽窗口 `REPORT calendar-query`（如过去 180 天 ~ 未来 365 天）。
   - 本本地正处于 `NEW_LOCAL / MODIFIED_LOCAL / DELETED_LOCAL / CONFLICT` 的事件在 Pull 阶段严格受保护，绝不静默覆盖（仅在本地脏数据且远端 ETag 变化时升级标记 `CONFLICT`）。

---

## 7. UI 与交互技术规格

### 7.1 Material 3 设计体系与三视图排布
- **全局 M3 视觉系统**：冷灰蓝多级 Surface 色阶（浅色 `#F6F8FC` 画布 + `#FFFFFF` 分组圆角卡片，深色 `#0F131A` + `#151A24`）、`CalSectionCard`（18dp 圆角 + 0.5dp 描边）、等宽数字排版（`fontFeatureSettings = "tnum"`）、Edge-to-Edge 状态栏/导航栏适配，以及可选 Android 14+ 动态取色（`AppSettings.dynamicColor`）。顶栏与行级动作统一使用图标按钮，表单主提交与对话确认保持文字按钮。
- **字阶与颜色体系**：正文界面只用 `CalWidgetTypography`（M3 15 档）；日历网格与快捷创建的紧凑字阶集中在 `CalTypography`（`ui/theme/CalTypography.kt`），按用途命名、全部启用等宽数字 `tnum`：9sp 内联农历（`lunarInline`）、10sp 月视图色块 / 「+N」/ 小月历日号（`chipMonth` / `chipOverflow` / `miniMonthDay`）、11sp 周数（`weekNumber`）、12sp 周视图色块 / 日期头星期名 / 小月历标题、14sp 日号（`dayNumber` / `weekHeaderNumber`）、快捷创建的 28sp / 18sp 等宽时间字段（`timeField` / `timeFieldSmall`）、22sp 拨盘数字、18sp 抽屉标题、14sp 顶栏动作文字；视图里不再各自定义 `TextStyle`。颜色只有两套 `ColorScheme`（浅 / 深完整定义）加 `CalWidgetColors` 的四个语义色（按 `LocalCalDarkTheme` 分支）与挂件的 day / night 色对，主题目录之外唯一的硬编码色是色块深字 `INK`。对比度实测（WCAG）：正文 16.2 / 15.4、次要文字 7.1 / 8.9、周末色 4.8 / 8.2、主色文字 4.2 / 10.7（浅 / 深）；相邻月日期弱化到约 4.7 / 4.3 以上；实心色块文字按「白字 ≥ 3.0 用白字、否则深字」取色——这是为观感做的取舍：中等饱和度的橙红 / 绿色白字为 3.4–3.7，满足大字阈值而非正文的 4.5，若要提高可读性可把阈值提到 4.5（更多色块会换成深字）。
- **顶栏**：`CalendarTopBar` 测量实际标题、副标题与状态标签宽度，以完整标签、短标签、图标顺序适配。图标态仍挤压标题时，把操作放在下一行右侧。视图与同步共享等高的无底色图标按钮 `StatusCapsule`（48dp 最小点击区，`clip(RoundedCornerShape(50))` 让按下反馈呈胶囊形而不是点击区的矩形；14sp Medium / 20sp 行高、16dp 图标、8dp 水平内边距和 4dp 内部间距，视图按钮只有 20dp 图标；同步出问题时图标与文字用 `error` 色，其余用 `onSurfaceVariant`）。视图按钮显示**下一个**视图的图标（`CalendarViewMode.nextIcon()`：周 → 列表 → 月），不标注当前模式（当前视图从内容一眼可辨），点击调用 `CalendarViewModel.cycleMode()` 按 `CalendarViewMode.next` 循环（月 → 周 → 列表 → 月），无障碍描述「切换到X视图」（`switchDescription()`）。标题由 `topBarTitle(mode, anchorDate)` 给出：月、列表为锚点日期的 `YYYY年M月`，周为锚点（周首日）+3 天的 `YYYY年M月` + `第W周`。状态点击由账户、冲突与同步结果决定。
- **回到今天按钮**：圆面为 44dp，与主「+」按钮间隔 12dp，淡入淡出及缩放使用居中的 76dp 动画层。显隐只看**今天是否在可视范围内**：`shouldShowReturnToToday(visibleRange, today)` 加 `CalendarUiState.canPageTo(today)`；月视图传当前月网格（`monthGridRange`）、周视图传当前周七天、列表传列表回报的可见日期范围（首次回报前按阅读目标算）。今天在屏幕里就不显示，与选中的是哪一天无关。点击时现取今天（`CalendarViewModel.today()`），目标日期由发起它的那个 Pager 实例自己持有（`remember`，不跨界面重建保留）。
  - 月 Pager 沿用既有落页机制：静止在今天所在月时直接选中今天；已有滚动恰好对齐在今天所在月时记下目标交给这次滚动的落页；跨页以 260ms 滑动，Pager 只负责滑动，选中今天与锚点、数据窗口都由落页回调写入。`ApplyPagerJump`（`PagerJump.kt`）把这三个分支提取为月、周共用的实现：静止且已对齐在目标页时若有滚动在进行就把目标记为 landing，否则直接回调 `onSamePage`；跨页动画正常结束时由跳转协程直接上报落页并消费目标，被手势接管（`DragInteraction.Start` 清空 landing）则按普通翻页处理；滑动没能开始或被取消（Pager 被替换）即丢弃目标。落页规则 `settledOn(pageStart, today, landing)`：月——落页正是目标页且网格内有目标日期则选中它，否则保留仍在新网格内的选中日，否则选中新月首日；周——有效 landing 优先，否则保留仍在本周的选中日，否则选中今天，否则周首日；列表没有翻页。周 Pager 另以 `isScrollInProgress` 的落稳监听上报每次滚动结束。`PagerIdentity(mode, weekStart, generation)` 与 `pagerGeneration` 的回调校验不变，切换视图或改周首日后旧 Pager 迟到的回调一律丢弃。
- **视图切换锚点**：`CalendarUiState.switchedTo(mode)` 在同一次状态更新里写入 `mode` 与 `anchorDate = pageStartFor(mode, selectedDate, weekStart)`（月视图取选中日所在月 1 日，周视图取所在周首日，列表取选中日本身）并加一 `pagerGeneration`；选中日超出目标视图的可定位范围时夹到范围内最近的日期——月视图夹到可翻页月份的网格内（`pageableRange`：可翻页月份 2024-01…2063-12 的全部网格，末页网格能显示到 2064-01），周视图与列表共用同一日期范围（`WeekPaging`，首页可能早至 2023-12-31，末页到 2064-01-30）。切到列表时 `withAgendaWindow(target)` 以选中日为中心重建加载窗口并把它记为定位目标。冷启动的初始月视图（`initialCalendarState`）走同一规则，设置首次到达时若用户尚未操作且状态仍是冷启动原样（`isInitial`）则按真实周首日重建并开启新的一代 Pager（`withSettings`）；修改周首日后若选中日不在按新周首日重排的当前页内，则以选中日重新定位（`withWeekStart`，列表只换代次不改日期）。Pager 以 `key(mode, weekStart, pagerGeneration)` 重建并把 `initialPage` 设为锚点所在页；`rememberSaveable` 恢复的是离开前保存的页码，若与锚点页不一致则在首次组合时判定一次并在首次测量前按锚点校正（`requestScrollToPage`），翻页中途的偏移不恢复。外部跳转 `openDateIn(mode, date)` 切到目标视图并定位到该日期（周视图小月历的整格入口）。
- **数据窗口与相邻页预加载（`CalendarViewModel.reloadFor`）**：加载窗口随视图与锚点变化——月视图为 `[锚点月 1 日 − 1 月 − 7 天, 锚点月 1 日 + 2 月 + 6 天]`（覆盖上一月、当月、下一月及网格溢出格），周视图为 `[锚点 − 14 天, 锚点 + 21 天]`（快速连滑也有数据），列表为当前 `AgendaWindow`。Pager 预组合的相邻页因此在滑入时已带数据，不再先出现空框架。
- **日期投影与色块排布（`:core`，`CalendarProjection.kt`）**：`coveredDays(occurrence, zone)` 按设备时区给出实例覆盖的本地日期（全天以权威日期字段为准，恰好零点结束不进入次日）；`dayEntries(items, window, zone)` 让跨日事件在每个覆盖日各出现一条并以 `(day, InstanceKey(eventId, seriesStart ?: start, seriesDate))` 去重，组内按 `DAY_ENTRY_ORDER`（全天置顶 → 最终显示开始时间 → 同起点跨度长优先 → 稳定实例键）排序；`weekBlocks(entries, weekStart, zone)` 把一周内的日程排成 `WeekBlock`——同一实例的连续日合并为一段（`firstCol / endColExclusive` 给出覆盖的列），按 `DAY_ENTRY_ORDER` 输出放置顺序，并以 `continuesBefore / continuesAfter` 标记跨周分段；`fitWeekBlocks(blocks, heights, maxChipArea, gap, overflowHeight)` **逐列紧贴堆叠**：每个色块放在它覆盖的各列当前堆叠底部的最大值处（同一列的色块之间只有 `gap`，不做时间对齐），放不下时从该列下一个色块起整块隐藏并按列计数；先不预留地放一遍，有列溢出时再只给这些列为「+N」预留高度重放一遍（最后一个色块给「+N」让位，全部放得下时不牺牲色块）；`visibleAndHidden(total, capacity)` 为等高格子计算「+N」。全部为纯函数并有 JVM 单测（`CalendarProjectionTest`）。
- **月视图（`MonthView.kt`）**：每页一个 `MonthGrid`（4–6 周），**严格一屏、不滚动**：可用高度 = 页面高度 − 星期表头 24dp − 悬浮按钮留白 72dp。`equalRowHeights`（`:core`）把可用高度**平均**分给各周行（与该周日程多少无关，之和恰为可用高度）。色块与周视图同高（共用 `CalendarChipHeight` = 20dp，文字 `CalTypography.chipMonth` 10sp/13sp 单行省略，无需预测量），列内左右各留 2dp。`fitWeekBlocks` 按**逐列紧贴堆叠**排布：每个色块放在它覆盖的各列当前堆叠底部的最大值处（不做时间对齐，同一列的事件之间只有 2dp 间距）；放不下时从该列下一个色块起隐藏并为「+N」预留位置（先不预留试放一遍，全部放得下就不牺牲色块）。每行是自定义 `Layout`（`MonthWeekRow`）：七个日期格点击区在最底层（`selectable`，点空白处 = 选中并新建），其上是选中日的整格高亮 `SelectedCellHighlight`（直角、与网格格完全对齐：`primary` 描边包住整格、透明度用 `rememberInfiniteTransition` 缓慢呼吸，`primary` 12% 淡底从日期带下缘起铺（`drawBehind`），日期带本身不填充；只画图、不消费点击，不在本周时以零尺寸占位以保持子项顺序），再往上周数、日期带（日号 `CalTypography.dayNumber` + 内联农历 `CalTypography.lunarInline`；相邻月的日号 / 农历以 `onSurface` 62% / `onSurfaceVariant` 80% 弱化，浅色下约 4.7 : 1 / 4.3 : 1，仍明显淡于本月），最上层按像素位置放置色块与「+N」；网格线用 `drawBehind` 画在色块下方，跨列处没有断线，行内容裁到行高内（`clipToBounds`）。星期表头粘在页顶，末尾空白由 `weight(1f)` 吸收像素取整。色块文案 `monthChipText(block)`：**名称优先**——只显示标题（不带时间，全天与定时相同），跨周延续段以「续·」开头；标题在列宽内单行省略，名称长短不影响色块高度。无障碍描述由 `chipDescription` 给出日期、时间、标题与日历名。
- **周视图（`WeekView.kt`）**：`WeekPager` 以 `WeekPaging.of(weekStart)` 按周翻页；`WeekView` 为两列四行等高网格（0.5dp 分割线），每格 `WeekDayCell` 以 `visibleAndHidden(条目数, floor((格高 − 日期头 + 间距) / (色块高 + 间距)))` 决定显示的通栏单行色块（12sp/16sp，高 20dp）与「+N」，点「+N」经 `openDateIn(LIST, date)` 进入列表。末格 `MiniMonth` **占满整格**（不为右下角悬浮按钮让位，按钮浮在其上），与顶栏同月（本周周四），日期目标列宽不足 20dp 时整格作为「打开本月」入口，否则逐日可点并经 `onJump` 翻到该周。
- **列表视图（`AgendaList.kt`）**：`agendaGroups` 按日分组，组头 `AgendaHeading` 只写「M月D日 · 周X」+ 农历，不加「今天 / 昨天 / 明天」等文字标注——今天的组头用主色文字加 `primary` 10% 底条区分；`agendaItems` 组装组头、行、定位提示（目标日没有日程时的一行「当日暂无日程」，整个窗口为空且没有目标时才是空态）与两端「查看更早 / 更晚」入口，条目带稳定键。加载窗口 `AgendaWindow`（`:core`）：首窗 `[目标 − 14, 目标 + 15]`，向一侧扩展 28 天、总长不超过 85 天（超出从远端裁掉）。定位（`AgendaJumpRequest`）：进入列表静默落位，主动「今」记住出发时实际可见的日期范围、窗口和方向。准备期间保留出发页，实载窗口匹配且数据版本有效时直接复用，否则查询目标窗口。提交前核对请求身份、Pager 代次、数据版本和可见日历，再一次发布阅读日期、目标、实载窗口与条目。同一个清单图层以 `min(视口高度 × 0.12, 48dp)` 为位移上限，先以 100 ms 淡出并移出，完全透明时按目标日期组头或提示的稳定键定位，待目标与视口相交，再以 180 ms 从对应一侧滑入并恢复不透明。方向未知时只淡变，系统关闭动画时直接按键定位。纵向拖动超过触摸阈值时接管清单；提交前仍在原页，提交后在目标页。定位期间暂缓自动扩窗、手动扩窗与阅读日期回报，按请求身份清理后从实际视口重新回报。滚到距首尾 5 项以内时经 `extendAgenda` 扩展并重新加载；加载完成时 `agendaProbed` 核对新增区间，没有日程则标记该方向已探明（`agendaStartReached / agendaEndReached`），停止自动扩展。可见首日经 `onAgendaVisibleDay` 回报为选中日（定位完成前不回报），FAB 与视图切换以它为准。前插依赖 LazyColumn 按键保持位置。
- **实心色块样式（`CompactEventBlock.kt`）**：日历色先与页面底色合成（`solidBlockColor`），文字色 `contrastingTextColor` 在白字对比度 ≥ 3.0 时用白字，更浅的底色才换成深墨字。`CompactEventBlock` / `OverflowBlock` 由调用方传入文字样式（周视图 `CalTypography.chipWeek` 12sp/16sp、月视图 `CalTypography.chipMonth` 10sp/13sp、「+N」`chipOverflow` 10sp/13sp），高度统一为 `CalendarChipHeight`（20dp），单行省略。列表行沿用 `CalSectionCard`（色条 + 标题 + 时间段 + 日历名 + `EventSyncBadge`）。
- **农历文本**：`Lunar` 基于 Android 内置 `android.icu.util.ChineseCalendar`（`API 24+` 原生可用，无需第三方农历库或年份查表），`LunarLabels` 置于 `:core` 负责可单测文本规则：
  - `dayLabel`：月、周视图日期旁的内联农历，各月「初一」显示农历月名（如 `腊月`、`闰二月`），其余日期显示农历日名（`初二`…`三十`）；
  - `monthDayLabel`：列表日期组头展示完整农历月日（如 `十月二十`、`冬月初一`、`闰二月初三`）；
  - 三种视图都受设置项「显示农历」控制。

### 7.2 快捷创建（Calvetica 风格内嵌拨盘）与完整编辑
- **载体与会话**：主日历在 Scaffold 同级展示 `QuickCreateSheet`，挂件 Activity 复用同一 `ModalBottomSheet`。导航深链由日历宿主消费。宿主持有会话键和独立 `ViewModelStore`，草稿标量写入 `SavedStateHandle`，关闭或切换完整模式时清理。保存进行中不允许关闭或重入。抽屉状态按 `LocalView`（Activity 实例的 ComposeView）换存储槽：配置变化后以全新的隐藏状态重新展开，避免 `rememberSaveable` 恢复成「已展开」而新实例锚点未建立、抽屉停在屏幕外；窗口高度首帧为 0 时按竖屏常规布局处理，不先排一次紧凑布局再切回。
- **工作区**：第一行是带边框的标题输入框（`TitleField(outlined = true)`；外框内距 2dp，文字距边框左缘 18dp——M3 字符串版 `TextField` 自带 16dp 内容内距且此版本不可配置，外框内距再大文字就明显偏右）；第二行时间行（`TimeRow(withToggle = false)`）左侧 `TimePreview` 是「开始 → 结束」两个可点的 `TimeField`（文字取解析器的 `maskText` 定宽掩码，未输入的数位与其冒号用 `AnnotatedString` 弱化；完全未输入 `--:--` 时无障碍描述仍为「待补全」），中间是一枚细线箭头图标 `Icons.AutoMirrored.Outlined.ArrowRightAlt`（22dp、辅助色，testTag「时间箭头」；不用文字「→」，在等宽时间字之间显得突兀）（拨盘正在编辑的字段以主色和浅底标出；`FlowRow` 各项垂直居中，行宽不足时把结束时间换到下一行而不是裁掉），右端 `trailing` 槽放日历下拉 `CalendarDropdown`——`TimeRow` 用 `BoxWithConstraints` 限制它最多占行宽 45%、名称单行省略，保证时间字段始终有可见宽度；「开始 / 全天 / 提醒」在定时且拨盘展开时是与拨盘按键同高（48dp）、同间距（6dp）、同圆角（14dp）、同 `surfaceContainer` 底色的左列设置块（`KeypadWorkspace`，左列 38% 与拨盘前三行逐行对齐；带说明文字的菜单 `QuickMenu(alignEnd = true)` 让说明占满剩余宽度、取值与箭头贴右缘，同列各块的箭头因此对齐，紧凑横屏布局的左列同样如此），出错信息接在左列第四格；全天、标题输入中改为同顺序的通栏流式选项 `FlowSettings`（开始胶囊行；全天时再有时长胶囊行；竖屏末尾放一枚「全天」开关行；「提醒」菜单随其后），紧凑横屏布局的开关仍在时间行右端。回到拨盘态时正文滚回顶部。三种工作区只复用一组控件。
- **数字键盘输入解析器（`QuickTimeInputParser`，纯 `:core` 可单测）与起止时间状态（`QuickCreateUiState.withKeypadInput`）**：
  - 不带时间的入口（FAB、日期格空白处、未传时间的挂件）初始状态为 `QuickCreateUiState.blank`：开始、结束都是空编辑态（`--:--`），由用户输入；`quickCreateStart` 只在带时间时取传入时间，否则取当日零点作占位（不再预填下一个半点）。开始、结束各有一个解析器（`timeParser` / `endParser`），`editingEnd` 指出拨盘当前编辑的字段（`activeParser`）。解析器维护缓冲区 `digits: String`（最多 4 位）与是否正在编辑态；`displayText` 是键入内容（`1`、`12`、`12:4`、`12:45`），`maskText` 是控件用的定宽掩码——缓冲右侧补「-」到 4 位再插入冒号（`1-:--`、`12:--`、`12:4-`），宽度始终与 `HH:mm` 相同，逐位输入时控件不撑开：
    - 初始展示已有预填时间（如 `14:30`）；首次按下数字键即替换预填时间并开始新录入。解析器规则：非编辑态（未录入）时退格保留预填时间——适用于带时间入口的开始字段与完整编辑器的拨盘；快捷创建在结束时间上的退格不走这条，见下文 `withKeypadBackspace`；
    - 首键为 `0..2` 时按位录入，为 `3..9` 时自动补前导零；若第 1 位为 `2` 则第 2 位仅允许 `0..3`；第 3 位仅允许 `0..5`；第 4 位允许 `0..9`（无效按键忽略，确保永远合法）；
    - 开始时间输满 4 位解析成 `LocalTime` 后，结束时间按 `defaultDuration` 重新预填、`editingEnd` 置真（焦点跳到结束时间）；用户亲手输过结束时间（其缓冲非空）时不覆盖。退格经拨盘的 `onBackspace` 单独通知、走 `withKeypadBackspace()`：结束时间缓冲非空时删它的末位，已空（自动预填或已删空）时**直接清空开始时间**（开始 / 结束解析器都置为空编辑态，`editingEnd = false`）。按键类型显式传递，被解析器忽略的数字（非法数字、缓冲已满）不改变任何状态——若用「解析器状态未变」推断退格，输入 `29` 这样的非法小时会把刚录好的起止时间清掉。快捷创建的拨盘 `showClear = false`（没有「清空」键，这是唯一的清空方式）；完整编辑器的拨盘一次只编辑一个时间，保留「清空」用于恢复原值。开始时间被删成不完整（1–3 位）而结束时间只是自动预填时，结束时间清空为编辑态（缓冲为空，`confirm()` 判为待补全、界面显示「待补全」），重新输满后再次预填；
    - 任一字段仍在编辑且缓冲未满（包括退格至空），保存或扩展都保留缓冲、拒绝提交并持续提示补全（「请输入 4 位时间，如 0930」）；结束不晚于开始视为跨到次日（`endDateTime`），相等则拒绝。重复错误递增序号，焦点变更不清除提示。
- **日历选择器规则**：
  - 过滤条件：`calendars.filter { it.isVisible && !it.isLocalReadonly && !it.remoteReadonly }`；
  - 快捷创建竖屏布局统一用时间行右端的日历下拉 `CalendarDropdown`（`QuickMenu`：锚点带日历色点、显示当前日历名，无障碍描述「选择日历，X」，菜单项带色点与当前项对勾），不论几本日历都是下拉；无候选时正文提示「当前没有可编辑的日历」。紧凑横屏布局仍把日历留在标题行（`TitleCalendarRow(inlineOnly = true)` 的 `EditorCalendarPicker` 芯片，同行上限内横向滚动）。
  - **完整模式**统一采用单卡片三条单行下拉选择行（日历 / 重复 / 提醒，仅当选中重复或自定义提醒时渐进展开子参数）+ 无边框地点与备注 `BasicTextField`（图标首行对齐），顶栏右上角采用删除图标 + 保存对勾图标按钮。
- **起止时间、默认时长与全天联动**：
  - 定时事件的时长由结束时间决定，不再单独选择；结束时间未被亲手输入时按设置「默认持续时长」（`QuickDurationOption`：`30分钟`、`45分钟`、`1小时`、`1.5小时`、`2小时`）由开始时间推算；
  - 全天事件：`1天`、`2天`、`3天`（3 档固定枚举），仅全天时显示；
  - 全天摘要使用包含最后一天的闭区间，跨年显示两端年份。切回定时保留此前的拨盘缓冲和起止时间。
- **提醒（`ReminderMenu`）**：定时时为 不提醒 / 准时 / 5、10、15、30、60 分钟（`reminderLabel` 只写提前量——「15 分钟」「1 小时」，提醒必然早于开始，不再重复「提前」），全天时为 不提醒 / 当天 09:00 / 前一天 21:00；`onAllDayChange` 切换全天时把提醒换成对应默认值（设置「定时事件默认提醒」/「全天事件默认提醒」）。
- **高度受限的紧凑布局**：`QuickCreateSheetContent` 按窗口容器高度判定（`LocalWindowInfo.containerSize` 换算成 dp 后 `< 480dp`，含系统栏、不含输入法；横屏手机约 410dp、竖屏与平板 800dp 以上，阈值两侧余量都超过 70dp）走 `CompactSheetBody`，否则 `RegularSheetBody`，结构与原竖屏布局逐项一致，不看抽屉内容区的约束高度：`ModalBottomSheet` 已把输入法与底部导航栏从内容区扣掉，临界高度下把输入法高度加回会随输入法动画越过阈值（导航栏 24dp、剩余 490dp 时：隐藏算得 466dp，输入法达到 24dp 算得 490dp），两套布局各自创建标题输入节点，来回切换会销毁聚焦节点；窗口高度在输入法动画期间不变。`BoxWithConstraints` 读到的内容区实际高度只用于按键高度预算。紧凑布局整列可滚动、内容不足时垂直居中：去掉「新建日程」文字行，操作图标并入标题行，日历选择固定留在标题行（`TitleCalendarRow(inlineOnly = true)`，`EditorCalendarPicker(singleLine = true)` 单行排放，超出同行上限 `inlineLimit` 的部分横向滚动，标准横屏约 246dp 至少露出两本；`inlineLimit` 小于 `CompactInlinePickerMinWidth`（72dp，同行滚动视口的最小宽度阈值：同行上限低于它就换行；临界宽度下可先露出部分芯片或下拉锚点，实际换行的窗口宽度随标题测量结果变化，约 350dp 以下的窄窗才会触发）时退回常规布局的做法，芯片换到标题下方整行，正文随之滚动，不会出现零宽度的芯片区；操作图标插槽 `actions` 位于标题行内部，芯片换行时图标不随之移动；同行可用宽度与 48% 上限按扣除操作图标宽度 `CompactActionsWidth`（两个 48dp `IconButton` 及其 8dp 间距）及芯片到图标的一段间距后的行宽计算）；拨盘态左列 `CompactKeypadWorkspace` 依次是开始日期菜单、提醒菜单、出错信息，以拨盘高度 `compactKeypadHeight(keyHeight, rowSpacing)` 为最小高度并用 `Arrangement.SpaceBetween` 让「保存日程」贴底；非拨盘态 `FlowSettings(inlineReminder = true)` 把「提醒」并入最后一个流式行（全天时与「时长」同行，定时时与「开始」同行），放不下才换行，标准横屏下全天态因此只需两行选项、正文仍一屏放得下，出错信息复用左列槽位、不占标题下一行，「当前没有可编辑的日历」与 `state.error`（如时间未补全）逐条同时显示。按键高度经 `EmbeddedTimeKeypad(keyHeight, rowSpacing)` 传入，并以 `LocalMinimumInteractiveComponentSize` 覆盖 Material3 的 48dp 最小触控尺寸；`compactKeyHeight(availableHeight)` 按预算（标题行 58 + 时间行 48 + 7 个 4dp 间距 / 内边距 + 4 × 键高）在 44dp 与 40dp 之间取舍。两种布局复用同一组控件，文案与 `contentDescription` 不变。
- **交接与恢复**：宿主成功关闭当前会话后，把 `DraftHandoff.Pending` 编码为 Bundle。挂件经显式 Intent 交给主界面，主界面导航后同步写入目标导航项的 `SavedStateHandle`，路由继续使用 `editor/new`。编辑器组合从目标项读取交接并传给幂等初始化，表单快照写入 ViewModel 自己的 `SavedStateHandle`。每次可编辑字段更新后保存表单快照，并在初次加载后立即存档。恢复按表单快照、本次交接、路由参数或默认值的顺序取值。已有事件以仓库数据作为表单初值，查无事件时只显示关闭入口。每次初始化重新筛选可编辑日历，并按原选择、默认、首本的顺序回退。

### 7.3 只读查看 → 完整编辑流转
- 所有事件点击先入 `EventDetailSheet`（或 `WidgetEventDetailActivity`），已同步干净事件隐藏冗余状态胶囊，地点图标与多行正文顶部对齐；
- 查看页顶行右侧根据 `fromWidget` 与所属日历可编辑性（`!isLocalReadonly && !remoteReadonly`）展示「进入主应用」「编辑」「删除」图标按钮；
- 点击「编辑」图标进入 `FullEditorScreen`，编辑提交后返回查看页/刷新视图、挂件与闹钟。

### 7.4 设置页隐私与单行日历管理
- `SettingsHomeViewModel` 对外仅暴露 `hasAccount`、`lastSyncAtMs`、`syncHadProblems` 汇总的脱敏状态文案（`未配置` / `已配置` / `已同步` / `已配置 · 同步异常`），不展示服务器 URL。
- `AccountSettingsViewModel` 读取已保存账户时不将明文密码加载到 UI 状态（`password = ""`），界面提示「如需修改请填写，留空则不修改」，仅当用户输入新密码时才启用显示切换与更新；测试/保存时若密码留空则在 IO 线程读取加密存储的原密码，并与 `AccountForm.savedPasswordFingerprint` 校验隔离。
- `CalendarManagementScreen` 将全部日历收敛进单组紧凑单行列表：前置 42dp 颜色圆点+编辑角标点击打开调色板（内置「恢复远端颜色」按钮），尾部提供显隐（眼睛）与只读（锁）图标按钮，顶部右上角以刷新图标触发重新发现。颜色字符串约定见 §11 第 10 条。

---

## 8. 桌面挂件（2×2 & 4×2）：原生 AppWidget + RemoteViews + RemoteViewsService

> 0.6.7 起挂件不再用 Jetpack Glance。原因：Glance 1.1.1 的 `LazyColumn` 在 API > 31 固定走平台
> `RemoteCollectionItems` 适配器（`GlanceRemoteViewsServiceKt.setRemoteAdapter` 按 `SDK_INT` 分支，无法关闭），
> HyperOS 4 桌面不渲染这条路——表头正常、列表整块空白（Pixel 桌面正常，故模拟器上测不出来）。
> `setRemoteAdapter(viewId, Intent)` + `RemoteViewsService` 是自 Android 3.0 起各桌面都支持的集合链路，
> 也是小米《小部件适配常见问题》文档明确支持的形态。依赖白名单随之移除 `androidx.glance:*`。

### 8.1 AppWidgetProvider 配置
- `Widget2x2Receiver`（`res/xml/calwidget_2x2_info.xml`）：
  - `targetCellWidth="2"`, `targetCellHeight="2"`, `minWidth="110dp"`, `minHeight="110dp"`, `minResizeWidth="110dp"`, `minResizeHeight="110dp"`, `resizeMode="horizontal|vertical"`, `updatePeriodMillis="0"`, `widgetCategory="home_screen"`
- `Widget4x2Receiver`（`res/xml/calwidget_4x2_info.xml`）：
  - `targetCellWidth="4"`, `targetCellHeight="2"`, `minWidth="250dp"`, `minHeight="110dp"`, `minResizeWidth="180dp"`, `minResizeHeight="110dp"`, `resizeMode="horizontal|vertical"`, `updatePeriodMillis="0"`, `widgetCategory="home_screen"`
- 两者共用 `initialLayout = widget_loading`（占位）与各自手写假行的 `previewLayout`（`widget_preview_small` / `widget_preview_wide`；集合视图在预览里没有数据，必须手写）。
- `AgendaListService`（`RemoteViewsService`）在 manifest 中 `exported="true"` + `android.permission.BIND_REMOTEVIEWS`，只允许系统绑定。

### 8.2 数据投影（`WidgetAgendaProjector`）与版式
- 输入：当前 `Instant` + 所有 `isVisible == true` 日历的事件（绝对共用主应用显隐设置）。
- 窗口：`[today 00:00, today + 7 days 00:00)`（最多未来 7 天）。
- 过滤：排除 `end <= now` 的已结束事件（定时与全天均按各自精确边界判定）。零宽窗口在普通日期为空；整天被跳过的民用日只保留从该不存在日期开始的实例，跨该日的实例不算当天发生。
- 排序：按发生日期升序 → 全天置顶 → 定时按开始时间升序。
- 展开：`DefaultRecurrenceExpander` 按 RFC 5545 §3.3.10 跳过夏令时跳时里不存在的墙上时间（不计入 `COUNT`），否则 `02:30` 与 `03:30` 会解析成同一时刻、产生两行相同起点的实例；DTSTART 本身落在跳时里仍按 java.time 前移。
- **纯净底色与双规格行排布**：
  - 挂件卡片固定净白 / 深灰蓝底色（`@drawable/widget_background`：`@color/widget_background` + `system_app_widget_background_radius` 圆角，根布局 `clipToOutline`），关闭系统壁纸取色染色；
  - **颜色全部在 xml 里**（`values/colors.xml` 与 `values-night/colors.xml`），代码只按日历颜色给色点着色。小米挂件切换深色时宿主直接用缓存的 RemoteViews 重建、不回调应用，所以不能在代码里设深色相关的颜色（进行中的时间、今天胶囊都做成两套 xml 控件按可见性二选一）；
  - `WidgetRow` 拆出 `dayOffsetDays: Int`、`timeText: String` 与 `dateText: String`（由 `WidgetAgendaProjector.wideDateLabel` 生成：`今天`、`明天` 或具体日期 `M月d日`），`AgendaVariant.display(row)` 折算成纯 Kotlin 的 `AgendaRowDisplay`（标题、时间、色点 ARGB、进行中、角标、胶囊）——这是唯一可在 JVM 单测的展示逻辑；
  - **2×2（`AgendaVariant.SMALL`）**：色点 + 单行标题 + 可选 `+N` 偏移角标 + `timeText`（`HH:mm` / `全天` / `进行中`）；
  - **4×2（`AgendaVariant.WIDE`）**：色点 + 单行标题 + **完整日期胶囊 `dateText`**（今天突出着色，明天与后续 `M月d日` 用柔和胶囊，最多覆盖 7 天）+ `timeText`；
  - **表头**（两种规格共用，`widget_agenda_header.xml`）：标题固定为「近期日程」（`WidgetAgendaProjector.TITLE`），右侧是 26dp 点击区的无底色加号（24sp 粗体主色），有冲突时标题右显示 8dp 红点；
  - **行距**：每一行固定 21dp（13sp 单行标题 + 上下各约 2dp 余量），表头下间距 4dp，内边距横向 14dp / 纵向 10dp。
- **全部展示与滚动**：
  - 窗口内全部未结束实例投影为行（`WidgetAgendaProjector.projectAll`，不截断——`RemoteViewsService` 逐行供数，没有包体理由设上限；`project(items, maxItems)` 保留给需要固定条数的调用方），没有 `+K`；
  - 框架布局 `widget_agenda.xml`：表头 + `ListView`（`agenda_list`，`layout_height=0dp` + `weight=1` 占满表头以下剩余高度；`divider=@null`、透明 selector）+ 空态 `TextView`（`widget_message`）。放不下时由启动器的 `ListView` 原生上下滚动；
  - **已配置账户时始终绑定列表，空态由适配器的实际行数驱动**：`setEmptyView(agenda_list, widget_message)`，外框不再自行判断有没有日程，也不再碰列表 / 文案的可见性（只有一个写入者），外框与列表不会因为来自不同快照而只剩表头；**未配置账户用独立布局 `widget_agenda_no_account.xml`**（没有 `ListView`），宿主整棵重新 inflate，旧适配器与空态关联不会残留、旧回调不能再改写显隐；
  - **RemoteViews 只允许 `@RemoteView` 控件**：布局里只用 `LinearLayout / FrameLayout / TextView / ImageView / ListView`，`View` 与 `Space` 都不是 `@RemoteView`，用了宿主会报 `Can't load widget`；尺寸（行高 / 表头高 / 间距 / 内边距）抽在 `values/dimens.xml`，运行时布局、加载占位与选择器预览共用，预览只手写示例行；
  - 行 id = 事件 id + `KIND_TIMED` + 原始系列起点（`seriesStart`）**毫秒**（定时实例）或事件 id + `KIND_ALL_DAY` + 原始民用日期（`seriesDate`）epochDay（全天实例）的 64 位 FNV-1a 并清除符号位（`rowItemId`；`AbsListView` 只在 `firstId` 非负时恢复滚动位置），两个 id 域分离，是实例内容的**纯函数**：与同批有哪些行、排在第几位无关，同一实例在任何一次刷新里 id 都不变，`hasStableIds()` 恒为 true（`AbsListView` 在 `setAdapter()` 时缓存这个标志，运行中改口无效）。不用 31 位的 `String.hashCode`（`Aa` / `BB` 这类碰撞真实存在），也不按分钟截断（`:core` 支持 `FREQ=SECONDLY`）；全天实例不能用起点毫秒区分——整日跳时时相邻日期会落在同一瞬间；改期例外也不能用最终起点区分——同一系列的两个实例可被改到同一时刻，身份必须保留原始系列起点/日期（如 `Pacific/Apia` 2011-12-29 起 `FREQ=DAILY;COUNT=3` 的 12-30 与 12-31），必须用民用日期。`getLoadingView` 返回与行等高的空白占位（部分桌面在返回 null 时空指针）；`getViewAt` 对越界的旧位置返回**同一行布局**的空白行（全部可选控件 GONE、点击 fill-in 传 null 直接清除响应），不抛异常也不引入第二种行布局（宿主按 getViewAt 返回的布局分配视图类型，超出 `getViewTypeCount` 的行会被拒绝）；宿主会原地重应用 RemoteViews，所以空白行与正常行都把每个控件的可见性写全；
  - 行点击经 `setPendingIntentTemplate`（模板 = `WidgetEventDetailActivity` 显式组件 + `NEW_TASK | CLEAR_TOP`，`FLAG_MUTABLE`，Activity 为 `singleTop` 并在 `onNewIntent` 重读目标）+ `setOnClickFillInIntent`（只补 `eventId`、原始系列身份 `seriesStart`/`seriesDate`、最终显示目标 `targetStart`/`targetDate`；组件与 flags 来自模板），详情页按民用日期锁定全天实例；
  - **兼容决策**：`setRemoteAdapter(viewId, Intent)` + `RemoteViewsService` 是自 Android 3.0 起的集合挂件链路，小米《小部件适配常见问题》明确支持。但 Android 15/16 的 `remote_adapter_conversion` 开启时，系统会自己绑定服务、把行打包成 `RemoteCollectionItems`（在 Parcel 达到预算时停止收集）——这既可能复现 HyperOS 不渲染 `RemoteCollectionItems` 的空白，也可能按包体截断「全部展示」，外框提交甚至可能在异步回调里晚于紧随其后的 `notifyAppWidgetViewDataChanged`。本项目在后台线程调用 `updateAppWidget` / `notifyAppWidgetViewDataChanged`，AOSP 15/16 在这条路径上会等转换完成再返回，但宿主应用视图始终是异步的。公开 API 没有关闭它的开关；目标固件是否启用、HyperOS 能否渲染，只能以真机验证为准（docs/TODO.md 的真机验收流程）。
- **交互映射**：
  - `+` 按钮 → `WidgetQuickCreateActivity`
  - 单条事件行 → `WidgetEventDetailActivity`（传入 `eventId`、原始系列身份 `seriesStart`/`seriesDate`，以及最终显示目标 `targetStart`/`targetDate`；最终目标用于定位改期/跨类型实例，原始身份用于区分最终时刻相同的实例，默认进只读查看模式）
  - 表头 → `MainActivity`；空态文案：无账户 → `MainActivity`，无日程 → `WidgetQuickCreateActivity`（不带日期，由 Activity 在点击时取「今天」；「+」同理，不在 PendingIntent 里烘焙日期）。表头标题来自共用布局的 `@string/widget_title`（与 `WidgetAgendaProjector.TITLE` 同文）
- **渲染管线（单一入口、串行、共享行缓存）**：
  - `WidgetUpdater.render`（`onUpdate` 入口）与 `refreshAll`（应用内 / 广播入口）都经 `publishAndRender`：**持 `Mutex` 串行**地 `WidgetAgendaLoader.load`（同一个 `Instant` 推导 `today`，跨午夜不错位；账户状态先于投影判定，已配置账户而投影失败返回 null）→ 发布行到 `WidgetAgendaLoader.RowCache` → 逐实例 `updateAppWidget(AgendaWidgetRenderer.build(...))` + `notifyAppWidgetViewDataChanged(agenda_list)`（适配器 Intent 不变时桌面复用连接，必须显式通知重新取数）。这里只保证**应用侧**按此顺序调用；宿主应用外框与列表取数是两个异步动作，工厂可能读到比该次外框更新的行缓存，外框不依赖这份缓存的新旧（空态由 `setEmptyView` 随行数切换，空态与「+」的点击在点击时解析「今天」）；
  - 任何一步失败都只记日志、不向外抛（`launch` 根上的未捕获异常会让进程退出），两种规格互不影响；
  - `AgendaWidgetProvider.onUpdate` 用 `goAsync()` 把渲染放到协程（投影要读 SQLite，不占主线程）；定时重绘、开机 / 时间变化 / 应用更新等广播路径同样在 `goAsync()` 的生命周期内等 `refreshAll` 完成，避免进程在提交前被回收，且**闹钟续约先于渲染、各自隔离失败**（刷新抛错不能让已消费的闹钟无人续约）；按 Receiver 各自枚举实例并用对应规格渲染，两种规格共用同一份行 XML；
  - `AgendaListFactory.onDataSetChanged` 在桌面的后台线程同步取 `RowCache` 里最近发布的行（避免重复投影），进程重建后没有缓存才经 `loadAgenda` 自行投影（同一投影函数，不读凭据）；取数失败只记日志并降级为空列表。一次 `onDataSetChanged` 发布一份不可变快照供 `getCount / getItemId / getViewAt` 读取；
  - **已接受的残余风险**：广播路径的 `goAsync()` 预算（前台广播约 10 秒，实际取决于广播类型）覆盖等待 `Mutex`、SQLite 投影与重复规则展开、以及平台可能的适配器转换；续约先于渲染已把断链风险降到最低，但极端慢 IO / 多实例串行仍可能超时，本轮未复现，列入真机验收观察项；
  - 投影失败（`WidgetAgendaLoader.load` 返回 null）时**不发布行缓存、不覆盖外框**——一次瞬时失败不该把挂件清空后一直命中空值；逐实例隔离提交失败；定时重绘的续约不依赖数据库（查库 / 展开失败也注册次日 0 点的兜底闹钟），闹钟注册失败会记日志。
- **刷新调度**：
  - `HourlySyncWorker`（`PeriodicWorkRequestBuilder<HourlySyncWorker>(1, TimeUnit.HOURS)`，约束 `NetworkType.CONNECTED`）每小时后台同步后刷新全部挂件实例；
  - `WidgetRerenderScheduler` 计算未来 7 天列表中**最早的定时事件结束时间**与**次日 00:00**，以 `AlarmManager.setAndAllowWhileIdle` 预约一次本地重绘广播（最早 1 秒后），到期仅重投影本地 SQLite 并更新挂件，不触发网络。注意这是非精确闹钟：REQUIREMENTS §5.3 写的「准点」在省电限制下可能有分钟级延迟，属于既有需求差异。

---

## 9. 本地链式提醒调度引擎

- **纯逻辑计划器（`core/domain/ReminderPlanner`）**：
  - 过滤 `calendars.filter { it.isVisible }`（隐藏日历彻底跳过）；
  - 展开未来 14 天内的事件实例；
  - 读取每个事件 `VALARM` 触发时刻（若为本地全天事件且存有默认全天时间如 `09:00` / 前一天 `21:00`，按对应绝对 `ZonedDateTime` 计算）；
  - 过滤已在 `fired_reminders` 记录中或已超时过久（如超过开始时刻且非延迟闹钟）的项；
  - 输出按 `triggerAtEpochMs` 升序排列的 `List<PlannedReminder>`。
- **Android 执行层（`app/reminder/`）**：
  - Manifest 声明日历专属安装权限 `USE_EXACT_ALARM`（移除需手工授权的 `SCHEDULE_EXACT_ALARM`）；
  - `ReminderScheduler.scheduleExactOrBestEffort`（提醒链与稍后提醒共用）：优先通过 `canScheduleExactAlarms()` + `runCatching` 调用 `AlarmManager.setExactAndAllowWhileIdle`，受限时静默降级 `AlarmManager.setAndAllowWhileIdle` 尽力而为；
  - `ReminderReceiver` 收到触发广播 → 校验日历仍未隐藏且事件未删除/改期 → 发送高优先级通知（含「10 分钟后再提醒」PendingIntent）→ 写入 `fired_reminders` → 立刻链式调度再下一个提醒；
  - `BootAndTimeReceiver` 监听 `BOOT_COMPLETED`、`LOCKED_BOOT_COMPLETED`、`MY_PACKAGE_REPLACED`、`TIME_SET`、`TIMEZONE_CHANGED`，触发后重算整条链并刷新桌面挂件；
  - `HyperOsPermissionCard`：仅在通知关闭或被屏蔽时显示温和提示卡，其余省电/HyperOS 自启动引导收拢进默认折叠的可选「提醒延迟优化」卡片（移除精确闹钟检查与误用白名单状态显示自启动的缺陷）。

---

## 10. 分阶段开发里程碑与验收标准

严格按 **M0 → M7** 顺序推进，每个里程碑必须通过对应自动化门禁后再进入下一阶段：

| 里程碑 | 交付内容 | 验收门禁 |
|---|---|---|
| **M0：工程脚手架** | 建立对齐 `dshdroid` 的 Gradle 配置（`9.8.2` / AGP `9.4.1` / Kotlin `2.4.21` / `build-logic` / `:core` / `:app` / `libs.versions.toml` / 统一 release 签名 fail-loud 门禁与包名 `cn.vectory.calwidget`） | `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 全通过 |
| **M1：数据模型、SQLite 与无损 ICS 引擎** | `:core` 领域模型、SQLite Schema + `JdbcSqlDatabase` + DAO、`IcsDocument`/`IcsEditor`/`ValarmCodec`/`TimezoneResolver`/`RruleExpander`、`QuickTimeInputParser`、`WidgetAgendaProjector`、`ReminderPlanner` | `:core:test` 全通过：真 `sqlite-jdbc` 实库事务与 Outbox 合并测试；ICS 往返保真测试（含 Windows TZID 纠正、`DURATION` 清理、`VALARM` 读写、复杂 `RRULE` 保真、`RECURRENCE-ID` 展开、75-octet 中文折行） |
| **M2：CalDAV 客户端与重构版同步引擎** | `:core` `CalDavClient`（同源重定向守卫、ETag/Href 归一化）与 `SyncEngine`/`SyncCoordinator`/`EventMutationService`/`ConflictResolver` | `:core:test` + `MockWebServer` 假 Radicale 集成测试全绿，显式覆盖：**①非标准 href 编辑**、**②跨日历 MOVE**、**③PUT 无 ETag 返回后补查**、**④CREATE 超时重试 412 自愈**、**⑤UPDATE 412 冲突分叉与三种解决策略**、**⑥本地只读拦截**、**⑦sync-token 412 失效全量对账** |
| **M3：App 存储/同步壳与账户/日历设置** | `AndroidSqlDatabase`、`CredentialStore`、`SettingsDataStore`、`HourlySyncWorker`、账户连接与发现页、逐日历管理页（显隐/只读/12+ 调色板）、新建默认值页（固定 5 档时长 + 定时/全天分开提醒） | `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 通过 |
| **M4：主应用四视图、查看模式与冲突中心** | 单日 / 三天 / 周时间轴视图（重叠分列 + 跨日切割 + 空白格点击）、月视图（网格 + 下方列表）、`ChineseLunarFormatter`（可隐藏）、`EventDetailSheet`（先看后改，只读隐藏编辑/删除）、`ConflictResolutionSheet` | `:core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 通过 + `emulator-5554` 冒烟截图检查 |
| **M5：快捷创建弹窗与完整创建/编辑页** | 快捷创建弹窗（方案 A：名称焦点→点时间切内置 0–9 数字键盘、全天开关、≤3 平铺日历 / >3 下拉、5 档定时 / 3 档全天持续时间、跨午夜提示、带草稿切完整模式）+ `FullEventEditor`（任意跨日/多日、跨日历移动、重复规则 v1、`EXDATE`/整系列删除） | `:core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 通过 + `emulator-5554` 交互验证 |
| **M6：2×2 & 4×2 挂件与链式提醒** | `Widget2x2Receiver`、`Widget4x2Receiver`、7 天全部展示的滚动列表（`RemoteViewsService` 供数）、`WidgetQuickCreateActivity` & `WidgetEventDetailActivity`（透明 Dialog）、`WidgetRerenderScheduler`、`ReminderAlarmScheduler` + 通知/Snooze/重启重排、`HyperOsPermissionCard` | `:core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 通过 + `emulator-5554` 添加 2×2 / 4×2 挂件验证点击拉起弹窗、时间点隐藏与提醒触发 |
| **M7：综合验收与 Release 打包** | 全量回归测试、`assembleRelease` R8 + 资源裁剪与统一密钥签名验证、真机 HyperOS 4 + 真实 Radicale 联动验证清单 | 单元测试/lint/Debug 与 Release 产物（`aapt2` 验证包名 `cn.vectory.calwidget`、仅 `arm64-v8a`）全部通过 |

## 11. 实现决策记录（M0–M7 落地）

以下为按本设计实现时做出的、设计正文未明确的决策，供后续维护参照：

1. **本地新建定时事件以 UTC 写入**（`DTSTART/DTEND …Z`）；仅在事件原本为 floating 时保留 floating；其他客户端写入的 `TZID` 事件经 `TimezoneResolver` 读取，编辑时保持原 TZID 并在该时区重写墙上时间。**决定保持 UTC，不改 `TZID`**（2026-11-29）：作者在固定时区使用、不考虑跨时区旅行，中国无夏令时，两种写法日常等价而 UTC 更简单；托管端 Radicale 用 vobject 解析后重新序列化落盘，UTC 值原样往返（`…Z` → 带时区时刻 → `…Z`），`TZID` 则依赖嵌入的 `VTIMEZONE` 或 IANA 名称被正确解析，多一个环节。读取与编辑仍兼容两种写法，以后若改主意不影响已有事件。
2. **全天事件提醒**：`当天 09:00` → `TRIGGER;RELATED=START:PT9H`，`前一天 21:00` → `TRIGGER;RELATED=START:-PT3H`；编辑时 CalWidget 接管该 VEVENT 内全部 `ACTION:DISPLAY` VALARM（按草稿整体替换），`AUDIO`/`EMAIL` VALARM 原样保留。
3. **每周预设写入 `WKST=MO`**；`UNTIL` 对全天事件用 `DATE` 值、对定时事件用 `…T235959Z`；预设之外的 RRULE 在 UI 中显示为「自定义（保留原规则）」，编辑时逐字保留。
4. **日历发现时不写入 ctag / sync-token**（置空），保证首次拉取一定走全量；同步引擎仅在「ctag 未变且已有 sync-token」时走捷径。
5. **`.debug` 构建通过 `network_security_config` 仅对 `10.0.2.2` 放行明文 HTTP**，用于模拟器对接本机 Radicale；release 保持禁止明文。
6. **`android:allowBackup=false`**：CalDAV 凭据仅存于 `EncryptedSharedPreferences`，禁止随备份迁移。
7. **挂件 / Worker / Receiver 通过 `AppGraph` 服务定位获取依赖**（不引入 `androidx.hilt:hilt-work`，未在依赖白名单内）；`AppGraph.widgetRerender` 在 CRUD / 日历显隐与配色变更 / 同步完成后统一触发挂件重绘与提醒重排。
8. **WorkManager 不负责挂件重绘**：重绘由 `WidgetRerenderScheduler`（下一个定时结束 + 次日 00:00 的 `AlarmManager`）与前台操作触发；WorkManager 仅承担每小时同步。
9. **通知 / 稍后提醒 id 以「事件 + 实例身份」为键**：定时实例用原始系列起点毫秒（`seriesStart`），全天实例用原始民用日期（`seriesDate` epochDay）；跳时日里起点毫秒相同的 30 / 31 日、以及被改到同一最终时刻的两个实例都不会互相覆盖，稍后提醒的 `PendingIntent` data 也带同一日期；通知以 `tag + id` 区分，避免低 22 位哈希碰撞。`EXDATE` 值类型取决于原始系列身份（定时写绝对时刻，全天写日期；回拨歧义写 UTC）。全天单次删除写显式 `EXDATE;VALUE=DATE`（取该实例的民用日期），同一实例的准时提醒与稍后提醒共用一条通知，稍后提醒时立即清除旧通知。
10. **日历颜色字符串约定**：存储统一为 `#RRGGBB`（不透明）或 `#AARRGGBB`（Android 顺序）。CalDAV `calendar-color`（RFC 7986 的 `#RRGGBB` / `#RRGGBBAA`、无 `#`、3 / 4 位缩写）在发现链路经 `CalendarColor.fromCalDav` 归一化为大写 `#RRGGBB`——远端 alpha 一律丢弃（日历颜色不透明）；发现导入（`CalendarImport`）与同步引擎阶段 A 入库前再经过它一次（幂等），远端缺失或给出无法解析的颜色时保留已有颜色。所有读取（月 / 周网格、列表、编辑器、提醒通知、桌面挂件、设置页 `ColorPalette`）只用 `CalendarColor.parseArgb`；`CalendarColors` 是它的 Compose 薄封装。
11. **月视图等高与名称优先、快捷创建起止时间输入**：月视图各周行**平分**可用高度——空间位置稳定比「忙的周多分空间」更重要（日程多的周由「+N」折算，用户点一下即到列表）；色块只显示名称、不带时间（月网格里识别事件靠名称，时间到周 / 列表再看），且为**单行、与周视图色块同高（20dp）、10sp**——固定两行的高度在短标题下仍是「远大于文字的矩形」，真机反馈以周视图色块高度为准，字号取与 9sp 农历同级的 10sp，名称在列宽内单行省略。选中日的强调从日号下划线改为整格填充 + 呼吸描边（下划线在密集网格里几乎看不见）。月 / 周视图的数据窗口扩大到相邻月 / 相邻周，Pager 预组合的相邻页滑入时即有数据，消除「先出框架再出日程」。快捷创建的时间输入改为同时管起止：开始输满 4 位后按「默认持续时长」预填结束并跳到结束时间，退格可退回开始；开始被删成不完整时自动预填的结束随之显示「待补全」（预填以「开始合法」为前提，保留旧值会显示一个与当前开始不对应的结束时间），「亲手输过」以结束缓冲是否非空判定（待补全态虽是编辑态但缓冲为空）。时长不再单独选择，原时长控件改为提醒并与全天对调（开始 / 全天 / 提醒）。日历改为时间行右端的下拉并限制在行宽 45% 以内——两倍字号下长日历名曾把时间行整个占满。起止之间用细线箭头图标而非文字「→」；定时提醒文案只写提前量（「提醒 15 分钟」），提醒必然早于开始，「提前」是冗余的。
12. **紧凑字阶集中与对比度基线**：日历网格的十余个私有 `TextStyle` 收拢为 `CalTypography`，并统一了一处不一致（月视图农历行高 11sp、周视图 12sp → 12sp）。颜色体系经审计覆盖完整（两套 ColorScheme、语义色深浅分支、挂件 day/night 色对），对比度按 WCAG 公式实测记录在 §7.1；相邻月日期的弱化透明度由 38% / 50% 提到 62% / 80%（浅色下从 2.3 : 1 提到 4.7 / 4.3 : 1，仍明显淡于本月）。色块文字沿用 3.0 阈值——用户已认可白字在彩色块上的观感，深字仅留给浅底色。时间控件改为定宽掩码（`maskText`）替代「待补全」文字，输入过程中宽度与行高都不变；选中日改为直角矩形 + 日期带整条主色填充（圆角与单一下划线在密集网格里强调不足）；列表组头去掉「今天 / 昨天 / 明天」文字改用样式区分。
13. **顶栏与拨盘做减法**：顶栏同步 / 视图切换去掉底色，按下反馈裁成胶囊形（原先 `clickable` 挂在 48dp 方块上，水波纹是矩形）；快捷创建的拨盘去掉「清空」键，在结束时间上退格（已无可删数字）直接清空开始时间——原规则（退回开始时间后逐位删除）让「清空」成为一个独立按键，而用户在结束时间上按退格的意图就是「重来」；按键类型因此必须显式传递，不能靠「状态未变」推断退格。新建事件不再预填下一个半点：预填的时间几乎总是要改，空掩码 `--:--` 把「需要输入」表达得更直接（带时间的入口除外）。列表「今」的过渡见 §7.1。月视图选中日不填充日期带，只留边框 + 底色。
