package cn.vectory.calwidget.ui.detail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.calwidget.core.ical.DefaultRecurrenceExpander
import cn.vectory.calwidget.core.ical.EventSchedule
import cn.vectory.calwidget.core.ical.IcsEditor
import cn.vectory.calwidget.core.ical.Occurrence
import cn.vectory.calwidget.core.ical.ParsedVEvent
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.sync.SyncCoordinator
import cn.vectory.calwidget.data.credential.CredentialStore
import cn.vectory.calwidget.di.AppGraph
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject

private val EDITABLE_STATUSES = setOf(SyncStatus.CLEAN, SyncStatus.NEW_LOCAL, SyncStatus.MODIFIED_LOCAL)

/** 详情页状态。 */
data class EventDetailUiState(
    val loading: Boolean = true,
    val event: Event? = null,
    val calendar: Calendar? = null,
    /** 展示的具体实例（重复事件为被点击的那一次）。 */
    val occurrence: Occurrence? = null,
    val parsed: ParsedVEvent? = null,
    /** 冲突时的远端版本。 */
    val remoteParsed: ParsedVEvent? = null,
    val remoteOccurrence: Occurrence? = null,
    val missing: Boolean = false,
) {
    /** 可以进入完整编辑器（日历可写、行未处于删除/冲突/错误态）。 */
    val editable: Boolean
        get() = event?.let { e -> calendar?.isEditable == true && e.deletedAtMs == null && e.syncStatus in EDITABLE_STATUSES } == true

    /** 出错但可「编辑后重试」。 */
    val editableWithError: Boolean
        get() = event?.let { e -> calendar?.isEditable == true && e.syncStatus == SyncStatus.ERROR && e.deletedAtMs == null } == true

    val isConflict: Boolean get() = event?.syncStatus == SyncStatus.CONFLICT
    val isError: Boolean get() = event?.syncStatus == SyncStatus.ERROR
    val isDeletedPending: Boolean get() = event?.syncStatus == SyncStatus.DELETED_LOCAL || (event?.syncStatus == SyncStatus.ERROR && event?.deletedAtMs != null)
    val canRestoreRemote: Boolean get() = event?.let { e -> e.remoteHref != null && (e.conflictRemoteIcs != null || e.etag != null) } == true
    val isRecurringInstance: Boolean get() = occurrence?.masterStart != null || parsed?.rrule != null || parsed?.rdates?.isNotEmpty() == true
    val readonly: Boolean get() = calendar?.isReadonly != false
}

/** 冲突消解模式 */
enum class ConflictChoice { KEEP_LOCAL, TAKE_REMOTE, SAVE_COPY }

/**
 * 事件查看模式 / 冲突消解的 ViewModel。可由路由（[RoutedEventDetailViewModel]）或日历页内叠加 sheet 创建。
 */
