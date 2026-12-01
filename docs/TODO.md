# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

- [ ] **HyperOS 4 真机验收 + 0.7.0 发版**：设计与实现复审已全 PASS（Neon 设计三轮、Stage 0、Stage 1/2/3a 两轮返修、Stage 3b/4/5a 两轮返修、Stage 5b 清理两轮，最终门禁 768 tests / lint 0/0）。0.7.0 候选已构建：versionCode 700，sha256 `cde38740c5395fce5afc5d743a25f2c98ce3d1aeb12cb970c9e8320ca75c4703`（/tmp/opencode/CalWidget-0.7.0-candidate.apk，证据 log/release-evidence/20261201T135806Z-0.7.0；CHANGELOG 0.7.0 小节已补齐）。验收项（2×2/4×2 覆盖安装不重加、≥201 条滚动、账户三态、进程回收重建、深色模式、定时重绘）；验收通过且用户明确授权提交后，按 `scripts/release_build.sh 0.7.0` 流程归档、比对 sha256、`--publish-only`。0.6.7 候选 `5b99f47b…` 冻结为迁移对照，未发布。
- [ ] 在桌面环境预检 0.7.0 R8 release 产物的 2×2 / 4×2 挂件渲染表现（仅预检，不作为 HyperOS 结论）。
- [ ] 横屏与折叠屏（宽高比不太细长的屏幕）设计独立视图，本期未做：当前沿用竖屏网格；可参考 git 历史 `v0.4.3` 的时间轴渲染（`TimelineView.kt` / `OverlapLayout.kt`）与三日分页思路。
