# CalWidget 技术架构与开发方案

> 本文是 **CalWidget**（`cn.vectory.calwidget`）的工程设计与实施蓝图。
> 需求基线见 [`REQUIREMENTS.md`](./REQUIREMENTS.md)，环境与设备硬约束见 [`../AGENTS.md`](../AGENTS.md)。

---

## 现行文档定位与事实源约定

- **产品需求事实源**：[`REQUIREMENTS.md`](./REQUIREMENTS.md)。范围与验收以它为准；标记为 v2 的功能不得提前实现。
- **系统设计基线**：本文。模块分层、无损 ICS 引擎、CalDAV 写同步流程、UI 结构与工程纪律继续有效；数据表与键格式以 [`ARCHITECTURE-0.7.md`](./ARCHITECTURE-0.7.md) 的 v2 存储为准。
- **演进事实源（0.7 / 0.7.2）**：凡涉及实例身份（`OccurrenceId` / `OccurrenceIdCodec`）、重复展开与预算停止、资源级时区、v2 存储与写事务 / Outbox 顺序、提醒身份与 Snooze 去重，以 [`ARCHITECTURE-0.7.md`](./ARCHITECTURE-0.7.md) 为准；凡涉及 0.7.2 的日历配色、挂件两栏与年视图选择器等视觉变更，以 [`DESIGN-0.7.2.md`](./DESIGN-0.7.2.md) 为准。两者与本文冲突时以前者为准，本文保留初版设计中仍有效的部分。
- **现行能力与版本**：已发布版本与变更以仓库根目录 [`CHANGELOG.md`](../CHANGELOG.md) 为准（套件演进见 §13 及后续章节）；短期待办见 [`TODO.md`](./TODO.md)。本文 §10 的 M0–M7 是初版首发前的历史规划，不代表现行实现。
- **映射索引**：现行核心不变量 → 关键生产入口 → 必跑固定测试，见文末 §12。

---

### 1.2.0 后的可靠性与性能约束

- 共享快捷创建宿主位于 `ui.quickcreate`，旧挂件组件继续接收桌面 Intent。完整编辑器通过 Hilt 注入变更分发器。待办完成与冲突消解共用 `TodoActions`，事务内重验用户看到的记录和清单。草稿仅保留版本指纹，禁止把原始资源写入保存状态。
- 待办正文勾选局部更新投影，过期全量读取不得覆盖新状态。联系人按可见集合建立已排序的搜索快照。展示查询跳过提醒历史，保留完整系列组装、跨资源例外和展开预算。挂件刷新轮次内共用时间、时区与输入，跨轮不复用。
- 待办候选读取异常安排一分钟重试，优先保留更早的有效提醒。周期同步在协调锁外等待挂件和提醒调度。正式构建在独立检出目录验证架构依赖、基线与文档链接。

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
| **Gradle Wrapper** | `9.9.4` + `foojay-resolver-convention 0.8.0` | 与 `dshdroid` 一致 |
| **AGP / Kotlin** | AGP `9.5.3` / Kotlin `2.5.0` | `gradle.properties` 钉死 `android.builtInKotlin=false` 与 `android.newDsl=false` |
| **JDK & Bytecode** | `jvmToolchain(21)` / `jvmTarget = JVM_17` | 编译器加 `-Xannotation-default-target=param-property`（KSP2 + Hilt 必需） |
| **Android SDK** | `compileSdk = 37.2`、`minSdk = 34`、`targetSdk = 34` | 面向 HyperOS 4（Android 14+），无旧版历史包袱 |
| **DI & 编译插件** | KSP `2.3.15`、Hilt `2.61`、`hilt-navigation-compose 1.2.0` | 与 `dshdroid` 相同 |
| **Compose & AndroidX** | Compose BOM `2026.12.00`、`material3`、`material-icons-extended`、`foundation`、`navigation-compose 2.10.2`、`activity-compose 1.13.1`、`lifecycle 2.11.1`、`core-ktx 1.20.0`、`appcompat 1.7.0`、`core-splashscreen 1.0.1` | Lifecycle 2.10.0 恢复新版 lint 下的生命周期检查 |
| **桌面挂件** | 原生 `AppWidgetProvider` + `RemoteViews` + `RemoteViewsService`，不引入第三方库（0.6.7 移除 Jetpack Glance） | 见 §8：Glance 的列表在 HyperOS 上不渲染 |
| **网络 / 序列化 / 调度 / 存储** | `okhttp 4.12.0`、`kotlinx-coroutines 1.11.0`、`kotlinx-serialization-json 1.7.3`、`datastore-preferences 1.3.0`、`work-runtime-ktx 2.10.0`、`security-crypto 1.1.0` | 凭据放 `EncryptedSharedPreferences`，用户偏好放 DataStore |
| **SQLite 引擎策略** | 生产：`android.database.sqlite.SQLiteOpenHelper`；JVM 单测：`org.xerial:sqlite-jdbc:3.41.2.2` | 借鉴 `dshdroid` `LedgerSql` 抽象：同一套 SQL DDL/DAO 在真机与纯 JVM 单测跑真 SQLite |
| **测试库** | `junit 4.13.2`、`kotlinx-coroutines-test 1.11.0`、`mockwebserver 4.12.0`、`okhttp-tls 4.12.0`、`androidx-junit 1.3.0`、`espresso-core 3.7.0`、`androidx-test-runner 1.7.0` | `:core` 可 100% 离线模拟 Radicale 与真实 SQLite |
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

### 4.1 核心表结构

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
    reminder_key TEXT PRIMARY KEY,        -- 历史旧键 "<eventId>|<seriesDate 或 seriesStart>|…"（0.7 起改为 f1.<alarmKey>.<expectedEpochSecond>，见 ARCHITECTURE-0.7.md §E）
    fired_at_ms INTEGER NOT NULL
);

