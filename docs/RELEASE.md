# CalWidget 发版流程

正式构建会在构建根目录执行 `python3 scripts/verify_arch_guard.py --check-baseline-tightness --verify-links`。依赖违规时在构建与归档前停止，检查记录见证据目录的 `arch-guard.log`。


> 流程骨架学习自同生态项目 `dshdroid`（`~/home_projects/dshdroid/scripts/release_build.sh`），按本项目「单 arm64 产物、
> 无 mTLS PKI、纯个人自用」裁剪；所有硬纪律原样保留。**本文是发版的唯一操作说明**，与 `AGENTS.md`「发版纪律」一节互相引用。

## 1. 角色与文件

| 文件 | 作用 |
| --- | --- |
| `scripts/release_build.sh <X.Y.Z> [--allow-dirty\|--publish\|--publish-only]` | 发版唯一入口：构建 + 完整验证门禁 + 归档 + tag（+ 可选 GitHub Releases 发布） |
| `scripts/release_assert_apk.sh <apk> <X.Y.Z> <versionCode> <certSha256> <abi>` | 产物断言：签名可验证、**恰好 1 个签名者**、证书 SHA256 等于钉定值、拒绝 `CN=Android Debug`、拒绝 debuggable、包名/版本号/`INTERNET` 权限、ABI 集合精确等于 `arm64-v8a`（aapt 与 ZIP 目录双向校验，拒绝 0 字节 `.so`） |
| `scripts/release-blockers.txt` | 发版阻断清单：除注释/空行外任一行都是阻断项，**所有模式**（含 `--allow-dirty`、`--publish-only`）读取并 fail-closed；文件缺失、含 NUL 或非 UTF-8 同样退出；**没有绕过开关** |
| `scripts/release-version-history.txt` | 版本历史基线：每行 `<versionCode> <X.Y.Z>`，由脚本追加 + 提交，禁止手工编辑 |
| `CHANGELOG.md` | Keep a Changelog；发版前必须有 `## [X.Y.Z]` 小节，脚本据此生成 release notes（缺失、为空或仅含占位文字时拒绝正式发版；`--allow-dirty` 候选仅警告） |
| `release/`（gitignored） | 只保留**最新**版本的 `CalWidget-<X.Y.Z>.apk`、`CalWidget-<X.Y.Z>.md`（notes）与 `SHA256SUMS` |
| `log/release-evidence/`（gitignored） | 每次发版的完整 Gradle 日志 + 测试/lint 计数摘要，仅本地留存 |

## 2. 版本号规则（唯一来源：`app/build.gradle.kts`）

- `versionName` 经环境变量/Gradle 属性 `CALW_VERSION_NAME` 注入，必须是严格 `X.Y.Z`（`^\d+\.\d+\.\d+$`，minor/patch 0..99）；
  缺省 fallback `0.1.0` / `versionCode 100` —— **fallback 产物禁止发出**，脚本会从 APK manifest 读取并校验等于请求版本。
- `versionCode = major * 10000 + minor * 100 + patch`（溢出安全）。脚本**不镜像公式**：一律读取产物 `versionCode` 后与版本历史最大值比对，
  保证严格单调。
- 单调性 fail-closed：所有 `v*` tag 必须出现在版本历史中；新版本名 > 历史最大版本名；新 `versionCode` > 历史最大 code。
  远端 tag 查询失败（origin 不可达）同样拒绝发版。

## 3. 签名身份

- 唯一来源：`pass android/release-shared/{store-file,store-password,key-alias,key-password}`（跨应用统一密钥
  `~/.android/app-release-shared.keystore`，alias `release`）。脚本**不读**环境变量里的签名凭据、不读 `gradle.properties`、不落盘。
- 现场 `keytool` 校验：keystore 可读、alias 存在、证书 SHA256 等于钉定值
  `a29cedb9af4ff4bbb80704cf60f476539281a3aeb30d3aa2adbcd660a83b0498`；不一致即终止（签名身份变更必须人工确认后更新常量）。
- 凭据只在本次进程内以 `CALW_KEYSTORE / CALW_KEYSTORE_PASSWORD / CALW_KEY_ALIAS / CALW_KEY_PASSWORD` 传给 Gradle；
  `app/build.gradle.kts` 缺少任一项时 release 打包任务 fail-loud，绝不回落 debug key。

## 4. 流程（脚本内顺序）

1. 入口守卫：禁止 `source`/stdin 调用，校验脚本身份与仓库顶层；串行锁 `.git/calwidget-release.lock`。
2. git 门禁：必须在 `main`；`--publish*` 要求干净树；非 `--allow-dirty` 固定构建输入 `S = HEAD`、`S^{tree}`。
3. 阻断清单 → 版本唯一性（本地 tag / 远端 tag / `release/` 产物）→ 单调性预检 → CHANGELOG 小节存在。
4. 构建与门禁：从 `S` 的**独立检出目录**（`git worktree add --detach`，复制 `local.properties`）执行
   `./gradlew --no-build-cache --rerun-tasks :core:test :app:testDebugUnitTest :app:assembleRelease :app:lintDebug`，随后单独执行
   `./gradlew --no-build-cache --rerun-tasks -p build-logic test`（included build 不随主门禁调度；`--rerun-tasks` 保证不沿用旧 XML），全程 `ANDROID_SERIAL=emulator-5554`；
   证据落 `log/release-evidence/<UTC 时间戳>-<版本>/`。
