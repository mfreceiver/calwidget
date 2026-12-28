# AGENTS.md（CalWidget 项目级纪律）

本项目为独立个人 Android 应用 **CalWidget**，存放于 `~/home_projects/calwidget`，关联远端 `https://github.com/mfreceiver/calwidget.git`（GitHub 公开仓库）。

## 1. 应用身份与产品基线

- **包名 / ApplicationId**：`cn.vectory.calwidget`（`debug` 构建后缀 `.debug`；`namespace = "cn.vectory.calwidget"`）。
- **目标平台**：小米 HyperOS 4 手机（Android 14+，`minSdk = 34`，`targetSdk = 34`，`compileSdk = 37.2`，真机 ABI 为 `arm64-v8a`，模拟器调试 ABI 为 `x86_64`）。
- **语言**：纯中文单语言 UI，不引入多语言切换器。
- **核心架构**：已发布版本基线为 `0.7.2`；`main` 已完成套件化演进 **S0–S5**（见 [`docs/REQUIREMENTS.md`](docs/REQUIREMENTS.md) §9 与 [`docs/DESIGN.md`](docs/DESIGN.md) §13）：日历继续保持私有 SQLite（**不接入**系统 `CalendarProvider`，不声明日历权限），已落地通讯录 CardDAV 与仅限通讯录的真双向 `SyncAdapter`（`ContactsContract`）、优先独立集合并兼容混合集合的待办 `VTODO`（任务不同步到系统）、统一 `AlarmIdentity` 提醒链（含待办 snooze）、以及 5 个原生 AppWidget 桌面挂件（`RemoteViews` + `RemoteViewsService`：日程 2×2/4×2、待办 2×2/4×2、融合 4×2；不用 Jetpack Glance，其列表在 HyperOS 上不渲染）。模拟器与 HyperOS 4 真机专项验收清单见 [`docs/TODO.md`](docs/TODO.md)。
- **唯一事实源**：需求以 [`docs/REQUIREMENTS.md`](docs/REQUIREMENTS.md) 为准，技术方案与里程碑以 [`docs/DESIGN.md`](docs/DESIGN.md) 为准。

## 2. 环境与依赖基线（对齐 `dshdroid`）

所有工具链与库版本严格对齐本机 `~/home_projects/dshdroid`（桌面挂件补充对齐 `~/home_projects/miwidget`）：

- **构建工具链**：Gradle `9.9.4` + AGP `9.5.3` + Kotlin `2.5.0` + KSP `2.3.15` + Hilt `2.61`。
  - `gradle.properties` 显式保留 `android.builtInKotlin=false` 与 `android.newDsl=false`。
  - Kotlin 编译约束：`jvmToolchain(21)`、`jvmTarget = JvmTarget.JVM_17`、`-Xannotation-default-target=param-property`（KSP2 + Hilt 必需）。
  - `settings.gradle.kts` 启用 `foojay-resolver-convention` `0.8.0`，纯 JVM 模块通过 `build-logic` 约定插件统一配置。
- **核心依赖白名单**：
  - AndroidX：`core-ktx 1.20.0`、`lifecycle 2.11.1`、`activity-compose 1.13.1`、`appcompat 1.7.0`、`core-splashscreen 1.0.1`、`navigation-compose 2.10.2`、`hilt-navigation-compose 1.2.0`
  - Compose BOM `2026.12.00`（`ui`、`material3`、`material-icons-extended`、`foundation`）
  - 桌面挂件：原生 `AppWidgetProvider` + `RemoteViews` + `RemoteViewsService`，不引入 Jetpack Glance（0.6.7 移除：`LazyColumn` 走平台 `RemoteCollectionItems` 适配器，HyperOS 桌面不渲染）。
  - 网络 / 存储 / 后台：`okhttp 4.12.0`、`kotlinx-coroutines 1.11.0`、`kotlinx-serialization-json 1.7.3`、`datastore-preferences 1.3.0`、`work-runtime-ktx 2.10.0`、`security-crypto 1.1.0`
  - 数据库策略：对齐 `dshdroid` 的轻量 SQL 接口模式（生产用 `android.database.sqlite.SQLiteOpenHelper`，JVM 单测用 `org.xerial:sqlite-jdbc:3.41.2.2` 跑真实 SQLite），不引入 Room/ORM 重依赖。
  - 测试：`junit 4.13.2`、`kotlinx-coroutines-test 1.11.0`、`mockwebserver 4.12.0`、`okhttp-tls 4.12.0`、`androidx-junit 1.3.0`、`espresso-core 3.7.0`、`androidx-test-runner 1.7.0`