CREATE INDEX idx_events_range ON events(calendar_id, start_epoch_ms, end_epoch_ms);
CREATE INDEX idx_events_recurring ON events(calendar_id, start_epoch_ms) WHERE rrule IS NOT NULL;
CREATE INDEX idx_events_href ON events(remote_href);
CREATE INDEX idx_events_uid ON events(calendar_id, uid);
CREATE INDEX idx_outbox_due ON sync_outbox(next_attempt_at_ms, created_at_ms);
CREATE UNIQUE INDEX uniq_events_cal_href ON events(calendar_id, remote_href) WHERE remote_href IS NOT NULL;
```

上面的 DDL 是首版（`user_version = 1`）。迁移链 `Schema.MIGRATIONS` 在其上追加（当前 `VERSION = 6`；`4 → 5`、`5 → 6` 追加的列与表见下表，其中 `sync_put_attempts` 记录每次 `PUT` 的结果与所属世代，`sync_tag_pairs` 只保存与确认正文配对观测到的强 ETag——每条配对同时登记**登记时那份正文的表示指纹**（`content_fp`：解析后的全部内容行按原顺序取 SHA-256，折行 / 行尾 / BOM 等传输差异不计）、来源（`source`：`PULL` / `GET` / `PUT` / `MOVE_TARGET` / `RESTORE`）与所属操作世代（`generation`）；核实一个标签时按「字面路径 + 标签 + 指纹」比对版本，只有标签而指纹对不上（或指纹为空的旧记录）不算配对，只是路径提示。尝试、配对与确认事实（`confirmed_target_*`）都属于**某个未决操作世代与目标日历**：操作被新世代替换后，旧世代的确认与配对不得被新世代借用）；二者与行上的路径绑定、恢复基线共同构成 §6.2 的认领、覆盖与删除证据，升级前的旧标签则一律先降权、等待按路径重新配对）：

| 版本 | 变更 | 用途 |
|---|---|---|
| 1 → 2 | `events.has_rdate` 与部分索引 `idx_events_rdate`；`sync_put_submissions(event_id → events, href, icalendar_data, event_version)`；`series_removal_guards`；`snoozes` | `series_removal_guards` 是系列删除 / 取消的门禁；`sync_put_submissions` 自 v6 起**只是最近一次尝试的投影**（见 5 → 6），本身不再是授权来源 |
| 2 → 3 | `sync_recreate_baselines(event_id → events, href, icalendar_data)`；`events.conflict_remote_href` | 恢复基线：本行此前在**该路径**上实际写下并获确认的版本（v6 起带 `kind`，只有 `CONFIRMED` 才是证据，见 5 → 6）；远端快照的来源路径 |
| 3 → 4 | `sync_shared_paths(calendar_id → calendars, path_key)` | 服务器用多种等价写法各报一份资源的规范路径：此后这些路径只按字面路径匹配（见 §6.2） |
| 4 → 5 | `sync_put_submissions.rejected` | 升级前的全部记录置 `rejected = 1`：语义是「不可授权」，不是推断它们当时确实被 HTTP 拒绝。此后被服务器明确拒绝的提交同样只保留为「步骤 1 失败残留」的标记，不是认领、覆盖或删除的证据（见 §6.2） |
| 5 → 6 | 新表 `sync_put_attempts(attempt_no, event_id → events ON DELETE CASCADE, generation, op_kind, calendar_id, href, icalendar_data, event_version, cond_kind, cond_etag, result, direct_etag, created_at_ms)` 与索引 `idx_put_attempts_event(event_id, generation)`；`sync_put_submissions` 增 `attempt_no`、`generation`、`confirmed`；`sync_outbox` 增 `generation`、`confirmed_target_href`、`confirmed_target_ics`、`confirmed_target_etag`；`sync_recreate_baselines` 增 `kind`（`CONFIRMED` / `LEGACY`）；新表 `sync_tag_pairs(event_id → events ON DELETE CASCADE, href, etag, icalendar_data, observed_at_ms, content_fp, source, generation, PK(event_id, href, etag))` 保存与正文成对观测到的强 ETag 及其登记正文的表示指纹、来源与世代；`sync_outbox` 增 `source_deleted`（源 `DELETE` 已确认：`MOVE` 步骤 2，或合并后的 `DELETE` 墓碑读到源已不在；续跑只复核目标、不再碰源路径）与 `source_delete_etag`（源 `DELETE` **发包前**持久化的 `If-Match` 条件：结果未知后重读源，当前强标签与之不等即无法排除是同值重建，保留源并落可处理错误，不补删）；新表 `sync_move_cohorts(member_event_id PK, uid, target_calendar_id, confirmed_href, confirmed_ics, confirmed_etag, settled, created_at_ms)`（迁移链之后由 `Schema.ensureStructure` 幂等补齐，旧 v6 开库同样补齐；不设指向 `events` 的外键，成员行被拉取对账删掉时记录保留）保存同批共迁组成员获确认的目标副本与结算标记，成员键随清理态保留到全组结算（§6.2 Step 2） | 每一次真实发出的 `PUT` 单独留痕：所属未决操作世代、字面路径、请求条件（`IF_NONE_MATCH_ANY` / `IF_MATCH` / `NONE`）、待发原文与行版本、结果（`UNKNOWN` / `REJECTED` / `CONFIRMED`）和响应自带的标签。`sync_outbox` 上的世代与确认列是未决操作世代与 `MOVE` 步骤 1 的确认事实（见 §6.2） |

**v5 存量处理（5 → 6）。** 升级保留全部日程正文、冲突快照、真正待办与行外键，只降权无法区分来源的证据：升级前写下的 `sync_put_submissions`（含 v5 的「结果未知」提交）没有尝试号，一律按被拒对待、只留作路径提示；`sync_recreate_baselines` 的既有行记为 `LEGACY`，不授权任何覆盖或删除；`events.etag`、`sync_outbox.old_etag` 与旧墓碑上的强标签没有配对记录，一律降为仅观测的弱证据，首次覆盖或删除前必须在确切路径重新 `GET` 完整正文，并用同一次响应自带的强标签或正文与独立基线（`CONFIRMED` 尝试 / 基线）核对后重新配对，不能直接沿用旧标签作 `If-Match`；弱标签和无标签同样不授权条件写入。步骤 1 已成功但未保存确认正文的遗留清理态（`confirmed_target_*` 为 `NULL`）只能由行自身在目标字面路径上的绑定重建门禁——该行挂着的 outbox 是仅清理 `MOVE`、仍绑定该目标字面路径、目标这次 `GET` 自带的强 ETag 与行一致——否则保留源并落可处理的错误；旧版 v6 开发库（`user_version` 已是 6、但缺少后来追加的列 / 表）在**每次打开**时都由 `SchemaMigrator.ensureCurrentOnOpen` 在事务内调用 `Schema.ensureStructure` 幂等补齐 `sync_tag_pairs`、`source_deleted`、`source_delete_etag` 与配对的指纹 / 来源 / 世代列（迁移链里同样补一次，`VERSION` 不变）；补齐前写下的配对行指纹为空，只保留路径提示效力，不参与版本核实——同样不允许旧标签不配对就参与删除。

**尝试与基线的生命周期。** 尝试在每次 `PUT` 发出前落库（结果 `UNKNOWN`），只按尝试号结算为 `CONFIRMED`（2xx）或 `REJECTED`（明确拒绝）；迟到响应改不动已结算的记录，也写不到新一次尝试上。操作结束（确认 `CLEAN`、人工消解、行物理删除）时在同一事务清除该行的投影与全部尝试；操作被替换（救回重建、迁回、改派）时只有 `CONFIRMED` 的尝试转存为 `CONFIRMED` 基线；在途写入的路径被墓碑接手时，该路径上的尝试整体移交墓碑行。已同步的行第一次产生本地改动时，把它在这个路径上确认过的远端正文记为编辑基线（`CONFIRMED`）。基线只在它实际写下的字面路径上有效，随产生它的未决操作失效（推送确认、永久错误落 `ERROR`、显式「还原远端版本」、拉取把远端正文覆盖到本地并清错的事务一并清除；行物理删除由外键级联）。

**删除许可的来源与权限。** 墓碑的删除许可只来自该行在目标字面路径上**独立确认过的绑定**：普通删除墓碑是行上已配对的远端正文（配对指纹 = 行正文）；冲突后「强制删除」是冲突快照的配对（按读到的远端正文指纹核实，行正文已不再等于快照）；还原 / 回迁生成的备份墓碑是墓碑自己登记的已确认提交。`MOVE` 步骤 2 已确认删掉源之后本行才被删除（合并墓碑，`source_deleted`）时墓碑只负责目标副本，源路径上此后即便住着同身份同标签的资源也不碰；随合并带来的结果未知的源 `DELETE`（`source_delete_etag`）先读源：源已不在（404 / 410）时同样记 `source_deleted`，此后不再碰源路径；强标签已换或同标签异正文时以读到的源落冲突、跳过源路径；同标签且正文仍是原授权的完整表示才沿用原强标签续删。没有独立确认绑定的墓碑（迁移前遗留的试探性提交、首次创建 / 迁入后从未获确认的新目标写入）只做只读探测：目标缺席或已被异物占用才结算，仍是本事件的资源（哪怕与发出的正文逐字相同）一律不删除，保留并交用户核对。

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
  - `EtagNormalizer`：统一解析 `"abc"`、`W/"abc"` 与无引号 `abc`，在发 `If-Match` 时按 HTTP 规范带引号；弱校验 ETag（`W/"…"`）在行与远端快照上**原样保留 `W/` 前缀**（不存成裸令牌，否则会被当成强校验放行），凡是以强 ETag 为前提的授权——条件删除 / 条件重推前取到的强 ETag、`MOVE` 对账与步骤 1 的「已知自有版本」、还原时的版本核对——都只认本次响应里的强 ETag，弱 ETag 的快照不构成「已知自有版本」；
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
     - 若返回 **2xx**：取得 ETag 的优先级：① 成功响应自带的 `ETag`（直接与本次请求正文绑定）；② 响应没带时 `GET` 该字面路径，正文仍是本次提交才保存这次 `GET` 自带的 `ETag`；③ `GET` 也没带时 `PROPFIND Depth:0`（`getetag` + `calendar-data`），以落地 URL 解析相对 href 并核对同源、目标日历与原请求的字面成员（成员 URI 按**未解码**的 `encodedPath` 与 `encodedQuery` 原文比对：解码后相同的 `a/b` 与 `a%2Fb` 是两个不同资源，不能等同；先判定匹配成员的 `response` 唯一，再验它的状态），只取与请求成员同一资源的那条**成功** `response` 里成对出现的正文与标签（`getetag` 与 `calendar-data` 须出自同一成功的 `propstat`；外层 200 / 207、多条相互冲突的条目、只有失败的属性、跨源或同规范键异字面都不提供配对），正文相符才保存；④ `PROPFIND` 只有标签、不带正文时这一次响应证明不了标签属于哪份正文——不再补 `GET` 拼接，标签写空（`NULL`），按「两端相同」收敛。②③④ 读到别的正文或目标已不在时按分叉处理，且不改变「这次写入已被服务器接受」的事实：③ 成对读到标签与正文之后仍要补 `GET` 确认时，补读到的正文若与成对读到的那份分叉，冲突快照只使用**最后一次实际读取**（补 `GET`）自己读到的正文与标签，不把 `PROPFIND` 的中间标签配到另一份正文上：2xx 一到先把它按尝试号记为已确认，再做这些可能失败的读取。随后更新为 `CLEAN` 并删除 outbox。ETag 原样落库：弱校验保留 `W/"…"` 标记，以 `W/` 开头的合法强不透明值（如 `"W/W/"`）不误判为弱；只有强 ETag 才进入 `If-Match`（见 §6.1 `EtagNormalizer`）。
      - **通用提交记录（每次 `PUT` 单独留痕，`CREATE` / `UPDATE` / `MOVE` 步骤 1 及其条件补发共用，§4.1）**：每一次真实发出的 `PUT` 都是 `sync_put_attempts` 里的一条尝试。事务先重读未决操作、字面路径、当前行版本与请求条件，保存唯一尝试号、所属**操作世代**（`sync_outbox.generation`：改派——换操作、换目标日历或换目标路径——才划代，同路径编辑、退避、重启、重置游标都保留；不能用 outbox 自增 ID、更新时间或相同正文充当世代，改回原路径也是新操作、须独立取得授权）、请求条件（`If-None-Match: *` / `If-Match: <tag>`）、正文与行版本，提交后才发送；未发即崩溃也只计未知。响应**按尝试号**结算：2xx（200 / 201 / 204）记 `CONFIRMED`，并原样保存响应自带的标签，且在任何可能失败的后续读取之前落库；网络中断、超时、5xx、进程消失保持 `UNKNOWN`；`412`、`404`、`410` 与其它明确拒绝写入的终局响应在退避或报错之前持久化为 `REJECTED`。原操作已改派时，迟到的结果也写不到新一次尝试上。`GET` 的 404 只说明读取时该字面路径缺席，不改写上一次 `PUT` 的结果；一次 `412` 也不证明更早的未知尝试没有落盘——每个尝试的结果各自独立。
      - **三种证据，三种用途**：被拒（`REJECTED`）记录只用于定位失败残留，不认领、不覆盖、不删除、不转存基线，也不因它占用路径而淘汰独立的 `CLEAN` 行；未知（`UNKNOWN`）记录只产生只读探测（回查该字面路径，读到整份相同的正文也不自行升级为可删或 CLEAN）；只有**已确认**（`CONFIRMED`）的尝试——同字面路径、整份正文一致——才是认领新目标、派生自动清理许可和转存恢复基线的依据。恢复基线 `sync_recreate_baselines` 只从已确认的尝试转存（`kind = CONFIRMED`），不再把被替换的未知提交逐份转存为「授权基线」；升级前混存的记录为 `kind = LEGACY`，不授权任何覆盖或删除。`B1` 未知、`B2` 被拒时，`B2` 不抹掉 `B1` 的真实结果；`B1` 已确认、`B2` 未知时，`B2` 不替代 `B1` 这份清理正文；新的确定版本终结旧候选后，远端后来回到某个历史正文时不再用旧候选覆盖。基线只对它实际写入的那个**字面**路径有效：任何对账或授权覆盖都先把基线 / 尝试的字面路径与本次写入路径比对，在途期间被改派到别的日历 / 路径的行不得拿旧路径上的提交或基线去认领新路径上的资源；服务器已分别报告的等价拼写之间互不通用。操作结束（确认 `CLEAN`、人工消解、行物理删除）时在同一事务撤销其许可、清除该行的投影与全部尝试；改派时只转交确实仍需探测的旧尝试；操作被替换（救回重建、迁回、改派）时只有已确认的尝试转存为基线；在途写入的路径被墓碑接手时，该路径上的尝试整体移交墓碑行，由它凭这些留痕判断「已确认」还是「只可探测」。基线随产生它的未决同步操作失效（推送确认、永久错误落 `ERROR`、用户显式「还原远端版本」、拉取把远端正文覆盖到本地并清错这些进入 `CLEAN` 的事务一并清除），避免行已 `CLEAN` 后残留的旧基线在他端恰好回到旧正文时被当成「自己的旧写入」自动重推。破坏性授权（认领、覆盖、删除）的版本比对用**完整表示**（整份 `VCALENDAR`，含全部 `VEVENT`、分离例外、`VTIMEZONE`、`VALARM` 与未知属性，可统一已知传输行尾）；普通 412 的语义自愈另走下文 `IcsSemantic` 的保守比较，恢复预览按四字段逐字比对——三种比较不互相替代。
      - 若返回 **412**（主路径与备用路径走同一入口）：这次 `PUT` 没有落盘，先按尝试号记为被拒，再 `GET` 该 `target_href`（认领未接管时复用这次响应做常规确认，不为同一路径重复请求）。**未确认归属的新目标不按值恢复**（`CREATE`、`MOVE` 到新路径、备用路径、失源重建都只拿到预记账、503 或本次 412 时同此）：新目标的归属只有两个来源——该次创建已有持久化的**明确成功**（本行在这条字面路径上有一条已确认的尝试，且远端**整份资源**与它一致），或用户已经通过恢复流程选定并建立了这个字面目标的绑定。来源是前者时它是本行自己写下的版本：采纳远端强 ETag 收敛为 `CLEAN`（PUT 在途期间本地又有编辑时按尝试记下的版本确认，新编辑留待下一轮推送）。除此之外一律不是证据——他端写入、他端修改、本次提交已被 `412` 拒绝之后留在那里的资源、结果未知的尝试、路径相同的恢复基线、同 `UID`、同文件名、正文恰好等于当前本地正文或本次提交，全都不算：不以 `If-Match` 覆盖、不把远端正文写回本地、不把行置 `CLEAN`、不删源；保留本地最新稿，把这份带来源（该字面路径）的快照存下，行落 `ERROR` 交用户处理。错误面板至少有一条能走通的路（放弃本地改写，或取消后另选空闲目标再以 `If-None-Match: *` 创建）；单击「重试」不会把同一占用变成授权；原请求若迟到的可信 2xx 确认了同一个尝试，只结算对应旧路径上的探测待办。主 `UID` 不同（路径被异物占用）或无法读取 ⇒ 同样行落 `ERROR`，但不把异物留作快照，并清掉该日历游标让阶段 C 全量补救。
      - 主 `UID` 相同的新目标 412（典型为备用路径 `<uid>-<行 id>.ics` 上住着本事件）：只有远端正文**整份**等于本行在这条字面路径上**已确认**的尝试（本行此前重建 / 回迁时确实写到了那里并拿到 2xx 的那份）才把它采纳为自有副本（记 `remote_href` / 强 ETag，本地正文与 `updated_at_ms` 不动），同事务改记 `UPDATE` 并立即以 `If-Match` 重推本地最新正文；不置 `ERROR`、不移除 outbox，避免拉取把旧正文盖回本地行。已确认但同 `UID` 同槽位而正文分叉（远端带有更新的主事件或本地没有的分离例外等新内容）时绝不认领覆盖：行落 `ERROR` 并保存该路径上的远端快照（来源 href = 该路径；outbox 移除，由用户在冲突面板处理），既不覆盖远端、也不让拉取盖掉本地正文。这次 `GET` 没有自带强 ETag 时不做任何条件写入，直接交常规确认；推送被永久拒绝（如 403）后出现在未确认路径上的资源，即使正文与本行逐字节相同也不认领：出错行仍由推送阶段带核验的认领（412 回查）或用户在错误面板处理。
   - **`UPDATE`**：使用 `evt.remote_href`（为空才退回 `<cal>/<uid>.ics`）发 `PUT` + `If-Match`，`If-Match` 只用**强** ETag。行内 ETag 是弱校验（`W/"…"`）时不发条件写入，直接按 412 后的分叉处理（见下）：弱标签只声称语义等价，其不透明值不能当强标签用。行内没有 ETag 时先 `GET` 一次：404 / 410 走失源处理；绑定路径上的资源实例身份无法确认（`TZID` 无法严格解释）或主 `UID` 不一致时不覆盖——以它作快照落 `ERROR`，或走失源救援；已绑定路径上的 `UPDATE` 有请求之前的绑定历史（`remote_href` 原本就指向它），因此可以**有限地按值恢复**；仅仅让 `remote_href` 指向目标、换个操作名称或取得强标签都补不出这段历史（新目标见 `CREATE` 412 一段）。其余情况以这次 `GET` 响应**自带**的强 ETag 为条件基线，且读到的必须是本行已知的版本（本地正文，或本行在这条路径上写过 / 同步过的已确认版本、编辑基线、当前世代结果不明的提交）：报告里的强标签不能与另一次 `GET` 的正文拼接，`GET` 没带标签时也不借 `PROPFIND` 的标签去覆盖一份来源不明的正文。拿不到强 ETag 就按 412 分叉处理，绝不退化成无条件 `PUT`。发送前若当前世代在这条绑定路径上仍有**结果不明**的尝试，不把上一次的标签原样再发一遍：先 `GET` 同字面路径，槽位为 Same、整份正文等于那份未决提交、响应自带强标签时，才以该标签条件重推当前本地版本**一次**（这也是一条新尝试）；远端已是当前本地稿则不发任何 `PUT`，交常规 412 对账自愈。**持续弱 / 无标签的服务端**：仍能拉取、展示、以 `If-None-Match: *` 创建，并能确认一次已成功的无标签写入（标签记 `NULL`，并清掉前版本的旧标签）；此后需要覆盖或删除时，先核对绑定基线并尝试取回与正文配对的强标签，仍没有则保持 `NULL` 或实际的弱标签，保留本地稿与远端版本并按协议问题报告（与可重试的网络失败分开），不长期以裸 `PUT` / `DELETE` 代替；无需写入即可确认两端相同的情形仍可收敛。
     - 返回 **2xx**：补查/记录新 ETag，仅当本行 `updated_at_ms` 在 PUT 期间未被用户再次改动时才置 `CLEAN` 并删 outbox（复刻并固化 `caldesk` CQ-003 并发编辑防覆盖护栏）。
     - 返回 **412**：执行「412 自愈与分叉判定」（拉取最新远端 ICS，若语义一致则自动收敛 `CLEAN`，确实不同或远端 404 则保存 `conflict_remote_*` 并置 `CONFLICT`，清除该 outbox 以停止无效重试）。远端正文整份等于本行在**这条字面路径**上的已知自有版本——已确认的尝试、`kind = CONFIRMED` 的路径相同恢复基线或编辑基线（本行自己上一次已获确认的写入 / 改动前同步过的版本，本地在此期间又编辑过）——时视为已知自有版本：以这次 `GET` **自带**的强 ETag 按 `If-Match` **有界地重推一次**（只是一次新尝试；失败标签不原样重发、不循环），仍 412 才按分叉处理，不把他端修改当成自己的旧写入、也不把自己的旧写入当成他端修改。远端已是当前本地稿时按整资源自愈直接 `CLEAN`；不同版本留 `CONFLICT` 与快照。当前世代结果不明的尝试与之相符时同样只补发一次（见上条）。观察到删除、换绑或异物即中断绑定连续性：之后不再按值恢复，按失源 / 分叉处理。
      - 语义比较的边界（`IcsSemantic`，用于 412 自愈、分叉判定与所有「是否同一份正文」的对账）：属性按「名称 + 参数 + 原值」逐项比较，只忽略 `DTSTAMP` / `CREATED` / `LAST-MODIFIED` / `SEQUENCE` / `X-MOZ-GENERATION` 这些同步会改写的元数据；嵌套组件（`VALARM`、`VTIMEZONE` 内的子组件）递归适用，组件名参与比较，子组件里的 `DURATION` 等属性一律按原行比较。结束属性按 RFC 5545 §3.8.5.3 与 §3.3.6 读：重复事件的 `DTEND` 给出首实例起止的瞬时之差，后续实例沿用同一**精确时长**；`DURATION` 对每个实例重新施加同一**名义时长**——周、日按日历推进，再加时、分、秒。因此 `DTEND` ⇔ 只含时、分、秒的 `DURATION`（如 `PT1H`）对任意规则（含无界规则）恒等价，跨夏令时换时也成立；含周、日分量的 `DURATION`（如 `P1D`）⇔ `DTEND` 只有每个实例的精确时长都相同才等价：有界规则（`UNTIL` / `COUNT` / 非周期 / 仅 `RDATE`）逐个实例核对（实例集合 = `DTSTART` + `RRULE` 全部实例 + `RDATE`（含早于首实例、落在历史换时时期的 `RDATE`），再按 `EXDATE` 排除，有界与无界两种证明都用这一集合；纽约 10 月 31 日 08:00 的实例写 `P2D` 结束于 11 月 2 日 08:00，比 `DTEND` 的精确 48 小时晚一小时 ⇒ 不等价），无界规则无法逐实例证明，仅当该时区首实例之后再无换时才等价。证明成立时两种写法归一为同一个键（首实例的精确时长，`endComparisonKey`）。以下情况证明不了，`DTEND` / `DURATION` 按原行比较：开始时刻是浮动时间或 `TZID` 无法严格解释（未知区名且资源内没有声明，或内嵌声明是季节性的；单一固定偏移的内嵌声明可以严格解释自定义 `TZID`，不妨碍归一化）；`DTEND` 与 `DURATION` 并存；`DTEND` 的值类型或时区绑定与 `DTSTART` 不同；墙钟落在换时的缺口或回拨歧义段；负时长；`RDATE;VALUE=PERIOD`；带名义分量的 `DURATION` 遇到同 UID 下不带结束属性的例外（例外继承的时长随主组件写法而变）；展开超出预算（每个组件 4 096 个实例、100 000 个生成步数、50 ms 线程 CPU，被 `EXDATE` 排除的候选也计入，任一触顶即按原行比较，不截取窗口、不抽样）。全天事件按日历日计，二者恒等价。其它任何属性值或参数不同（含 `TZID` 名字本身、提醒触发值、例外实例、状态、附件）都是内容不同，不得自动收敛；无法判定时按「不可互换」处理——宁可把同义改写判成分叉交给用户，也不把真实改动判成未变。本条是**日历语义等价**；恢复预览的四字段逐字比对与破坏性请求的完整表示核对是另外两种比较（见「通用提交记录」与阶段 C 的还原一段），不互相替代。
      - 已绑定备用路径（`remote_href` 已指向它，如 `CREATE` 认领之后）的 `UPDATE` 412 走本段常规 412 自愈与分叉判定（确实分叉 ⇒ `CONFLICT` + 快照），不走 `CREATE` 的备用路径认领分支；认领只属于尚未绑定的 `CREATE`（且只认该字面路径上已确认的尝试），其分叉结果为 `ERROR` + 快照。两条路径都不因主事件槽位相同就覆盖远端。
   - **`MOVE`（跨日历移动）**：
     - Step 1：向目标日历 `op.target_href` 发 `PUT` + `If-None-Match: *`（每次发送都是一条新尝试，见「通用提交记录」）；获确认（2xx 或按已确认尝试对账认领）时，在同一事务内把**确认事实**写进清理态（`sync_outbox.confirmed_target_href / confirmed_target_ics / confirmed_target_etag`）：实际获确认的**字面**目标路径、获确认的整份正文、提交时的行版本、目标自己的标签及其来源；源 href / `old_etag` 独立保留。较新的本地编辑等待后续 `UPDATE`——重试中途被编辑过的行正文不得冒充已上传版本，后续还原 / 回迁生成的墓碑正文取该路径实际落盘的那份。目标标签**可空**：目标全程没有提供（有效）标签时写 `NULL`，禁止从旧源行、`old_etag` 或上一份目标版本补值；
     - Step 2（首轮、退避重试、弱 / 缺源标签、延后清理、`DELETE` 412 后的重发、重启续跑都走同一个删除入口 `cleanupGate`；是否已确认源删除持久化在 `sync_outbox.source_deleted`，已知源已删只续做目标复核，不重复 `DELETE`）：同批共迁成员（主行 + 随行的分离例外）在**第一条**源 `DELETE` 之前全部通过步骤 1 且整组目标复核通过——不只看兄弟 outbox 的 `target_href` 是否为空，任一成员未获确认则整组零 `DELETE`；已先完成自己清理的成员在整组结算前仍留在其余成员的复核集合里（共迁成员键随清理态持久化到全组结算，表 `sync_move_cohorts`），不因它的 outbox 已清而退出门禁——已结算成员的目标已换版 / 已失 / 身份不明时没有别的行会为它报错，由仍在清理的成员落下这条错误并保留自己的源副本作可还原快照，等用户核对两个日历后再继续；每个成员发 `DELETE` 前仍以自己的目标作最后一次读取，后续发现任一成员分叉则停止余下清理（不承诺系列原子提交）。然后每次发送固定按 **整组目标复核 → 源完整表示与槽位 → 目标 `GET` 最后复核 → 复查本地同世代清理任务与系列资格并登记本次请求条件 → 源 `DELETE`（`If-Match`）**：源预检先判定槽位（Same / Different / Unknown）：Unknown 保留源与目标按退避重试，Different 或不同正文且没有原版本依据时保留源并落冲突；已配对的源强标签只有在预检 `GET` 读到的强标签仍等于它（或 `GET` 漏带强标签）且正文指纹仍匹配原配对记录时，才拿它作 `If-Match` 保护原版本；操作的 `old_etag` 为空（清理途中改派后重建的操作）时，这次预检 `GET` 自带、且仍是引擎在这条源路径上按正文指纹配对过的强标签同样是独立确认的源强标签，可作 `If-Match`（同标签下重排过的正文指纹不符，不算配对）；预检已读到换版（新强标签，或标签未变而正文已不是登记的那一版）、是弱标签或没有配对记录时，不以已知过期的标签发 `DELETE`——只有源整份正文（完整表示，不是语义相等）等于已确认的目标版本、或等于本行更早世代（`generation` 小于当前清理任务的世代）在这条源路径上自己发出且未被拒、结果未知的那次提交（`ownLostWriteAt`），且源 `GET` 自带有效强标签才可试删，否则零 `DELETE`，以该次源 `GET` 的 href / 正文 / 标签落冲突。初发与 `DELETE` 返回 412 后的补发走同一入口、同一顺序，且自有目标 `GET` 始终是 `DELETE` 前的最后一次读取；412 之后最多补发一次（单轮严格最多两次 `DELETE`），补发前的复查再遇 412 等失败时只读源与目标落冲突，绝无第三次。目标复核必须命中确认的字面目标、Same 槽位、完整表示与确认正文一致，有已确认强标签时还要求这次 `GET` 自带相同的强标签（缺失、转弱、换标签或同标签异正文均不放行；只出现弱标签时它只当观测值，与已确认标签相抵触则停止并重新核对）；目标一路无标签时以完整正文和确定槽位核验；复核发现目标已换版或出现分叉时保留源副本、冻结自动清理，并以迁入路径（目标）为来源保存可恢复快照。删除授权只依据目标路径上**已获确认**的正文（步骤 1 的确认事实）；没有确认正文的旧状态（升级前遗留的清理态）只在该行挂着的 outbox 是仅清理 `MOVE`、仍绑定目标字面路径、行上的目标强标签在 `sync_tag_pairs` 里有带正文指纹的配对记录、且目标这次响应自带与之一致的强标签时才取行正文，否则保留源并落可处理的错误（零 `DELETE`）。源预检 404 / 410 时先按源字面路径与发起世代持久化 `source_deleted = 1`，再进入目标事后核验。步骤 2 期间每一次落错误、确认与请求登记都以发起时的操作世代为条件（`expectedGeneration`）：每次网读之后行已被改派（outbox 世代已换或已清）时，旧结果不得落到新世代上——过期错误不冻结新世代的行，迟到确认不结算新世代的操作；请求条件登记落库失败则这一次不发 `DELETE`。任何分支都不发无 `If-Match` 的裸 `DELETE`；步骤 1 之后才产生的本地编辑从未到过目标副本，不能拿来判定「备份与目标一致」（他端恰好把备份改成同样正文时会删掉他端改动在服务器上的唯一副本）——缺证据时保留源副本并落错误；每次网读之后、发送之前复查本地同世代清理任务，用户若已改派或取消本次 `MOVE`，不按旧目标处理；
     - Step 1 获确认时就在同一本地事务把该事件主键切到目标位置、将 outbox 原子降级为一条仅清理 `old_remote_href` 的补偿清理任务（确认事实随清理态保留到步骤 2 或相应墓碑结算完毕），不等待 Step 2 的网络结果；Step 2 因网络失败时由这条持久化的清理任务退避续跑，避免下次重试重复 `PUT` 到目标。拉取时按源、目标所属日历保护对应 href，防止重新导入待删的源资源。两个 URL 上的读取与删除不构成原子操作：接受这个协议窗口，保留**事后目标 `GET`**（源 `DELETE` 之后、确认之前；源已返回 404/410 与 `DELETE` 响应丢失后的续跑同样要做）：只有同一确认版本仍在才完成步骤 2；同槽目标已换版 ⇒ 以本地稿、确认正文和该目标快照落可恢复错误，不静默 `CLEAN`、不回写旧正文；明确缺席 / 异物且源也已失 ⇒ 用现有救援以 `If-None-Match: *` 安全重建（已被占用走备用路径）；槽位 Unknown 或暂不可读 ⇒ 保留本地正文与清理门禁（退避重试）。完成时按**最后核验到的目标版本**落库 ETag，目标一路无标签则写 `NULL`。重启语义：源 `DELETE` 发出前先按源字面路径与发起世代持久化本次请求条件与阶段（`source_delete_etag`），登记失败则这一次不发；已知源已删后重启只续做目标复核；`DELETE` 发出后、记下成功前崩溃则结果未知，续跑先读源、重新探测两端，`MOVE` 步骤 2 的 `cleanupGate`、发包前复读与「本次 `MOVE` 已被本地删除合并成 `DELETE`」的合并分支是同一口径：源已不在（404 / 410）才清掉请求阶段并同样记 `source_deleted`（合并后的 `DELETE` 墓碑也记），此后不再碰源路径：`MOVE` 进入目标事后核验，合并分支只继续处理其余目标副本（同一轮没推完时，续跑同样跳过源路径，哪怕他端已在源路径放回同正文）；这次读取失败（网络 / 5xx）或槽位无法确认只退避重试，读到异物落冲突，都不发 `DELETE`；源仍在且是本行的槽位时，只有这次 `GET` 的强标签仍是请求条件里的那一枚（缺失、转弱、换标签都不算）、且读到的远端正文仍是原授权的完整表示，才沿用原强标签续发一次条件 `DELETE`——原强标签在配对记录里有正文指纹时，完整表示指按这次读到的远端正文核对的配对指纹（不回退到与获确认的目标版本比对，正文恰好等于目标版本也不算）；没有配对记录时指源整份正文等于获确认的目标版本，或等于 `ownLostWriteAt` 认可的本行更早世代留痕。强标签已换、或同标签异正文时，无法排除「他端删除后另存 / 重建的副本」，以这次读到的源作快照落冲突、零 `DELETE`，不因目标仍在就补删新源；同标签且完整表示未动与「请求从未被处理」无法区分，续删并走常规核验（终审补充裁决定案）。合并分支核验不过不落到只按本地行正文的常规核验。已删源无法保证恢复原 href / 标签，不能覆盖重建的源。
      - 目标副本守卫：仅清理态补偿任务在重推前先核验目标副本仍在且与本行身份一致；Step 2 的 `DELETE` 成功后、确认前再核验一次；清理退避重试期间发 `DELETE` 之前也核验。核验不只看身份，还看目标副本此刻是否仍持有删除授权所依据的那份版本（[authorizedTargetIcs]）：有已获确认的目标正文时要求整份相同，没有已知正文时要求行上绑定的强 ETag 与目标这次响应自带的强 ETag 相同——步骤 1 之后目标副本可能已被他端改成另一份正文，此时 412 回查拿「步骤 1 提交的正文」比对源副本，他端恰好把源副本也改成同一份正文就会删掉该版本在服务器上的唯一副本。目标已被他端删去或顶替时：源资源仍在 ⇒ 把行切回源日历继续清理；源与目标皆已不在 ⇒ 不确认（确认后拉取会把本地唯一行当作远端删除清掉，两端全丢），而是在同一事务内把行还原为未上传（`remote_href = NULL`、`NEW_LOCAL`）并以 `CREATE` 重新入队，本轮立即向目标日历重建；原目标路径已被异物占用时改用 `<uid>-<行 id>.ics`。回迁（备份墓碑探测后发现源端已失）与重建两条路径的备用路径只对事务内确认仍是当前目标的那个已探测 href 启用：在途期间用户已把行改派到其它日历时，不套用原日历的占位结果，也不把行改写到未探测过的备用路径。Step 1 遇 412 时（这次 `PUT` 没有落盘，它发出的正文随即按尝试号记为被拒、不再是证据；同一正文若有更早一次结果不明的尝试，那条记录不受影响）同样先 `GET` 迁入路径做对账。迁入路径是尚未确认归属的新目标，不按值恢复、也不发 `If-Match`：远端正文整份等于本行在这条字面路径上**已确认**的尝试 ⇒ 按常规确认并在同轮继续步骤 2（本地此后又有编辑时，以这次 `GET` 自带的强标签先把本地最新正文条件写上去，成功后才确认步骤 1；其间再次 412 只退避重试，不删源、不落冲突；没有强标签就直接确认）；等于一次结果不明的尝试、路径相同的恢复基线或同正文的独立副本 ⇒ 都不是归属证据，走下面的「没有证据」分支保全源端（行落 `ERROR`，源与目标各自保留）。本行在迁入路径上没有任何证据（同 `UID`、同文件名、正文恰好等于本地正文或本次提交都不算）⇒ 先核验仍在源日历的备份副本再决定怎样保全源端——源端读取 5xx（含 501）只按退避重试、`MOVE` 保留，不判成分叉，4xx 才是永久错误；无论源副本仍是已知版本（`old_etag` 存在、本次源 `GET` 带强 ETag 且二者相等、整份等于迁入路径正文）还是已被他端改动，都不以本地正文覆盖迁入路径：源端没变只证明源端没变，不能替迁入路径上那份可能是他端独立写入的资源签发覆盖许可 ⇒ 一律行落 `ERROR`（outbox 移除）、迁入路径与备份都原样保留，可还原快照取该次已核验的**源**副本（来源 href = 源路径，即该行真正的远端副本）；源已不在（404 / 410）或已被异物顶替时，迁入路径上这份同身份的正文就是本事件在服务器上仅存的版本，改以它作快照（来源 href = 迁入路径），源端是异物时绝不把异物存成快照；主 `UID` 不同时复用那次 `GET` 响应走常规 412 处理。核验源副本期间（含退避后的续推）用户若已改派或取消本次 `MOVE`，不按旧目标处理。步骤 1 改用条件 `PUT`（`If-Match`）后再次 412 同样按退避重试。回迁与重建登记的恢复基线只取墓碑自己登记的提交正文（备份副本上最后一次获确认的正文）：墓碑行正文可能夹着从未上传的编辑，缺提交记录时不登记任何基线，这份行正文也不构成任何删除授权。
      - 同源分离例外行随行共迁时，每个例外行在目标日历使用自己的文件名（原文件名；缺省或与主行同名时用 `<uid>-<行 id>.ics`），分配时避开主行、发起编辑的入口行本次已选定的路径、目标日历已有的同 UID 存活行以及同 UID 行已排队的目标路径（跨等价百分号编码按规范化路径比较），避免两个例外被分到同一路径后第二个 `PUT` 落 `412`。
   - **`DELETE`**：删除类操作与 `MOVE` 步骤 2 是**两个流程**（`pushDelete` 与 `cleanupGate`），只共用同一套证据口径——删除许可只来自该行在目标字面路径上独立确认过的绑定与强标签，两者都不发无 `If-Match` 的裸 `DELETE`；`MOVE` 步骤 2 另有「源 → 目标 → 本地同世代清理任务与系列资格」的共享门禁与发送前持久化，普通 `DELETE` 不走那套门禁。三种记录各司其职——路径提示（被拒记录）只用于定位失败残留，不派生任何 `DELETE`、也不因它占用路径而淘汰独立的 `CLEAN` 行；待探测墓碑（结果未知的尝试）保留来源与尝试身份，只触发只读探测，同正文也不自行升级为可删；已授权删除只来自源自己的绑定与已确认版本。对 `remote_href` 发 `DELETE`（`If-Match` 只用强 ETag，且必须是本行在这条字面路径上按「标签 + 登记正文指纹」配对过的：行内 ETag 缺失、是弱校验或未配对时先 `GET` 核验，只采信与正文比对**同一次** `GET` 响应自带的强 ETag，拿不到就记协议问题退避，绝不发无条件的 `DELETE`；404/410 视为已删除成功；响应归类与 `PUT` / `MOVE` 源 `DELETE` 共用同一套 `writeOutcome`：可确认的只有 200 / 201 / 204（`207` 按成员状态解析，本成员明确成功才算确认），取不到本成员状态、成员失败或其它非标准 2xx 一律按结果未知处理，且所有落入未知分支的 2xx（`202` 记为「已接受、未完成」的未决类型、`206`、未知 `207` 等）都按可重试退避、不结算、保留墓碑与 outbox），成功后物理删除本地行（级联删除 outbox）；若 412 则 `GET` 远端版本让用户在冲突面板决定「强制删除远端」或「放弃删除并恢复本地事件」。移动期间被删除、临时还原到源日历充当备份的行，在 `DELETE` 成功后再核验一次源副本：源已被他端删去则立即在源日历重建（路径被异物占用时改用 `<uid>-<行 id>.ics`），绝不同时丢掉两端副本。删除备份前的首次探测若发现源端已不在或已被异物顶替（200 但非本行身份 / 404），不直接撤回备份墓碑回迁原路径：先核验备份副本仍在且为本行身份才发出 `DELETE`；备份副本也已失去（404 / 被顶替）时清掉墓碑并在源日历本地重建（源路径被占用时用 `<uid>-<行 id>.ics`），核验本身失败则按退避重试并保持删除门禁。回迁目标路径被异物占用时同样改用 `<uid>-<行 id>.ics`。核验备份时以**已知**的备份 ETag 作为删除前置条件：墓碑正文取备份副本上最后一次获确认（已上传）的正文，而不是还原时可能尚未上传的在途编辑；备份正文整份等于这份已知正文时才采纳核验读到的强 ETag 去删除（采纳的同时把这次 `GET` 的标签与**同一响应**里的备份正文登记为还原行在备份字面路径上的配对凭据，下轮迁回的源 `DELETE` 才带着本行配对过的标签；墓碑为别的标签登记的凭据不转作它），备份正文已与它分叉（他端改过或新增例外）则不以新 ETag 删除，保存远端快照并保留备份供用户处理。墓碑没有提交记录（旧版引擎留下的在盘状态）时，墓碑的本地正文不是删除凭据：只有备份的 ETag 仍是墓碑记录的已知 ETag 才删除，备份已被改过（即使恰好等于墓碑正文）同样保留备份并保存快照。`UPDATE` 的条件 `PUT` 直接返回 404 / 410 与「412 后回查确认失源」走同一入口：都先核验备份副本，不等到墓碑任务到期。整份比较采用保守口径：属性名与参数名不区分大小写，参数值只对 RFC 定义为大小写不敏感的记号（`VALUE`、`RELTYPE`、`RELATED`、`ENCODING`、`ROLE`、`CUTYPE`、`PARTSTAT`、`RSVP`、`RANGE`、`FBTYPE`、`SCHEDULE-AGENT`、`SCHEDULE-FORCE-SEND`，以及 `FMTTYPE` 的媒体类型、`LANGUAGE` 的语言标签）归一化，其余参数值（含 `DIR` 等 URI、`CN`、`TZID`、未知参数）保留大小写；每个参数值带边界参与比较（带逗号的单个引号参数值与两个参数值不等），文本值的尾随空白是正文的一部分，`DTEND` / `DURATION` / `DTSTART` 上未被时刻语义吸收的参数（含 `X-*` 扩展参数）照常比较，只归一化可确认等价的传输差异（折行、参数与属性顺序、引号有无）；`DTEND`↔`DURATION` 只在两者对本事件的每个实例都表达同一结束时刻时才归一化（`DTEND` 是全部实例共用的精确时长，`DURATION` 是逐实例重新施加的名义时长，规则与预算见上文 `IcsSemantic` 一条；RFC 5545 §3.8.5.3、§3.3.6），证明不了就按原行比较；嵌套子组件（`VALARM` 等）里的 `DURATION` 及其它属性一律按原行比较，不被事件结束时刻的归一化吸收。`UPDATE` 失源（412 / 404 发现本行源资源已不在）时复用同一套备份核验与占位避让：先核验备份副本仍在且为本行身份才撤回墓碑并排入指向已探测 href 的 `MOVE`；备份核验处于退避中不得绕过核验直接回迁原路径。用户取消迁移、行改派或在途取消时保留源与目标副本，并在同一事务撤销该次操作的清理许可；失败回查（读失败、槽位 Unknown）不判失源、不以异物为由清掉探测墓碑，按退避重试，稳定的结构歧义交人工处理。
   - **错误处理**：网络/超时/429/5xx 使用指数退避（30s → 2m → 5m → 15m）保留队列（对目标 `PUT` 的 501 例外，按永久资源错误处理；`MOVE` 对账读取**源**副本的任何 5xx 含 501 都只退避）；鉴权或证书错误保留本地操作等待处理；永久资源错误（400 / 403 / 405 / 415 / 422 / 501）标记 `ERROR`。队列错误使用固定文案，避免把服务器返回和异常原文写入数据或展示。
3. **阶段 C：后 Pull（逐日历独立隔离）**
   - 对每个日历：先通过 `ctag` 快速比对（支持且 `ctag` 未变且本地无强制全量标志时可跳过 `REPORT`，但当本地事件数异常或用户触发「重置同步状态」时强制跳过 `ctag` 短路）；
   - 优先使用 `REPORT sync-collection`：
     - 携带 `sync-token` 增量拉取；若服务器返回 `403`/`409`/`412(valid-sync-token)`，清零 token 并在本轮立即执行空 token 全量拉取；
     - 对空 token 全量结果执行成员对账（仅清扫 `CLEAN` 且已知 `remote_href` 但本次未出现且未解析失败的本地行）；
     - 每页结果都逐条处理（同一次有效轮次里同一规范路径的多种字面别名先收齐合并，见下）；`sync-collection` 条目缺失 `calendar-data` 时逐条 `GET` 补全；任一页不完整、返回 507、成员属性读取失败或补读失败都保留当前 `sync-token` 与 `ctag`（本轮不推进游标、不作为完整对账依据），失败的 `propstat` 既不算成员存在也不算成员级 404。
   - 若服务器不支持 `sync-collection`（405/501），日程回退到宽窗口 `REPORT calendar-query`（如过去 180 天 ~ 未来 365 天）。待办另作无时间窗查询，见 §16.3。
   - 本地正处于 `NEW_LOCAL / MODIFIED_LOCAL / DELETED_LOCAL / CONFLICT` 的事件在 Pull 阶段严格受保护，绝不静默覆盖（仅在本地脏数据且远端 ETag 变化时升级标记 `CONFLICT`）。`ERROR` 行同理，且不走「ETag 等于行内 ETag 即跳过」的短路：远端正文与本地不同（存在未确认的本地编辑）时只更新远端快照并保持 `ERROR`，即使 ETag 未变也补存快照（已有同一快照则不重复计为冲突）；远端正文回到与本地相同才覆盖并清错；行处于出错本地删除、仍挂着 `MOVE` 或尚未绑定远端路径（`remote_href` 为空）时拉取不触碰该行。`UPDATE` 被永久拒绝落 `ERROR` 前先 `GET` 当前绑定路径，身份一致则把这份已读到的正文（来源 href = 绑定路径）直接存为快照，读不到（404 / 5xx / 异物）才清掉相关日历游标，让同轮阶段 C 全量拉取补救；`MOVE` 对账判分叉时把刚核验过的**源**副本正文（来源 href = 源路径，即该行真正代表的远端副本）存为快照，不以目标路径上的分叉副本充数（源已不在或已被异物顶替时例外：取迁入路径上同身份的分叉，来源 href = 迁入路径）。出错的行已绑定远端路径时，只有其**绑定路径**上的资源才可作为该行的远端快照；绑定路径之外的同 UID 资源（如目标日历上未获确认的分叉、另一份同 UID 资源）在拉取时作为独立资源另插一行，不改写该行快照，也不因其 ETag 或正文与本行相同而跳过它。远端快照随写记下来源 href（`conflict_remote_href`）；「还原远端版本」在 outbox 已空、行已绑定且提交记录仍停在绑定路径时只接受来源 href 等于绑定路径的快照，旧版引擎写下的来源不明快照一律拒绝。详情页的「还原远端版本」与冲突面板的「使用远端版本」共用**同一个写事务**，把用户实际看到的那份快照（来源字面 href、ETag、是否远端已删、整份正文——四字段，`RemoteSnapshot`）随操作传入：事务内先重读行、适用状态与这四字段，不一致立即抛 `RestoreRejectedException`（提示「远端版本已更新，请重新确认」）且不改动任何数据；再核对恢复路径、槽位、占位身份与版本、未决工作与系列 / 墓碑依赖，最后在同一事务淘汰允许淘汰的占位并写还原，失败整笔回滚；远端已删的点击同样先核对预览与路径。恢复到**目标**快照的步骤 2 错误与恢复到**源**快照的旧逻辑按快照来源分派：不把目标正文写回源，也不排队删除被选中的目标。`canRestoreRemoteVersion` 是纯本地只读检查（同一读视图里的行、快照、占位、outbox）：打开面板、重复打开、拒绝一次过期点击都零持久化副作用，读面板时不刷新快照。占位不无条件让位：`CLEAN` 只说明没有待上传的编辑，ETag 没有大小顺序、设备时间也不足以确定两次观测的先后——不同正文的 `CLEAN` 占位证据不足时返回 false；整份表示一致（只容许已知行尾差异）的重复可维持本地优先还原，同正文而标签不同不妨碍本地去重，但不得从占位借标签作以后覆盖的凭据；强标签相同而正文相异、占位有 outbox / 墓碑 / 错误 / 未同步编辑 / 依赖时都保全；确证为独立的别名不拦截、不淘汰，未消歧的别名可阻止双重绑定，不可据此刷新或删除。「重新核对」由同步层执行（`canRestore = false` 时仍可经同步触发，日历游标未变也一样）：在 SQLite 写事务**之外**对快照来源的准确路径重新 `GET`，写回前在写事务内重读行与占位并重算同一判定（核对期间行或占位已变 ⇒ 过期观测，零写）：服务端仍是快照这一版 ⇒ 过期占位让位；服务端是占位这一版或第三版 ⇒ 只把**整对**观测（正文 + 它自己的标签）换入快照，展示后由用户再次确认；`404` / `410`、离线、异物、身份或观测次序不明 ⇒ 不销毁唯一快照或另一份正文，过期点击本身零写。只重排属性也会改变用户看到的原文：恢复预览的四字段不能用 `IcsSemantic.equal`、无标签或同标签替代，既不能在读面板时「只刷新标签」，也不能把旧正文配上新版本标签。同一快照去重以来源 href（规范化后）相同为前提：远端给了 ETag 按 ETag，没给 ETag 再按整份快照正文（含 `VCALENDAR` 封套）比较；正文、ETag、来源 href 作为一组一起更新，来源由 A 变为 C 的快照不被当作同一份。阶段 C 的查找、快照去重与成员对账默认按规范化资源路径比较（等价百分号编码、绝对 / 相对 URL 落在既有行上，不插第二条行）：同一日历内绑在等价路径上的行就是同一条远端资源——服务器换一种拼写报回时（含 ETag 已变化的新版本、资源已删除）落在既有行上，不插第二条行，未改动的本地编辑也不因拼写不同被判成冲突；等价查找对两种拼写方向都成立（行绑在编码拼写上、服务器改回规范拼写时同样命中），且只在该日历内恰有一条行占着这个规范路径时才合并。唯一例外是服务器在**同一次有效轮次**的各页里用多种写法报回同一规范路径上的多份资源（如 `custom.ics` 与 `%63ustom.ics` 各一份正文）。登记共享路径的存活证据只认**同日历两个不同字面成员各自带成功完整内联正文**（或各自经同路径补 `GET` 证实存活；条目因本行在途而被跳过读取正文时，报告自身以成功 `propstat` 证明它的存在，同样计入）的条目，收齐该轮各页后才登记，且登记在归属过滤之前；同一规范路径报回多种字面写法的疑似共存组里，归属本行（`owned`）的 tag-only 条目同样须补 `GET` 证实存活——报告里一枚孤立的标签不说明这条写法上真有资源，仅凭它不登记 `sync_shared_paths`、也不把这条路径上的行按字面匹配拆开；只有标签、属性全部失败（失败的 `propstat` 既不证明成员存在、也不是成员级 404）、缺席或失败的补读都不能单独作为存活证据——这类成员不登记共享路径、不按缺席清扫本地行，该轮不推进游标、不作为完整对账的依据。确属多份资源时：那是它眼中的不同资源，各自成行、互不覆盖；这些规范路径记入 `sync_shared_paths`，此后该日历上这些路径只按**字面路径**匹配——另一种拼写上报回的新版本或 404 都不动这一行，在途操作涉及的资源与成员对账同样只认字面拼写；请求与落库的 `remote_href` 始终沿用服务器给出的原始拼写，规范化只用于比较。步骤 1 被拒的 `MOVE` 残留行（行已切到目标日历、`remote_href` 仍是源日历的资源、outbox 已移除）所绑定的源路径资源仍交该行按快照规则处理，不因它同时是待清理的源资源而被跳过，也不在源日历另插一行。该源副本与行正文相同时只补存快照（多一个「还原到这份远端副本」的入口）、保持出错态且不计为冲突；而迁入路径上后来出现的相同正文不代表这次推送获确认，照上面的规则另插一行、不认领。源已失（404 / 410）时迁入路径上同身份的分叉作为独立快照记录（来源 href = 迁入路径；目标 `GET` 没有强 ETag 时同样记录，不提前退出对账），「还原远端版本」接受这份快照并按其确切 href 原子还原，同时保护该路径上的其它行。还原落库前核对**快照确切路径**上的占位行（只取字面同路径的那一条；服务器未在这条路径上区分多种写法（`sync_shared_paths` 无记录）时，该日历内唯一一条绑在等价写法上的行也算占位；已区分时另一种写法上是独立资源，字面路径上没有占位就是没有占位，绝不从等价写法里选其一）：占位行不是 `CLEAN`（有待处理的本地改动或错误）时拒绝还原；占位行 `CLEAN` 但与快照不是同一版本时同样拒绝且不改动任何数据；随后同步层在写事务之外对快照来源的准确路径重新 `GET`，若服务器是占位这一版或第三版，只把整对观测（正文 + 它自己的标签）更新进快照，提示用户确认后再还原；只有占位行 `CLEAN` 且与快照同版本时才淘汰它并把行绑到快照的确切 href——过期的快照永远不能顶替路径上更新的版本。同一规则约束推送确认时的过期淘汰（`CREATE` / `UPDATE` 确认与 `MOVE` 步骤 1 获确认后写入目标路径之前）：只淘汰字面同路径的过期 `CLEAN` 占位行；服务器未区分写法时，等价写法上的 `CLEAN` 行是同一条资源的旧拼写，同样淘汰（同一资源只允许一行持有）；已区分时另一种写法上的行是它眼里另一份独立资源（可能是那份资源在本地的最后一个副本），写入字面路径不需要它让位，未经对账不得淘汰。过期占位让位所依据的「同版本」只比较整份正文（换行差异不计）：正文相同就是同一份表示，服务器重新保存后换了强标签不构成版本差异；强标签相同而正文不同不构成同版本，任一边缺 ETag 或是弱校验时同样只比正文。还原入口被不同正文的 `CLEAN` 占位挡住的快照，每轮同步后由同步层在写事务之外对快照来源的准确路径重新 `GET`，写回前在写事务内重读行、占位与占位所依赖的还原目标（`resolveBlockedSnapshot`，期间已变 ⇒ 过期观测零写）：预览标签与观测标签的空 / 非空变化（`null → 有值` 或 `有值 → null`）与标签换值同样视为版本证据变化——只有正文一致**且**标签也匹配才是快照这一版，占位确无待办时让位；否则整对换入（正文 + 这次 `GET` 自己的标签）、保留占位，待用户再次确认。步骤 1 失败的 `MOVE` 残留要以远端快照接管迁入路径时，快照必须带强 ETag（之后对这条路径做条件写入的门槛），带弱标签的快照过不了还原门槛。快照与槽位身份按解析后的实际实例比较：`RECURRENCE-ID` 字面相同而 `TZID` 不同（或日期 / 浮动 / 绝对时刻类型不同）的是另一个实例，既不能作为本行快照，也不能充当 `MOVE` 对账、备份核验、失源探测的依据。反过来，同一个实例换一种写法（东京 `20261102T003000` 与 `20261101T153000Z`）仍是同一槽位（`RecurrenceSlots`）：先在本地原文里按字面值定位组件并解析出实际实例，再到另一段原文里认这个实例——字面值相同的组件优先（它解析出别的实例时就是另一个实例，不再在其它例外里找），其次取同 UID 的例外里解析后实例相同的那一个。带时区的 `RECURRENCE-ID` 按资源内 `VCALENDAR` 声明的时区（没有声明时退回时区库）落成绝对时刻；浮动的 `RECURRENCE-ID` 只在主事件带时区时沿用主事件开始的时区；纯日期 / 浮动墙钟 / 绝对时刻三者互不等价。任一方无法解析、找不到组件或时区无法确定（未知 `TZID` 没有声明，或声明无法解析）⇒ 实例身份**无法确认**（三态判定 `SlotVerdict`：相同 / 不同 / 无法确认）：无法确认时既不当成同一实例的副本，也不断定是另一个实例——不放行覆盖、删除、确认、重建，也不把它当异物去救援（按退避重试，或以它作可还原快照落 `ERROR`，由用户看过内容后决定；只有确定是另一个实例的快照才拒绝还原）。资源自带的 `VTIMEZONE` 是单一固定偏移声明（如自定义 `TZID` 固定 +01:00）时可以据此证明两种写法指向同一实例；季节性或残缺的内嵌声明同样算无法确认，不回退到时区库按同名区另算（同名声明既然存在，就说明资源另有定义）。`STANDARD` / `DAYLIGHT` 每个观测期必须恰有一个合法的**本地** `DATE-TIME` 起点：显式 UTC 的 `Z`、带 `TZID` 参数（即使同名）、纯 `DATE` 或非法值都令严格绑定 Unknown；检查原参数，不让宽松解析丢弃 `TZID` 后再比较（固定偏移与同份季节声明两条证明都经过这一检查）。合法的季节声明且同墙钟、同上下文时保留 Same，显示层仍可容错。同一份原文里 `RECURRENCE-ID` 字面重复（含取消的例外又被 `EXDATE` 排除这类歧义）⇒ Unknown：不认领、不完成步骤 1 / 2、不判失源、不重建、不以异物为由清掉探测墓碑；读失败可退避，稳定的结构歧义提供人工处理入口（人工查看 / 恢复 Unknown 快照仍服从准确路径与占位限制，不由此派生自动删除权），Different 才按确定的异物处理。`UPDATE` 被永久拒绝的响应落库前校验发送时的行版本、操作与规范化路径：其间用户在同一路径上保存的新编辑不被旧响应冻结成 `ERROR`。

---

## 7. UI 与交互技术规格

### 7.1 Material 3 设计体系与三视图排布
- **全局 M3 视觉系统**：冷灰蓝多级 Surface 色阶（浅色 `#F6F8FC` 画布 + `#FFFFFF` 分组圆角卡片，深色 `#0F131A` + `#151A24`）、`CalSectionCard`（18dp 圆角 + 0.5dp 描边）、等宽数字排版（`fontFeatureSettings = "tnum"`）、Edge-to-Edge 状态栏/导航栏适配，以及可选 Android 14+ 动态取色（`AppSettings.dynamicColor`）。顶栏与行级动作统一使用图标按钮，表单主提交与对话确认保持文字按钮。
- **字阶与颜色体系**：正文界面只用 `CalWidgetTypography`（M3 15 档）；日历网格与快捷创建的紧凑字阶集中在 `CalTypography`（`ui/theme/CalTypography.kt`），按用途命名、全部启用等宽数字 `tnum`：9sp 内联农历（`lunarInline`）、10sp 月视图色块 / 「+N」/ 小月历日号（`chipMonth` / `chipOverflow` / `miniMonthDay`）、11sp 周数（`weekNumber`）、12sp 周视图色块 / 日期头星期名 / 小月历标题、14sp 日号（`dayNumber` / `weekHeaderNumber`）、快捷创建的 28sp / 18sp 等宽时间字段（`timeField` / `timeFieldSmall`）、22sp 拨盘数字、18sp 抽屉标题、14sp 顶栏动作文字；视图里不再各自定义 `TextStyle`。颜色只有两套 `ColorScheme`（浅 / 深完整定义）加 `CalWidgetColors` 的四个语义色（按 `LocalCalDarkTheme` 分支）与挂件的 day / night 色对，主题目录之外唯一的硬编码色是色块深字 `INK`。对比度实测（WCAG）：正文 16.2 / 15.4、次要文字 7.1 / 8.9、周末色 4.8 / 8.2、主色文字 4.2 / 10.7（浅 / 深）；相邻月日期弱化到约 4.7 / 4.3 以上；实心色块文字按「白字 ≥ 3.0 用白字、否则深字」取色——这是为观感做的取舍：中等饱和度的橙红 / 绿色白字为 3.4–3.7，满足大字阈值而非正文的 4.5，若要提高可读性可把阈值提到 4.5（更多色块会换成深字）。
- **顶栏**：`CalendarTopBar` 测量实际标题、副标题与状态标签宽度，以完整标签、短标签、图标顺序适配。图标态仍挤压标题时，把操作放在下一行右侧。视图与同步共享等高的无底色图标按钮 `StatusCapsule`（48dp 最小点击区，`clip(RoundedCornerShape(50))` 让按下反馈呈胶囊形而不是点击区的矩形；14sp Medium / 20sp 行高、16dp 图标、8dp 水平内边距和 4dp 内部间距，视图按钮只有 20dp 图标；同步出问题时图标与文字用 `error` 色，其余用 `onSurfaceVariant`）。视图按钮显示**下一个**视图的图标（`CalendarViewMode.nextIcon()`：周 → 列表 → 月），不标注当前模式（当前视图从内容一眼可辨），点击调用 `CalendarViewModel.cycleMode()` 按 `CalendarViewMode.next` 循环（月 → 周 → 列表 → 月），无障碍描述「切换到X视图」（`switchDescription()`）。标题由 `topBarTitle(mode, anchorDate)` 给出：月、列表为锚点日期的 `YYYY年M月`，周为锚点（周首日）+3 天的 `YYYY年M月` + `第W周`。状态点击由账户、冲突与同步结果决定。
- **手势翻页**：月、周、年共用 Pager 的样条减速和速度判向，快速甩动最多追加一页。慢拖超过页宽的三分之一即可翻页，松手以临界阻尼弹簧吸附（刚度 700，结束阈值 1px）。
- **回到今天按钮**：圆面为 44dp，与主「+」按钮间隔 12dp，淡入淡出及缩放使用居中的 76dp 动画层。显隐只看**今天是否在可视范围内**：`shouldShowReturnToToday(visibleRange, today)` 加 `CalendarUiState.canPageTo(today)`；月视图传当前月网格（`monthGridRange`）、周视图传当前周七天、列表传列表回报的可见日期范围（首次回报前按阅读目标算）。今天在屏幕里就不显示，与选中的是哪一天无关。点击时现取今天（`CalendarViewModel.today()`），目标日期由发起它的那个 Pager 实例自己持有（`remember`，不跨界面重建保留）。
  - 月 Pager 沿用既有落页机制：静止在今天所在月时直接选中今天；已有滚动恰好对齐在今天所在月时记下目标交给这次滚动的落页；跨页以 260ms 滑动，Pager 只负责滑动，选中今天与锚点、数据窗口都由落页回调写入。`ApplyPagerJump`（`PagerJump.kt`）把这三个分支提取为月、周共用的实现：静止且已对齐在目标页时若有滚动在进行就把目标记为 landing，否则直接回调 `onSamePage`；跨页动画正常结束时由跳转协程直接上报落页并消费目标，被手势接管（`DragInteraction.Start` 清空 landing）则按普通翻页处理；滑动没能开始或被取消（Pager 被替换）即丢弃目标。落页规则 `settledOn(pageStart, today, landing)`：月——落页正是目标页且网格内有目标日期则选中它，否则保留仍在新网格内的选中日，否则选中新月首日；周——有效 landing 优先，否则保留仍在本周的选中日，否则选中今天，否则周首日；列表没有翻页。周 Pager 另以 `isScrollInProgress` 的落稳监听上报每次滚动结束。`PagerIdentity(mode, weekStart, generation)` 与 `pagerGeneration` 的回调校验不变，切换视图或改周首日后旧 Pager 迟到的回调一律丢弃。