open class EventDetailViewModel(
    protected val events: EventRepository,
    protected val calendars: CalendarRepository,
    protected val icsEditor: IcsEditor,
    protected val syncCoordinator: SyncCoordinator,
    protected val credentialStore: CredentialStore,
    val eventId: String,
    val occurrenceStart: Long?,
) : ViewModel() {
    protected val zone: ZoneId = ZoneId.systemDefault()
    private val schedule = EventSchedule(icsEditor, DefaultRecurrenceExpander())

    private val _state = MutableStateFlow(EventDetailUiState())
    val state: StateFlow<EventDetailUiState> = _state.asStateFlow()

    /** 本次会话内发生的变更（删除 / 消解 / 还原），由页面决定是否关闭 sheet。 */
    private val _changed = MutableStateFlow(false)
    val changed: StateFlow<Boolean> = _changed.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch(Dispatchers.IO) {
            val event = events.get(eventId)
            if (event == null) {
                _state.update { it.copy(loading = false, missing = true) }
                return@launch
            }
            val calendar = calendars.get(event.calendarId)
            val parsed = icsEditor.parse(event.icalendarData).mainEvent(event.uid)
            val occurrence = resolveOccurrence(event, parsed, occurrenceStart)
            val remoteParsed = event.conflictRemoteIcs?.let { icsEditor.parse(it).mainEvent(event.uid) }
            val remoteOccurrence = remoteParsed?.let { parsedRemote ->
                val remoteEvent = event.copy(icalendarData = event.conflictRemoteIcs!!, rrule = parsedRemote.rrule ?: event.rrule)
                resolveOccurrence(remoteEvent, parsedRemote, occurrence?.start?.toEpochMilli())
            }
            _state.update {
                it.copy(loading = false, event = event, calendar = calendar, occurrence = occurrence, parsed = parsed, remoteParsed = remoteParsed, remoteOccurrence = remoteOccurrence)
            }
        }
    }

    private fun resolveOccurrence(event: Event, parsed: ParsedVEvent?, startMs: Long?): Occurrence? {
        if (parsed == null) return null
        val instant = startMs?.let { Instant.ofEpochMilli(it) }
        if (instant == null) {
            val windowStart = parsed.dtStart.resolve(zone, zone) { null }.let { r -> (r as? cn.vectory.calwidget.core.ical.ResolvedDateTime.AtInstant)?.instant ?: Instant.EPOCH }
            return schedule.occurrences(listOf(event), Instant.EPOCH, Instant.ofEpochMilli(Long.MAX_VALUE / 2), zone).firstOrNull()?.occurrence
        }
        val list = schedule.occurrences(listOf(event), instant.minus(Duration.ofDays(400)), instant.plus(Duration.ofDays(2)), zone)
        return list.firstOrNull { s -> s.occurrence.start <= instant && instant < s.occurrence.end }?.occurrence
            ?: list.minByOrNull { s -> Duration.between(s.occurrence.start, instant).abs().toMillis() }?.occurrence
    }

    /** 仅删除本次（重复事件 → EXDATE）。 */
    fun deleteThisOccurrence() = mutate("仅删除本次") { event, st ->
        val occ = st.occurrence ?: return@mutate false
        if (event.isRecurringMaster) events.deleteOccurrence(event.id, occ.start) else events.delete(event.id)
        true
    }

    fun deleteSeries() = mutate("删除整个系列") { event, _ ->
        events.delete(event.id)
        true
    }

    fun resolveConflict(choice: ConflictChoice) = mutate("冲突消解") { event, _ ->
        when (choice) {
            ConflictChoice.KEEP_LOCAL -> events.resolveConflictKeepLocal(event.id)
            ConflictChoice.TAKE_REMOTE -> events.resolveConflictTakeRemote(event.id)
            ConflictChoice.SAVE_COPY -> events.resolveConflictSaveAsCopy(event.id)
        }
        true
    }

    /** 出错事件：放弃本地修改、恢复远端版本。 */
    fun restoreRemote() = mutate("恢复远端版本") { event, _ ->
        events.restoreRemoteVersion(event.id)
        true
    }

    /** 出错的本地删除：放弃删除、恢复本地事件。 */
    fun restoreDeletedFromRemote() = mutate("恢复已删除事件") { event, _ ->
        events.restoreRemoteVersion(event.id)
        true
    }

    private fun mutate(what: String, block: (Event, EventDetailUiState) -> Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val st = _state.value
            val event = st.event ?: return@launch
            val ok = try {
                block(event, st)
            } catch (e: Exception) {
                _state.update { it.copy(missing = false) }
                false
            }
            if (ok) {
                _changed.value = true
                AppGraph.widgetRerender?.invoke()
                credentialStore.get()?.let { syncCoordinator.requestSync(it.toCalDav()) }
            }
            load()
        }
    }
}

/** 路由版本：从 SavedStateHandle 读取 `eventId` 与可选的 `occurrenceStart`。 */
@HiltViewModel
class RoutedEventDetailViewModel @Inject constructor(
    events: EventRepository,
    calendars: CalendarRepository,
    icsEditor: IcsEditor,
    syncCoordinator: SyncCoordinator,
    credentialStore: CredentialStore,
    savedStateHandle: SavedStateHandle,
) : EventDetailViewModel(
    events, calendars, icsEditor, syncCoordinator, credentialStore,
    checkNotNull(savedStateHandle["eventId"]) { "缺少 eventId" },
    savedStateHandle.get<String>("occurrenceStart")?.toLongOrNull(),
)
