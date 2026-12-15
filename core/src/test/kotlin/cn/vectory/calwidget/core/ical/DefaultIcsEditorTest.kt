package cn.vectory.calwidget.core.ical

import cn.vectory.calwidget.core.model.EventDraft
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.storage.FakeIcsEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** RecurrencePreset.Freq 嵌套在 data class 内，这里起个别名。 */
private typealias Freq = RecurrencePreset.Freq

class DefaultIcsEditorTest : IcsTestBase() {
    private val now = Instant.parse("2026-02-01T00:00:00Z")
    private val t0 = Instant.parse("2026-01-01T01:00:00Z") // 2026-01-01 09:00 Asia/Shanghai

    private val longX = "X-LONG-NOTE:" + "a".repeat(89) // 100 字节
    private val attendee = "ATTENDEE;CN=\"Zhang, San; Mr.\";ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:zhangsan@example.com"
    private val location = "LOCATION;X-ORDER=2;LANGUAGE=zh-CN:3F 大会议室"
    private val foldedRrule1 = "RRULE:FREQ=YEARLY;BYMONTH=1,2,3,4,5,6,7,8,9,10,11,12;BYMONTHDAY=1,2,3,4,5,6,7"
    private val foldedRrule2 = " ,8,9,10,11,12,13,14,15;COUNT=100"

    private val audioValarm = listOf("BEGIN:VALARM", "ACTION:AUDIO", "TRIGGER:-PT30M", "END:VALARM")

    private fun richIcs(): String = ics(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Example//Test//ZH", "CALSCALE:GREGORIAN", "METHOD:PUBLISH", "X-WR-CALNAME:工作",
        "BEGIN:VTIMEZONE", "TZID:Asia/Shanghai", "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0800", "TZNAME:CST", "END:STANDARD", "END:VTIMEZONE",
        "BEGIN:VEVENT", "UID:e1", "CREATED:20251201T000000Z", "DTSTAMP:20251201T000000Z", "LAST-MODIFIED:20251201T000000Z",
        "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000", "SUMMARY:旧标题",
        "DESCRIPTION:旧描述\\n第二行", location, attendee, longX, "STATUS:CONFIRMED", "CLASS:PRIVATE", "URL:http://example.com/x",
        *audioValarm.toTypedArray(),
        "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:old", "TRIGGER:-PT10M", "END:VALARM",
        "END:VEVENT", "END:VCALENDAR",
    )

    private fun line(text: String, prefix: String): String = logical(text).single { it.startsWith(prefix) }

    private fun timedDraft(
        ics: String, uid: String, zone: java.time.ZoneId = shanghai, summary: String = "x", shift: Duration = Duration.ZERO,
        reminders: List<ReminderSpec> = emptyList(), recurrence: RruleEdit = RruleEdit.None, description: String? = null, location: String? = null,
    ): EventDraft {
        val idx = editor.index(ics, uid, zone)
        return EventDraft(summary, EventTiming.Timed(Instant.ofEpochMilli(idx.startEpochMs).plus(shift), Instant.ofEpochMilli(idx.endEpochMs).plus(shift)), description, location, recurrence, reminders)
    }

    // ------------------------------------------------------------------ create

    @Test
    fun createTimedEventIsCanonical() {
        val draft = EventDraft(
            summary = "周会", timing = EventTiming.Timed(t0, t0.plusSeconds(3600)),
            description = "带 \n 换行", location = "A;B, C", reminders = listOf(ReminderSpec.BeforeStart(15)),
        )
        val out = editor.create(draft, "uid-1", now)
        val expected = ics(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Android Calendar//ZH", "CALSCALE:GREGORIAN",
            "BEGIN:VEVENT", "UID:uid-1", "DTSTAMP:20260201T000000Z", "CREATED:20260201T000000Z", "LAST-MODIFIED:20260201T000000Z", "SEQUENCE:0",
            "DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", "SUMMARY:周会", "DESCRIPTION:带 \\n 换行", "LOCATION:A\\;B\\, C",
            "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:周会", "TRIGGER:-PT15M", "END:VALARM",
            "END:VEVENT", "END:VCALENDAR",
        )
        assertEquals(expected, out)
        assertEquals(out, IcsDocument.parse(out).serialize()) // 已是规范折行形态
        val parsed = editor.parse(out)
        assertEquals("-//CalWidget//Android Calendar//ZH", parsed.prodId)
        val e = parsed.events.single()
        assertEquals("uid-1", e.uid)
        assertEquals("周会", e.summary)
        assertEquals("带 \n 换行", e.description)
        assertEquals("A;B, C", e.location)
        assertEquals(IcsDateTime("20260101T010000Z", isUtc = true), e.dtStart)
        assertEquals(AlarmTrigger.Relative(Duration.ofMinutes(-15), relatedStart = true), e.alarms.single().trigger)
        assertTrue(e.alarms.single().isDisplay)
        assertEquals(0, e.sequence)
        val idx = editor.index(out, "uid-1", berlin)
        assertEquals(t0.toEpochMilli(), idx.startEpochMs)
        assertEquals(t0.plusSeconds(3600).toEpochMilli(), idx.endEpochMs)
        assertFalse(idx.isAllDay)
        assertFalse(idx.isFloating)
        assertNull(idx.timezoneId)
        assertEquals(15, idx.reminderMinutes)
    }

    @Test
    fun createAllDayEventUsesExclusiveDates() {
        val out = editor.create(EventDraft("全天", EventTiming.AllDay(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 3))), "uid-2", now)
        val lines = logical(out)
        assertEquals(listOf("DTSTART;VALUE=DATE:20260101"), lines.filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND;VALUE=DATE:20260103"), lines.filter { it.startsWith("DTEND") })
        assertFalse(lines.any { it.startsWith("VALARM") || it.startsWith("BEGIN:VALARM") })
        val idx = editor.index(out, "uid-2", shanghai)
        assertTrue(idx.isAllDay)
        assertEquals(LocalDate.of(2026, 1, 1), idx.allDayStartDate)
        assertEquals(LocalDate.of(2026, 1, 3), idx.allDayEndDateExcl)
        assertNull(idx.reminderMinutes)
    }