- **视图切换锚点**：`CalendarUiState.switchedTo(mode)` 在同一次状态更新里写入 `mode` 与 `anchorDate = pageStartFor(mode, selectedDate, weekStart)`（月视图取选中日所在月 1 日，周视图取所在周首日，列表取选中日本身）并加一 `pagerGeneration`；选中日超出目标视图的可定位范围时夹到范围内最近的日期——月视图夹到可翻页月份的网格内（`pageableRange`：可翻页月份 2024-01…2063-12 的全部网格，末页网格能显示到 2064-01），周视图与列表共用同一日期范围（`WeekPaging`，首页可能早至 2023-12-31，末页到 2064-01-30）。切到列表时 `withAgendaWindow(target)` 以选中日为中心重建加载窗口并把它记为定位目标。冷启动的初始月视图（`initialCalendarState`）走同一规则，设置首次到达时若用户尚未操作且状态仍是冷启动原样（`isInitial`）则按真实周首日重建并开启新的一代 Pager（`withSettings`）；修改周首日后若选中日不在按新周首日重排的当前页内，则以选中日重新定位（`withWeekStart`，列表只换代次不改日期）。Pager 以 `key(mode, weekStart, pagerGeneration)` 重建并把 `initialPage` 设为锚点所在页；`rememberSaveable` 恢复的是离开前保存的页码，若与锚点页不一致则在首次组合时判定一次并在首次测量前按锚点校正（`requestScrollToPage`），翻页中途的偏移不恢复。外部跳转 `openDateIn(mode, date)` 切到目标视图并定位到该日期（周视图小月历的整格入口）。
- **数据窗口与相邻页预加载（`CalendarViewModel.reloadFor`）**：加载窗口随视图与锚点变化——月视图为 `[锚点月 1 日 − 1 月 − 7 天, 锚点月 1 日 + 2 月 + 6 天]`（覆盖上一月、当月、下一月及网格溢出格），周视图为 `[锚点 − 14 天, 锚点 + 21 天]`（快速连滑也有数据），列表为当前 `AgendaWindow`。Pager 预组合的相邻页因此在滑入时已带数据，不再先出现空框架。
- **日期投影与色块排布（`:core`，`CalendarProjection.kt`）**：`coveredDays(span, zone)` 按设备时区给出实例覆盖的本地日期（全天以权威日期字段为准，恰好零点结束不进入次日）；`dayEntries(read, window, zone)` 让跨日事件在每个覆盖日各出现一条并以 `occurrence.id`（`OccurrenceId`，早期草案名 `InstanceKey` 已废止）去重，组内按 `calendarEntryOrder`（全天置顶 → 最终显示开始时间 → 同起点跨度长优先 → 稳定实例键）排序；`weekBlocks(entries, weekStart, zone)` 把一周内的日程排成 `WeekBlock`——同一实例的连续日合并为一段（`firstCol / endColExclusive` 给出覆盖的列），按 `calendarEntryOrder` 输出放置顺序，并以 `continuesBefore / continuesAfter` 标记跨周分段；`fitWeekBlocks(blocks, heights, maxChipArea, gap, overflowHeight)` **逐列紧贴堆叠**：每个色块放在它覆盖的各列当前堆叠底部的最大值处（同一列的色块之间只有 `gap`，不做时间对齐），放不下时从该列下一个色块起整块隐藏并按列计数；先不预留地放一遍，有列溢出时再只给这些列为「+N」预留高度重放一遍（最后一个色块给「+N」让位，全部放得下时不牺牲色块）；`visibleAndHidden(total, capacity)` 为等高格子计算「+N」。全部为纯函数并有 JVM 单测（`CalendarProjectionTest`）。
- **月视图（`MonthView.kt`）**：每页一个 `MonthGrid`（4–6 周），**严格一屏、不滚动**：可用高度 = 页面高度 − 星期表头 24dp − 悬浮按钮留白 72dp。`equalRowHeights`（`:core`）把可用高度**平均**分给各周行（与该周日程多少无关，之和恰为可用高度）。色块与周视图同高（共用 `CalendarChipHeight` = 20dp，文字 `CalTypography.chipMonth` 10sp/13sp 单行省略，无需预测量），列内左右各留 2dp。`fitWeekBlocks` 按**逐列紧贴堆叠**排布：每个色块放在它覆盖的各列当前堆叠底部的最大值处（不做时间对齐，同一列的事件之间只有 2dp 间距）；放不下时从该列下一个色块起隐藏并为「+N」预留位置（先不预留试放一遍，全部放得下就不牺牲色块）。每行是自定义 `Layout`（`MonthWeekRow`）：七个日期格点击区在最底层（`selectable`，点空白处 = 选中并新建），其上是选中日的整格高亮 `SelectedCellHighlight`（直角、与网格格完全对齐：`primary` 描边包住整格、透明度用 `rememberInfiniteTransition` 缓慢呼吸，`primary` 12% 淡底从日期带下缘起铺（`drawBehind`），日期带本身不填充；只画图、不消费点击，不在本周时以零尺寸占位以保持子项顺序），再往上周数、日期带（日号 `CalTypography.dayNumber` + 内联农历 `CalTypography.lunarInline`；相邻月的日号 / 农历以 `onSurface` 62% / `onSurfaceVariant` 80% 弱化，浅色下约 4.7 : 1 / 4.3 : 1，仍明显淡于本月），最上层按像素位置放置色块与「+N」；网格线用 `drawBehind` 画在色块下方，跨列处没有断线，行内容裁到行高内（`clipToBounds`）。星期表头粘在页顶，末尾空白由 `weight(1f)` 吸收像素取整。色块文案 `monthChipText(block)`：**名称优先**——只显示标题（不带时间，全天与定时相同），跨周延续段以「续·」开头；标题在列宽内单行省略，名称长短不影响色块高度。无障碍描述由 `chipDescription` 给出日期、时间、标题与日历名。
- **周视图（`WeekView.kt`）**：`WeekPager` 以 `WeekPaging.of(weekStart)` 按周翻页；`WeekView` 为两列四行等高网格（0.5dp 分割线），每格 `WeekDayCell` 以 `visibleAndHidden(条目数, floor((格高 − 日期头 + 间距) / (色块高 + 间距)))` 决定显示的通栏单行色块（12sp/16sp，高 20dp）与「+N」，点「+N」经 `openDateIn(LIST, date)` 进入列表。末格 `MiniMonth` **占满整格**（不为右下角悬浮按钮让位，按钮浮在其上），与顶栏同月（本周周四），日期目标列宽不足 20dp 时整格作为「打开本月」入口，否则逐日可点并经 `onJump` 翻到该周。
- **列表视图（`AgendaList.kt`）**：`agendaGroups` 按日分组，组头 `AgendaHeading` 只写「M月D日 · 周X」+ 农历，不加「今天 / 昨天 / 明天」等文字标注——今天的组头用主色文字加 `primary` 10% 底条区分；`agendaItems` 组装组头、行、定位提示（目标日没有日程时的一行「当日暂无日程」，整个窗口为空且没有目标时才是空态）与两端「查看更早 / 更晚」入口，条目带稳定键。加载窗口 `AgendaWindow`（`:core`）：首窗 `[目标 − 14, 目标 + 15]`，向一侧扩展 28 天、总长不超过 85 天（超出从远端裁掉）。定位（`AgendaJumpRequest`）：进入列表静默落位，主动「今」记住出发时实际可见的日期范围、窗口和方向。准备期间保留出发页，实载窗口匹配且数据版本有效时直接复用，否则查询目标窗口。提交前核对请求身份、Pager 代次、数据版本和可见日历，再一次发布阅读日期、目标、实载窗口与条目。同一个清单图层以 `min(视口高度 × 0.12, 48dp)` 为位移上限，先以 100 ms 淡出并移出，完全透明时按目标日期组头或提示的稳定键定位，待目标与视口相交，再以 180 ms 从对应一侧滑入并恢复不透明。方向未知时只淡变，系统关闭动画时直接按键定位。纵向拖动超过触摸阈值时接管清单；提交前仍在原页，提交后在目标页。移出或滑入中途接管时立即交还滚动，从当前位移和透明度用 100 ms 恢复图层，不再定位。定位期间暂缓自动扩窗、手动扩窗与阅读日期回报，按请求身份清理后从实际视口重新回报。滚到距首尾 5 项以内时经 `extendAgenda` 扩展并重新加载；加载完成时 `agendaProbed` 核对新增区间，没有日程则标记该方向已探明（`agendaStartReached / agendaEndReached`），停止自动扩展。可见首日经 `onAgendaVisibleDay` 回报为选中日（定位完成前不回报），FAB 与视图切换以它为准。前插依赖 LazyColumn 按键保持位置。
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
- 展开：现行入口为 `core/series/DefaultSeriesExpander`（0.7.0 起替代已删除的 `DefaultRecurrenceExpander`，契约见 [`ARCHITECTURE-0.7.md`](./ARCHITECTURE-0.7.md) §D）：规则生成的落在夏令时跳时里不存在的墙钟时刻直接跳过、不计入 `COUNT`（`RruleGenerator` 以 `zoneRules.getValidOffsets(wall).isNotEmpty()` 过滤候选），否则 `02:30` 与 `03:30` 会解析成同一时刻、产生两行相同起点的实例；显式写出的 `DTSTART` 本身落在跳时里则按缺口前偏移解释（`java.time` 前移一个 gap），回拨取较早瞬时。
- **纯净底色与双规格行排布**：
  - 挂件卡片固定净白 / 深灰蓝底色（`@drawable/widget_background`：`@color/widget_background` + `system_app_widget_background_radius` 圆角，根布局 `clipToOutline`），关闭系统壁纸取色染色；
  - **颜色全部在 xml 里**（`values/colors.xml` 与 `values-night/colors.xml`），代码只按日历颜色给色点着色。小米挂件切换深色时宿主直接用缓存的 RemoteViews 重建、不回调应用，所以不能在代码里设深色相关的颜色（进行中的时间、今天胶囊都做成两套 xml 控件按可见性二选一）；
  - `AgendaRow`（`app/widget/AgendaRow.kt`）拆出 `dayOffsetDays: Int`、`timeText: String` 与 `dateText: String`（由 `WidgetAgendaProjector.wideDateLabel` 生成：`今天`、`明天` 或具体日期 `M月d日`），`AgendaVariant.display(row)` 折算成纯 Kotlin 的 `AgendaRowDisplay`（标题、时间、色点 ARGB、进行中、角标、胶囊）——这是唯一可在 JVM 单测的展示逻辑；
  - **2×2（`AgendaVariant.SMALL`）**：色点 + 单行标题 + 可选 `+N` 偏移角标 + `timeText`（`HH:mm` / `全天` / `进行中`）；
  - **4×2（`AgendaVariant.WIDE`）**：色点 + 单行标题 + **完整日期胶囊 `dateText`**（今天突出着色，明天与后续 `M月d日` 用柔和胶囊，最多覆盖 7 天）+ `timeText`；
  - **表头**（两种规格共用，`widget_agenda_header.xml`）：标题固定为「近期日程」（`WidgetAgendaProjector.TITLE`），右侧是 26dp 点击区的无底色加号（24sp 粗体主色），有冲突时标题右显示 8dp 红点；
  - **行距**：每一行固定 21dp（13sp 单行标题 + 上下各约 2dp 余量），表头下间距 4dp，内边距横向 14dp / 纵向 10dp。
