package cn.vectory.calwidget.reminder

import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.AlarmIdCodec
import cn.vectory.calwidget.core.domain.AlarmIdentity
import cn.vectory.calwidget.core.domain.FiredKeyCodec
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.domain.TodoReminderCandidate
import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoRecurrenceMath
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.ReminderOptions
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DisplayAlarm
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResolvedOccurrence
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DetailRead
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.core.storage.Snooze
import cn.vectory.calwidget.core.storage.SnoozeRepository
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import cn.vectory.calwidget.core.storage.legacySnoozeKey
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64

internal data class AlarmAppointment(val id: AlarmId, val expectedAt: Instant) {
    val alarmKey: String get() = AlarmIdCodec.encode(id)
    val firedKey: String get() = FiredKeyCodec.encode(id, expectedAt)

    companion object {
        fun decode(key: String) = FiredKeyCodec.decode(key)?.let { (id, at) -> AlarmAppointment(id, at) }
    }
}

internal data class UnifiedAlarmAppointment(val identity: AlarmIdentity, val expectedAt: Instant) {
    val alarmKey: String get() = AlarmIdCodec.encodeIdentity(identity)
    val firedKey: String get() = FiredKeyCodec.encodeIdentity(identity, expectedAt)

    companion object {
        fun decode(key: String): UnifiedAlarmAppointment? =
            FiredKeyCodec.decodeIdentity(key)?.let { (id, at) -> UnifiedAlarmAppointment(id, at) }

        fun fromEvent(appointment: AlarmAppointment): UnifiedAlarmAppointment =
            UnifiedAlarmAppointment(AlarmIdentity.EventAlarm(appointment.id), appointment.expectedAt)
    }
}

internal enum class ReminderAction { FIRE, SNOOZE, SNOOZE_FIRE }

internal sealed interface ReminderRequest {
    data class Current(val action: ReminderAction, val alarm: AlarmAppointment, val snoozeDueMs: Long? = null) : ReminderRequest
    data class Todo(val action: ReminderAction, val alarm: UnifiedAlarmAppointment, val snoozeDueMs: Long? = null) : ReminderRequest
    data class Legacy(
        val action: ReminderAction,
        val ref: LegacyOccurrenceRef,
        val key: String?,
        val minutes: Int?,
        val data: String?,
    ) : ReminderRequest
}

internal data class ReminderNotice(
    val occurrence: ResolvedOccurrence,
    val calendar: Calendar,
    val tag: String,
    val snooze: AlarmAppointment?,
)

internal data class TodoReminderNotice(
    val todo: TodoRecord,
    val calendar: Calendar,
    val tag: String,
    val snooze: UnifiedAlarmAppointment?,
)

internal interface ReminderOutput {
    fun post(notice: ReminderNotice, zone: ZoneId): Boolean
    fun postTodo(notice: TodoReminderNotice, zone: ZoneId): Boolean = false
    fun schedule(row: Snooze, at: Instant)
    fun cancel(row: Snooze)
    fun cancelNotice(tag: String)
    fun cancelLegacyNotice(ref: LegacyOccurrenceRef)
    fun legacyNeedsNewNotice()
}

internal enum class DeliveryResult { DONE, RETRY }

internal fun StopReason.isRetryable(): Boolean = this == StopReason.STEPS || this == StopReason.CPU

