# CalWidget

[![Release](https://img.shields.io/github/v/release/mfreceiver/calwidget?display_name=tag&sort=semver)](https://github.com/mfreceiver/calwidget/releases)

面向小米 HyperOS 4（Android 14+）的个人自用 CalDAV 日历与桌面挂件应用（`cn.vectory.calwidget`）。

- **同步对端**：直连自建 Radicale（单账户、多日历），本地 SQLite 优先缓存 + 双向同步。
- **核心能力**：月 / 周 / 列表三视图（全屏紧凑色块网格与纯事件清单，顶栏按钮循环切换，相邻页预加载，含可隐藏农历）、逐日历显隐 / 本地只读 / 本地配色、快捷创建弹窗（内置数字键盘依次输入起止时间，结束时间按默认时长自动预填）与完整创建/编辑模式、2×2 / 4×2 桌面挂件（原生 AppWidget，7 天内全部展示、挂件内滚动）、本地链式 `AlarmManager` 日程提醒。
- **工程定位**：独立个人项目，参考 `dshdroid` 对齐 Android/Gradle/测试环境与工具链，参考 `miwidget` 走原生 Android AppWidget（`RemoteViews` + `RemoteViewsService`）+ 透明 Dialog Activity 路线，并针对 `caldesk` 在创建/编辑/写同步中暴露的问题进行了同步协议与序列化层重构。

## 下载与安装

- 已发布版本见 [GitHub Releases](https://github.com/mfreceiver/calwidget/releases)：每个版本只附带一个 `CalWidget-<X.Y.Z>.apk`（`arm64-v8a`，release 签名），变更说明见对应 release 与 [CHANGELOG.md](CHANGELOG.md)。
- 安装前校验：本地 `sha256sum CalWidget-<X.Y.Z>.apk` 的结果应与 release 资产的 sha256 摘要一致；签名证书 SHA256 钉定值见 [docs/RELEASE.md](docs/RELEASE.md)。
- 要求 Android 14+（目标平台小米 HyperOS 4）；需自行准备 CalDAV 服务（按 Radicale 适配），CalDAV 账号密码只保存在设备 Keystore 中。

## 构建与验证

```bash
./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

- 需要 JDK 21（`jvmToolchain(21)`）与 Android SDK（`local.properties` 的 `sdk.dir` 或 `ANDROID_HOME`）；`local.properties` 不入库。
- release 构建必须提供 release 签名凭据，缺失即 fail-loud（见 [AGENTS.md](AGENTS.md)）；发版只走 `scripts/release_build.sh`（见 [docs/RELEASE.md](docs/RELEASE.md)）。

## 许可证

[MIT](LICENSE) © 2026 mfreceiver

## 文档索引

| 文档 | 说明 |
| --- | --- |
| [AGENTS.md](AGENTS.md) | 项目级工程纪律、环境对齐与设备安全硬约束 |
| [docs/REQUIREMENTS.md](docs/REQUIREMENTS.md) | 完整产品需求规格说明（PRD），产品需求事实源 |
| [docs/DESIGN.md](docs/DESIGN.md) | 系统设计基线：`caldesk` 写同步重构方案、数据模型、里程碑计划与 §12 核心不变量 ↔ 测试映射索引 |
| [docs/ARCHITECTURE-0.7.md](docs/ARCHITECTURE-0.7.md) | 0.7.0 现行实现基线：实例身份（`OccurrenceId` / `OccurrenceIdCodec`）、重复展开与预算、资源级时区、v2 存储与写事务 / Outbox 顺序、提醒身份与 Snooze（§F 固定套件 F1–F9） |
| [docs/DESIGN-0.7.2.md](docs/DESIGN-0.7.2.md) | 0.7.2 设计与验收：日历颜色来源（`CalendarColor`）、挂件日期 / 时间两栏（`AgendaRowDisplay`）、年视图日期选择器（`YearPicker`）及文件归属 |
| [docs/TODO.md](docs/TODO.md) | 短期待办（完成即删，不保留流水账） |
| [docs/HANDOFF.md](docs/HANDOFF.md) | 新会话接力执行提示词 |
| [docs/RELEASE.md](docs/RELEASE.md) | 发版流程（`scripts/release_build.sh` 唯一入口、阻断清单、版本历史基线） |
| [CHANGELOG.md](CHANGELOG.md) | 变更日志（发版 notes 来源）；已发布版本与现行能力的唯一索引 |

## 当前状态

- **当前已发布基线为 `0.7.2`**（2026-12-02）。已发布版本与变更以 [CHANGELOG.md](CHANGELOG.md) 为准；0.7 / 0.7.2 的演进设计与现行能力索引见 [docs/ARCHITECTURE-0.7.md](docs/ARCHITECTURE-0.7.md)、[docs/DESIGN-0.7.2.md](docs/DESIGN-0.7.2.md)，未完成项见 [docs/TODO.md](docs/TODO.md)。
- README 不再维护第二份功能流水账：下方 `M0–M7` 与 `v0.1.0` 仅是**初版首发（2026-11）的历史里程碑记录**，其中的类名、视图数量与测试数目均已过期（例如 `DefaultRecurrenceExpander` 已删除、单日 / 三天视图已在 0.5.0 移除），不得作为现行实现依据；现行核心不变量与对应测试见 [docs/DESIGN.md](docs/DESIGN.md) §12。

### 历史里程碑记录（初版首发，仅作存档）

- 需求梳理、架构设计与开发方案已定稿；仓库已初始化并关联远端 `https://github.com/mfreceiver/calwidget.git`。
- `M0`（Gradle 工程骨架）已完成：Gradle 9.8.2 / AGP 9.4.1 / Kotlin 2.4.21 / Hilt 2.60.1，`build-logic` 约定插件 `calw-jvm-library`，`:core`（纯 JVM）+ `:app`（Compose 占位壳、release 签名 fail-loud 门禁），冒烟 APK 静态核验通过（`cn.vectory.calwidget.debug`，x86_64）。
- `M1`（`:core` 领域内核）已完成：领域模型与事件草稿、无损 ICS 解析/外科编辑引擎（`IcsDocument` / `DefaultIcsEditor` / `DefaultTimezoneResolver`）、
  RRULE/RDATE/EXDATE/RECURRENCE-ID 展开引擎（`Rrule` / `DefaultRecurrenceExpander`）与规则摘要、SQLite DDL + 迁移 + Outbox 合并状态机 + 仓储层
  （生产/测试共享同一 DDL，sqlite-jdbc 真实事务测试）、快捷创建输入解析、重叠排布、挂件投影、提醒规划与月历/农历工具（`:core:test` 257 个测试）。
- `M2`（CalDAV 与同步引擎）已完成：`OkHttpCalDavClient`（禁用自动重定向 + 同源守卫、Basic 凭据不出源、PROPFIND/REPORT 重放、PUT/DELETE 仅跟随 307/308）、
  `EtagNormalizer`/`HrefNormalizer`、`DefaultCalendarDiscovery`（well-known → principal → home-set → Depth 1，含退回链路与错误分类）、
  `IcsSemantic` 语义等价比对、`DefaultSyncEngine`（Phase A 日历发现 / B 推送 outbox：CREATE 412 自愈、UPDATE/DELETE 412 分叉、MOVE 两阶段与降级清理 /
  C 按日历拉取：ctag 捷径、sync-collection、412/403/409 全量对账、calendar-query 时间窗退回、脏行保护）与 `SyncCoordinator`（互斥 + 合并触发）；
  MockWebServer 假 Radicale 覆盖 DESIGN §10 M2 七类场景（`:core:test` 357 个测试）。
- `M3`（Android 存储与设置页）已完成：`AndroidSqlDatabase`（生产 `SQLiteOpenHelper`，WAL + 外键 + 与 `:core` 共享 DDL/迁移）、`EncryptedCredentialStore`（Android Keystore）、
  `SettingsRepository`（DataStore）、`HourlySyncWorker`（WorkManager 每小时）、Hilt 依赖图；设置首页与账户（「测试连接并发现日历」诊断）/ 日历管理（显隐、本地只读、14 色调色板、恢复远端颜色、重新发现）/
  新建默认值 / 视图（农历、周起始、主题）/ 同步（状态、立即同步、全量重同步）页，以及「提醒与后台权限自检卡」。
- `M4`（四视图与查看模式）已完成：单日 / 三天 / 周时间轴（全天区、00–24 轴、重叠分列、跨午夜按日切割、今日当前时间线、空白格点击预填快捷创建）、
  月视图（周一起始可切、农历副标题、今日/选中高亮、色点与 `+N`、下方当日列表、左右切月）、顶栏（年月标题、视图切换、今天、同步状态指示器）、
  `EventDetailSheet` 查看模式（只读日历隐藏编辑/删除）与 `ConflictResolutionSheet`（保留本地 / 采用远端 / 另存副本）。
- `M5`（快捷创建与完整编辑）已完成：快捷创建弹窗方案 A（标题自动聚焦、点时间切内置 0–9 键盘、全天开关、≤3 平铺日历 / >3 下拉、5 档定时 / 3 档全天持续时间、
  跨午夜「次日 HH:mm 结束」、「完整模式」带草稿切换）与完整编辑页（必填标题、跨日历移动、重复规则 v1、未知 RRULE「自定义（保留原规则）」、提醒选项、仅删本次 / 删整个系列）。
- `M6`（挂件与提醒）已完成：原生 AppWidget 2×2 / 4×2 议程挂件（未来 7 天全部展示、`ListView` 挂件内滚动、`RemoteViewsService` 供数、xml 深色适配、主题半径）、`WidgetQuickCreateActivity` /
  `WidgetEventDetailActivity` 透明悬浮卡、`WidgetRerenderScheduler`（下一个定时结束 / 次日 00:00 重绘）、`ReminderScheduler` 链式精确闹钟 + 高优先级通知 +
  「10 分钟后再提醒」、开机 / 时间变更重排、`HyperOsPermissionCard`。
- `M7`（综合验收与 Release 打包）已完成：全量门禁（`:core:test` 357 / `:app:testDebugUnitTest` 51 / lint 0 问题）、R8 release 产物通过
  `scripts/release_assert_apk.sh`（包名 `cn.vectory.calwidget`、仅 `arm64-v8a`、统一共享密钥签名）、`emulator-5554` + 本机 Radicale 实测：发现日历、首同步、
  编辑 PUT 走原 href、快捷创建 PUT、403 后全量对账、挂件渲染与点击、提醒通知与稍后提醒。
- `v0.1.0` 已发布（2026-11-28）：`scripts/release_build.sh 0.1.0` 独立检出构建 + 全量门禁 + `release_assert_apk.sh` 断言 → `release/CalWidget-0.1.0.apk`（`arm64-v8a`，统一共享密钥签名）→ annotated tag `v0.1.0` → `--publish-only` 推送并创建 Gitea release（仅上传 APK，已对账）。
- 以上记录截至 `v0.1.0`。后续版本的变更与现行能力请以上方「文档索引」中的 [CHANGELOG.md](CHANGELOG.md)、[docs/ARCHITECTURE-0.7.md](docs/ARCHITECTURE-0.7.md)、[docs/DESIGN-0.7.2.md](docs/DESIGN-0.7.2.md) 为准，未完成项见 [docs/TODO.md](docs/TODO.md)。
