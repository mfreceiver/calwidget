# 变更日志

本文件记录 CalWidget 所有值得注意的变更，格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

- `main` 分支的变更先记入 `[Unreleased]`；
- 发版时由 `scripts/release_build.sh <X.Y.Z>` 读取 `## [X.Y.Z]` 小节作为 release notes（小节缺失即拒绝发版），
  并把该版本归档到 `release/`、打 `vX.Y.Z` tag；版本号（`versionCode`）单调性由 `scripts/release-version-history.txt` 保证。

## [Unreleased]

## [0.5.2] - 2026-11-29

### Fixed

- **日历颜色解析**：全应用统一为 `#RRGGBB` / `#AARRGGBB` 一种约定。此前设置页把 8 位色值按 CalDAV 的 `RRGGBBAA` 解释，而月 / 周网格、提醒通知与桌面挂件按 Android 的 `AARRGGBB` 解释，远端带透明度的颜色会在两处显示成不同颜色；现在远端 `calendar-color` 在发现时归一化为不透明 `#RRGGBB`，所有读取共用同一规则。

## [0.5.1] - 2026-11-29

### Changed

- **月视图**：日程按日期逐列紧贴堆叠，同一列的事件之间不再留出多余空隙；整月严格一屏、不滚动，每行至少保留一条色块的高度，繁忙的周按需求分到更多空间，放不下的日程按日折算成「+N」。色块默认两行（时间 + 标题），只有放不下一整条色块的行才降为一行（窄列只显示时间）。
- **周视图**：右下角小月历占满整格，不再为悬浮按钮让位；手机上直接支持点击某日翻到那一周。
- **视图切换**：顶栏改为显示「下一个视图」图标的圆形按钮，不再标注当前模式；「今」只在今天不在可视范围内时出现（月、周、列表一致），今天在屏幕里就不再显示。
- **快捷创建**：「全天」开关移到左列「时长」下方，与「开始」「时长」同为与拨盘按键等高的设置块；全天 / 标题输入态改为同顺序的流式选项。

### Fixed

- **快捷创建抽屉**：配置变化（旋转、字体或主题切换、进程重建）后抽屉可能停在屏幕外——抽屉状态按 Activity 实例重新初始化并以隐藏态重新展开；窗口高度首帧未知时按竖屏布局处理，避免先排一次紧凑布局再切回。

## [0.5.0] - 2026-11-29

主界面改为月 / 周 / 列表三种视图：月、周用全屏紧凑色块直接显示日程，新增纯事件列表；移除三日与单日时间轴视图。

### Added

- **列表视图**：只显示事件清单，按日期分组（今天 / 明天 / 昨天、周末着色、农历），跨日事件在每个覆盖日各出现一次；自进入时的选中日向前后双向加载，滚动到边缘自动扩展，某方向确实没有更多日程时提供「查看更早 / 更晚的 28 天」。阅读位置即选中日，「今」滚回今天。

### Changed

- **月视图**：改为全屏周行网格——左侧周数、顶部完整星期表头，日期下直接显示日历颜色的实心色块（`HH:mm 标题`，可换行；全天只有标题；跨日事件在行内横跨多列、跨周分段并标「续 ·」）。行高随内容撑高，最高为基础高度的 1.75 倍，放不下的日程按层折算为「+N」，点击进入列表并定位到该日；整月可上下滚动。农历内联在日号旁。
- **周视图**：改为两列四行紧凑网格，每格日期头（含农历）+ 通栏单行色块，放不下显示「+N」；末格小月历与顶栏同月，当前周高亮，避开悬浮按钮。标题为本周周四所在月与 ISO 周数。
- **视图切换**：顶栏胶囊显示当前视图，点击按 月 → 周 → 列表 → 月 循环切换，去掉下拉菜单；冷启动仍为月视图。
- **点击与新建**：月、周视图点击日期格空白处直接以该日期打开快捷创建；右下角 `+` 一律以选中日新建（列表视图为当前阅读日期）。
- **回到今天**：月视图在今天所在周被滚出屏幕时显示「今」并把它滚回视口；周视图已在本周但选中的不是今天时点「今」直接选中今天；列表视图滚到今天。