/** 调用方串行化查证、通知发布、记账和续约。 */
internal class ReminderDelivery(
    private val series: SeriesRepository,
    private val snoozes: SnoozeRepository,
    private val markFired: (String, Long) -> Unit,
    private val output: ReminderOutput,
    private val todos: TodoRepository? = null,
    private val calendars: CalendarRepository? = null,
    private val todoZoneProvider: () -> ZoneId = ZoneId::systemDefault,
    private val isFired: (String) -> Boolean = { false },
    private val todoEditor: VTodoEditor = VTodoEditor(),
) {
    internal fun currentTodoZone(): ZoneId = todoZoneProvider()

    fun handle(request: ReminderRequest, now: Instant, zone: ZoneId): DeliveryResult = when (request) {
        is ReminderRequest.Current -> handleCurrent(request, now, zone)
        is ReminderRequest.Todo -> handleTodo(request, now, zone)
        is ReminderRequest.Legacy -> handleLegacy(request, now, zone)
    }

    private fun handleCurrent(request: ReminderRequest.Current, now: Instant, zone: ZoneId): DeliveryResult {
        val appointment = request.alarm
        if (request.action == ReminderAction.FIRE &&
            (now < appointment.expectedAt || now > appointment.expectedAt.plus(ReminderPlanner.LATE_GRACE))
        ) return DeliveryResult.DONE
        if (request.action == ReminderAction.SNOOZE_FIRE) {
            val row = snoozes.get(appointment.alarmKey)
                ?.takeIf { it.expectedAtS == appointment.expectedAt.epochSecond && it.dueAtMs == request.snoozeDueMs }
                ?: return DeliveryResult.DONE
            return recheckSnooze(row, now, zone, deliver = true)
        }
        val read = series.lookup(appointment.id.occurrenceId, zone, OCCURRENCE_READ_BUDGET)
        val resolved = read.result
        if (resolved is ResolveResult.Indeterminate) return retryIf(resolved.reason.isRetryable())
        val notice = validatedNotice(read, appointment, zone) ?: return DeliveryResult.DONE
        return when (request.action) {
            ReminderAction.FIRE -> fire(notice, read, appointment, now, zone)
            ReminderAction.SNOOZE -> {
                if (now >= appointment.expectedAt && appointment.firedKey in read.firedAtMs) {
                    replaceSnooze(appointment, now, legacy = false)
                    output.cancelNotice(appointment.alarmKey)
                }
                DeliveryResult.DONE
            }
            ReminderAction.SNOOZE_FIRE -> error("Snooze handled above")
        }
    }

    private fun handleTodo(request: ReminderRequest.Todo, now: Instant, zone: ZoneId): DeliveryResult {
        val appointment = request.alarm
        val identity = appointment.identity as? AlarmIdentity.TodoAlarm ?: return DeliveryResult.DONE
        if (request.action == ReminderAction.FIRE &&
            (now < appointment.expectedAt || now > appointment.expectedAt.plus(ReminderPlanner.LATE_GRACE))
        ) return DeliveryResult.DONE
        if (request.action == ReminderAction.SNOOZE_FIRE) {
            val row = snoozes.get(appointment.alarmKey)
                ?.takeIf { it.expectedAtS == appointment.expectedAt.epochSecond && it.dueAtMs == request.snoozeDueMs }
                ?: return DeliveryResult.DONE
            return recheckTodoSnooze(row, identity, now, zone, deliver = true)
        }
        val notice = validatedTodoNotice(identity, appointment, zone)
        if (notice == null) {
            if (request.action == ReminderAction.SNOOZE) output.cancelNotice(appointment.alarmKey)
            return DeliveryResult.DONE
        }
        return when (request.action) {
            ReminderAction.FIRE -> {
                if (isFired(appointment.firedKey)) return DeliveryResult.DONE
                if (!output.postTodo(notice, zone)) return DeliveryResult.RETRY
                markFired(appointment.firedKey, now.toEpochMilli())
                DeliveryResult.DONE
            }
            ReminderAction.SNOOZE -> {
                if (now >= appointment.expectedAt && isFired(appointment.firedKey)) {
                    replaceTodoSnooze(notice.todo.calendarId, appointment, now)
                    output.cancelNotice(appointment.alarmKey)
                }
                DeliveryResult.DONE
            }
            ReminderAction.SNOOZE_FIRE -> error("Todo snooze handled above")
        }
    }

    fun recheckSnooze(row: Snooze, now: Instant, zone: ZoneId, deliver: Boolean): DeliveryResult =
        when (val identity = AlarmIdCodec.decodeIdentity(row.alarmKey)) {
            is AlarmIdentity.EventAlarm -> recheckEventSnooze(row, identity.alarmId, now, zone, deliver)
            is AlarmIdentity.TodoAlarm -> recheckTodoSnooze(row, identity, now, zone, deliver)
            null -> {
                removeSnooze(row)
                DeliveryResult.DONE
            }
        }

    private fun recheckEventSnooze(
        row: Snooze,
        alarm: AlarmId,
        now: Instant,
        zone: ZoneId,
        deliver: Boolean,
    ): DeliveryResult {
        val due = Instant.ofEpochMilli(row.dueAtMs)
        if (alarm.occurrenceId.seriesKey.calendarId != row.calendarId ||
            now > due.plus(ReminderPlanner.LATE_GRACE)
        ) {
            removeSnooze(row)
            return DeliveryResult.DONE
        }
        val appointment = AlarmAppointment(alarm, Instant.ofEpochSecond(row.expectedAtS))
        val read = series.lookup(alarm.occurrenceId, zone, OCCURRENCE_READ_BUDGET)
        val resolved = read.result
        if (resolved is ResolveResult.Indeterminate) return retryIf(resolved.reason.isRetryable())

        val originalFired = appointment.firedKey in read.firedAtMs
        val deliveryKey = "s1.${appointment.firedKey}.${row.dueAtMs}"
        val notice = validatedNotice(read, appointment, zone)
        if (notice == null || deliveryKey in read.firedAtMs ||
            (!originalFired && legacySnoozeKey(row) !in read.firedAtMs)
        ) {
            removeSnooze(row)
            return DeliveryResult.DONE
        }
        if (!deliver || now < due) {
            output.schedule(row, due)
            return DeliveryResult.DONE
        }
        if (!output.post(notice.copy(snooze = appointment.takeIf { originalFired }), zone)) return DeliveryResult.RETRY
        markFired(deliveryKey, now.toEpochMilli())
        removeSnooze(row)
        return DeliveryResult.DONE
    }

    private fun recheckTodoSnooze(
        row: Snooze,
        identity: AlarmIdentity.TodoAlarm,
        now: Instant,
        zone: ZoneId,
        deliver: Boolean,
    ): DeliveryResult {
        val due = Instant.ofEpochMilli(row.dueAtMs)
        if (now > due.plus(ReminderPlanner.LATE_GRACE)) {
            removeSnooze(row)
            return DeliveryResult.DONE
        }
        val appointment = UnifiedAlarmAppointment(identity, Instant.ofEpochSecond(row.expectedAtS))
        val notice = validatedTodoNotice(identity, appointment, zone)
        val deliveryKey = "s1.${appointment.firedKey}.${row.dueAtMs}"
        if (notice == null || notice.todo.calendarId != row.calendarId ||
            isFired(deliveryKey) || !isFired(appointment.firedKey)
        ) {
            removeSnooze(row)
            return DeliveryResult.DONE
        }
        if (!deliver || now < due) {
            output.schedule(row, due)
            return DeliveryResult.DONE
        }
        if (!output.postTodo(notice, zone)) return DeliveryResult.RETRY
        markFired(deliveryKey, now.toEpochMilli())
        removeSnooze(row)
        return DeliveryResult.DONE
    }

    private fun validatedTodoNotice(
        identity: AlarmIdentity.TodoAlarm,
        appointment: UnifiedAlarmAppointment,
        zone: ZoneId,
    ): TodoReminderNotice? {
        val todoRepo = todos ?: return null
        val calendarRepo = calendars ?: return null
        val todo = todoRepo.get(identity.todoId) ?: return null
        if (todo.isDeleted || todo.isQuarantined) return null
        if (todo.status.equals("COMPLETED", ignoreCase = true) || todo.status.equals("CANCELLED", ignoreCase = true)) {
            return null
        }
        if (todo.effectiveDueEpochMs == null) return null
        val calendar = calendarRepo.get(todo.calendarId)?.takeIf { it.isVisible && it.todosEnabled && !it.remoteMissing } ?: return null
        val matched = extractTodoAlarmCandidates(todo, todoEditor, zone).any { candidate ->
            candidate.slotKey == identity.slotKey &&
                candidate.alarmKey == identity.alarmKey &&
                candidate.triggerAt == appointment.expectedAt
        }
        if (!matched) return null
        return TodoReminderNotice(todo, calendar, appointment.alarmKey, appointment)
    }

    private fun replaceTodoSnooze(calendarId: String, appointment: UnifiedAlarmAppointment, now: Instant) {
        val due = now.plus(Duration.ofMinutes(ReminderOptions.SNOOZE_MINUTES.toLong()))
        val row = Snooze(calendarId, appointment.alarmKey, appointment.expectedAt.epochSecond, due.toEpochMilli())
        snoozes.replace(row, legacyAction = false)?.let(output::cancel)
        output.schedule(row, due)
    }

    private fun removeSnooze(row: Snooze) {
        if (snoozes.removeIfCurrent(row)) output.cancel(row)
    }

    private fun replaceSnooze(appointment: AlarmAppointment, now: Instant, legacy: Boolean) {
        val due = now.plus(Duration.ofMinutes(ReminderOptions.SNOOZE_MINUTES.toLong()))
        val row = Snooze(appointment.id.occurrenceId.seriesKey.calendarId, appointment.alarmKey,
            appointment.expectedAt.epochSecond, due.toEpochMilli())
        snoozes.replace(row, legacy)?.let(output::cancel)
        output.schedule(row, due)
    }

    private fun fire(
        notice: ReminderNotice,
        read: DetailRead,
        appointment: AlarmAppointment,
        now: Instant,
        zone: ZoneId,
    ): DeliveryResult {
        val expected = appointment.expectedAt
        if (now < expected || now > expected.plus(ReminderPlanner.LATE_GRACE)) return DeliveryResult.DONE
        if (appointment.firedKey in read.firedAtMs || appointment.firedKey in read.verifiedLegacyFired) return DeliveryResult.DONE
        if (!output.post(notice, zone)) return DeliveryResult.RETRY
        markFired(appointment.firedKey, now.toEpochMilli())
        return DeliveryResult.DONE
    }

    private fun handleLegacy(request: ReminderRequest.Legacy, now: Instant, zone: ZoneId): DeliveryResult {
        val read = when (val result = series.resolveLegacy(request.ref, zone, OCCURRENCE_READ_BUDGET)) {
            is LegacyResolveResult.Found -> result.detail
            is LegacyResolveResult.Indeterminate -> return retryIf(result.reason.isRetryable())
            else -> return DeliveryResult.DONE
        }
        val resolved = read.result
        if (resolved is ResolveResult.Indeterminate) return retryIf(resolved.reason.isRetryable())
        val occurrence = (resolved as? ResolveResult.Found)?.occurrence ?: return DeliveryResult.DONE
        val calendar = read.calendar?.takeIf { it.isVisible && it.eventsEnabled && !it.remoteMissing } ?: return DeliveryResult.DONE
        if (occurrence.ownerEvent.id != request.ref.eventId && occurrence.seriesMasterEvent?.id != request.ref.eventId) {
            return DeliveryResult.DONE
        }
        return when (request.action) {
            ReminderAction.FIRE -> {
                val appointment = legacyFireAppointment(request, occurrence, now, zone) ?: return DeliveryResult.DONE
                fire(ReminderNotice(occurrence, calendar, appointment.alarmKey, appointment), read, appointment, now, zone)
            }
            ReminderAction.SNOOZE -> {
                output.cancelLegacyNotice(request.ref)
                val alarm = occurrence.effective.alarms.singleOrNull()
                val appointment = alarm?.let { appointment(occurrence, it, zone) }
                if (appointment != null && appointment.expectedAt <= now) replaceSnooze(appointment, now, legacy = true)
                else if (occurrence.effective.alarms.size > 1) output.legacyNeedsNewNotice()
                DeliveryResult.DONE
            }
            ReminderAction.SNOOZE_FIRE -> {
                if (occurrence.effective.alarms.isEmpty()) return DeliveryResult.DONE
                val token = DefaultOccurrenceIdCodec.encode(occurrence.id)
                val key = legacyDeliveryKey(request, token)
                if (key in read.firedAtMs) return DeliveryResult.DONE
                val tag = "legacy-snooze-fire.$token"
                if (!output.post(ReminderNotice(occurrence, calendar, tag, null), zone)) return DeliveryResult.RETRY
                markFired(key, now.toEpochMilli())
                DeliveryResult.DONE
            }
        }
    }
}

