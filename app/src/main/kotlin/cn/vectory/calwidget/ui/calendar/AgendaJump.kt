package cn.vectory.calwidget.ui.calendar

import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.ical.EventSchedule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.coroutineContext

internal enum class AgendaJumpSource { ENTER, ACTIVE }

/** 每次定位持有独立身份，起点以点击时的实际阅读位置为准。 */
internal class AgendaJumpRequest(
    val date: LocalDate,
    val source: AgendaJumpSource,
    val visible: ClosedRange<LocalDate>? = null,
    val departureWindow: DateWindow? = null,
    val direction: Int = 0,
    val departurePlacement: Long = 0,
)

internal data class AgendaDataRevision(val reload: Long, val data: Long)

internal class PreparedAgendaJump(
    val request: AgendaJumpRequest,
    val pager: PagerIdentity,
    val revision: AgendaDataRevision,
    val visibleIds: List<String>,
    val window: DateWindow,
    val items: List<EventSchedule.Scheduled>,
)

/** 在主线程核对请求与数据代次，查询由调用方切到 IO。准备过程只读当前页面。 */
internal class AgendaJumpPreparation(
    private val state: StateFlow<CalendarUiState>,
    private val revision: () -> AgendaDataRevision,
    private val loadedRevision: () -> AgendaDataRevision?,
    private val awaitReload: suspend () -> Unit,
    private val query: suspend (DateWindow, List<String>) -> List<EventSchedule.Scheduled>,
    private val zone: ZoneId,
) {
    private var active: AgendaJumpRequest? = null

    suspend fun prepare(pager: PagerIdentity, request: AgendaJumpRequest): PreparedAgendaJump? {
        coroutineContext.ensureActive()
        if (pager.mode != CalendarViewMode.LIST || !isAtDeparture(state.value, pager, request)) return null
        active = request
        while (active === request) {
            val current = state.value
            if (!isAtDeparture(current, pager, request)) return null
            if (current.loading) {
                awaitReload()
                continue
            }
            val version = revision()
            val visibleIds = current.visibleCalendars.map { it.id }
            val destination = current.jumpToDate(request.date)
            val window = DateWindow(destination.agendaStart, destination.agendaEnd)
            val reuse = window.start == current.windowStart && window.end == current.windowEnd && loadedRevision() == version
            val items = try {
                if (reuse) current.items else query(window, visibleIds)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 查询期间原页仍可读。若查询已经过期，继续按最新窗口及日历配置准备。
                if (!isCurrent(request, pager, version, visibleIds)) continue
                return null
            }
            coroutineContext.ensureActive()
            if (isCurrent(request, pager, version, visibleIds)) {
                return PreparedAgendaJump(request, pager, version, visibleIds, window, items)
            }
        }
        return null
    }

    /** 调用方同步发布整个结果，保留准备期间更新的其他 UI 字段。 */
    fun commit(prepared: PreparedAgendaJump): CalendarUiState? {
        if (!isCurrent(prepared.request, prepared.pager, prepared.revision, prepared.visibleIds)) return null
        val destination = state.value.jumpToDate(prepared.request.date)
        val window = prepared.window
        if (destination.agendaStart != window.start || destination.agendaEnd != window.end) return null
        finish(prepared.request)
        return destination.copy(
            items = prepared.items,
            windowStart = window.start,
            windowEnd = window.end,
            loading = false,
        ).agendaProbed(prepared.items, zone)
    }

    fun finish(request: AgendaJumpRequest) {
        if (active === request) active = null
    }

    private fun isAtDeparture(state: CalendarUiState, pager: PagerIdentity, request: AgendaJumpRequest): Boolean =
        state.acceptsCallbacksFrom(pager) && state.agendaPlacementRevision == request.departurePlacement

    private fun isCurrent(
        request: AgendaJumpRequest,
        pager: PagerIdentity,
        version: AgendaDataRevision,
        visibleIds: List<String>,
    ): Boolean {
        val current = state.value
        return active === request && isAtDeparture(current, pager, request) && !current.loading &&
            revision() == version && current.visibleCalendars.map { it.id } == visibleIds
    }
}

internal fun jumpDirection(target: LocalDate, visible: ClosedRange<LocalDate>?, fallback: LocalDate): Int {
    val range = visible ?: (fallback..fallback)
    return when {
        target < range.start -> -1
        target > range.endInclusive -> 1
        else -> 0
    }
}

internal fun agendaJumpOffset(direction: Int, distance: Float, progress: Float, entering: Boolean): Float =
    direction * distance * (if (entering) 1f - progress else -progress)