### Removed

- **三日视图与单日时间轴视图**：移除两种时间轴模式及其切换入口、悬浮冻结全天条、当前时间线与按小时点击空白格预填时间的入口。时间轴渲染保留在 git 历史 `v0.4.3`，作为后续横屏 / 折叠屏视图的参考。

## [0.4.3] - 2026-11-28

修复切换视图后首屏不在选中日期的问题，并为横屏等高度受限场景提供完整可见的快捷创建布局；同时整理「回到今天」在翻页、手势接管与跨页落定时的选中规则。

### Changed
- **快捷创建**：横屏等高度受限场景改用紧凑布局——去掉独立的「新建日程」标题行，完整模式与关闭图标并入标题行右端，「保存日程」移到拨盘左侧「开始」「时长」下方，全部按键（44dp）、时间预览与「全天」开关一屏完整可见无需滚动；标题聚焦弹出输入法时标题行保持可见，收起后恢复拨盘。标题行窄到放不下日历芯片时芯片换到标题下方整行；全天、多日历、窄屏或大字号下整列滚动不裁切，竖屏布局保持不变。

### Fixed
- **视图切换**：切换视图以选中日期为锚点，首屏落在包含选中日的页面：周视图点「今」回到本周后切到三日视图显示今天起三天，三日视图切单日显示今天；时间轴视图切回月视图显示选中日所在月份并保留选中；修改周首日后选中日仍留在屏幕上。
- **回到今天**：月视图已停在今天所在月时点「今」直接选中今天并刷新日程清单；在其他月份时滑动到今天所在月，落稳后选中今天。滑动被手势接管时按普通翻页处理（原选中日仍在新月网格内则保留，否则选中新月首日），可再次点「今」。

## [0.4.2] - 2026-11-28

「今」跨页回到今天增加滑动过渡，修复三日视图点击空白后快捷抽屉的布局与返回行为。

### Changed
- **回到今天**：「今」跨页时平滑滑动，同月重新选中今日时日期格颜色渐变；动画被手势打断后可再次点击。时间轴回到今日页且当前时刻不在可见范围时，重新定位到当前时刻附近。
- **快捷创建**：带预填时间打开定时抽屉时直接显示拨盘，点击标题可唤出系统输入法。

### Fixed
- **三日视图**：点击空白时间格后抽屉保持拨盘布局，系统返回一次即可关闭抽屉。

## [0.4.1] - 2026-11-28

快捷创建按反馈重排、完整模式草稿持久化与交接修复，以及「今」按钮显隐时的阴影截断修复。

### Changed
- **快捷创建布局**：日历移到标题右侧，「全天」开关移到时间右侧。拨盘左侧增加「开始」「时长」标签，全天显示日期摘要，窄屏和大字号下控件自适应换行。

### Fixed
- **快捷创建扩展**：定时输入未补全时留在拨盘并持续提示，补全后按实际输入计算结束时间。主界面与挂件的草稿按会话交接，完整页恢复后保留编辑内容。
- **日程不存在**：编辑入口找不到目标事件时显示提示，可直接关闭。
- **回到今天按钮**：修复圆形「今」显现和消失时底部阴影被截断的问题。

## [0.4.0] - 2026-11-28

同步失败误报根治与「重置同步状态」、顶栏统一胶囊与诊断弹窗，以及快捷创建改为右手友好的底部抽屉。

