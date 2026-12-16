# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

## 其他待办

- [ ] **0.7.2 真机目视确认**：HyperOS 4 桌面在系统字号 1.0 / 1.3 / 2.0 下对照截图——挂件时间栏「进行中」（`autoSizeTextType` 9dp–12sp 兜底）不截断、日期/时间两栏右对齐、色点呈现日历色；年视图翻年与点月跳转正常。仅目视，不作为代码缺陷依据。
- [ ] **候选与归档仍非字节一致**：0.7.2 已禁用 vcsInfo，但 `--allow-dirty` 候选（sha `59c03e2f…`）与干净树归档（sha `360fa4e4…`）逐条目 CRC 417/417 全同、仅 ZIP 条目时间戳/签名时刻不同。若要让 `docs/RELEASE.md` 的 sha256 比对真正闭环，需在 release 构建做可复现处理（zip 条目时间归零 + 固定签名输入）或在门禁脚本中改为「逐条目 CRC 清单比对」。
- [ ] 横屏与折叠屏（宽高比不太细长的屏幕）设计独立视图，本期未做：当前沿用竖屏网格；可参考 git 历史 `v0.4.3` 的时间轴渲染（`TimelineView.kt` / `OverlapLayout.kt`）与三日分页思路。
- [ ] **共迁组（`sync_move_cohorts`）批次键与全取消回收（Round 30 终审延后 P2.7）**
  - **风险**：单批次常规共迁（首位结算后目标换版阻断余下成员删源）已由 `sync_move_cohorts` 覆盖；仅在「半组共迁中已结算成员于余下成员完成清理前又发起新一轮迁移」或「早期无组表的 v6 半迁库升级」的极罕见交错下，旧批次登记可能被覆盖或缺失；全成员取消后的孤立行延迟至下次访问同 UID/目标日历时修剪（不导致无提示覆盖当前编辑）。
  - **触发条件**：后续重构共迁模型或真实使用出现多批次重叠迁移场景时，为 `sync_move_cohorts` 引入 `cohort_id`、`(cohort_id, member_event_id)` 复合主键与操作世代字段，并在取消/改派事务中同步清理。
- [ ] **测试覆盖补强：9j-附请求序列固化与 9n 3595「DELETE 412 后重读 503」独立对照（Round 30 终审延后 P3）**
  - **风险**：不影响生产代码正确性；当前 412 复查窗口已由 `secondPreconditionFailureNeverSendsAThirdDelete` 与 `changedTargetDuring412RecheckIsSavedWithTargetProvenance` 覆盖，9n 3595 覆盖预检期 503 窗口。
  - **触发条件**：下次维护 `WorkCalendarFidelityTest` 时一并补齐独立对照用例。