- **全部展示与滚动**：
  - 窗口内全部未结束实例投影为行（`WidgetAgendaProjector.projectAll`，不截断——`RemoteViewsService` 逐行供数，没有包体理由设上限；`project(items, maxItems)` 保留给需要固定条数的调用方），没有 `+K`；
  - 框架布局 `widget_agenda.xml`：表头 + `ListView`（`agenda_list`，`layout_height=0dp` + `weight=1` 占满表头以下剩余高度；`divider=@null`、透明 selector）+ 空态 `TextView`（`widget_message`）。放不下时由启动器的 `ListView` 原生上下滚动；
  - **已配置账户时始终绑定列表，空态由适配器的实际行数驱动**：`setEmptyView(agenda_list, widget_message)`，外框不再自行判断有没有日程，也不再碰列表 / 文案的可见性（只有一个写入者），外框与列表不会因为来自不同快照而只剩表头；**未配置账户用独立布局 `widget_agenda_no_account.xml`**（没有 `ListView`），宿主整棵重新 inflate，旧适配器与空态关联不会残留、旧回调不能再改写显隐；
  - **RemoteViews 只允许 `@RemoteView` 控件**：布局里只用 `LinearLayout / FrameLayout / TextView / ImageView / ListView`，`View` 与 `Space` 都不是 `@RemoteView`，用了宿主会报 `Can't load widget`；尺寸（行高 / 表头高 / 间距 / 内边距）抽在 `values/dimens.xml`，运行时布局、加载占位与选择器预览共用，预览只手写示例行；
  - 行 id：以完整实例 token（`OccurrenceIdCodec.encode(id)`，即日历、UID 与原始槽 / 分支的可逆编码 `o1.<C>.<U>.…`）的 UTF-8 字节取 64 位 FNV-1a 并清除符号位作为**候选**（`AbsListView` 只在 `firstId` 非负时恢复滚动位置）；`AgendaRowIds` 工厂在每次 `onDataSetChanged` 批内按 `OccurrenceId` 规范序为新 token 注册，候选已被占用时从初值起线性探测（`id + 1`，到 `Long.MAX_VALUE` 后环绕到 0）直到找到未用值，因此**同一宿主工厂生命期内**已分配行号稳定且单射，`hasStableIds()` 恒为 true（`AbsListView` 在 `setAdapter()` 时缓存这个标志，运行中改口无效）；分配在行移出窗口后仍保留直到 `onDestroy`，工厂重建后重新分配、碰撞时至多丢滚动锚点。行号只用于列表位置恢复：不是实例内容的纯函数（同一次刷新里还取决于同批有哪些行），也不作反查数据库的键（路由始终经 token 可逆）。不用 31 位的 `String.hashCode`（`Aa` / `BB` 这类碰撞真实存在），也不按分钟截断（`:core` 支持 `FREQ=SECONDLY`）；token 必须保留原始系列起点 / 日期——全天实例不能用起点毫秒区分（整日跳时时相邻日期会落在同一瞬间），改期例外也不能用最终起点区分（同一系列的两个实例可被改到同一时刻，如 `Pacific/Apia` 2011-12-29 起 `FREQ=DAILY;COUNT=3` 的 12-30 与 12-31），全天实例用民用日期原槽区分。`getLoadingView` 返回与行等高的空白占位（部分桌面在返回 null 时空指针）；`getViewAt` 对越界的旧位置返回**同一行布局**的空白行（全部可选控件 GONE、点击 fill-in 传 null 直接清除响应），不抛异常也不引入第二种行布局（宿主按 getViewAt 返回的布局分配视图类型，超出 `getViewTypeCount` 的行会被拒绝）；宿主会原地重应用 RemoteViews，所以空白行与正常行都把每个控件的可见性写全；
  - 行点击经 `setPendingIntentTemplate`（模板 = `WidgetEventDetailActivity` 显式组件 + `NEW_TASK | CLEAR_TOP`，`FLAG_MUTABLE`，Activity 为 `singleTop` 并在 `onNewIntent` 重读目标）+ `setOnClickFillInIntent`（只补一个 `token` extra（`WidgetEventDetailActivity.EXTRA_TOKEN`），值为 `OccurrenceIdCodec.encode` 后的完整实例编码，与主界面 `detail-v1/{token}` 路由同一编码；组件与 flags 来自模板）。0.7.0 之前按 `eventId` / `occurrenceStart` / `allDayDate` / `targetStart` / `targetDate` 传参的旧 Intent 不再由挂件写出，仅由 `WidgetEventDetailActivity.readTarget` 兼容接收并归一到同一路由；详情页先 decode 再 lookup，全天实例按 token 里的民用日期原槽锁定；
  - **兼容决策**：`setRemoteAdapter(viewId, Intent)` + `RemoteViewsService` 是自 Android 3.0 起的集合挂件链路，小米《小部件适配常见问题》明确支持。但 Android 15/16 的 `remote_adapter_conversion` 开启时，系统会自己绑定服务、把行打包成 `RemoteCollectionItems`（在 Parcel 达到预算时停止收集）——这既可能复现 HyperOS 不渲染 `RemoteCollectionItems` 的空白，也可能按包体截断「全部展示」，外框提交甚至可能在异步回调里晚于紧随其后的 `notifyAppWidgetViewDataChanged`。本项目在后台线程调用 `updateAppWidget` / `notifyAppWidgetViewDataChanged`，AOSP 15/16 在这条路径上会等转换完成再返回，但宿主应用视图始终是异步的。公开 API 没有关闭它的开关；目标固件是否启用、HyperOS 能否渲染，只能以真机验证为准（docs/TODO.md 的真机验收流程）。
- **交互映射**：
  - `+` 按钮 → `WidgetQuickCreateActivity`
  - 单条事件行 → `WidgetEventDetailActivity`（fill-in 只传完整实例 `token`，即 `detail-v1/{token}` 路由所用的同一编码：原始槽身份用于区分最终时刻相同的实例，全天实例按民用日期原槽锁定；默认进只读查看模式）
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

- **纯逻辑计划器（`core/domain/ReminderPlanner`）**：生产链的输入是 `app/reminder/ReminderScheduler.kt` 顶层函数 `readReminderCandidates` 经 `SeriesRepository.queryReminderCandidates(now − LATE_GRACE, now + WINDOW_DAYS, zone, budget)` 独立取得一致快照后的 `ReminderRead`（`calendars` + `candidates: ExpansionResult<ReminderCandidate>` + `firedAtMs` / `verifiedLegacyFired`），**不是**月 / 周 / 列表 / 挂件所读的 `AgendaRead`；两者共用同一条可见性规则（`isVisible == true`），但各自读取自己的独立快照（见 §12 第 1 行）：
  - 可见性：跳过 `read.calendars[calendarId]?.isVisible != true` 的日历（隐藏日历彻底跳过）；
  - **14 天窗口（`WINDOW_DAYS = 14L`）裁剪的是提醒触发时刻 `triggerAt`，不是实例起点**：候选按 `triggerAt ∈ [now − LATE_GRACE（60 分钟）, now + 14 天)` 保留（`at >= windowEnd || at < graceStart` 即丢弃）。候选本身由 `core/storage/ReminderCandidateLookup.kt`（`findReminderCandidates`）按触发时刻选取——分离实例逐个 `resolve`，主系列按提醒偏移把基槽窗口向两侧放宽后再展开（`baseReminderWindow`），窗口内的绝对提醒按共享预算扫描完整值域——因此**起点在 14 天之外、但提前多天的相对提醒或绝对提醒落在窗口内的实例同样进入计划**（例如一年后开始、`-P365D` 提醒的事件）；反之起点在窗口内但提醒不在窗口内的实例不会出现；
  - 触发时刻由 `triggerAt(occurrence, alarm, zone)` 计算：相对提醒对全天实例取民用日起点加偏移后按**设备时区 `zone`** 换算为绝对时刻（本地全天默认 `当天 09:00` / `前一天 21:00` 即 §11 第 2 条的 `PT9H` / `-PT3H`）、对定时实例取起点时刻加不晚于零的偏移；绝对提醒取 `fireAt`；带纳秒的触发器不产生提醒；
  - 过滤已记入同快照 `firedAtMs` / `verifiedLegacyFired`（键 `f1.<alarmKey>.<expectedEpochSecond>`）、已超出迟到宽限、或相对提醒已过且实例当天 / 当时已结束的项；
  - 输出按 `triggerAt` 升序、同一时刻再按完整提醒键排序的 `List<PlannedAlarm>`（`data class PlannedAlarm(val id: AlarmId, val occurrence: ResolvedOccurrence, val triggerAt: Instant)`）；提醒键编码、14 天窗口 + 60 分钟迟到宽限、同一时刻多个提醒各自独立触发等细节见 [`ARCHITECTURE-0.7.md`](./ARCHITECTURE-0.7.md) §B / §E。
- **Android 执行层（`app/reminder/`）**：
  - Manifest 声明日历专属安装权限 `USE_EXACT_ALARM`（移除需手工授权的 `SCHEDULE_EXACT_ALARM`）；
  - `ReminderScheduler.scheduleExactOrBestEffort`（提醒链与稍后提醒共用）：优先通过 `canScheduleExactAlarms()` + `runCatching` 调用 `AlarmManager.setExactAndAllowWhileIdle`，受限时静默降级 `AlarmManager.setAndAllowWhileIdle` 尽力而为；
  - `ReminderReceiver` 收到触发广播 → 校验日历仍未隐藏且事件未删除/改期 → 发送高优先级通知（含「10 分钟后再提醒」PendingIntent）→ 写入 `fired_reminders` → 立刻链式调度再下一个提醒；
  - `BootAndTimeReceiver` 监听 `BOOT_COMPLETED`、`LOCKED_BOOT_COMPLETED`、`MY_PACKAGE_REPLACED`、`TIME_SET`、`TIMEZONE_CHANGED`，触发后重算整条链并刷新桌面挂件；
  - `HyperOsPermissionCard`：仅在通知关闭或被屏蔽时显示温和提示卡，其余省电/HyperOS 自启动引导收拢进默认折叠的可选「提醒延迟优化」卡片（移除精确闹钟检查与误用白名单状态显示自启动的缺陷）。

---

## 10. 分阶段开发里程碑与验收标准

严格按 **M0 → M7** 顺序推进，每个里程碑必须通过对应自动化门禁后再进入下一阶段：

> 下表是初版首发（`v0.1.0`）之前的原始规划，按历史记录保留、不再改写：其中部分类名（如 `RruleExpander`、`EventDetailSheet`、`WidgetRerenderScheduler`）与视图数量在后续版本已演进或删除，**不代表现行实现**。现行类名、不变量与测试映射见 §12 与 [`ARCHITECTURE-0.7.md`](./ARCHITECTURE-0.7.md)。

