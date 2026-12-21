package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import java.time.LocalDate

/** 行读取辅助（[SqlRow] 下标均为 0 基）。 */
internal fun SqlRow.bool(i: Int): Boolean = !isNull(i) && long(i) != 0L
internal fun SqlRow.intOrNull(i: Int): Int? = if (isNull(i)) null else long(i).toInt()
internal fun SqlRow.longOrNull(i: Int): Long? = if (isNull(i)) null else long(i)
internal fun SqlRow.stringOrNull(i: Int): String? = if (isNull(i)) null else string(i)
internal fun SqlRow.localDateOrNull(i: Int): LocalDate? = stringOrNull(i)?.let { LocalDate.parse(it) }

internal const val ACCOUNT_COLUMNS =
    "id, server_url, username, display_name, principal_url, home_set_url, created_at_ms, updated_at_ms, account_generation"
internal const val CALENDAR_COLUMNS =
    "id, account_id, remote_url, display_name, remote_color, local_color, is_visible, is_local_readonly, remote_readonly, " +
        "supports_sync_token, ctag, sync_token, sort_order, updated_at_ms, " +
        "declared_components, events_enabled, todos_enabled, events_initialized, todos_initialized, channel_revision, " +
        // v8：混合集合待办兼容授权（OFF/LEGACY/ON）与远端缺席冻结位
        "todo_compat, remote_missing"
internal const val EVENT_COLUMNS =
    "id, calendar_id, uid, remote_href, etag, icalendar_data, summary, description, location, is_all_day, start_epoch_ms, end_epoch_ms, " +
        "all_day_start_date, all_day_end_date_excl, timezone_id, is_floating, rrule, recurrence_id, reminder_minutes, sync_status, " +
        "conflict_remote_ics, conflict_remote_etag, conflict_remote_deleted, last_error, deleted_at_ms, created_at_ms, updated_at_ms, has_rdate, conflict_remote_href"
internal const val OUTBOX_COLUMNS =
    "id, event_id, op_kind, target_calendar_id, target_href, old_calendar_id, old_remote_href, old_etag, attempt_count, last_error, " +
        "next_attempt_at_ms, created_at_ms, generation, confirmed_target_href, confirmed_target_ics, confirmed_target_etag, source_deleted, source_delete_etag"

internal const val SELECT_ACCOUNT = "SELECT $ACCOUNT_COLUMNS FROM accounts"
internal const val SELECT_CALENDAR = "SELECT $CALENDAR_COLUMNS FROM calendars"
internal const val SELECT_EVENT = "SELECT $EVENT_COLUMNS FROM events"
internal const val SELECT_OUTBOX = "SELECT $OUTBOX_COLUMNS FROM sync_outbox"

internal fun SqlRow.toAccount(): Account = Account(
    id = string(0),
    serverUrl = string(1),
    username = string(2),
    displayName = stringOrNull(3),
    principalUrl = stringOrNull(4),
    homeSetUrl = stringOrNull(5),
    createdAtMs = long(6),
    updatedAtMs = long(7),
    accountGeneration = long(8).toInt(),
)

internal fun SqlRow.toCalendar(): Calendar = Calendar(
    id = string(0),
    accountId = string(1),
    remoteUrl = string(2),
    displayName = string(3),
    remoteColor = stringOrNull(4),
    localColor = stringOrNull(5),
    isVisible = bool(6),
    isLocalReadonly = bool(7),
    remoteReadonly = bool(8),
    supportsSyncToken = bool(9),
    ctag = stringOrNull(10),
    syncToken = stringOrNull(11),
    sortOrder = long(12).toInt(),
    updatedAtMs = long(13),
    declaredComponents = Calendar.DeclaredComponents.fromStorageKey(stringOrNull(14)),
    eventsEnabled = bool(15),
    todosEnabled = bool(16),
    eventsInitialized = bool(17),
    todosInitialized = bool(18),
    channelRevision = long(19),
    // v8：存储键与枚举名一致；未知键回落 OFF（与迁移 DEFAULT 'OFF' 一致）
    todoCompat = Calendar.todoCompatOf(stringOrNull(20)),
    remoteMissing = bool(21),
)

internal fun SqlRow.toEvent(): Event = Event(
    id = string(0),
    calendarId = string(1),
    uid = string(2),
    remoteHref = stringOrNull(3),
    etag = stringOrNull(4),
    icalendarData = string(5),
    summary = string(6),
    description = stringOrNull(7),
    location = stringOrNull(8),
    isAllDay = bool(9),
    startEpochMs = long(10),
    endEpochMs = long(11),
    allDayStartDate = localDateOrNull(12),
    allDayEndDateExcl = localDateOrNull(13),
    timezoneId = stringOrNull(14),
    isFloating = bool(15),
    rrule = stringOrNull(16),
    recurrenceId = stringOrNull(17),
    reminderMinutes = intOrNull(18),
    syncStatus = SyncStatus.fromStorageKey(string(19)),
    conflictRemoteIcs = stringOrNull(20),
    conflictRemoteEtag = stringOrNull(21),
    conflictRemoteDeleted = bool(22),
    lastError = stringOrNull(23),
    deletedAtMs = longOrNull(24),
    createdAtMs = long(25),
    updatedAtMs = long(26),
    hasRdate = bool(27),
    conflictRemoteHref = stringOrNull(28),
)

internal fun SqlRow.toOutboxEntry(): OutboxEntry = OutboxEntry(
    id = long(0),
    eventId = string(1),
    opKind = OutboxOpKind.fromStorageKey(string(2)),
    targetCalendarId = string(3),
    targetHref = stringOrNull(4),
    oldCalendarId = stringOrNull(5),
    oldRemoteHref = stringOrNull(6),
    oldEtag = stringOrNull(7),
    attemptCount = long(8).toInt(),
    lastError = stringOrNull(9),
    nextAttemptAtMs = longOrNull(10),
    createdAtMs = long(11),
    generation = long(12),
    confirmedTargetHref = stringOrNull(13),
    confirmedTargetIcs = stringOrNull(14),
    confirmedTargetEtag = stringOrNull(15),
    sourceDeleted = !isNull(16) && long(16) != 0L,
    sourceDeleteEtag = stringOrNull(17),
)
