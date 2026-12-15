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
    /** 远端快照（[conflictRemoteIcs]）来源的远端路径；旧版引擎写下的快照为 null。 */
    val conflictRemoteHref: String? = null,
) {
    val isRecurringMaster: Boolean get() = rrule != null && recurrenceId == null
    val isDetachedException: Boolean get() = recurrenceId != null
    val isDirty: Boolean get() = syncStatus != SyncStatus.CLEAN

    companion object {
        /**
         * 不对应任何行的占位事件：只供对一段原文做排期推演时充当组件引用的占位（如逐实例核对结束时刻），
         * 不写入数据库，也不参与展示、提醒与同步。
         */
        internal val PLACEHOLDER = Event(
            id = "", calendarId = "", uid = "", remoteHref = null, etag = null, icalendarData = "", summary = "", description = null,
            location = null, isAllDay = false, startEpochMs = 0L, endEpochMs = 0L, allDayStartDate = null, allDayEndDateExcl = null,
            timezoneId = null, isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null,
            syncStatus = SyncStatus.CLEAN,
            conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null, deletedAtMs = null,
            createdAtMs = 0L, updatedAtMs = 0L,
        )
    }
}
