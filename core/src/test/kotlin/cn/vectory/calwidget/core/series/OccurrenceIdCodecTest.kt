package cn.vectory.calwidget.core.series

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime

class OccurrenceIdCodecTest {
    private val codec = DefaultOccurrenceIdCodec
    private val key = SeriesKey("c", "u")

    @Test
    fun `固定编码向量及有符号边界往返`() {
        val vectors = mapOf(
            OccurrenceId.Single(key) to "o1.Yw.dQ.s",
            OccurrenceId.Recurring(key, RecurrenceSlot.CivilDate(LocalDate.ofEpochDay(0))) to "o1.Yw.dQ.d.0",
            OccurrenceId.Recurring(key, RecurrenceSlot.ExactInstant(Instant.ofEpochSecond(-1))) to "o1.Yw.dQ.i.-1",
            OccurrenceId.Recurring(key, RecurrenceSlot.FloatingWall(LocalDateTime.of(1, 1, 1, 0, 0))) to
                "o1.Yw.dQ.w.00010101T000000",
        )
        for ((id, token) in vectors) {
            assertEquals(token, codec.encode(id))
            assertEquals(id, codec.decode(token))
        }

        val unicode = SeriesKey("日历.%/", "会,议;😀/\\")
        val ids = listOf(
            OccurrenceId.Single(unicode),
            OccurrenceId.Recurring(unicode, RecurrenceSlot.CivilDate(LocalDate.of(1, 1, 1))),
            OccurrenceId.Recurring(unicode, RecurrenceSlot.CivilDate(LocalDate.of(9999, 12, 31))),
            OccurrenceId.Recurring(unicode, RecurrenceSlot.ExactInstant(Instant.parse("0001-01-01T00:00:00Z"))),
            OccurrenceId.Recurring(unicode, RecurrenceSlot.ExactInstant(Instant.parse("9999-12-31T23:59:59Z"))),
            OccurrenceId.Recurring(unicode, RecurrenceSlot.FloatingWall(LocalDateTime.of(9999, 12, 31, 23, 59, 59))),
            OccurrenceId.Single(SeriesKey("a/b", "c")),
            OccurrenceId.Single(SeriesKey("a", "b/c")),
        )
        val tokens = ids.map(codec::encode)
        assertEquals(ids.size, tokens.toSet().size)
        assertEquals(ids, tokens.map(codec::decode))
    }

    @Test
    fun `拒绝非法别名 UTF8 文本及日期溢出`() {
        val malformed = listOf(
            "", "o2.Yw.dQ.s", "o1.Yw.dQ", "o1.Yw.dQ.s.extra", "o1.Yw.dQ.x.1", "o1.Yw.dQ.i.1.",
            "o1..dQ.s", "o1.Yw..s", "o1.Yw==.dQ.s", "o1.Yx.dQ.s", "o1.Y%77.dQ.s",
            "o1._w.dQ.s", "o1.7aCA.dQ.s", "o1.wK8.dQ.s",
            "o1.Yw.dQ.d.00", "o1.Yw.dQ.i.-0", "o1.Yw.dQ.i.+1", "o1.Yw.dQ.i.1 ",
            "o1.Yw.dQ.i.9223372036854775808", "o1.Yw.dQ.d.9223372036854775807",
            "o1.Yw.dQ.d.${LocalDate.of(0, 12, 31).toEpochDay()}",
            "o1.Yw.dQ.d.${LocalDate.of(10000, 1, 1).toEpochDay()}",
            "o1.Yw.dQ.i.${Instant.parse("0000-12-31T23:59:59Z").epochSecond}",
            "o1.Yw.dQ.i.${Instant.parse("+10000-01-01T00:00:00Z").epochSecond}",
            "o1.Yw.dQ.w.00000101T010000", "o1.Yw.dQ.w.20260229T010000",
            "o1.Yw.dQ.w.20260101T235960", "o1.Yw.dQ.w.20260101t010000",
        )
        malformed.forEach { assertNull(it, codec.decode(it)) }
        assertThrows(IllegalArgumentException::class.java) { SeriesKey("c", "\uD800") }
    }

    @Test
    fun `身份按无符号 UTF8 再按分支和自然时间排序`() {
        val sorted = listOf(
            OccurrenceId.Single(key),
            OccurrenceId.Recurring(key, RecurrenceSlot.CivilDate(LocalDate.ofEpochDay(-1))),
            OccurrenceId.Recurring(key, RecurrenceSlot.CivilDate(LocalDate.ofEpochDay(0))),
            OccurrenceId.Recurring(key, RecurrenceSlot.ExactInstant(Instant.EPOCH)),
            OccurrenceId.Recurring(key, RecurrenceSlot.FloatingWall(LocalDateTime.of(1970, 1, 1, 0, 0))),
            OccurrenceId.Single(SeriesKey("c", "\uE000")),
            OccurrenceId.Single(SeriesKey("c", "😀")),
        )
        assertEquals(sorted, sorted.reversed().sortedWith(OccurrenceIdOrder))
    }
}
