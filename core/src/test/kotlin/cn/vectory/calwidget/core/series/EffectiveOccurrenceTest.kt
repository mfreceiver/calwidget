package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.TEST_UTC
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.assemble
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.component
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class EffectiveOccurrenceTest {
    @Test
    fun `序列 优先于 时间戳，版本平局再比较分离资源 路径和源序位`() {
        val rid = "RECURRENCE-ID:20260102T090000Z"
        val start = "DTSTART:20260103T100000Z"
        val stamp = "DTSTAMP:20251231T130000Z"
        val master = row("master", component("DTSTART:20260101T090000Z"),
            component("$rid\n$start\nSEQUENCE:2\n$stamp\nSUMMARY:内嵌"),
            href = "/zz")
        val highStampLowSequence = row("low-seq", component("$rid\n$start\nSEQUENCE:1\nDTSTAMP:20260101T000000Z\nSUMMARY:低序列"),
            href = "/zz-detached")
        val lowStampHighHref = row("low-stamp", component("$rid\n$start\nSEQUENCE:2\nDTSTAMP:20251231T120000Z\nSUMMARY:低时间戳"),
            href = "/yz")
        val a = row("a", component("$rid\n$start\nSEQUENCE:2\n$stamp\nSUMMARY:小路径"), href = "/a")
        val b = row("b", component("$rid\n$start\nSEQUENCE:2\n$stamp\nSUMMARY:较小序位"),
            component("UID:other\nDTSTART:20260101T010000Z"),
            component("""
                $rid
                $start
                SEQUENCE:2
                $stamp
                SUMMARY:更正后
                LOCATION:会议室
                DESCRIPTION:第一行\n第二行
                BEGIN:VALARM
                ACTION:AUDIO
                TRIGGER:-PT15M
                END:VALARM
                BEGIN:VALARM
                ACTION:DISPLAY
                TRIGGER:-PT15M
                END:VALARM
                BEGIN:VALARM
                ACTION:DISPLAY
                TRIGGER:-PT15M
                END:VALARM
                BEGIN:VALARM
                ACTION:DISPLAY
                TRIGGER;RELATED=END:-PT5M
                END:VALARM
                BEGIN:VALARM
                ACTION:DISPLAY
                TRIGGER;VALUE=DATE-TIME:20260103T093000Z
                END:VALARM
                BEGIN:VALARM
                ACTION:DISPLAY
                TRIGGER;VALUE=DATE-TIME:20260103T093000Z
                END:VALARM
            """), href = "/b")
        val rows = listOf(lowStampHighHref, a, b, master, highStampLowSequence, b)
        val ready = assemble(*rows.toTypedArray())
        val reordered = assemble(*rows.reversed().toTypedArray())
        assertEquals(ready, reordered)
        val series = ready.series
        val slot = RecurrenceSlot.ExactInstant(Instant.parse("2026-01-02T09:00:00Z"))
        val winner = series.overrides.getValue(slot)
        val sameAlarmTime = AlarmSpec.Absolute(Instant.parse("2026-01-03T09:30:00Z"))
        val offset = AlarmSpec.Relative(Duration.ofMinutes(-15))
        val occurrence = ResolvedOccurrence(
            OccurrenceId.Recurring(series.key, slot), requireNotNull(winner.span(TEST_UTC)),
            winner.effective, winner.ref, series.master?.ref,
        )
        assertEquals(ComponentRef(b, 2), occurrence.owner)
        assertEquals(master, occurrence.seriesMasterEvent)
        assertEquals("更正后", occurrence.effective.summary)
        assertEquals("会议室", occurrence.effective.location)
        assertEquals("第一行\n第二行", occurrence.effective.description)
        assertEquals(listOf(DisplayAlarm(1, offset), DisplayAlarm(2, offset),
            DisplayAlarm(4, sameAlarmTime), DisplayAlarm(5, sameAlarmTime)), occurrence.effective.alarms)
        assertEquals(7, series.components.size)
        assertEquals(6, ready.originalSlots.size)
        assertEquals(setOf(slot), ready.originalSlots.values.toSet())
    }

    @Test
    fun `合法 UTC 时间戳先于缺失或非 UTC 时间戳，本地键先于 href`() {
        val start = "DTSTART:20260101T090000Z"
        val invalid = row("invalid", component("$start\nDTSTAMP:20261231T130000"), href = "/zzz")
        val local = row("local", component("$start\nDTSTAMP:19691231T130000Z"), href = null)
        val remote = row("remote", component("$start\nDTSTAMP:19691231T130000Z"), href = "/a")
        assertEquals(remote, assemble(remote, invalid, local).series.master?.ref?.event)
        assertEquals(local, assemble(invalid, local).series.master?.ref?.event)
    }

    @Test
    fun `无主改型例外保留 RID 域，撤销仅在胜出时占用槽位`() {
        val rid = "RECURRENCE-ID;TZID=America/New_York:20260102T090000"
        val active = row("active", component("$rid\nDTSTART;VALUE=DATE:20260104\nSEQUENCE:9"))
        val cancelled = row("cancelled", component("$rid\nSTATUS:CANCELLED"))
        val activeSeries = assemble(active).series
        val slot = RecurrenceSlot.ExactInstant(Instant.parse("2026-01-02T14:00:00Z"))
        val winner = activeSeries.overrides.getValue(slot)
        val occurrence = ResolvedOccurrence(OccurrenceId.Recurring(activeSeries.key, slot),
            requireNotNull(winner.span(TEST_UTC)), winner.effective, winner.ref, null)
        assertTrue(occurrence.isOverride)
        assertTrue(occurrence.isRecurringSeries)
        assertNull(occurrence.seriesMasterEvent)
        assertTrue(occurrence.span is DateRange)
        assertEquals("", occurrence.effective.summary)

        val reopened = assemble(active, cancelled)
        assertTrue(reopened.series.cancelledSlots.isEmpty())
        assertEquals(winner, reopened.series.overrides.getValue(slot))
        assertEquals(setOf(slot), reopened.originalSlots.values.toSet())
        assertEquals(2, reopened.originalSlots.size)
        assertNull(reopened.series.components.single { it.cancelled }.parsed)
        assertNull(reopened.series.master)

        val highCancellation = row("latest", component("$rid\nSTATUS:CANCELLED\nSEQUENCE:10"))
        val suppressed = assemble(active, cancelled, highCancellation)
        assertEquals(setOf(slot), suppressed.series.cancelledSlots)
        assertTrue(suppressed.series.overrides.isEmpty())
        assertEquals(3, suppressed.originalSlots.size)
    }

    @Test
    fun `坏的胜者不会被低版本替换且主撤销整组生效`() {
        val active = row("active", component("DTSTART:20260101T090000Z"))
        val badWinner = row("bad", component("DTSTART:20260132T090000Z\nSEQUENCE:2"))
        val cancelled = row("cancelled", component("SEQUENCE:3\nSTATUS:CANCELLED"))
        val assembler = SeriesAssembler()
        val key = SeriesKey("c", "u")
        assertEquals(SeriesAssembly.Unavailable(StopReason.INVALID_DATA),
            assembler.assemble(listOf(active, badWinner), TEST_UTC)[key])
        val ready = assembler.assemble(listOf(active, badWinner, cancelled), TEST_UTC).getValue(key) as SeriesAssembly.Ready
        assertEquals(true, ready.series.master?.cancelled)
        assertNull(ready.series.master?.parsed)
    }

    @Test
    fun `带 RANGE 的落选 RID 也使整组未决，优先于主撤销`() {
        val active = row("active", component("DTSTART:20260101T090000Z"))
        val cancelled = row("cancelled", component("SEQUENCE:3\nSTATUS:CANCELLED"))
        val ranged = row("r", component("""
            RECURRENCE-ID;RANGE=THISANDFUTURE:20260102T140000Z
            DTSTART:20260102T150000Z
        """))
        val winner = row("winner", component("""
            RECURRENCE-ID:20260102T140000Z
            DTSTART:20260102T150000Z
            SEQUENCE:1
        """))
        for (master in listOf(active, cancelled)) {
            assertEquals(SeriesAssembly.Unavailable(StopReason.UNSUPPORTED),
                SeriesAssembler().assemble(listOf(master, ranged, winner), TEST_UTC)[SeriesKey("c", "u")])
        }
    }

    @Test
    fun `坏的活动 RID 胜者即使已被 EXDATE 排除也使整组未决`() {
        val master = row("master", component("DTSTART:20260101T090000Z\nEXDATE:20260102T090000Z"))
        val rid = "RECURRENCE-ID:20260102T090000Z"
        val valid = row("valid", component("$rid\nDTSTART:20260103T090000Z"))
        val bad = row("bad", component("$rid\nSEQUENCE:2"))
        val lowCancellation = row("cancelled", component("$rid\nSTATUS:CANCELLED\nSEQUENCE:1"))
        assertEquals(SeriesAssembly.Unavailable(StopReason.INVALID_DATA),
            SeriesAssembler().assemble(listOf(master, valid, bad, lowCancellation), TEST_UTC)[SeriesKey("c", "u")])
    }

    @Test
    fun `只验证胜出主的规则，多条不同规则保为来源且不能执行`() {
        val duplicate = row("duplicate", component("""
            DTSTART:20260101T090000Z
            RRULE:FREQ=DAILY
            RRULE:FREQ=WEEKLY
        """))
        val valid = row("valid", component("""
            SEQUENCE:1
            DTSTART:20260101T090000Z
            RRULE:FREQ=DAILY
            RRULE:FREQ=DAILY
        """))
        val key = SeriesKey("c", "u")
        assertEquals(SeriesAssembly.Unavailable(StopReason.UNSUPPORTED),
            SeriesAssembler().assemble(listOf(duplicate), TEST_UTC)[key])
        val series = assemble(duplicate, valid).series
        assertEquals(valid, series.master?.ref?.event)
        assertEquals(ComponentRef(duplicate, 0), series.components.first { it.ref.event == duplicate }.ref)

        val bad = row("bad", component("DTSTART:20260101T090000Z\nRRULE:FREQ=MONTHLY;BYDAY=54MO"))
        assertEquals(SeriesAssembly.Unavailable(StopReason.INVALID_DATA),
            SeriesAssembler().assemble(listOf(bad), TEST_UTC)[key])
        assertEquals(valid, assemble(bad, valid).series.master?.ref?.event)
    }

    @Test
    fun `正常规则和空规则并存时报告无效数据`() {
        val assembler = SeriesAssembler()
        val key = SeriesKey("c", "u")
        val rules = listOf("RRULE:FREQ=DAILY", "RRULE:")
        for (orderedRules in listOf(rules, rules.reversed())) {
            val event = row("master", component("DTSTART:20260101T090000Z\n${orderedRules.joinToString("\n")}"))
            assertEquals(SeriesAssembly.Unavailable(StopReason.INVALID_DATA),
                assembler.assemble(listOf(event), TEST_UTC).getValue(key))
        }
    }

    @Test
    fun `全天显式结束无效时忽略 DURATION 并回退到一日`() {
        val editor = DefaultIcsEditor()
        val start = LocalDate.of(2026, 1, 2)
        val endDates = mapOf(
            "DTEND:bad" to start.plusDays(1),
            "DTEND:20260106T000000Z" to start.plusDays(1),
            "DTEND;VALUE=DATE:20260101" to start.plusDays(1),
            "DTEND;VALUE=DATE:20260106" to start.plusDays(4),
            "" to start.plusDays(3),
        )
        for ((dtEnd, expectedEnd) in endDates) {
            val event = row("master", component("DTSTART;VALUE=DATE:20260102\nDURATION:P3D\n$dtEnd"))
            val master = requireNotNull(assemble(event).series.master)
            assertEquals(dtEnd, DateRange(start, expectedEnd), master.span(TEST_UTC))
            val index = editor.index(event.icalendarData, "u", TEST_UTC)
            assertEquals(dtEnd, start, index.allDayStartDate)
            assertEquals(dtEnd, expectedEnd, index.allDayEndDateExcl)
        }
    }

    @Test
    fun `DATE EXDATE 在主时区按原槽的日匹配而不创建系列`() {
        val master = row("master", component("DTSTART;TZID=America/New_York:20260101T230000\nEXDATE;VALUE=DATE:20260101"))
        val series = assemble(master).series
        assertFalse(series.recurring)
        val start = requireNotNull(series.master)
        val slot = requireNotNull(start.startSlot(TEST_UTC))
        assertTrue(series.exclusions.excludes(slot, start.startZone(TEST_UTC)))
        assertFalse(series.exclusions.excludes(slot, TEST_UTC))
    }
}