### Added
- **同步诊断与「重置同步状态」**：`SyncReport` 新增 `issues`（阶段 / 类别 / 严重度 / 是否可重试 / HTTP 状态码 / 数量），「需要用户关注」（`hasProblems`）与「适合后台自动重试」（`hasRetryableFailures`）分开判定；设置页「最近一次同步」覆盖前台自动、手动与后台 Worker 全部来源，并显示上次成功时间；「全量重同步」升级为「重置同步状态」——仅清空各日历 `ctag` / `sync_token`，保留本地日程、待上传修改与冲突记录，重置请求经持久化 `reset_pending` 标志在进程退出或离线后幂等补完；重置轮次执行后即解除标记（即使仍有冲突或单条推送失败），避免每次同步都重复清游标与全量拉取。
- **前台自动同步策略 `ForegroundSyncPolicy`**：回到前台时按策略触发同步——首次或距上次成功 ≥15 分钟自动同步；上次为瞬时失败且距上次尝试 ≥60 秒自动重试；鉴权、证书及其他需用户处理的失败（权限、路径、跨源重定向等）等待账户变更或手动触发，仅剩冲突时按 15 分钟例行刷新；离线不触发也不记为失败，手动同步在离线时明确提示「网络中断」。
- **顶栏「同步失败」诊断弹窗**：点击失败胶囊展示上次尝试时间、失败阶段与固定模板的安全原因，并提供「立即重试」「同步设置」入口（存在冲突时仍直达冲突详情；鉴权 / 证书问题时主按钮改为「去账户设置」）。
- **快捷创建底部抽屉**：新增 `QuickCreateSheet` / `QuickCreateHost`，由日历界面与桌面挂件快捷入口共用的 `ModalBottomSheet` 承载；标题与起止时间预览在上，右侧 62% 为非全宽数字拨盘，左侧 38% 纵排「全天 / 日期 / 时长」，1–3 本日历以带色点胶囊直接露出；支持拨盘、标题输入、全天三种工作区，草稿与一次性成功事件由按会话隔离的独立 `ViewModelStore` 管理。
- **新增测试**：`SyncCoordinatorTest`、`ForegroundSyncPolicyTest`、`QuickCreateSessionsTest`、`CalendarInteractionsTest`，并扩充 `DefaultSyncEngineTest`、`DefaultCalendarDiscoveryTest`、`RepositoriesTest`、`CalendarHeaderTest`、`QuickCreateStateTest` 与 `SettingsCodecTest`。

### Changed
- **账户向导与同步引擎共用同一 CalDAV 发现链**：修正 `calendar-home-set` 查询命名空间为 `urn:ietf:params:xml:ns:caldav`，统一配置子路径与源根 `well-known` 双候选、Depth 1 失败回退 Depth 0、仅同源重定向、相对 `href` 相对最终落地地址解析，401 / 407 立即终止而 403 继续尝试其他路径；远端权限改为 `WRITABLE / READ_ONLY / UNKNOWN` 三态，未知时已有日历保留原只读设置、新日历保守只读，本地「只读」始终优先。
- **按日历记录拉取结果**：区分 `Pulled / VerifiedUnchanged / Failed / InvalidTarget`，非法远端地址不再计为成功；发现路径受限但已有日历全部同步成功时仅给出「已有日历已同步，未能检查新增日历」的非阻断提示，顶栏不再标红。
- **跨日历移动保护**：第二步（删除源日历旧资源）未完成时，源日历全量拉取不会重新导入待删除的旧资源；移动中途又删除了事件、且删除推送暂未成功时同样保护。
- **快捷创建拨盘态左列**：日期菜单中的今天 / 明天 / 后天使用短标签，窄列内菜单与日历胶囊超出宽度时单行省略；标题输入框在保存瞬间不再闪灰底。
- **顶栏胶囊统一**：视图切换与全部同步状态共用同一胶囊样式（等高 ≥32dp、圆形、14sp、16dp 图标、≥48dp 触控区），按实测宽度由完整文案降级为短标签再到图标，极窄屏或大字号下退化为两行布局，并补齐无障碍描述。
- 同步更新 `docs/REQUIREMENTS.md` 与 `docs/DESIGN.md`。

