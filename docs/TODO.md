# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

## 套件化演进待办（S0 已完成并通过 sol 审阅与全量门禁，待推进 S1–S6，见 `REQUIREMENTS.md §9` / `DESIGN.md §13`）

- [ ] **S1：资源级恢复原语、CardDAV 与无损 vCard 3.0 引擎**（授权证据矩阵、指纹-only `tag_pairs`、`core/vcard/`、`core/carddav/`、`multiget Depth:0` 与拆批 `GET` 降级、vCard 4.0 与缺 UID 隔离、故障注入测试）
- [ ] **S2：`VTODO` 引擎、重复推进与提醒编解码**（拆分 VALARM 语法辅助、`VTodoEditor`、统一有效截止提醒口径、子任务环检测与禁跨集合移动、`todo_recurrence_ops` 冻结版本与互斥/并发收敛、`a1.`/`ta1.` 编解码——S4 前禁产待办 snooze）
- [ ] **S3：通讯录 `ContactsContract` SyncAdapter 双向接管**（`resValue` `@string/account_type`、`system_contact_links` 与 `contact_pending_system_ops` 分离、条件 `applyBatch` 断言、账户代次隔离、7 项状态与 `SyncStatusObserver`、按需权限）
- [ ] **S4：引导、设置、待办 UI、按需通讯录 UI 与提醒投递**（引导矩阵、设置页接管与冲突入口、待办视图、按需基础通讯录 UI、`ReminderDelivery`/`ReminderReceiver`/`ReminderScheduler` 全链改造并开放待办 snooze）
- [ ] **S5：待办 2×2/4×2 与融合 4×2 原生挂件**（3 新 Receiver + 2 新 ListService、`getViewTypeCount()`、稳定 ID 复用、独立 `PendingIntent`、类型化路由、`SWITCHABLE` 双草稿、5 挂件统一重绘）
- [ ] **S6：综合回归与文档收口**（全量门禁、`verify_arch_guard.py`、模拟器回归与授权后 HyperOS 通讯录专项验收）

## 其他待办

- [ ] **共迁组（`sync_move_cohorts`）批次键与全取消回收（Round 30 终审延后 P2.7）**
  - **风险**：单批次常规共迁（首位结算后目标换版阻断余下成员删源）已由 `sync_move_cohorts` 覆盖；仅在「半组共迁中已结算成员于余下成员完成清理前又发起新一轮迁移」或「早期无组表的 v6 半迁库升级」的极罕见交错下，旧批次登记可能被覆盖或缺失；全成员取消后的孤立行延迟至下次访问同 UID/目标日历时修剪（不导致无提示覆盖当前编辑）。
  - **触发条件**：后续重构共迁模型或真实使用出现多批次重叠迁移场景时，为 `sync_move_cohorts` 引入 `cohort_id`、`(cohort_id, member_event_id)` 复合主键与操作世代字段，并在取消/改派事务中同步清理。
- [ ] **测试覆盖补强：9j-附请求序列固化与 9n 3595「DELETE 412 后重读 503」独立对照（Round 30 终审延后 P3）**
  - **风险**：不影响生产代码正确性；当前 412 复查窗口已由 `secondPreconditionFailureNeverSendsAThirdDelete` 与 `changedTargetDuring412RecheckIsSavedWithTargetProvenance` 覆盖，9n 3595 覆盖预检期 503 窗口。
  - **触发条件**：下次维护 `WorkCalendarFidelityTest` 时一并补齐独立对照用例。