private fun retryIf(retry: Boolean): DeliveryResult = if (retry) DeliveryResult.RETRY else DeliveryResult.DONE

private fun validatedNotice(read: DetailRead, appointment: AlarmAppointment, zone: ZoneId): ReminderNotice? {
    val calendar = read.calendar?.takeIf { it.isVisible && it.eventsEnabled && !it.remoteMissing } ?: return null
    val occurrence = (read.result as? ResolveResult.Found)?.occurrence ?: return null
    if (occurrence.id != appointment.id.occurrenceId || calendar.id != occurrence.id.seriesKey.calendarId) return null
    val alarm = occurrence.effective.alarms.singleOrNull { it.index == appointment.id.index && it.trigger == appointment.id.trigger }
        ?: return null
    if (ReminderPlanner.triggerAt(occurrence, alarm, zone) != appointment.expectedAt) return null
    return ReminderNotice(occurrence, calendar, appointment.alarmKey, appointment)
}

private fun appointment(occurrence: ResolvedOccurrence, alarm: DisplayAlarm, zone: ZoneId): AlarmAppointment? =
    ReminderPlanner.triggerAt(occurrence, alarm, zone)?.let {
        AlarmAppointment(AlarmId(occurrence.id, alarm.index, alarm.trigger), it)
    }