### Fixed
- **启动即提示「同步失败」**：发现阶段的非致命错误不再被计为同步失败；上一次失败状态不再跨启动无限期残留，回到前台即按策略自动同步或重试。
- **发现失败原因如实展示**：没有本地日历时若因服务器返回非 DAV 响应（如登录页）而发现失败，报告真实原因而不是「未发现可同步日历」；「重新发现日历」失败文案与账户向导统一（含 HTTP 状态码与跨源重定向提示）。
- **快捷创建空标题提示**：从拨盘态再次点击保存会重新聚焦并提示输入标题；同步设置页在离线重置后显示「已重置，等待联网」而不是自相矛盾的「尚未同步」。

### Removed
- **移除全屏快捷创建页 `QuickCreateScreen`**：功能由底部抽屉承接，`Routes.QUICK_CREATE` 深链契约保持不变。

## [0.3.1] - 2026-11-28

日历四视图视觉整合、悬浮冻结全天条、三日与单日完整农历月日、圆形「今」悬浮按钮，以及桌面挂件聚焦 2×2 / 4×2 规格与 4×2 完整日期显示。

### Added
- **完整农历月日与初一标识**：`LunarLabels` 与 `Lunar` 新增 `monthDayLabel` 与 `isFirstDay`（输出「十月二十」「冬月初一」「闰二月初三」等完整农历月日，并支持初一轻强调）。
- **4×2 宽卡完整日期投影**：`WidgetRow` 新增 `dateText` 与 `WidgetAgendaProjector.wideDateLabel`，在未来 7 天窗口内格式化为「今天」「明天」及具体日期 `M月d日`。
- **单元测试扩充**：在 `QuickCreateInputsTest`、`ProjectionsTest` 与 `AgendaWidgetTest` 补充完整农历月日、4×2 7 天窗口边界日期与 2×2 / 4×2 挂件规格断言。

### Changed
- **圆形「今」与 `+` 悬浮按钮整合**：全部四视图的按需「回到今天」`SmallFloatingActionButton` 统一为圆形「今」图标按钮，与下方圆形 `+` `FloatingActionButton` 风格协调一致。
- **单日 / 三天 / 周时间轴卡片化与表头整合**：时间轴视图统一嵌入 `CalSectionCard` 圆角卡片（对齐月视图表面层级与圆角高亮胶囊语言）；三日视图开启农历时展示完整农历月日（初一主色轻强调），单日顶栏副标题展示完整 `农历XX月XX`。
- **悬浮冻结全天任务条**：将单日 / 三天 / 周视图的全天与跨日任务从顶栏剥离为独立 `FloatingAllDayOverlay` 悬浮冻结浮层（与日期表头及时间列对齐，通过 `onSizeChanged` 动态预留顶部净空避免遮挡零点日程，超过 3 行支持点击展开/收起）。
- **4×2 宽卡完整日期胶囊**：4×2 宽卡事件行显示完整日期胶囊（「今天」主色轻强调、「明天」与后续具体日期 `M月d日`，最多覆盖 7 天），2×2 保留 `+N` 紧凑角标；同步更新 `REQUIREMENTS.md`、`DESIGN.md` 与 `TODO.md`。

### Removed
- **移除 2×3 桌面挂件与孤立旧文件**：移除 `Widget2x3Receiver`、`AgendaWidget.Variant.LARGE` / `AgendaWidget.LARGE`、`widget_label_2x3`、`calwidget_2x3_info.xml` 以及未编译的重复旧路径文件 `app/src/main/cn/vectory/calwidget/widget/AgendaWidget.kt`。

## [0.3.0] - 2026-11-28

桌面挂件与全应用交互体验整体升级：新增 4×2 宽卡挂件与纯净白底卡片、事件行标题前置与 `+N` 天数偏移角标、主视图按需「回到今天」悬浮按钮与月历整格矩形高亮、单行化完整编辑器与无边框备注，以及设置首页脱敏和账户密码留空保密改造。

