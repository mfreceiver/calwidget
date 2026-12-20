package cn.vectory.calwidget.ui.detail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.EventIndex
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.TimeSpan
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DetailRead
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import cn.vectory.calwidget.core.storage.MutationResult
import cn.vectory.calwidget.core.storage.RemoteSnapshot
import cn.vectory.calwidget.core.storage.RestoreRejectedException
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.di.AppGraph
import cn.vectory.calwidget.ui.navigation.Routes
import cn.vectory.calwidget.ui.editor.editorRowId
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject

private val EDITABLE_STATUSES = setOf(SyncStatus.CLEAN, SyncStatus.NEW_LOCAL, SyncStatus.MODIFIED_LOCAL)

data class EventDetailUiState(
    val loading: Boolean = true,
    val event: Event? = null,
    val calendar: Calendar? = null,
    val occurrence: ResolvedOccurrence? = null,
    val detail: DetailRead? = null,
    val masterEditorRowId: String? = occurrence?.editorRowId(),
    val parsed: ParsedVEvent? = null,
    val span: TimeSpan? = occurrence?.span,
    val remoteParsed: ParsedVEvent? = null,
    val remoteSpan: TimeSpan? = null,
    val masterRrule: String? = null,
    val resourceRecovery: Boolean = false,
    val restorableRemote: Boolean? = null,
    val seriesSummary: Boolean = false,
    val failure: String? = null,
    val retryable: Boolean = false,
    val mutationMessage: String? = null,
    val mutating: Boolean = false,
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    val title: String get() = (occurrence?.effective?.summary ?: parsed?.summary ?: event?.summary).orEmpty().ifBlank { "(无标题)" }
    val writable: Boolean get() = calendar?.isVisible == true && calendar.isEventEditable && !mutating
    val canDelete: Boolean get() = writable && occurrence != null && event?.syncStatus in EDITABLE_STATUSES && event?.deletedAtMs == null
    val editId: String? get() = masterEditorRowId?.takeIf { canDelete }
    val editableWithError: Boolean get() = resourceRecovery && writable && isError && event?.deletedAtMs == null && event?.recurrenceId == null
    val canRetryError: Boolean get() = resourceRecovery && writable && isError && event?.deletedAtMs == null
    val canRetryDeleteError: Boolean get() = resourceRecovery && writable && isError && isDeletedPending
    val isConflict: Boolean get() = event?.syncStatus == SyncStatus.CONFLICT
    val isError: Boolean get() = event?.syncStatus == SyncStatus.ERROR
    val isDeletedPending: Boolean get() = event?.syncStatus == SyncStatus.DELETED_LOCAL || (isError && event?.deletedAtMs != null)
    /** 远端确有可恢复版本且仓库允许还原时才放开（步骤 1 残留、遗留无源清理记录及无快照异物场景均不允许）。 */
    val canRestoreRemote: Boolean get() = resourceRecovery && writable && restorableRemote != false &&
        event?.let { it.conflictRemoteIcs != null || (it.syncStatus == SyncStatus.CONFLICT && it.conflictRemoteDeleted) } == true
    val readonly: Boolean get() = calendar?.isEventEditable != true || seriesSummary
    val recurring: Boolean get() = occurrence?.id is OccurrenceId.Recurring
    val orphan: Boolean get() = recurring && occurrence?.master == null
}

enum class ConflictChoice { KEEP_LOCAL, TAKE_REMOTE, SAVE_COPY }
internal enum class DeleteScope { OCCURRENCE, SERIES }

