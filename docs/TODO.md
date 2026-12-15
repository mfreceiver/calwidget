# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

## WIP 归并：全部并入 `main`，不留多余 WIP 副本与分支

**终态**：`git status --porcelain` 为空；`git branch -a` 仅 `main`；`git worktree list` 仅主仓库；`~/.cache/calwidget/` 清除；`main` 已推送。

**顺序约束**：`round30-wip-vs-main.patch` 是「主仓库工作树 → DEV `src/`」的差异，依赖 Round 29 WIP 的内容，所以阶段 3 必须在阶段 1 之后；阶段 1 与阶段 2 可并行。

### 阶段 2 · Round 30 收尾（DEV：`~/.cache/calwidget/review/round30.dev/src/`）

依据 `~/.cache/calwidget/astra/r30-spec.md`；目录说明与恢复步骤见 `round30.dev/README.md`。Gradle 必须在 DEV 目录里跑并带 `-Djava.io.tmpdir=~/.cache/calwidget/tmp`。

- [ ] 修掉 `WorkCalendarFidelityTest` 剩余 5 个失败（清单 `logs/r30-dev-core4.fails`，全量 `:core:test` 现为 68 套 / 963 项 / 5 失败）：`场景 9g`（:2084）、`9l`（:2440）是契约变更（未确认归属的孤儿副本保留并报告，不再自动删除），改断言；`9o`（:3277）、`9x`（:4348）、`9z`（:5456）待定位。
- [ ] 把 `scripts/Round30IndependentReviewTest.kt`（已写、未编译）放入 `core/src/test/kotlin/cn/vectory/calwidget/core/sync/`，编译并跑通。
- [ ] 核对 `cleanupGate` 无标签源的报错文案；按裁决稿末尾 9 条清单修订 `docs/DESIGN.md` §6.2 与 §4.1（提交记录表、世代、拒绝 / 未知 / 已确认三种证据、步骤 1 确认事实、步骤 2 顺序与目标 ETag 可空、还原事务四字段、槽位 Unknown；§4.1 DDL 与升级同步改）。
- [ ] DEV 跑完整门禁（同阶段 1 清单）全绿。

### 阶段 3 · Round 30 并入 `main`

- [ ] 阶段 1 提交后，在主仓库 `patch -p0 -i ~/.cache/calwidget/review/round30.dev/round30-wip-vs-main.patch`（24 个文件全在 `core/`；12-15 dry-run 仍可干净应用），再跑一遍完整门禁。
- [ ] 写 Round 30 简报派 `gpt-6.2-sol` 只读评审；处理评审意见后提交到 `main`（含 `DESIGN.md` 修订与契约变更理由，理由来源 `round30.dev/scripts/regress.md` 与各补丁脚本注释）。**提交须用户确认。**

### 阶段 4 · 清场

- [ ] 需长期保留的内容（`round30.dev/scripts/design.md`、`regress.md`，`astra/` 裁决稿与简报）确认已归入 `docs/` 或可丢弃。
- [ ] 删除 `~/.cache/calwidget/` 整个目录：`astra/`、`logs/`、`r27/`、`review/`（round27–29 沙箱 + `round30.dev`）、`round26-review.gApYIy/`、`tmp/`、`fails.py`，合计 1.3 GB。**删除须用户确认。**
- [ ] 终态核对（`git status --porcelain` 为空、`git branch -a` 仅 `main`、`git worktree list` 仅主仓库），经用户确认后 `git push origin main`。

## 其他待办

- [ ] **0.7.2 真机目视确认**：HyperOS 4 桌面在系统字号 1.0 / 1.3 / 2.0 下对照截图——挂件时间栏「进行中」（`autoSizeTextType` 9dp–12sp 兜底）不截断、日期/时间两栏右对齐、色点呈现日历色；年视图翻年与点月跳转正常。仅目视，不作为代码缺陷依据。
- [ ] **候选与归档仍非字节一致**：0.7.2 已禁用 vcsInfo，但 `--allow-dirty` 候选（sha `59c03e2f…`）与干净树归档（sha `360fa4e4…`）逐条目 CRC 417/417 全同、仅 ZIP 条目时间戳/签名时刻不同。若要让 `docs/RELEASE.md` 的 sha256 比对真正闭环，需在 release 构建做可复现处理（zip 条目时间归零 + 固定签名输入）或在门禁脚本中改为「逐条目 CRC 清单比对」。
- [ ] 横屏与折叠屏（宽高比不太细长的屏幕）设计独立视图，本期未做：当前沿用竖屏网格；可参考 git 历史 `v0.4.3` 的时间轴渲染（`TimelineView.kt` / `OverlapLayout.kt`）与三日分页思路。