### Added
- **4×2 宽卡桌面挂件**：新增 `Widget4x2Receiver`（`calwidget_4x2_info.xml`，`targetCellWidth=4`、`targetCellHeight=2`，`AgendaWidget.WIDE`），与既有 2×2 / 2×3 挂件共同响应日程与日历变更刷新。
- **按需「回到今天」悬浮按钮**：主界面仅在当前视图未显示今天或月视图未选中今天时，在右下角 `+` 悬浮按钮正上方平滑显示带今日数字的小型「回到今天」FAB（覆盖单日 / 三日 / 周 / 月全部四视图）。
- **新增单元测试**：在 `ProjectionsTest`、`AgendaWidgetTest`、`CalendarHeaderTest`、`EventTextTest`、`AccountFormTest` 与 `SettingsLabelsTest` 补充挂件时间偏移投影、按需回今天判定、紧凑提醒摘要、已保存账户密码留空指纹校验与设置首页状态脱敏测试。

### Changed
- **桌面挂件纯白卡片与标题前置版式**：所有桌面挂件改用纯净白色浅色底色（`#FFFFFF`，深色 `#151A24`）及对应 loading 占位，摆脱桌面壁纸泛红/泛暖染色；`WidgetRow` 拆出 `dayOffsetDays` 与 `timeText`，事件行改为「日历色点 + 单行标题在前 + 右对齐紧凑时间（明天 `19:00` 展示为 `[+1] 19:00`，跨天进行中定时展示 `进行中`）」。
- **月视图高亮与排版节奏**：月视图选中日期由小圆圈升级为整格圆角矩形填充高亮（选中今日实心主色、其余选中日浅填充+描边），收紧单元格内公历与农历间距并拉开周行间垂直间距。
- **单日 / 三天时间轴表头紧凑化**：单日视图省略顶栏下方重复日期表头（仅当有全天事件时显示全天条）；三天视图改为单行横向表头（星期 + 日期圆标 + 可选农历）；全天区统一紧凑单行胶囊，时间轴顶部增加 `10dp` 留白防止 `08` 刻度被裁切。
- **全局操作语法统一与详情页整理**：全应用顶栏与行级动作统一采用图标按钮（完整编辑器保存对勾、快捷创建完整模式图标、日历管理刷新图标、详情弹窗右上角编辑/删除/进入主应用图标）；干净已同步事件隐藏冗余「已同步」徽章，精简提醒摘要文案，并修复详情顶行两个 `weight(1f)` 竞争导致的徽章错位。
- **完整编辑器单行化与无边框备注**：将卡片内「日历 / 重复 / 提醒」多行胶囊整理为单卡片内三条单行下拉选择行（仅开启重复或自定义提醒时渐进展开子参数），并将「地点 / 备注」改为无内嵌边框的 `BasicTextField`（备注图标与首行对齐）。
- **设置首页脱敏、密码留空编辑与单行日历管理**：设置首页不再显示服务器明文 URL，改显示「未配置 / 已配置 / 已同步 / 已配置 · 同步异常」；账户页加载已有账户时不回填明文密码，留空代表不修改并在测试/保存时按需读取已保存凭据；日历管理合并为单组紧凑列表，前置颜色大圆点增加编辑角标，尾部以眼睛/锁图标替代冗长开关与「本地只读」说明，「恢复远端颜色」移入调色板弹窗内。

## [0.2.0] - 2026-11-28

整体 Material 3 视觉与交互优化：冷灰蓝多层 Surface 色阶与可选动态取色、紧凑月/周/单日四视图、Calvetica 风格底部直出数字拨盘、完整编辑器分组卡片化，以及 `USE_EXACT_ALARM` 静默尽力而为提醒策略。

