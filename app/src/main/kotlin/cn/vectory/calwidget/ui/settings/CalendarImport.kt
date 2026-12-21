package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.sync.CalendarDiscoveryMerger

/** 发现结果 → 本地 `calendars` 行（docs/REQUIREMENTS.md §2：显隐默认开、本地只读 = 远端不可写、颜色继承远端）。 */
object CalendarImport {

    /** 日历显示名：远端 displayname，缺失时退回 href 末段。 */
    fun displayNameOf(discovered: DiscoveredCalendar): String = CalendarDiscoveryMerger.displayNameOf(discovered)

    /**
     * 发现结果 → 本地行；启用通道按新行默认矩阵推导（[Calendar.channelsForNewRow]，与同步发现共用同一公式：
     * VEVENT / BOTH / ABSENT 仅开日程，VTODO_ONLY 仅开待办，其余两者都关；兼容位 OFF）。只用于尚未入库的新行。
     */
    fun toCalendar(discovered: DiscoveredCalendar, sortOrder: Int, nowMs: Long): Calendar =
        CalendarDiscoveryMerger.newRow(discovered, sortOrder, nowMs, suiteEvents = true, suiteTodos = true)

    /**
     * 仅保留远端尚未入库（按 href 判定）的日历；已有日历的本地设置一律保留。
     * [excludeHrefs] 是仍有未决创建意图的同源路径（规范路径比较，忽略尾斜杠）：普通导入不得吞掉该意图，一律跳过。
     */
    fun newOnly(discovered: List<DiscoveredCalendar>, existingHrefs: Set<String>, excludeHrefs: Set<String> = emptySet()): List<DiscoveredCalendar> {
        val excluded = excludeHrefs.map { it.trimEnd('/') }.toSet()
        return discovered.distinctBy { it.href }.filter { it.href !in existingHrefs && it.href.trimEnd('/') !in excluded }
    }

    /**
     * 把发现结果中尚未入库的日历写入 [repository]（同步 SQLite 访问，调用方须在 IO 线程）。返回新增数量。
     * 已存在的日历不做任何修改，本地覆盖项（显隐 / 本地只读 / 颜色）保持不变。
     * 调用方应把当前待决创建意图的 href（`AppSettings.pendingTodoListCreate?.href`）作为 [excludeHrefs] 传入：
     * 该路径只能由清单管理按验证后的证据登记，普通导入一律跳过。
     */
    fun importNew(
        repository: CalendarRepository,
        discovered: List<DiscoveredCalendar>,
        nowMs: Long,
        excludeHrefs: Set<String> = emptySet(),
    ): Int {
        val existingHrefs = repository.list().map { it.remoteUrl }.toSet()
        val fresh = newOnly(discovered, existingHrefs, excludeHrefs)
        fresh.forEachIndexed { index, calendar -> repository.upsert(toCalendar(calendar, existingHrefs.size + index, nowMs)) }
        return fresh.size
    }
}