| 里程碑 | 交付内容 | 验收门禁 |
|---|---|---|
| **M0：工程脚手架** | 建立对齐 `dshdroid` 的 Gradle 配置（`9.8.2` / AGP `9.4.1` / Kotlin `2.4.21` / `build-logic` / `:core` / `:app` / `libs.versions.toml` / 统一 release 签名 fail-loud 门禁与包名 `cn.vectory.calwidget`） | `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 全通过 |
| **M1：数据模型、SQLite 与无损 ICS 引擎** | `:core` 领域模型、SQLite Schema + `JdbcSqlDatabase` + DAO、`IcsDocument`/`IcsEditor`/`ValarmCodec`/`TimezoneResolver`/`RruleExpander`、`QuickTimeInputParser`、`WidgetAgendaProjector`、`ReminderPlanner` | `:core:test` 全通过：真 `sqlite-jdbc` 实库事务与 Outbox 合并测试；ICS 往返保真测试（含 Windows TZID 纠正、`DURATION` 清理、`VALARM` 读写、复杂 `RRULE` 保真、`RECURRENCE-ID` 展开、75-octet 中文折行） |
| **M2：CalDAV 客户端与重构版同步引擎** | `:core` `CalDavClient`（同源重定向守卫、ETag/Href 归一化）与 `SyncEngine`/`SyncCoordinator`/`EventMutationService`/`ConflictResolver` | `:core:test` + `MockWebServer` 假 Radicale 集成测试全绿，显式覆盖：**①非标准 href 编辑**、**②跨日历 MOVE**、**③PUT 无 ETag 返回后补查**、**④CREATE 超时重试 412 自愈**、**⑤UPDATE 412 冲突分叉与三种解决策略**、**⑥本地只读拦截**、**⑦sync-token 412 失效全量对账** |
| **M3：App 存储/同步壳与账户/日历设置** | `AndroidSqlDatabase`、`CredentialStore`、`SettingsDataStore`、`HourlySyncWorker`、账户连接与发现页、逐日历管理页（显隐/只读/12+ 调色板）、新建默认值页（固定 5 档时长 + 定时/全天分开提醒） | `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 通过 |
| **M4：主应用四视图、查看模式与冲突中心**（历史规划为四视图，现已演进并简化为月/周/列表三视图，见 §7.1） | 单日 / 三天 / 周时间轴视图（重叠分列 + 跨日切割 + 空白格点击）、月视图（网格 + 下方列表）、`ChineseLunarFormatter`（可隐藏）、`EventDetailSheet`（先看后改，只读隐藏编辑/删除）、`ConflictResolutionSheet` | `:core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 通过 + `emulator-5554` 冒烟截图检查 |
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

---

## 12. 现行核心不变量与测试验收映射索引

本节是现行实现（基线 `0.7.2`）的「业务不变量 → 关键生产入口 → 必跑固定测试」索引，不引入新契约；契约正文见 [`ARCHITECTURE-0.7.md`](./ARCHITECTURE-0.7.md)（§B–§F）与 [`DESIGN-0.7.2.md`](./DESIGN-0.7.2.md)。

- **路径简写**：`core/` = `core/src/main/kotlin/cn/vectory/calwidget/core/`，`app/` = `app/src/main/kotlin/cn/vectory/calwidget/`；`core/test/` = `core/src/test/kotlin/cn/vectory/calwidget/core/`，`app/test/` = `app/src/test/kotlin/cn/vectory/calwidget/`（与 `ARCHITECTURE-0.7.md` 的写法一致）；`scripts/…`、`build-logic/…` 与 `app/build.gradle.kts` 是仓库根相对路径，不适用该简写。一个测试文件可以承载多个测试类。
- **★ 固定套件**：登记在 `scripts/verify_release_gate.py` 的 `REPORTS` 中，发版门禁逐一套件校验「至少一个用例实际执行」，缺跑即 fail-closed；括号内 F1–F9 对应 `ARCHITECTURE-0.7.md` §F 的编号。无 ★ 的为同主题常规回归，随 `:core:test` / `:app:testDebugUnitTest` 执行。
- **门禁命令**：里程碑门禁为 `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`（见 [`../AGENTS.md`](../AGENTS.md)），并在核验报告前先或一并执行 `./gradlew -p build-logic test -DbuildLogicDir=<仓库绝对路径>/build-logic`（`build-logic` 是独立 included build，其 TestKit 固定套件 `CalwJvmLibraryConventionTest` 不在前述根任务里；`--verify-reports-dir` 与 `verify_release_gate.py` 要读取 `core/build/test-results/test`、`app/build/test-results/testDebugUnitTest`、`build-logic/build/test-results/test` **三份** JUnit XML 报告，干净检出缺任一份即 fail-closed，除非显式加 `--allow-missing-reports`）；随后配合 `python3 scripts/verify_arch_guard.py --strict-baseline --verify-links --verify-reports-dir .` 与 `python3 -m unittest discover -s scripts -p 'test_*.py' -v`；发版门禁由 `scripts/release_build.sh` 驱动，主任务为 `:core:test`、`:app:testDebugUnitTest`、`:app:assembleRelease`、`:app:lintDebug`（脚本自行补跑 `-p build-logic test`，无需手工补）。
- **维护规则**：改动某一行的生产入口时必须同步更新该行的测试；新增不变量先补固定测试再登记到本表；`REPORTS` 变更后同步修订 ★ 标记。

| # | 业务不变量 | 关键生产入口 | 必跑固定测试套件 |
|---|---|---|---|
| 1 | **日历显隐隔离**：隐藏日历的实例不进入月 / 周 / 列表投影、挂件投影与提醒计划——各入口共用同一条可见性规则（`isVisible == true`），但各自查询独立取得一致快照的不同读模型：月 / 周 / 列表与挂件经 `SeriesRepository.query` 读 `AgendaRead`（`CalendarViewModel` / `WidgetAgendaLoader`），提醒链经 `ReminderScheduler.kt` 顶层函数 `readReminderCandidates`（`queryReminderCandidates`）读 `ReminderRead`（候选按提醒触发时刻而非实例起点选取，见 §9）；提醒投递与写事务内在各自快照重验 `isVisible`；隐藏立即生效：`setVisible(false)` 后经 `invalidateHiddenCalendar` 取消该日历可识别的稍后提醒与通知，并使挂件缓存失效。 | `core/domain/CalendarProjection.kt`（`dayEntries` / `weekBlocks` / `agendaGroups`）、`core/domain/WidgetAgendaProjector.kt`（`projectAll` / `project`）、`core/domain/ReminderPlanner.kt`（`plan`）、`app/reminder/ReminderDelivery.kt`、`app/ui/settings/CalendarManagementViewModel.kt`（`setVisible` → `invalidateHiddenCalendar`）、`core/storage/SeriesMutations.kt` 与 `core/storage/DefaultSeriesRepository.kt`（事务内重验可见性） | `core/test/domain/CalendarProjectionTest.kt`（含 `DayEntriesTest` / `WeekBlocksTest` / `AgendaGroupsTest`）、`core/test/domain/ProjectionsTest.kt`（含 `ReminderPlannerTest` / `WidgetAgendaProjectorTest`）、`app/test/widget/AgendaWidgetTest.kt`（`hidden` 日历行不渲染）、`app/test/reminder/ReminderSchedulerTest.kt`（`completeReadWithoutVisibleCalendarsCancelsChainHead`）、★ `app/test/reminder/ReminderIdentityTest.kt`（`snoozeReplacementRestoreReplayAndVisibilityAreCheckedAgainstStoredTuple`）、★ `core/test/storage/OccurrenceMutationStateTest.kt`（`changingGroupOrPermissionsRejectsTheWholeCommandAndSqlFailureRollsBack`）、★ `core/test/storage/SeriesSnapshotTest.kt`（F9：`reminderSnapshotKeepsVisibleOccurrenceAndFiredDuringConcurrentHide`、`triggerWindowFindsFarAbsoluteRelativeAndMovedCandidatesWithFiredEvidence`——隐藏日历的候选不进入 `ReminderRead`，窗外起点但窗口内触发的实例进入） |
| 2 | **无损 ICS 往返与多提醒 / 扩展属性保留**：解析 → 序列化对规范输入字节一致；编辑只触及目标属性行，未知属性 / 未知组件 / 非 DISPLAY 的 VALARM 原样保留；同一胜出组件内的多个 DISPLAY 提醒各自保留并按索引区分；同步等价比对使用 `IcsSemantic.equal`。 | `core/ical/IcsDocument.kt`、`core/ical/IcsFolding.kt`、`core/ical/IcsEditor.kt` + `core/ical/DefaultIcsEditor.kt`（`parse` / `create` / `update` / `addExdate` / `removeComponents`）、`core/ical/IcsSemantic.kt`、`core/series/ResourceNormalizer.kt` | `core/test/ical/IcsDocumentTest.kt`（`serializeOfParsedCanonicalInputIsByteIdentical`、`unknownComponentsArePreserved`）、`core/test/ical/DefaultIcsEditorTest.kt`（`updatePreservesUnrelatedBytesAndBumpsRevision`、`updateReplacesDisplayAlarmsAndKeepsAudioByteForByte`、`replaceDisplayAlarmsOnlyTouchesAlarmsAndRevision`）、`core/test/ical/IcsSemanticTest.kt`、`core/test/ical/IcsTextDurationTest.kt`、★ `core/test/series/EffectiveOccurrenceTest.kt`、★ `core/test/storage/SeriesSnapshotTest.kt`（F9：`singleTransactionKeepsOldCalendarEventAndFiredSnapshotDuringConcurrentCommit`、`equivalentRidWithHigherSequenceWinsAcrossDistinctHrefs`） |
| 3 | **重复规则展开、资源级时区与预算停止**：实例身份由 `OccurrenceIdCodec` 可逆编码，跳日与「同刻不同原身份」的实例互不混淆；每个资源的 `VTIMEZONE` 独立解析（`ResourceZoneResolver`：Windows 名如 `China Standard Time` → `Asia/Shanghai`、UTC 偏移、IANA、厂商前缀名，无法解析时回退 UTC），floating 与 UTC 引用各按契约归槽；`ExpansionBudget(maxSteps, maxCpuMillis)` 耗尽时返回 `Completeness.Partial` + `StopReason.STEPS` / `CPU`，部分结果只含已验证实例。 | `core/series/TemporalDomain.kt`、`core/series/OccurrenceIdCodec.kt`、`core/series/SeriesAssembler.kt`、`core/series/ResourceNormalizer.kt`、`core/series/ResourceZoneResolver.kt`（+ `core/ical/DefaultTimezoneResolver.kt`）、`core/series/SeriesExpander.kt`（`ExpansionBudget` / `Completeness` / `StopReason`）、`core/series/DefaultSeriesExpander.kt`、`core/series/BudgetGuard.kt`、`core/series/SlotMembership.kt`、`core/series/RruleGenerator.kt`、`core/ical/Rrule.kt` | ★ `core/test/series/TemporalDomainTest.kt`（F1）、★ `core/test/series/OccurrenceIdCodecTest.kt`（F2）、★ `core/test/series/ExpansionPropertyTest.kt`（F3）、★ `core/test/series/OracleDifferentialTest.kt` + ★ `core/test/series/RecurrenceGoldenTest.kt`（F4；独立 oracle 位于 `core/src/test/kotlin/cn/vectory/calwidget/core/series/oracle/`）、★ `core/test/series/ResourceZoneResolverTest.kt`（F5）、★ `core/test/series/ExpansionBudgetTest.kt`（F6）、`core/test/series/SlotMembershipTest.kt`、`core/test/series/RecurrenceFastForwardTest.kt`、`core/test/ical/DefaultSeriesExpanderTest.kt`、`core/test/ical/RruleTest.kt`、`core/test/ical/DefaultTimezoneResolverTest.kt`（`China Standard Time` → `Asia/Shanghai`） |
| 4 | **跨日历移动与本地 Outbox 合并原子性**：Outbox 合并状态机（CREATE / UPDATE / MOVE / DELETE）中，跨日历编辑合并为 MOVE 并保留原日历来源，移回原日历降级为 UPDATE 并恢复远端 href；`deleteSingle` / `deleteThis` / `deleteSeries` 在单个写事务内完成资源改写、索引重算、Outbox 合并与投影失效，任一校验失败或 SQL 失败整笔回滚；`pushOutbox` 中主资源 EXDATE 推送先于分离实例的 DELETE；v1 → v2 schema 迁移与行回填同样整笔原子——迁移失败回滚 DDL 与版本号，回填失败回滚已写入的 v2 库、中断后重开可重试，旧 fired 记录原样保留。 | `core/storage/OutboxRepository.kt`（`enqueue` / `merge`）、`core/storage/EventRepository.kt`、`core/storage/Repositories.kt`、`core/storage/SeriesMutations.kt`、`core/storage/DefaultSeriesRepository.kt`、`core/sync/DefaultSyncEngine.kt`（`pushOutbox` / `pushMove`） | `core/test/storage/OutboxMergeTest.kt`（`row4b_none_plus_update_crossCalendar_is_move_withOldFromEvent`、`row5b_update_plus_update_newCalendar_becomes_move`、`row6_move_plus_update_backToOriginal_degradesToUpdateAndRestoresRemoteHref`）、`core/test/storage/EventRepositoryTest.kt`、`core/test/storage/RepositoriesTest.kt`、★ `core/test/storage/OccurrenceMutationStateTest.kt`（F8：`changingGroupOrPermissionsRejectsTheWholeCommandAndSqlFailureRollsBack`、`splitDeleteIsBlockedThroughBackoffConflictTakeRemoteAndRestart`）、★ `core/test/storage/SchemaMigrationTest.kt`（F9：`v1RowsBackfillFromEveryVeventAndKeepOutboxAndFired`、`failedBackfillRollsBackActualV2AndCanBeRetriedAfterReopen`、`failingMigrationRollsBackDdlAndVersion`）、`core/test/sync/DefaultSyncEngineTest.kt`、`core/test/sync/SyncCoordinatorTest.kt` |
| 5 | **链式精确闹钟、同刻双提醒身份与 Snooze 去重**：提醒身份 `AlarmId(occurrenceId, index, trigger)` 使同一实例上同偏移 / 同绝对时刻的两个提醒各自可触发；已触发主键为 `f1.<alarmKey>.<expectedEpochSecond>`；计划按 `triggerAt` + 完整提醒键排序，单条提醒链只预约链头；投递与「稍后提醒」在同一快照重验可见性、规格与到期，并按（提醒键、原到期、稍后到期）去重。 | `core/domain/ReminderPlanner.kt`（`PlannedAlarm` / `plan` / `triggerAt`）、`core/domain/AlarmIdCodec.kt`（`AlarmId`）、`core/domain/FiredKeyCodec.kt`、`core/storage/SnoozeRepository.kt`（`Snooze`）、`core/storage/ReminderCandidateLookup.kt`、`core/storage/LegacyFiredEvidence.kt`、`app/reminder/ReminderScheduler.kt`（`scheduleExactOrBestEffort`）、`app/reminder/ReminderReceiver.kt`、`app/reminder/ReminderDelivery.kt`、`app/reminder/BootAndTimeReceiver.kt` | ★ `app/test/reminder/ReminderIdentityTest.kt`（F7：`twoAbsoluteAndTwoEqualOffsetAlarmsKeepTheirOwnIdentityAndEffectivePayload`、`snoozeReplacementRestoreReplayAndVisibilityAreCheckedAgainstStoredTuple`、`legacySnoozeActionsUseDedicatedEvidenceAndReplayWithoutAlarmSelection`）、★ `core/test/series/EffectiveOccurrenceTest.kt`（F7）、`core/test/domain/ProjectionsTest.kt`（`ReminderPlannerTest`：`skipped and following civil days use separate alarm keys at the same instant`、`同一最终起点但原始身份不同的定时实例使用不同提醒键`）、`app/test/reminder/ReminderSchedulerTest.kt`、`app/test/reminder/SnoozeTargetTest.kt`、`app/test/reminder/ReminderMatchingTest.kt`、`app/test/reminder/AlarmTriggerTest.kt`、`app/test/reminder/AlarmComponentTest.kt` |
| 6 | **桌面挂件投影、行稳定 ID 与渲染隔离**：2×2 / 4×2 两个规格从同一七天查询投影；挂件行点击通过 PendingIntent 模板与 fill-in Intent 的 `EXTRA_TOKEN` 直接启动 `WidgetEventDetailActivity`，主界面通过 `detail-v1/{token}` 导航，二者共享同一 `OccurrenceIdCodec` token；行 ID 以完整 token（UTF-8）的 FNV-1a 64 位哈希（清符号位）为候选，`AgendaRowIds` 在 `onDataSetChanged` 批内按 `OccurrenceId` 规范序为新 token 注册、候选碰撞时从初值起线性探测（+1，环绕）分配未用值，因此仅在同一个宿主工厂生命期内稳定且单射（工厂重建后重新分配，至多丢滚动锚点），只用于列表位置恢复、不作数据库键；行与点击数据在 `onDataSetChanged` 一起替换为不可变快照，过期位置返回空白并清除点击。 | `core/domain/WidgetAgendaProjector.kt`（`WidgetAgendaV2`、`projectAll` / `project`）、`app/widget/AgendaRow.kt`（`AgendaRowIds`、`AgendaRowDisplay`）、`app/widget/WidgetAgendaLoader.kt`、`app/widget/AgendaListService.kt`（`renderRow`）、`app/widget/WidgetEventDetailActivity.kt`、`app/widget/AgendaWidgetRenderer.kt`（`build`）、`app/widget/WidgetReceivers.kt`（`refreshAll`） | `app/test/widget/AgendaWidgetTest.kt`（`AgendaWidgetTest` + `WidgetDimensTest`：`同一宿主工厂刷新换序保留实例的稳定行号`、`String hashCode 碰撞的两个事件同起点时行号仍不同`、`分配冲突环绕且移出窗口后仍保留`、`复用行切换样式及越界空行时覆盖全部标签`）、★ `app/test/ui/detail/OccurrenceConsumerTest.kt`（F2：`dayRowsAndBothWidgetsUseTheSameSingleRouteAndDeletionChoices`、`forcedHashCollisionAndIdenticalSpansStillOpenDistinctCalendars`）、`core/test/domain/ProjectionsTest.kt`（`WidgetAgendaProjectorTest`） |
| 7 | **发版与门禁校验**：发版唯一入口 `scripts/release_build.sh <X.Y.Z>`；`release-blockers.txt` 任一有效行即 fail-closed；`verify_release_gate.py` 核对主任务实际执行、各模块 JUnit 报告、`REPORTS` 固定套件逐一套件有用例实际执行、lint 无 Error / Fatal；`verify_arch_guard.py` 作为**规范形式词法棘轮（fail-closed）**，核对包依赖强连通分量棘轮、`AppGraph` 直接访问棘轮（禁止别名/逃逸）、异常模式零新增与规范形式取消重抛守卫及文档链接（复杂语义与取消运行时行为由测试套件负责证明）；`release_assert_apk.sh` 断言签名、包名、版本与 `arm64-v8a`；`versionCode` 公式的唯一来源在 `app/build.gradle.kts`，缺省 `0.1.0` / `100` 不可发出；`build-logic` 约定插件统一 JVM 17 字节码并禁止模块私自下调。 | `scripts/release_build.sh`、`scripts/release-blockers.txt`、`scripts/verify_release_gate.py`、`scripts/verify_arch_guard.py`、`scripts/arch-baseline.json`、`scripts/release_assert_apk.sh`、`app/build.gradle.kts`、`build-logic/src/main/kotlin/calw-jvm-library.gradle.kts` | `scripts/test_verify_release_gate.py`（19 项门禁自测）、`scripts/test_verify_arch_guard.py`（架构守卫自测）、★ `build-logic/src/test/kotlin/CalwJvmLibraryConventionTest.kt`（TestKit：`./gradlew -p build-logic test -DbuildLogicDir=<仓库绝对路径>/build-logic`）、`app/test/BuildIdentityTest.kt`（`版本号为严格语义化版本且 versionCode 等于公式值`） |

---

## 13. 套件化演进设计（CardDAV、VTODO、通讯录 SyncAdapter 与新挂件）

> 本节对应 [`REQUIREMENTS.md`](./REQUIREMENTS.md) §9 的技术方案蓝图（已吸收架构评审 P0/P1/P2 修正并简化为「系统同步仅限通讯录」；不改动 §§1–12 的 `0.7.2` 现行事实描述）。

### 13.1 总体架构与数据流

```mermaid
flowchart LR
    R["Radicale<br/>(CalDAV VEVENT / VTODO + CardDAV)"]
    subgraph Core[":core（纯 JVM，零 Android 依赖）"]
        DAV["OkHttpCalDavClient<br/>+ CalDAV/CardDAV 协议层与资源原语"]
        CODEC["IcsDocument(VEVENT/VTODO)<br/>+ VcardDocument(3.0)"]
        SYNC["SyncCoordinator(按类别合并请求)<br/>EventEngine / TodoSync / ContactSync"]
        DB["SQLite v7<br/>(events / todos / contacts / 恢复表 / 基线表)"]
        PROJ["Calendar / Todo / Fusion<br/>Projector & 统一 AlarmIdentity 提醒链"]
    end
    subgraph App[":app"]
        UI["Compose UI<br/>(日历 / 待办 / 按需通讯录 / 引导 / 设置)"]
        W["5 个原生 RemoteViews 挂件<br/>(日程2×2/4×2, 待办2×2/4×2, 融合4×2)"]
        ALM["链式 AlarmManager<br/>(a1/f1 事件 + ta1/tf1 待办)"]
        SA["AccountAuthenticator + ContactsSyncAdapter<br/>(仅 ContactsContract，按需启用)"]
    end
    SYS["Android 系统 ContactsContract<br/>(RawContacts)"]

    R <--> DAV <--> SYNC <--> DB
    CODEC --- SYNC
    DB --> PROJ
    PROJ --> UI
    PROJ --> W
    PROJ --> ALM
    SYNC <--> SA <--> SYS
```

关键隔离与裁剪原则：
- **日历完全不碰系统 `CalendarContract`**：保留 `0.7.2` 的 `events`、`sync_outbox`、既有 `VEVENT` 资源处理与恢复语义及回归测试不变；不声明 `READ_CALENDAR` / `WRITE_CALENDAR` 权限；彻底消除系统日历隐藏删行竞态、无 `VERSION` 断言、HyperOS 日历兼容性与双响闹钟风险。
- **不引入新重型依赖**：vCard 3.0 与 `VTODO` 延续纯 Kotlin 无损行保留自研引擎，零外部 iCalendar / vCard 库；桌面挂件延续原生 `RemoteViews` + `RemoteViewsService`。
- **先抽资源级安全原语，保留 `VEVENT` 恢复语义**：新通道（待办、通讯录）补齐与现行 `Schema v6` 等价的尝试留痕、强 ETag 配对指纹、重建基线、共享路径与 `MOVE` 源清理门禁；现有 `VEVENT` 资源处理与冲突恢复继续作为回归基准，**仅允许**把物理集合级拉取与游标提交编排提取出来以支持混合集合统一游标，避免两套拉取循环竞态。
- **架构守卫从 S0 起每阶段必跑**：S0 须同步修改 `scripts/verify_arch_guard.py` 默认顺序**与** `scripts/arch-baseline.json` 的 `layer_order`（登记 `core.vcard`、`core.carddav`、`app.syncadapter`，并将 `core.vcard` 置于 `core.domain` 下层以供 `ContactThreeWayMerger` 依赖），不在 `core.ical` 下新建无必要直接子包，不扩张既有依赖环、`AppGraph` 引用数、`catch (_: Exception)` 与无取消保护的 `runCatching` 棘轮。

### 13.2 模块与职责划分

- **`:core` 新增 / 扩展**：
  - `core/vcard/`：`VcardDocument`、`VcardParser`、`VcardEditor`、`VcardFolding`（无损物理行保留 + 兼容未折行长行 + UTF-8 安全折行 + `TYPE=`/`X-ABLabel` 分组）。
  - `core/ical/`（保持扁平包，避免新增 `core.ical.*` 守卫节点）：
    - 复用现有 `IcsDocument` 通用组件树（已支持 `findComponents("VTODO")`），仅防御性收紧 `IcsEditor.removeComponents()`，禁止在畸形混合资源中误删 `VTODO`；
    - 现状勘误：当前仓库**不存在**独立 `ValarmCodec` 文件，现有提醒编解码位于 `DefaultIcsEditor.kt`；S2 先拆出共享 VALARM 语法辅助类，再分别处理 `VEVENT`（`DTSTART` 锚点）与 `VTODO`（`DUE`/`DTSTART` 锚点）；
    - 新增 `ParsedVTodo`、`VTodoEditor`、`VTodoSemantic`。
  - `core/carddav/`：`AddressBookDiscovery`、`CardDavXml`（`urn:ietf:params:xml:ns:carddav`、`addressbook-home-set`、`addressbook-query`、`addressbook-multiget`、`sync-collection`，正文读取禁止 `trim()`）。
  - `core/caldav/`：扩展 `DefaultCalendarDiscovery` 与 `DavXml` 解析 `supported-calendar-component-set`（区分服务器宣告能力与 `UNKNOWN`）；复用 `OkHttpCalDavClient`（已支持 `put` 自定义 `contentType`，`report()` 显式传 `depth = 0` 给 `multiget`）。
  - `core/storage/`：新增 Schema `v6 → v7` 迁移（保留 `SchemaMigrator.ensureCurrentOnOpen` / `Schema.ensureStructure` 幂等补结构机制）与 `TodoRepository`、`TodoOutboxRepository`、`ContactRepository`、`AddressBookRepository`、`ContactSyncLinkRepository`、`CollectionResourceIndexRepository`。
  - `core/sync/`：
    - 贯穿改造 `SyncContracts.kt`：`SyncRequest` **与** `SyncEngine` 执行入口均携带 `categories: Set<SyncCategory>` 与 `triggerReason`，返回按类别拆分的 `SyncReport`（避免联系人请求被事件请求吞并，或事件错误污染联系人结果），并在执行时刻重检开关；
    - 抽取资源级恢复原语（`ResourcePutAttemptStore`、`ResourceTagPairStore`、`ResourceRecreateBaselineStore`、`ResourceSharedPathStore`、`MoveSourceGuard`），供 `TodoSyncEngine`、`ContactSyncEngine` 使用；
    - 从 `DefaultSyncEngine` 提取物理集合级统一拉取与游标提交编排，结合 `collection_resource_index` 分发并在全部启用通道完成后原子推进游标（保留 `VEVENT` 资源处理、冲突与恢复语义）。
  - `core/domain/`：
    - 改造 `AlarmIdCodec`、`FiredKeyCodec`、`ReminderPlanner`：定义密封类型 `AlarmIdentity`（`EventAlarm` 保留 `a1.`/`f1.` 原语义；`TodoAlarm` 使用 `ta1.`/`tf1.` 含 `(todoId, slotKey, alarmKey)`）；
    - 新增 `WidgetTodoProjector`、`WidgetFusionProjector`、`VTodoRecurrenceAdvancer`、`ContactThreeWayMerger`。
- **`:app` 新增 / 扩展**：
  - `syncadapter/`：`CalWidgetAccountService`、`ContactsSyncAdapterService`、`SystemContactsBridge`、`SyncToggleCoordinator`（绑定 `ContentResolver.setIsSyncable`/`setSyncAutomatically`、`SyncStatusObserver`、主进程共享同一 `SyncCoordinator`）。**无 `CalendarSyncAdapterService`。**
  - `reminder/`：全面适配 `AlarmIdentity`（修复 `ReminderDelivery.kt` 遇非 `a1.` snooze 直接删除的行为、`ReminderReceiver.kt` 通知/取消/重建、`ReminderScheduler.kt` 混合链头选取与分类有效性重验）。
  - `widget/`：新增 `TodoWidget2x2Receiver`、`TodoWidget4x2Receiver`、`FusionWidget4x2Receiver`、`TodoListService`、`FusionListService`、`WidgetTodoDetailActivity`、类型路由入口；抽取 `AgendaRowIds` 为带类型前缀（`ev:`/`td:` + 槽位身份）的通用稳定 ID 分配器；扩展 `WidgetQuickCreateActivity`（`EVENT | TODO | SWITCHABLE` + 双模式独立草稿）；扩展 `WidgetRerenderScheduler` 覆盖全部 5 挂件与逾期时刻。
  - `ui/`：新增 `ui/onboarding/`、`ui/todo/`、`ui/contacts/`（仅在「通讯录服务器同步=开 且 同步到系统=关」时展示），以及设置页「同步内容」卡片；全量排查 `QuickCreateViewModel` 等选集合兜底逻辑，严格按 `events_enabled = 1` / `todos_enabled = 1` 过滤。

### 13.3 SQLite Schema 演进设计（`v6 → v7`，全部 DDL 在 S0 一次落库）

基于现行 `Schema.VERSION = 6`（见 §4.1）通过 `Migration(6, 7)` 在 **S0 阶段一次性创建全部 v7 表与列**（S1/S2 仅实现仓储、引擎与测试，不再漂移 `Schema.VERSION`）；`SchemaMigrator.ensureCurrentOnOpen` 必须继续覆盖**全新安装、标准 v6 正式库、曾缺附加列的旧 v6 开发库**三种路径。

```sql
-- 0. 账户表增加代次（账户重建/重绑时递增，防旧系统映射串绑）
ALTER TABLE accounts ADD COLUMN account_generation INTEGER NOT NULL DEFAULT 1;

-- 1. 集合表：区分「服务器宣告能力」「应用启用用途」「各通道初始化状态」
ALTER TABLE calendars ADD COLUMN declared_components TEXT NOT NULL DEFAULT 'UNKNOWN';
  -- UNKNOWN | VEVENT | VTODO | VEVENT,VTODO（RFC 4791 §5.2.3：缺失视为支持全部）
ALTER TABLE calendars ADD COLUMN events_enabled INTEGER NOT NULL DEFAULT 1;
ALTER TABLE calendars ADD COLUMN todos_enabled INTEGER NOT NULL DEFAULT 0;
ALTER TABLE calendars ADD COLUMN events_initialized INTEGER NOT NULL DEFAULT 0;
ALTER TABLE calendars ADD COLUMN todos_initialized INTEGER NOT NULL DEFAULT 0;
-- 迁移回填规约（防 P0-B 升级漏删增量）：
-- 1) 对现有 events 表中 remote_href 非空的记录回填 collection_resource_index（component_kind='VEVENT'）
-- 2) 仅当某日历所有 CLEAN 事件均具规范 remote_href 且已有 sync_token 时置 events_initialized=1；否则置 0 并清空 ctag/sync_token 触发重对账

-- 2. 混合集合统一资源类型索引（解决 RFC 6578 集合级 sync-token 漏增量与无正文删除分类）
CREATE TABLE collection_resource_index (
    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
    remote_href TEXT NOT NULL,
    component_kind TEXT NOT NULL,                 -- VEVENT | VTODO | MIXED_UNSUPPORTED | UNKNOWN
    etag TEXT,
    updated_at_ms INTEGER NOT NULL,
    PRIMARY KEY (calendar_id, remote_href)
);

