package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.DiscoveredCalendar
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.caldav.RemoteCalendarPermission
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.CalendarColor
import cn.vectory.calwidget.core.storage.CalendarRepository
import java.util.UUID

/**
 * 发现结果 → 本地 `calendars` 行的唯一合并入口（同步引擎、设置页重新发现、保存账户共用）。
 *
 * 新行按服务器宣告与全局套件类别开关推导通道；既有行只刷新远端展示元数据并合并声明/兼容位，仅从未由用户分类
 * （`channel_revision == 0`）的行跟随宣告与类别开关自动修正通道，冻结行（`remote_missing = 1`）只刷新远端颜色。
 * 仍有未决创建意图的同源路径一律跳过，避免普通发现吞掉意图。
 */
class CalendarDiscoveryMerger(
    private val calendars: CalendarRepository,
    private val origin: () -> String,
) {
    sealed interface Outcome {
        data class Added(val calendar: Calendar) : Outcome
        data class Updated(val calendar: Calendar) : Outcome
        data class SkippedPending(val href: String) : Outcome
    }

    fun merge(
        collection: DiscoveredCalendar,
        sortOrder: Int,
        nowMs: Long,
        suiteEvents: Boolean,
        suiteTodos: Boolean,
        pendingHref: String? = null,
    ): Outcome {
        if (pendingHref != null && samePath(collection.href, pendingHref)) {
            return Outcome.SkippedPending(collection.href)
        }
        val existing = findExisting(collection.href)
        val observed = Calendar.DeclaredComponents.fromStorageKey(collection.declaredComponents.storageKey)
        if (existing == null) {
            val row = newRow(collection, sortOrder, nowMs, suiteEvents, suiteTodos)
            return Outcome.Added(calendars.upsert(row))
        }
        val merged = Calendar.mergeDeclared(existing, observed)
        val rediscovered = calendars.updateDiscoveredMeta(
            id = existing.id,
            displayName = collection.displayName ?: existing.displayName,
            remoteColor = collection.color?.let(CalendarColor::fromCalDav) ?: existing.remoteColor,
            remoteReadonly = when (collection.permission) {
                RemoteCalendarPermission.UNKNOWN -> existing.remoteReadonly
                RemoteCalendarPermission.READ_ONLY -> true
                RemoteCalendarPermission.WRITABLE -> false
            },
            declaredComponents = merged.declaredComponents,
            todoCompat = merged.todoCompat,
        ) ?: existing
        var latest = rediscovered
        if (latest.channelRevision == 0L && !latest.remoteMissing) {
            val decision = Calendar.channelsForUnclassified(
                latest,
                merged.declaredComponents,
                suiteEvents,
                suiteTodos,
            )
            if (decision.eventsEnabled != latest.eventsEnabled || decision.todosEnabled != latest.todosEnabled) {
                latest = calendars.applyAutoChannelFlags(latest.id, decision.eventsEnabled, decision.todosEnabled) ?: latest
            }
        }
        return Outcome.Updated(latest)
    }

    private fun findExisting(href: String): Calendar? =
        calendars.getByRemoteUrl(href)
            ?: calendars.list().firstOrNull { samePath(it.remoteUrl, href) }

    private fun samePath(a: String, b: String): Boolean {
        val serverUrl = origin()
        val ca = HrefNormalizer.canonicalize(a, serverUrl) ?: a.trim()
        val cb = HrefNormalizer.canonicalize(b, serverUrl) ?: b.trim()
        return ca.trimEnd('/') == cb.trimEnd('/')
    }

    companion object {
        /** 日历显示名：远端 displayname，缺失时退回 href 末段。 */
        fun displayNameOf(discovered: DiscoveredCalendar): String {
            discovered.displayName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            return discovered.href.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() } ?: "日历"
        }

        /** 构造尚未入库的日历行；启用通道按新行默认矩阵与全局套件类别开关推导，只用于新行。 */
        fun newRow(
            discovered: DiscoveredCalendar,
            sortOrder: Int,
            nowMs: Long,
            suiteEvents: Boolean,
            suiteTodos: Boolean,
        ): Calendar {
            val declared = Calendar.DeclaredComponents.fromStorageKey(discovered.declaredComponents.storageKey)
            val channels = Calendar.channelsForNewRow(declared, suiteEvents, suiteTodos)
            return Calendar(
                id = "cal-" + UUID.randomUUID(),
                accountId = Account.SINGLE_ACCOUNT_ID,
                remoteUrl = discovered.href,
                displayName = displayNameOf(discovered),
                remoteColor = CalendarColor.fromCalDav(discovered.color),
                localColor = null,
                isVisible = true,
                isLocalReadonly = discovered.permission == RemoteCalendarPermission.READ_ONLY,
                remoteReadonly = !discovered.remoteWritable,
                supportsSyncToken = discovered.syncToken != null,
                ctag = null,
                syncToken = null,
                sortOrder = sortOrder,
                updatedAtMs = nowMs,
                declaredComponents = channels.declaredComponents,
                eventsEnabled = channels.eventsEnabled,
                todosEnabled = channels.todosEnabled,
                todoCompat = channels.todoCompat,
            )
        }
    }
}
