# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

## 设备专项验收待办（套件化 S0–S5 代码与 JVM/构建/Lint/架构守卫门禁均已通过）

- [ ] **`emulator-5554` 模拟器冒烟回归**（当前环境未启动 `emulator-5554`，待启动后显式 `-s emulator-5554` 执行）：
  - 首次引导同步矩阵、按需申请通讯录权限与动态底部导航栏切换；
  - 通讯录系统接管启用/关闭、账户移除重绑、系统联系人编辑/删除双向同步；
  - 五个桌面挂件并存、仅放置待办挂件自动重绘、融合挂件逾期置顶/7 日混排/无日期置底、`SWITCHABLE` 快捷创建双草稿与标题共享。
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
