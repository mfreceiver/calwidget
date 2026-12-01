package cn.vectory.calwidget.ui.calendar

import cn.vectory.calwidget.core.domain.DateWindow
import cn.vectory.calwidget.core.storage.AgendaRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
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

internal fun agendaEnterJump(target: LocalDate?, restoringPosition: Boolean): AgendaJumpRequest? =
    target?.takeUnless { restoringPosition }?.let { AgendaJumpRequest(it, AgendaJumpSource.ENTER) }

internal fun CalendarUiState.restoresAgendaPosition(suspendedPosition: Int?): Boolean =
    mode == CalendarViewMode.LIST && yearPickerYear == null && suspendedPosition == positionGeneration

internal data class AgendaDataRevision(val reload: Long, val data: Long)

internal class PreparedAgendaJump(
    val request: AgendaJumpRequest,
    val pager: PagerIdentity,
    val revision: AgendaDataRevision,
    val window: DateWindow,
    val read: AgendaRead,
    val zone: ZoneId,
)

/** 在主线程核对请求与数据代次，查询由调用方切到 IO。准备过程只读当前页面。 */
internal class AgendaJumpPreparation(
    private val state: StateFlow<CalendarUiState>,
    private val revision: () -> AgendaDataRevision,
    private val loadedRevision: () -> AgendaDataRevision?,
    private val awaitReload: suspend () -> Unit,
    private val query: suspend (DateWindow, ZoneId) -> AgendaRead,
    private val zoneProvider: () -> ZoneId,
) {
    private var active: AgendaJumpRequest? = null
    private val preparations = mutableSetOf<Job>()

    suspend fun prepare(pager: PagerIdentity, request: AgendaJumpRequest): PreparedAgendaJump? = coroutineScope {
        val job = coroutineContext.job
        if (pager.mode != CalendarViewMode.LIST || !isAtDeparture(state.value, pager, request)) return@coroutineScope null
        preparations += job
        try {
            prepareCurrent(pager, request)
        } finally {
            preparations -= job
        }
    }

    fun cancel() {
        active = null
        preparations.toList().forEach { it.cancel() }
    }

    private suspend fun prepareCurrent(pager: PagerIdentity, request: AgendaJumpRequest): PreparedAgendaJump? {
        coroutineContext.ensureActive()
        active = request
        while (active === request) {
            val current = state.value
            if (!isAtDeparture(current, pager, request)) return null
            if (current.loading) {
                awaitReload()
                continue
            }
            val version = revision()
            val destination = current.jumpToDate(request.date)
            val window = DateWindow(destination.agendaStart, destination.agendaEnd)
            val zone = zoneProvider()
            val reuse = current.zone == zone && window.start == current.windowStart && window.end == current.windowEnd && loadedRevision() == version
            val read = try {
                if (reuse) current.read else query(window, zone)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 查询期间原页仍可读。若查询已经过期，继续按最新窗口准备。
                if (!isCurrent(request, pager, version)) continue
                return null
            }
            coroutineContext.ensureActive()
            if (zoneProvider() == zone && isCurrent(request, pager, version)) {
                return PreparedAgendaJump(request, pager, version, window, read, zone)
            }
        }
        return null
    }

    /** 调用方同步发布整个结果，保留准备期间更新的其他 UI 字段。 */
    fun commit(prepared: PreparedAgendaJump): CalendarUiState? {
        if (zoneProvider() != prepared.zone || !isCurrent(prepared.request, prepared.pager, prepared.revision)) return null
        val destination = state.value.jumpToDate(prepared.request.date)
        val window = prepared.window
        if (destination.agendaStart != window.start || destination.agendaEnd != window.end) return null
        finish(prepared.request)
        return destination.copy(
            read = prepared.read,
            zone = prepared.zone,
            windowStart = window.start,
            windowEnd = window.end,
            loading = false,
        ).agendaProbed()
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
    ): Boolean {
        val current = state.value
        return active === request && isAtDeparture(current, pager, request) && !current.loading &&
            revision() == version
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
