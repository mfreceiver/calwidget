package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * `DefaultSeriesExpander.resolve` 必须先校验 `id.seriesKey == series.key`：
 * 异系列（仅 calendarId 不同、或仅 uid 不同、或两者都不同）的 [OccurrenceId] 一律 [ResolveResult.Absent]，
 * 不得落入 `Single` / `Recurring` 分支返回 [ResolveResult.Found]；同系列则必须 [ResolveResult.Found]。
 *
 * 两对合法、非空、同类型、同原槽的系列：
 * - 仅 `calendarId` 不同（`cal-a` vs `cal-b`，同一 `uid`）；
 * - 仅 `uid` 不同（`uid-a` vs `uid-b`，同一 `calendarId`）。
 */
class SeriesIdentityGuardTest {

    private val expander = DefaultSeriesExpander()

    // ----------------------------------------------------------------------------------------- 夹具

    private fun event(calendarId: String, uid: String, rrule: String?): Event {
        val lines = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//IdentityGuard//ZH", "BEGIN:VEVENT",
            "UID:$uid", "DTSTAMP:20260101T000000Z", "SUMMARY:$uid",
            "DTSTART:20260302T090000Z", "DTEND:20260302T100000Z",
            *(if (rrule == null) emptyList() else listOf("RRULE:$rrule")).toTypedArray(),
            *(if (rrule == null) emptyList() else listOf("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT10M", "END:VALARM")).toTypedArray(),
            "END:VEVENT", "END:VCALENDAR",
        )
        return Event(
            id = "$calendarId/$uid", calendarId = calendarId, uid = uid, remoteHref = "/$calendarId/$uid.ics", etag = "e-$calendarId-$uid",
            icalendarData = lines.joinToString("\r\n"), summary = uid, description = null, location = null, isAllDay = false,
            startEpochMs = 0L, endEpochMs = 0L, allDayStartDate = null, allDayEndDateExcl = null, timezoneId = null,
            isFloating = false, rrule = rrule, recurrenceId = null, reminderMinutes = null, syncStatus = SyncStatus.CLEAN,
            conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false, lastError = null,
            deletedAtMs = null, createdAtMs = 0L, updatedAtMs = 0L,
        )
    }

    private fun series(calendarId: String, uid: String, rrule: String? = null): ResolvedSeries =
        (SeriesAssembler().assemble(listOf(event(calendarId, uid, rrule)), ZONE).values.single() as SeriesAssembly.Ready).series

    private fun recurringId(key: SeriesKey, at: String) = OccurrenceId.Recurring(key, RecurrenceSlot.ExactInstant(Instant.parse(at)))

    // ----------------------------------------------------------------------------------------- 夹具自检

    @Test
    fun `夹具自检：两对系列的键只差一个分量且互不相等`() {
        val a1 = series("cal-a", "uid-a")
        val a2 = series("cal-b", "uid-a")
        val b1 = series("cal-a", "uid-a")
        val b2 = series("cal-a", "uid-b")
        assertEquals(SeriesKey("cal-a", "uid-a"), a1.key)
        assertEquals(SeriesKey("cal-b", "uid-a"), a2.key)
        assertEquals(SeriesKey("cal-a", "uid-b"), b2.key)
        assertEquals(a1.key, b1.key)
        assertTrue(a1.key != a2.key)
        assertTrue(b1.key != b2.key)
        assertFalse(a1.recurring)
        assertFalse(a2.recurring)
        assertFalse(b2.recurring)
    }

    // ----------------------------------------------------------------------------------------- Single

    @Test
    fun `Single：仅 calendarId 不同的 OccurrenceId 严格 Absent，同系列 Found`() {
        val mine = series("cal-a", "uid-a")
        val other = series("cal-b", "uid-a")
        val foreign = OccurrenceId.Single(SeriesKey("cal-b", "uid-a"))

        assertEquals(ResolveResult.Absent, expander.resolve(mine, foreign, BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(mine, other.key.let { OccurrenceId.Single(it) }, BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(other, OccurrenceId.Single(mine.key), BUDGET))

        val found = expander.resolve(mine, OccurrenceId.Single(mine.key), BUDGET)
        assertTrue(found.toString(), found is ResolveResult.Found)
        assertEquals(OccurrenceId.Single(mine.key), (found as ResolveResult.Found).occurrence.id)
        assertEquals(SeriesKey("cal-a", "uid-a"), found.occurrence.id.seriesKey)

        // 对照系列自身可查到，且拿到的是它自己的身份（cal-b）
        val otherFound = expander.resolve(other, OccurrenceId.Single(other.key), BUDGET)
        assertTrue(otherFound is ResolveResult.Found)
        assertEquals(SeriesKey("cal-b", "uid-a"), (otherFound as ResolveResult.Found).occurrence.id.seriesKey)
        assertTrue(found != otherFound)
    }

    @Test
    fun `Single：仅 uid 不同的 OccurrenceId 严格 Absent，同系列 Found`() {
        val mine = series("cal-a", "uid-a")
        val sibling = series("cal-a", "uid-b")
        val foreign = OccurrenceId.Single(SeriesKey("cal-a", "uid-b"))

        assertEquals(ResolveResult.Absent, expander.resolve(mine, foreign, BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(sibling, OccurrenceId.Single(mine.key), BUDGET))

        val found = expander.resolve(mine, OccurrenceId.Single(mine.key), BUDGET)
        assertTrue(found is ResolveResult.Found)
        assertEquals("uid-a", (found as ResolveResult.Found).occurrence.id.seriesKey.uid)
    }

    // ----------------------------------------------------------------------------------------- Recurring

    @Test
    fun `Recurring：仅 calendarId 不同的原槽 OccurrenceId 严格 Absent，同系列各次 Found`() {
        val mine = series("cal-a", "uid-a", RRULE)
        val other = series("cal-b", "uid-a", RRULE)
        assertTrue(mine.recurring)
        assertTrue(other.recurring)
        assertEquals(mine.key, other.key.copy(calendarId = "cal-a"))

        // 同一原槽、仅 calendarId 不同
        assertEquals(ResolveResult.Absent, expander.resolve(mine, recurringId(SeriesKey("cal-b", "uid-a"), FIRST), BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(mine, recurringId(SeriesKey("cal-b", "uid-a"), SECOND), BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(mine, recurringId(SeriesKey("cal-b", "uid-a"), LAST), BUDGET))
        // 反向同样 Absent
        assertEquals(ResolveResult.Absent, expander.resolve(other, recurringId(mine.key, FIRST), BUDGET))

        for (at in listOf(FIRST, SECOND, LAST)) {
            val id = recurringId(mine.key, at)
            val found = expander.resolve(mine, id, BUDGET)
            assertTrue("$at → $found", found is ResolveResult.Found)
            assertEquals(id, (found as ResolveResult.Found).occurrence.id)
            assertEquals("cal-a", found.occurrence.owner.event.calendarId)
            assertEquals("uid-a", found.occurrence.owner.event.uid)
        }
    }

    @Test
    fun `Recurring：仅 uid 不同的原槽 OccurrenceId 严格 Absent，同系列各次 Found`() {
        val mine = series("cal-a", "uid-a", RRULE)
        val sibling = series("cal-a", "uid-b", RRULE)

        assertEquals(ResolveResult.Absent, expander.resolve(mine, recurringId(SeriesKey("cal-a", "uid-b"), FIRST), BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(mine, recurringId(SeriesKey("cal-a", "uid-b"), LAST), BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(sibling, recurringId(SeriesKey("cal-a", "uid-a"), FIRST), BUDGET))

        for (at in listOf(FIRST, SECOND, LAST)) {
            val id = recurringId(mine.key, at)
            val found = expander.resolve(mine, id, BUDGET)
            assertTrue("$at → $found", found is ResolveResult.Found)
            assertEquals(id, (found as ResolveResult.Found).occurrence.id)
            val siblingId = recurringId(sibling.key, at)
            assertEquals(siblingId, expander.resolve(sibling, siblingId, BUDGET).let { (it as ResolveResult.Found).occurrence.id })
        }
    }

    // ----------------------------------------------------------------------------------------- 组合

    @Test
    fun `calendarId 与 uid 都不同的 OccurrenceId 对两对系列均 Absent`() {
        val singleA = series("cal-a", "uid-a")
        val singleB = series("cal-b", "uid-a")
        val singleC = series("cal-a", "uid-b")
        val recurringA = series("cal-a", "uid-a", RRULE)
        val stranger = SeriesKey("cal-z", "uid-z")

        for (target in listOf(singleA, singleB, singleC)) {
            assertEquals(ResolveResult.Absent, expander.resolve(target, OccurrenceId.Single(stranger), BUDGET))
        }
        for (at in listOf(FIRST, SECOND, LAST)) {
            assertEquals(ResolveResult.Absent, expander.resolve(recurringA, recurringId(stranger, at), BUDGET))
        }
        // 跨对交叉：把「仅 uid 不同」的键拿到「仅 calendarId 不同」的系列上同样 Absent
        assertEquals(ResolveResult.Absent, expander.resolve(singleB, OccurrenceId.Single(singleC.key), BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(singleC, OccurrenceId.Single(singleB.key), BUDGET))
    }

    @Test
    fun `类型不匹配仍然 Absent：Single 查重复系列、Recurring 查单次系列`() {
        val single = series("cal-a", "uid-a")
        val recurring = series("cal-a", "uid-a", RRULE)
        assertEquals(ResolveResult.Absent, expander.resolve(recurring, OccurrenceId.Single(recurring.key), BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(single, recurringId(single.key, FIRST), BUDGET))
        assertEquals(ResolveResult.Absent, expander.resolve(single, recurringId(single.key, SECOND), BUDGET))
    }

    @Test
    fun `展开得到的 OccurrenceId 回查自身系列必 Found，回查异系列必 Absent`() {
        val mine = series("cal-a", "uid-a", RRULE)
        val other = series("cal-b", "uid-a", RRULE)
        val window = QueryWindow.forDates(DateRange(java.time.LocalDate.of(2026, 3, 1), java.time.LocalDate.of(2026, 3, 6)), ZONE)
        val ids = expander.expand(mine, window, BUDGET).items.map { it.id }
        assertEquals(3, ids.size)

        for (id in ids) {
            assertTrue(expander.resolve(mine, id, BUDGET) is ResolveResult.Found)
            assertEquals(ResolveResult.Absent, expander.resolve(other, id, BUDGET))
        }
        for (id in expander.expand(other, window, BUDGET).items.map { it.id }) {
            assertEquals(ResolveResult.Absent, expander.resolve(mine, id, BUDGET))
        }
    }

    private companion object {
        val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
        const val RRULE = "FREQ=DAILY;COUNT=3"
        val BUDGET = ExpansionBudget(1_000_000, 5_000)
        const val FIRST = "2026-03-02T09:00:00Z"
        const val SECOND = "2026-03-03T09:00:00Z"
        const val LAST = "2026-03-04T09:00:00Z"
    }
}
