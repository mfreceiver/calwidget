package cn.vectory.calwidget.ui.settings

import cn.vectory.calwidget.core.caldav.CalendarDiscovery
import cn.vectory.calwidget.core.caldav.DiscoveryFailure
import cn.vectory.calwidget.core.caldav.DiscoveryOutcome
import cn.vectory.calwidget.core.caldav.DiscoveryResult
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.sync.CalendarDiscoveryMerger
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.core.sync.TodoListSettings
import cn.vectory.calwidget.data.credential.CredentialStore
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 设置页「重新发现 / 保存账户」共用的发现与合并入口。
 *
 * 与同步引擎共用 [CalendarDiscoveryMerger]：新行按服务器宣告与全局套件类别开关建行，既有行只刷新远端元数据并合并声明，
 * 冻结行不解冻、未决创建路径跳过、用户已分类行（`channel_revision > 0`）不碰通道。合并逻辑本身不改授权、不发起同步。
 */
class CalendarRediscovery @Inject constructor(
    private val credentialStore: CredentialStore,
    private val discovery: CalendarDiscovery,
    private val calendars: CalendarRepository,
    private val todoListSettings: TodoListSettings,
    private val coordinator: SyncCoordinator,
) {

    /** 用已保存的凭据重新发现并合并到本地；与账户切换/常规同步在排他锁内串行。 */
    suspend fun rediscover(): DiscoveryOutcome {
        var outcome: DiscoveryOutcome? = null
        coordinator.runExclusive {
            outcome = withContext(Dispatchers.IO) {
                val stored = credentialStore.get()
                    ?: return@withContext DiscoveryOutcome.Failure(DiscoveryFailure.PATH, "尚未配置账户")
                val result = discovery.discoverSafely(stored.serverUrl, stored.username, stored.password)
                if (result is DiscoveryOutcome.Success) {
                    mergeDiscovered(result.result)
                }
                result
            }
        }
        return outcome ?: DiscoveryOutcome.Failure(DiscoveryFailure.PATH, "尚未配置账户")
    }

    /**
     * 把一份已确认的发现结果合并进本地 `calendars`（不获取排他锁，供已处于 [SyncCoordinator.changeAccount] 内的保存流程调用）。
     * 返回新增数量。调用方须先写入新凭据，使 href 规范化使用正确的服务器 origin。
     */
    suspend fun mergeDiscovered(result: DiscoveryResult): Int = withContext(Dispatchers.IO) {
        val settings = todoListSettings.current()
        val pendingHref = settings.pendingTodoListCreate?.href
        val origin = credentialStore.get()?.serverUrl
            ?: result.homeSetUrl?.let(::originOf)
            ?: result.principalUrl?.let(::originOf)
            ?: ""
        val merger = CalendarDiscoveryMerger(calendars) { origin }
        val now = System.currentTimeMillis()
        var nextSortOrder = calendars.list().size
        var added = 0
        result.calendars.forEach { collection ->
            when (merger.merge(
                collection = collection,
                sortOrder = nextSortOrder,
                nowMs = now,
                suiteEvents = settings.calendarServerSyncEnabled,
                suiteTodos = settings.todosServerSyncEnabled,
                pendingHref = pendingHref,
            )) {
                is CalendarDiscoveryMerger.Outcome.Added -> {
                    added++
                    nextSortOrder++
                }
                is CalendarDiscoveryMerger.Outcome.Updated,
                is CalendarDiscoveryMerger.Outcome.SkippedPending -> Unit
            }
        }
        added
    }

    private fun originOf(url: String): String? =
        Regex("^(https?://[^/]+)").find(url)?.groupValues?.getOrNull(1)
}