open class EventDetailViewModel internal constructor(
    private val events: EventRepository,
    private val calendars: CalendarRepository,
    private val icsEditor: IcsEditor,
    private val series: SeriesRepository,
    private var target: DetailTarget,
) : ViewModel() {
    private val _state = MutableStateFlow(EventDetailUiState())
    val state = _state.asStateFlow()
    private val _changed = MutableStateFlow(false)
    val changed = _changed.asStateFlow()
    private var operation: Job? = null

    init {
        load()
        viewModelScope.launch { AppGraph.clockChanges.drop(1).collect { load() } }
    }

    fun load() {
        if (operation?.isActive == true) return
        _state.value = _state.value.copy(loading = true)
        operation = viewModelScope.launch { _state.value = read() }
    }

    private suspend fun read(message: String? = null): EventDetailUiState = withContext(Dispatchers.IO) {
        val zone = ZoneId.systemDefault()
        val state = try {
            when (val input = target) {
                is DetailTarget.Resource -> readResource(input.rowId, zone)
                else -> when (val result = readOccurrenceDetail(series, input, zone)) {
                    LegacyResolveResult.Expired -> EventDetailUiState(failure = "链接已过期")
                    is LegacyResolveResult.Indeterminate -> uncertain()
                    is LegacyResolveResult.SeriesSummary -> readSummary(result, zone)
                    is LegacyResolveResult.Found -> when (val resolved = result.detail.result) {
                        ResolveResult.Absent -> EventDetailUiState(failure = "该日程实例已不存在")
                        is ResolveResult.Indeterminate -> uncertain()
                        is ResolveResult.Found -> EventDetailUiState(
                            event = resolved.occurrence.ownerEvent,
                            calendar = result.detail.calendar,
                            occurrence = resolved.occurrence,
                            detail = result.detail,
                            masterRrule = result.detail.masterRrule,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            uncertain()
        }
        if (target is DetailTarget.Legacy) {
            state.occurrence?.let { target = DetailTarget.Token(DefaultOccurrenceIdCodec.encode(it.id)) }
        }
        state.copy(loading = false, zone = zone, mutationMessage = message)
    }

    private fun uncertain() = EventDetailUiState(failure = "暂不能确认该日程实例", retryable = true)

    private fun readSummary(result: LegacyResolveResult.SeriesSummary, zone: ZoneId) =
        EventDetailUiState(event = result.event, calendar = result.calendar, seriesSummary = true,
            masterRrule = result.masterRrule, parsed = parse(result.event.icalendarData, result.event.uid, zone),
        span = resourceSpan(result.event.icalendarData, result.event.uid, zone))

    private fun readResource(id: String, zone: ZoneId): EventDetailUiState {
        val event = events.get(id) ?: return EventDetailUiState(failure = "事件不存在或已被删除")
        val calendar = calendars.get(event.calendarId)
        if (event.syncStatus !in setOf(SyncStatus.CONFLICT, SyncStatus.ERROR)) {
            return EventDetailUiState(failure = "该事件已恢复同步")
        }
        return EventDetailUiState(
            event = event, calendar = calendar, resourceRecovery = true,
            restorableRemote = events.canRestoreRemoteVersion(event),
            parsed = parse(event.icalendarData, event.uid, zone),
            span = resourceSpan(event.icalendarData, event.uid, zone),
            remoteParsed = event.conflictRemoteIcs?.let { parse(it, event.uid, zone) },
            remoteSpan = event.conflictRemoteIcs?.let { resourceSpan(it, event.uid, zone) },
        )
    }

    private fun parse(ics: String, uid: String, zone: ZoneId): ParsedVEvent? =
        runCatching { icsEditor.parse(ics, zone).mainEvent(uid) }.getOrNull()

    private fun resourceSpan(ics: String, uid: String, zone: ZoneId): TimeSpan? =
        runCatching { icsEditor.index(ics, uid, zone).span() }.getOrNull()

    private fun EventIndex.span(): TimeSpan = if (isAllDay) {
        DateRange(requireNotNull(allDayStartDate), requireNotNull(allDayEndDateExcl))
    } else {
        InstantRange(Instant.ofEpochMilli(startEpochMs), Instant.ofEpochMilli(endEpochMs))
    }

    fun deleteThisOccurrence() = delete(DeleteScope.OCCURRENCE)

    fun deleteSeries() = delete(DeleteScope.SERIES)

    private fun delete(scope: DeleteScope) {
        val confirmed = _state.value.takeIf { it.canDelete } ?: return
        val occurrence = confirmed.occurrence ?: return
        val expected = confirmed.detail?.expectedRows ?: return
        if (scope == DeleteScope.SERIES && (!confirmed.recurring || confirmed.orphan)) return
        mutate {
            val now = Instant.now()
            val zone = ZoneId.systemDefault()
            if (zone != confirmed.zone) return@mutate MutationResult.RefreshRequired
            when (val id = occurrence.id) {
                is OccurrenceId.Single -> series.deleteSingle(id, expected, zone, now)
                is OccurrenceId.Recurring -> when (scope) {
                    DeleteScope.OCCURRENCE -> series.deleteThis(id, expected, zone, now)
                    DeleteScope.SERIES -> series.deleteSeries(id.seriesKey, expected, zone, now)
                }
            }
        }
    }

    fun resolveConflict(choice: ConflictChoice) = recover { event ->
        when (choice) {
            ConflictChoice.KEEP_LOCAL -> events.resolveConflictKeepLocal(event.id)
            // 用户在冲突面板上看到的远端版本：事务内核对仍是这一份，其间被后台同步换掉则拒绝并提示
            ConflictChoice.TAKE_REMOTE -> events.resolveConflictTakeRemote(event.id, RemoteSnapshot.of(event))
            ConflictChoice.SAVE_COPY -> events.resolveConflictSaveAsCopy(event.id)
        }
    }

    fun retryError() = recover { events.clearError(it.id) }

    fun restoreRemote() = recover { events.restoreRemoteVersion(it.id, RemoteSnapshot.of(it)) }

    fun restoreDeletedFromRemote() = restoreRemote()

    private fun recover(write: (Event) -> Unit) {
        val state = _state.value
        val event = state.event?.takeIf { state.resourceRecovery && state.writable } ?: return
        mutate {
            write(event)
            MutationResult.Applied
        }
    }

    private fun mutate(write: () -> MutationResult) {
        if (operation?.isActive == true) return
        _state.value = _state.value.copy(mutating = true, mutationMessage = null)
        operation = viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    write().also {
                        if (it == MutationResult.Applied) {
                            AppGraph.widgetRerender?.invoke()
                            AppGraph.requestSyncIfConfigured()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RestoreRejectedException) {
                // 被拒绝且没有改动任何数据（占位行待处理 / 更新，或快照已不是用户看到的那一份）：原因直接告诉用户
                _state.value = read(e.message ?: "操作失败，请重试")
                return@launch
            } catch (_: Exception) {
                _state.value = read("操作失败，请重试")
                return@launch
            }
            when (result) {
                MutationResult.Applied, MutationResult.AlreadyAbsent -> _changed.value = true
                MutationResult.RefreshRequired -> _state.value = read("日程已更新，请确认后重试")
                MutationResult.ReadOnly -> _state.value = read("当前日程无法修改")
                is MutationResult.Undetermined -> _state.value = read("暂不能确认该日程实例，请重试")
            }
        }
    }
}

@HiltViewModel
class RoutedEventDetailViewModel @Inject constructor(
    events: EventRepository,
    calendars: CalendarRepository,
    icsEditor: IcsEditor,
    series: SeriesRepository,
    private val savedState: SavedStateHandle,
) : EventDetailViewModel(
    events, calendars, icsEditor, series,
    savedState.get<String>(Routes.ARG_TOKEN)?.let(DetailTarget::Token)
        ?: savedState.get<String>(Routes.ARG_RESOURCE_ID)?.let(DetailTarget::Resource)
        ?: legacyDetailTarget(
            savedState[Routes.ARG_EVENT_ID], savedState.get<Boolean>(Routes.ARG_CONFLICT) == true,
            savedState[Routes.ARG_OCCURRENCE_START], savedState[Routes.ARG_ALL_DAY_DATE],
            savedState[Routes.ARG_TARGET_START], savedState[Routes.ARG_TARGET_DATE],
        ),
) {
    init {
        viewModelScope.launch {
            state.collect { current ->
                current.occurrence?.id?.let { savedState[Routes.ARG_TOKEN] = DefaultOccurrenceIdCodec.encode(it) }
            }
        }
    }
}