- **新增第三方依赖**：必须先征得用户确认（尤其是 iCalendar / RRULE 等外部库；现行方案采用纯 Kotlin 自研无损行保留解析/编辑引擎，零外部 iCalendar 依赖）。

## 3. 设备使用硬约束（对齐 `dshdroid`）

局域网内存在一台**电视真机**（adb 地址不入库），**严禁在本项目开发过程中对其进行任何探测或操作**（包括 `adb devices` 探测后误操作、安装、截图、测试）。

- 模拟器验证**必须显式指定** `-s emulator-5554` 或 `ANDROID_SERIAL=emulator-5554`。
- **禁止**使用 `-e`、`-d` 或不带 `-s` 的裸 `adb` 命令。
- **禁止**执行全局 `adb kill-server` 或无目标 `adb disconnect`（以免影响其他会话或设备）。
- 仅当用户明确要求真机实测且提供/确认目标 HyperOS 4 手机序列号后，方可在显式 `-s <phone-serial>` 下安装验证。

## 4. 凭据与发版签名纪律

- **绝不入库**：CalDAV 账号密码、`local.properties`、`*.keystore` / `*.jks`、`.signing/`、`*.apk`、本地 `.db` 文件一律禁止进入 Git 历史与日志输出。
- **CalDAV 凭据存储**：仅通过 Android Keystore / `EncryptedSharedPreferences` 持久化在设备本地，禁止写入日志或备份。
- **Release 签名**：沿用本机跨应用统一签名密钥 `~/.android/app-release-shared.keystore`（alias `release`，凭据来自 `pass android/release-shared/*` 经环境变量传入）；缺失签名凭据时 `release` 打包任务必须 fail-loud，严禁回落 debug key 或产出未签名包。
- **发版唯一入口**：`scripts/release_build.sh <X.Y.Z> [--allow-dirty|--publish|--publish-only]`（流程学习自 dshdroid，说明见 [`docs/RELEASE.md`](docs/RELEASE.md)）。版本号经 `CALW_VERSION_NAME` 注入、`versionCode` 公式唯一来源是 `app/build.gradle.kts`；签名凭据只由脚本从 `pass` 现场取并做 `keytool` 证书指纹钉定校验；`scripts/release-blockers.txt` 任一有效行即 fail-closed（无绕过开关）；`release/` 归档只留最新版本；来源证明写入 annotated tag。
- **禁止手工发版动作**：不得绕过脚本手工 `git tag` / `git push --tags`、手工追加 `scripts/release-version-history.txt`、手工 curl 上传产物或手工往 `release/` 复制 APK；缺省 fallback 版本（`0.1.0` / `100`）产物一律不得发出。
- **发版前必须**：`CHANGELOG.md` 已整理出 `## [X.Y.Z]` 小节；解除阻断项须在解除原因的同一提交里删除 `release-blockers.txt` 对应行；完整验证门禁通过。

## 5. 文档、范围与 Git 纪律

- **范围控制**：严格实现 [`docs/REQUIREMENTS.md`](docs/REQUIREMENTS.md) 与 [`docs/DESIGN.md`](docs/DESIGN.md) 约定的范围；标记为 v2 的功能（如单次实例 `RECURRENCE-ID` 分裂修改、「本次及以后」、多账户）不得擅自提前实现。
- **待办管理**：短期逐条待办可写入 `docs/TODO.md`，完成后立即删除条目，不保留历史流水账。
- **不做 Git 提交**：除非用户明确要求，不要执行 `git commit` 或 `git push`；每个里程碑完成后应输出测试/构建命令结果及 `git status --porcelain`。
- **公开仓库纪律**：本仓库为 GitHub 公开仓库，任何提交内容（含文档、脚本、测试夹具）不得包含内网地址、本机绝对路径、私有服务地址与个人邮箱；提交身份使用 GitHub noreply 邮箱；只推送 `main` 与 `v*` tag（禁止 `git push --mirror` / `--all`）。
- **验证基线**：纯 JVM 逻辑优先落在 `:core`，所有里程碑交付前必须保证 `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 通过且不降级既有测试覆盖。

## 提交信息

提交信息规范属于发版流程，见 [docs/RELEASE.md](docs/RELEASE.md)。
