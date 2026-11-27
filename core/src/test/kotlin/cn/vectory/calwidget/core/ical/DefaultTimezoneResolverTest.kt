package cn.vectory.calwidget.core.ical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class DefaultTimezoneResolverTest : IcsTestBase() {
    private val resolver = DefaultTimezoneResolver()
    private val fallback: ZoneId = ZoneId.of("Asia/Tokyo")

    private fun resolve(tzid: String, vtimezone: String? = null): ZoneId = resolver.resolve(tzid, vtimezone, fallback)

    @Test
    fun plainIanaIdsResolveDirectly() {
        assertEquals("Asia/Shanghai", resolve("Asia/Shanghai").id)
        assertEquals("Europe/Berlin", resolve("Europe/Berlin").id)
        assertEquals("UTC", resolve("UTC").id)
        assertEquals("Etc/GMT-8", resolve("Etc/GMT-8").id)
        assertEquals("UTC", resolve("GMT").id)
        assertEquals("UTC", resolve("Z").id)
        assertEquals("Etc/UTC", resolve("Etc/UTC").id)
    }

    @Test
    fun windowsLegacyNamesResolveToIana() {
        assertEquals("Asia/Shanghai", resolve("China Standard Time").id)
        assertEquals("Asia/Taipei", resolve("Taiwan Standard Time").id)
        assertEquals("Asia/Tokyo", resolve("Tokyo Standard Time").id)
        assertEquals("Asia/Seoul", resolve("Korea Standard Time").id)
        assertEquals("Asia/Singapore", resolve("Singapore Standard Time").id)
        assertEquals("Asia/Hong_Kong", resolve("Hong Kong Standard Time").id)
        assertEquals("Europe/Berlin", resolve("W. Europe Standard Time").id)
        assertEquals("Europe/Budapest", resolve("Central Europe Standard Time").id)
        assertEquals("America/New_York", resolve("Eastern Standard Time").id)
        assertEquals("America/Los_Angeles", resolve("Pacific Standard Time").id)
        assertEquals("Europe/London", resolve("GMT Standard Time").id)
        assertEquals("Asia/Shanghai", resolve("china standard time").id) // 大小写不敏感
    }

    @Test
    fun windowsNameGivesSameInstantAsIana() {
        val windows = IcsDateTime("20260101T090000", tzid = "China Standard Time").resolve(shanghai, shanghai) { resolve(it) }
        val iana = IcsDateTime("20260101T090000", tzid = "Asia/Shanghai").resolve(shanghai, shanghai) { resolve(it) }
        assertEquals(iana, windows)
        assertEquals(Instant.parse("2026-01-01T01:00:00Z"), (iana as ResolvedDateTime.AtInstant).instant)
        // 编辑器索引层同样一致
        val a = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;TZID=China Standard Time:20260101T090000", "END:VEVENT", "END:VCALENDAR")
        val b = ics("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;TZID=Asia/Shanghai:20260101T090000", "END:VEVENT", "END:VCALENDAR")
        assertEquals(editor.index(b, "a", berlin).startEpochMs, editor.index(a, "a", berlin).startEpochMs)
    }

    @Test
    fun prefixedIdsTakeTheIanaSuffix() {
        assertEquals("Asia/Shanghai", resolve("/mozilla.org/20070129_1/Asia/Shanghai").id)
        assertEquals("Asia/Shanghai", resolve("/freeassociation.sourceforge.net/Asia/Shanghai").id)
        assertEquals("Asia/Shanghai", resolve("/apple.com/Asia/Shanghai").id)
        assertEquals("Europe/Berlin", resolve("/mozilla.org/20050926_1/Europe/Berlin").id)
        assertEquals("America/New_York", resolve("Custom/build/America/New_York").id)
        assertEquals("Asia/Shanghai", resolve("Custom/Zone/Asia/Shanghai").id)
    }

    @Test
    fun fixedOffsetPatternsRespectEtcSignConvention() {
        assertEquals("Etc/GMT-8", resolve("GMT+8").id)
        assertEquals("Etc/GMT-8", resolve("UTC+8").id)
        assertEquals("Etc/GMT+5", resolve("GMT-5").id)
        assertEquals("Etc/GMT-8", resolve("UTC+08:00").id)
        assertEquals(ZoneOffset.ofHours(8), resolve("GMT+8").rules.getOffset(Instant.parse("2026-06-01T00:00:00Z")))
        assertEquals(ZoneOffset.ofHours(-5), resolve("UTC-5").rules.getOffset(Instant.parse("2026-06-01T00:00:00Z")))
        assertEquals("GMT+05:30", resolve("UTC+05:30").id)
        assertEquals(ZoneOffset.ofHoursMinutesSeconds(5, 30, 0), resolve("GMT+05:30").rules.getOffset(Instant.EPOCH))
        assertEquals("GMT-03:30", resolve("GMT-03:30").id)
        assertEquals(ZoneOffset.ofHours(8), resolve("UTC+8:00").rules.getOffset(Instant.EPOCH))
    }

    @Test
    fun embeddedVtimezoneFallsBackToFixedOffset() {
        val vtimezone = ics(
            "BEGIN:VTIMEZONE", "TZID:Custom/Zone", "X-LIC-LOCATION:Custom/Zone",
            "BEGIN:STANDARD", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0800", "TZNAME:CST", "DTSTART:19700101T000000", "END:STANDARD",
            "BEGIN:DAYLIGHT", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0900", "TZNAME:CDT", "DTSTART:19700101T000000", "END:DAYLIGHT",
            "END:VTIMEZONE",
        )
        val zone = resolve("Custom/Zone", vtimezone)
        assertEquals("GMT+08:00", zone.id) // STANDARD 优先于 DAYLIGHT
        assertEquals(ZoneOffset.ofHours(8), zone.rules.getOffset(Instant.EPOCH))
        assertTrue(zone.rules.isFixedOffset)

        // 无 DTSTART 的子组件优先
        val noDtstart = ics("BEGIN:VTIMEZONE", "TZID:X", "BEGIN:DAYLIGHT", "TZOFFSETTO:+0930", "END:DAYLIGHT", "BEGIN:STANDARD", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0800", "DTSTART:19700101T000000", "END:STANDARD", "END:VTIMEZONE")
        assertEquals("GMT+09:30", resolve("X", noDtstart).id)

        // 只有 DAYLIGHT 时取第一个
        val onlyDaylight = ics("BEGIN:VTIMEZONE", "TZID:X", "BEGIN:DAYLIGHT", "DTSTART:19700101T000000", "TZOFFSETTO:-0500", "END:DAYLIGHT", "END:VTIMEZONE")
        assertEquals("GMT-05:00", resolve("X", onlyDaylight).id)
        // 子组件缺失时退化为组件内直接 TZOFFSETTO
        assertEquals("GMT+02:00", resolve("X", ics("BEGIN:VTIMEZONE", "TZID:X", "TZOFFSETTO:+0200", "END:VTIMEZONE")).id)
    }

    @Test
    fun unknownFallsBackToSystemZoneWithoutThrowing() {
        assertEquals(fallback, resolve("Totally Bogus/Zone"))
        assertEquals(fallback, resolve(""))
        assertEquals(fallback, resolve("   "))
        assertEquals(fallback, resolve("Mars/Olympus_Mons", ics("BEGIN:VTIMEZONE", "TZID:Mars/Olympus_Mons", "END:VTIMEZONE")))
    }

    @Test
    fun resolverOverridesWorkForLegacyAndOffsets() {
        assertEquals("Asia/Kolkata", resolve("India Standard Time").id)
        assertEquals("Australia/Sydney", resolve("AUS Eastern Standard Time").id)
        assertEquals("America/Chicago", resolve("Central Standard Time").id)
        assertEquals("Etc/GMT+12", resolve("Dateline Standard Time").id)
        assertEquals("UTC", resolve("Coordinated Universal Time").id)
    }
}