    @Test
    fun createAllDayRemindersAreSignedDurationsFromStartOfDay() {
        val timing = EventTiming.AllDay(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2))
        val both = editor.create(EventDraft("全天", timing, reminders = listOf(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)), ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)))), "u", now)
        assertEquals(
            ics(
                "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:全天", "TRIGGER;RELATED=START:-PT3H", "END:VALARM",
                "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:全天", "TRIGGER;RELATED=START:PT9H", "END:VALARM",
            ),
            logical(both).filter { it.startsWith("BEGIN:VALARM") || it.startsWith("ACTION") || it.startsWith("DESCRIPTION:全天") || it.startsWith("TRIGGER") || it.startsWith("END:VALARM") }
                .joinToString("\r\n", "", "\r\n"),
        )
        assertEquals(180, editor.index(both, "u", shanghai).reminderMinutes)
        val morningOnly = editor.create(EventDraft("全天", timing, reminders = listOf(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0)))), "u", now)
        assertEquals("TRIGGER;RELATED=START:PT9H", line(morningOnly, "TRIGGER"))
        assertEquals(-540, editor.index(morningOnly, "u", shanghai).reminderMinutes)
        val eveningOnly = editor.create(EventDraft("全天", timing, reminders = listOf(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)))), "u", now)
        assertEquals("TRIGGER;RELATED=START:-PT3H", line(eveningOnly, "TRIGGER"))
        assertEquals(180, editor.index(eveningOnly, "u", berlin).reminderMinutes)
    }

    @Test
    fun createFloatingTimedEventUsesSystemDefaultWallTime() {
        val out = editor.create(EventDraft("浮动", EventTiming.Timed(t0, t0.plusSeconds(3600), floating = true)), "u", now)
        assertEquals(listOf("DTSTART:20260101T090000"), logical(out).filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND:20260101T100000"), logical(out).filter { it.startsWith("DTEND") })
        val idx = editor.index(out, "u", shanghai)
        assertTrue(idx.isFloating)
        assertEquals(t0.toEpochMilli(), idx.startEpochMs)
        assertNull(idx.timezoneId)
        // BeforeStart(0) → PT0S
        val zero = editor.create(EventDraft("零", EventTiming.Timed(t0, t0.plusSeconds(3600)), reminders = listOf(ReminderSpec.BeforeStart(0))), "u", now)
        assertEquals("TRIGGER:PT0S", line(zero, "TRIGGER"))
    }

    @Test
    fun createFloatingTimedEventUsesExplicitWallTime() {
        val draft = EventDraft("浮动", EventTiming.Timed(t0, t0.plusSeconds(3600), floating = true))
        val inUtc = editor.create(draft, "u", now, utc)
        val inBerlin = editor.create(draft, "u", now, berlin)
        assertEquals("DTSTART:20260101T010000", line(inUtc, "DTSTART"))
        assertEquals("DTEND:20260101T020000", line(inUtc, "DTEND"))
        assertEquals("DTSTART:20260101T020000", line(inBerlin, "DTSTART"))
        assertEquals("DTEND:20260101T030000", line(inBerlin, "DTEND"))
    }

    @Test
    fun createAllDayReminderUsesExplicitZoneAcrossDstGap() {
        val date = LocalDate.of(2026, 3, 8)
        val draft = EventDraft(
            "全天", EventTiming.AllDay(date, date.plusDays(1)),
            reminders = listOf(ReminderSpec.AllDayAt(0, LocalTime.of(9, 0))),
        )
        val inUtc = editor.create(draft, "u", now, utc)
        val inNewYork = editor.create(draft, "u", now, ZoneId.of("America/New_York"))
        assertEquals("TRIGGER;RELATED=START:PT9H", line(inUtc, "TRIGGER"))
        assertEquals("TRIGGER;RELATED=START:PT8H", line(inNewYork, "TRIGGER"))
    }

    @Test
    fun oldFakeRejectsComponentWrites() {
        val fake = FakeIcsEditor()
        val source = richIcs()
        val slot = RecurrenceSlot.ExactInstant(t0)
        assertThrows(UnsupportedOperationException::class.java) {
            fake.addExdate(source, masterIndex = 0, slot = slot, now = now, systemZone = utc)
        }
        assertThrows(UnsupportedOperationException::class.java) {
            fake.removeComponents(source, indices = setOf(0), now = now, systemZone = utc)
        }
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun createWritesRruleOnlyForPreset() {
        val timing = EventTiming.Timed(t0, t0.plusSeconds(3600))
        val preset = RecurrencePreset(Freq.WEEKLY, byDay = listOf(DayOfWeek.WEDNESDAY, DayOfWeek.MONDAY), count = 10)
        val out = editor.create(EventDraft("重复", timing, recurrence = RruleEdit.Preset(preset)), "u", now)
        assertEquals("RRULE:FREQ=WEEKLY;WKST=MO;BYDAY=MO,WE;COUNT=10", line(out, "RRULE"))
        assertEquals(preset.toRruleText(false), RecurrencePreset.fromRruleText(line(out, "RRULE").substringAfter(":"))?.toRruleText(false)) // BYDAY 顺序无关
        assertEquals("UNTIL=20260331T235959Z", RecurrencePreset(Freq.DAILY, until = LocalDate.of(2026, 3, 31)).toRruleText(allDay = false).substringAfter(";"))
        assertFalse(logical(editor.create(EventDraft("不重复", timing), "u", now)).any { it.startsWith("RRULE") })
        assertFalse(logical(editor.create(EventDraft("保留", timing, recurrence = RruleEdit.KeepOriginal), "u", now)).any { it.startsWith("RRULE") })
    }

    // ------------------------------------------------------------------ parse

    @Test
    fun parseExtractsEventsTimezonesAndAlarms() {
        val parsed = editor.parse(richIcs())
        assertEquals("-//Example//Test//ZH", parsed.prodId)
        assertEquals(listOf("Asia/Shanghai"), parsed.vtimezones.keys.toList())
        assertTrue(parsed.vtimezones.getValue("Asia/Shanghai").startsWith("BEGIN:VTIMEZONE\r\n"))
        assertTrue(parsed.vtimezones.getValue("Asia/Shanghai").endsWith("TZOFFSETTO:+0800\r\nTZNAME:CST\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\n"))
        val e = parsed.events.single()
        assertEquals("e1", e.uid)
        assertEquals("旧标题", e.summary)
        assertEquals("旧描述\n第二行", e.description)
        assertEquals("3F 大会议室", e.location)
        assertEquals(IcsDateTime("20260101T090000", tzid = "Asia/Shanghai"), e.dtStart)
        assertEquals(IcsDateTime("20260101T100000", tzid = "Asia/Shanghai"), e.dtEnd)
        assertNull(e.duration)
        assertNull(e.rrule)
        assertEquals("CONFIRMED", e.status)
        assertNull(e.sequence)
        assertEquals(listOf("AUDIO", "DISPLAY"), e.alarms.map { it.action })
        assertEquals(AlarmTrigger.Relative(Duration.ofMinutes(-30), relatedStart = true), e.alarms[0].trigger)
        assertEquals("old", e.alarms[1].description)
        assertEquals(listOf(e.alarms[1]), e.displayAlarms)
        assertEquals(e, parsed.mainEvent("e1"))
        assertEquals(e, parsed.mainEvent())
    }

    @Test
    fun parseReadsAbsoluteAndEndRelatedTriggers() {
        val text = ics(
            "BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART:20260101T010000Z", "DTEND:20260101T020000Z",
            "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260101T003000Z", "END:VALARM",
            "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;RELATED=END:-PT10M", "END:VALARM",
            "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;VALUE=DURATION:-PT5M", "END:VALARM",
            "BEGIN:VALARM", "ACTION:NONE", "TRIGGER;VALUE=DATE-TIME;TZID=Asia/Shanghai:20260101T003000", "END:VALARM",
            "END:VEVENT", "END:VCALENDAR",
        )
        val triggers = editor.parse(text).events.single().alarms.map { it.trigger }
        assertEquals(AlarmTrigger.Absolute(Instant.parse("2026-01-01T00:30:00Z"), utc), triggers[0])
        assertEquals(AlarmTrigger.Relative(Duration.ofMinutes(-10), relatedStart = false), triggers[1])
        assertEquals(AlarmTrigger.Relative(Duration.ofMinutes(-5), relatedStart = true), triggers[2])
        assertEquals(AlarmTrigger.Absolute(Instant.parse("2025-12-31T16:30:00Z"), shanghai), triggers[3])
        val idx = editor.index(text, "a", utc)
        assertEquals(30, idx.reminderMinutes) // END 相关的 -PT10M 触发于 01:50Z → 提前量 -50，取最早的 00:30Z → 30
    }

    @Test
    fun parseWithoutVeventGivesEmptyCalendar() {
        val parsed = editor.parse(ics("BEGIN:VCALENDAR", "BEGIN:VTODO", "UID:t", "END:VTODO", "END:VCALENDAR"))
        assertTrue(parsed.events.isEmpty())
        assertNull(parsed.mainEvent())
        assertNull(parsed.mainEvent("nope"))
    }

    // ------------------------------------------------------------------ index

    @Test
    fun indexAllDayEpochsDependOnZone() {
        val text = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;VALUE=DATE:20260101", "DTEND;VALUE=DATE:20260102", "SUMMARY:元旦", "END:VEVENT", "END:VCALENDAR")
        val inShanghai = editor.index(text, "a", shanghai)
        val inBerlin = editor.index(text, "a", berlin)
        val inUtc = editor.index(text, "a", utc)
        assertEquals(LocalDate.of(2026, 1, 1).atStartOfDay(shanghai).toInstant().toEpochMilli(), inShanghai.startEpochMs)
        assertEquals(LocalDate.of(2026, 1, 2).atStartOfDay(shanghai).toInstant().toEpochMilli(), inShanghai.endEpochMs)
        assertEquals(LocalDate.of(2026, 1, 1).atStartOfDay(berlin).toInstant().toEpochMilli(), inBerlin.startEpochMs)
        assertEquals(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(), inUtc.startEpochMs)
        assertNotEquals(inShanghai.startEpochMs, inBerlin.startEpochMs)
        assertEquals(inShanghai.startEpochMs + 8 * 3600_000L, inUtc.startEpochMs)
        assertTrue(inUtc.isAllDay)
        assertEquals("元旦", inUtc.summary)
        assertNull(inUtc.timezoneId)
        assertFalse(inUtc.isFloating)
        assertEquals(LocalDate.of(2026, 1, 1), inUtc.allDayStartDate)
        assertEquals(LocalDate.of(2026, 1, 2), inUtc.allDayEndDateExcl)
        // 无 DTEND 的全天事件 = 一天
        val single = editor.index(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;VALUE=DATE:20260101", "END:VEVENT", "END:VCALENDAR"), "a", utc)
        assertEquals(single.startEpochMs + 86_400_000L, single.endEpochMs)
        // 全天 + DURATION
        val twoDays = editor.index(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;VALUE=DATE:20260101", "DURATION:P2D", "END:VEVENT", "END:VCALENDAR"), "a", utc)
        assertEquals(LocalDate.of(2026, 1, 3), twoDays.allDayEndDateExcl)
    }

    @Test
    fun indexTimedVariants() {
        val durationBased = editor.index(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART:20260101T090000Z", "DURATION:P1DT1H", "END:VEVENT", "END:VCALENDAR"), "a", berlin)
        assertEquals(Instant.parse("2026-01-01T09:00:00Z").toEpochMilli(), durationBased.startEpochMs)
        assertEquals(Instant.parse("2026-01-02T10:00:00Z").toEpochMilli(), durationBased.endEpochMs)
        assertNull(durationBased.timezoneId)
        assertFalse(durationBased.isFloating)

        val floating = editor.index(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART:20260101T090000", "DTEND:20260101T100000", "END:VEVENT", "END:VCALENDAR"), "a", berlin)
        assertEquals(Instant.parse("2026-01-01T08:00:00Z").toEpochMilli(), floating.startEpochMs)
        assertTrue(floating.isFloating)
        assertNull(floating.timezoneId)

        val zoned = editor.index(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND:20260101T030000Z", "END:VEVENT", "END:VCALENDAR"), "a", berlin)
        assertEquals(Instant.parse("2026-01-01T01:00:00Z").toEpochMilli(), zoned.startEpochMs)
        assertEquals("Asia/Shanghai", zoned.timezoneId)

        val windows = editor.index(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;TZID=China Standard Time:20260101T090000", "END:VEVENT", "END:VCALENDAR"), "a", berlin)
        assertEquals(zoned.startEpochMs, windows.startEpochMs)
        assertEquals("Asia/Shanghai", windows.timezoneId)
        assertEquals(windows.startEpochMs + 1000, windows.endEpochMs) // 无 DTEND/DURATION → 1 秒

        val utcNamed = editor.index(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;TZID=UTC:20260101T090000", "END:VEVENT", "END:VCALENDAR"), "a", berlin)
        assertNull(utcNamed.timezoneId)
    }

    @Test
    fun indexReminderMinutes() {
        fun withAlarm(vararg alarm: String): Int? = editor.index(
            ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", *alarm, "END:VEVENT", "END:VCALENDAR"), "a", utc,
        ).reminderMinutes

        assertEquals(15, withAlarm("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "END:VALARM"))
        assertEquals(30, withAlarm("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:20260101T003000Z", "END:VALARM"))
        assertEquals(-10, withAlarm("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:PT10M", "END:VALARM"))
        assertEquals(30, withAlarm("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT10M", "END:VALARM", "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT30M", "END:VALARM"))
        assertEquals(60, withAlarm("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT1H", "END:VALARM", "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT10M", "END:VALARM"))
        assertNull(withAlarm("BEGIN:VALARM", "ACTION:AUDIO", "TRIGGER:-PT10M", "END:VALARM"))
        assertNull(withAlarm("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;VALUE=DATE-TIME:garbage", "END:VALARM"))
        assertNull(withAlarm())
    }

    @Test
    fun indexWithoutVeventThrows() {
        try {
            editor.index(ics("BEGIN:VCALENDAR", "END:VCALENDAR"), "x", utc)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("VCALENDAR 中没有 VEVENT", e.message)
        }
        try {
            editor.update(ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:b", "DTSTART:20260101T010000Z", "END:VEVENT", "END:VCALENDAR"), "missing", timedDraft(richIcs(), "e1"), now, utc)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("missing"))
        }
    }

    // ------------------------------------------------------------------ update

    @Test
    fun updatePreservesUnrelatedBytesAndBumpsRevision() {
        val input = richIcs()
        val out = editor.update(input, "e1", timedDraft(input, "e1", summary = "新标题", description = "旧描述\n第二行", location = "3F 大会议室", reminders = listOf(ReminderSpec.BeforeStart(15))), now, shanghai)
        val lines = logical(out)
        // 未受管内容逐字节不变（含 100 字节的 X- 行、不寻常参数顺序的 LOCATION、带引号参数的 ATTENDEE）
        listOf(attendee, longX, location, "STATUS:CONFIRMED", "CLASS:PRIVATE", "URL:http://example.com/x", "CREATED:20251201T000000Z",
            "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000", "METHOD:PUBLISH", "X-WR-CALNAME:工作", "PRODID:-//Example//Test//ZH").forEach {
            assertTrue(it, lines.contains(it))
        }
        assertTrue(out.contains("\r\n$longX\r\n")) // 原本未折行的长行保持原物理形态
        assertEquals(component(input, "VTIMEZONE"), component(out, "VTIMEZONE"))
        // 受管内容
        assertEquals(listOf("SUMMARY:新标题"), lines.filter { it.startsWith("SUMMARY") })
        assertEquals("DTSTAMP:20260201T000000Z", line(out, "DTSTAMP"))
        assertEquals("LAST-MODIFIED:20260201T000000Z", line(out, "LAST-MODIFIED"))
        assertEquals("SEQUENCE:1", line(out, "SEQUENCE")) // 缺失 → 1
        // DISPLAY VALARM 按草稿重写（原位）；AUDIO VALARM 逐字节不变
        assertEquals(ics(*audioValarm.toTypedArray()), component(out, "VALARM", 0))
        assertEquals(ics("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:新标题", "TRIGGER:-PT15M", "END:VALARM"), component(out, "VALARM", 1))
        val vevent = IcsDocument.parse(out).findComponents("VEVENT").single()
        assertEquals(listOf("VALARM", "VALARM"), vevent.children.map { it.name })
        assertEquals(listOf("SUMMARY:新标题"), vevent.props("SUMMARY").map { it.raw }) // 只看 VEVENT 直接属性（VALARM 内也有 DESCRIPTION）
        assertEquals(listOf("DESCRIPTION:旧描述\\n第二行"), vevent.props("DESCRIPTION").map { it.raw })
    }

    @Test
    fun updateReplacesDisplayAlarmsAndKeepsAudioByteForByte() {
        val input = richIcs()
        val out = editor.update(input, "e1", timedDraft(input, "e1", summary = "新标题", description = "旧描述\n第二行", location = "3F 大会议室", reminders = listOf(ReminderSpec.BeforeStart(15))), now, shanghai)
        val lines = logical(out)
        assertEquals(1, lines.count { it == "ACTION:DISPLAY" })
        assertEquals(1, lines.count { it.startsWith("TRIGGER") && it.contains("PT15M") })
        assertFalse(lines.contains("TRIGGER:-PT10M"))
        assertEquals(component(input, "VALARM", 0), component(out, "VALARM", 0))
        assertEquals(ics("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:新标题", "TRIGGER:-PT15M", "END:VALARM"), component(out, "VALARM", 1))
        assertEquals(15, editor.index(out, "e1", shanghai).reminderMinutes)
        // DISPLAY 数量多于原有 → 追加到末尾；少于原有 → 原位替换并移除多余
        val two = editor.update(input, "e1", timedDraft(input, "e1", summary = "旧标题", reminders = listOf(ReminderSpec.BeforeStart(5), ReminderSpec.BeforeStart(30))), now, shanghai)
        val alarms = IcsDocument.parse(two).findComponents("VEVENT").single().children
        assertEquals(listOf("VALARM", "VALARM", "VALARM"), alarms.map { it.name })
        assertEquals(ics("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:旧标题", "TRIGGER:-PT30M", "END:VALARM"), component(two, "VALARM", 1)) // 原位替换（按触发先后排序）
        assertEquals(ics("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:旧标题", "TRIGGER:-PT5M", "END:VALARM"), component(two, "VALARM", 2)) // 多出的追加到末尾
        assertEquals(30, editor.index(two, "e1", shanghai).reminderMinutes)
    }

    @Test
    fun updateRemovesDescriptionWhenClearedAndInsertsWhenAdded() {
        val cleared = editor.update(richIcs(), "e1", timedDraft(richIcs(), "e1"), now, shanghai)
        assertFalse(logical(cleared).any { it.startsWith("DESCRIPTION") })
        val noDesc = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:e1", "DTSTAMP:20251201T000000Z", "DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", "SUMMARY:s", "END:VEVENT", "END:VCALENDAR")
        val added = editor.update(noDesc, "e1", EventDraft("s", EventTiming.Timed(t0, t0.plusSeconds(3600)), description = "备注", location = "A"), now, utc)
        val lines = logical(added)
        assertEquals(listOf("DESCRIPTION:备注"), lines.filter { it.startsWith("DESCRIPTION") })
        assertEquals(listOf("LOCATION:A"), lines.filter { it.startsWith("LOCATION") })
        assertTrue(lines.indexOf("SUMMARY:s") < lines.indexOf("DESCRIPTION:备注"))
        assertTrue(lines.indexOf("DESCRIPTION:备注") < lines.indexOf("LOCATION:A"))
        assertEquals("SUMMARY:s", line(added, "SUMMARY"))
    }

    @Test
    fun updateWritesDtendAndRemovesDuration() {
        val input = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:d", "DTSTAMP:20251201T000000Z", "DTSTART:20260101T090000Z", "DURATION:PT1H30M", "SUMMARY:x", "END:VEVENT", "END:VCALENDAR")
        val same = editor.update(input, "d", timedDraft(input, "d", utc), now, utc)
        assertEquals("DTEND:20260101T103000Z", line(same, "DTEND"))
        assertFalse(logical(same).any { it.startsWith("DURATION") })
        assertEquals(Instant.parse("2026-01-01T10:30:00Z").toEpochMilli(), editor.index(same, "d", utc).endEpochMs)

        val shifted = editor.update(input, "d", timedDraft(input, "d", utc, shift = Duration.ofHours(1)), now, utc)
        val lines = logical(shifted)
        assertEquals(listOf("DTSTART:20260101T100000Z"), lines.filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND:20260101T113000Z"), lines.filter { it.startsWith("DTEND") })
        assertFalse(lines.any { it.startsWith("DURATION") })
        // DTEND 紧跟 DTSTART
        assertEquals(lines.indexOf("DTSTART:20260101T100000Z") + 1, lines.indexOf("DTEND:20260101T113000Z"))

        // 带 TZID 的 DTSTART + DURATION → DTEND 沿用 TZID
        val zoned = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:d", "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DURATION:PT1H30M", "SUMMARY:x", "END:VEVENT", "END:VCALENDAR")
        assertEquals("DTEND;TZID=Asia/Shanghai:20260101T103000", line(editor.update(zoned, "d", timedDraft(zoned, "d", shanghai), now, shanghai), "DTEND"))
    }

    @Test
    fun updateKeepsStartValueTypeWhenShifted() {
        val shifted = editor.update(richIcs(), "e1", timedDraft(richIcs(), "e1", shift = Duration.ofHours(1)), now, shanghai)
        val event = logical(component(shifted, "VEVENT"))
        assertEquals(listOf("DTSTART;TZID=Asia/Shanghai:20260101T100000"), event.filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND;TZID=Asia/Shanghai:20260101T110000"), event.filter { it.startsWith("DTEND") })
        assertEquals("DTSTART:19700101T000000", line(component(shifted, "VTIMEZONE"), "DTSTART")) // VTIMEZONE 不受影响

        val floating = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:f", "DTSTART:20260101T090000", "DTEND:20260101T100000", "SUMMARY:s", "END:VEVENT", "END:VCALENDAR")
        val floatingOut = editor.update(floating, "f", timedDraft(floating, "f", shanghai, shift = Duration.ofHours(1)), now, shanghai)
        assertEquals(listOf("DTSTART:20260101T100000"), logical(floatingOut).filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND:20260101T110000"), logical(floatingOut).filter { it.startsWith("DTEND") })

        val utcEvent = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:u", "DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", "SUMMARY:s", "END:VEVENT", "END:VCALENDAR")
        val utcOut = editor.update(utcEvent, "u", timedDraft(utcEvent, "u", utc, shift = Duration.ofMinutes(30)), now, utc)
        assertEquals(listOf("DTSTART:20260101T013000Z"), logical(utcOut).filter { it.startsWith("DTSTART") })

        val windows = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:w", "DTSTART;TZID=China Standard Time:20260101T090000", "DTEND;TZID=China Standard Time:20260101T100000", "END:VEVENT", "END:VCALENDAR")
        val windowsOut = editor.update(windows, "w", timedDraft(windows, "w", shanghai, shift = Duration.ofHours(1)), now, shanghai)
        assertEquals(listOf("DTSTART;TZID=China Standard Time:20260101T100000"), logical(windowsOut).filter { it.startsWith("DTSTART") })
        assertEquals(Instant.parse("2026-01-01T02:00:00Z").toEpochMilli(), editor.index(windowsOut, "w", shanghai).startEpochMs)
    }

    @Test
    fun updateConvertsBetweenAllDayAndTimed() {
        val allDay = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;VALUE=DATE:20260101", "DTEND;VALUE=DATE:20260102", "SUMMARY:s", "END:VEVENT", "END:VCALENDAR")
        val toTimed = editor.update(allDay, "a", EventDraft("s", EventTiming.Timed(t0, t0.plusSeconds(3600))), now, utc)
        assertEquals(listOf("DTSTART:20260101T010000Z"), logical(toTimed).filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND:20260101T020000Z"), logical(toTimed).filter { it.startsWith("DTEND") })
        assertFalse(logical(toTimed).any { it.contains("VALUE=DATE") })

        val timed = richIcs()
        val toAllDay = editor.update(timed, "e1", EventDraft("s", EventTiming.AllDay(LocalDate.of(2026, 1, 3), LocalDate.of(2026, 1, 5))), now, shanghai)
        val allDayEvent = logical(component(toAllDay, "VEVENT"))
        assertEquals(listOf("DTSTART;VALUE=DATE:20260103"), allDayEvent.filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND;VALUE=DATE:20260105"), allDayEvent.filter { it.startsWith("DTEND") })

        val shiftedAllDay = editor.update(allDay, "a", EventDraft("s", EventTiming.AllDay(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 4))), now, utc)
        assertEquals(listOf("DTSTART;VALUE=DATE:20260102"), logical(shiftedAllDay).filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND;VALUE=DATE:20260104"), logical(shiftedAllDay).filter { it.startsWith("DTEND") })

        // 全天事件的提醒按相对当天 00:00 的带符号时长写出
        val evening = editor.update(allDay, "a", EventDraft("s", EventTiming.AllDay(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2)), reminders = listOf(ReminderSpec.AllDayAt(-1, LocalTime.of(21, 0)))), now, utc)
        assertEquals("TRIGGER;RELATED=START:-PT3H", line(evening, "TRIGGER"))
        assertEquals(180, editor.index(evening, "a", shanghai).reminderMinutes)
    }

    @Test
    fun updateRruleFidelity() {
        val base = listOf("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:r", "DTSTAMP:20251201T000000Z", "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000")
        val simple = ics(*base.toTypedArray(), "RRULE:FREQ=MONTHLY;BYDAY=2TU;BYSETPOS=1", "RDATE:20260108T010000Z", "SUMMARY:complex", "END:VEVENT", "END:VCALENDAR")
        val folded = ics(*base.toTypedArray(), foldedRrule1, foldedRrule2, "SUMMARY:complex", "END:VEVENT", "END:VCALENDAR")

        val keep = editor.update(simple, "r", timedDraft(simple, "r", summary = "complex", recurrence = RruleEdit.KeepOriginal), now, shanghai)
        listOf("UID:r", "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000", "RDATE:20260108T010000Z", "SUMMARY:complex")
            .forEach { assertTrue(it, logical(keep).contains(it)) }
        assertTrue(logical(keep).indexOf("RRULE:FREQ=MONTHLY;BYDAY=2TU;BYSETPOS=1") < logical(keep).indexOf("SUMMARY:complex")) // 行本身逐字节保留，仅因插入 LAST-MODIFIED/SEQUENCE 而后移
        val keepFolded = editor.update(folded, "r", timedDraft(folded, "r", summary = "complex", recurrence = RruleEdit.KeepOriginal), now, shanghai)
        assertTrue(keepFolded.contains("\r\n$foldedRrule1\r\n$foldedRrule2\r\n")) // 原折行形态逐字节保留

        val none = editor.update(simple, "r", timedDraft(simple, "r", recurrence = RruleEdit.None), now, shanghai)
        assertFalse(logical(none).any { it.startsWith("RRULE") })
        assertEquals(listOf("RDATE:20260108T010000Z"), logical(none).filter { it.startsWith("RDATE") }) // RDATE 保留

        val preset = editor.update(simple, "r", timedDraft(simple, "r", recurrence = RruleEdit.Preset(RecurrencePreset(Freq.DAILY, interval = 3))), now, shanghai)
        val presetLines = logical(preset)
        assertEquals(listOf("RRULE:FREQ=DAILY;INTERVAL=3"), presetLines.filter { it.startsWith("RRULE") })
        assertEquals(logical(keep).indexOf("RRULE:FREQ=MONTHLY;BYDAY=2TU;BYSETPOS=1"), presetLines.indexOf("RRULE:FREQ=DAILY;INTERVAL=3")) // 原位替换

        // 语义相同（仅 part 顺序 / BYDAY 顺序不同）→ 原文逐字节保留
        val reordered = ics(*base.toTypedArray(), "RRULE:INTERVAL=2;FREQ=MONTHLY", "SUMMARY:complex", "END:VEVENT", "END:VCALENDAR")
        val unchanged = editor.update(reordered, "r", timedDraft(reordered, "r", recurrence = RruleEdit.Preset(RecurrencePreset(Freq.MONTHLY, interval = 2))), now, shanghai)
        assertEquals(listOf("RRULE:INTERVAL=2;FREQ=MONTHLY"), logical(unchanged).filter { it.startsWith("RRULE") })
        val reversedDays = ics(*base.toTypedArray(), "RRULE:FREQ=WEEKLY;BYDAY=WE,MO;WKST=MO", "SUMMARY:complex", "END:VEVENT", "END:VCALENDAR")
        assertEquals("RRULE:FREQ=WEEKLY;BYDAY=WE,MO;WKST=MO", line(editor.update(reversedDays, "r", timedDraft(reversedDays, "r", recurrence = RruleEdit.Preset(RecurrencePreset(Freq.WEEKLY, byDay = listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY)))), now, shanghai), "RRULE"))
        // part 集合不同（如多出 INTERVAL=1、BYSETPOS）→ 以预设重写
        val redundantInterval = ics(*base.toTypedArray(), "RRULE:INTERVAL=1;FREQ=DAILY", "SUMMARY:complex", "END:VEVENT", "END:VCALENDAR")
        assertEquals("RRULE:FREQ=DAILY", line(editor.update(redundantInterval, "r", timedDraft(redundantInterval, "r", recurrence = RruleEdit.Preset(RecurrencePreset(Freq.DAILY))), now, shanghai), "RRULE"))
        val complex = ics(*base.toTypedArray(), "RRULE:BYSETPOS=1;FREQ=MONTHLY;BYDAY=2TU", "SUMMARY:complex", "END:VEVENT", "END:VCALENDAR")
        assertEquals("RRULE:FREQ=MONTHLY", line(editor.update(complex, "r", timedDraft(complex, "r", recurrence = RruleEdit.Preset(RecurrencePreset(Freq.MONTHLY))), now, shanghai), "RRULE"))
    }

    @Test
    fun updateIncrementsSequenceAndKeepsCreated() {
        val seq7 = richIcs().replace("DTSTAMP:20251201T000000Z", "SEQUENCE:7\r\nDTSTAMP:20251201T000000Z")
        val out = editor.update(seq7, "e1", timedDraft(seq7, "e1"), now, shanghai)
        assertEquals("SEQUENCE:8", line(out, "SEQUENCE"))
        assertEquals("CREATED:20251201T000000Z", line(out, "CREATED"))
        assertEquals("DTSTAMP:20260201T000000Z", line(out, "DTSTAMP"))
        assertEquals("LAST-MODIFIED:20260201T000000Z", line(out, "LAST-MODIFIED"))
        val bogus = richIcs().replace("DTSTAMP:20251201T000000Z", "SEQUENCE:abc\r\nDTSTAMP:20251201T000000Z")
        assertEquals("SEQUENCE:1", line(editor.update(bogus, "e1", timedDraft(bogus, "e1"), now, shanghai), "SEQUENCE"))
        // 缺 LAST-MODIFIED → 补上
        val noLast = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:n", "DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", "SUMMARY:s", "END:VEVENT", "END:VCALENDAR")
        val outNoLast = editor.update(noLast, "n", timedDraft(noLast, "n", utc), now, utc)
        assertEquals(listOf("LAST-MODIFIED:20260201T000000Z"), logical(outNoLast).filter { it.startsWith("LAST-MODIFIED") })
        assertEquals(listOf("DTSTAMP:20260201T000000Z"), logical(outNoLast).filter { it.startsWith("DTSTAMP") })
    }

    @Test
    fun updateWithNullUidTargetsMainEvent() {
        val out = editor.update(richIcs(), null, timedDraft(richIcs(), "e1", summary = "无 uid"), now, shanghai)
        assertEquals("SUMMARY:无 uid", line(out, "SUMMARY"))
    }

    // ------------------------------------------------------------------ RECURRENCE-ID

    @Test
    fun detachedExceptionIsParsedAndMasterIsSelected() {
        val input = ics(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Example//Test//ZH",
            "BEGIN:VEVENT", "UID:m1", "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000", "RRULE:FREQ=WEEKLY;BYDAY=TH", "SUMMARY:master", "END:VEVENT",
            "BEGIN:VEVENT", "UID:m1", "RECURRENCE-ID;TZID=Asia/Shanghai:20260108T090000", "DTSTART;TZID=Asia/Shanghai:20260108T150000", "DTEND;TZID=Asia/Shanghai:20260108T160000", "SUMMARY:moved", "END:VEVENT",
            "END:VCALENDAR",
        )
        val parsed = editor.parse(input)
        assertEquals(2, parsed.events.size)
        assertNull(parsed.events[0].recurrenceId)
        assertEquals(IcsDateTime("20260108T090000", tzid = "Asia/Shanghai"), parsed.events[1].recurrenceId)
        val main = parsed.mainEvent("m1")!!
        assertEquals("master", main.summary)
        assertEquals("master", parsed.mainEvent()?.summary)

        val exceptionText = ics("BEGIN:VCALENDAR", *logical(component(input, "VEVENT", 1)).toTypedArray(), "END:VCALENDAR")
        val exceptionIndex = editor.index(exceptionText, "m1", shanghai)
        assertEquals("20260108T090000", exceptionIndex.recurrenceId)
        assertEquals(Instant.parse("2026-01-08T07:00:00Z").toEpochMilli(), exceptionIndex.startEpochMs)

        assertEquals("master", editor.index(input, "m1", shanghai).summary)
        assertNull(editor.index(input, "m1", shanghai).recurrenceId)
        // 更新只动主事件，例外组件逐字节不变
        val out = editor.update(input, "m1", timedDraft(input, "m1", summary = "master2"), now, shanghai)
        assertEquals(component(input, "VEVENT", 1), component(out, "VEVENT", 1))
        assertEquals("SUMMARY:master2", line(component(out, "VEVENT", 0), "SUMMARY"))
        assertEquals("SUMMARY:moved", line(component(out, "VEVENT", 1), "SUMMARY"))
    }

    // ------------------------------------------------------------------ addExdate

    private fun recurring(startLine: String, vararg extra: String): String =
        ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:r", "DTSTAMP:20251201T000000Z", "SEQUENCE:0", startLine, "RRULE:FREQ=WEEKLY;BYDAY=TH", "SUMMARY:r", *extra, "END:VEVENT", "END:VCALENDAR")

    private val jan8 = Instant.parse("2026-01-08T01:00:00Z") // 周四 09:00 Asia/Shanghai
    private val jan15 = Instant.parse("2026-01-15T01:00:00Z")

    @Test
    fun addExdateUsesExplicitAllDayDate() {
        // 跳时日的相邻日期会映射到同一毫秒；全天以显式民用日期写 EXDATE，而不是按 occurrenceStart 换算。
        val out = editor.addExdate(
            recurring("DTSTART;VALUE=DATE:20111229"),
            "r",
            Instant.parse("2011-12-30T10:00:00Z"),
            ZoneId.of("Pacific/Apia"),
            LocalDate.of(2011, 12, 30),
        )
        assertTrue(out.contains("EXDATE;VALUE=DATE:20111230"))
        assertFalse(out.contains("EXDATE;VALUE=DATE:20111231"))
    }

    @Test
    fun addExdateMatchesStartValueType() {
        val tz = editor.addExdate(recurring("DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000"), "r", jan8, berlin)
        assertEquals(listOf("EXDATE;TZID=Asia/Shanghai:20260108T090000"), logical(tz).filter { it.startsWith("EXDATE") })

        val floating = editor.addExdate(recurring("DTSTART:20260101T090000"), "r", jan8, shanghai)
        assertEquals(listOf("EXDATE:20260108T090000"), logical(floating).filter { it.startsWith("EXDATE") })

        val utcEvent = editor.addExdate(recurring("DTSTART:20260101T010000Z"), "r", jan8, berlin)
        assertEquals(listOf("EXDATE:20260108T010000Z"), logical(utcEvent).filter { it.startsWith("EXDATE") })

        val date = editor.addExdate(recurring("DTSTART;VALUE=DATE:20260101"), "r", jan8, shanghai)
        assertEquals(listOf("EXDATE;VALUE=DATE:20260108"), logical(date).filter { it.startsWith("EXDATE") })

        val dateBerlin = editor.addExdate(recurring("DTSTART;VALUE=DATE:20260101"), "r", Instant.parse("2026-01-08T22:30:00Z"), berlin)
        assertEquals(listOf("EXDATE;VALUE=DATE:20260108"), logical(dateBerlin).filter { it.startsWith("EXDATE") }) // 柏林当地仍是 8 日 23:30

        val windows = editor.addExdate(recurring("DTSTART;TZID=China Standard Time:20260101T090000"), "r", jan8, berlin)
        assertEquals(listOf("EXDATE;TZID=China Standard Time:20260108T090000"), logical(windows).filter { it.startsWith("EXDATE") })
    }

    @Test
    fun addExdateDoesNotAppendUtcToAnExistingTzidLine() {
        // 回拨日歧义值写 UTC 时必须单独建 UTC 行；追加到 TZID 行会让解析器按 TZID 解释该 UTC 值，删错实例。
        val input = recurring(
            "DTSTART;TZID=America/New_York:20261031T013000",
            "DTEND;TZID=America/New_York:20261031T023000",
            "EXDATE;TZID=America/New_York:20261031T013000",
        )
        val out = editor.addExdate(input, "r", Instant.parse("2026-11-01T06:30:00Z"), berlin)
        assertEquals(
            listOf("EXDATE;TZID=America/New_York:20261031T013000", "EXDATE:20261101T063000Z"),
            logical(out).filter { it.startsWith("EXDATE") },
        )
        // 重复调用不得追加重复值。
        assertEquals(out, editor.addExdate(out, "r", Instant.parse("2026-11-01T06:30:00Z"), berlin))
    }

    @Test
    fun addExdateUsesUtcForAnAmbiguousWallTime() {
        // 纽约回拨日 01:30 有两个偏移，TZID 本地写法只会命中第一次；必须写 UTC 才能只删选中的第二次。
        val out = editor.addExdate(
            recurring("DTSTART;TZID=America/New_York:20261101T013000", "DTEND;TZID=America/New_York:20261101T023000"),
            "r",
            Instant.parse("2026-11-01T06:30:00Z"),
            berlin,
        )
        assertEquals(listOf("EXDATE:20261101T063000Z"), logical(out).filter { it.startsWith("EXDATE") })
    }

    @Test
    fun addExdateMergesAndDoesNotDuplicate() {
        val input = recurring("DTSTART;TZID=Asia/Shanghai:20260101T090000")
        val once = editor.addExdate(input, "r", jan8, shanghai)
        assertEquals("EXDATE;TZID=Asia/Shanghai:20260108T090000", line(once, "EXDATE"))
        assertEquals("SEQUENCE:1", line(once, "SEQUENCE"))
        assertEquals("LAST-MODIFIED", line(once, "LAST-MODIFIED").substringBefore(":")) // 缺失 → 补上
        val stamp = line(once, "DTSTAMP")
        assertTrue(stamp, Regex("^DTSTAMP:\\d{8}T\\d{6}Z$").matches(stamp) && stamp != "DTSTAMP:20251201T000000Z")
        assertTrue(stamp.endsWith("Z") && stamp.length == "DTSTAMP:".length + 16)
        // 已存在 → 原样返回（不再升版本）
        assertEquals(once, editor.addExdate(once, "r", jan8, shanghai))
        assertEquals(once, editor.addExdate(once, "r", Instant.parse("2026-01-08T01:00:00Z").plusSeconds(0), berlin))
        // 同类型合并到同一行
        val twice = editor.addExdate(once, "r", jan15, shanghai)
        assertEquals(listOf("EXDATE;TZID=Asia/Shanghai:20260108T090000,20260115T090000"), logical(twice).filter { it.startsWith("EXDATE") })
        assertEquals("SEQUENCE:2", line(twice, "SEQUENCE"))
        // 既有 EXDATE 同样参与去重 / 合并；位置紧随 RRULE
        val existing = recurring("DTSTART;TZID=Asia/Shanghai:20260101T090000", "EXDATE;TZID=Asia/Shanghai:20260108T090000")
        val merged = editor.addExdate(existing, "r", jan15, shanghai)
        assertEquals(listOf("EXDATE;TZID=Asia/Shanghai:20260108T090000,20260115T090000"), logical(merged).filter { it.startsWith("EXDATE") })
        assertEquals(existing, editor.addExdate(existing, "r", jan8, shanghai))
        val lines = logical(twice)
        assertEquals(lines.indexOf("RRULE:FREQ=WEEKLY;BYDAY=TH") + 1, lines.indexOf("EXDATE;TZID=Asia/Shanghai:20260108T090000,20260115T090000"))
        // 解析侧能看到两个例外
        assertEquals(listOf("20260108T090000", "20260115T090000"), editor.parse(twice).events.single().exdates.map { it.raw })
    }

    @Test
    fun addExdateDedupIgnoresTheCaseOfUtcDesignator() {
        // RFC 5545 DATE-TIME 的 T / Z 字母大小写等价：既有行写成小写 z / t 时同值成员视为已存在，不得再追加。
        val input = recurring("DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", "EXDATE:20260108T010000z")
        assertEquals(input, editor.addExdate(input, "r", jan8, berlin))
        assertEquals(listOf("EXDATE:20260108T010000z"), logical(input).filter { it.startsWith("EXDATE") })
        val multi = recurring("DTSTART:20260101T010000Z", "EXDATE:20260115T010000Z,20260108t010000z")
        assertEquals(multi, editor.addExdate(multi, "r", jan8, berlin))
        assertEquals("SEQUENCE:0", line(multi, "SEQUENCE"))
        // 值不同仍然要合并；既有小写成员原文保留
        val merged = editor.addExdate(multi, "r", Instant.parse("2026-01-22T01:00:00Z"), berlin)
        assertEquals(listOf("EXDATE:20260115T010000Z,20260108t010000z,20260122T010000Z"), logical(merged).filter { it.startsWith("EXDATE") })
    }

    @Test
    fun addExdateNeverAppendsToACorruptExdateLine() {
        // 首个成员非法的坏行（被截断的时间）整体不参与合并：新排除日期单独成行，坏行原文一字不改。
        val corrupt = "EXDATE:20260108T0900,20260115T090000"
        val input = recurring("DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", corrupt)
        val out = editor.addExdate(input, "r", jan8, berlin)
        val exdates = logical(out).filter { it.startsWith("EXDATE") }
        assertEquals(setOf(corrupt, "EXDATE:20260108T010000Z"), exdates.toSet())
        assertFalse(exdates.any { it.startsWith("$corrupt,") })
        // 非法成员排在中间同样整行拒绝；合法的同类成员也不会被当成合并目标
        val middle = "EXDATE:20260115T090000,20260116T0900,20260122T090000"
        val out2 = editor.addExdate(recurring("DTSTART:20260101T010000Z", middle), "r", jan8, berlin)
        assertEquals(setOf(middle, "EXDATE:20260108T010000Z"), logical(out2).filter { it.startsWith("EXDATE") }.toSet())
        // 同一坏行重复调用仍然只新建一行（新行自身参与去重）
        assertEquals(out, editor.addExdate(out, "r", jan8, berlin))
    }

    @Test
    fun addExdateNeverMergesIntoALineWhoseParamsContradictItsValues() {
        // 行参数与成员值类型自相矛盾的坏行（RFC 5545：TZID 不得修饰 UTC 值；IcsDateTime 解析时会丢掉这个 TZID）：
        // 不能因为它读起来像 UTC 就当成合并目标，否则新值会被按 TZID 解释而删错实例。坏行原文一字不改，新值单独成行。
        val contradictory = "EXDATE;TZID=Asia/Shanghai:20260115T010000Z"
        val input = recurring("DTSTART:20260101T010000Z", "DTEND:20260101T020000Z", contradictory)
        val out = editor.addExdate(input, "r", jan8, berlin)
        val exdates = logical(out).filter { it.startsWith("EXDATE") }
        assertEquals(setOf(contradictory, "EXDATE:20260108T010000Z"), exdates.toSet())
        assertFalse(exdates.any { it.startsWith("$contradictory,") })
        // 重复调用仍然只新建一行（新行自身参与去重）
        assertEquals(out, editor.addExdate(out, "r", jan8, berlin))
        // 后续 UTC 排除日期只合并进干净的新行，坏行继续不动
        val twice = editor.addExdate(out, "r", Instant.parse("2026-01-22T01:00:00Z"), berlin)
        assertEquals(setOf(contradictory, "EXDATE:20260108T010000Z,20260122T010000Z"), logical(twice).filter { it.startsWith("EXDATE") }.toSet())
        // TZID 修饰 DATE 值同样不合法：全天系列的新 DATE 值不会追加到它后面
        val dateWithTzid = "EXDATE;TZID=Asia/Shanghai:20260115"
        val dateOut = editor.addExdate(recurring("DTSTART;VALUE=DATE:20260101", dateWithTzid), "r", jan8, shanghai)
        assertEquals(setOf(dateWithTzid, "EXDATE;VALUE=DATE:20260108"), logical(dateOut).filter { it.startsWith("EXDATE") }.toSet())
        // VALUE 参数与实际写法不符（DATE-TIME 却写成日期）本身就是非法成员，同样整行拒绝
        val mislabeled = "EXDATE;VALUE=DATE-TIME:20260115"
        val mislabeledOut = editor.addExdate(recurring("DTSTART:20260101T010000Z", mislabeled), "r", jan8, berlin)
        assertEquals(setOf(mislabeled, "EXDATE:20260108T010000Z"), logical(mislabeledOut).filter { it.startsWith("EXDATE") }.toSet())
    }

    @Test
    fun addExdateKeepsCustomTzidsCaseSensitive() {
        // 自定义 VTIMEZONE 的 TZID 按原文区分大小写绑定（Fixture/Shift ≠ fixture/shift）：
        // 归一化合并会让新值被另一个时区解释，必须分别成行。
        val input = ics(
            "BEGIN:VCALENDAR",
            "BEGIN:VTIMEZONE", "TZID:Fixture/Shift", "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0800", "TZNAME:FIX", "END:STANDARD", "END:VTIMEZONE",
            "BEGIN:VTIMEZONE", "TZID:fixture/shift", "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0900", "TZOFFSETTO:+0900", "TZNAME:fix", "END:STANDARD", "END:VTIMEZONE",
            "BEGIN:VEVENT", "UID:r", "DTSTAMP:20251201T000000Z", "SEQUENCE:0",
            "DTSTART;TZID=Fixture/Shift:20260101T090000", "DTEND;TZID=Fixture/Shift:20260101T100000", "RRULE:FREQ=WEEKLY;BYDAY=TH",
            "EXDATE;TZID=fixture/shift:20260115T090000", "SUMMARY:r", "END:VEVENT", "END:VCALENDAR",
        )
        val out = editor.addExdate(input, "r", jan8, berlin)
        assertEquals(
            setOf("EXDATE;TZID=fixture/shift:20260115T090000", "EXDATE;TZID=Fixture/Shift:20260108T090000"),
            logical(out).filter { it.startsWith("EXDATE") }.toSet(),
        )
        assertEquals(out, editor.addExdate(out, "r", jan8, berlin))
        // 同一自定义时区的后续排除日期合并进 Fixture/Shift 行，不碰小写行
        val twice = editor.addExdate(out, "r", jan15, berlin)
        assertEquals(
            setOf("EXDATE;TZID=fixture/shift:20260115T090000", "EXDATE;TZID=Fixture/Shift:20260108T090000,20260115T090000"),
            logical(twice).filter { it.startsWith("EXDATE") }.toSet(),
        )
        // 能被 resolveKnown 解析的 TZID（如 Windows 旧名，不区分大小写）仍归一化合并：小写旧名行与原写法新值合并
        val legacy = editor.addExdate(recurring("DTSTART;TZID=China Standard Time:20260101T090000", "EXDATE;TZID=china standard time:20260115T090000"), "r", jan8, shanghai)
        assertEquals(listOf("EXDATE;TZID=china standard time:20260115T090000,20260108T090000"), logical(legacy).filter { it.startsWith("EXDATE") })
        // resolveKnown 解析不出来的写法（如小写 IANA 名）与自定义 TZID 一样按原文绑定，不得跨写法合并
        val lowerIana = editor.addExdate(recurring("DTSTART;TZID=Asia/Shanghai:20260101T090000", "EXDATE;TZID=asia/shanghai:20260115T090000"), "r", jan8, shanghai)
        assertEquals(
            setOf("EXDATE;TZID=asia/shanghai:20260115T090000", "EXDATE;TZID=Asia/Shanghai:20260108T090000"),
            logical(lowerIana).filter { it.startsWith("EXDATE") }.toSet(),
        )
    }

    // ------------------------------------------------------------------ replaceDisplayAlarms

    @Test
    fun replaceDisplayAlarmsOnlyTouchesAlarmsAndRevision() {
        val input = richIcs()
        val out = editor.replaceDisplayAlarms(input, "e1", listOf(ReminderSpec.BeforeStart(60)), allDay = false, now = now, systemZone = shanghai)
        val lines = logical(out)
        assertEquals(listOf("TRIGGER:-PT1H"), lines.filter { it.startsWith("TRIGGER") && !it.contains("PT30M") })
        assertEquals("DESCRIPTION:旧标题", lines.single { it.startsWith("DESCRIPTION:") && !it.contains("第二行") })
        assertEquals(component(input, "VALARM", 0), component(out, "VALARM", 0))
        assertEquals("SUMMARY:旧标题", line(out, "SUMMARY"))
        assertEquals("DESCRIPTION:旧描述\\n第二行", line(out, "DESCRIPTION:旧描述"))
        assertEquals("SEQUENCE:1", line(out, "SEQUENCE"))
        assertEquals(60, editor.index(out, "e1", shanghai).reminderMinutes)
        val cleared = editor.replaceDisplayAlarms(input, "e1", emptyList(), allDay = false, now = now, systemZone = shanghai)
        assertFalse(logical(cleared).contains("ACTION:DISPLAY"))
        assertEquals(1, IcsDocument.parse(cleared).findComponents("VEVENT").single().children.size)
    }

    // ------------------------------------------------------------------ preserveOriginalAlarms

    /** 第二条 DISPLAY 提醒里一条被物理折行的未受管属性行（`X-LONG-ALARM-NOTE:` + 58 个 b / 续行 10 个 b）。 */
    private val foldedAlarmNote1 = "X-LONG-ALARM-NOTE:" + "b".repeat(58)
    private val foldedAlarmNote2 = " " + "b".repeat(10)

    /** 双 `-PT15M` DISPLAY 提醒（带 UID / X-WR-ALARMUID / ACKNOWLEDGED / X-APPLE-DEFAULT-ALARM 等客户端私有属性）+ 一条 AUDIO 提醒。 */
    private fun doubleAlarmIcs(): String = ics(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Example//Test//ZH", "CALSCALE:GREGORIAN", "METHOD:PUBLISH",
        "BEGIN:VEVENT", "UID:e1", "CREATED:20251201T000000Z", "DTSTAMP:20251201T000000Z", "LAST-MODIFIED:20251201T000000Z",
        "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000", "SUMMARY:旧标题", "DESCRIPTION:旧描述",
        *audioValarm.toTypedArray(),
        "BEGIN:VALARM", "UID:alarm-a", "X-WR-ALARMUID:alarm-a", "ACKNOWLEDGED:20251220T010000Z", "X-APPLE-DEFAULT-ALARM:TRUE",
        "ACTION:DISPLAY", "DESCRIPTION:旧标题", "TRIGGER:-PT15M", "END:VALARM",
        "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:旧标题", "TRIGGER:-PT15M", "X-WR-ALARMUID:alarm-b",
        foldedAlarmNote1, foldedAlarmNote2, "END:VALARM",
        "END:VEVENT", "END:VCALENDAR",
    )

    @Test
    fun updateWithPreserveOriginalAlarmsKeepsEveryValarmByteForByte() {
        val input = doubleAlarmIcs()
        assertEquals(3, IcsDocument.parse(input).findComponents("VEVENT").single().children.size)
        // 草稿同时改了时间、重复规则、描述与地点，并带一条不同的提醒（提醒在「保持原提醒」下被忽略）
        val draft = timedDraft(
            input, "e1", summary = "新标题", description = "新描述", location = "新地点", shift = Duration.ofHours(1),
            reminders = listOf(ReminderSpec.BeforeStart(60)), recurrence = RruleEdit.Preset(RecurrencePreset(Freq.DAILY)),
        ).copy(preserveOriginalAlarms = true)
        val out = editor.update(input, "e1", draft, now, shanghai)

        // AUDIO + 两条同刻 -PT15M DISPLAY：顺序、块内每一行（含私有属性与旧 DESCRIPTION）逐字节不变
        val inputAlarms = (0..2).map { component(input, "VALARM", it) }
        assertEquals(inputAlarms, (0..2).map { component(out, "VALARM", it) })
        assertEquals(listOf("VALARM", "VALARM", "VALARM"), IcsDocument.parse(out).findComponents("VEVENT").single().children.map { it.name })
        val alarms = editor.parse(out).mainEvent("e1")!!.alarms
        assertEquals(listOf("AUDIO", "DISPLAY", "DISPLAY"), alarms.map { it.action })
        val minus15 = AlarmTrigger.Relative(Duration.ofMinutes(-15), relatedStart = true)
        assertEquals(listOf(AlarmTrigger.Relative(Duration.ofMinutes(-30), relatedStart = true), minus15, minus15), alarms.map { it.trigger })
        assertEquals(2, alarms.count { it.isDisplay && it.description == "旧标题" })
        assertEquals(listOf("TRIGGER:-PT15M", "TRIGGER:-PT15M"), logical(out).filter { it == "TRIGGER:-PT15M" })
        // 未受管的 VALARM 行（UID / X-WR-ALARMUID / ACKNOWLEDGED / X-APPLE-DEFAULT-ALARM）各保留一份，未修改行的物理折行形态不变
        listOf("UID:alarm-a", "X-WR-ALARMUID:alarm-a", "ACKNOWLEDGED:20251220T010000Z", "X-APPLE-DEFAULT-ALARM:TRUE", "X-WR-ALARMUID:alarm-b")
            .forEach { expected -> assertEquals(expected, 1, logical(out).count { line -> line == expected }) }
        assertTrue(out.contains("\r\n$foldedAlarmNote1\r\n$foldedAlarmNote2\r\n"))
        assertEquals(15, editor.index(out, "e1", shanghai).reminderMinutes) // 索引取两条中最早的一条

        // 非 VALARM 字段仍按规范外科更新（applyTiming / applyRrule 不触碰 VALARM 子组件），修订戳推进
        val vevent = IcsDocument.parse(out).findComponents("VEVENT").single()
        assertEquals(listOf("SUMMARY:新标题"), vevent.props("SUMMARY").map { it.raw })
        assertEquals(listOf("DESCRIPTION:新描述"), vevent.props("DESCRIPTION").map { it.raw })
        assertEquals(listOf("LOCATION:新地点"), vevent.props("LOCATION").map { it.raw })
        assertEquals(listOf("DTSTART;TZID=Asia/Shanghai:20260101T100000"), logical(out).filter { it.startsWith("DTSTART;TZID") })
        assertEquals(listOf("DTEND;TZID=Asia/Shanghai:20260101T110000"), logical(out).filter { it.startsWith("DTEND") })
        assertEquals(listOf("RRULE:FREQ=DAILY"), logical(out).filter { it.startsWith("RRULE") })
        assertEquals("DTSTAMP:20260201T000000Z", line(out, "DTSTAMP"))
        assertEquals("LAST-MODIFIED:20260201T000000Z", line(out, "LAST-MODIFIED"))
        assertEquals("SEQUENCE:1", line(out, "SEQUENCE"))
        assertEquals(component(input, "VCALENDAR").substringBefore("BEGIN:VEVENT"), component(out, "VCALENDAR").substringBefore("BEGIN:VEVENT"))

        // 缺省 / 显式 false：DISPLAY 提醒按草稿整体替换（私有属性与折行随旧块一起消失），AUDIO 仍逐字节保留
        val replaced = editor.update(input, "e1", draft.copy(preserveOriginalAlarms = false), now, shanghai)
        assertEquals(inputAlarms[0], component(replaced, "VALARM", 0))
        assertEquals(ics("BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:新标题", "TRIGGER:-PT1H", "END:VALARM"), component(replaced, "VALARM", 1))
        assertEquals(listOf("VALARM", "VALARM"), IcsDocument.parse(replaced).findComponents("VEVENT").single().children.map { it.name })
        val replacedLines = logical(replaced)
        assertFalse(replacedLines.any { it.startsWith("X-WR-ALARMUID") || it.startsWith("ACKNOWLEDGED") || it.startsWith("X-APPLE-DEFAULT-ALARM") || it.startsWith("UID:alarm-") })
        assertFalse(replacedLines.contains("TRIGGER:-PT15M"))
        assertFalse(replaced.contains(foldedAlarmNote2))
        assertEquals(60, editor.index(replaced, "e1", shanghai).reminderMinutes)
    }

    @Test
    fun updateWithPreserveOriginalAlarmsSurvivesAllDayConversionAndKeepsEmptyAlarmList() {
        val input = doubleAlarmIcs()
        // 定时 → 全天：DTSTART/DTEND 改写，VALARM 一律不动
        val toAllDay = editor.update(
            input, "e1", EventDraft("全天标题", EventTiming.AllDay(LocalDate.of(2026, 1, 3), LocalDate.of(2026, 1, 5)), preserveOriginalAlarms = true), now, shanghai,
        )
        val allDayEvent = logical(component(toAllDay, "VEVENT"))
        assertEquals(listOf("DTSTART;VALUE=DATE:20260103"), allDayEvent.filter { it.startsWith("DTSTART") })
        assertEquals(listOf("DTEND;VALUE=DATE:20260105"), allDayEvent.filter { it.startsWith("DTEND") })
        assertEquals((0..2).map { component(input, "VALARM", it) }, (0..2).map { component(toAllDay, "VALARM", it) })
        assertEquals(3, editor.parse(toAllDay).mainEvent("e1")!!.alarms.size)

        // 原本没有 VALARM：保持「无提醒」，不会因草稿 reminders 而新增
        val bare = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:e1", "DTSTART;TZID=Asia/Shanghai:20260101T090000", "DTEND;TZID=Asia/Shanghai:20260101T100000", "SUMMARY:旧标题", "END:VEVENT", "END:VCALENDAR")
        val stillBare = editor.update(bare, "e1", timedDraft(bare, "e1", summary = "新标题", reminders = listOf(ReminderSpec.BeforeStart(15))).copy(preserveOriginalAlarms = true), now, shanghai)
        assertFalse(logical(stillBare).any { it.startsWith("BEGIN:VALARM") || it.startsWith("TRIGGER") })
        assertEquals("SUMMARY:新标题", line(stillBare, "SUMMARY"))
    }
}