### Added
- **统一 Material 3 设计系统**：在 `Theme.kt` 补齐冷灰蓝五级 Surface 容器色阶、`CalWidgetTypography`（等宽数字 `tnum`）与 `CalWidgetShapes`，新增 `DesignComponents.kt`（`CalSectionCard`、`CalInsetDivider`、`CalWidgetColors`、`calEventTonalStyle`）并在 `MainActivity` 启用 Edge-to-Edge 沉浸式状态栏与手势栏适配；同步调整 `window_background` 浅/深色启动底色避免冷启动闪烁。
- **动态取色开关**：`AppSettings` 与 `SettingsCodec` 新增 `dynamicColor`（默认关闭，保留品牌冷灰蓝主题），在「视图与外观」设置中支持开启 Android 14+ 壁纸动态取色（Material You），主应用与挂件悬浮卡片同步生效。
- **新增单元测试**：新增 `CalendarHeaderTest`（6 项，覆盖四视图标题及跨月/跨年 ISO 周数）、`QuickCreateStateTest`（5 项，覆盖入口智能焦点、拨盘实时联动与空标题草稿交接）、`FullEditorLogicTest`（覆盖全天 `VALARM` 提醒回显与重复次数校验），并扩充 `SettingsCodecTest`、`EventTextTest` 与 `SettingsLabelsTest`；全量通过 `:core:test`、`:app:testDebugUnitTest` 与 `lintDebug`（0 警告）。

### Changed
- **单行顶栏、单按钮视图切换与右下角 FAB**：`CalendarTopBar` 收敛为单行 Material 3 `TopAppBar`，移除分段切换行、`<` `>` 翻页箭头与顶栏 `+` 按钮；右侧提供极简同步状态触发器、带今日数字的「今天」按钮、单按钮下拉视图切换菜单（`日 / 3日 / 周 / 月`）与设置入口；新建入口统一迁至右下角 M3 `FloatingActionButton`。
- **周/三日视图与时间轴美化**：周视图与三天视图去掉起止日期范围，改显示 `YYYY年M月` + 全年 ISO 周数 `第W周`；时间轴表头改为单字星期（`一…日`）+ 日期圆标纵向两行紧凑排布，消除 7 列周视图折行；增加今日列微弱高亮与纵横网格线，日程块与全天条升级为柔和 Tonal 底色 + 左侧 3dp 色条，并补充底部 FAB 滚动留白。
- **月视图空间重分配**：月历网格装入 `CalSectionCard` 并改用单字星期表头与紧凑固定行高（含农历 `50dp` / 无农历 `40dp`），释放 50% 以上屏幕高度给下方单日日程卡片列表；去掉列表头冗余「新建」改显示日程数量角标，翻月后若原选中日不在新网格则自动选中新月首日。
- **Calvetica 风格快捷新建**：移除嵌套 `ModalBottomSheet` 拨盘弹窗与二级「确定」按钮，在底部手触热区直接常驻内嵌 `EmbeddedTimeKeypad`（4×3 圆角键帽）并固定底端「保存日程」按钮；从 FAB 或挂件 `+` 打开直接露出拨盘，从时间轴空白格进入自动聚焦标题唤起输入法，按「下一项」/点击时间区/收起输入法无缝切回拨盘；有效数字敲击即时刷新上方大号起始时间与结束预览。
- **完整编辑器与详情页卡片化**：`FullEditorScreen` 升级为 `TopAppBar` 固定「保存」与 4 张分组 `CalSectionCard`，自定义提醒「提前分钟数」输入框改为仅在选中「自定义」时动态展开；`EventDetailContent` / `EventDetailSheet` 统一信息卡片与 `errorContainer` 冲突/错误面板，挂件悬浮卡片同步接入主题与动态取色及点遮罩关闭。
- **提醒权限升级与设置页重构**：`AndroidManifest.xml` 改用日历专属安装权限 `USE_EXACT_ALARM`（移除需手工授权的 `SCHEDULE_EXACT_ALARM` 及防御性 `tools:node="remove"`），`ReminderScheduler` 与 `ReminderReceiver` 共用 `scheduleExactOrBestEffort` 静默降级至 `setAndAllowWhileIdle` 尽力而为；`HyperOsPermissionCard` 去掉精确闹钟检查与红色告警叹号，仅在未开通知时温和提示，其余省电与自启动引导默认折叠；全套 6 个设置页面统一改用 `CalSectionCard` 分组卡片与内缩分隔线。

