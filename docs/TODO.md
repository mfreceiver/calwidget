# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

## 设备专项验收待办（套件化 S0–S5 代码与 JVM/构建/Lint/架构守卫门禁均已通过，`emulator-5554` 模拟器冒烟回归已完成）

- [ ] **HyperOS 4 真机专项验收**（仅在用户明确提供并确认手机序列号后执行）：
  - 原生 `RemoteViewsService` 5 个挂件在 HyperOS 桌面渲染、滚动与拉伸；
  - 通讯录 `ContactsContract` SyncAdapter 后台同步、电池省电/自启动策略与通知栏提醒（含待办 snooze）。

## 其他待办

- [ ] **共迁组（`sync_move_cohorts`）批次键与全取消回收（Round 30 终审延后 P2.7）**
  - **风险**：单批次常规共迁（首位结算后目标换版阻断余下成员删源）已由 `sync_move_cohorts` 覆盖；仅在「半组共迁中已结算成员于余下成员完成清理前又发起新一轮迁移」或「早期无组表的 v6 半迁库升级」的极罕见交错下，旧批次登记可能被覆盖或缺失；全成员取消后的孤立行延迟至下次访问同 UID/目标日历时修剪（不导致无提示覆盖当前编辑）。
  - **触发条件**：后续重构共迁模型或真实使用出现多批次重叠迁移场景时，为 `sync_move_cohorts` 引入 `cohort_id`、`(cohort_id, member_event_id)` 复合主键与操作世代字段，并在取消/改派事务中同步清理。
- [ ] **测试覆盖补强：9j-附请求序列固化与 9n 3595「DELETE 412 后重读 503」独立对照（Round 30 终审延后 P3）**
  - **风险**：不影响生产代码正确性；当前 412 复查窗口已由 `secondPreconditionFailureNeverSendsAThirdDelete` 与 `changedTargetDuring412RecheckIsSavedWithTargetProvenance` 覆盖，9n 3595 覆盖预检期 503 窗口。
  - **触发条件**：下次维护 `WorkCalendarFidelityTest` 时一并补齐独立对照用例。

## 分类设置与独立待办清单（第二期）

- [ ] 将清单创建与重命名的中断恢复纳入 `todo_list_ops`，兼容已有 DataStore 待决创建记录。
- [ ] 补齐远端移除后的重新核对、移除本地副本与重新出现解冻流程，并实现成员盘点比对。
- [ ] 评估把通用 `PUT` / 资源 `DELETE` 接入集合单发守卫（1.1.0 第一期按契约仅覆盖 `MKCALENDAR` / 扩展 `MKCOL` / `PROPPATCH` / 集合 `DELETE`；两者以 href 为键幂等，307/308 后的通用跟随重发属既有路径）。