private fun legacyFireAppointment(
    request: ReminderRequest.Legacy,
    occurrence: ResolvedOccurrence,
    now: Instant,
    zone: ZoneId,
): AlarmAppointment? {
    val ref = request.ref
    val key = request.key ?: return null
    val fields = key.removePrefix("${ref.eventId}|").takeIf { it != key }?.split('|') ?: return null
    val minutes = request.minutes
    if (fields.size != 2 || fields[1] != (minutes?.toString() ?: "abs")) return null

    val instantText = ref.occurrenceStartMs?.let { Instant.ofEpochMilli(it).toString() }
    val date = ref.allDayEpochDay?.let { runCatching { java.time.LocalDate.ofEpochDay(it) }.getOrNull() }
    val published = fields[0] == instantText || (date != null && fields[0] == date.atStartOfDay(zone).toInstant().toString())
    val candidate = fields[0] == (date?.toString() ?: instantText)
    if (!published && !candidate) return null

    val matches = occurrence.effective.alarms.mapNotNull { alarm ->
        val appointment = appointment(occurrence, alarm, zone) ?: return@mapNotNull null
        when (val trigger = alarm.trigger) {
            is AlarmSpec.Absolute -> appointment.takeIf {
                minutes == null && now in it.expectedAt..it.expectedAt.plus(ReminderPlanner.LATE_GRACE)
            }
            is AlarmSpec.Relative -> {
                val offsetMinutes = trigger.offset.toMinutes()
                val matchesMinute = when (val span = occurrence.span) {
                    is InstantRange -> {
                        val at = span.start.plus(Duration.ofMinutes(offsetMinutes))
                        minutes?.toLong() == -offsetMinutes && now in at..at.plus(ReminderPlanner.LATE_GRACE)
                    }
                    is DateRange -> {
                        val midnight = span.start.atStartOfDay(zone).toInstant()
                        val publishedAt = midnight.plus(Duration.ofMinutes(offsetMinutes))
                        val candidateAt = span.start.atStartOfDay().plusMinutes(offsetMinutes).atZone(zone).toInstant()
                        (published && minutes?.toLong() == -offsetMinutes && now in publishedAt..publishedAt.plus(ReminderPlanner.LATE_GRACE)) ||
                            (candidate && minutes?.toLong() == Duration.between(midnight, candidateAt).toMinutes() &&
                                now in candidateAt..candidateAt.plus(ReminderPlanner.LATE_GRACE))
                    }
                }
                appointment.takeIf { matchesMinute }
            }
        }
    }
    return matches.singleOrNull()
}