-- 3. 待办表（补齐 version/DTSTART/DURATION/有效截止；uid 可空供缺 UID 异常资源隔离）
CREATE TABLE todos (
    id TEXT PRIMARY KEY,
    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
    uid TEXT,                                     -- 缺 UID 畸形资源为 NULL 并置 quarantine_reason
    remote_href TEXT,
    etag TEXT,
    version INTEGER NOT NULL DEFAULT 1,           -- 每次本地修改递增，供 put_attempts.entity_version 引用
    icalendar_data TEXT NOT NULL,
    summary TEXT NOT NULL DEFAULT '',
    description TEXT,
    status TEXT NOT NULL DEFAULT 'NEEDS-ACTION',  -- NEEDS-ACTION | COMPLETED | IN-PROCESS | CANCELLED
    percent_complete INTEGER,
    priority INTEGER NOT NULL DEFAULT 0,          -- 0=无, 1-4=高, 5=中, 6-9=低
    dtstart_is_all_day INTEGER NOT NULL DEFAULT 0,
    dtstart_epoch_ms INTEGER,
    dtstart_date TEXT,
    duration_spec TEXT,                           -- 原 DURATION 字面值（仅无 DUE 时推导有效截止）
    due_is_all_day INTEGER NOT NULL DEFAULT 0,
    due_epoch_ms INTEGER,                         -- 显式 DUE（NULL=无显式截止）
    due_date TEXT,                                -- 全天截止 YYYY-MM-DD
    effective_due_epoch_ms INTEGER,               -- 排序、逾期与提醒判定用（DUE 优先，否则 DTSTART+DURATION，否则 NULL）
    timezone_id TEXT,
    is_floating INTEGER NOT NULL DEFAULT 0,
    completed_at_ms INTEGER,
    parent_uid TEXT,                              -- RELATED-TO;RELTYPE=PARENT
    rrule TEXT,
    reminder_minutes INTEGER,                     -- 主 VALARM 偏移分钟，NULL=不提醒
    quarantine_reason TEXT,                       -- 非空表示畸形/缺UID/COUNT=0/不支持混合资源，只读隔离
    sync_status TEXT NOT NULL DEFAULT 'CLEAN',
    conflict_remote_ics TEXT,
    conflict_remote_etag TEXT,
    conflict_remote_href TEXT,
    conflict_remote_deleted INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    deleted_at_ms INTEGER,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);
CREATE UNIQUE INDEX uniq_todos_cal_href ON todos(calendar_id, remote_href) WHERE remote_href IS NOT NULL;
CREATE INDEX idx_todos_cal_status_due ON todos(calendar_id, status, effective_due_epoch_ms);
CREATE INDEX idx_todos_parent_uid ON todos(calendar_id, parent_uid) WHERE parent_uid IS NOT NULL;

-- 4. 待办 Outbox 与等价恢复不变量表（只存 content_fp 指纹，不冗余复制整份正文）
CREATE TABLE todo_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    todo_id TEXT NOT NULL UNIQUE REFERENCES todos(id) ON DELETE CASCADE,
    generation INTEGER NOT NULL DEFAULT 1,
    op_kind TEXT NOT NULL,                        -- CREATE | UPDATE | MOVE | DELETE
    target_calendar_id TEXT NOT NULL,
    target_href TEXT,
    old_calendar_id TEXT,
    old_remote_href TEXT,
    old_etag TEXT,
    confirmed_target_href TEXT,
    confirmed_target_ics TEXT,
    confirmed_target_etag TEXT,
    source_deleted INTEGER NOT NULL DEFAULT 0,
    source_delete_etag TEXT,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    next_attempt_at_ms INTEGER,
    created_at_ms INTEGER NOT NULL
);

CREATE TABLE todo_put_attempts (
    attempt_no INTEGER PRIMARY KEY AUTOINCREMENT,
    todo_id TEXT NOT NULL REFERENCES todos(id) ON DELETE CASCADE,
    generation INTEGER NOT NULL,
    op_kind TEXT NOT NULL,
    calendar_id TEXT NOT NULL,
    href TEXT NOT NULL,
    icalendar_data TEXT NOT NULL,
    entity_version INTEGER NOT NULL,              -- 对应 todos.version
    cond_kind TEXT NOT NULL,                      -- IF_NONE_MATCH_ANY | IF_MATCH | NONE
    cond_etag TEXT,
    result TEXT NOT NULL,                         -- UNKNOWN | REJECTED | CONFIRMED
    direct_etag TEXT,
    created_at_ms INTEGER NOT NULL
);
CREATE INDEX idx_todo_put_attempts ON todo_put_attempts(todo_id, generation);

CREATE TABLE todo_tag_pairs (
    todo_id TEXT NOT NULL REFERENCES todos(id) ON DELETE CASCADE,
    href TEXT NOT NULL,
    etag TEXT NOT NULL,
    content_fp TEXT NOT NULL,                     -- 规范表示 SHA-256（与 EventRepository 一致，不冗余存全文）
    source TEXT NOT NULL,                         -- PULL | GET | PUT | MOVE_TARGET | RESTORE
    generation INTEGER NOT NULL,
    observed_at_ms INTEGER NOT NULL,
    PRIMARY KEY (todo_id, href, etag)
);

CREATE TABLE todo_recreate_baselines (
    todo_id TEXT NOT NULL REFERENCES todos(id) ON DELETE CASCADE,
    href TEXT NOT NULL,
    icalendar_data TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'CONFIRMED',       -- CONFIRMED | LEGACY
    PRIMARY KEY (todo_id, href, icalendar_data)
);

CREATE TABLE todo_shared_paths (
    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
    path_key TEXT NOT NULL,
    PRIMARY KEY (calendar_id, path_key)
);

-- 5. 重复待办「归档 + 推进」两步幂等操作日志（不设级联删，活跃期间禁止硬删丢失恢复证据）
CREATE TABLE todo_recurrence_ops (
    master_todo_id TEXT NOT NULL,
    slot_key TEXT NOT NULL,                       -- 原始周期槽位（如 D:2026-12-20 或 T:20261220T090000Z）
    origin_calendar_id TEXT NOT NULL,
    master_uid TEXT NOT NULL,
    master_href TEXT,
    master_etag TEXT,
    master_generation INTEGER NOT NULL,
    origin_rrule TEXT NOT NULL,
    expected_next_due TEXT,                       -- 预期推进后锚点，供 412 收敛核对（防误认手工改期）
    expected_next_rrule TEXT,                     -- 含递减后的 COUNT
    archive_uid TEXT NOT NULL,                    -- 确定性生成，防双端并发重复归档
    archive_href TEXT NOT NULL,                   -- 确定性归档路径 <calPath>/<archiveUid>.ics
    archive_todo_id TEXT,
    archive_etag TEXT,
    archive_content_fp TEXT,                      -- 归档语义指纹（忽略 DTSTAMP/COMPLETED 等易变时间）
    state TEXT NOT NULL,                          -- PENDING | ARCHIVE_CONFIRMED | MASTER_CONFIRMED | DONE | CONFLICT
    last_error TEXT,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    PRIMARY KEY (master_todo_id, slot_key)
);

-- 6. 通讯录集合与联系人表（补齐 version，uid 可空供异常隔离，独立系统冲突快照）
CREATE TABLE addressbooks (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    remote_url TEXT NOT NULL UNIQUE,
    display_name TEXT NOT NULL,
    is_local_readonly INTEGER NOT NULL DEFAULT 0,
    remote_readonly INTEGER NOT NULL DEFAULT 0,
    supports_sync_token INTEGER NOT NULL DEFAULT 0,
    ctag TEXT,
    sync_token TEXT,
    initialized INTEGER NOT NULL DEFAULT 0,
    sort_order INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE contacts (
    id TEXT PRIMARY KEY,
    addressbook_id TEXT NOT NULL REFERENCES addressbooks(id) ON DELETE CASCADE,
    uid TEXT,                                     -- 缺 UID 畸形资源为 NULL 并置 quarantine_reason
    remote_href TEXT,
    etag TEXT,
    version INTEGER NOT NULL DEFAULT 1,           -- 每次本地修改递增，供 put_attempts.entity_version 引用
    vcard_data TEXT NOT NULL,                     -- 完整 vCard 原文（未编辑行物理保留）
    vcard_version TEXT NOT NULL DEFAULT '3.0',
    quarantine_reason TEXT,                       -- 非空表示 vCard 4.0 / 缺UID / 重复SOURCE_ID / 无法解析，只读隔离
    display_name TEXT NOT NULL DEFAULT '',
    structured_name TEXT,
    phones_json TEXT,
    emails_json TEXT,
    org TEXT,
    title TEXT,
    bday TEXT,
    note TEXT,
    sync_status TEXT NOT NULL DEFAULT 'CLEAN',
    conflict_remote_vcard TEXT,
    conflict_remote_etag TEXT,
    conflict_remote_href TEXT,
    conflict_remote_deleted INTEGER NOT NULL DEFAULT 0,
    system_conflict_snapshot_json TEXT,           -- 独立于远端冲突快照，支持三方分叉完整保留
    system_conflict_version INTEGER,
    last_error TEXT,
    deleted_at_ms INTEGER,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);
CREATE UNIQUE INDEX uniq_contacts_ab_href ON contacts(addressbook_id, remote_href) WHERE remote_href IS NOT NULL;
CREATE INDEX idx_contacts_ab_name ON contacts(addressbook_id, display_name);

-- 7. 联系人 Outbox 与等价恢复不变量表（tag_pairs 只存指纹，防止含大 PHOTO 的 vCard 膨胀）
CREATE TABLE contact_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    contact_id TEXT NOT NULL UNIQUE REFERENCES contacts(id) ON DELETE CASCADE,
    generation INTEGER NOT NULL DEFAULT 1,
    op_kind TEXT NOT NULL,                        -- CREATE | UPDATE | MOVE | DELETE
    target_addressbook_id TEXT NOT NULL,
    target_href TEXT,
    old_addressbook_id TEXT,
    old_remote_href TEXT,
    old_etag TEXT,
    confirmed_target_href TEXT,
    confirmed_target_vcard TEXT,
    confirmed_target_etag TEXT,
    source_deleted INTEGER NOT NULL DEFAULT 0,
    source_delete_etag TEXT,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    next_attempt_at_ms INTEGER,
    created_at_ms INTEGER NOT NULL
);

CREATE TABLE contact_put_attempts (
    attempt_no INTEGER PRIMARY KEY AUTOINCREMENT,
    contact_id TEXT NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
    generation INTEGER NOT NULL,
    op_kind TEXT NOT NULL,
    addressbook_id TEXT NOT NULL,
    href TEXT NOT NULL,
    vcard_data TEXT NOT NULL,
    entity_version INTEGER NOT NULL,              -- 对应 contacts.version
    cond_kind TEXT NOT NULL,
    cond_etag TEXT,
    result TEXT NOT NULL,                         -- UNKNOWN | REJECTED | CONFIRMED
    direct_etag TEXT,
    created_at_ms INTEGER NOT NULL
);
CREATE INDEX idx_contact_put_attempts ON contact_put_attempts(contact_id, generation);

CREATE TABLE contact_tag_pairs (
    contact_id TEXT NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
    href TEXT NOT NULL,
    etag TEXT NOT NULL,
    content_fp TEXT NOT NULL,                     -- 规范表示 SHA-256（避免复制含大 PHOTO 原文）
    source TEXT NOT NULL,
    generation INTEGER NOT NULL,
    observed_at_ms INTEGER NOT NULL,
    PRIMARY KEY (contact_id, href, etag)
);

CREATE TABLE contact_recreate_baselines (
    contact_id TEXT NOT NULL REFERENCES contacts(id) ON DELETE CASCADE,
    href TEXT NOT NULL,
    vcard_data TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'CONFIRMED',
    PRIMARY KEY (contact_id, href, vcard_data)
);

CREATE TABLE contact_shared_paths (
    addressbook_id TEXT NOT NULL REFERENCES addressbooks(id) ON DELETE CASCADE,
    path_key TEXT NOT NULL,
    PRIMARY KEY (addressbook_id, path_key)
);

-- 8. 通讯录已确认系统基线表（仅存已确认共同祖先，绝不提前写入未确认改动）
CREATE TABLE system_contact_links (
    contact_id TEXT PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE,
    account_generation INTEGER NOT NULL,
    system_raw_contact_id INTEGER NOT NULL,       -- RawContacts._ID（严禁用聚合 Contacts._ID）
    system_source_id TEXT NOT NULL,               -- RawContacts.SOURCE_ID（账户代次内唯一）
    last_system_version INTEGER,                  -- 已确认对齐的 RawContacts.VERSION
    last_aligned_system_snapshot_json TEXT NOT NULL, -- 已确认的系统可表达字段规范快照（含 prop_id）
    last_aligned_vcard_data TEXT NOT NULL,        -- 已确认的完整 vCard 原文基线
    last_aligned_etag TEXT,
    synced_at_ms INTEGER NOT NULL,
    UNIQUE (account_generation, system_raw_contact_id),
    UNIQUE (account_generation, system_source_id)
);

-- 9. 联系人跨库待确认操作日志（与已确认基线严格分离，支撑崩溃恢复与条件重试）
CREATE TABLE contact_pending_system_ops (
    contact_id TEXT PRIMARY KEY REFERENCES contacts(id) ON DELETE CASCADE,
    account_generation INTEGER NOT NULL,
    op_kind TEXT NOT NULL,                        -- ACK_DIRTY | ACK_DELETE | MIRROR_CREATE | MIRROR_UPDATE | MIRROR_DELETE
    target_raw_contact_id INTEGER,
    target_source_id TEXT,
    expected_version INTEGER,                     -- 断言用 RawContacts.VERSION
    local_generation INTEGER,                     -- 关联的 contact_outbox.generation
    input_system_snapshot_json TEXT,              -- 本次摄入时读到的系统快照
    candidate_system_snapshot_json TEXT,          -- 确认生效后才晋升写入 last_aligned_*
    candidate_vcard_data TEXT,
    candidate_etag TEXT,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);
```

**资源级授权证据矩阵**（`todo_*` 与 `contact_*` 统一遵循与现行 `EventRepository` / `OutboxRepository` 等价的证据纪律）：

| 证据类型 | 能否授权覆盖 (`If-Match`) | 能否授权删除 | 备注 |
|---|---|---|---|
| 强 ETag + `tag_pairs` 指纹匹配 | 可以 | 可以 | 与现行 `EventRepository` 强配对规则一致 |
| 弱 ETag / 无标签 / 缺指纹旧配对 | **禁止** | **禁止** | 仅作路径提示，须重新 `GET` 核实并配对 |
| `put_attempts.result = UNKNOWN` | 仅在 `GET` 匹配同一尝试内容时认领 | **禁止** | 未获确认的试探性写入不得删远端 |
| `put_attempts.result = REJECTED` | **禁止** | **禁止** | 仅作失败残留路径提示 |
| `recreate_baselines.kind = LEGACY` | **禁止** | **禁止** | 升级遗留基线只提示路径 |
| 在途写入路径被墓碑接手 | — | 仅转移已确认尝试 | 与 `OutboxRepository` 墓碑尝试转移规则一致 |

提醒表复用与分阶段启用：现有 `fired_reminders` 以 `reminder_key` 为主键，`snoozes` 仅外键引用 `calendars(id)`，表本身可复用；S2 完成 `AlarmIdCodec`（保留 `a1.` 并新增 `ta1.`）、`FiredKeyCodec`（保留 `f1.` 并新增 `tf1.`，`tf1.` 继续携带 `expectedAtS`）及 `ReminderPlanner` 改造，**直到 S4 完成 `ReminderDelivery`/`ReminderReceiver`/`ReminderScheduler` 全链投递改造前，严禁实际生成待办 snooze**。

### 13.4 无损引擎扩展：vCard 3.0 与 `VTODO`
1. **vCard 3.0 引擎（`core/vcard/`）**：
   - **无损定义**：未修改的逻辑属性逐字保留其原始物理行（含原有折行形态）；仅被修改或新增的属性按 RFC 2426 / UTF-8 75 字节安全折行重新序列化（修改/新建行统一使用 `CRLF`）。
   - 解析兼容 `CRLF`/`LF`、BOM、任意长度未折行长行、`[ \t]` 续行；参数解析大小写不敏感，完整支持 `TYPE=HOME,VOICE`、多组 `TYPE=`、带引号参数；完整保留属性组前缀与关联标签（如 `item1.TEL` + `item1.X-ABLabel`）、`N`/`ADR`/`ORG` 中转义分隔符与空槽位、重复电话号码及其顺序与 `PREF`、内联 Base64 `PHOTO` 及未知 `X-*`。
   - **按实例定点编辑/删除**：系统端删除某一个电话或邮箱时，依据 `prop_id` 映射到对应 vCard 属性实例定点移除，禁止重建整个 `TEL`/`EMAIL` 列表导致未知参数丢失；编辑时更新 `REV`（若原卡存在或新建时写入时间戳）。
   - **隔离策略**：vCard 4.0 或无法可靠解析的资源写入 `quarantine_reason`，UI 与 SyncAdapter 均保持只读，禁止转换覆盖原文。
2. **`VTODO` 引擎（`core/ical/`）**：
   - 复用 `IcsDocument` 通用组件树；收紧 `IcsEditor.removeComponents()` 防止异常资源误删 `VTODO`。
   - **资源分类策略**：① 同一集合内的独立 `VEVENT` 与 `VTODO` 资源正常支持；② 单资源内异常混有 `VEVENT`+`VTODO` 或多个不同 UID → `quarantine_reason` 只读隔离；③ 同 UID 主任务含 `RECURRENCE-ID` 分离组件 → 整体保留、v1 标为只读不可破坏性修改。
   - **VALARM 拆分**：将现行 `DefaultIcsEditor.kt` 中的提醒编解码逻辑抽为共享语法辅助，分别封装 `VEVENT`（`DTSTART` 锚点）与 `VTODO`（`DUE` / `DTSTART` / 绝对时刻锚点），保留多条提醒与未知 `ACTION` 原文；**没有有效截止时间**（`effective_due_epoch_ms == NULL`）的任务即使含 `VALARM` 也只保留原文、不触发到期提醒（`DTSTART + DURATION` 推导有效截止后正常提醒）。
   - **时间模型边界**：

     | 场景 | 存储与显示口径 |
     |---|---|
     | 仅 `DTSTART`、无 `DUE` | 保留原 `DTSTART`，`effective_due_epoch_ms = NULL`，按无截止任务展示且不发到期提醒 |
     | `DTSTART + DURATION` | 推导 `effective_due_epoch_ms`（排序/逾期/提醒统一使用它），编辑时不与 `DUE` 同时写入 |
     | `DTSTART + DUE` | 保持值类型与有效先后关系，重复推进时等跨度联动 |
     | 全天 `DUE;VALUE=DATE` | 当日结束前可操作，次日本地午夜转逾期；提醒用默认墙钟时间（如 09:00） |
     | 精确 `DUE` | `now >= due` 即转逾期 |
     | 仅 `DUE` 重复任务 | 兼容读取时以 `DUE` 为推进锚点；新建标准重复任务统一写入 `DTSTART` + `DUE`（RFC 5545 §3.3.10） |

3. **重复待办幂等归档与推进（`VTodoRecurrenceAdvancer`）**：
   - **确定性归档 UID 与路径**：由 `(masterUid, slotKey)` 确定性推导 `archive_uid` 与 `archive_href`（`<calPath>/<archiveUid>.ics`），并在 `todo_recurrence_ops` 冻结 `origin_calendar_id`、`master_uid/href/etag/generation`、`origin_rrule`、`expected_next_due/rrule`、`archive_content_fp`。
   - **并发归档与 `no-uid-conflict` 处理**：`PUT If-None-Match: *` 若命中 `412` 或 `403 no-uid-conflict`（RFC 4791 §5.3.2.1，他端使用了不同 href），按 UID 定位已有归档并比对**语义指纹**（忽略 `DTSTAMP`/`COMPLETED` 等易变时间）；若完全一致则收敛为 `ARCHIVE_CONFIRMED`；若已被他端编辑分叉则保留对方副本并置 `CONFLICT`，绝不盲覆。
   - **`COUNT` / `UNTIL` 语义**：
     - 若原 `RRULE` 含 `COUNT=N`：非法 `COUNT=0` 置 `quarantine_reason` 隔离；当 `N == 1` 时不再生成归档副本，直接将主任务设为 `STATUS:COMPLETED`、`PERCENT-COMPLETE:100`、`COMPLETED:<now>` 并保留原 `RRULE`（取消完成时清空状态回到活跃态）；当 `N > 1` 时推进后主任务写入 `COUNT=(N-1)`，**严禁原样保留旧 `COUNT`**；
     - 若含 `UNTIL`：下一期超过 `UNTIL` 时直接收敛为已完成；
     - 完整测试月末（31 号）、闰年 2 月 29 日、DST 边界及跨多期逾期。
   - **两步远端恢复与互斥**：`todo_recurrence_ops` 持久化 `PENDING → ARCHIVE_CONFIRMED → MASTER_CONFIRMED → DONE`；活跃日志未收敛前**禁止**硬删主任务、**禁止**对主任务发起 `MOVE`、改写 `RRULE`/`COUNT` 或再次完成（UI 提示等待或先消解）；主任务更新遇 412 重读远端时，须核对远端符合 `expected_next_due` 与 `expected_next_rrule` 才判定他端已完成该期，**仅凭日期晚于 `slotKey` 不得视为完成**（防止手工改期被误吞）。
   - **子任务规则**：v1 禁止单个带活跃父子关系的待办跨集合 `MOVE`（避免 `parent_uid` 跨集合断裂）；渲染层做环检测与孤儿任务根级展示；父任务推进下一期时子任务维持原 `parent_uid` 与自身状态，归档副本不继承活跃子任务。

### 13.5 协议扩展：CardDAV、CalDAV `VTODO` 与混合集合游标
- **HTTP 层复用**：`OkHttpCalDavClient` 保持不变，已支持 `put` 自定义 `contentType`（CardDAV 用 `text/vcard; charset=utf-8`）；`report()` 必须由调用方显式传 `depth = 0` 给 `addressbook-multiget`（默认仍为 `1`）。
- **发现链**：
  - `CalDAV`：`PROPFIND` 增查 `supported-calendar-component-set`（缺失存 `UNKNOWN`，按 RFC 4791 §5.2.3 视为支持全部）；
  - `CardDAV`：独立 `/.well-known/carddav` → `current-user-principal` → `addressbook-home-set` → `PROPFIND Depth:1` 识别 `card:addressbook`（回退策略同 CalDAV），结果独立写入 `addressbooks`。
- **混合集合统一游标（RFC 6578 安全性）**：
  - `sync-collection` 与 `ctag` 是物理集合级游标，**禁止**由 `VEVENT` 与 `VTODO` 各自推进同一 token；
  - 仅当该物理集合上**全部已启用通道**均满足 `*_initialized = 1` 时，才允许因 `ctag` / `sync_token` 未变而快速跳过；
  - 统一按物理集合拉取增量变更，依正文组件类型或 `collection_resource_index` 分发。无正文删除须核对索引、两类本地行及在途源目标。混合集合仅在增量无法归类时标记重对账，完整全量中的历史删除按 §16.3 处理。
  - 新开启 `todos_enabled`（或停用后重开任一通道）时，置对应 `*_initialized = 0` 执行全量缺失对账，其间不得独立推进物理集合 token；仅当全部启用通道分页完整落盘且校验**原 `sync_token`、启用状态与初始化状态未在同步期间变更（CAS）**时，才原子推进集合游标。分页失败严禁推进游标或执行缺失删除对账，已落盘页面支持幂等重放。
- **CardDAV 拉取、原文保真与超限降级**：
  - 优先 `sync-collection`；全量兜底发无筛选 `addressbook-query`（仅取 href + etag），再发 `addressbook-multiget`（`Depth: 0`）；
  - 批大小同时受**条数上限（50–100 条）**与预估字节预算约束；若因未知大 `PHOTO` 超限或失败，自动二分拆批直至单资源降级 `GET`（并配对强 ETag；若服务器对 XML 内联 `address-data` 做过换行规范化且需要严格原文表示，也允许通过 `GET` 校对）；单条失败、分页未尽或 DAV 属性错误时保留游标与旧数据；`.vcf` 路径生成与无 ETag 补查走独立 vCard 路径，绝不调用 ICS 解析器。

### 13.6 通讯录 `ContactsContract` SyncAdapter 架构与三方冲突模型
1. **组件与清单（无日历 SyncAdapter）**：
   - `CalWidgetAccountService`：账户类型经 Gradle `resValue` 写入 `@string/account_type`（值为 `${applicationId}.account`），确保 `authenticator.xml`、`syncadapter_contacts.xml` 与代码同源（不假定普通 XML 自动展开 manifest placeholder）；凭据仅存 `EncryptedSharedPreferences`，不写入 `AccountManager` 明文密码；
   - `ContactsSyncAdapterService`：`contentAuthority = "com.android.contacts"`、`supportsUploading = "true"`、`allowParallelSyncs = "false"`，与主应用同进程共享唯一 `SyncCoordinator`；
   - 权限声明：仅新增 `READ_CONTACTS`、`WRITE_CONTACTS`、`READ_SYNC_SETTINGS`、`WRITE_SYNC_SETTINGS`（不声明 `READ_CALENDAR` / `WRITE_CALENDAR`）。
2. **状态建模与开关同源绑定**：
   - 独立跟踪 **7 项状态**：`serverSyncEnabled`、`systemSyncRequested`、`accountExists`、`isSyncable`（三态：`1` / `0` / `-1` 未知）、`systemSyncAuto`、`runtimePermissionGranted`、`masterSyncAuto`；
   - `SyncToggleCoordinator` 注册 `SyncStatusObserver` 并在应用启动/回到前台时主动对账；关闭 `serverSyncEnabled` 时联动停用系统同步；后台 `onPerformSync` 发现无权限或已停用时立即安全退出（绝不弹窗）。
3. **四阶段排他同步与跨库确认（严禁提前覆盖已确认基线）**：
   1. **系统变更摄入**（仅查询本应用 `ACCOUNT_TYPE + ACCOUNT_NAME` 名下的 `RawContacts` `DIRTY=1` / `DELETED=1`，连同 `Data` 与 `VERSION`；导入/克隆导致 `SOURCE_ID` 重复时隔离核对）：
      - **先恢复挂起的 `contact_pending_system_ops`**：重读对应 `RawContacts` 核实上一轮 `applyBatch` 是否已实际生效（若已生效则将 `candidate_*` 晋升为 `system_contact_links.last_aligned_*` 并清除 pending；若未生效且版本已变则丢弃旧 pending 重新合并）；
      - 新建系统行先分配稳定 `contact.id` 与 `SOURCE_ID`（写回后**重读最新 `RawContacts.VERSION`**）；
      - 与**已确认的** `system_contact_links.last_aligned_system_snapshot_json` 做属性级三方合并（准确区分「系统删号码 A」与「远端加号码 C」），基于 `last_aligned_vcard_data` 外科编辑并保留 `PHOTO`/`X-ABLabel`/`X-*`；
      - **先提交 SQLite 事务**：写入 merged vCard、`contact_outbox` 并在 `contact_pending_system_ops` 写入 `ACK_DIRTY`/`ACK_DELETE`、`expected_version`、`input_system_snapshot_json` 与 `candidate_*`，**绝不提前覆盖 `last_aligned_*`**；
      - **单次无 yield `applyBatch`**（带 `CALLER_IS_SYNCADAPTER=true`）：以 `ContentProviderOperation.newAssertQuery` 同时校验 `ACCOUNT_TYPE`、`ACCOUNT_NAME`、`RawContacts._ID`、`SOURCE_ID`、`VERSION == expected_version` 且命中行数 `== 1`，通过后才清除 `DIRTY`（或删除墓碑）；断言失败立即中止整批，保留旧 `last_aligned_*` 与 pending 等下轮重读合并；断言通过后再将 `candidate_*` 晋升写入 `last_aligned_*` 并清除 pending。
   2. **Push `contact_outbox` → Radicale**：对存在未结算 `ACK_DIRTY` / `ACK_DELETE` pending 的联系人，**暂缓推送旧 Outbox 操作**（防止用户撤销/再改未摄入前推送过期数据）；其余按 §13.3 恢复原语正常推送。
   3. **Pull Radicale → SQLite**（遇 412 分叉写入 `conflict_remote_*`）。
   4. **SQLite → `ContactsContract` 镜像**（同样通过 `contact_pending_system_ops` 登记 `MIRROR_CREATE` / `MIRROR_UPDATE` / `MIRROR_DELETE` + **条件 `applyBatch` 断言 `VERSION`**，禁止先查 `VERSION` 再无条件写 `Data`；确认成功后再更新 `last_aligned_*` 与 `last_system_version`；跳过 `CONFLICT` 或存在未核实 pending 的实体）。
4. **交叉状态矩阵（简表）**：

   | 本地 SQLite \ 系统端 | 系统未改 | 系统新增 | 系统修改 | 系统删除 |
   |---|---|---|---|---|
   | `CLEAN` | 无操作 | 分配身份并入队 `CREATE` | 字段级合入并入队 `UPDATE` | 入队 `DELETE` |
   | `NEW_LOCAL` | 镜像写入系统 | 按 `SOURCE_ID` 关联 | 标记 `system_conflict` | 取消未上传 `CREATE`（或入未知结果核实） |
   | `MODIFIED_LOCAL` / `MOVE` | 待 Push 后镜像 | — | 三方字段合并；同字段分叉则置 `system_conflict` | 置 `system_conflict`（不静默删） |
   | `DELETED_LOCAL` | 推送后清理系统行 | — | 置 `system_conflict`（不静默丢编辑） | 合并为单次远端 `DELETE` |
   | `CONFLICT` / `ERROR` | 禁止镜像覆盖 | — | 保留独立 `system_conflict_snapshot_json` | 保留待人工消解 |

5. **异常退出与 `SyncResult` 映射**：账户被移除、权限撤销、关闭开关均只清理/挂起映射状态（账户重建时递增 `accounts.account_generation`），绝不生成远端 `DELETE`；Android `SyncStats` 无取消/超时专用计数器——取消按协程取消退出（不累加错误计数），超时与网络故障归入 `stats.numIoExceptions`，401 鉴权归入 `stats.numAuthExceptions`，解析异常归入 `stats.numParseExceptions`，冲突计数归入 `stats.numConflictDetectedExceptions`；`SyncRequest` 合并 `categories: Set<SyncCategory>` 与 `triggerReason`。

### 13.7 桌面挂件扩容、路由与调度
- **5 个原生挂件**（保留 `Widget2x2Receiver`、`Widget4x2Receiver`）：
  - 新增 `TodoWidget2x2Receiver`（2×2 可拉伸）、`TodoWidget4x2Receiver`（4×2 可拉伸）、`FusionWidget4x2Receiver`（4×2，可拉伸至 `4×4` / `500dp×400dp`）。
- **投影与确定性排序（`:core/domain/`）**：
  - `WidgetTodoProjector`：过滤隐藏清单、剔除已完成/已取消，输出 `逾期 → 今日 → 未来到期 → 无日期`；子任务保留最多 2 级缩进（更深层级附提示符）；
  - `WidgetFusionProjector`：三段输出——① **逾期置顶区**（每条只出现一次，组头带逾期总数角标，支持滚动）→ ② **`[今日, 今日+6]` 混排区**（未结束日程与到期未完成待办，同日内全天置顶、其余按时刻升序）→ ③ **无日期置底区**。
- **渲染、稳定 ID 与 `getViewTypeCount()`**：
  - 新增 `TodoListService` / `FusionListService`，复用从 `AgendaRowIds` 抽出的通用稳定 ID 分配器（键加入 `ev:` / `td:` 前缀与槽位身份）；
  - `FusionListService` 统一使用单一兼容行布局或精确声明 `getViewTypeCount()`（覆盖分组头、日程行、待办行、占位/空行）。
- **点击路由与 `PendingIntent` 隔离（防串用）**：
  - 顶栏 `+` 按钮按 `(widgetId, mode)` 使用独立 `requestCode` 与 `data` URI，**禁止**复用固定 `REQ_ADD` + `FLAG_UPDATE_CURRENT`；
  - 融合挂件列表项使用类型化内部路由（`EVENT` → `WidgetEventDetailActivity`，`TODO` → `WidgetTodoDetailActivity`），校验实体类型与稳定身份；
  - `WidgetQuickCreateActivity` 的 `onNewIntent` 同步处理模式切换与独立草稿恢复（切换「日程 / 待办」时保留已输入标题，隔离各自默认集合）。
- **重绘调度边界**：
  - `WidgetReceivers` 与 `WidgetRerenderScheduler` 统一注册与故障隔离刷新 5 个挂件；即使桌面只放待办挂件也继续预约重绘；
  - 从**完整可见未截断数据集**计算 `min(下一条定时日程结束, 下一条待办跨入逾期, 次日 00:00)`；
  - 明确现行机制使用 `AlarmManager.setAndAllowWhileIdle(RTC, ...)`（非精确、非唤醒），休眠期间存在系统调度容差，回到前台/解锁/手动刷新立即兜底重绘。

### 13.8 首次引导、导航与设置页布局
- **首次引导**：`欢迎与账户连接` → `发现集合（日历 / 待办 / 通讯录）` → `同步类别矩阵`（日历无系统同步；通讯录双层开关；任务「同步到系统」置灰附原因）→ `按需申请通讯录权限`（仅勾选开启系统接管时触发）。
- **主界面导航**：`日历`（始终） / `待办`（开启任务服务器同步时） / `通讯录`（仅当「通讯录服务器同步=开 且 同步到系统=关」时显示）。
- **设置页**：新增「同步内容」卡片（含通讯录同源开关、账户与权限诊断、「打开系统账户设置」入口、冲突中心直达）；集合管理按「日历集合 / 待办清单 / 混合集合 / 通讯录集合」展示。

### 13.9 演进里程碑（调整后 S0–S6）

> 硬门禁：**每个里程碑 S0–S6** 都必须通过 `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 与 **`python3 scripts/verify_arch_guard.py`**；S1/S2/S3 必须附故障注入测试。

