# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

- [ ] HyperOS 4 真机实测 v0.2.0（`release/CalWidget-0.2.0.apk`）：核对 Material 3 整体视觉、月视图与周/三日紧凑表头、Calvetica 底部直出拨盘、动态取色（Material You）、`USE_EXACT_ALARM` 准点提醒、2×2 / 2×3 挂件放置与点击卡片。
- [ ] 统一颜色字符串解析：设置页 `ColorPalette`/`CalendarImport` 把 8 位色值按 `RRGGBBAA` 解析，而 `ui/common/CalendarColors` 按 `AARRGGBB` 解析；对 CalDAV `calendar-color` 中罕见的 8 位值统一为一种约定并补单测。
- [ ] 决定本地新建定时事件的时间写法：当前按 UTC（`DTSTART/DTEND …Z`）写入，跨时区旅行时事件会随 UTC 平移；若希望「墙上时间不变」，改为 `TZID=<系统时区>` 写入并补 `VTIMEZONE`（需同步调整 `DefaultIcsEditor.create` 与相关测试）。
- [ ] 在真机或桌面环境下实测 R8 release 产物的 2×2 / 2×3 挂件渲染表现（已通过静态 R8 保留规则与产物断言校验）。
