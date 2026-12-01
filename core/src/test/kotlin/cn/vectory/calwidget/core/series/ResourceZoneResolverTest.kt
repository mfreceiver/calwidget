package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsSemantic
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.TEST_UTC
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.assemble
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.component
import cn.vectory.calwidget.core.series.SeriesAssemblyFixtures.row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ResourceZoneResolverTest {
    @Test
    fun `RID、排期、绝对提醒和索引读取同资源时区`() {
        val master = row("master", zoneDefinition("+0200"), component("DTSTART;TZID=X/T:20260101T090000"))
        val detached = row("detached", zoneDefinition("-0500"), component("""
            RECURRENCE-ID;TZID=X/T:20260102T090000
            DTSTART;TZID=X/T:20260103T100000
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER;VALUE=DATE-TIME;TZID=X/T:20260103T080000
            END:VALARM
        """))
        val missing = row("missing", component("""
            RECURRENCE-ID;TZID=X/T:20260104T090000
            DTSTART;TZID=X/T:20260104T100000
        """))
        val unknown = row("unknown", component("""
            UID:v
            DTSTART;TZID=X/Unknown:20260104T100000
        """), uid = "v")
        val editor = DefaultIcsEditor()
        val berlin = ZoneId.of("Europe/Berlin")
        val result = assemble(detached, master, missing, zone = berlin)
        val detachedSlot = RecurrenceSlot.ExactInstant(Instant.parse("2026-01-02T14:00:00Z"))
        val detachedWinner = result.series.overrides.getValue(detachedSlot)
        assertEquals(Instant.parse("2026-01-03T15:00:00Z"), (detachedWinner.span(berlin) as InstantRange).start)
        assertEquals(listOf(DisplayAlarm(0, AlarmSpec.Absolute(Instant.parse("2026-01-03T13:00:00Z")))), detachedWinner.effective.alarms)
        assertEquals((detachedWinner.span(berlin) as InstantRange).start.toEpochMilli(),
            editor.index(detached.icalendarData, "u", berlin).startEpochMs)

        val fallbackSlot = RecurrenceSlot.ExactInstant(Instant.parse("2026-01-04T07:00:00Z"))
        assertEquals(missing, result.series.overrides.getValue(fallbackSlot).ref.event)
        val mainSpan = requireNotNull(result.series.master).span(berlin) as InstantRange
        assertEquals(Instant.parse("2026-01-01T07:00:00Z"), mainSpan.start)
        assertEquals(mainSpan.start.toEpochMilli(), editor.index(master.icalendarData, "u", berlin).startEpochMs)

        val single = assemble(unknown, zone = berlin).series
        assertFalse(single.recurring)
        assertEquals(Instant.parse("2026-01-04T10:00:00Z"), (single.master?.span(berlin) as InstantRange).start)
        assertFalse(IcsSemantic.equal(master.icalendarData, master.icalendarData.replace("+0200", "-0500"), "u", berlin))
    }

    @Test
    fun `主资源多份则禁用回退且本地损坏声明也阻断回退`() {
        val master = row("master", zoneDefinition("+0200"), component("DTSTART;TZID=X/T:20260101T090000"))
        val another = row("another", zoneDefinition("-0500"), component("DTSTART;TZID=X/T:20260101T090000"))
        val missing = row("missing", component("""
            RECURRENCE-ID;TZID=X/T:20260104T090000
            DTSTART;TZID=X/T:20260104T100000
        """))
        val malformed = row("malformed", zoneDefinition("no offset"), component("""
            RECURRENCE-ID;TZID=X/T:20260105T090000
            DTSTART;TZID=X/T:20260105T100000
        """))
        val withoutFallback = assemble(master, another, missing).series.overrides
        assertTrue(RecurrenceSlot.ExactInstant(Instant.parse("2026-01-04T09:00:00Z")) in withoutFallback)
        val overridden = assemble(master, malformed).series.overrides
        val winner = overridden.getValue(RecurrenceSlot.ExactInstant(Instant.parse("2026-01-05T09:00:00Z")))
        assertEquals(setOf("X/T"), winner.zones.malformedTzids)
        assertEquals(Instant.parse("2026-01-05T10:00:00Z"), (winner.span(TEST_UTC) as InstantRange).start)
    }

    @Test
    fun `闰秒钳位 保留源墙钟且 UTC 后缀独立于 TZID`() {
        val row = row("leap", zoneDefinition("+0200"), component("""
            DTSTAMP:20161231T235960Z
            DTSTART;TZID=X/T:20161231T235960Z
            RDATE;VALUE=PERIOD:20161231T235959Z/PT4H,20170102T235960Z/PT2H
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER;VALUE=DATE-TIME:20161231T235960Z
            END:VALARM
        """))
        val series = assemble(row).series
        val master = requireNotNull(series.master)
        val start = Instant.parse("2016-12-31T23:59:59Z")
        assertEquals(start, master.stamp)
        assertEquals(RecurrenceSlot.ExactInstant(start), master.startSlot(TEST_UTC))
        assertEquals(LocalDateTime.parse("2016-12-31T23:59:59"), master.parsed?.dtStart?.localDateTime)
        assertEquals("20161231T235960Z", master.parsed?.dtStart?.raw)
        assertEquals(setOf(RecurrenceSlot.ExactInstant(start), RecurrenceSlot.ExactInstant(Instant.parse("2017-01-02T23:59:59Z"))), series.rdates)
        assertEquals(InstantRange(start, start.plusSeconds(1)), master.span(TEST_UTC))
        assertEquals(listOf(DisplayAlarm(0, AlarmSpec.Absolute(start))), master.effective.alarms)
    }

    @Test
    fun `显式缺口按前偏移解析并且保留生成锚点`() {
        val row = row("gap", component("DTSTART;TZID=America/New_York:20260308T023000"))
        val master = requireNotNull(assemble(row).series.master)
        assertEquals(LocalDateTime.parse("2026-03-08T02:30:00"), master.parsed?.dtStart?.localDateTime)
        assertEquals(RecurrenceSlot.ExactInstant(Instant.parse("2026-03-08T07:30:00Z")), master.startSlot(TEST_UTC))
    }

    @Test
    fun `无区引用纯按纽约主时区解释 且与 RDATE 成员和设备区无关`() {
        val newYork = ZoneId.of("America/New_York")
        val early = RecurrenceSlot.ExactInstant(Instant.parse("2026-11-01T05:30:00Z"))
        val inGap = RecurrenceSlot.ExactInstant(Instant.parse("2026-03-08T07:30:00Z"))
        val start = IcsDateTime("20260101T013000", tzid = newYork.id)
        val exdates = listOf(IcsDateTime("20261101T013000"), IcsDateTime("20260308T023000"),
            IcsDateTime("20260102", isDateOnly = true))
        val expected = CompiledExclusions(setOf(early, inGap), setOf(LocalDate.of(2026, 1, 2)))
        assertEquals(expected, compile(ExclusionInput(start, exdates, ResourceZoneResolver(emptyMap())), newYork))
        assertEquals(expected, compile(ExclusionInput(start, exdates.reversed() + exdates, ResourceZoneResolver(emptyMap())), newYork))

        val body = """
            DTSTART;TZID=America/New_York:20260101T013000
            RRULE:FREQ=DAILY;COUNT=2000000
            EXDATE:20261101T013000,20260308T023000
            EXDATE;VALUE=DATE:20260102
        """.trimIndent()
        val withRdates = row("master", component("$body\nRDATE:20261101T013000Z,20261101T013000"))
        val withoutRdates = row("master", component(body))
        val rid = row("rid", component("RECURRENCE-ID:20261101T013000\nDTSTART:20261101T080000Z"))
        val first = assemble(withRdates, rid)
        val second = assemble(withoutRdates, rid, zone = ZoneId.of("Asia/Taipei"))
        assertEquals(expected, first.series.exclusions)
        assertEquals(expected, second.series.exclusions)
        assertEquals(mapOf(ComponentRef(rid, 0) to early), first.originalSlots)
        assertEquals(first.originalSlots, second.originalSlots)
        assertEquals(setOf(early), first.series.overrides.keys)
        assertEquals(setOf(early, RecurrenceSlot.ExactInstant(Instant.parse("2026-11-01T01:30:00Z"))), first.series.rdates)
    }

    @Test
    fun `全天引用使用自身日期且浮动主保留绝对引用`() {
        val date = LocalDate.of(2026, 1, 2)
        val absolute = IcsDateTime("20260102T010000Z", isUtc = true)
        val absoluteSlot = RecurrenceSlot.ExactInstant(Instant.parse("2026-01-02T01:00:00Z"))
        val losAngeles = ZoneId.of("America/Los_Angeles")
        val allDay = row("all-day", component("DTSTART;VALUE=DATE:20260101\nEXDATE:${absolute.raw}"))
        assertEquals(setOf(RecurrenceSlot.CivilDate(date)), assemble(allDay, zone = losAngeles).series.exclusions.slots)

        val floating = row("floating", component("DTSTART:20260101T010000\nEXDATE:${absolute.raw}"))
        val detached = row("rid", component("RECURRENCE-ID:${absolute.raw}\nDTSTART:20260104T010000Z"))
        val ready = assemble(floating, detached, zone = losAngeles)
        assertEquals(setOf(absoluteSlot), ready.series.exclusions.slots)
        assertEquals(absoluteSlot, ready.originalSlots.getValue(ComponentRef(detached, 0)))

        val wide = row("wide", component("DTSTART:20260101T010000\nEXDATE;VALUE=DATE:20260102"))
        val exclusions = assemble(wide, zone = losAngeles).series.exclusions
        assertTrue(exclusions.excludes(absoluteSlot, TEST_UTC))
        assertFalse(exclusions.excludes(absoluteSlot, losAngeles))
        assertTrue(exclusions.excludes(RecurrenceSlot.FloatingWall(date.atStartOfDay()), losAngeles))
    }

    @Test
    fun `全天主的带区及无区 RDATE EXDATE RID 各取自身日期`() {
        val references = mapOf(
            ";TZID=America/New_York:20260101T230000" to LocalDate.of(2026, 1, 1),
            ";TZID=Pacific/Apia:20111230T003000" to LocalDate.of(2011, 12, 31),
            ":20260102T233000" to LocalDate.of(2026, 1, 2),
        )
        val dateLists = references.keys.joinToString("\n") { "RDATE$it\nEXDATE$it" }
        val master = row("master", component("DTSTART;VALUE=DATE:20111229\n$dateLists"))
        val overrides = references.keys.mapIndexed { index, reference ->
            row("rid-$index", component("RECURRENCE-ID$reference\nDTSTART;VALUE=DATE:20260104"))
        }
        val slots = references.values.map { RecurrenceSlot.CivilDate(it) }
        val expectedOriginalSlots = overrides.map { ComponentRef(it, 0) }.zip(slots).toMap()
        for (zone in listOf(TEST_UTC, ZoneId.of("Pacific/Honolulu"))) {
            val ready = assemble(master, *overrides.toTypedArray(), zone = zone)
            assertEquals(slots.toSet(), ready.series.rdates)
            assertEquals(CompiledExclusions(slots.toSet(), emptySet()), ready.series.exclusions)
            assertEquals(expectedOriginalSlots, ready.originalSlots)
            assertEquals(expectedOriginalSlots.entries.associate { (ref, slot) -> slot to ref },
                ready.series.overrides.mapValues { it.value.ref })
        }
    }

    @Test
    fun `纽约绝对主的 DATE RDATE 和 RID 拼主墙钟并处理回拨与缺口`() {
        val cases = listOf(
            Triple("013045", "20261101", Instant.parse("2026-11-01T05:30:45Z")),
            Triple("023045", "20260308", Instant.parse("2026-03-08T07:30:45Z")),
        )
        for ((masterTime, date, expectedInstant) in cases) {
            val master = row("master", component("""
                DTSTART;TZID=America/New_York:20260101T$masterTime
                RDATE;VALUE=DATE:$date
            """))
            val detached = row("rid", component("RECURRENCE-ID;VALUE=DATE:$date\nDTSTART:20261201T120000Z"))
            val slot = RecurrenceSlot.ExactInstant(expectedInstant)
            for (zone in listOf(TEST_UTC, ZoneId.of("Asia/Taipei"))) {
                val ready = assemble(master, detached, zone = zone)
                assertEquals(setOf(slot), ready.series.rdates)
                assertEquals(mapOf(ComponentRef(detached, 0) to slot), ready.originalSlots)
                assertEquals(detached, ready.series.overrides.getValue(slot).ref.event)
            }
        }
    }

    @Test
    fun `浮动主的 DATE RDATE 和 RID 拼主墙钟且换区保留原槽`() {
        val master = row("master", component("""
            DTSTART:20260101T023045
            RDATE;VALUE=DATE:20260308
        """))
        val detached = row("rid", component("RECURRENCE-ID;VALUE=DATE:20260308\nDTSTART:20260308T040000"))
        val slot = RecurrenceSlot.FloatingWall(LocalDateTime.parse("2026-03-08T02:30:45"))
        for (zone in listOf(TEST_UTC, ZoneId.of("America/New_York"))) {
            val ready = assemble(master, detached, zone = zone)
            assertEquals(setOf(slot), ready.series.rdates)
            assertEquals(mapOf(ComponentRef(detached, 0) to slot), ready.originalSlots)
            assertEquals(detached, ready.series.overrides.getValue(slot).ref.event)
        }
    }

    @Test
    fun `索引整份资源 RDATE 且定时结束优先使用正时长`() {
        val editor = DefaultIcsEditor()
        val primary = "DTSTART:20260101T090000Z"
        val secondary = component("UID:v\nDTSTART:20260101T100000Z\nRDATE:bad")
        val badEnds = listOf("", "DTEND:bad\nDURATION:PT4H", "DTEND:20260101T090000Z", "DURATION:-PT1H")
        for (end in badEnds) {
            val event = row("index", component("$primary\n$end"), secondary)
            val index = editor.index(event.icalendarData, "u", TEST_UTC)
            assertTrue(index.hasRdate)
            assertEquals(1000L, index.endEpochMs - index.startEpochMs)
        }
        val duration = row("index", component("$primary\nDURATION:PT1H"))
        val index = editor.index(duration.icalendarData, "u", TEST_UTC)
        assertFalse(index.hasRdate)
        assertEquals(3_600_000L, index.endEpochMs - index.startEpochMs)
    }

    @Test
    fun `按源序位写 EXDATE 按已编译排除幂等 且删除保留其他 UID`() {
        val editor = DefaultIcsEditor()
        val event = row("edit", component("""
            UID:v
            DTSTART:20260101T100000Z
            X-KEEP:original
        """), component("""
            DTSTART;TZID=America/New_York:20261101T013000
            EXDATE:20261101T013000
            SEQUENCE:7
        """))
        val early = RecurrenceSlot.ExactInstant(Instant.parse("2026-11-01T05:30:00Z"))
        val late = RecurrenceSlot.ExactInstant(Instant.parse("2026-11-01T06:30:00Z"))
        val now = Instant.parse("2026-12-01T00:00:00Z")
        val source = event.icalendarData
        assertEquals(source, editor.addExdate(source, 1, early, now, TEST_UTC))
        val wideDate = source.replace("EXDATE:20261101T013000", "EXDATE;VALUE=DATE:20261101")
        assertEquals(wideDate, editor.addExdate(wideDate, 1, late, now, TEST_UTC))
        val edited = editor.addExdate(source, 1, late, now, TEST_UTC)
        assertTrue("EXDATE:20261101T063000Z" in edited)
        assertTrue("SEQUENCE:8" in edited)
        assertEquals(edited, editor.addExdate(edited, 1, late, now.plusSeconds(5), TEST_UTC))
        val remaining = requireNotNull(editor.removeComponents(edited, setOf(1), now, TEST_UTC))
        assertTrue("X-KEEP:original" in remaining)
        assertEquals(listOf("v"), editor.parse(remaining, TEST_UTC).events.map { it.uid })
        assertEquals(null, editor.removeComponents(edited, setOf(0, 1), now, TEST_UTC))
    }

    private fun zoneDefinition(offset: String): String = """
        BEGIN:VTIMEZONE
        TZID:X/T
        BEGIN:STANDARD
        DTSTART:19700101T000000
        TZOFFSETTO:$offset
        END:STANDARD
        END:VTIMEZONE
    """.trimIndent()
}