| 里程碑 | 交付内容 | 关键验收 |
|---|---|---|
| **S0：一致性基线、分层守卫与全量 Schema v7** | 同步更新 `scripts/verify_arch_guard.py` 默认顺序与 `scripts/arch-baseline.json` `layer_order`（登记 `core.vcard` < `core.domain`、`core.carddav`、`app.syncadapter`）；**一次性落库全部 v7 DDL**（含 `account_generation`、`todos`/`contacts` 可空 `uid` 与 `version`、恢复表、`todo_recurrence_ops`、`collection_resource_index`、`system_contact_links` + `contact_pending_system_ops`）及存量回填与 `ensureCurrentOnOpen`；改造 `SyncContracts.kt` 执行接口携带 `categories`；提取物理集合级拉取编排与 CAS 游标提交；`QuickCreateViewModel` 过滤收口；`AppSettings` 开关模型 | 全量门禁 + 架构守卫 + 新库/正式 v6/遗留开发 v6 三路径迁移与索引回填测试 + 混合集合不漏删/不跳过及同步期开关关→开 ABA 并发测试 |
| **S1：资源级恢复原语、CardDAV 与无损 vCard 3.0** | 抽取 `ResourcePutAttempt`/`TagPair`（仅指纹）/`RecreateBaseline`/`SharedPath`/`MoveSourceGuard`；`core/vcard/`、`core/carddav/`、`ContactRepository` 与授权证据矩阵实现 | `MockWebServer` 故障注入（丢响应、PUT 无 ETag、412 冲突、跨集合 MOVE、`multiget Depth:0`、按字节二分拆批与 `GET` 回退、长行/`TYPE=`/`X-ABLabel`/vCard 4.0 与缺 UID 隔离） |
| **S2：`VTODO` 引擎、重复推进与提醒编解码** | 拆出共享 VALARM 语法辅助并保护 `IcsEditor.removeComponents()`；`VTodoEditor`、时间模型（`DTSTART`/`DURATION`/`DUE` 统一有效截止提醒口径）、子任务（环检测/禁跨集合移动）；`VTodoRecurrenceAdvancer` + `todo_recurrence_ops` 冻结版本与互斥规则；升级 `AlarmIdCodec`/`FiredKeyCodec`/`ReminderPlanner`（**暂不产生待办 snooze，待 S4 放行**） | `COUNT` 递减/`COUNT=1`/`COUNT=0`/月末闰年 DST、并发归档与 `no-uid-conflict`、两步写入崩溃续跑与活跃互斥（含普通字段编辑改 generation、归档后主任务远端删/改期冲突）、412 手工改期不误吞、混合集合隔离、`a1.`/`ta1.` 混合编码测试 |
| **S3：通讯录 `ContactsContract` SyncAdapter 双向接管** | `CalWidgetAccountService`（`resValue` `@string/account_type`）、`ContactsSyncAdapterService`、`SystemContactsBridge`、`ContactThreeWayMerger`、`SyncToggleCoordinator`（7 项状态、`SyncStatusObserver`、按需权限、取消/超时 `SyncResult` 映射） | `emulator-5554` + 故障注入测试：条件 `applyBatch` 断言失败不覆盖已确认基线（含失败后用户撤销修改不得误推旧 Outbox）、`MIRROR_CREATE` 账户内 `SOURCE_ID` 不存在断言、删除成功按墓碑结算、`pending_system_ops` 崩溃核实、删号 vs 加号三方合并、账户移除/权限撤销不删远端、重绑递增代次对账（HyperOS 专项列待真机授权验收） |
| **S4：引导、设置、待办 UI、按需通讯录 UI 与提醒投递** | Onboarding 矩阵、设置页接管与冲突入口、待办视图（缩进/折叠/已完成/移动限制）、按需基础通讯录 UI、`ReminderDelivery`/`ReminderReceiver`/`ReminderScheduler` 全链投递改造并开放待办 snooze | 全量门禁 + 混合 snooze 跨重启、完成后旧通知失效、重复推进旧槽位失效、旧版本升级兼容、`emulator-5554` 冒烟 |
| **S5：待办 2×2/4×2 与融合 4×2 挂件** | `WidgetTodoProjector`、`WidgetFusionProjector`、**3 个新 Receiver + 2 个新 ListService**（精确 `getViewTypeCount()`）、稳定 ID 复用、独立 `PendingIntent`、类型化路由、`WidgetTodoDetailActivity`、`SWITCHABLE` 双草稿、`WidgetRerenderScheduler` 5 挂件扩展 | 全量门禁 + `emulator-5554` 实测五挂件并存、仅待办挂件重绘、混排/逾期置顶/无日期置底、模式切换不串草稿 |
| **S6：综合回归与文档收口** | 端到端回归、升级恢复测试、性能/体积检查、更新 `CHANGELOG.md` 与 `AGENTS.md` 现行说明（真机 HyperOS 通讯录专项清单单独列出） | 全量门禁 + `verify_arch_guard.py` 全绿 + 模拟器回归报告 |

## 14. 分类设置与独立待办清单

### 14.1 总体架构与数据流

沿用 §13 单账户、SQLite、DataStore、同进程同步和原生挂件。以下规则取代 §13.5、§13.8 中有关默认分类、设置布局的旧规则，其余不变。

1. 设置与引导读取同一份偏好。引导沿用现有同步矩阵，结束后「同步与冲突」独占开关与权限申请。分类页使用只读摘要及定位链接，避免接管时重复请求权限。底栏继续由 SuiteNavigationPolicy 决定，类别关闭或被接管时退出失效顶层路由，设置页不消失。
2. 设置页提交明确的集合操作 → 应用层获取账户快照 → SyncCoordinator.runExclusive → 复核身份、权限、同步类别和目标 → 创建时登记 DataStore 意图或删除时冻结 → DAV → 只读核验 → SQLite 短事务结算 → 解锁后通知界面、提醒和挂件，必要时请求首轮同步。网络等待不占数据库事务，锁内不等待 syncNow，避免重入死锁。
3. 账户保存、手动重新发现、常规发现与操作恢复共用按规范 href 合并的逻辑。普通同步先处理待决创建的只读核验，再发现和推拉。目标未决时跳过该集合的导入与推拉，其他集合照常同步，避免误用同名新资源。
4. 现有分类开关钩子、账户切换和管理写入统一通过同一排他通道，已持锁者调用内部方法。阻塞的集合操作显示「正在核对清单」，重复点击禁用。网络超时沿用现有客户端，批量核验分批、有界，取消协程保留意图并向上传播取消。

### 14.2 模块与职责

| 层 | 职责 | 设计理由 |
|---|---|---|
| core.model | TodoListPolicy、TodoCreationDefaults 与偏好枚举，输入为纯值 | 编辑器和两类挂件复用，不依赖 Android |
| core.caldav | 家目录探测、完整组件证据、集合请求、响应解析与 href 校验 | 原始 XML 和协议错误不进入界面 |
| core.storage | v8 迁移、冻结、事务保护、集合对账与清理 | 进程中断后仍可识别目标，避免只靠内存互斥 |
| core.sync | TodoListManager 编排与恢复，DefaultSyncEngine 调用持锁恢复方法 | 复用同步与账户切换串行化，集合操作不伪装为单任务待上传 |
| app.di、app.data.settings | 注入现有单例协调器、凭据和偏好，负责跨存储收尾 | 不另建账户、锁或凭据副本 |
| app.ui.settings、app.ui.contacts、app.ui.todos、app.widget | 分类偏好、确认、投影、预填与刷新 | 只传清单标识和中文结果，避免传递原始响应 |

### 14.3 SQLite Schema 演进与偏好（v7 → v8）

现有表无法表达地址簿显示覆盖、混合写入授权及响应丢失后的目标。仅增加下列四列。沿用 Schema.MIGRATIONS 与 ensureStructure，新增列用 addColumnIfMissing。旧数据回填仅在迁移事务执行一次，新装空库不回填。

```sql
ALTER TABLE addressbooks ADD COLUMN is_visible INTEGER NOT NULL DEFAULT 1;
ALTER TABLE addressbooks ADD COLUMN local_color TEXT;
ALTER TABLE calendars ADD COLUMN todo_compat TEXT NOT NULL DEFAULT 'OFF'
  CHECK(todo_compat IN ('OFF','LEGACY','ON'));
ALTER TABLE calendars ADD COLUMN remote_missing INTEGER NOT NULL DEFAULT 0;
UPDATE calendars SET todo_compat='LEGACY'
 WHERE declared_components IN ('UNKNOWN','VEVENT,VTODO')
   AND (todos_enabled=1 OR EXISTS
       (SELECT 1 FROM todos t WHERE t.calendar_id=calendars.id));
```

**组件证据映射**：发现层只解析目标成功属性的直接组件子项，去重后按下表同步扩展 RemoteCalendarComponents 与 Calendar.DeclaredComponents，使用同一 storageKey。现有 declared_components 为 TEXT，足以保存全部证据，不新增 todo_scope。除 BOTH 使用原键 VEVENT,VTODO 外，键与枚举名一致。

| scope | 条件 | 枚举 |
|---|---|---|
| ONLY | 恰为 VTODO | VTODO_ONLY |
| MIXED | VTODO 与 VEVENT 同在，可含其他组件 / VTODO 与其他组件同在但无 VEVENT | BOTH / VTODO_MIXED |
| ABSENT | 属性明确缺失，协议允许全部 | ABSENT |
| OTHER | 无 VTODO，有 VEVENT / 两者皆无但有其他组件 | VEVENT / OTHER |
| UNCHECKED | 未核实、权限错误、空或损坏声明 / 旧版仅识别出 VTODO | UNKNOWN / VTODO |

旧 VTODO 可能夹带其他组件，仅保留原任务同步、查看与离线编辑，待复核后再开放新建和管理。旧 UNKNOWN、BOTH 已启用或有数据时回填 LEGACY，复核为 MIXED/ABSENT 后沿用，旧 VTODO 复核为混合且原已启用亦转 LEGACY。未知证据不授予新权限，失败不覆盖可靠声明，管理写入必须现场复核。日程自动启用仅限 VEVENT、BOTH、ABSENT，旧未核实行保留既有日程通道。

- **待决创建**：DataStore 原子登记 → 创建 → 回读确认 → 注册落库 → 比对原意图后清空。启动与下一次同步仅只读核验，未决时禁止另起路径。同一账户、家目录、原路径确认不存在后仅用户可主动重试，复用原 href。切换身份前必须解决或明确清除旧意图，先清再换，禁止跨账户重放。不得记录凭据、原始响应或完整请求。
- 地址簿重新发现只更新远端属性，保留覆盖色和显隐。清单继续使用 calendars.is_visible、is_local_readonly、local_color、remote_readonly、sort_order，颜色恢复写 NULL，避免跨客户端改色。
- DataStore 继续使用 SettingsRepository.update 原子变换，未知枚举回落默认。字段按下表新增，存储键采用对应蛇形小写。默认 ID 仅针对当前账户，清除或更换身份清空，刷新同一账户保留。

| AppSettings 字段 | 默认值及选项 | 作用范围与理由 |
|---|---|---|
| defaultTodoCalendarId | null 自动，或清单本地 ID | 与 defaultCalendarId 隔离，重命名不改变 ID |
| todoDefaultDue | NONE、TODAY、TOMORROW，默认 NONE | 复用快捷创建日期，按设备时区草稿创建日计算 |
| todoDefaultReminder | NONE、AT_DUE，默认 NONE | 复用准时提醒，全天映射 AllDayAt(0,09:00)，精确截止 BeforeDue(0)，不改变既有提醒 |
| todoDefaultPriority | NONE、HIGH、MEDIUM、LOW，默认 NONE | 映射现有 0、1、5、9，旧任务保留原始优先级 |
| todoCompletedExpanded | false | 仅设置页面首次展开态，用户临时折叠不回写 |
| todoSort | DUE、PRIORITY，默认 DUE | 仅应用内同组同级排序，优先级模式按有效优先级、截止、创建序、ID 排列 |
| contactNameOrder | FN、FAMILY_FIRST、GIVEN_FIRST，默认 FN | 联系人列表与查看卡标题，保留原始 FN/N |
| contactSort | DISPLAY、FAMILY、GIVEN，默认 DISPLAY | 保持原有显示名排序，指定字段缺失回落显示名，最后按 ID 稳定排序 |
| pendingTodoListCreate | null 或 href、name、createdAtMs | 单账户最多一个，规范同源相对路径、规范名称与登记时间（毫秒） |

### 14.4 CalDAV 协议与错误处理

