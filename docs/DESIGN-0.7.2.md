# CalWidget 0.7.2 设计与验收

0.7.1 已获用户确认可以打开。本次 patch 解决三个可见问题：挂件使用所属日历的颜色、两种规格的日期与时间各自对齐、主界面从年月标题选年选月。发布构建另移除 APK 内的 VCS 元数据。本文为待实现设计，基线见 [需求 §3、§5](REQUIREMENTS.md)、[总体设计](DESIGN.md) 和 [0.7 架构 §E](ARCHITECTURE-0.7.md)。

## 1. 颜色从哪里来

| 环节 | 0.7.1 的实际行为 | 对本次诊断的意义 |
|---|---|---|
| 集合发现 | `core/caldav/DefaultCalendarDiscovery.kt` 的 `CALENDAR_PROPS_PROPFIND` 同时请求 CalDAV 和 Apple iCal 命名空间的 `calendar-color`。home-set 列表和用户直填集合路径复用该请求。`DavXml.kt` 仅合并 2xx propstat，按 local name 取首个非空属性。 | 404 占位不参与。若同名属性有多个非空值，当前取文档顺序第一项。 |
| 解析 | 发现阶段 `Listing.calendars()` → `normalizeCalendarColor` → `CalendarColor.fromCalDav`。已支持有无 # 的 3/4/6/8 位十六进制，远端八位按 RRGGBBAA 丢弃末两位。 | `#18A45C80` 已会得到不透明的绿。可从代码确定的缺口是 `red` 等名称解析为 null。 |
| 首次及后续写入 | 向导 `CalendarImport.importNew/toCalendar` → `CalendarRepository.upsert`。同步 `DefaultSyncEngine.upsertDiscoveredCalendar` 新建走 upsert，已有行走 `updateRemoteMeta`。两入口均再调用幂等的 fromCalDav。SQL 实际写 `calendars.remote_color`，`Rows.kt` 读回。已有行接到缺失或无效远端值会沿用旧色，同步更新不写 local_color。 | 新建时缺色会得到默认蓝；改了服务端颜色应运行同步阶段 A，单独重复执行向导导入会跳过已存在集合。 |
| 快照与行 | `SeriesRepository.query` → `AgendaRead.calendars[id.seriesKey.calendarId]` → `WidgetAgendaProjector.projectAll` 的可见日历 → `AgendaRow.from` → `AgendaVariant.display` → 工厂快照。当前 effectiveColor 优先 localColor，其次 remoteColor，最后品牌蓝。 | 本地覆盖可遮住成功同步的远端色。现实现中损坏但非 null 的本地值也遮住有效的远端值。 |
| 绘制 | 实际资源是 `widget_agenda_item.xml`。色点是 7dp 白色椭圆 ImageView，`AgendaListFactory.getViewAt` 每个正常行设置 VISIBLE 和 image tint。选择器里的彩点来自静态预览资源。 | Android 14 的 setImageTintList 已标注 RemotableViewMethod。仅凭反馈无法判定 HyperOS 是否重放了 tint，也无法区分旧缓存、远端未给颜色或本地覆盖。应比对设置、主界面、宿主三处同一日历。 [Android 14 ImageView 源码](https://android.googlesource.com/platform/frameworks/base/+/android-14.0.0_r1/core/java/android/widget/ImageView.java) |

### 规范化契约

RFC 7986 §5.9 规定的是 iCalendar 的文本属性 COLOR，引用 CSS3 颜色名。Apple 的 DAV 集合属性与 ICS 组件属于不同数据层。本 patch 将 CSS3 具名 RGB 当作集合属性的兼容输入，事件 ICS 内容仍原样交给既有引擎。 [RFC 7986 §5.9](https://datatracker.ietf.org/doc/html/rfc7986#section-5.9) · [W3C CSS Color 3 §4.3](https://www.w3.org/TR/css-color-3/#svg-color)

在 `core/model/CalendarColor.kt` 集中保留三个纯函数契约，以 Long 表示无符号 32 位 ARGB。规范色一经写出，再过导入或同步得到相同值。

| 入口及样例 | 结果 | 规则 |
|---|---|---|
| fromCalDav("  ReD  ")、fromCalDav("DarkSlateGrey") | #FF0000、#2F4F4F | trim 后按 ASCII 名称大小写无关查 CSS3 完整具名 RGB 常量表，含 gray/grey、aqua/cyan 等别名。表随源码，无运行时下载。 |
| fromCalDav("#18a45c80")、fromCalDav("18A45C00") | #18A45C | 远端 alpha 一律丢弃，00 也产生可见色点。 |
| fromCalDav("F0A")、fromCalDav("#F0A0")、fromCalDav("#18a45c") | #FF00AA、#FF00AA、#18A45C | 保留已有简写及无前缀输入；十六进制逐位限 ASCII 0–9 / A–F / a–f。带 # 只走 hex。 |
| fromCalDav(null / 空白 / transparent / currentColor / #red / +12345 / 非 ASCII 数字 / 其他未知文本) | null | 字面 RGB 缺失或不合法交给调用方处理；禁用依赖设备主题、Locale 或 Android 的颜色解析。 |
| 新增 parseStoredArgbOrNull("#8018A45C")、parseStoredArgbOrNull("18a45c") | 0x8018A45C、0xFF18A45C | SQLite 已存 8 位值依 Android AARRGGBB 解释并保留 alpha。只接收 6/8 位十六进制，其他返回 null。 |
| parseArgb(null / 非法存储值) | 0xFF2F6BFF | 既有便捷入口委托 nullable 解析再补默认值。 |

`Calendar.kt` 的 effectiveColor 改为取第一个**有效**存储值（local、remote、DEFAULT_HEX），保留既有字符串接口；将该选择提为 `CalendarColor.effectiveHex(local, remote)` 供设置页 DTO 共用。无需更改 schema 或猜测旧八位值的字节序。历史行因颜色名而缺色时，下一次成功发现即回填；无网络沿用本地快照。设置页保留原始 local 字段供「恢复日历颜色」判定。

`ui/common/Colors.kt`、`ui/settings/ColorPalette.parseColor` 和 `SettingsComponents.calendarColor` 只适配 core 函数。设置日历行与调色板当前色均用同一个 effectiveHex，隐藏日历的禁用态透明度仅用于 UI。月、周、列表、编辑器和提醒已经使用日历的 effectiveColor。验收时用同一 ARGB 比对各处的基础色，禁止按事件标题、顺序或 UID 派色。

为覆盖宿主 tint 重放的不确定性，本次选用确定的绘制路径：`AgendaRow.from` 把 effectiveColor 解析一次并保存 dotArgb，`display` 原值传递；工厂从 `@dimen/widget_dot_size` 求 px，用透明 ARGB_8888 小位图画抗锯齿实心圆，按每行 `setImageViewBitmap` 直接送像素。运行时 ImageView 取消白色 src/tint，保留指定大小和 fitCenter；静态预览继续使用示例 drawable。缓存限工厂内少量 (px, argb) 的 LRU（例如 32 个），滚动取图不重复分配相同色，不缓存全行位图，工厂销毁释放引用。设置色更新、同步后刷新、行复用都用当前快照覆盖图片。这一选择也让测试可直接核对圆心像素；真机根因仍待对照样本。

## 2. 挂件日期、时间两栏

保持 `WidgetAgendaProjector` 的七日半开窗口、排序、实例身份、Partial 与空态语义。`AgendaRow.from(entry, now, today, zone)` 用原有来源生成时间文案；`AgendaVariant.display(row)` 是唯一按规格选择标签的纯函数。`AgendaRowDisplay` 保留 title、dotArgb、ongoing，提供 `dateText: String?`、`timeText: String`、`dateStyle: NONE | BADGE | TODAY | DAY`，取代 badge、capsule、capsuleToday。服务只绑定这些字段。样例中的第 N 天按投影的本地展示日期计算。

| 场景 | SMALL 日期 | WIDE 日期 | 两规格时间 |
|---|---|---|---|
| 今天 09:30 开始，含当天已经开始的事件 | null，保留空栏 | 今天 | 09:30 |
| 昨天开始仍进行的定时事件 | null | 今天 | 进行中 |
| 今天可见的全天事件（含跨日全天） | null | 今天 | 全天 |
| 明天 14:30 | +1 | 明天 | 14:30 |
| 第 2–6 天全天或定时 | +N | M月d日 | 全天或 HH:mm |

继续由 ongoing 控制标题加粗、时间强调。WIDE 行优先 row.dateText，缺失时沿用既有今天或 +N 的兼容回退。SMALL 不显示今天的角标背景。空标题沿用既有占位。

**共用行结构。** `widget_agenda_item.xml` 使用水平 LinearLayout，子项依次为色点、单行末尾省略标题（0dp + weight=1）、固定宽日期 FrameLayout、固定宽时间 FrameLayout。日期框里的三个样式 TextView 互斥，wrap_content、layout_gravity=end|center_vertical；时间框中两种 TextView 填满宽度，gravity=end|center_vertical，单行，数字用等宽数字特性 tnum。日期无字时仅隐藏框内文字。行根和两个栏的几何边界在同一规格内恒定，短文案靠各栏尾端。用 margin/padding 留白，控件均为 RemoteViews 支持的类型。

`values/dimens.xml` 参数与默认字号下的宽度预算如下。实现时用系统 sans-serif / medium 的实际字宽与整数像素进位复核；这里的 maxWidth 指可能显示的**最宽文本**，对 wrap_content 仅设 maxWidth 无法保证对齐。

| 尺寸（dp） | SMALL | WIDE | 推导 |
|---|---:|---:|---|
| widget_date_width_small / wide | 22 | 66 | 11sp，SMALL 取 +1…+6 最大宽约 14，两端各 4；WIDE 取所有 M月d日（含 12月31日）、今天、明天中最大宽约 48，两端各 6，加像素取整余量。 |
| widget_time_width | 40 | 40 | 12sp 普通/medium 中取 max(全部 HH:mm、全天、进行中)，3 个汉字约 36，两端各预留 2。 |
| widget_column_gap_small / wide | 2 | 4 | 仅两栏之间计一次间距，去掉旧胶囊独立 margin。 |
| widget_dot_size；标题前/后间距 | 7；3/2 | 7；7/6 | 右栏之外的可用宽度全部归标题。 |
| 内容左右 padding（每侧） | 6 | 14 | SMALL 原 14dp 会在 110dp 最小宽挤掉标题。WIDE 保留外框尺寸。 |

SMALL 110dp 时标题还可用 `110−12−7−3−2−22−2−40=22dp`，常规桌面宽度增加的部分全部给标题。WIDE 的 minResizeWidth 180dp 时仍有 22dp，250dp 时有 92dp。两栏保持单行；字号放大时在固定栏内用平台 TextView uniform autosize（给定可测的最小字号，例如 9dp、最大为原 11sp/12sp，控件高度有界，关闭 font padding）并保留完整 TalkBack 文案。21dp 行高、26dp 表头、4dp 间距与现有资源测试一致。在 1.0、1.3、2.0 字号与最窄宽度实测，不以截掉时间末位通过验收。

`AgendaWidgetRenderer.build` 按 variant 给外框 widget_content 设对应左右 padding（上下仍为原尺寸）。`AgendaListFactory.getViewAt/blankRow` 共用同一 layout ID；用 API 31+ `setViewLayoutWidthDimen` 按规格绑定日期栏宽；间距可放在额外的固定宽日期外框内作为末端 padding 或用 `setViewLayoutMarginDimen`，附加间距须与表中算式一致。所有运行时尺寸在两份 preview XML 中引用相同 dimen；样例覆盖今天无角标、未来角标、跨位数日期和不同时长文本。行 ID 稳定，getViewTypeCount=1，loading 用现有等高占位；越界空行清空标题、日期、时间、图片显隐与 fill-in，正常行逐项恢复，防止滚动换行串色或串点击。

浅色、深色、宿主 lens/壁纸效果均使用现有 XML 背景和 values / values-night 的字色、胶囊色。日历点来自同一 ARGB；切换主题无需在工厂内采样背景或重算主题色。宿主的放大、裁切和色彩处理通过桌面截图对照，不据模拟器推定 HyperOS 的实际效果。

## 3. 年视图是日期选择器

**入口与返回。** 月、周、列表的年月标题均可点击，两种自适应顶栏布局挂同一回调。标题和年页共用 `titleReferenceDate(mode, anchorDate)`：月和列表用 anchorDate，周沿用现有 topBarTitle 的 anchorDate.plusDays(3)，故跨年周看到的标题年份即初始浏览年份。年份夹在可选月份范围。年页左上显示单独年份（例如 2026），有返回按钮；页面内三列四行，每格仅「2月」「28天」这类月名与天数。小高度或大字可垂直滚动。隐藏原视图的事件、部分加载提示、FAB、模式/同步/设置操作。月、周、列表仍是原来的模式循环。

**数据接口。** 在 app 的 `ui/calendar/CalendarPaging.kt` 提取 `pageableMonths`（YearMonth.from(PagerEpoch.monthFor(0)) 到 YearMonth.from(PagerEpoch.monthFor(MONTH_PAGES-1))），与 `CalendarUiState.anchoredOn(MONTH,…)` 共用。当前是 2024-01 至 2063-12。既有 pageableRange(MONTH, weekStart) 含网格溢出格；week/list 还可落在 2023/2064，这些可阅读日期不能生成额外的可选月页。新纯函数 `yearMonths(year, bounds)` 返回 12 个 (YearMonth, lengthOfMonth(), enabled)，月份范围将来若非完整年，端年仍显示 12 格，只启用范围内月份。选择后用该月 1 日作 anchorDate、selectedDate，避免从 31 日跳入短月的歧义。

| 动作 | 状态与副作用 |
|---|---|
| 打开 | `CalendarUiState.yearPickerYear: Int?`，null 表示普通主界面。VM 的 openYearPicker 在主线程一次发布首年并保护原 mode、anchorDate、selectedDate、列表窗口。停止本屏 reloadJob、作废 reloadRevision，进入年页时 loading=false；清掉悬挂的「今」请求。已有弹窗先处理其自身返回。 |
| 横滑 | `YearPicker` 只接受年份、月份边界、翻年/选月/关闭回调。HorizontalPager 有限 pageCount = lastYear−firstYear+1（当前 40）；page→year=firstYear+page，以实际年份为 key。初次落页从保存的年份映射。beyondViewportPageCount=1，静止时仅本页及相邻两页，边缘自然只两页；不为所有年生成月份数组。每个组合页 remember(year,bounds) 生成 12 格；用 settledPage 报告落定年份，拖动取消不写入。年标题随可见页切换。 |
| 点月 | 仅接受当前会话、已落定页的有效月份；滑动中防误点。VM 在一次 update 中清空 yearPickerYear、anchoredOn(MONTH, month.atDay(1))、递增 pagerGeneration。随后只为目标月执行一次 reload；同模式也重建 Pager，旧页的回调无法改回旧锚点。避免顺次调用 setMode 再 showDate 所产生的双查询。 |
| 返回 | 顶栏返回和系统 BackHandler（按钮或边缘返回手势）调用同一 dismiss。返回原模式、阅读日和选中日。用 rememberSaveableStateHolder 保存临时卸载的普通页面的 Pager / LazyList 位置；普通内容使用原 key，取消时可复原，点月跳转时丢弃旧定位。退出后仅在此前有取消的加载、数据/设置/时区变化或无可用快照时合并补读一次。 |
| 配置重建 / 再入 | 旋转由 VM 跨配置持有。用 SavedStateHandle 保存会话年份、原模式及锚点/选中日和必要的列表定位标量，恢复后先夹范围再启动订阅；不序列化 AgendaRead。重进年视图按本次标题重新定位。 |

`CalendarScreen` 在组合 MonthPager/WeekPager/AgendaList **之前**分支，仅组合年页，避免用透明覆盖层让底层继续做投影。标题点击 Role.Button、合并语义、至少 48dp 命中区域，例「2026年12月，选择年份和月份」；年标题 heading、月按钮「2028年2月，29天，打开月视图」，边界禁用态可读。Pager 保留系统无障碍滚动操作，并提供中文「上一年／下一年」语义操作（边缘去掉对应方向）。年内使用 Pager 的水平手势动画；进出仅对新内容短淡入，遵守系统动画时长缩放，不用同时组成旧事件页的交叉淡变。系统边缘返回提交后关闭，取消手势保持同年。

**零事件读取的边界。** 单纯让 YearPicker 不接收 AgendaRead 仍不足以保证本屏没有查询。`CalendarViewModel.init` 的 settings/dataVersion/clockChanges、syncDiagnostics、syncCoordinator 状态以及 `CalendarScreen` 的 LifecycleResumeEffect 可触发 reload 或冲突/outbox 计数。将本屏请求汇入 VM 的刷新入口，按是否在年页决定立即执行或记录“退出后需刷新数据/计数”；年页期间收到更新仅合并失效标记。refreshSyncCounts 在提交 IO 前检查门控，先前已启动的 IO 通过取消及代次核对丢弃迟到结果，同步 SQLite 已在执行的语句可自然结束。设置的周首日变化按现有规则更新普通页状态。请求来自旧日历 Pager 时，`acceptsCallbacksFrom` 加上年页关闭条件；进入时递增回调代次（同时作为年页会话标识），取消后普通页持新代次回调。分开管理保存滚动位置的 key 与回调代次，选月时再丢弃原位置；年页落定/选月/dismiss 均须核对会话标识，防止前一次打开留下的落页回调改写新会话。列表的 prepare/commit/extend 也经同一条件；年页横滑、旋转、后台恢复均不新发起 series.query、事件、outbox 或日历表读取。此门控只约束主日历屏，系统后台同步、挂件、提醒各自继续工作。选月或返回后恢复普通页的正常刷新。 [Compose Pager 的惰性组合与落页状态](https://developer.android.com/develop/ui/compose/layouts/pager)

## 4. 实现文件的独占分工

以下 Kotlin 路径以 core 或 app 中的 `src/main/kotlin/cn/vectory/calwidget/` 为根，core 模块再进入 `core/` 包。测试路径平行置于对应模块 `src/test/kotlin`。A、B 可以并行合入。

| 所有者 | 文件及函数级工作 |
|---|---|
| sol A · 颜色 | core 的 `model/CalendarColor.kt`（fromCalDav、parseStoredArgbOrNull、parseArgb、effectiveHex；具名色常量表可独立 Css3NamedColors.kt）、`model/Calendar.kt`（effectiveColor）。app 的 `ui/settings/ColorPalette.kt`（parseColor）、`SettingsComponents.kt`（calendarColor）、`CalendarManagementScreen.kt`（行和 dialog 当前色）。发现/同步/SQL 原有写入路径复用。 |
| sol A · 挂件与构建 | app 的 `widget/AgendaRow.kt`（from、display、AgendaRowDisplay）、`AgendaListService.kt`（工厂 getViewAt/blankRow、色点位图）、`AgendaWidgetRenderer.kt`（build 的尺寸适配）；`app/src/main/res/layout/{widget_agenda_item,widget_preview_small,widget_preview_wide}.xml`、`res/values/dimens.xml`，按实际引用清理专属 widget_dot drawable。只在 `app/build.gradle.kts` 的 release 块设置 vcsInfo。 |
| sol A · 测试 | core 的 `model/CalendarColorTest.kt`、`caldav/DefaultCalendarDiscoveryTest.kt`、`sync/DefaultSyncEngineTest.kt`（与已有 FakeRadicale/JDBC 配合）；app 的 `ui/settings/{CalendarImportTest,ColorPaletteTest}.kt`、`widget/AgendaWidgetTest.kt`（含 WidgetDimensTest）。 |
| sol B · 主界面 | app 的 `ui/calendar/CalendarTopBar.kt`（HeaderTitle、TopBarCallbacks、topBarTitle）、`CalendarScreen.kt`（互斥分支、BackHandler、位置保存）、`CalendarPaging.kt`（月份边界、年份映射）、`CalendarViewModel.kt`（CalendarUiState、open/dismiss/settle/select、恢复、刷新门控及代次）、新增 `YearPicker.kt`（12 格与 Pager），`AgendaJump.kt` 在需要时补充取消请求。年页复用现有 Compose Foundation。 |
| sol B · 测试 | app 的 `ui/calendar/{CalendarPagingTest,CalendarHeaderTest}.kt`，新增 `YearPickerTest.kt` 覆盖纯日历运算和状态变迁，另以可计数的查询/计数回调覆盖与 VM 刷新入口相同的决策路径。 |
| 集成负责人 | 对照矩阵复核两组结果并执行总门禁；整理 CHANGELOG、完成的 TODO 和发布证据归集成者。两组无需修改依赖、series 引擎或彼此资源。 |

## 5. 测试矩阵与验收标准

| 层级 | 输入与动作 | 通过条件 |
|---|---|---|
| core JVM 颜色表 | 表驱动执行 §1 样例、全部 CSS3 名称/别名/规范 RGB 对照、空白与大小写、再次 fromCalDav；同一八位串分别送远端与存储入口 | 可复现地区分 RGBA 与 ARGB；坏本地值让有效远端生效，二者坏/空才回默认。 |
| core DAV + 真实 SQLite；app 导入单测 | 两命名空间、2xx 与 404、直接集合与 home-set；首次色为 red，随后集合变 #18A45C80，再缺失/非法，期间设置并清除本地覆盖；变色时不改 ctag | 读回 remote_color 从 #FF0000 变 #18A45C 后保留，local_color 只由本地操作改；同一次 AgendaRead 里两个不同日历的行按各自 id 取色。 |
| app JVM 行与资源 | §2 每行 × 两规格；同一 stableId 改色、换序、同名跨日历、隐藏日历、复用及越界空白；静态解析运行时及 preview XML 的列宽、gravity、可用控件与暗色资源引用 | 逐项核对 dateText、timeText、样式、dotArgb、实例 token、同宽资源；保住原七日投影、loading 占位与 partial/empty 回归。 |
| app JVM 年页 | 2024/2028 闰二月 29、2026 二月 28、四月 30、十二月 31，12 格顺序；首末年、跨年周、网格溢出、列表边缘；从三模式打开/取消/选月 | 首末页无越界，取消回原处，选月到对应 1 日且只触发一次目标月更新。连续开关、快速翻年、双击、旧回调、旋转重建均不会二次提交。 |
| app JVM 查询门控 | 用计数 fake 或 spy 在进入后记录 series/events/outbox 基线；连翻 10 年、模拟 resume/时区/同步完成、迟到的旧查询/列表 prepare 与 commit、恢复保存状态 | 新查询计数增量为 0，旧结果不能覆盖目标；取消后合并补读，点月只加载目标月。无数据库、无账户也能生成整年 12 个月份。 |
| 桌面与主界面体验 | 两规格、预览与运行时、最窄及正常宽、亮/暗、不同字号。长标题、全天/定时/跨午夜进行中；滚动后点击同一实例。另测标题进入、系统返回/取消手势、TalkBack、横滑与旋转 | 两栏左右边界在同规格截图中相同（取整容差 1px），短标签靠右，今天空栏不推挤时间，日期时间完整。色点圆心与同日历有效色一致，点行到正确详情。年页只有月份与天数，读屏能选月及翻年。 |

### 模拟器复现颜色与布局

1. 使用专用测试模拟器与 debug 包。0.7.1 与实现版分别执行同组用例，保留基线与结果截图。构建 `./gradlew :app:assembleDebug`，安装 `adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk`。debug 已放行 `10.0.2.2` 的 HTTP。
2. 宿主运行 `python3 /tmp/opencode/mockcaldav.py 8232`，debug 账户向导填 `http://10.0.2.2:8232/cal/` 和临时测试值，发现后同步。此脚本只有一个集合，原始色 #2F6BFF 恰等于默认蓝，所有事件理应同色。先在设置覆盖为橙色、观察主列表与两种挂件刷新，清除覆盖后再继续。
3. 在 /tmp 的脚本副本中，仅改 `Handler._propfind_cal` 返回的 calendar-color 文本，依次测试 `red`、`#18A45C80`、空/未知名；其中一轮改用 `xmlns:ical="http://apple.com/ns/ical/"` 及 `ical:calendar-color`。每次重启副本（同端口、同 href、同 ctag），执行手动同步，分别检查设置色块、主列表与桌面。旧版在新集合收到 red 时呈默认蓝，已有集合保留上次有效色；新版 red 应立即转红，下一轮为不透明绿，空/未知值继续绿。本地覆盖紫色时应一直显示紫，恢复远端后才显绿。
4. 需要核对持久化时，仅在**测试模拟器**用 Android Studio Database Inspector 连接 `cn.vectory.calwidget.debug` 的 calwidget.db，执行 `SELECT display_name, remote_color, local_color FROM calendars`，不提取帐号数据。若 SQL 和应用色块正确而挂件错，先看新快照的 dotArgb，再比对 `adb -s emulator-5554 exec-out screencap -p > /tmp/calwidget-072.png` 的纯色圆心（避开抗锯齿边缘）。新快照色正确但像素异常才将排查定位到宿主绘制；截图须来自桌面实际行。单集合反复改色验证刷新，多集合同时不同色由上述双日历测试覆盖。
5. 将两种挂件放到同一桌面，使用 mock 的今天全天、明天定时和长标题行；在临时 EVENTS 补一条昨天开始、明天结束的定时事件来稳定得到「进行中」。调整大小、上下滚动、切深色、从桌面重新打开应用及年页，记录 §5 的截屏和读屏结果。模拟器证据与用户在目标 HyperOS 桌面的复验分开记录。

### 构建与 APK 字节复核

`app/build.gradle.kts` 的 `android.buildTypes.release` 加入 `vcsInfo { include = false }`。本机 AGP 9.4.1 的 BuildType 定义了该 DSL。来源证明继续由发布脚本写入 annotated tag。实现交付前执行 `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`，附结果和 `git status --porcelain`。

下列步骤供实施通过门禁后的发布阶段使用。按 [发布流程](RELEASE.md) 用同版本 0.7.2、同源文件内容、工具链、签名与 Gradle 输入构建候选（脚本 --allow-dirty），在临时目录保留原候选 APK。获授权后由脚本在干净树构建归档。对两份**签名后**产物执行：

```bash
set -euo pipefail
candidate=/tmp/calwidget-072-candidate.apk
archive=release/CalWidget-0.7.2.apk
unzip -tqq "$candidate"
unzip -tqq "$archive"
for apk in "$candidate" "$archive"; do
    unzip -Z1 "$apk" | grep -Fx 'META-INF/version-control-info.textproto' && exit 1
done
# unzip -lv 的第 7 栏为 CRC-32；保留文件名、未压缩长度和 CRC
crc_list() {
    LC_ALL=C unzip -lv "$1" | awk '$7 ~ /^[[:xdigit:]]{8}$/ {
        n=$0; sub(/^([[:space:]]*[^[:space:]]+){7}[[:space:]]+/, "", n)
        print n, $1, $7
    }' | LC_ALL=C sort
}
crc_list "$candidate" > /tmp/calwidget-072-candidate.crc
crc_list "$archive" > /tmp/calwidget-072-archive.crc
test -s /tmp/calwidget-072-candidate.crc
test -s /tmp/calwidget-072-archive.crc
diff -u /tmp/calwidget-072-candidate.crc /tmp/calwidget-072-archive.crc
sha256sum "$candidate" "$archive"
cmp "$candidate" "$archive"
```

验收须两份均无该条目、条目名称/数量/长度/CRC 相同，且整包 SHA-256 相同、cmp 成功。只通过 CRC 时继续查 ZIP 顺序、压缩、时间戳、对齐和签名区差异。未达字节一致条件时保留两个样本与差异证据，待定位后再发布。