/** 同一在途旧广播只有一个补发凭证，独立于每条 VALARM 的 fired。 */
private fun legacyDeliveryKey(request: ReminderRequest.Legacy, token: String): String {
    val ref = request.ref
    val evidence = listOf(request.action.name, token, ref.eventId, ref.occurrenceStartMs, ref.allDayEpochDay,
        ref.targetStartMs, ref.targetEpochDay, request.key, request.minutes, request.data).joinToString("") {
        val value = it?.toString().orEmpty()
        "${value.length}:$value"
    }
    return "legacy-delivery." + Base64.getUrlEncoder().withoutPadding().encodeToString(evidence.toByteArray(Charsets.UTF_8))
}

internal fun extractTodoAlarmCandidates(
    todo: TodoRecord,
    todoEditor: VTodoEditor,
    zone: ZoneId,
): List<TodoReminderCandidate> {
    if (todo.isDeleted || todo.isQuarantined) return emptyList()
    if (todo.status.equals("COMPLETED", ignoreCase = true) || todo.status.equals("CANCELLED", ignoreCase = true)) {
        return emptyList()
    }
    val dueMs = todo.effectiveDueEpochMs ?: return emptyList()
    val parsed = todoEditor.parse(todo.icalendarData, todo.uid, zone) ?: return emptyList()
    val slotKey = VTodoRecurrenceMath.slotKeyOf(parsed, zone) ?: return emptyList()
    val dueDate = todo.dueDate
    val dueInstant = if (todo.dueIsAllDay && dueDate != null) {
        parseLocalDateOrNull(dueDate)?.atStartOfDay(zone)?.toInstant() ?: Instant.ofEpochMilli(dueMs)
    } else {
        Instant.ofEpochMilli(dueMs)
    }
    val startDate = todo.dtstartDate
    val startInstant = if (todo.dtstartIsAllDay && startDate != null) {
        parseLocalDateOrNull(startDate)?.atStartOfDay(zone)?.toInstant()
    } else {
        todo.dtstartEpochMs?.let(Instant::ofEpochMilli)
    }
    val out = ArrayList<TodoReminderCandidate>(parsed.alarms.size)
    for ((index, alarm) in parsed.alarms.withIndex()) {
        if (!alarm.isDisplay) continue
        val trigger = alarm.trigger ?: continue
        val (alarmKey, triggerAt) = when (trigger) {
            is AlarmTrigger.Absolute -> {
                if (trigger.instant.nano != 0) continue
                "$index:a:${trigger.instant.epochSecond}" to trigger.instant
            }
            is AlarmTrigger.Relative -> {
                if (trigger.duration.nano != 0) continue
                val anchor = if (trigger.relatedStart) startInstant ?: dueInstant else dueInstant
                val at = plusDurationOrNull(anchor, trigger.duration) ?: continue
                if (at.nano != 0) continue
                val side = if (trigger.relatedStart) "s" else "e"
                "$index:r:${trigger.duration.seconds}:$side" to at
            }
        }
        out += TodoReminderCandidate(
            todoId = todo.id,
            calendarId = todo.calendarId,
            slotKey = slotKey,
            alarmKey = alarmKey,
            triggerAt = triggerAt,
            effectiveDueEpochMs = dueMs,
            status = todo.status,
            isQuarantined = todo.isQuarantined,
            isDeleted = todo.isDeleted,
        )
    }
    return out
}

private fun parseLocalDateOrNull(text: String): LocalDate? = try {
    LocalDate.parse(text)
} catch (_: DateTimeException) {
    null
}

private fun plusDurationOrNull(anchor: Instant, duration: Duration): Instant? = try {
    anchor.plus(duration)
} catch (_: DateTimeException) {
    null
} catch (_: ArithmeticException) {
    null
}
