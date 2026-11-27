# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

- [ ] HyperOS 4 真机验收：安装 `app-debug.apk`（或 `release/` 产物）到真机，逐项核对 REQUIREMENTS §3–§7（四视图、快捷创建、完整编辑、2×2 / 2×3 挂件放置与点击、提醒通知与「稍后提醒」、开机后提醒重排、HyperOS 自启动/电池/精确闹钟权限自检卡）。验收通过后在同一提交中删除 `scripts/release-blockers.txt` 的 `[验收]` 行。
- [ ] 统一颜色字符串解析：设置页 `ColorPalette`/`CalendarImport` 把 8 位色值按 `RRGGBBAA` 解析，而 `ui/common/CalendarColors` 按 `AARRGGBB` 解析；对 CalDAV `calendar-color` 中罕见的 8 位值统一为一种约定并补单测。
- [ ] 决定本地新建定时事件的时间写法：当前按 UTC（`DTSTART/DTEND …Z`）写入，跨时区旅行时事件会随 UTC 平移；若希望「墙上时间不变」，改为 `TZID=<系统时区>` 写入并补 `VTIMEZONE`（需同步调整 `DefaultIcsEditor.create` 与相关测试）。
- [ ] 精确闹钟路径：模拟器 `canScheduleExactAlarms=false` 只验证了 `setAndAllowWhileIdle` 退回路径；真机授予「精确闹钟」后核对 `setExactAndAllowWhileIdle` 触发时间与 `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` 重排。
- [ ] R8 release 产物的挂件渲染路径仅做了静态核验（`AgendaWidget`/receiver 保留），受限于模拟器只能装 x86_64 且桌面拖拽不稳定；真机放置 2×2 / 2×3 挂件各一次确认。
- [ ] 独立检出的 `lintDebug` 报 1 条警告：`uses-permission#android.permission.USE_EXACT_ALARM … tools:node="remove" … no other declaration present`（manifest 中防御性移除声明所致）；改为 lint.xml 定向忽略或在确认依赖不再引入该权限后删除该行。
