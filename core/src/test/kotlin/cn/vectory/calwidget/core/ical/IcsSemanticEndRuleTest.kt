package cn.vectory.calwidget.core.ical

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * `DTEND` 与 `DURATION` 何时算同一份正文，按 RFC 5545 §3.8.5.3 / §3.3.6：重复事件的 `DTEND` 给出首实例起止的瞬时之差，
 * 之后每个实例沿用这一**精确时长**；`DURATION` 则对每个实例重新施加同一**名义时长**（周、日按日历推进，再加时、分、秒）。
 * 证明不了等价的写法一律按原行比较。
 */
class IcsSemanticEndRuleTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val newYork = "America/New_York"

    private fun envelope(vararg blocks: String): String = buildString {
        append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Example//Test//EN\r\n")
        blocks.forEach { append(it.replace("\n", "\r\n")).append("\r\n") }
        append("END:VCALENDAR\r\n")
    }

    private fun event(uid: String, vararg lines: String): String = buildString {
        append("BEGIN:VEVENT\nUID:$uid\nDTSTAMP:20260101T000000Z\n")
        lines.forEach { append(it).append('\n') }
        append("SUMMARY:排期\nEND:VEVENT")
    }

    private val uid = "end@calwidget"

    /** 两种写法语义相同，且比较对称。 */
    private fun assertSameBody(a: String, b: String) {
        assertTrue(IcsSemantic.equal(a, b, uid, shanghai))
        assertTrue(IcsSemantic.equal(b, a, uid, shanghai))
    }

    /** 两种写法被当作不同正文（含「证明不了，按原行比较」），且比较对称。 */
    private fun assertDifferentBody(a: String, b: String) {
        assertFalse(IcsSemantic.equal(a, b, uid, shanghai))
        assertFalse(IcsSemantic.equal(b, a, uid, shanghai))
    }

    private fun withStart(start: String, vararg lines: String) = envelope(event(uid, start, *lines))

    // ---- 单实例 ----

    @Test
    fun 单实例的结束时刻两种写法一致即等价() {
        val dtend = withStart("DTSTART;TZID=$newYork:20261030T080000", "DTEND;TZID=$newYork:20261101T080000")
        // 纽约 10 月 30 日 08:00 到 11 月 1 日 08:00：墙钟差两天，其间 11 月 1 日 02:00 回拨，精确时长 49 小时
        assertSameBody(dtend, withStart("DTSTART;TZID=$newYork:20261030T080000", "DURATION:PT49H"))
        assertSameBody(dtend, withStart("DTSTART;TZID=$newYork:20261030T080000", "DURATION:P2D"))
        assertDifferentBody(dtend, withStart("DTSTART;TZID=$newYork:20261030T080000", "DURATION:PT48H"))
    }

    @Test
    fun 跨春季缺口的实例按瞬时之差计() {
        // 纽约 2026-03-08 02:00→03:00 拨快：01:30 到 04:00 墙钟差 2 小时 30 分，精确时长只有 1 小时 30 分
        val dtend = withStart("DTSTART;TZID=$newYork:20260308T013000", "DTEND;TZID=$newYork:20260308T040000")
        assertSameBody(dtend, withStart("DTSTART;TZID=$newYork:20260308T013000", "DURATION:PT1H30M"))
        assertDifferentBody(dtend, withStart("DTSTART;TZID=$newYork:20260308T013000", "DURATION:PT2H30M"))
    }

    @Test
    fun 跨秋季回拨的实例按瞬时之差计() {
        // 纽约 2026-11-01 02:00→01:00 拨慢：00:30 到 03:30 墙钟差 3 小时，精确时长 4 小时
        val dtend = withStart("DTSTART;TZID=$newYork:20261101T003000", "DTEND;TZID=$newYork:20261101T033000")
        assertSameBody(dtend, withStart("DTSTART;TZID=$newYork:20261101T003000", "DURATION:PT4H"))
        assertDifferentBody(dtend, withStart("DTSTART;TZID=$newYork:20261101T003000", "DURATION:PT3H"))
    }

    @Test
    fun 墙钟落在回拨歧义段或缺口时不归一() {
        // 11 月 1 日 01:00 在纽约出现两次；03-08 02:30 不存在
        assertDifferentBody(
            withStart("DTSTART;TZID=$newYork:20261101T010000", "DTEND;TZID=$newYork:20261101T020000"),
            withStart("DTSTART;TZID=$newYork:20261101T010000", "DURATION:PT1H"),
        )
        assertDifferentBody(
            withStart("DTSTART;TZID=$newYork:20261101T003000", "DTEND;TZID=$newYork:20261101T013000"),
            withStart("DTSTART;TZID=$newYork:20261101T003000", "DURATION:PT1H"),
        )
        assertDifferentBody(
            withStart("DTSTART;TZID=$newYork:20260308T013000", "DTEND;TZID=$newYork:20260308T023000"),
            withStart("DTSTART;TZID=$newYork:20260308T013000", "DURATION:PT1H"),
        )
    }

    // ---- 重复事件 ----

    @Test
    fun 重复事件换时之后的实例让带日分量的名义时长偏离精确时长() {
        // 10 月 30 日、31 日、11 月 1 日各一次；11 月 1 日 02:00 回拨
        val dtend = withStart(
            "DTSTART;TZID=$newYork:20261030T080000", "DTEND;TZID=$newYork:20261031T080000", "RRULE:FREQ=DAILY;COUNT=3",
        )
        // DTEND：每个实例都是精确 24 小时；10 月 31 日 08:00（EDT）的实例结束于 11 月 1 日 07:00（EST）
        assertSameBody(dtend, withStart("DTSTART;TZID=$newYork:20261030T080000", "DURATION:PT24H", "RRULE:FREQ=DAILY;COUNT=3"))
        // DURATION:P1D：10 月 31 日的实例结束于 11 月 1 日 08:00——同一个事件，两种写法的结束时刻不同
        assertDifferentBody(dtend, withStart("DTSTART;TZID=$newYork:20261030T080000", "DURATION:P1D", "RRULE:FREQ=DAILY;COUNT=3"))
    }

    @Test
    fun 规则在换时之前结束则带日分量的名义时长仍等于精确时长() {
        val same = "DTSTART;TZID=$newYork:20261028T080000"
        assertSameBody(
            withStart(same, "DTEND;TZID=$newYork:20261029T080000", "RRULE:FREQ=DAILY;COUNT=3"),
            withStart(same, "DURATION:P1D", "RRULE:FREQ=DAILY;COUNT=3"),
        )
        // 多出来的实例跨过 11 月 1 日 02:00 的回拨
        assertDifferentBody(
            withStart(same, "DTEND;TZID=$newYork:20261029T080000", "RRULE:FREQ=DAILY;COUNT=6"),
            withStart(same, "DURATION:P1D", "RRULE:FREQ=DAILY;COUNT=6"),
        )
    }

    @Test
    fun 只含时分秒的时长与开始时刻无关对任意规则成立() {
        assertSameBody(
            withStart("DTSTART;TZID=$newYork:20261030T080000", "DTEND;TZID=$newYork:20261030T090000", "RRULE:FREQ=DAILY"),
            withStart("DTSTART;TZID=$newYork:20261030T080000", "DURATION:PT1H", "RRULE:FREQ=DAILY"),
        )
        // 柏林每天 08:00 到 10 月 26 日截止，10 月 25 日 03:00 回拨
        assertSameBody(
            withStart("DTSTART;TZID=Europe/Berlin:20261020T080000", "DTEND;TZID=Europe/Berlin:20261020T090000", "RRULE:FREQ=DAILY;UNTIL=20261026T060000Z"),
            withStart("DTSTART;TZID=Europe/Berlin:20261020T080000", "DURATION:PT1H", "RRULE:FREQ=DAILY;UNTIL=20261026T060000Z"),
        )
    }

    @Test
    fun 无界规则只在首实例之后再无换时才允许带日分量的名义时长() {
        // 上海自 1991 年起没有换时：名义一天恒等于精确 24 小时
        assertSameBody(
            withStart("DTSTART;TZID=Asia/Shanghai:20261030T080000", "DTEND;TZID=Asia/Shanghai:20261031T080000", "RRULE:FREQ=DAILY"),
            withStart("DTSTART;TZID=Asia/Shanghai:20261030T080000", "DURATION:P1D", "RRULE:FREQ=DAILY"),
        )
        // 纽约此后还有换时，无界规则无法逐实例证明
        assertDifferentBody(
            withStart("DTSTART;TZID=$newYork:20261030T080000", "DTEND;TZID=$newYork:20261031T080000", "RRULE:FREQ=DAILY"),
            withStart("DTSTART;TZID=$newYork:20261030T080000", "DURATION:P1D", "RRULE:FREQ=DAILY"),
        )
    }

    @Test
    fun 逐实例证明计入RDATE并排除EXDATE() {
        val start = "DTSTART;TZID=$newYork:20261030T080000"
        val dtend = withStart(start, "DTEND;TZID=$newYork:20261031T080000", "RDATE;TZID=$newYork:20261031T080000")
        // RDATE 的实例同样跨过回拨
        assertDifferentBody(dtend, withStart(start, "DURATION:P1D", "RDATE;TZID=$newYork:20261031T080000"))
        // 被 EXDATE 排除的实例不参与证明
        assertSameBody(
            withStart(start, "DTEND;TZID=$newYork:20261031T080000", "RDATE;TZID=$newYork:20261031T080000", "EXDATE;TZID=$newYork:20261031T080000"),
            withStart(start, "DURATION:P1D", "RDATE;TZID=$newYork:20261031T080000", "EXDATE;TZID=$newYork:20261031T080000"),
        )
        // 换时之前的 RDATE 实例不破坏等价
        assertSameBody(
            withStart("DTSTART;TZID=$newYork:20261029T080000", "DTEND;TZID=$newYork:20261030T080000", "RDATE;TZID=$newYork:20261030T080000"),
            withStart("DTSTART;TZID=$newYork:20261029T080000", "DURATION:P1D", "RDATE;TZID=$newYork:20261030T080000"),
        )
    }

    @Test
    fun 逐实例证明有预算超限即按原行比较() {
        fun daily(count: Int, end: String) =
            withStart("DTSTART;TZID=Asia/Shanghai:20200101T080000", end, "RRULE:FREQ=DAILY;COUNT=$count")
        // 上海没有换时，两种写法确实等价；实例数超出证明预算后不再归一（宁可把同义改写判成分叉）
        // 预算是 4 096 个实例（含 DTSTART）：恰好用满仍可证明，再多一个就不行
        assertSameBody(daily(4_096, "DTEND;TZID=Asia/Shanghai:20200102T080000"), daily(4_096, "DURATION:P1D"))
        assertDifferentBody(daily(4_097, "DTEND;TZID=Asia/Shanghai:20200102T080000"), daily(4_097, "DURATION:P1D"))
    }

    @Test
    fun 自带时长的RDATE不归一() {
        assertDifferentBody(
            withStart("DTSTART:20261030T080000Z", "DTEND:20261030T090000Z", "RDATE;VALUE=PERIOD:20261031T080000Z/PT1H"),
            withStart("DTSTART:20261030T080000Z", "DURATION:PT1H", "RDATE;VALUE=PERIOD:20261031T080000Z/PT1H"),
        )
    }

    @Test
    fun 不带结束属性的例外继承主组件时长时不归一() {
        fun withException(masterEnd: String, exceptionEnd: String?) = envelope(
            event(uid, "DTSTART;TZID=$newYork:20261028T080000", masterEnd, "RRULE:FREQ=DAILY;COUNT=3"),
            event(
                uid,
                "RECURRENCE-ID;TZID=$newYork:20261029T080000",
                "DTSTART;TZID=$newYork:20261031T080000",
                *listOfNotNull(exceptionEnd).toTypedArray(),
            ),
        )
        val dtend = "DTEND;TZID=$newYork:20261029T080000"
        // 主组件的三个实例（10 月 28–30 日）都不跨换时，两种写法对它们等价；但例外挪到 10 月 31 日且不带结束属性，
        // 它继承的时长从 10 月 31 日 08:00（EDT）起算：按 DTEND 是精确 24 小时，结束于 11 月 1 日 07:00（EST）；
        // 按 DURATION:P1D 是名义一天，结束于 11 月 1 日 08:00
        assertDifferentBody(withException(dtend, null), withException("DURATION:P1D", null))
        // 例外自带结束属性时不继承
        assertSameBody(withException(dtend, "DURATION:PT1H"), withException("DURATION:P1D", "DURATION:PT1H"))
    }

    // ---- 不归一的写法 ----

    @Test
    fun 浮动时间不归一() {
        assertDifferentBody(
            withStart("DTSTART:20261030T080000", "DTEND:20261030T090000"),
            withStart("DTSTART:20261030T080000", "DURATION:PT1H"),
        )
    }

    @Test
    fun 结束的时区绑定与开始不同不归一() {
        // 柏林 10 月 20 日 08:00 = 06:00Z；结束用 UTC 写、时长相对开始，在不同设备时区下可能表达不同时长
        assertDifferentBody(
            withStart("DTSTART;TZID=Europe/Berlin:20261020T080000", "DTEND:20261020T070000Z"),
            withStart("DTSTART;TZID=Europe/Berlin:20261020T080000", "DURATION:PT1H"),
        )
    }

    @Test
    fun 两种结束属性并存或时长为负时不归一() {
        assertDifferentBody(
            withStart("DTSTART;TZID=Asia/Shanghai:20261030T080000", "DTEND;TZID=Asia/Shanghai:20261030T090000", "DURATION:PT1H"),
            withStart("DTSTART;TZID=Asia/Shanghai:20261030T080000", "DTEND;TZID=Asia/Shanghai:20261030T090000", "DURATION:PT2H"),
        )
        assertDifferentBody(
            withStart("DTSTART;TZID=Asia/Shanghai:20261030T090000", "DTEND;TZID=Asia/Shanghai:20261030T080000"),
            withStart("DTSTART;TZID=Asia/Shanghai:20261030T090000", "DURATION:-PT1H"),
        )
    }

    @Test
    fun 内嵌固定偏移声明的未知时区可以归一季节性声明不能() {
        val fixed = envelope(
            "BEGIN:VTIMEZONE\nTZID:Review/East8\nBEGIN:STANDARD\nDTSTART:19700101T000000\nTZOFFSETFROM:+0800\nTZOFFSETTO:+0800\nEND:STANDARD\nEND:VTIMEZONE",
            event(uid, "DTSTART;TZID=Review/East8:20261030T080000", "DTEND;TZID=Review/East8:20261030T090000"),
        )
        assertSameBody(
            fixed,
            envelope(
                "BEGIN:VTIMEZONE\nTZID:Review/East8\nBEGIN:STANDARD\nDTSTART:19700101T000000\nTZOFFSETFROM:+0800\nTZOFFSETTO:+0800\nEND:STANDARD\nEND:VTIMEZONE",
                event(uid, "DTSTART;TZID=Review/East8:20261030T080000", "DURATION:PT1H"),
            ),
        )
        val seasonal = "BEGIN:VTIMEZONE\nTZID:Review/Seasonal\nBEGIN:STANDARD\nDTSTART:19701101T030000\nRRULE:FREQ=YEARLY;BYMONTH=11;BYDAY=1SU\nTZOFFSETFROM:+0200\nTZOFFSETTO:+0100\nEND:STANDARD\nBEGIN:DAYLIGHT\nDTSTART:19700301T020000\nRRULE:FREQ=YEARLY;BYMONTH=3;BYDAY=-1SU\nTZOFFSETFROM:+0100\nTZOFFSETTO:+0200\nEND:DAYLIGHT\nEND:VTIMEZONE"
        assertDifferentBody(
            envelope(seasonal, event(uid, "DTSTART;TZID=Review/Seasonal:20260701T090000", "DTEND;TZID=Review/Seasonal:20260701T100000")),
            envelope(seasonal, event(uid, "DTSTART;TZID=Review/Seasonal:20260701T090000", "DURATION:PT1H")),
        )
    }

    @Test
    fun 没有任何声明的未知时区不归一() {
        assertDifferentBody(
            withStart("DTSTART;TZID=Review/Nowhere:20261030T080000", "DTEND;TZID=Review/Nowhere:20261030T090000"),
            withStart("DTSTART;TZID=Review/Nowhere:20261030T080000", "DURATION:PT1H"),
        )
    }

    // ---- 全天事件 ----

    @Test
    fun 全天事件按日历日计() {
        val bare = withStart("DTSTART;VALUE=DATE:20261101")
        assertSameBody(bare, withStart("DTSTART;VALUE=DATE:20261101", "DURATION:P1D"))
        assertSameBody(
            withStart("DTSTART;VALUE=DATE:20261101", "DTEND;VALUE=DATE:20261108"),
            withStart("DTSTART;VALUE=DATE:20261101", "DURATION:P1W"),
        )
        assertSameBody(
            withStart("DTSTART;VALUE=DATE:20261101", "DTEND;VALUE=DATE:20261108", "RRULE:FREQ=WEEKLY;COUNT=4"),
            withStart("DTSTART;VALUE=DATE:20261101", "DURATION:P1W", "RRULE:FREQ=WEEKLY;COUNT=4"),
        )
        // 结束不晚于开始、或时长带时分秒分量：不是全天事件允许的写法，按原行比较
        assertDifferentBody(bare, withStart("DTSTART;VALUE=DATE:20261101", "DTEND;VALUE=DATE:20261101"))
        assertDifferentBody(
            withStart("DTSTART;VALUE=DATE:20261101", "DTEND;VALUE=DATE:20261102"),
            withStart("DTSTART;VALUE=DATE:20261101", "DURATION:P1DT1H"),
        )
    }
}