**协议依据**：[RFC 4791 §5.2.3](https://datatracker.ietf.org/doc/html/rfc4791#section-5.2.3) 规定组件集合是受保护属性，创建时初始化，不能事后用 PROPPATCH 修改。[RFC 4791 §5.3.1](https://datatracker.ietf.org/doc/html/rfc4791#section-5.3.1) 定义 MKCALENDAR，[RFC 5689 §3](https://datatracker.ietf.org/doc/html/rfc5689#section-3) 定义扩展 MKCOL。[RFC 4918 §9.2](https://datatracker.ietf.org/doc/html/rfc4918#section-9.2) 和 [§9.6.1](https://datatracker.ietf.org/doc/html/rfc4918#section-9.6.1) 分别约束属性更新、集合递归删除。普通 MKCOL 再补属性可能留下普通目录，故不采用。

**客户端**：新增窄接口，由 OkHttpCalDavClient 同时实现，保留现有 CalDavClient 与测试替身。集合写专用请求禁用重定向及透明重试，保持既有认证、TLS、代理与 XML 安全策略。集合删除单列方法以免放宽单资源 DELETE 的规则。

```kotlin
interface CalendarCollectionClient : CalDavClient {
    suspend fun mkcalendar(url: String, body: String): DavResponse
    suspend fun mkcol(url: String, body: String): DavResponse
    suspend fun proppatch(url: String, body: String, ifMatchEtag: String? = null): DavResponse
    suspend fun deleteCollection(url: String, ifMatchEtag: String? = null): DavResponse
}
```

1. **定位**。沿用同源 principal → calendar-home-set，重新验证账户对应的家目录。有效家目录 Depth 1 完整返回且无日历时允许保存账户，显示「已连接，尚无清单」。无有效家目录、仅单集合回退、跨源、权限错误或不完整响应不能推断可创建位置。多个目录无法确定时停用创建并提示。OPTIONS 家目录读取 DAV 的 calendar-access、extended-mkcol 及 Allow，权限若明确禁止 bind 则阻止创建。能力头缺失可尝试标准方法，principal 只用于定位。
2. **目标**。名称去首尾空白，1–64 个 Unicode 码点，拒绝控制符与非法 XML 字符，转义 XML 文本。重名提示，不按名称去重。新段固定为 todo- 加随机 UUID 小写无连字符（37 个 ASCII 字符），末尾斜杠。用 HttpUrl 追加单段，拒绝用户信息、查询、片段、点段、编码分隔符、跨源及非家目录直接子项。已有目标沿用原规范 href，不从显示名拼路径。写前持久化待决创建意图，创建带 If-None-Match: *。
3. **创建**。优先 MKCALENDAR。仅在明确不支持（405、501 或明确方法能力限制）、核实该 href 尚不存在且宣告 extended-mkcol 时改用带 XML 的 MKCOL，同一 href 一次。405 可能表示已存在，先查再决定。若明确只支持扩展方法可直接使用。两种请求使用 application/xml 与 UTF-8，示例如下。

```xml
<c:mkcalendar xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:d="DAV:">
  <d:set><d:prop><d:displayname>待办</d:displayname>
    <c:supported-calendar-component-set><c:comp name="VTODO"/></c:supported-calendar-component-set>
  </d:prop></d:set>
</c:mkcalendar>
<d:mkcol xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
  <d:set><d:prop><d:resourcetype><d:collection/><c:calendar/></d:resourcetype>
    <d:displayname>待办</d:displayname>
    <c:supported-calendar-component-set><c:comp name="VTODO"/></c:supported-calendar-component-set>
  </d:prop></d:set>
</d:mkcol>
```

两段分别发送。201 后仍做 Depth 0 PROPFIND，显式请求 resourcetype、displayname、组件、权限、getetag、同步能力，按命名空间与成功 propstat 解析。确认同一 href、日历类型和 ONLY 才注册。服务器忽略限制时提示「服务器未确认这是独立待办清单，请重新发现」，不自动删集合或降级使用混合。名称不一致显示服务器实际名称并提示核对。响应丢失、202、412、5xx 先核实同一路径和父目录，仅同名、可写的独立待办清单可自动登记。名称缺失或证据不全时保持待决。确认目标为异名可写独立清单、其他已知类型的日历或普通 DAV 集合时提示位置被占用。用户确认「放弃此次创建」后，重新只读核验账户、路径和占用状态，匹配时仅清除本地意图，保留服务器集合。确认无目标后由用户选择「重试创建」复用原路径，绝不自动生成第二个路径。
4. **注册**。按 remote_url 唯一键查询后更新或插入，不用 REPLACE。新行 declaredComponents=VTODO_ONLY，todosEnabled=true，eventsEnabled=false，两 initialized=false，ctag、syncToken 均空，能力与权限按回读，显隐开、本地只读关，未知权限按不可写。已存在行保留 ID、本地覆盖和有效游标。事务结算后请求待办首拉，界面只确认「清单已创建」，首拉失败由同步诊断展示，不重复创建。
5. **改名**。仅独立、可写且已确认的目标。先读远端，原名变化时提示「名称已在其他设备更改，请确认后重试」。有强集合 ETag 时带 If-Match。PROPPATCH 仅提交 DAV:propertyupdate/set/prop/displayname，207 须目标 href 的 displayname 状态成功且无失败依赖，再回读确认，不能只看 HTTP 成功。无强 ETag 时存在并发覆盖窗口，读后不符提示冲突。只更新 displayName，保留 href、ID、默认和本地色，不写 calendar-color。正常重新发现回写外部改名。

| 情况 | 中文提示与动作 |
|---|---|
| 发送前离线 | 「网络未连接，请联网后重试」，不排队执行破坏操作 |
| 超时、响应丢失、202、结果不明 | 「操作结果尚未确认，请核对清单」，只读核验，保留创建意图或删除冻结，改名重新回读 |
| 401、403、507 | 「账户验证失败，请检查账户」「没有管理此清单的权限」「服务器空间不足」，不换方法强试 |
| 405 或 501 且无安全回退 | 「服务器不支持新建独立待办清单，请在服务器创建后重新发现」 |
| 409、412、423 | 「清单位置已变化，请重新发现」「清单已更改，请核对后重试」「清单正被占用，请稍后重试」 |
| 异源、证书错误、异常 XML | 「无法安全验证服务器，请检查账户」，不透传响应、凭据或地址 |

### 14.5 空清单删除与结果不明冻结

| 阶段 | 规则 |
|---|---|
| 资格 | 只允许已初始化、可见可写、明确 ONLY 的独立清单，待办服务器同步已开。禁止删除指定默认、自动选择当前生效的默认、最后一个独立清单或删除后无可见可写独立清单的目标。提示「请先新建其他清单并设为默认」。混合、未知、缺失、只读、异常、未决状态全部阻止，防止递归删除其他类型。 |
| 判空 | 同步后完整读取 Depth 1，唯一自身响应须再次确认路径、名称、可写权限和仅 VTODO 的日历类型，其余任何成员均阻止删除，部分响应、异常类型或计数不明也阻止。统计本地全部 todos（含已完成、取消、归档），非空提示「清单内仍有 N 项任务，清空后才能删除」。本地有任务用本地总数，否则用已确认远端任务数，未知成员提示先同步核对。 |
| 依赖 | 同一事务检查冲突、待上传（含移入移出和尝试记录）、重复操作（含主任务、归档与原集合）、事件及异常索引，任一存在即阻止。 |
| 确认 | 删除入口后再弹窗「永久删除空清单『购物』？服务器和其他设备上的清单也会删除，无法撤销。」默认取消。确认绑定账户世代、ID、路径、名称与权限，变化失效。不持锁等待用户。 |
| 发送 | 确认后重新取锁，重查资格、默认、依赖与远端空状态。发包前短事务复检并置 remote_missing=1 作写屏障。DELETE 仅发一次，省略 Depth，强 ETag 可用时带 If-Match。告知用户避免同时在其他设备添加任务，集合 ETag 无法保证最后判空至删除之间成员不变。 |
| 判定 | 仅 204/200 后目标 Depth 0 PROPFIND 404 且同账户家目录完整列表缺席才允许清理。明确拒绝且确认未执行可撤销本次屏障。超时、断线、202、5xx、207、核验不全或取消时只读核验，保留 remote_missing=1 和本地数据，提示「请核对清单」。绝不自动重发 DELETE，普通发现和后续同步均不得解冻或按缺席删库。异步删除仍可能在服务器执行，同名同路径重新出现不足以证明删除已取消。 |
| 清理 | 短事务复核身份、冻结位、空状态及依赖，清理仅归属该集合的资源索引、无引用路径记录和 calendars 行（含游标），禁止级联丢任务。失败回滚并保持冻结。解锁后刷新列表、提醒与五个挂件。 |

**写保护**：冻结行退出候选、提醒、挂件及同步推拉。所有本地写在事务内检查源与目标的账户、用途、显隐、只读与冻结，涵盖编辑器、快捷创建、完成、删除、移动、子任务、冲突处理与重复推进。同步发送及恢复也复查冻结、通道与远端权限；隐藏不停止正常同步。禁止旧快照覆盖保护位。

### 14.6 设置、候选与挂件

| 入口 | 页面内容与行为 |
|---|---|
| 账户与同步 → 账户 / 同步与冲突 | 原账户与重置流程。同步页保留日历、通讯录、待办服务器同步及「同步到系统通讯录」，「立即同步」置于状态卡片，重置、时间、待上传明细和日程与待办不写入系统的说明收在「同步详情」。保留七项诊断、系统跳转、各类冲突与解决弹层。增加可选定位参数「待办同步」「通讯录同步」「通讯录诊断」「通讯录冲突」。 |
| 分类设置 → 日程 → 日历管理 | 日程页沿用 settings/defaults，提供同步设置、新建默认值和默认提醒。日历管理保留原路由，显示日程集合、混合与未声明集合，隐藏纯待办与地址簿。混合只在这里改颜色、显隐和只读，待办侧跳转到对应行，注明影响日程。 |
| 分类设置 → 待办 | 新路由 settings/todos，下钻 settings/todos/lists。状态摘要与「前往同步设置」，「清单管理」「默认清单」「默认截止日期」「默认提醒」「默认优先级」「已完成默认展开」「排序方式」。只读说明「完成重复待办会归档本次并推进到下一期，到达末次后结束」「通知可延后十分钟」「完成父任务不会完成子任务，应用最多缩进三级，挂件最多两级」。这些是既有跨端约定，故不加开关。 |
| 清单管理 | 顶栏「新建清单」「重新发现」。独立行显示颜色、名称、默认标记、显隐、只读，更多菜单含重命名、设为默认、仅删除空清单。不可用的删除操作附具体原因，同步后仍须复核。新建对话框预填「待办」，允许修改，标注「将在服务器创建独立清单」。首个可用清单自动成为有效目标，保留自动选择。兼容区显示逐项「用于待办」，只修改待办用途。 |
| 待办页空状态 | 不自动创建，仅提供「前往清单管理」「前往同步设置」。 |
| 分类设置 → 通讯录 | 新路由 settings/contacts。状态摘要与「前往同步设置」，地址簿行显示色点、完整名称与状态，展开后可调整显示、只读和颜色。提供「重新发现地址簿」（调用 CardDAV），姓名、排序、打开系统联系人、系统账户设置、同步诊断、冲突中心。不新增远端地址簿写入。系统接管时保留只读保护和诊断，应用显示选项置灰并解释，系统入口不可用时给出提示。 |
| 体验与偏好 | 「视图与外观」「提醒延迟优化」保留原有入口。 |

- **分类设置**：日程、待办共用管理与同步入口、当前值单选行和显示设置，选择后即时生效。日历与清单均可展开显示、只读和颜色。
- **桌面挂件**：日程、待办、融合及无账户布局复用 `widget_agenda_header`，矢量加号居中。待办方框与日程圆点区分类型，保留整行查看和原快捷创建入口。
- **兼容开关**：新账号 ONLY 跟随全局待办类别，MIXED 与 ABSENT 初始 OFF，OTHER 禁止。ON 才允许新建，LEGACY 允许原任务继续同步、编辑但不接收新任务。关闭前阻止未决修改，提示隐藏任务并取消提醒，保留本地数据与日程通道。开启时复用 updateChannelFlags 的修订号和初始化语义，清单兼容授权单独持久化。全局关闭只暂停，重新开启恢复授权。自动分类、同步发现、引导及设置钩子使用同一策略，单次同步请求范围不可改变持久授权。保留 revision>0 的显式分类，兼容授权只控制待办，不能把事件自动分类永久锁死。旧集合声明变化重新判定权限，不能把已有日程或混合数据直接升级成可删独立清单。
- **选择顺序**：待办同步已开，过滤当前账户、可见、非本地及远端只读、待办通道启用、未冻结、用途允许的行。指定有效默认 → 独立按 sortOrder、ID → 显式 ON 的兼容集合按同序。兼容默认须主动选择。失效提示「原默认清单不可用，已改用『工作』」，隐藏或暂时只读保留指定值，确认永久删除才清空。无候选禁用保存并给出「前往清单管理」或「前往同步设置」。子任务固定父清单，保存时重查，用户已选目标失效要求重选，不静默换清单。
- **草稿**：全屏、待办挂件和融合挂件使用同一份预填。首次进入待办模式只初始化一次，跨午夜保留已显示日期，切换模式、重组、恢复草稿不重置。提醒无截止时不生效，有截止时按预设或用户覆盖生成，快捷浮窗显示可取消的提醒摘要。原有无损编辑与重复规则不变。WidgetTodoProjector、WidgetFusionProjector 保持固定顺序，隐藏和缺失在加载层过滤，桌面仍汇总全部可见清单。
- **联系人**：从已解析 vCard N 取姓和名，缺项回退 FN、现有电话/邮箱、无名占位。列表和查看卡共用，搜索兼顾原文与显示值。隐藏地址簿排除应用内列表、搜索与新建候选，仍显示在管理和冲突中心。配色仅用于地址簿标识。不得用显示过滤结果驱动 CardDAV 或系统镜像，避免误删。同步未开时只允许编辑偏好与缓存展示属性，无需请求联系人权限。

### 14.7 第一期里程碑与验收映射

| 阶段 | 交付 | 验收 |
|---|---|---|
| T0 | 模型、协议、v8 | 迁移无损，纯待办证据与能力探测可测试 |
| T1 | 共享发现、管理与恢复 | 响应丢失无重复，混合集合不误写，非空禁删、双核验与不明冻结 |
| T2 | 分类设置、联系人、编辑器、挂件 | 两入口常驻、同一默认值、接管与显隐不影响远端 |
| T3 | 文档、架构与集成回归 | 完整门禁及模拟器专项通过，真机另依项目授权 |

### 14.8 第二期的空清单删除恢复（v8 → v9）

`todo_list_ops` 先覆盖空清单删除。创建仍由 DataStore 保存待决意图。迁移只建表，不为 v8 已冻结的清单推断操作结果。

| 阶段 | 写入时机 | 中断后处理 |
|---|---|---|
| VERIFY | 在发送 DELETE 前，与冻结清单同事务登记账户、世代、清单 ID、路径和确认名称。 | 未持久化成功响应时继续冻结。即使随后发现目标缺席，也不能推断删除成功。只允许本次明确拒绝且复核原身份后撤销屏障。 |
| CLEANUP | 仅收到 200 或 204 后立即保存，再执行 §14.5 的双核验。 | 启动或待办同步时重新只读核验。目标返回 404 且完整家目录中缺席后，同事务复核操作阶段、身份、冻结、权限、空状态与依赖，清理清单及操作记录。 |

仅重建系统通讯录镜像时，账户世代递增与原世代 CLEANUP 记录迁移在同一事务中完成。真正切换 CalDAV 身份时禁止继承旧操作。

恢复沿用同步协调器的排他锁，网络请求在数据库事务外执行。核验不完整时保留记录，绝不补发 DELETE。成功后沿用清单变更通知刷新界面、提醒和挂件。清理事务回滚时保留恢复记录，成功提交后的重复执行无操作。

#### 手动核对和界面刷新

清单页使用当前账户世代、ID、路径、名称和只读状态创建快照。核对时在同步排他锁内重读清单及同步偏好，确认仍冻结后只读验证家目录、目标归属和状态。只有匹配 CLEANUP 和双重缺席证据才能走同一清理事务。VERIFY 或旧版冻结即使确认缺席也保留数据。服务器列表与目标结果不一致时提示稍后再核对。

设置首页订阅偏好、同步诊断、同步状态和清单变更。协调器在锁外按批次递增清单变更序号，覆盖启动恢复等没有改变同步状态的操作。无订阅时停止读取。

#### 调试日志

通过 Debug 源集的 `OperationTrace` 记录固定枚举、数量和毫秒耗时。清单操作耗时包含等待协调器的时间。同步耗时来自 `SyncReport`，每轮最多显示五项问题代码。正式版源集直接返回原管理器，不生成消息。仅记录实际提交的同步报告，准备阶段跳过的请求没有报告。`noResult` 表示恢复接口没有返回创建结果，不能据此判断删除是否完成。

在指定模拟器上查看：

```sh
adb -s emulator-5554 logcat -s CalWidgetLists:D CalWidgetSync:D
```

### 14.9 第二期的创建、改名和外部移除（v9 → v10）

迁移为 `todo_list_ops` 增加操作类型、期望名称和创建时间，已有记录按 DELETE 处理。仅重建系统通讯录镜像时，未决 CREATE、RENAME 与已确认的 DELETE CLEANUP 迁往新世代。旧 DELETE VERIFY 不获取清理权限。

- **创建**先用 DataStore 比较并交换待决意图，再将相同的路径、名称、时间与世代写入 SQLite。两步完成前禁止发包。仅有 DataStore 的旧意图可补登记。同世代 SQLite 记录存在时以它为准，镜像缺失或损坏时只修复镜像并终止本次操作。结算先删除精确匹配的日志，再清镜像。中断后仍可按原路径只读核对。只有用户主动重试且重新验证缺席时才允许重发。
- **改名**在 PROPPATCH 前以清单 ID 登记原名和期望名，结果不明时只读核对。回读到期望名且本地身份、世代和原名仍一致时更新。旧名或第三名称保留记录，避免异步操作未落地时再次改名。用户可以选择「核对并结束」，重新取证后结束本机记录，不向服务器发起第二次写入。
- **外部移除**仅检查当前账户已启用且完成首拉的独立清单。同步推送前核实完整家目录，只有直属目标未列出且同路径读取返回 404 或 410 时，才同时设置 `external_missing` 和 `remote_missing`。保留本地任务，独立于本机删除的冻结协议。用户手动核对仍缺席时显示任务数并请求确认。确认后再次联网取证，在事务中核对任务数、清单快照、账户世代、脏数据与关联操作，仅移除安全的本地副本。
- **重新出现**只在用户核对时尝试恢复。家目录、目标和 Depth 1 自身必须一致，名称、独立 VTODO 类型与可写权限均需核实。所有直属成员均须是可识别的任务资源，且路径和强 ETag 与本地任务、资源索引逐项相符。任何不明证据都保持冻结。通过后清空同步游标并请求首拉。
- **资源写入**对通用 PUT 和资源 DELETE 的每次网络请求使用集合写入的单发保护，禁止传输层隐式重试。保留同路径 307/308 的显式重定向兼容，因此一次资源操作仍可能发生多次网络发送。集合写请求继续禁止跟随重定向。

## 15. 待办快捷创建与正文清单

应用和挂件共用待办快捷创建表单。新草稿沿用 §14.6 的集合选择和默认值。正文与标题分别保存，融合挂件切换模式只共享标题。快捷创建和完整编辑复用 `TodoBodyEditor`。

一个待办只用一个 `VTODO`，正文使用 `DESCRIPTION`。不新增表、私有属性或子任务记录。编辑模式属于界面状态。读取时由 `TodoChecklist` 判断正文是否至少有一项且所有非空行均以 `- [ ] `、`- [x] ` 或 `- [X] ` 开头，允许前导空格或制表符。混合正文按文本显示，只有用户主动转换时才将普通行变成未勾选项。其他客户端可直接编辑 Markdown 原文。

列表和挂件从正文计算进度，不写入 `PERCENT-COMPLETE`。详情勾选时校验写权限及当前正文，避免用旧行号修改已变化的清单。只翻转目标标记，沿用待办修订和同步冲突处理。整条待办的完成操作独立执行。重复推进先保留当期归档，再重置下一期主任务正文中的勾选标记。没有下一期时保留原文。

## 16. 待办同步一致性（1.4.0 设计，需求 §9.4.2）

### 16.1 统一成员身份

`TodoRepository` 按字面 href 写入，`TodoSyncEngine.reconcileMissing` 却按规范键判断存在，导致 `a@b.ics` 和 `a%40b.ics` 各插一行且都被保留。正常写入、隔离、删除、缺失对账、类型索引和在途匹配共用以下规则。

1. 按账户和物理集合分组。用 `HrefNormalizer` 相对响应落地地址解析，校验同源及集合内直接成员，保留编码路径。复用 `EventRepository.canonicalPathForCompare` 逐段生成比较键。禁止整路径解码、跨段合并或按标题、UID 全局去重。
2. `DefaultSyncEngine.finishReport` 汇总所有页并补读缺正文成员，先判定共存再过滤在途路径。两种字面写法各有存活正文时，持久化共享键。合并使用 `sync_shared_paths` 与 `todo_shared_paths` 的证据，已知共享键始终按字面区分。孤立标签、404 和本地重复行不证明共存。
3. 优先字面匹配。非共享键仅在候选唯一且身份相符时复用原行。增量遇多候选、异 UID 或组件冲突时保留现场并转全量核对。保留 `uniq_todos_cal_href`，允许真实共存。比较键只用于查找，写请求、尝试、基线及强 ETag 配对始终绑定字面路径。换拼写时只用新路径同次响应的正文与标签重新配对。

### 16.2 推送、回拉与历史修复

- **升级入口**。建议 `Schema` v10 → v11 只把已启用待办的 `todos_initialized` 置 0，复用全量触发器绕过未变的 ctag。迁移不删行、不清其他通道数据。停用清单重开时按 §13.5 补拉，冻结及未决清单仍遵守 §14。当前 `sync()` 在发现前调用 `pushPending`，须在推送前筛出目标被其他行占用、疑似重复或空修改的操作。只暂缓其写请求，保留只读核验并强制相关清单全量。核实后解除占位并调度原操作，确认分叉则转冲突，读取失败才退避。
- **在途保护**。`ownedHrefs` 目前只读日程。另从 `TodoOutboxRepository.listAll()`（含退避）及活跃重复日志建立按集合、路径、行 ID、世代和角色区分的映射。覆盖 CREATE 预定目标、UPDATE 绑定、DELETE 墓碑、MOVE 旧集合源和新集合预定或已确认目标、主任务及归档。MOVE 行已换清单时旧 href 仍属源集合。推送后重读映射。命中的回拉交原操作核验，禁止另插 CLEAN、据缺席清除待提交行或把旧源恢复成另一条待办。真实分叉保存远端快照，源端删除不解释成目标删除。释放被跳过的路径时同事务安排重读，拉取中发生变化也在游标 CAS 时复查。
- **结算**。沿用 §13.3 证据矩阵。202、超时和 5xx 保留未知尝试，按原字面路径 GET 核对同世代提交，不能凭 REPORT、相同 UID 或被拒的 412 认领。MOVE 先持久化目标确认，重试仅清理源，删源前复核目标仍匹配且源有独立强标签配对，条件删除。目标失踪、被替换或授权不足时保留源。按世代和行版本结算，在途新编辑保留为后续 UPDATE。
- **原样保存**。`TodoEditorViewModel.performSave` 通过账户、权限、清单及旧稿校验后，比较可持久化字段与原始表单。未变则成功退出，不调用 `VTodoEditor.update` 或分发变更。仓储在记录基线和入队前复核，空保存不递增版本、不重写修订字段、不改变原队列。移动、完成、勾选、提醒及重复规则变化属于有效修改。

完整枚举时保留过滤在途路径前的观测，不能把受保护的路径直接算作远端存活。先识别空修改，再处理重复和缺失。在 `TodoRepository` 内按组用同一 `SqlTx` 重读候选、占位、版本、世代及关联记录后处理。网络读取在事务外。证据变化则回滚该组并安排复查。修复本身只改本地，禁止为去重发 PUT 或 DELETE。

| 已核实的状态 | 本地处理 |
|---|---|
| 非共享键只有一个远端成员，多条同 UID、无待处理操作的正常 CLEAN 行 | 优先保留字面命中行，否则按创建时间、ID 取首行。按远端原文刷新，移除冗余行及旧索引。远端完全缺席时按正常缺失规则清理。 |
| 唯一在途行与历史 CLEAN 回拉副本重叠 | 保留在途 ID。仅当原操作已核实归属、副本与同一成员完整表示一致且无独立依赖时，在 `settlePushSuccess` 绑定目标或记录 MOVE 目标确认的同一事务内清理占位。未确认写入只核对，不抢占。多条脏行、来源不明、隔离或活跃重复关联不得批量合并。 |
| 旧 UPDATE 或其远端删除冲突，本地和唯一已确认原始基线仅修订字段不同 | 仅限同清单、同字面绑定、同 UID、无其他意图或未决写入。比较完整 VCALENDAR，除传输行尾、折行外，仅忽略目标 VTODO 的 `DTSTAMP`、`LAST-MODIFIED`、`SEQUENCE`。撤销空更新及其伪冲突，远端仍在则采用现版，确认缺席则移除本地副本。 |
| 确有修改或缺乏上述证明 | 保留本地正文和恢复证据。绑定成员确认删除时进入删除冲突，允许重新上传或接受删除。无绑定新建、移动、墓碑、重复推进和用户明确覆盖意图各走原流程。不得用宽松的 `VTodoSemantic.equal` 判定可丢弃。 |

清理前核对 `todo_recurrence_ops` 两端引用及提醒身份。对同一任务仍有效的稍后提醒和已触发记录按保留 ID 重编码去重，撤销失效提醒。同步更新类型索引并清理失效配对，禁止跨路径搬用授权。提交后刷新应用、挂件和提醒。诊断仅记录分类与计数，沿用 §14.8 脱敏规则。

### 16.3 删除、回退与游标

- 从 `pullViaSyncCollection` 传递整轮拉取模式，空 token 起步或失效后重拉的所有分页均属全量。先汇总存活成员再判删除，同一身份的历史 404/410 不得盖过现存正文。只有成员级删除有效，属性失败、补读失败、集合自身错误及截断均不证明缺席。
- `removeRemoteDeleted` 先核对两类行、索引和在途路径，命中待办即使没有索引也算已识别。仅处理本次参与通道，保留跳过通道的索引。独立待办集合的未知墓碑幂等忽略。混合集合未知增量删除经 `markNeedsFullReconcileIfMatches` 一次性标记启用通道全量复查。完整全量按存活集合对账，未知历史墓碑不再清游标。歧义或不完整时保留数据和待复查状态。
- 405/501 或已知不支持同步令牌时，按本轮启用且请求的类型分别发 `calendar-query`。VEVENT 保留原时间窗，VTODO 无时间、状态过滤。先汇总所需结果再按组件分别维护已见集合，混合正文继续只读隔离。日程窗口不得清扫待办，待办查询不得清扫日程。没有完整待办结果不得标为待办已初始化。
- 分页、补读和适用查询全部成功才允许缺失清扫。清扫事务复核账户、冻结状态和通道快照。沿用 `commitPullCursorCas` 校验原 token、ctag、启用和初始化位及 `channel_revision`，全部启用通道均参与并成功才推进共享游标。单类别同步只初始化实际完成的通道。回退不合成 token。按 `RemoteTodoOutcome` 汇总真实变更和冲突，禁止把失败报为同步完成。

### 16.4 验收

使用真实 SQLite 与 MockWebServer 合成夹具，检查数据库、请求序列和第二轮重放结果。

| 测试入口 | 必验场景 |
|---|---|
| `TodoStorageTest`、迁移测试 | v10 未变 ctag 升级、离线重启、两种拼写交替及跨页共存、编码斜杠、跨清单同 UID、重复 CLEAN 与脏行并存、唯一键占位、提醒及归档引用。修复重跑无新增行、无远端写入。 |
| `TodoEditorViewModelTest`、`TodoStorageTest` | 原样保存、改后还原、旧稿、旧空修改删除冲突。正文勾选、完成时间、VALARM、未知属性及缺基线均不得误清。 |
| `TodoSyncEngineTest` | CREATE 响应丢失后回拉、MOVE 两端回拉与重启、目标被替换、退避中再编辑、重复推进与冻结。断言不重复插入、不误删源、不丢新稿。 |
| `DefaultSyncEngineTest`、`TodoSyncEngineTest` | 无索引已知删除、未知增量 → 全量重复历史 404 → 正常增量、分页失败、属性 404、405/501 双查询含无截止和归档、单通道及通道开关 ABA。断言无漏删、无误删、游标可恢复。 |
