package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.caldav.RemoteCalendarPermission
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.storage.CalendarRepository
import java.util.UUID

/** 发现结果 → 本地 `calendars` 行（docs/REQUIREMENTS.md §2：显隐默认开、本地只读 = 远端不可写、颜色继承远端）。 */
object CalendarImport {

    /** 日历显示名：远端 displayname，缺失时退回 href 末段。 */
    fun displayNameOf(discovered: DiscoveredCalendar): String {
        discovered.displayName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return discovered.href.trimEnd('/').substringAfterLast('/').ifBlank { discovered.href }
    }

    /** 发现结果 → 本地行；启用通道按服务器宣告能力推导（[Calendar.defaultEventsEnabled] / [Calendar.defaultTodosEnabled]）。 */
    fun toCalendar(discovered: DiscoveredCalendar, sortOrder: Int, nowMs: Long): Calendar {
        val declared = Calendar.DeclaredComponents.fromStorageKey(discovered.declaredComponents.storageKey)
        return Calendar(
            id = UUID.randomUUID().toString(),
            accountId = Account.SINGLE_ACCOUNT_ID,
            remoteUrl = discovered.href,
            displayName = displayNameOf(discovered),
            // CalDAV 的 #RRGGBBAA 写法在入库前转成存储约定 #RRGGBB / #AARRGGBB。
            remoteColor = CalendarColor.fromCalDav(discovered.color),
            localColor = null,
            isVisible = true,
            isLocalReadonly = discovered.permission == RemoteCalendarPermission.READ_ONLY,
            remoteReadonly = !discovered.remoteWritable,
            supportsSyncToken = discovered.syncToken != null,
            // 不带入发现时的 ctag / sync-token：本地尚无任何数据，首次同步必须完整拉取（引擎以「token 已存在且未变」为跳过条件）
            ctag = null,
            syncToken = null,
            sortOrder = sortOrder,
            updatedAtMs = nowMs,
            declaredComponents = declared,
            eventsEnabled = Calendar.defaultEventsEnabled(declared),
            todosEnabled = Calendar.defaultTodosEnabled(declared),
        )
    }

    /** 仅保留远端尚未入库（按 href 判定）的日历；已有日历的本地设置一律保留。 */
    fun newOnly(discovered: List<DiscoveredCalendar>, existingHrefs: Set<String>): List<DiscoveredCalendar> =
        discovered.distinctBy { it.href }.filter { it.href !in existingHrefs }

    /**
     * 把发现结果中尚未入库的日历写入 [repository]（同步 SQLite 访问，调用方须在 IO 线程）。返回新增数量。
     * 已存在的日历不做任何修改，本地覆盖项（显隐 / 本地只读 / 颜色）保持不变。
     */
    fun importNew(repository: CalendarRepository, discovered: List<DiscoveredCalendar>, nowMs: Long): Int {
        val existingHrefs = repository.list().map { it.remoteUrl }.toSet()
        val fresh = newOnly(discovered, existingHrefs)
        fresh.forEachIndexed { index, calendar -> repository.upsert(toCalendar(calendar, existingHrefs.size + index, nowMs)) }
        return fresh.size
    }
}