5. 产物即真值：aapt2 读取 `versionName/versionCode` → `release_assert_apk.sh` 全断言 → 记录 SHA256。
6. 归档：`ln` 原子排他挂牌到 `release/`（目标存在即失败，无半文件），写入 notes，重建 `SHA256SUMS`，清理旧版本产物。
7. 基线：追加版本历史行 → 提交 `chore(release): record versionCode N for X.Y.Z`（父提交必须等于 `S`）→ annotated tag `vX.Y.Z`
   （注释 = notes + `---- CalWidget-Release-Provenance-V1 ----` 来源证明块：commit/tree/version/apk-sha256/证书指纹/ABI/门禁/证据目录）。
8. 中途失败：**只回滚本次创建的对象**（tag 对象 OID 相同才删；`main` 仅当仍指向本次基线提交且树干净才用带旧值校验的
   `update-ref` 退回；移除本次归档文件），绝不覆盖用户数据。
9. `--publish`：`git push` 固定 OID（main + tag 对象）→ `ls-remote` 对账 → GitHub Releases API（token 经 `gh auth token` 15s 非交互获取，
   只走 `curl -K -` 配置流，绝不进 argv/环境）→ release 不存在则创建 → **只上传本次 APK 一个文件** → 对账
   （tag 名、资产恰为 `[CalWidget-<X.Y.Z>.apk]`、字节数一致；GitHub 返回 sha256 摘要时一并比对）。
10. `--publish-only`：不构建；校验 HEAD 对应 tag、来源证明块、归档字节与 `SHA256SUMS` 后幂等重发（用于 push/上传阶段失败的重试）。

## 5. 操作口径

| 场景 | 命令 |
| --- | --- |
| 日常验证发布构建（允许脏树，不归档/不 tag/不发布） | `scripts/release_build.sh 0.2.0 --allow-dirty` |
| 正式发版（干净树、`main`） | `scripts/release_build.sh 0.2.0` → 检查 `release/` 与 tag → `scripts/release_build.sh 0.2.0 --publish-only` |
| 一步到位（无需真机验收的常规修复） | `scripts/release_build.sh 0.2.0 --publish` |
| 需真机验收的版本（如 0.6.7 挂件重写） | `scripts/release_build.sh X.Y.Z --allow-dirty`（活动工作树产出候选，不归档/不 tag/不发布）→ A/B/C 多轮独立复审该候选对应的工作树 → 全部 PASS → 用户真机验收 → 用户明确授权提交 → 提交后 `scripts/release_build.sh X.Y.Z`（构建 + 归档 + tag，不发布）→ **比对归档 APK 与已验收候选的 sha256**，一致才 `--publish-only`。**复审任一路 FAIL 或真机验收不通过，均进入同一返工分支**：工作树修复 → 重建候选并更新哈希 → 对新候选重跑 A/B/C → 全部 PASS 后重新验收 |

- 发版前：把 `[Unreleased]` 整理为 `## [X.Y.Z] - YYYY-MM-DD`；在解除原因的**同一提交**里删除 `release-blockers.txt` 对应阻断行（阻断行只用于代码缺陷类阻断，解除原因必须是缺陷已修复）。
- 需真机验收的版本：归档 APK 与候选哈希不一致时，归档包必须在真机重新验收后才 `--publish-only`；归档包验收失败则本版本不发布、不得再对其执行 `--publish-only`（本地 tag / 归档保留为审计记录，不做手工删除或改写；下一版本归档时脚本会清理旧产物），修复后以新版本号重走流程（详见 `docs/TODO.md`）。
- 配置优先级：环境变量 > `~/.config/calwidget/release.conf`（`CALW_JAVA_HOME`、`CALW_GITHUB_REPO`、`CALW_WORK_DIR`）> 内置默认。
- 回滚已发布版本：不删远端 release/tag；发一个更高版本修复。
- 发布目标：GitHub Releases（仓库 `mfreceiver/calwidget`，可用 `CALW_GITHUB_REPO` 覆盖），凭据只取自本机 `gh auth login` 的 token。`v0.1.0`–`v0.7.1` 的历史 release 资产未迁移（原私有 Git 归档已退役，不再提供下载，仅 tag 来源证明块可查）；`v0.7.2` 起的资产发布在 GitHub Releases。

## 提交信息规范

提交信息规范属于发版流程的一部分。格式固定为 `<type>(<scope>): <subject>`。

- `type` 必填，只允许：`feat`（新功能）、`fix`（产生 diff 并直接修复问题）、`to`（只产生 diff、暂不自动修复，最终修复用 `fix`）、`docs`（文档）、`style`（不影响代码运行的格式变动）、`refactor`（非新增功能、非修 bug 的代码重构）、`perf`（性能/体验优化）、`test`（增加测试）、`chore`（构建过程或辅助工具变动）、`revert`（回滚到上一版本）、`merge`（代码合并）、`sync`（同步主线或分支的 Bug）。
- `scope` 可选，说明影响范围；影响不止一个范围时用 `*`。
- `subject` 必填，简短描述不超过 50 个字符，使用中文。

提交前建议用 `commit-msg` 钩子校验标题，避免不合规信息进入历史。
