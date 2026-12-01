package cn.vectory.calwidget.core.model

/**
 * `events` 表行镜像（docs/DESIGN.md §4.1）。
 *
 * - [icalendarData] 是完整 VCALENDAR 原文，是唯一事实源；其余展示/索引字段均由其派生（派生规则见 IcsEditor.parse）。
 * - 定时事件：[startEpochMs]/[endEpochMs] 为精确 UTC 毫秒（end 为 exclusive）；全天事件：为本地 00:00 对应毫秒（仅用于快速索引），
 *   权威字段是 [allDayStartDate]/[allDayEndDateExcl]。
 * - [recurrenceId] 非空表示该行是远端独立资源（同 UID 的 RECURRENCE-ID 例外），自身就是一个固定实例。
 */
data class Event(
    val id: String,
    val calendarId: String,
    val uid: String,
    val remoteHref: String?,
    val etag: String?,
    val icalendarData: String,
    val summary: String,
    val description: String?,
    val location: String?,
    val isAllDay: Boolean,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val allDayStartDate: java.time.LocalDate?,
    val allDayEndDateExcl: java.time.LocalDate?,
    val timezoneId: String?,
    val isFloating: Boolean,
    val rrule: String?,
    val recurrenceId: String?,
    val reminderMinutes: Int?,
    val syncStatus: SyncStatus,
    val conflictRemoteIcs: String?,
    val conflictRemoteEtag: String?,
    val conflictRemoteDeleted: Boolean,
    val lastError: String?,
    val deletedAtMs: Long?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val hasRdate: Boolean = false,
) {
    val isRecurringMaster: Boolean get() = rrule != null && recurrenceId == null
    val isDetachedException: Boolean get() = recurrenceId != null
    val isDirty: Boolean get() = syncStatus != SyncStatus.CLEAN
}