internal object SeriesAssemblyFixtures {
    val TEST_UTC: ZoneId = ZoneOffset.UTC

    fun component(body: String): String {
        val properties = body.trimIndent()
        val uid = if (properties.lineSequence().any { it.startsWith("UID:") }) "" else "UID:u\n"
        return "BEGIN:VEVENT\n$uid$properties\nEND:VEVENT"
    }

    fun row(id: String, vararg contents: String, uid: String = "u", href: String? = "/$id"): Event =
        Event(
            id = id, calendarId = "c", uid = uid, remoteHref = href, etag = null,
            icalendarData = "BEGIN:VCALENDAR\n${contents.joinToString("\n")}\nEND:VCALENDAR\n",
            summary = "旧索引", description = null, location = null, isAllDay = false, startEpochMs = 0, endEpochMs = 0,
            allDayStartDate = null, allDayEndDateExcl = null, timezoneId = null, isFloating = false, rrule = null,
            recurrenceId = null, reminderMinutes = null, syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null,
            conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null, deletedAtMs = null,
            createdAtMs = 0, updatedAtMs = 0,
        )

    fun assemble(vararg events: Event, zone: ZoneId = TEST_UTC): SeriesAssembly.Ready =
        SeriesAssembler().assemble(events.toList(), zone).getValue(SeriesKey("c", events.first().uid)) as SeriesAssembly.Ready
}
