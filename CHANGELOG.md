# 变更日志

本文件记录 CalWidget 所有值得注意的变更，格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

- `main` 分支的变更先记入 `[Unreleased]`；
- 发版时由 `scripts/release_build.sh <X.Y.Z>` 读取 `## [X.Y.Z]` 小节作为 release notes（小节缺失即拒绝发版），
  并把该版本归档到 `release/`、打 `vX.Y.Z` tag；版本号（`versionCode`）单调性由 `scripts/release-version-history.txt` 保证。

## [Unreleased]

## [0.1.0] - 2026-11-28

首版：面向 HyperOS 4 的个人 CalDAV 日历与桌面挂件应用，完成 REQUIREMENTS / DESIGN 中 M0–M7 全部里程碑。

### Added
- M0：Gradle 9.8.2 / AGP 9.4.1 / Kotlin 2.4.21 / Hilt 2.60.1 多模块工程骨架，`build-logic` 约定插件 `calw-jvm-library`
  （`jvmToolchain(21)` + `JvmTarget.JVM_17`），`:core`（纯 JVM）与 `:app`（Compose 占位壳，`cn.vectory.calwidget`）。
- M0：`core/model` 同步词汇表（`SyncStatus`、`OutboxOpKind`）与 sqlite-jdbc 存储引擎冒烟测试。
- M1：`:core` 领域内核——领域模型（`Account`/`Calendar`/`Event`/`OutboxEntry`/`EventDraft`）、无损 RFC 5545 解析与外科编辑引擎
  （行级保留、75 字节 UTF-8 折行、DTEND/DURATION 互斥清理、VALARM 全量读写、TZID 回退链）、RRULE/RDATE/EXDATE/RECURRENCE-ID
  展开引擎与中文规则摘要、SQLite DDL/迁移/Outbox 合并状态机/仓储层（事务内重生成 ICS、远端写入保护矩阵、三类冲突消解）、
  快捷创建时间键盘解析、重叠分栏排布、挂件议程投影、提醒规划、月历网格与农历标签。
- M2：CalDAV 客户端与双向同步引擎——`OkHttpCalDavClient`（同源重定向守卫、凭据不出源、PUT/DELETE 仅跟随 307/308）、ETag/href 规范化、
  `DefaultCalendarDiscovery`（well-known → principal → home-set 链路、Depth 1 退回、连通性/认证/TLS/路径错误分类）、`IcsSemantic` 语义等价比对、
  `DefaultSyncEngine`（推送 outbox 优先、CREATE 412 自愈、UPDATE/DELETE 412 分叉与冲突消解、跨日历 MOVE 两阶段与降级清理、指数退避；拉取按日历隔离，
  ctag 捷径 + sync-collection + 403/409/412 全量对账 + calendar-query 时间窗退回，脏行/出错删除受保护）、`SyncCoordinator`；MockWebServer 假 Radicale 场景测试。
- M3：Android 存储与设置页——`AndroidSqlDatabase`（WAL + 外键 + 共享 DDL/迁移，损坏时不删库）、`EncryptedCredentialStore`（Android Keystore）、`SettingsRepository`（DataStore，
  纯 `SettingsCodec` 可单测）、`HourlySyncWorker` + `SyncScheduler`（每小时、联网约束、退避重试）、Hilt `AppModule` 与 `AppGraph` 服务定位；
  设置首页、账户页（服务器地址/用户名/密码可见性切换、「测试连接并发现日历」连通性/认证/TLS/路径诊断）、日历管理页（显隐、本地只读、14 色调色板、恢复远端颜色、重新发现）、
  新建默认值页、视图页、同步页（上次同步状态、立即同步、带确认的全量重同步）、「提醒与后台权限自检卡」。
- M4：主应用四视图——单日 / 三天 / 周时间轴（全天区、重叠分列 `OverlapLayout`、跨午夜切割、当前时间线、空白格预填）与月视图（农历副标题、色点、`+N`、当日列表），
  顶栏同步状态指示器（已同步时间 / 同步中 / 待上传 / 冲突红点），`EventDetailSheet` 查看模式（先看后改、只读日历隐藏编辑/删除、重复事件仅删本次/整个系列）与
  `ConflictResolutionSheet`（保留本地覆盖远端 / 采用远端 / 另存为副本）；Compose Navigation 深链（`calwidget://` 供挂件与通知直达）。
- M5：快捷创建弹窗（方案 A）与完整编辑页——`QuickTimeInputParser` 驱动的内置 0–9 键盘、全天开关、≤3 平铺日历 / >3 下拉、默认日历与默认提醒来自设置、
  跨午夜提示、「完整模式」带草稿切换；完整编辑页支持跨日历移动、重复规则 v1、未知 RRULE 原样保留、位置/备注、删除本次（EXDATE）/ 整个系列。
- M6：Glance 2×2 / 2×3 议程挂件（`SizeMode.Responsive`、去过去投影 + `+K`、无账户/无日程文案、点击 `+`/行/空白分别拉起快捷创建卡/详情卡/主应用）、
  `WidgetRerenderScheduler`、`ReminderScheduler` 链式 `setExactAndAllowWhileIdle` + 高优先级通知 + 「10 分钟后再提醒」、开机/时间/时区/精确闹钟权限变更重排、
  `HyperOsPermissionCard`；release 混淆保留规则（Glance / WorkManager / kotlinx-serialization）。
- M7：全量回归与 Release 打包验证——`:core:test` 357 / `:app:testDebugUnitTest` 51 / `lintDebug` 0 问题；R8 release APK 通过 `release_assert_apk.sh`
  （签名证书指纹钉定、`cn.vectory.calwidget`、`arm64-v8a` 单 ABI）；`emulator-5554` 对接本机 Radicale 完成发现 / 同步 / 编辑 / 创建 / 挂件 / 提醒实测，
  期间修复时间轴刻度与列宽、月视图相邻月色点、重复选项换行、挂件「+」默认时间、稍后提醒通知残留等问题。
- 工程纪律：release 签名 fail-loud 门禁（统一共享密钥，凭据缺失即构建失败，绝不回落 debug key）。
- 发版流程：`scripts/release_build.sh`（本地构建 + 完整验证门禁 + 归档 + tag + 可选 Gitea 发布，学习自 dshdroid），
  `scripts/release_assert_apk.sh` 产物断言，`scripts/release-blockers.txt` 阻断清单与 `scripts/release-version-history.txt`
  版本历史基线；版本号经 `CALW_VERSION_NAME` 注入，详见 [docs/RELEASE.md](docs/RELEASE.md)。