### Fixed
- 修复月视图选中日日程排序倒置（`allDay` 布尔升序将全天事件排在定时事件后面）的问题，改为全天事件置顶。
- 修复 `FullEditorViewModel` 新建日程保存后因 `eventId` 为空导致无法触发 `onSaved` 返回回调、全天事件编辑时 `当天 09:00` / `前一天 21:00` 提醒丢失、编辑切换全天开关丢默认提醒，以及自定义提醒分钟数回显固定为 90 分钟与重复次数无法清空重输的缺陷。
- 修复 `WidgetQuickCreateActivity` 挂件浮层呼出输入法多出导航栏间隙、`singleInstance` 未覆写 `onNewIntent`、`WidgetEventDetailActivity` 双重背景压暗、跳转「完整模式」覆盖 `DraftHandoff` 丢失日期/时间、以及空态点击未对齐拨盘直出入口的问题。
- 修复 `TimelineView` 01:00 多余重绘横线、`HyperOsPermissionCard` 误用电池白名单状态伪装 HyperOS 自启动状态、以及 `CalendarColors.parse` 非法 6 位色值 `!!` 空指针隐患。

## [0.1.0] - 2026-11-28

首版：面向 HyperOS 4 的个人 CalDAV 日历与桌面挂件应用，完成 REQUIREMENTS / DESIGN 中 M0–M7 全部里程碑。

### Added
- M0：Gradle 9.8.2 / AGP 9.4.1 / Kotlin 2.4.21 / Hilt 2.60.1 多模块工程骨架，`build-logic` 约定插件 `calw-jvm-library`
  （`jvmToolchain(21)` + `JvmTarget.JVM_17`），`:core`（纯 JVM）与 `:app`（Compose 占位壳，`cn.vectory.calwidget`）。
- M0：`core/model` 同步词汇表（`SyncStatus`、`OutboxOpKind`）与 sqlite-jdbc 存储引擎冒烟测试。
- M1：`:core` 领域内核——领域模型（`Account`/`Calendar`/`Event`/`OutboxEntry`/`EventDraft`）、无损 RFC 5545 解析与外科编辑引擎
  （行级保留、75 字节 UTF-8 折行、DTEND/DURATION 互斥清理、VALARM 全量读写、TZID 回退链）、RRULE/RDATE/EXDATE/RECURRENCE-ID
  展开引擎与中文规则摘要、SQLite DDL/迁移/Outbox 合并状态机/仓储层（事务内重生成 ICS、远端写入保护矩阵、三类冲突消解）、
  快捷创建时间键盘解析、重叠分栏排布、挂件议程投影、提醒规划、月历网格与农历标签。
- M2：CalDAV 客户端与双向同步引擎——`OkHttpCalDavClient`（同源重定向守卫、凭据不出源、PUT/DELETE 仅跟随 307/308）、ETag/href 规范化、
  `DefaultCalendarDiscovery`（well-known → principal → home-set 链路、Depth 1 退回、连通性/认证/TLS/路径错误分类）、`IcsSemantic` 语义等价比对、
  `DefaultSyncEngine`（推送 outbox 优先、CREATE 412 自愈、UPDATE/DELETE 412 分叉与冲突消解、跨日历 MOVE 两阶段与降级清理、指数退避；拉取按日历隔离，
  ctag 捷径 + sync-collection + 403/409/412 全量对账 + calendar-query 时间窗退回，脏行/出错删除受保护）、`SyncCoordinator`；MockWebServer 假 Radicale 场景测试。
