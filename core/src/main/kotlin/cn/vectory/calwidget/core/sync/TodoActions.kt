package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.storage.TodoFields
import java.util.UUID
import java.time.Instant
import java.time.ZoneId

/** 操作目标由显示快照决定，禁止用重新读取的状态反转或跨期推进。 */
class TodoActions(
    private val todos: TodoRepository,
    private val editor: VTodoEditor,
    private val advancer: VTodoRecurrenceAdvancer,
) {
    enum class Resolution { LOCAL, REMOTE, COPY }

    fun resolve(shown: TodoRecord, calendar: Calendar, choice: Resolution, zone: ZoneId = ZoneId.systemDefault()) {
        check(calendar.id == shown.calendarId && !shown.isQuarantined)
        check(shown.deletedAtMs == null || choice != Resolution.COPY)
        val remote = shown.conflictRemoteIcs?.takeUnless { shown.conflictRemoteDeleted }
        val fields = remote?.let {
            val index = editor.index(it, shown.uid, zone)
            require(!index.isQuarantined && index.uid == shown.uid)
            index.toTodoFields()
        }
        require(shown.conflictRemoteDeleted || fields != null)
        val fp = remote?.let(editor::representationFingerprint)
        fun target(uid: String) = requireNotNull(HrefNormalizer.collectionResourcePath(calendar.remoteUrl, "$uid.ics"))
        when (choice) {
            Resolution.LOCAL -> todos.resolveConflictKeepLocal(shown.id,
                newTargetHrefForRecreate = if (shown.conflictRemoteDeleted) target(requireNotNull(shown.uid)) else null,
                approvedRemoteContentFp = fp, expected = shown)
            Resolution.REMOTE -> todos.resolveConflictKeepRemote(shown.id, fields ?: TodoFields(), fp, expected = shown)
            Resolution.COPY -> {
                val uid = UUID.randomUUID().toString()
                val copy = editor.copyWithUid(shown.icalendarData, shown.uid, uid, Instant.now(), zone)
                todos.resolveConflictSaveAsCopy(shown.id, uid, target(uid), copy,
                    editor.index(copy, uid, zone).toTodoFields(), requireNotNull(fields), fp, expected = shown)
            }
        }
    }

    fun setCompleted(shown: TodoRecord, completed: Boolean, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
        val current = todos.get(shown.id) ?: error("待办已不存在")
        check(!current.isDeleted && !current.isQuarantined && current.syncStatus != ResourceSyncStatus.CONFLICT) { "请先刷新或处理冲突" }
        check(current.calendarId == shown.calendarId && current.uid == shown.uid) { "所属清单已变化，请重新打开" }
        if (current.rrule.isNullOrBlank() && shown.rrule.isNullOrBlank() &&
            current.status.equals(if (completed) "COMPLETED" else "NEEDS-ACTION", true)) {
            return if (completed) "待办已完成" else "待办已打开"
        }
        check(current.icalendarData == shown.icalendarData) { "待办已变化，请重新打开" }
        if (completed && !shown.rrule.isNullOrBlank()) {
            return when (val result = advancer.completeRecurring(shown.id, now, zone, shown.icalendarData, shown.calendarId)) {
                is CompleteRecurringResult.Advanced -> "已完成本期并推进至下一期"
                is CompleteRecurringResult.Finalized -> "已完成最后一期"
                is CompleteRecurringResult.Rejected -> error(result.message)
            }
        }
        val ics = if (completed) editor.completeNonRecurring(shown.icalendarData, shown.uid, now, zone)
            else editor.reopen(shown.icalendarData, shown.uid, now, zone)
        todos.updateLocal(shown.id, ics, editor.index(ics, shown.uid, zone).toTodoFields(),
            expectedIcalendarData = shown.icalendarData, expectedCalendarId = shown.calendarId)
        return if (completed) "已完成待办" else "已重新打开待办"
    }
}
