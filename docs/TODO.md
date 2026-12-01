# CalWidget 短期待办

短期逐条待办，完成后立即删除对应条目，不保留历史流水账。

- [ ] **0.7.2 候选可复现性**：0.7.0 候选（脏树，sha `cde38740…`）与归档（干净提交，sha `64daa979…`）内容逐条目一致（CRC 对比 419/419），唯一差异是 AGP 自动写入的 `META-INF/version-control-info.textproto`（VCS 元数据），导致 sha 必然不等。下次发版前在 `app/build.gradle.kts` release 构建类型禁用 VCS info（`vcsInfo { include = false }`），使候选与归档字节级一致。
- [ ] **0.7.1 启动崩溃修复待真机确认**：0.7.0 因 `SqlDatabase.query` 默认实现自递归在 Android 端启动即 `StackOverflowError`（挂件停在「正在加载日程」、主应用闪退），0.7.1 已修复并按用户要求直接发版；用户手动安装 `release/CalWidget-0.7.1.apk` 验证，若仍异常回 0.7.2。
- [ ] 在桌面环境预检 0.7.0 R8 release 产物的 2×2 / 4×2 挂件渲染表现（仅预检，不作为 HyperOS 结论）。
- [ ] 横屏与折叠屏（宽高比不太细长的屏幕）设计独立视图，本期未做：当前沿用竖屏网格；可参考 git 历史 `v0.4.3` 的时间轴渲染（`TimelineView.kt` / `OverlapLayout.kt`）与三日分页思路。