- M3：Android 存储与设置页——`AndroidSqlDatabase`（WAL + 外键 + 共享 DDL/迁移，损坏时不删库）、`EncryptedCredentialStore`（Android Keystore）、`SettingsRepository`（DataStore，
  纯 `SettingsCodec` 可单测）、`HourlySyncWorker` + `SyncScheduler`（每小时、联网约束、退避重试）、Hilt `AppModule` 与 `AppGraph` 服务定位；
  设置首页、账户页（服务器地址/用户名/密码可见性切换、「测试连接并发现日历」连通性/认证/TLS/路径诊断）、日历管理页（显隐、本地只读、14 色调色板、恢复远端颜色、重新发现）、
  新建默认值页、视图页、同步页（上次同步状态、立即同步、带确认的全量重同步）、「提醒与后台权限自检卡」。
- M4：主应用四视图——单日 / 三天 / 周时间轴（全天区、重叠分列 `OverlapLayout`、跨午夜切割、当前时间线、空白格预填）与月视图（农历副标题、色点、`+N`、当日列表），
  顶栏同步状态指示器（已同步时间 / 同步中 / 待上传 / 冲突红点），`EventDetailSheet` 查看模式（先看后改、只读日历隐藏编辑/删除、重复事件仅删本次/整个系列）与
  `ConflictResolutionSheet`（保留本地覆盖远端 / 采用远端 / 另存为副本）；Compose Navigation 深链（`calwidget://` 供挂件与通知直达）。
- M5：快捷创建弹窗（方案 A）与完整编辑页——`QuickTimeInputParser` 驱动的内置 0–9 键盘、全天开关、≤3 平铺日历 / >3 下拉、默认日历与默认提醒来自设置、
  跨午夜提示、「完整模式」带草稿切换；完整编辑页支持跨日历移动、重复规则 v1、未知 RRULE 原样保留、位置/备注、删除本次（EXDATE）/ 整个系列。
- M6：Glance 2×2 / 2×3 议程挂件（`SizeMode.Responsive`、去过去投影 + `+K`、无账户/无日程文案、点击 `+`/行/空白分别拉起快捷创建卡/详情卡/主应用）、
  `WidgetRerenderScheduler`、`ReminderScheduler` 链式 `setExactAndAllowWhileIdle` + 高优先级通知 + 「10 分钟后再提醒」、开机/时间/时区/精确闹钟权限变更重排、
  `HyperOsPermissionCard`；release 混淆保留规则（Glance / WorkManager / kotlinx-serialization）。
- M7：全量回归与 Release 打包验证——`:core:test` 357 / `:app:testDebugUnitTest` 51 / `lintDebug` 0 问题；R8 release APK 通过 `release_assert_apk.sh`
  （签名证书指纹钉定、`cn.vectory.calwidget`、`arm64-v8a` 单 ABI）；`emulator-5554` 对接本机 Radicale 完成发现 / 同步 / 编辑 / 创建 / 挂件 / 提醒实测，
  期间修复时间轴刻度与列宽、月视图相邻月色点、重复选项换行、挂件「+」默认时间、稍后提醒通知残留等问题。
- 工程纪律：release 签名 fail-loud 门禁（统一共享密钥，凭据缺失即构建失败，绝不回落 debug key）。
- 发版流程：`scripts/release_build.sh`（本地构建 + 完整验证门禁 + 归档 + tag + 可选 Gitea 发布，学习自 dshdroid），
  `scripts/release_assert_apk.sh` 产物断言，`scripts/release-blockers.txt` 阻断清单与 `scripts/release-version-history.txt`
  版本历史基线；版本号经 `CALW_VERSION_NAME` 注入，详见 [docs/RELEASE.md](docs/RELEASE.md)。
