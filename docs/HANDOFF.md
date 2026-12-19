# 新会话接力提示词（Handoff）

将以下整段提示词复制到在 `~/home_projects/calwidget` 目录打开的新会话中即可继续开发：

```text
请作为本项目（CalWidget，位于 ~/home_projects/calwidget，包名 cn.vectory.calwidget）的主程开发者接力执行开发任务。

在编写任何代码之前，请先通读本仓库中的三份核心文档：
1. AGENTS.md（项目级工程纪律、依赖基线、设备硬约束与 Git 纪律）
2. docs/REQUIREMENTS.md（已与用户全部对齐确认的完整产品需求规格）
3. docs/DESIGN.md（技术架构、对 caldesk 写同步缺陷的 6 条重构硬规约、SQLite DDL 与 M0–M7 里程碑计划）

同时，本机以下三个同生态仓库可作为权威参照：
- ~/home_projects/dshdroid：严格对齐 Gradle (9.8.2)、AGP (9.4.1 + android.builtInKotlin=false / newDsl=false)、Kotlin (2.4.21 + jvmToolchain(21) + JVM_17)、Hilt/KSP、Compose BOM (2025.12.00)、AndroidSqlDatabase/sqlite-jdbc 双后端 SQLite 模式、统一 Release 签名门禁与 emulator-5554 设备隔离纪律。
- ~/home_projects/miwidget：参考透明 Dialog 主题 Activity（从挂件直接弹出快捷创建/查看卡片而不拉起主界面全屏页）的实现方式；挂件本体自 0.6.7 起为原生 `RemoteViews` + `RemoteViewsService`（Glance 的列表在 HyperOS 上不渲染），不再参考其 Glance 配置。
- ~/home_projects/caldesk：仅作为 Radicale CalDAV 协议实测特性参考，务必严格遵守 docs/DESIGN.md §1 中列出的重构约束，绝不复刻 caldesk 在 PUT href、跨日历移动、VALARM/TZID/DURATION 序列化和 412 冲突死锁上的缺陷。

工作要求：
1. 请先检查本机环境、dshdroid 的 build-logic / gradle wrapper / gradle/libs.versions.toml，然后严格按 docs/DESIGN.md §10 的 M0 → M1 → M2 → M3 → M4 → M5 → M6 → M7 顺序推进；先列出简明实施节奏再动手。
2. 每个里程碑完成后，必须先跑通全量验证门禁（`./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`，必要时在 `-s emulator-5554` 实测 UI/挂件），确认无退化后再推进下一个里程碑。
3. 严守设备约束：严禁探测或操作局域网电视真机（adb 地址不入库），所有模拟器命令必须显式指定 `-s emulator-5554` 或 `ANDROID_SERIAL=emulator-5554`。
4. 除非我明确要求，不要执行 `git commit` 或 `git push`。

现在请先阅读上述文档并确认开始 M0（Gradle 工程骨架搭建与冒烟验证）。
```
