package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.CalDavCredentials
import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.CalendarHome
import cn.vectory.calwidget.core.caldav.CollectionEvidence
import cn.vectory.calwidget.core.caldav.CollectionHttpException
import cn.vectory.calwidget.core.caldav.CollectionProbe
import cn.vectory.calwidget.core.caldav.CollectionRead
import cn.vectory.calwidget.core.caldav.CollectionScope
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository

/** 外部移除与本机发起的删除分开处理。所有入口仅对服务器执行读取。 */
internal class ExternalListReview(
    private val coordinator: SyncCoordinator,
    private val settings: TodoListSettings,
    private val accounts: AccountRepository,
    private val calendars: CalendarRepository,
    private val credentials: suspend () -> CalDavCredentials?,
    private val probe: CollectionProbe,
    private val isOnline: () -> Boolean,
) {
    private suspend fun account(): Account? {
        val creds = credentials() ?: return null
        return accounts.get()?.takeIf {
            it.serverUrl == creds.serverUrl && it.username == creds.username && !it.homeSetUrl.isNullOrBlank()
        }
    }

    private suspend fun <T> verified(block: suspend () -> T): T? = try {
        block()
    } catch (_: CalDavException) {
        null
    } catch (_: CollectionHttpException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun path(account: Account, home: CalendarHome, row: Calendar): String? {
        val parent = HrefNormalizer.canonicalize(home.url, account.serverUrl)?.trimEnd('/') ?: return null
        val path = HrefNormalizer.canonicalize(row.remoteUrl, account.serverUrl)?.trimEnd('/') ?: return null
        return if (path.isNotEmpty() && path.substringBeforeLast('/') == parent) "$path/" else null
    }

    private fun CollectionRead.gone() = this is CollectionRead.Http && response.code in setOf(404, 410)

    suspend fun detectLocked() {
        val prefs = settings.current()
        if (!prefs.todosServerSyncEnabled || !isOnline()) return
        val account = account() ?: return
        val rows = calendars.list().filter {
            it.accountId == account.id && it.todosEnabled && it.todosInitialized && !it.remoteMissing &&
                it.declaredComponents == Calendar.DeclaredComponents.VTODO_ONLY
        }
        if (rows.isEmpty()) return
        val home = verified { probe.verifyHome(account.homeSetUrl) } ?: return
        for (row in rows) {
            val href = path(account, home, row) ?: continue
            if (href in home.childHrefs || href == prefs.pendingTodoListCreate?.href) continue
            val read = verified { probe.read(probe.absoluteUrl(home.url, href)) } ?: continue
            if (read.gone() && calendars.markExternallyMissing(row, account.accountGeneration)) {
                coordinator.postListChange(row.id, false)
            }
        }
    }

    suspend fun remove(target: ListTarget, taskCount: Long): FrozenReview {
        var result = FrozenReview.UNAVAILABLE
        coordinator.runExclusive { result = reviewLocked(target, taskCount) }
        return result
    }

    suspend fun reviewLocked(target: ListTarget, removeCount: Long? = null): FrozenReview {
        if (!settings.current().todosServerSyncEnabled) return FrozenReview.DISABLED
        if (!isOnline()) return FrozenReview.OFFLINE
        val account = account() ?: return FrozenReview.CHANGED
        val row = calendars.get(target.calendarId) ?: return FrozenReview.CHANGED
        if (account.id != target.accountId || account.accountGeneration != target.accountGeneration ||
            row.accountId != account.id || row.remoteUrl != target.href || row.displayName != target.displayName ||
            row.isReadonly != target.readonly || !calendars.isExternallyMissing(row.id)) return FrozenReview.CHANGED
        val home = verified { probe.verifyHome(account.homeSetUrl) } ?: return FrozenReview.UNAVAILABLE
        val href = path(account, home, row) ?: return FrozenReview.CHANGED
        val url = verified { probe.absoluteUrl(home.url, href) } ?: return FrozenReview.UNAVAILABLE
        val read = verified { probe.read(url) } ?: return FrozenReview.UNAVAILABLE
        if (href !in home.childHrefs) {
            if (!read.gone()) return FrozenReview.UNAVAILABLE
            if (removeCount == null) return FrozenReview.EXTERNAL_ABSENT
            if (!calendars.removeExternalCopy(row, target.accountGeneration, removeCount)) return FrozenReview.BLOCKED
            coordinator.postListChange(row.id, false)
            return FrozenReview.REMOVED
        }
        if (removeCount != null || read !is CollectionRead.Found) return FrozenReview.CHANGED
        fun matches(e: CollectionEvidence?) = e != null && e.href == href && e.isCalendar &&
            e.scope == CollectionScope.ONLY && e.displayname == row.displayName && !e.readonly
        if (!matches(read.evidence)) return FrozenReview.DIFFERENT
        val summary = verified { probe.members(url) } ?: return FrozenReview.UNAVAILABLE
        val members = summary.inventory ?: return FrozenReview.UNAVAILABLE
        if (!matches(summary.self) || members.size != summary.memberCount ||
            !calendars.restoreExternalCopy(row, target.accountGeneration, members)) return FrozenReview.DIFFERENT
        coordinator.postListChange(row.id, true)
        return FrozenReview.RESTORED
    }
}
