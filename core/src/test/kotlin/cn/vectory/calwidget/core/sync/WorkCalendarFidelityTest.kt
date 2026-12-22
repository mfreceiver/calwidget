package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.domain.AlarmId
import cn.vectory.calwidget.core.domain.AlarmIdCodec
import cn.vectory.calwidget.core.domain.CalendarProjection
import cn.vectory.calwidget.core.domain.FiredKeyCodec
import cn.vectory.calwidget.core.domain.ReminderPlanner
import cn.vectory.calwidget.core.domain.agendaGroups
import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsDocument
import cn.vectory.calwidget.core.ical.IcsText
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.EventTiming
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.RecurrencePreset
import cn.vectory.calwidget.core.model.ReminderSpec
import cn.vectory.calwidget.core.model.RruleEdit
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.Completeness
import cn.vectory.calwidget.core.series.DateRange
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.ExpansionResult
import cn.vectory.calwidget.core.series.InstantRange
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.QueryWindow
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResolvedSeries
import cn.vectory.calwidget.core.series.SeriesAssembler
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.AgendaRead
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.DefaultSeriesRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.PutResult
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.draftOf
import cn.vectory.calwidget.core.storage.openInMemorySchema
import cn.vectory.calwidget.core.storage.snapshotBudget
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * 100% 合成的「工作日历」等价语料（零隐私：标题 / 地址 / UID / 机构 / 人员全部虚构，不对应任何现实会议、单位或个人），
 * 走真实 SQLite（[openInMemorySchema]）+ [DefaultIcsEditor] + [EventRepository] + [DefaultSyncEngine] + [FakeRadicale]，
 * 固化真实样本暴露出的全部形态特征：
 * - 双同刻 `-PT15M` DISPLAY 提醒（各自带 `UID` / `X-WR-ALARMUID` / `ACKNOWLEDGED` / `X-APPLE-DEFAULT-ALARM`）；
 * - 未知属性 / 未知参数、Outlook `X-MICROSOFT-CDO-*`、两套 `VTIMEZONE`（`Asia/Shanghai` + Windows `China Standard Time`）；
 * - 80 字符物理折行 HEX UID、同资源旁侧 VEVENT、非 DISPLAY（`ACTION:AUDIO`）闹钟；
 * - LF / CRLF、75 字节 UTF-8 中文折行、幂等 EXDATE、跨设备时区、全天双提醒与提醒身份、月重复 `BYMONTHDAY`。
 */
class WorkCalendarFidelityTest {

    // ----------------------------------------------------------------------------------------- 基础设施

    private class FakeClock(var current: Long) {
        fun now(): Long = current
    }

    private lateinit var db: SqlDatabase
    private lateinit var fake: FakeRadicale
    private lateinit var calendars: CalendarRepository
    private lateinit var outbox: OutboxRepository
    private lateinit var events: EventRepository
    private val clock = FakeClock(NOW)
    private var idCounter = 0
    private val editor = DefaultIcsEditor()
    private val expander = DefaultSeriesExpander()
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val newYork: ZoneId = ZoneId.of("America/New_York")
    private val budget = ExpansionBudget(2_000_000, 20_000)

    @Before
    fun setUp() {
        db = openInMemorySchema()
        fake = FakeRadicale().also { it.start() }
        calendars = CalendarRepository(db, clock::now)
        outbox = OutboxRepository(db, clock::now)
        events = EventRepository(db, editor, shanghai, clock::now, { "id${++idCounter}" }, outbox)
        AccountRepository(db, clock::now).upsert(
            Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "user", "user", null, null, clock.now(), clock.now()),
        )
    }

    @After
    fun tearDown() {
        fake.shutdown()
        db.close()
    }

    private suspend fun sync(forceFullPull: Boolean = false) = DefaultSyncEngine(
        SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, clock::now, zoneProvider = { shanghai },
    ).sync(CalDavCredentials(fake.baseUrl, "user", "pass"), forceFullPull = forceFullPull)

    /** 本地日历行（同时告知假服务器）；[writable]=false 时服务器不宣告写权限、本地标记远端只读。 */
    private fun seedCalendar(
        id: String, path: String, displayName: String, onServer: Boolean = true, writable: Boolean = true,
    ): Calendar {
        if (onServer) fake.addCalendar(path, displayName, writable)
        return calendars.upsert(
            Calendar(
                id = id, accountId = Account.SINGLE_ACCOUNT_ID, remoteUrl = path, displayName = displayName,
                remoteColor = null, localColor = null, isVisible = true, isLocalReadonly = false, remoteReadonly = !writable,
                supportsSyncToken = onServer, ctag = null, syncToken = null, sortOrder = 0, updatedAtMs = clock.now(),
            ),
        )
    }

    // ----------------------------------------------------------------------------------------- 合成语料

    /** 80 个十六进制字符的合成 UID（确定性生成，不含任何现实语义）。 */
    private val hexUid: String = (0 until 80).joinToString("") { "0123456789abcdef"[(it * 7 + 3) % 16].toString() }

    /** UID 的原文物理折行：故意采用 74 + 11 字节的非规范折法，用来证明「沿用原折行」而非按 75 字节重折。 */
    private val uidPhysical: List<String> = listOf("UID:" + hexUid.take(70), " " + hexUid.drop(70))

    /** 按 UTF-8 字节在字符边界处折行（每物理行 ≤ 75 字节）。 */
    private fun foldPhysical(prefix: String, value: String): List<String> {
        val out = ArrayList<String>()
        var line = StringBuilder(prefix)
        for (ch in value) {
            if (line.toString().toByteArray(UTF_8).size + ch.toString().toByteArray(UTF_8).size > 75) {
                out += line.toString()
                line = StringBuilder(" ")
            }
            line.append(ch)
        }
        out += line.toString()
        return out
    }

    private val foldedDescription: List<String> =
        foldPhysical("DESCRIPTION;LANGUAGE=zh-CN:", "这是一段合成的折叠描述文本，用于验证七十五字节中文折行不会被切断多字节字符，不含任何现实信息。")

    private val vtimezones = listOf(
        "BEGIN:VTIMEZONE", "TZID:Asia/Shanghai", "X-MICROSOFT-CDO-TZID:57",
        "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0800", "TZNAME:CST", "END:STANDARD",
        "END:VTIMEZONE",
        "BEGIN:VTIMEZONE", "TZID:China Standard Time", "X-MICROSOFT-CDO-TZID:57",
        "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0800", "TZOFFSETTO:+0800", "TZNAME:China Standard Time", "END:STANDARD",
        "END:VTIMEZONE",
    )

    private val cdoProps = listOf(
        "X-MICROSOFT-CDO-ALLDAYEVENT:FALSE",
        "X-MICROSOFT-CDO-BUSYSTATUS:BUSY",
        "X-MICROSOFT-CDO-INTENDEDSTATUS:BUSY",
        "X-MICROSOFT-CDO-IMPORTANCE:1",
        "X-MICROSOFT-CDO-OWNERAPPTID:2112345678",
        "X-MICROSOFT-CDO-APPT-SEQUENCE:0",
    )

    private val unknownProp = "X-UNKNOWN-VENDOR-PROP;X-CUSTOM-PARAM=1;LANGUAGE=zh-CN:未知属性值"

    private val displayAlarmA = listOf(
        "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:提醒甲", "TRIGGER:-PT15M", "UID:alarm-aaaa-0001", "X-WR-ALARMUID:alarm-aaaa-0001",
        "ACKNOWLEDGED:20260409T120000Z", "X-APPLE-DEFAULT-ALARM:TRUE", "END:VALARM",
    )
    private val displayAlarmB = listOf(
        "BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION;LANGUAGE=zh-CN:提醒乙", "TRIGGER:-PT15M", "UID:alarm-bbbb-0002",
        "X-WR-ALARMUID:alarm-bbbb-0002", "ACKNOWLEDGED:20260409T120001Z", "X-APPLE-DEFAULT-ALARM:TRUE",
        "X-WR-ALARMID:7B2F1C0A-9D3E-4F5A-8B1C-2D3E4F5A6B7C", "END:VALARM",
    )
    private val audioAlarm = listOf(
        "BEGIN:VALARM", "ACTION:AUDIO", "TRIGGER:-PT30M", "ATTACH;VALUE=URI:Basso", "X-UNKNOWN-ALARM-PROP:keep-me", "END:VALARM",
    )

    private val mainEventHead = listOf(
        "BEGIN:VEVENT", *uidPhysical.toTypedArray(), "SUMMARY:$ORIGINAL_SUMMARY",
        "DTSTART;TZID=China Standard Time:20260410T090000", "DTEND;TZID=China Standard Time:20260410T100000",
        "DTSTAMP:20260401T020000Z", "CREATED:20260401T020000Z", "SEQUENCE:0", "STATUS:CONFIRMED", "TRANSP:OPAQUE",
        *cdoProps.toTypedArray(), unknownProp, *foldedDescription.toTypedArray(), "LOCATION:线上会议室（虚构地址）",
    )

    private val sideEvent = listOf(
        "BEGIN:VEVENT", "UID:side-0000-0000-0000-000000000001", "DTSTAMP:20260401T020000Z", "SUMMARY:旁侧合成条目",
        "DTSTART:20260411T090000Z", "DTEND:20260411T093000Z", "END:VEVENT",
    )

    private fun workResource(sep: String = "\r\n", summary: String = ORIGINAL_SUMMARY): String {
        val head = if (summary == ORIGINAL_SUMMARY) mainEventHead else mainEventHead.map { if (it == "SUMMARY:$ORIGINAL_SUMMARY") "SUMMARY:$summary" else it }
        return (
            listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Synthetic//WorkFidelity//ZH", "CALSCALE:GREGORIAN", "METHOD:PUBLISH") +
                vtimezones + head + displayAlarmA + displayAlarmB + audioAlarm + listOf("END:VEVENT") + sideEvent + listOf("END:VCALENDAR")
            ).joinToString(sep, postfix = sep)
    }

    /** 单 VEVENT 合成资源（共享两套 VTIMEZONE），[props] 置于 SUMMARY 之后。 */
    private fun singleEventResource(uid: String, vararg props: String): String = (
        listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Synthetic//WorkFidelity//ZH") + vtimezones +
            listOf("BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20260601T000000Z", "SUMMARY:$uid") + props.toList() + listOf("END:VEVENT", "END:VCALENDAR")
        ).joinToString("\r\n", postfix = "\r\n")

    // ----------------------------------------------------------------------------------------- 断言工具

    private val editedLinePrefixes = listOf("SUMMARY", "DTSTAMP", "LAST-MODIFIED", "SEQUENCE")

    /** 去掉允许被外科编辑改写的属性行后的物理行序列（续行保留，用于证明未修改行的折行逐字节不变）。 */
    private fun skeleton(text: String, extra: Set<String> = emptySet()): List<String> {
        val out = ArrayList<String>()
        var skipping = false
        for (line in text.split("\r\n")) {
            if (line.isEmpty()) continue
            val isCont = line.startsWith(" ") || line.startsWith("\t")
            if (isCont && skipping) continue
            skipping = !isCont && editedLinePrefixes.any { line.startsWith(it) }
            if (!skipping && line !in extra) out += line
        }
        return out
    }

    private fun blocks(text: String, component: String): List<String> =
        Regex("BEGIN:$component\r\n.*?END:$component\r\n", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.value }.toList()

    private fun physicalLines(text: String): List<String> = text.split("\r\n").filter { it.isNotEmpty() }

    private fun instant(text: String): Instant = Instant.parse(text)

    private data class DbSnapshot(val eventRow: List<List<Any?>>, val outboxRows: List<List<Any?>>)

    private fun snapshot(eventId: String): DbSnapshot {
        val row = db.query(
            "SELECT summary, calendar_id, icalendar_data, sync_status, remote_href, etag, updated_at_ms FROM events WHERE id = ?", eventId,
        ) { r -> (0..6).map { if (r.isNull(it)) null else r.string(it) } }
        val outboxRows = db.query(
            "SELECT event_id, op_kind, target_calendar_id, target_href, old_calendar_id, old_remote_href, old_etag FROM sync_outbox ORDER BY id",
        ) { r -> (0..6).map { if (r.isNull(it)) null else r.string(it) } }
        return DbSnapshot(row, outboxRows)
    }

    private fun seriesOf(rows: List<Event>, zone: ZoneId): List<ResolvedSeries> =
        SeriesAssembler().assemble(rows, zone).values.map { (it as SeriesAssembly.Ready).series }

    // ----------------------------------------------------------------------------------------- 场景 1

    @Test
    fun `端到端：跨日历移动推送回读后双同刻提醒、未知属性、CDO 属性、双 VTIMEZONE 与折行 UID 逐字节保留`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val input = workResource()
            fake.putResource("/user/work/", "$hexUid.ics", input)

            val pull = sync()
            assertEquals(pull.errors.toString(), emptyList<String>(), pull.errors)
            assertEquals(1, pull.pulledInserted)
            val row = events.listByCalendar(work.id).single()
            assertEquals(hexUid, row.uid)
            assertEquals("/user/work/$hexUid.ics", row.remoteHref)
            // REPORT XML 解析按 XML 1.0 规范将 text 内 \r\n 规整为 \n；后续编辑写回会恢复标准 CRLF
            assertEquals(input.replace("\r\n", "\n"), row.icalendarData)

            val draft = draftOf(row, editor, shanghai, preserveOriginalAlarms = true).copy(summary = RENAMED)
            assertTrue(draft.preserveOriginalAlarms)
            assertEquals(EventTiming.Timed(instant("2026-04-10T01:00:00Z"), instant("2026-04-10T02:00:00Z")), draft.timing)
            val moved = events.update(row.id, draft, personal.id)
            assertEquals(personal.id, moved.calendarId)
            assertEquals(OutboxOpKind.MOVE, outbox.get(row.id)!!.opKind)

            fake.clearLog()
            val push = sync()
            assertEquals(push.errors.toString(), emptyList<String>(), push.errors)
            assertEquals(1, push.pushed)
            val put = fake.requests("PUT").single()
            assertEquals("/user/personal/$hexUid.ics", put.path)
            assertEquals("*", put.getHeader("If-None-Match"))
            val delete = fake.requests("DELETE").single()
            assertEquals("/user/work/$hexUid.ics", delete.path)
            val putBody = put.body.clone().readUtf8()
            val server = fake.resource("/user/personal/", "$hexUid.ics")!!.ics
            assertEquals(putBody, server)
            assertNull(fake.resource("/user/work/", "$hexUid.ics"))
            val after = events.get(row.id)!!
            assertEquals(SyncStatus.CLEAN, after.syncStatus)
            assertEquals(personal.id, after.calendarId)
            assertEquals("/user/personal/$hexUid.ics", after.remoteHref)
            assertEquals(server, after.icalendarData)
            assertTrue(outbox.listAll().isEmpty())

            // 只有标题与修订戳变化；其它物理行（含续行）顺序与字节完全一致
            assertTrue(server.contains("SUMMARY:$RENAMED\r\n"))
            assertTrue(server.contains("SEQUENCE:1\r\n"))
            assertTrue(server.contains("DTSTART;TZID=China Standard Time:20260410T090000\r\n"))
            assertTrue(server.contains("DTEND;TZID=China Standard Time:20260410T100000\r\n"))
            assertEquals(skeleton(input), skeleton(server))

            // 折行 UID 沿用原物理折行（74 + 11 字节），而不是按 75 字节重折
            val lines = physicalLines(server)
            val uidAt = lines.indexOf(uidPhysical[0])
            assertTrue(uidAt >= 0)
            assertEquals(uidPhysical, lines.subList(uidAt, uidAt + 2))
            assertEquals(hexUid, lines.subList(uidAt, uidAt + 2).joinToString("").removePrefix("UID:").replace(" ", ""))

            // 两个 VTIMEZONE 整块逐字节保留且顺序不变
            assertEquals(blocks(input, "VTIMEZONE"), blocks(server, "VTIMEZONE"))
            assertEquals(2, blocks(server, "VTIMEZONE").size)
            assertEquals(setOf("Asia/Shanghai", "China Standard Time"), editor.parse(server, shanghai).vtimezones.keys)

            // 三个 VALARM（两个同刻 -PT15M DISPLAY + 一个 ACTION:AUDIO）整块逐字节保留、顺序不变
            assertEquals(blocks(input, "VALARM"), blocks(server, "VALARM"))
            assertEquals(3, blocks(server, "VALARM").size)
            assertEquals(displayAlarmA.joinToString("\r\n") + "\r\n", blocks(server, "VALARM")[0])
            assertEquals(displayAlarmB.joinToString("\r\n") + "\r\n", blocks(server, "VALARM")[1])
            assertEquals(audioAlarm.joinToString("\r\n") + "\r\n", blocks(server, "VALARM")[2])
            assertEquals(2, Regex("TRIGGER:-PT15M\r\n").findAll(server).count())

            // 旁侧 VEVENT 与全部 X-MICROSOFT-CDO-* / 未知属性行逐字节保留
            assertEquals(2, blocks(server, "VEVENT").size)
            assertEquals(sideEvent.joinToString("\r\n") + "\r\n", blocks(server, "VEVENT")[1])
            for (prop in cdoProps) assertEquals(prop, Regex(Regex.escape(prop) + "\r\n").findAll(server).single().value.trimEnd('\r', '\n'))
            // 事件内 6 条 + 两个 VTIMEZONE 各 1 条 TZID 映射
            assertEquals(cdoProps.size + 2, Regex("X-MICROSOFT-CDO-[A-Z-]+:").findAll(server).count())
            assertEquals(1, Regex(Regex.escape(unknownProp) + "\r\n").findAll(server).count())

            val parsed = editor.parse(server, shanghai)
            assertEquals(2, parsed.events.size)
            val main = parsed.mainEvent(hexUid)!!
            assertEquals(RENAMED, main.summary)
            assertEquals(3, main.alarms.size)
            assertEquals(2, main.displayAlarms.size)
            assertEquals(2, main.displayAlarms.count { (it.trigger as AlarmTrigger.Relative).duration == Duration.ofMinutes(-15) })
        }
    }

    @Test
    fun `显式清空提醒只删 DISPLAY VALARM，ACTION AUDIO 块逐字节保留`() {
        val work = seedCalendar("work", "/user/work/", "工作", onServer = false)
        val input = workResource()
        val row = events.upsertFromRemote(work.id, hexUid, "/user/work/$hexUid.ics", "e1", input, shanghai).event
        val draft = draftOf(row, editor, shanghai, preserveOriginalAlarms = false).copy(reminders = emptyList(), summary = RENAMED)
        assertFalse(draft.preserveOriginalAlarms)
        assertTrue(draft.reminders.isEmpty())

        val out = events.update(row.id, draft).icalendarData
        assertFalse(out.contains("ACTION:DISPLAY"))
        assertEquals(listOf(audioAlarm.joinToString("\r\n") + "\r\n"), blocks(out, "VALARM"))
        assertTrue(out.contains("ATTACH;VALUE=URI:Basso\r\n"))
        assertTrue(out.contains("X-UNKNOWN-ALARM-PROP:keep-me\r\n"))
        assertEquals(blocks(input, "VTIMEZONE"), blocks(out, "VTIMEZONE"))
        assertEquals(blocks(input, "VEVENT")[1], blocks(out, "VEVENT")[1])
        assertEquals(
            skeleton(input, (displayAlarmA + displayAlarmB).toSet()),
            skeleton(out, (displayAlarmA + displayAlarmB).toSet()),
        )
        assertTrue(out.contains("SUMMARY:$RENAMED\r\n"))
        assertEquals(1, editor.parse(out, shanghai).mainEvent(hexUid)!!.alarms.size)
    }

    // ----------------------------------------------------------------------------------------- 场景 2

    @Test
    fun `编辑并换日历到只读目标时单事务整笔回滚`() {
        val work = seedCalendar("work", "/user/work/", "工作", onServer = false)
        val readonly = seedCalendar("readonly", "/user/readonly/", "只读", onServer = false, writable = false)
        assertTrue(readonly.isReadonly)
        assertFalse(work.isReadonly)
        val input = workResource()
        val href = "/user/work/$hexUid.ics"
        val row = events.upsertFromRemote(work.id, hexUid, href, "e1", input, shanghai).event
        assertEquals(SyncStatus.CLEAN, row.syncStatus)

        val before = snapshot(row.id)
        assertEquals(listOf(listOf(ORIGINAL_SUMMARY, work.id, input, "CLEAN", href, "e1", row.updatedAtMs.toString())), before.eventRow)
        assertEquals(emptyList<List<Any?>>(), before.outboxRows)

        val draft = draftOf(row, editor, shanghai, preserveOriginalAlarms = true).copy(summary = RENAMED)
        val error = assertThrows(IllegalStateException::class.java) { events.update(row.id, draft, readonly.id) }
        assertEquals("日历为只读", error.message)

        assertEquals(before, snapshot(row.id))
        val after = events.get(row.id)!!
        assertEquals(listOf(row.summary, row.calendarId, row.icalendarData, row.syncStatus, row.remoteHref, row.etag),
            listOf(after.summary, after.calendarId, after.icalendarData, after.syncStatus, after.remoteHref, after.etag))
        assertTrue(outbox.listAll().isEmpty())

        // 事务未被污染：同一事件随后做合法编辑仍然成功
        val ok = events.update(row.id, draft.copy(summary = "合法改动"))
        assertEquals("合法改动", ok.summary)
        assertEquals(work.id, ok.calendarId)
        assertEquals(SyncStatus.MODIFIED_LOCAL, ok.syncStatus)
        assertEquals(OutboxOpKind.UPDATE, outbox.get(row.id)!!.opKind)
    }

    // ----------------------------------------------------------------------------------------- 场景 3

    @Test
    fun `纯 LF 与 CRLF 字节流解析出相同 UID EventIndex 与 ParsedCalendar，外科编辑后统一输出 CRLF 且中文折行不切字符`() {
        val lf = workResource(sep = "\n")
        val crlf = workResource(sep = "\r\n")
        assertFalse(lf.contains('\r'))
        assertFalse(crlf.replace("\r\n", "").contains('\n'))
        assertEquals(lf.replace("\n", "\r\n"), crlf)

        val parsedLf = editor.parse(lf, shanghai)
        val parsedCrlf = editor.parse(crlf, shanghai)
        assertEquals(parsedCrlf, parsedLf)
        assertEquals(2, parsedLf.vtimezones.size)
        assertEquals(hexUid, parsedLf.mainEvent()!!.uid)
        assertEquals(3, parsedLf.mainEvent()!!.alarms.size)
        assertEquals(foldedDescription.joinToString("\r\n").replace("\r\n ", "").removePrefix("DESCRIPTION;LANGUAGE=zh-CN:"),
            IcsText.unescape(parsedLf.mainEvent()!!.description!!))
        assertEquals(editor.index(crlf, hexUid, shanghai), editor.index(lf, hexUid, shanghai))
        assertEquals(ORIGINAL_SUMMARY, editor.index(lf, hexUid, shanghai).summary)
        assertEquals(instant("2026-04-10T01:00:00Z").toEpochMilli(), editor.index(lf, hexUid, shanghai).startEpochMs)

        // 从 LF 输入做外科编辑：输出只含 CRLF，新增 / 修改行每物理行 ≤ 75 UTF-8 字节且不切断多字节字符
        val longSummary = "合成周会标题加长版本用于验证七十五字节折行不会在多字节字符中间断开的保真行为"
        val draft = draftOf(rowOf(lf), editor, shanghai, preserveOriginalAlarms = true).copy(summary = longSummary)
        val out = editor.update(lf, hexUid, draft, instant("2026-04-02T00:00:00Z"), shanghai)
        assertTrue(out.endsWith("\r\n"))
        assertFalse(out.replace("\r\n", "").contains('\r'))
        assertFalse(out.replace("\r\n", "").contains('\n'))
        for (line in physicalLines(out)) {
            val bytes = line.toByteArray(UTF_8)
            assertTrue("physical line exceeds 75 bytes: $line", bytes.size <= IcsDocument.LINE_BYTES_LIMIT)
            assertEquals("multi-byte character was split: $line", line, String(bytes, UTF_8))
        }
        val unfolded = out.replace("\r\n ", "")
        assertTrue(unfolded.contains("SUMMARY:$longSummary\r\n"))
        val summaryPhysical = physicalLines(out).let { lines -> lines.subList(lines.indexOfFirst { it.startsWith("SUMMARY:") },
            lines.indexOfFirst { it.startsWith("SUMMARY:") } + foldPhysical("SUMMARY:", longSummary).size) }
        assertEquals(foldPhysical("SUMMARY:", longSummary), summaryPhysical)
        assertTrue(summaryPhysical.size >= 2)

        // 未修改的长 HEX UID 与折叠中文描述沿用原物理折行；VALARM / VTIMEZONE / 旁侧 VEVENT 原样
        assertTrue(out.contains(uidPhysical.joinToString("\r\n") + "\r\n"))
        assertTrue(out.contains(foldedDescription.joinToString("\r\n") + "\r\n"))
        assertEquals(blocks(lf.replace("\n", "\r\n"), "VALARM"), blocks(out, "VALARM"))
        assertEquals(blocks(lf.replace("\n", "\r\n"), "VTIMEZONE"), blocks(out, "VTIMEZONE"))
        assertEquals(blocks(lf.replace("\n", "\r\n"), "VEVENT")[1], blocks(out, "VEVENT")[1])
        assertEquals(skeleton(crlf), skeleton(out))

        // 幂等 addExdate：已存在时返回与输入逐字节一致
        val recurring = singleEventResource(
            "recur-0001", "DTSTART;TZID=Asia/Shanghai:20260602T090000", "DTEND;TZID=Asia/Shanghai:20260602T100000", "RRULE:FREQ=DAILY;COUNT=5",
        )
        val once = editor.addExdate(recurring, "recur-0001", instant("2026-06-03T01:00:00Z"), shanghai)
        assertTrue(once.contains("EXDATE;TZID=Asia/Shanghai:20260603T090000\r\n"))
        assertEquals(once, editor.addExdate(once, "recur-0001", instant("2026-06-03T01:00:00Z"), shanghai))
        val twice = editor.addExdate(once, "recur-0001", instant("2026-06-04T01:00:00Z"), shanghai)
        assertTrue(twice.contains("EXDATE;TZID=Asia/Shanghai:20260603T090000,20260604T090000\r\n"))
        assertEquals(twice, editor.addExdate(twice, "recur-0001", instant("2026-06-04T01:00:00Z"), shanghai))
        assertEquals(twice, editor.addExdate(twice, "recur-0001", instant("2026-06-03T01:00:00Z"), shanghai))
        assertEquals(1, Regex("EXDATE").findAll(twice).count())
    }

    private fun rowOf(ics: String): Event = Event(
        id = "row-of", calendarId = "work", uid = hexUid, remoteHref = null, etag = null, icalendarData = ics, summary = ORIGINAL_SUMMARY,
        description = null, location = null, isAllDay = false, startEpochMs = 0L, endEpochMs = 0L, allDayStartDate = null,
        allDayEndDateExcl = null, timezoneId = null, isFloating = false, rrule = null, recurrenceId = null, reminderMinutes = null,
        syncStatus = SyncStatus.CLEAN, conflictRemoteIcs = null, conflictRemoteEtag = null, conflictRemoteDeleted = false,
        lastError = null, deletedAtMs = null, createdAtMs = 0L, updatedAtMs = 0L,
    )

    // ----------------------------------------------------------------------------------------- 场景 4

    @Test
    fun `Windows China Standard Time 与 Asia Shanghai 同一瞬间，floating 墙钟与 FloatingWall 原槽稳定，UTC 瞬间不变而墙钟随设备时区变化`() {
        val cal = seedCalendar("probe", "/user/probe/", "时区探针", onServer = false)
        val probe = mapOf(
            "probe-cst" to singleEventResource(
                "probe-cst", "DTSTART;TZID=China Standard Time:20260610T090000", "DTEND;TZID=China Standard Time:20260610T100000", *displayAlarm,
            ),
            "probe-sh" to singleEventResource(
                "probe-sh", "DTSTART;TZID=Asia/Shanghai:20260610T090000", "DTEND;TZID=Asia/Shanghai:20260610T100000", *displayAlarm,
            ),
            "probe-float" to singleEventResource("probe-float", "DTSTART:20260610T090000", "DTEND:20260610T100000", "RRULE:FREQ=DAILY;COUNT=3", *displayAlarm),
            "probe-utc" to singleEventResource("probe-utc", "DTSTART:20260610T010000Z", "DTEND:20260610T020000Z", *displayAlarm),
        )
        val rows = probe.map { (uid, ics) ->
            events.upsertFromRemote(cal.id, uid, "/user/probe/$uid.ics", "e-$uid", ics, shanghai).event
        }
        assertEquals(probe.keys.toList(), rows.map { it.uid })

        val dates = DateRange(LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30))
        val floatingTokens = mutableMapOf<ZoneId, List<String>>()
        val utcTriggerWallClock = mutableMapOf<ZoneId, LocalDateTime>()
        val utcDays = mutableMapOf<ZoneId, List<LocalDate>>()
        val floatingEpochMs = mutableMapOf<ZoneId, Long>()
        for (device in listOf(shanghai, newYork)) {
            // parse → index：Windows 名与 IANA 名解析为同一 IANA 时区、同一瞬间；floating 无时区；UTC 瞬间绝对
            val idxCst = editor.index(probe.getValue("probe-cst"), "probe-cst", device)
            val idxSh = editor.index(probe.getValue("probe-sh"), "probe-sh", device)
            val idxFloat = editor.index(probe.getValue("probe-float"), "probe-float", device)
            val idxUtc = editor.index(probe.getValue("probe-utc"), "probe-utc", device)
            assertEquals(instant("2026-06-10T01:00:00Z").toEpochMilli(), idxCst.startEpochMs)
            assertEquals(idxCst.startEpochMs, idxSh.startEpochMs)
            assertEquals(idxCst.endEpochMs, idxSh.endEpochMs)
            assertEquals(idxCst.endEpochMs, instant("2026-06-10T02:00:00Z").toEpochMilli())
            assertEquals("Asia/Shanghai", idxCst.timezoneId)
            assertEquals(idxCst.timezoneId, idxSh.timezoneId)
            assertFalse(idxCst.isFloating)
            assertFalse(idxUtc.isFloating)
            assertTrue(idxFloat.isFloating)
            assertNull(idxFloat.timezoneId)
            assertNull(idxUtc.timezoneId)
            assertEquals("FREQ=DAILY;COUNT=3", idxFloat.rrule)
            assertEquals(instant("2026-06-10T01:00:00Z").toEpochMilli(), idxUtc.startEpochMs)
            // floating 的索引毫秒按设备时区解释：墙钟始终是 09:00
            floatingEpochMs[device] = idxFloat.startEpochMs
            assertEquals(LocalTime.of(9, 0), Instant.ofEpochMilli(idxFloat.startEpochMs).atZone(device).toLocalTime())

            // SeriesAssembler → DefaultSeriesExpander
            val window = QueryWindow.forDates(dates, device)
            val series = seriesOf(rows, device)
            assertEquals(4, series.size)
            val occurrences = series.flatMap { expander.expand(it, window, budget).items }
            val byUid = occurrences.groupBy { it.id.seriesKey.uid }
            assertEquals(probe.keys, byUid.keys)
            assertEquals(InstantRange(instant("2026-06-10T01:00:00Z"), instant("2026-06-10T02:00:00Z")), byUid.getValue("probe-cst").single().span)
            assertEquals(byUid.getValue("probe-cst").single().span, byUid.getValue("probe-sh").single().span)
            assertEquals(InstantRange(instant("2026-06-10T01:00:00Z"), instant("2026-06-10T02:00:00Z")), byUid.getValue("probe-utc").single().span)
            val floating = byUid.getValue("probe-float").sortedBy { (it.span as InstantRange).start }
            assertEquals(3, floating.size)
            assertEquals(3, floating.map { it.span }.distinct().size)
            floatingTokens[device] = floating.map { DefaultOccurrenceIdCodec.encode(it.id) }.sorted()
            assertEquals(3, floatingTokens[device]!!.distinct().size)
            for (occurrence in floating) {
                val slot = (occurrence.id as OccurrenceId.Recurring).originalSlot
                assertTrue("$slot", slot is RecurrenceSlot.FloatingWall)
                val span = occurrence.span as InstantRange
                assertEquals((slot as RecurrenceSlot.FloatingWall).wall, span.start.atZone(device).toLocalDateTime())
                assertEquals(Duration.ofHours(1), Duration.between(span.start, span.endExcl))
            }
            assertEquals(listOf("2026-06-10T09:00", "2026-06-11T09:00", "2026-06-12T09:00"),
                floating.map { ((it.id as OccurrenceId.Recurring).originalSlot as RecurrenceSlot.FloatingWall).wall.toString() })

            // ReminderPlanner：UTC 事件提醒的绝对瞬间不变，墙钟随设备时区变化；floating 提醒始终 08:45
            val utc = byUid.getValue("probe-utc").single()
            val trigger = ReminderPlanner.triggerAt(utc, utc.effective.alarms.single(), device)!!
            assertEquals(instant("2026-06-10T00:45:00Z"), trigger)
            utcTriggerWallClock[device] = trigger.atZone(device).toLocalDateTime()
            for (occurrence in floating) {
                val floatingTrigger = ReminderPlanner.triggerAt(occurrence, occurrence.effective.alarms.single(), device)!!
                assertEquals(LocalTime.of(8, 45), floatingTrigger.atZone(device).toLocalTime())
            }

            // CalendarProjection：显示日期按设备时区换算；floating 固定落在 10/11/12 日
            val read = AgendaRead(mapOf(cal.id to cal), ExpansionResult(occurrences, Completeness.Complete))
            val days = CalendarProjection.dayEntries(read, dates, device).groupBy { it.occurrence.id.seriesKey.uid }
                .mapValues { (_, entries) -> entries.map { it.day }.sorted() }
            assertEquals(days.getValue("probe-cst"), days.getValue("probe-sh"))
            assertEquals(listOf(LocalDate.of(2026, 6, 10), LocalDate.of(2026, 6, 11), LocalDate.of(2026, 6, 12)), days.getValue("probe-float"))
            assertEquals(floating.map { it.id }.toSet(), CalendarProjection.dayEntries(read, dates, device)
                .filter { it.occurrence.id.seriesKey.uid == "probe-float" }.map { it.occurrence.id }.toSet())
            utcDays[device] = days.getValue("probe-utc")
        }
        // 两地对比
        assertNotEquals(floatingEpochMs[shanghai], floatingEpochMs[newYork])
        assertEquals(instant("2026-06-10T01:00:00Z").toEpochMilli(), floatingEpochMs[shanghai])
        assertEquals(instant("2026-06-10T13:00:00Z").toEpochMilli(), floatingEpochMs[newYork])
        assertEquals(floatingTokens[shanghai], floatingTokens[newYork])
        assertEquals(LocalDateTime.parse("2026-06-10T08:45"), utcTriggerWallClock[shanghai])
        assertEquals(LocalDateTime.parse("2026-06-09T20:45"), utcTriggerWallClock[newYork])
        assertEquals(listOf(LocalDate.of(2026, 6, 10)), utcDays[shanghai])
        assertEquals(listOf(LocalDate.of(2026, 6, 9)), utcDays[newYork])
    }

    private val displayAlarm = arrayOf("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "END:VALARM")

    // ----------------------------------------------------------------------------------------- 场景 5

    @Test
    fun `多日全天双提醒只覆盖两个日期且落在前一日，同为 -PT15M 的双闹钟拥有不同身份并在日历隐藏后清零`() {
        val cal = seedCalendar("work2", "/user/work2/", "全天与双闹钟", onServer = false)
        events.upsertFromRemote(
            cal.id, "allday-0001", "/user/work2/allday-0001.ics", "e1",
            singleEventResource(
                "allday-0001", "DTSTART;VALUE=DATE:20260501", "DTEND;VALUE=DATE:20260503",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15H", "END:VALARM",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT12H", "END:VALARM",
            ),
            shanghai,
        )
        events.upsertFromRemote(
            cal.id, "twin-0001", "/user/work2/twin-0001.ics", "e2",
            singleEventResource(
                "twin-0001", "DTSTART;TZID=Asia/Shanghai:20260506T140000", "DTEND;TZID=Asia/Shanghai:20260506T150000",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "UID:tw-a", "END:VALARM",
                "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "UID:tw-b", "END:VALARM",
            ),
            shanghai,
        )
        val repo = DefaultSeriesRepository(db)
        val dates = DateRange(LocalDate.of(2026, 4, 25), LocalDate.of(2026, 5, 10))
        val window = QueryWindow.forDates(dates, shanghai)
        val now = instant("2026-04-29T00:00:00Z")
        val read = repo.query(window, shanghai, snapshotBudget)
        assertTrue(read.occurrences.complete)
        assertEquals(2, read.occurrences.items.size)

        // 全天：[05-01, 05-03) 只覆盖 05-01、05-02；提醒落在前一日
        val allDay = read.occurrences.items.single { it.id.seriesKey.uid == "allday-0001" }
        assertEquals(DateRange(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 3)), allDay.span)
        assertEquals(DateRange(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 3)), CalendarProjection.coveredDays(allDay.span, shanghai))
        val allDayDays = CalendarProjection.dayEntries(read, dates, shanghai).filter { it.occurrence.id.seriesKey.uid == "allday-0001" }.map { it.day }
        assertEquals(listOf(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 2)), allDayDays)
        assertFalse(allDayDays.contains(LocalDate.of(2026, 5, 3)))
        assertEquals(listOf(AlarmSpec.Relative(Duration.ofHours(-15)), AlarmSpec.Relative(Duration.ofHours(-12))), allDay.effective.alarms.map { it.trigger })
        val trigger15h = ReminderPlanner.triggerAt(allDay, allDay.effective.alarms[0], shanghai)!!
        val trigger12h = ReminderPlanner.triggerAt(allDay, allDay.effective.alarms[1], shanghai)!!
        assertEquals(LocalDateTime.parse("2026-04-30T09:00"), trigger15h.atZone(shanghai).toLocalDateTime())
        assertEquals(LocalDateTime.parse("2026-04-30T12:00"), trigger12h.atZone(shanghai).toLocalDateTime())

        // 双同刻 -PT15M：两个不同 index 的 AlarmId 与不同的 FiredKey 键
        val twin = read.occurrences.items.single { it.id.seriesKey.uid == "twin-0001" }
        assertEquals(listOf(0, 1), twin.effective.alarms.map { it.index })
        assertEquals(twin.effective.alarms[0].trigger, twin.effective.alarms[1].trigger)
        assertEquals(AlarmSpec.Relative(Duration.ofMinutes(-15)), twin.effective.alarms[0].trigger)
        val planned = ReminderPlanner.plan(now, shanghai, read).filter { it.occurrence.id.seriesKey.uid == "twin-0001" }
        assertEquals(2, planned.size)
        assertEquals(setOf(0, 1), planned.map { it.id.index }.toSet())
        assertEquals(listOf(instant("2026-05-06T05:45:00Z"), instant("2026-05-06T05:45:00Z")), planned.map { it.triggerAt })
        assertEquals(2, planned.map { AlarmIdCodec.encode(it.id) }.toSet().size)
        val firedKeys = planned.map { FiredKeyCodec.encode(it.id, it.triggerAt) }
        assertEquals(2, firedKeys.toSet().size)
        assertEquals(firedKeys, planned.map { FiredKeyCodec.encode(it.id, it.triggerAt) })
        assertEquals(planned.map { it.id }.toSet(), firedKeys.mapNotNull { FiredKeyCodec.decode(it)?.first }.toSet())
        assertEquals(planned.map { it.triggerAt }.toSet(), firedKeys.mapNotNull { FiredKeyCodec.decode(it)?.second }.toSet())
        assertEquals(4, ReminderPlanner.plan(now, shanghai, read).size)
        assertEquals(
            setOf(AlarmId(twin.id, 0, twin.effective.alarms[0].trigger), AlarmId(twin.id, 1, twin.effective.alarms[1].trigger)),
            planned.map { it.id }.toSet(),
        )
        assertNotEquals(AlarmIdCodec.encode(AlarmId(twin.id, 0, twin.effective.alarms[0].trigger)), AlarmIdCodec.encode(AlarmId(twin.id, 1, twin.effective.alarms[1].trigger)))

        // 隐藏日历：同一批实例在计划器层被可见性过滤清零
        calendars.updateLocalFlags(cal.id, isVisible = false, isLocalReadonly = false, localColor = null)
        assertFalse(calendars.get(cal.id)!!.isVisible)
        val hiddenRead = repo.query(window, shanghai, snapshotBudget)
        assertTrue(hiddenRead.occurrences.items.isEmpty())
        assertTrue(ReminderPlanner.plan(now, shanghai, hiddenRead).isEmpty())
        val sameOccurrencesHiddenCalendar = AgendaRead(
            mapOf(cal.id to cal.copy(isVisible = false)), read.occurrences, read.firedAtMs, read.verifiedLegacyFired,
        )
        assertTrue(ReminderPlanner.plan(now, shanghai, sameOccurrencesHiddenCalendar).isEmpty())
        val hiddenEntries = CalendarProjection.dayEntries(sameOccurrencesHiddenCalendar, dates, shanghai)
        assertTrue(hiddenEntries.isEmpty())
        assertTrue(agendaGroups(hiddenEntries).isEmpty())
        assertTrue(CalendarProjection.weekBlocks(hiddenEntries, LocalDate.of(2026, 4, 27), shanghai).isEmpty())

        // 恢复可见后提醒与条目全部回来
        calendars.updateLocalFlags(cal.id, isVisible = true, isLocalReadonly = false, localColor = null)
        val restored = repo.query(window, shanghai, snapshotBudget)
        assertEquals(2, restored.occurrences.items.size)
        assertEquals(4, ReminderPlanner.plan(now, shanghai, restored).size)
        assertEquals(3, CalendarProjection.dayEntries(restored, dates, shanghai).size)
    }

    // ----------------------------------------------------------------------------------------- 场景 6

    @Test
    fun `月重复 BYMONTHDAY=10 COUNT=25 首末次可定位、第 26 次 Absent、非预设规则保留原文`() {
        val cal = seedCalendar("work3", "/user/work3/", "月重复", onServer = false)
        val rrule = "FREQ=MONTHLY;COUNT=25;INTERVAL=1;BYMONTHDAY=10"
        val ics = singleEventResource(
            "monthly-0001", "DTSTART;TZID=Asia/Shanghai:20260110T090000", "DTEND;TZID=Asia/Shanghai:20260110T100000", "RRULE:$rrule",
        )
        val row = events.upsertFromRemote(cal.id, "monthly-0001", "/user/work3/monthly-0001.ics", "e1", ics, shanghai).event
        assertEquals(rrule, editor.index(ics, "monthly-0001", shanghai).rrule)
        assertNull(RecurrencePreset.fromRruleText(rrule))

        val draft = draftOf(row, editor, shanghai)
        assertEquals(RruleEdit.KeepOriginal, draft.recurrence)
        assertFalse(draft.preserveOriginalAlarms)

        val series = seriesOf(listOf(row), shanghai).single()
        assertTrue(series.recurring)
        fun nth(monthOffset: Int): OccurrenceId {
            val start = LocalDate.of(2026, 1, 10).plusMonths(monthOffset.toLong()).atTime(9, 0).atZone(shanghai).toInstant()
            return OccurrenceId.Recurring(series.key, RecurrenceSlot.ExactInstant(start))
        }
        assertTrue(expander.resolve(series, nth(0), budget) is ResolveResult.Found)
        assertTrue(expander.resolve(series, nth(24), budget) is ResolveResult.Found)
        assertEquals(ResolveResult.Absent, expander.resolve(series, nth(25), budget))
        assertEquals(ResolveResult.Absent, expander.resolve(series, nth(26), budget))
        val last = expander.resolve(series, nth(24), budget) as ResolveResult.Found
        assertEquals(instant("2028-01-10T01:00:00Z"), (last.occurrence.span as InstantRange).start)
        assertEquals(nth(24), last.occurrence.id)
        val first = expander.resolve(series, nth(0), budget) as ResolveResult.Found
        assertEquals(instant("2026-01-10T01:00:00Z"), (first.occurrence.span as InstantRange).start)

        val renamed = draft.copy(summary = "月度合成条目（改名）")
        assertEquals(RruleEdit.KeepOriginal, renamed.recurrence)
        val updated = events.update(row.id, renamed)
        assertEquals("月度合成条目（改名）", updated.summary)
        assertTrue(updated.icalendarData.contains("RRULE:FREQ=MONTHLY;COUNT=25;INTERVAL=1;BYMONTHDAY=10\r\n"))
        assertEquals(rrule, editor.index(updated.icalendarData, "monthly-0001", shanghai).rrule)
        assertEquals(1, Regex("RRULE").findAll(updated.icalendarData).count())

        val window = QueryWindow.forDates(DateRange(LocalDate.of(2026, 1, 1), LocalDate.of(2028, 3, 1)), shanghai)
        val after = seriesOf(listOf(updated), shanghai).single()
        assertEquals(25, expander.expand(after, window, budget).items.size)
    }

    // ----------------------------------------------------------------------------------------- 场景 7

    @Test
    fun `未同步的 A 到 B MOVE 再改标题编辑后推送只写 B 日历，源资源删除且服务端回读保留全部原 VALARM CDO 与折行 UID`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val input = workResource()
            fake.putResource("/user/work/", "$hexUid.ics", input)
            val oldEtag = fake.resource("/user/work/", "$hexUid.ics")!!.etag
            val pull = sync()
            assertEquals(pull.errors.toString(), emptyList<String>(), pull.errors)
            assertEquals(1, pull.pulledInserted)
            val row = events.listByCalendar(work.id).single()
            assertEquals(SyncStatus.CLEAN, row.syncStatus)
            assertEquals(oldEtag, row.etag)

            // 第一次：work → personal，尚未推送（行已切到 personal，但 remote_href 仍是 work 的旧路径，outbox 挂一条 MOVE）
            val moved = events.update(row.id, draftOf(row, editor, shanghai, preserveOriginalAlarms = true).copy(summary = FIRST_EDIT), personal.id)
            assertEquals(personal.id, moved.calendarId)
            assertEquals(FIRST_EDIT, moved.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
            assertEquals("/user/work/$hexUid.ics", moved.remoteHref)
            val first = outbox.get(row.id)!!
            assertEquals(OutboxOpKind.MOVE, first.opKind)
            assertEquals(personal.id, first.targetCalendarId)
            assertEquals(work.id, first.oldCalendarId)
            assertEquals("/user/work/$hexUid.ics", first.oldRemoteHref)
            assertEquals(oldEtag, first.oldEtag)
            assertEquals("/user/personal/$hexUid.ics", first.targetHref)

            // 第二次：基于已移动的行重新读取再改标题、日历仍是 personal —— 仍是一条指向 personal 的 MOVE，目标 href 不退回 work
            val reopened = events.get(row.id)!!
            assertEquals(personal.id, reopened.calendarId)
            val reopenedDraft = draftOf(reopened, editor, shanghai, preserveOriginalAlarms = true)
            assertTrue(reopenedDraft.preserveOriginalAlarms)
            assertEquals(3, editor.parse(reopened.icalendarData, shanghai).mainEvent(hexUid)!!.alarms.size)
            val reedited = events.update(reopened.id, draftOf(reopened, editor, shanghai, preserveOriginalAlarms = true).copy(summary = RENAMED), personal.id)
            assertEquals(personal.id, reedited.calendarId)
            assertEquals(RENAMED, reedited.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, reedited.syncStatus)
            assertEquals("/user/work/$hexUid.ics", reedited.remoteHref)
            assertEquals(listOf(row.id), db.query("SELECT id FROM events WHERE uid = ?", hexUid) { it.string(0) })
            val pending = outbox.listAll().single()
            assertEquals(row.id, pending.eventId)
            assertEquals(OutboxOpKind.MOVE, pending.opKind)
            assertEquals(personal.id, pending.targetCalendarId)
            assertEquals(work.id, pending.oldCalendarId)
            assertEquals("/user/work/$hexUid.ics", pending.oldRemoteHref)
            assertEquals(oldEtag, pending.oldEtag)
            assertEquals("/user/personal/$hexUid.ics", pending.targetHref)
            assertEquals(first.targetHref, pending.targetHref)
            assertEquals(1, fake.resourceCount("/user/work/"))
            assertEquals(0, fake.resourceCount("/user/personal/"))

            // 推送：PUT 只打 personal、DELETE 只打 work；推送前的拉取不得把未同步 MOVE 冲刷回 work
            fake.clearLog()
            val push = sync()
            assertEquals(push.errors.toString(), emptyList<String>(), push.errors)
            assertEquals(1, push.pushed)
            val puts = fake.requests("PUT")
            assertEquals(listOf("/user/personal/$hexUid.ics"), puts.map { it.path })
            assertTrue(fake.requests("PUT").none { it.path?.startsWith("/user/work/") == true })
            assertEquals(listOf("/user/work/$hexUid.ics"), fake.requests("DELETE").map { it.path })
            val putBody = puts.single().body.clone().readUtf8()
            val server = fake.resource("/user/personal/", "$hexUid.ics")!!.ics
            assertEquals(putBody, server)
            assertNull(fake.resource("/user/work/", "$hexUid.ics"))
            assertEquals(1, fake.resourceCount("/user/personal/"))
            assertEquals(0, fake.resourceCount("/user/work/"))
            val after = events.get(row.id)!!
            assertEquals(SyncStatus.CLEAN, after.syncStatus)
            assertEquals(personal.id, after.calendarId)
            assertEquals("/user/personal/$hexUid.ics", after.remoteHref)
            assertEquals(fake.resource("/user/personal/", "$hexUid.ics")!!.etag, after.etag)
            assertEquals(server, after.icalendarData)
            assertEquals(RENAMED, after.summary)
            assertTrue(outbox.listAll().isEmpty())
            assertEquals(listOf(row.id), events.listByCalendar(personal.id).map { it.id })
            assertTrue(events.listByCalendar(work.id).isEmpty())

            // 服务端回读：最终标题 + 修订号（中间标题不出现）；全部 VALARM / CDO / 未知属性 / 双 VTIMEZONE / 旁侧 VEVENT / 折行 UID 逐字节不变
            assertTrue(server.contains("SUMMARY:$RENAMED\r\n"))
            assertFalse(server.contains("SUMMARY:$FIRST_EDIT\r\n"))
            assertTrue(server.contains("SEQUENCE:2\r\n"))
            assertEquals(blocks(input, "VALARM"), blocks(server, "VALARM"))
            assertEquals(3, blocks(server, "VALARM").size)
            assertEquals(displayAlarmA.joinToString("\r\n") + "\r\n", blocks(server, "VALARM")[0])
            assertEquals(displayAlarmB.joinToString("\r\n") + "\r\n", blocks(server, "VALARM")[1])
            assertEquals(audioAlarm.joinToString("\r\n") + "\r\n", blocks(server, "VALARM")[2])
            assertEquals(blocks(input, "VTIMEZONE"), blocks(server, "VTIMEZONE"))
            assertEquals(2, blocks(server, "VEVENT").size)
            assertEquals(sideEvent.joinToString("\r\n") + "\r\n", blocks(server, "VEVENT")[1])
            for (prop in cdoProps) assertEquals(prop, Regex(Regex.escape(prop) + "\r\n").findAll(server).single().value.trimEnd('\r', '\n'))
            assertEquals(1, Regex(Regex.escape(unknownProp) + "\r\n").findAll(server).count())
            assertEquals(skeleton(input), skeleton(server))
            val lines = physicalLines(server)
            val uidAt = lines.indexOf(uidPhysical[0])
            assertTrue(uidAt >= 0)
            assertEquals(uidPhysical, lines.subList(uidAt, uidAt + 2))
            val main = editor.parse(server, shanghai).mainEvent(hexUid)!!
            assertEquals(RENAMED, main.summary)
            assertEquals(3, main.alarms.size)
            assertEquals(2, main.displayAlarms.size)

            // 第三次：MOVE 已推送后的普通编辑 → UPDATE，PUT 仍只打 personal，不再触碰 work
            val clean = events.get(row.id)!!
            events.update(clean.id, draftOf(clean, editor, shanghai, preserveOriginalAlarms = true).copy(summary = THIRD_EDIT), personal.id)
            assertEquals(OutboxOpKind.UPDATE, outbox.get(row.id)!!.opKind)
            fake.clearLog()
            val update = sync()
            assertEquals(update.errors.toString(), emptyList<String>(), update.errors)
            assertEquals(1, update.pushed)
            assertEquals(listOf("/user/personal/$hexUid.ics"), fake.requests("PUT").map { it.path })
            assertTrue(fake.requests("DELETE").isEmpty())
            val finalServer = fake.resource("/user/personal/", "$hexUid.ics")!!.ics
            assertEquals(THIRD_EDIT, editor.parse(finalServer, shanghai).mainEvent(hexUid)!!.summary)
            assertEquals(blocks(input, "VALARM"), blocks(finalServer, "VALARM"))
            assertEquals(skeleton(server), skeleton(finalServer))
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    // ----------------------------------------------------------------------------------------- 场景 8

    /** 重复主事件（独立资源 `<uid>.ics`）：FREQ=DAILY;COUNT=5，自 2026-04-06 09:00 起。 */
    private fun recurringMasterResource(): String = singleEventResource(
        "recur-8001", "DTSTART;TZID=Asia/Shanghai:20260406T090000", "DTEND;TZID=Asia/Shanghai:20260406T100000", "RRULE:FREQ=DAILY;COUNT=5",
    )

    /** 分离 `RECURRENCE-ID` 例外（独立资源 `<uid>-ex1.ics`）：第 3 次（04-08）改到 15:00–15:30。 */
    private fun detachedExceptionResource(): String = singleEventResource(
        "recur-8001", "RECURRENCE-ID;TZID=Asia/Shanghai:20260408T090000",
        "DTSTART;TZID=Asia/Shanghai:20260408T150000", "DTEND;TZID=Asia/Shanghai:20260408T153000",
    )

    private val recurrenceStarts =
        listOf("2026-04-06T01:00:00Z", "2026-04-07T01:00:00Z", "2026-04-08T07:00:00Z", "2026-04-09T01:00:00Z", "2026-04-10T01:00:00Z")

    @Test
    fun `重复主事件与分离 RECURRENCE-ID 例外跨日历移动在同一事务中共迁，源日历不留孤儿且推送后两端一致`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val masterHref = "/user/work/recur-8001.ics"
            val exceptionHref = "/user/work/recur-8001-ex1.ics"
            fake.putResource("/user/work/", "recur-8001.ics", recurringMasterResource())
            fake.putResource("/user/work/", "recur-8001-ex1.ics", detachedExceptionResource())
            val pull = sync()
            assertEquals(pull.errors.toString(), emptyList<String>(), pull.errors)
            assertEquals(2, pull.pulledInserted)
            val master = events.listByCalendar(work.id).single { it.remoteHref == masterHref }
            val exception = events.listByCalendar(work.id).single { it.remoteHref == exceptionHref }
            assertTrue(master.isRecurringMaster)
            assertFalse(master.isDetachedException)
            assertNull(master.recurrenceId)
            assertTrue(exception.isDetachedException)
            assertEquals("20260408T090000", exception.recurrenceId)
            assertEquals(SyncStatus.CLEAN, master.syncStatus)
            assertEquals(SyncStatus.CLEAN, exception.syncStatus)
            val masterEtag = master.etag
            val exceptionEtag = exception.etag

            val seriesRepo = DefaultSeriesRepository(db)
            val window = QueryWindow.forDates(DateRange(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30)), shanghai)
            fun occurrenceStarts(calendarId: String): List<String> = seriesRepo.query(window, shanghai, snapshotBudget).occurrences.items
                .filter { it.id.seriesKey.calendarId == calendarId }
                .sortedBy { (it.span as InstantRange).start }
                .map { (it.span as InstantRange).start.toString() }
            // 移动前：work 下展开 5 次，例外的 15:00 覆盖第 3 次的原槽位（09:00 不再出现）
            assertEquals(recurrenceStarts, occurrenceStarts(work.id))
            assertTrue(occurrenceStarts(personal.id).isEmpty())
            assertEquals(5, seriesRepo.query(window, shanghai, snapshotBudget).occurrences.items.size)

            // 例外行处于 CONFLICT 时：整个换日历事务被拒绝，主行 / 例外行 / outbox 完全不变
            db.transaction { it.exec("UPDATE events SET sync_status = ? WHERE id = ?", SyncStatus.CONFLICT.storageKey, exception.id) }
            assertEquals(SyncStatus.CONFLICT, events.get(exception.id)!!.syncStatus)
            val beforeConflict = listOf(master.id, exception.id).map { snapshot(it) }
            assertTrue(outbox.listAll().isEmpty())
            val draft = draftOf(events.get(master.id)!!, editor, shanghai, preserveOriginalAlarms = true).copy(summary = RENAMED)
            val error = assertThrows(IllegalStateException::class.java) { events.update(master.id, draft, personal.id) }
            assertEquals("事件存在未解决的冲突，不能更换日历", error.message)
            assertEquals(beforeConflict, listOf(master.id, exception.id).map { snapshot(it) })
            assertTrue(outbox.listAll().isEmpty())
            db.transaction { it.exec("UPDATE events SET sync_status = ? WHERE id = ?", SyncStatus.CLEAN.storageKey, exception.id) }

            // 正常移动：主行 + 例外行在同一事务内共迁到 personal；例外 ical 原文不变，只换日历并入队各自的 MOVE
            val moved = events.update(master.id, draft, personal.id)
            assertEquals(RENAMED, moved.summary)
            assertEquals(personal.id, moved.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
            assertEquals(masterHref, moved.remoteHref)
            val movedException = events.get(exception.id)!!
            assertEquals(personal.id, movedException.calendarId)
            assertEquals(exception.uid, movedException.uid)
            assertEquals(exception.icalendarData, movedException.icalendarData)
            assertEquals(exceptionHref, movedException.remoteHref)
            assertEquals(exceptionEtag, movedException.etag)
            assertTrue(movedException.isDetachedException)
            assertEquals("20260408T090000", movedException.recurrenceId)
            assertTrue(events.listByCalendar(work.id).isEmpty())
            assertEquals(setOf(master.id, exception.id), events.listByCalendar(personal.id).map { it.id }.toSet())
            // 两条 MOVE：目标 href 不撞名（主行 <uid>.ics，例外沿用独立文件名 <uid>-ex1.ics），old_* 各取自例外行自身
            assertEquals(2, outbox.listAll().size)
            val masterOp = outbox.get(master.id)!!
            val exceptionOp = outbox.get(exception.id)!!
            for (op in listOf(masterOp, exceptionOp)) {
                assertEquals(OutboxOpKind.MOVE, op.opKind)
                assertEquals(personal.id, op.targetCalendarId)
                assertEquals(work.id, op.oldCalendarId)
                assertFalse(op.isMoveCleanupOnly)
            }
            assertEquals(masterHref, masterOp.oldRemoteHref)
            assertEquals(masterEtag, masterOp.oldEtag)
            assertEquals("/user/personal/recur-8001.ics", masterOp.targetHref)
            assertEquals(exceptionHref, exceptionOp.oldRemoteHref)
            assertEquals(exceptionEtag, exceptionOp.oldEtag)
            assertEquals("/user/personal/recur-8001-ex1.ics", exceptionOp.targetHref)
            // 源日历不留孤儿：work 下再无任何实例，personal 展开 5 次且例外的 15:00 仍覆盖第 3 次原槽位（不重出 09:00）
            assertTrue(occurrenceStarts(work.id).isEmpty())
            assertEquals(recurrenceStarts, occurrenceStarts(personal.id))
            assertEquals(5, seriesRepo.query(window, shanghai, snapshotBudget).occurrences.items.size)

            // 推送：两条 MOVE 各自 PUT 到 personal + DELETE 源资源；绝不对 /user/work/ 发 PUT
            fake.clearLog()
            val push = sync()
            assertEquals(push.errors.toString(), emptyList<String>(), push.errors)
            assertEquals(2, push.pushed)
            assertEquals(
                listOf("/user/personal/recur-8001-ex1.ics", "/user/personal/recur-8001.ics"),
                fake.requests("PUT").map { it.path.orEmpty() }.sorted(),
            )
            assertTrue(fake.requests("PUT").none { it.path?.startsWith("/user/work/") == true })
            assertEquals(
                listOf("/user/work/recur-8001-ex1.ics", "/user/work/recur-8001.ics"),
                fake.requests("DELETE").map { it.path.orEmpty() }.sorted(),
            )
            assertEquals(0, fake.resourceCount("/user/work/"))
            assertEquals(2, fake.resourceCount("/user/personal/"))
            assertNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
            val serverMaster = fake.resource("/user/personal/", "recur-8001.ics")!!
            val serverException = fake.resource("/user/personal/", "recur-8001-ex1.ics")!!
            assertTrue(serverMaster.ics.contains("SUMMARY:$RENAMED\r\n"))
            assertTrue(serverMaster.ics.contains("RRULE:FREQ=DAILY;COUNT=5\r\n"))
            // 例外资源的正文随 MOVE 原样上传（只换日历，不重写 ical）；RECURRENCE-ID 仍指回主系列第 3 次原槽位
            assertEquals(exception.icalendarData.replace("\r\n", "\n"), serverException.ics.replace("\r\n", "\n"))
            assertEquals(editor.parse(exception.icalendarData, shanghai).mainEvent("recur-8001")!!.recurrenceId, editor.parse(serverException.ics, shanghai).mainEvent("recur-8001")!!.recurrenceId)
            // 本地：两行都在 personal、已清空 outbox、href / etag 指向 personal，ical 与服务端逐字节一致
            assertTrue(outbox.listAll().isEmpty())
            assertTrue(events.listByCalendar(work.id).isEmpty())
            val afterMaster = events.get(master.id)!!
            val afterException = events.get(exception.id)!!
            for ((row, server) in listOf(afterMaster to serverMaster, afterException to serverException)) {
                assertEquals(personal.id, row.calendarId)
                assertEquals(SyncStatus.CLEAN, row.syncStatus)
                assertEquals(server.ics, row.icalendarData)
                assertEquals(server.etag, row.etag)
            }
            assertEquals("/user/personal/recur-8001.ics", afterMaster.remoteHref)
            assertEquals("/user/personal/recur-8001-ex1.ics", afterException.remoteHref)
            assertTrue(afterMaster.isRecurringMaster)
            assertTrue(afterException.isDetachedException)
            assertEquals(RENAMED, afterMaster.summary)
            // 推送后展开不变：personal 5 次（含例外），work 为空
            assertTrue(occurrenceStarts(work.id).isEmpty())
            assertEquals(recurrenceStarts, occurrenceStarts(personal.id))
            assertEquals(5, seriesRepo.query(window, shanghai, snapshotBudget).occurrences.items.size)
        }
    }

    // ------------------------------------------------------------------------- 场景 8a / 8b：部分失败与重试

    private val masterSourceHref = "/user/work/recur-8001.ics"
    private val exceptionSourceHref = "/user/work/recur-8001-ex1.ics"
    private val masterTargetHref = "/user/personal/recur-8001.ics"
    private val exceptionTargetHref = "/user/personal/recur-8001-ex1.ics"

    /** 已完成首轮拉取的「重复主事件 + 分离 RECURRENCE-ID 例外」夹具：两行都在 work 且为 CLEAN。 */
    private class RecurringPairFixture(val work: Calendar, val personal: Calendar, val master: Event, val exception: Event)

    private suspend fun seedRecurringPairInWork(): RecurringPairFixture {
        val work = seedCalendar("work", "/user/work/", "工作")
        val personal = seedCalendar("personal", "/user/personal/", "个人")
        fake.putResource("/user/work/", "recur-8001.ics", recurringMasterResource())
        fake.putResource("/user/work/", "recur-8001-ex1.ics", detachedExceptionResource())
        val pull = sync()
        assertEquals(pull.errors.toString(), emptyList<String>(), pull.errors)
        assertEquals(2, pull.pulledInserted)
        val master = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
        val exception = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
        assertEquals(SyncStatus.CLEAN, master.syncStatus)
        assertEquals(SyncStatus.CLEAN, exception.syncStatus)
        return RecurringPairFixture(work, personal, master, exception)
    }

    /** 主事件与分离例外在同一事务中共迁到 personal：主事件改标题，例外 ical 原文不变，各入队一条 MOVE。 */
    private fun movePairToPersonal(fixture: RecurringPairFixture) {
        val draft = draftOf(events.get(fixture.master.id)!!, editor, shanghai, preserveOriginalAlarms = true).copy(summary = RENAMED)
        val moved = events.update(fixture.master.id, draft, fixture.personal.id)
        assertEquals(fixture.personal.id, moved.calendarId)
        assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
        assertEquals(masterSourceHref, moved.remoteHref)
        val movedException = events.get(fixture.exception.id)!!
        assertEquals(fixture.personal.id, movedException.calendarId)
        assertEquals(fixture.exception.icalendarData, movedException.icalendarData)
        assertEquals(exceptionSourceHref, movedException.remoteHref)
        assertEquals(fixture.exception.etag, movedException.etag)
        assertEquals(SyncStatus.MODIFIED_LOCAL, movedException.syncStatus)
        assertTrue(events.listByCalendar(fixture.work.id).isEmpty())
        assertEquals(setOf(fixture.master.id, fixture.exception.id), events.listByCalendar(fixture.personal.id).map { it.id }.toSet())
        assertEquals(setOf(fixture.master.id, fixture.exception.id), outbox.listAll().map { it.eventId }.toSet())
    }

    private fun occurrenceStarts(calendarId: String, seriesRepo: DefaultSeriesRepository): List<String> =
        seriesRepo.query(
            QueryWindow.forDates(DateRange(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30)), shanghai), shanghai, snapshotBudget,
        ).occurrences.items
            .filter { it.id.seriesKey.calendarId == calendarId }
            .sortedBy { (it.span as InstantRange).start }
            .map { (it.span as InstantRange).start.toString() }

    /** 按发生顺序列出本轮全部 PUT / DELETE 请求（`"METHOD /path"`）。 */
    private fun writeRequests(): List<String> =
        fake.requestLog.filter { it.method == "PUT" || it.method == "DELETE" }.map { "${it.method} ${it.path.orEmpty()}" }

    /**
     * 迁移完成后的终态：work 下两条源资源均已删除、personal 下恰有两条资源，两行都在 personal 为 CLEAN 且与服务端逐字节一致，
     * outbox 清空，work 不再展开任何实例，personal 展开 5 次且例外的 15:00 仍覆盖第 3 次原槽位。
     */
    private fun assertPairMigratedToPersonal(fixture: RecurringPairFixture, seriesRepo: DefaultSeriesRepository, exceptionIcs: String) {
        assertEquals(0, fake.resourceCount("/user/work/"))
        assertEquals(2, fake.resourceCount("/user/personal/"))
        assertNull(fake.resource("/user/work/", "recur-8001.ics"))
        assertNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
        val serverMaster = fake.resource("/user/personal/", "recur-8001.ics")!!
        val serverException = fake.resource("/user/personal/", "recur-8001-ex1.ics")!!
        assertTrue(serverMaster.ics.contains("SUMMARY:$RENAMED\r\n"))
        assertTrue(serverMaster.ics.contains("RRULE:FREQ=DAILY;COUNT=5\r\n"))
        // 例外资源的正文随 MOVE 原样上传（只换日历，不重写 ical）
        assertEquals(exceptionIcs.replace("\r\n", "\n"), serverException.ics.replace("\r\n", "\n"))
        assertEquals("20260408T090000", editor.parse(serverException.ics, shanghai).mainEvent("recur-8001")!!.recurrenceId?.raw)
        assertTrue(outbox.listAll().isEmpty())
        assertTrue(events.listByCalendar(fixture.work.id).isEmpty())
        assertEquals(setOf(fixture.master.id, fixture.exception.id), events.listByCalendar(fixture.personal.id).map { it.id }.toSet())
        for ((row, server, href) in listOf(
            Triple(events.get(fixture.master.id)!!, serverMaster, masterTargetHref),
            Triple(events.get(fixture.exception.id)!!, serverException, exceptionTargetHref),
        )) {
            assertEquals(fixture.personal.id, row.calendarId)
            assertEquals(SyncStatus.CLEAN, row.syncStatus)
            assertNull(row.lastError)
            assertEquals(href, row.remoteHref)
            assertEquals(server.ics, row.icalendarData)
            assertEquals(server.etag, row.etag)
        }
        assertTrue(events.get(fixture.master.id)!!.isRecurringMaster)
        assertTrue(events.get(fixture.exception.id)!!.isDetachedException)
        assertEquals(RENAMED, events.get(fixture.master.id)!!.summary)
        assertTrue(occurrenceStarts(fixture.work.id, seriesRepo).isEmpty())
        assertEquals(recurrenceStarts, occurrenceStarts(fixture.personal.id, seriesRepo))
        assertEquals(5, occurrenceCount(seriesRepo))
    }

    private fun occurrenceCount(seriesRepo: DefaultSeriesRepository): Int =
        seriesRepo.query(
            QueryWindow.forDates(DateRange(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30)), shanghai), shanghai, snapshotBudget,
        ).occurrences.items.size

    @Test
    fun `场景 8a：主事件与分离例外共迁时例外 PUT 遇 503，源日历两条资源均不删除，解除后同一轮内完成迁移`() {
        runBlocking {
            val fixture = seedRecurringPairInWork()
            val seriesRepo = DefaultSeriesRepository(db)
            val originalExceptionIcs = fixture.exception.icalendarData
            val sourceMaster = fake.resource("/user/work/", "recur-8001.ics")!!
            val sourceException = fake.resource("/user/work/", "recur-8001-ex1.ics")!!
            movePairToPersonal(fixture)

            // 第 1 轮：例外的目标 PUT 被 503 拦截；主事件 PUT 成功后停在「仅清理」MOVE。远端系列不得被拆散：work 下两条源资源都还在
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == exceptionTargetHref) MockResponse().setResponseCode(503) else null
            }
            fake.clearLog()
            val round1 = sync()
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), round1.errors)
            assertEquals(0, round1.pushed)
            assertEquals(1, round1.pushRetrying)
            assertEquals(0, round1.pushErrors)
            assertEquals(0, round1.pushConflicts)
            assertEquals(listOf(exceptionTargetHref, masterTargetHref).sorted(), fake.requests("PUT").map { it.path.orEmpty() }.sorted())
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(sourceMaster.etag, fake.resource("/user/work/", "recur-8001.ics")!!.etag)
            assertEquals(sourceMaster.ics, fake.resource("/user/work/", "recur-8001.ics")!!.ics)
            assertEquals(sourceException.etag, fake.resource("/user/work/", "recur-8001-ex1.ics")!!.etag)
            assertEquals(sourceException.ics, fake.resource("/user/work/", "recur-8001-ex1.ics")!!.ics)
            assertEquals(1, fake.resourceCount("/user/personal/"))
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            // 主事件：步骤 1 已确认（href 指向 personal），outbox 为仅清理 MOVE（目标 href 已清空），等待兄弟行
            val masterRow = events.get(fixture.master.id)!!
            assertEquals(fixture.personal.id, masterRow.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, masterRow.syncStatus)
            assertEquals(masterTargetHref, masterRow.remoteHref)
            assertNull(masterRow.lastError)
            val masterOp = outbox.get(fixture.master.id)!!
            assertEquals(OutboxOpKind.MOVE, masterOp.opKind)
            assertTrue(masterOp.isMoveCleanupOnly)
            assertEquals(fixture.personal.id, masterOp.targetCalendarId)
            assertNull(masterOp.targetHref)
            assertEquals(fixture.work.id, masterOp.oldCalendarId)
            assertEquals(masterSourceHref, masterOp.oldRemoteHref)
            assertEquals(sourceMaster.etag, masterOp.oldEtag)
            assertNull(masterOp.lastError)
            // 例外：MOVE 仍在排队（目标 href 保留）、步骤 1 从未获确认，退避重试，错误文案与重试次数落库
            val exceptionRow = events.get(fixture.exception.id)!!
            assertEquals(fixture.personal.id, exceptionRow.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, exceptionRow.syncStatus)
            assertEquals(exceptionSourceHref, exceptionRow.remoteHref)
            assertEquals(sourceException.etag, exceptionRow.etag)
            val exceptionOp = outbox.get(fixture.exception.id)!!
            assertEquals(OutboxOpKind.MOVE, exceptionOp.opKind)
            assertFalse(exceptionOp.isMoveCleanupOnly)
            assertEquals(fixture.personal.id, exceptionOp.targetCalendarId)
            assertEquals(exceptionTargetHref, exceptionOp.targetHref)
            assertEquals(fixture.work.id, exceptionOp.oldCalendarId)
            assertEquals(exceptionSourceHref, exceptionOp.oldRemoteHref)
            assertEquals(sourceException.etag, exceptionOp.oldEtag)
            assertEquals(1, exceptionOp.attemptCount)
            assertEquals("远端服务暂时不可用（HTTP 503）", exceptionOp.lastError)
            assertEquals(clock.now() + 30_000L, exceptionOp.nextAttemptAtMs)
            assertEquals(2, outbox.listAll().size)
            // 本地展开：两行已归 personal（含例外共 5 次），work 不再展开
            assertTrue(occurrenceStarts(fixture.work.id, seriesRepo).isEmpty())
            assertEquals(recurrenceStarts, occurrenceStarts(fixture.personal.id, seriesRepo))

            // 解除 503、推进时钟越过退避窗口后第 2 轮：例外先 PUT 到 personal 并删除自己的源资源，主事件随后在同一轮内完成清理
            fake.beforeProcessing = null
            fake.clearLog()
            clock.current += 60_000L
            val round2 = sync()
            assertEquals(round2.errors.toString(), emptyList<String>(), round2.errors)
            assertEquals(2, round2.pushed)
            assertEquals(0, round2.pushRetrying)
            assertEquals(0, round2.pushErrors)
            assertEquals(
                listOf("PUT $exceptionTargetHref", "DELETE $exceptionSourceHref", "DELETE $masterSourceHref"),
                writeRequests(),
            )
            assertEquals("*", fake.requests("PUT").single().getHeader("If-None-Match"))
            assertPairMigratedToPersonal(fixture, seriesRepo, originalExceptionIcs)
        }
    }

    @Test
    fun `场景 8b：例外目标路径被无关资源占用致 412，源资源保留且全量拉取不重复，清除占用并 clearError 后恢复 MOVE 意图完成迁移`() {
        runBlocking {
            val fixture = seedRecurringPairInWork()
            val seriesRepo = DefaultSeriesRepository(db)
            val originalExceptionIcs = fixture.exception.icalendarData
            val sourceMasterEtag = events.get(fixture.master.id)!!.etag
            val sourceExceptionEtag = events.get(fixture.exception.id)!!.etag
            movePairToPersonal(fixture)
            // 另一客户端在 personal 占用了例外的目标路径（UID 无关；本地从未拉取过该资源）
            val occupant = fake.putResource(
                "/user/personal/", "recur-8001-ex1.ics",
                singleEventResource("unrelated-8002", "DTSTART;TZID=Asia/Shanghai:20260501T090000", "DTEND;TZID=Asia/Shanghai:20260501T100000"),
            )

            // 第 1 轮：例外 PUT 得 412，回查发现同路径资源 UID 不一致 → ERROR；主事件停在仅清理态，work 下一条源资源都不删
            fake.clearLog()
            val round1 = sync()
            assertEquals(listOf("服务器返回了无法处理的响应"), round1.errors)
            assertEquals(0, round1.pushed)
            assertEquals(0, round1.pushRetrying)
            assertEquals(0, round1.pushConflicts)
            assertEquals(1, round1.pushErrors)
            assertEquals(listOf(exceptionTargetHref, masterTargetHref).sorted(), fake.requests("PUT").map { it.path.orEmpty() }.sorted())
            assertEquals(listOf(exceptionTargetHref), fake.requests("GET").map { it.path.orEmpty() })
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(sourceMasterEtag, fake.resource("/user/work/", "recur-8001.ics")!!.etag)
            assertEquals(sourceExceptionEtag, fake.resource("/user/work/", "recur-8001-ex1.ics")!!.etag)
            assertEquals(2, fake.resourceCount("/user/personal/"))
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertEquals(occupant.ics, fake.resource("/user/personal/", "recur-8001-ex1.ics")!!.ics)
            assertEquals(occupant.etag, fake.resource("/user/personal/", "recur-8001-ex1.ics")!!.etag)
            // 主事件：步骤 1 已确认、仅清理 MOVE，因兄弟行步骤 1 未确认而暂缓删除源资源
            val masterRow = events.get(fixture.master.id)!!
            assertEquals(fixture.personal.id, masterRow.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, masterRow.syncStatus)
            assertEquals(masterTargetHref, masterRow.remoteHref)
            val masterOp = outbox.get(fixture.master.id)!!
            assertEquals(OutboxOpKind.MOVE, masterOp.opKind)
            assertTrue(masterOp.isMoveCleanupOnly)
            assertEquals(fixture.personal.id, masterOp.targetCalendarId)
            assertNull(masterOp.targetHref)
            assertEquals(fixture.work.id, masterOp.oldCalendarId)
            assertEquals(masterSourceHref, masterOp.oldRemoteHref)
            assertEquals(sourceMasterEtag, masterOp.oldEtag)
            // 例外：ERROR、outbox 已移除、行仍归 personal 但 remote_href 仍是 work 的源资源；占位资源是 UID 不一致的异物，
            // 绝不写入例外行的远端恢复快照（conflict_* 为空），否则「还原远端版本」会让异物劫持本地行身份
            val exceptionRow = events.get(fixture.exception.id)!!
            assertEquals(SyncStatus.ERROR, exceptionRow.syncStatus)
            assertEquals("远端同路径资源 UID 不一致/不可读", exceptionRow.lastError)
            assertEquals(fixture.personal.id, exceptionRow.calendarId)
            assertEquals(exceptionSourceHref, exceptionRow.remoteHref)
            assertEquals(sourceExceptionEtag, exceptionRow.etag)
            assertNull(exceptionRow.conflictRemoteIcs)
            assertNull(exceptionRow.conflictRemoteEtag)
            assertNull(outbox.get(fixture.exception.id))
            assertEquals(listOf(fixture.master.id), outbox.listAll().map { it.eventId })
            // 没有可还原的远端版本：抛出且整笔回滚——占位资源的 UID / 内容 / ETag 都不写回例外行，例外仍算「步骤 1 未确认」，
            // 主行的源 DELETE 不会因此被放行
            val restoreError = assertThrows(IllegalStateException::class.java) { events.restoreRemoteVersion(fixture.exception.id) }
            assertEquals("没有可还原的远端版本", restoreError.message)
            assertEquals(exceptionRow, events.get(fixture.exception.id))
            assertNull(outbox.get(fixture.exception.id))
            assertEquals(listOf(fixture.master.id), outbox.listAll().map { it.eventId })
            assertTrue(outbox.siblingTargetPutPending(fixture.master.id))
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(sourceExceptionEtag, fake.resource("/user/work/", "recur-8001-ex1.ics")!!.etag)
            // 本地绝不从 work 拉回重复行：work 无行，personal 下 recur-8001 恰为主事件 + 例外两行（另一行仅是占位事件）
            assertTrue(events.listByCalendar(fixture.work.id).isEmpty())
            assertEquals(setOf(fixture.master.id, fixture.exception.id), events.listByCalendar(fixture.personal.id).filter { it.uid == "recur-8001" }.map { it.id }.toSet())
            assertEquals(listOf("unrelated-8002"), events.listByCalendar(fixture.personal.id).filter { it.uid != "recur-8001" }.map { it.uid })

            // 之后再全量拉取：work 下两条源资源与 personal 下的占位资源都在待确认写入范围内，不得拉出重复行或改动本地状态
            fake.clearLog()
            val repull = sync(forceFullPull = true)
            assertEquals(repull.errors.toString(), emptyList<String>(), repull.errors)
            assertEquals(0, repull.pushed)
            assertEquals(0, repull.pushRetrying)
            assertEquals(0, repull.pushErrors)
            assertEquals(2, repull.pulledCalendars)
            assertEquals(0, repull.pulledInserted)
            assertEquals(0, repull.pulledUpdated)
            assertEquals(0, repull.pulledDeleted)
            assertEquals(0, repull.pulledConflicts)
            assertTrue(fake.requests("PUT").isEmpty())
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(occupant.etag, fake.resource("/user/personal/", "recur-8001-ex1.ics")!!.etag)
            assertTrue(events.listByCalendar(fixture.work.id).isEmpty())
            assertEquals(setOf(fixture.master.id, fixture.exception.id), events.listByCalendar(fixture.personal.id).filter { it.uid == "recur-8001" }.map { it.id }.toSet())
            assertEquals(SyncStatus.ERROR, events.get(fixture.exception.id)!!.syncStatus)
            assertEquals(exceptionSourceHref, events.get(fixture.exception.id)!!.remoteHref)
            assertTrue(outbox.get(fixture.master.id)!!.isMoveCleanupOnly)
            assertNull(outbox.get(fixture.exception.id))

            // 清除 personal 的占位资源但故意不做中间拉取：本地仍留着过期的 CLEAN 占位行占据 (personal, 例外的目标路径)
            fake.deleteResource("/user/personal/", "recur-8001-ex1.ics")
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            val stalePlaceholder = events.getByHref(fixture.personal.id, exceptionTargetHref)!!
            assertEquals("unrelated-8002", stalePlaceholder.uid)
            assertEquals(SyncStatus.CLEAN, stalePlaceholder.syncStatus)
            assertEquals(occupant.etag, stalePlaceholder.etag)
            // 随后 clearError 恢复为「继续 MOVE」：只恢复出错行，过期占位行原地未动
            val cleared = events.clearError(fixture.exception.id)
            assertEquals(SyncStatus.MODIFIED_LOCAL, cleared.syncStatus)
            assertNull(cleared.lastError)
            val restored = outbox.get(fixture.exception.id)!!
            assertEquals(OutboxOpKind.MOVE, restored.opKind)
            assertFalse(restored.isMoveCleanupOnly)
            assertEquals(fixture.personal.id, restored.targetCalendarId)
            assertEquals(exceptionTargetHref, restored.targetHref)
            assertEquals(fixture.work.id, restored.oldCalendarId)
            assertEquals(exceptionSourceHref, restored.oldRemoteHref)
            assertEquals(sourceExceptionEtag, restored.oldEtag)
            assertEquals(0, restored.attemptCount)
            assertNull(restored.lastError)
            val clearedRow = events.get(fixture.exception.id)!!
            assertEquals(SyncStatus.MODIFIED_LOCAL, clearedRow.syncStatus)
            assertNull(clearedRow.lastError)
            assertEquals(fixture.personal.id, clearedRow.calendarId)
            assertEquals(exceptionSourceHref, clearedRow.remoteHref)
            assertEquals(setOf(fixture.master.id, fixture.exception.id), outbox.listAll().map { it.eventId }.toSet())

            // 第 2 轮：例外先 PUT 到 personal 并删除自己的源资源，主事件随后在同一轮内完成清理
            fake.clearLog()
            val round2 = sync()
            assertEquals(round2.errors.toString(), emptyList<String>(), round2.errors)
            assertEquals(2, round2.pushed)
            assertEquals(0, round2.pushRetrying)
            assertEquals(0, round2.pushErrors)
            assertEquals(0, round2.pulledInserted)
            assertEquals(0, round2.pulledDeleted)
            assertEquals(0, round2.pulledConflicts)
            assertEquals(
                listOf("PUT $exceptionTargetHref", "DELETE $exceptionSourceHref", "DELETE $masterSourceHref"),
                writeRequests(),
            )
            assertPairMigratedToPersonal(fixture, seriesRepo, originalExceptionIcs)
        }
    }

    @Test
    fun `场景 8c：主事件步骤 1 被 412 落 ERROR 后不点重试直接普通编辑，outbox 仍为 MOVE 且例外的源 DELETE 继续暂缓，清障重试后同一轮内完成共迁`() {
        runBlocking {
            val fixture = seedRecurringPairInWork()
            val seriesRepo = DefaultSeriesRepository(db)
            val originalExceptionIcs = fixture.exception.icalendarData
            val sourceMasterEtag = events.get(fixture.master.id)!!.etag
            val sourceExceptionEtag = events.get(fixture.exception.id)!!.etag
            val editedSummary = "合成周会（只改标题）"
            movePairToPersonal(fixture)
            // 另一客户端在 personal 占用了主事件的目标路径（UID 无关；本地从未拉取过该资源）
            val occupant = fake.putResource(
                "/user/personal/", "recur-8001.ics",
                singleEventResource("unrelated-8003", "DTSTART;TZID=Asia/Shanghai:20260502T090000", "DTEND;TZID=Asia/Shanghai:20260502T100000"),
            )

            // 第 1 轮：主事件 PUT 得 412，回查发现同路径资源 UID 不一致 → ERROR、outbox 移除；例外先写入 personal 停在仅清理态
            //（兄弟步骤 1 落 ERROR 同样视为待确认）⇒ 例外的源 DELETE 暂缓，work 下两条源资源都不删
            fake.clearLog()
            val round1 = sync()
            assertEquals(listOf("服务器返回了无法处理的响应"), round1.errors)
            assertEquals(0, round1.pushed)
            assertEquals(0, round1.pushRetrying)
            assertEquals(0, round1.pushConflicts)
            assertEquals(1, round1.pushErrors)
            assertEquals(listOf(exceptionTargetHref, masterTargetHref).sorted(), fake.requests("PUT").map { it.path.orEmpty() }.sorted())
            assertEquals(listOf(masterTargetHref), fake.requests("GET").map { it.path.orEmpty() })
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(sourceMasterEtag, fake.resource("/user/work/", "recur-8001.ics")!!.etag)
            assertEquals(sourceExceptionEtag, fake.resource("/user/work/", "recur-8001-ex1.ics")!!.etag)
            assertNotNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            val errored = events.get(fixture.master.id)!!
            assertEquals(SyncStatus.ERROR, errored.syncStatus)
            assertEquals("远端同路径资源 UID 不一致/不可读", errored.lastError)
            assertEquals(fixture.personal.id, errored.calendarId)
            assertEquals(masterSourceHref, errored.remoteHref)
            assertNull(errored.conflictRemoteIcs)
            assertNull(errored.conflictRemoteEtag)
            assertNull(outbox.get(fixture.master.id))
            // 明确被服务器拒绝的提交不再是任何授权的证据（不能据此认领、覆盖或删除）；记录只为识别步骤 1 的残留而保留
            assertNull(outbox.putSubmission(fixture.master.id))
            assertEquals(masterTargetHref, outbox.putSubmissionRecord(fixture.master.id)!!.href)
            val exceptionOp = outbox.get(fixture.exception.id)!!
            assertEquals(OutboxOpKind.MOVE, exceptionOp.opKind)
            assertTrue(exceptionOp.isMoveCleanupOnly)
            assertEquals(fixture.personal.id, exceptionOp.targetCalendarId)
            assertTrue(outbox.siblingTargetPutPending(fixture.exception.id))
            assertEquals(listOf(fixture.exception.id), outbox.listAll().map { it.eventId })

            // 不点重试，直接对主事件做普通编辑（只改标题）：outbox 重新以 MOVE 入队（目标 = personal / 已提交路径，old_* = work 源资源），
            // 与 clearError 恢复的 MOVE 意图完全一致；绝不是指向 work 的 UPDATE，过期的提交记录随编辑清除
            clock.current += 1000L
            val edited = events.update(fixture.master.id, draftOf(events.get(fixture.master.id)!!, editor, shanghai).copy(summary = editedSummary))
            assertEquals(editedSummary, edited.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, edited.syncStatus)
            assertNull(edited.lastError)
            assertEquals(fixture.personal.id, edited.calendarId)
            assertEquals(masterSourceHref, edited.remoteHref)
            assertEquals(sourceMasterEtag, edited.etag)
            val requeued = outbox.get(fixture.master.id)!!
            assertEquals(OutboxOpKind.MOVE, requeued.opKind)
            assertFalse(requeued.isMoveCleanupOnly)
            assertEquals(fixture.personal.id, requeued.targetCalendarId)
            assertEquals(masterTargetHref, requeued.targetHref)
            assertEquals(fixture.work.id, requeued.oldCalendarId)
            assertEquals(masterSourceHref, requeued.oldRemoteHref)
            assertEquals(sourceMasterEtag, requeued.oldEtag)
            assertEquals(0, requeued.attemptCount)
            assertNull(requeued.lastError)
            assertNull(outbox.putSubmission(fixture.master.id))
            assertTrue(outbox.failedMoveResidues().isEmpty())
            // 例外仍被暂缓：主行的 MOVE 目标写入尚未获确认
            assertTrue(outbox.siblingTargetPutPending(fixture.exception.id))
            assertTrue(outbox.get(fixture.exception.id)!!.isMoveCleanupOnly)

            // 第 2 轮（占位还在）：主事件重做步骤 1 仍得 412；例外的源 DELETE 绝不执行，work 两条源资源完整保留，系列不被拆散
            fake.clearLog()
            clock.current += 60_000L
            val round2 = sync()
            assertEquals(listOf("服务器返回了无法处理的响应"), round2.errors)
            assertEquals(0, round2.pushed)
            assertEquals(0, round2.pushRetrying)
            assertEquals(0, round2.pushConflicts)
            assertEquals(1, round2.pushErrors)
            assertEquals(listOf("PUT $masterTargetHref"), writeRequests())
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(sourceMasterEtag, fake.resource("/user/work/", "recur-8001.ics")!!.etag)
            assertEquals(sourceExceptionEtag, fake.resource("/user/work/", "recur-8001-ex1.ics")!!.etag)
            assertEquals(editedSummary, events.get(fixture.master.id)!!.summary)
            assertEquals(SyncStatus.ERROR, events.get(fixture.master.id)!!.syncStatus)
            assertNull(outbox.get(fixture.master.id))
            assertTrue(outbox.get(fixture.exception.id)!!.isMoveCleanupOnly)
            assertEquals(listOf(fixture.exception.id), outbox.listAll().map { it.eventId })
            assertTrue(events.listByCalendar(fixture.work.id).isEmpty())

            // 清除 personal 的占位资源并先同步感知远端删除，随后 clearError 恢复为「继续 MOVE」（新标题随行）
            fake.deleteResource("/user/personal/", "recur-8001.ics")
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertEquals(1, sync().pulledDeleted)
            clock.current += 1000L
            val cleared = events.clearError(fixture.master.id)
            assertEquals(SyncStatus.MODIFIED_LOCAL, cleared.syncStatus)
            assertNull(cleared.lastError)
            assertEquals(editedSummary, cleared.summary)
            val restored = outbox.get(fixture.master.id)!!
            assertEquals(OutboxOpKind.MOVE, restored.opKind)
            assertFalse(restored.isMoveCleanupOnly)
            assertEquals(fixture.personal.id, restored.targetCalendarId)
            assertEquals(masterTargetHref, restored.targetHref)
            assertEquals(fixture.work.id, restored.oldCalendarId)
            assertEquals(masterSourceHref, restored.oldRemoteHref)
            assertEquals(sourceMasterEtag, restored.oldEtag)
            assertEquals(0, restored.attemptCount)
            assertNull(restored.lastError)
            assertEquals(setOf(fixture.master.id, fixture.exception.id), outbox.listAll().map { it.eventId }.toSet())
            // clearError 恢复后主行的 MOVE 处于排队态（targetHref 非空且源日历相同）：例外的源 DELETE 依旧暂缓
            assertTrue(outbox.siblingTargetPutPending(fixture.exception.id))

            // 第 3 轮：主事件以新标题 PUT 到 personal 并删除自己的源资源，例外随后在同一轮内完成清理
            fake.clearLog()
            clock.current += 60_000L
            val round3 = sync()
            assertEquals(round3.errors.toString(), emptyList<String>(), round3.errors)
            assertEquals(2, round3.pushed)
            assertEquals(0, round3.pushRetrying)
            assertEquals(0, round3.pushErrors)
            assertEquals(0, round3.pushConflicts)
            assertEquals(listOf("PUT $masterTargetHref", "DELETE $masterSourceHref", "DELETE $exceptionSourceHref"), writeRequests())
            // 终态：work 下两条源资源均已删除，personal 下恰有两条资源，两行都在 personal 为 CLEAN 且与服务端逐字节一致
            assertEquals(0, fake.resourceCount("/user/work/"))
            assertEquals(2, fake.resourceCount("/user/personal/"))
            val serverMaster = fake.resource("/user/personal/", "recur-8001.ics")!!
            val serverException = fake.resource("/user/personal/", "recur-8001-ex1.ics")!!
            assertTrue(serverMaster.ics.contains("SUMMARY:$editedSummary\r\n"))
            assertTrue(serverMaster.ics.contains("RRULE:FREQ=DAILY;COUNT=5\r\n"))
            // 例外资源的正文随 MOVE 原样上传（只换日历，不重写 ical）
            assertEquals(originalExceptionIcs.replace("\r\n", "\n"), serverException.ics.replace("\r\n", "\n"))
            assertTrue(outbox.listAll().isEmpty())
            assertTrue(events.listByCalendar(fixture.work.id).isEmpty())
            assertEquals(setOf(fixture.master.id, fixture.exception.id), events.listByCalendar(fixture.personal.id).map { it.id }.toSet())
            for ((row, server, href) in listOf(
                Triple(events.get(fixture.master.id)!!, serverMaster, masterTargetHref),
                Triple(events.get(fixture.exception.id)!!, serverException, exceptionTargetHref),
            )) {
                assertEquals(fixture.personal.id, row.calendarId)
                assertEquals(SyncStatus.CLEAN, row.syncStatus)
                assertNull(row.lastError)
                assertEquals(href, row.remoteHref)
                assertEquals(server.ics, row.icalendarData)
                assertEquals(server.etag, row.etag)
            }
            assertEquals(editedSummary, events.get(fixture.master.id)!!.summary)
            assertTrue(occurrenceStarts(fixture.work.id, seriesRepo).isEmpty())
            assertEquals(recurrenceStarts, occurrenceStarts(fixture.personal.id, seriesRepo))
            assertEquals(5, occurrenceCount(seriesRepo))
        }
    }

    // ------------------------------------------------------------------------- 场景 9：清理态 MOVE 禁止更换日历

    @Test
    fun `场景 9：清理态 MOVE 拒绝再次更换日历，旧资源删除重试完成后恢复可移动且三个日历均无残留`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val sourceHref = "/user/work/single-9001.ics"
            val personalHref = "/user/personal/single-9001.ics"
            val archiveHref = "/user/archive/single-9001.ics"
            fake.putResource(
                "/user/work/", "single-9001.ics",
                singleEventResource("single-9001", "DTSTART;TZID=Asia/Shanghai:20260610T090000", "DTEND;TZID=Asia/Shanghai:20260610T100000"),
            )
            val pull = sync()
            assertEquals(pull.errors.toString(), emptyList<String>(), pull.errors)
            assertEquals(1, pull.pulledInserted)
            val event = events.listByCalendar(work.id).single()
            assertEquals(sourceHref, event.remoteHref)
            assertEquals(SyncStatus.CLEAN, event.syncStatus)
            val sourceEtag = event.etag
            val originalIcs = event.icalendarData

            // work → personal：PUT personal 成功，DELETE work 被 503 拦截 → 停在仅清理态 MOVE（DELETE work 退避待重试）
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == sourceHref) MockResponse().setResponseCode(503) else null
            }
            val moved = events.move(event.id, personal.id)
            val movedIcs = moved.icalendarData
            assertEquals(personal.id, moved.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, moved.syncStatus)
            assertEquals(sourceHref, moved.remoteHref)
            val moveOp = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, moveOp.opKind)
            assertFalse(moveOp.isMoveCleanupOnly)
            assertEquals(personal.id, moveOp.targetCalendarId)
            assertEquals(personalHref, moveOp.targetHref)
            assertEquals(work.id, moveOp.oldCalendarId)
            assertEquals(sourceHref, moveOp.oldRemoteHref)
            assertEquals(sourceEtag, moveOp.oldEtag)
            fake.clearLog()
            val round1 = sync()
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), round1.errors)
            assertEquals(0, round1.pushed)
            assertEquals(1, round1.pushRetrying)
            assertEquals(0, round1.pushErrors)
            assertEquals(listOf("PUT $personalHref", "DELETE $sourceHref"), writeRequests())
            assertNotNull(fake.resource("/user/personal/", "single-9001.ics"))
            assertEquals(sourceEtag, fake.resource("/user/work/", "single-9001.ics")!!.etag)
            val pending = events.get(event.id)!!
            assertEquals(personal.id, pending.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, pending.syncStatus)
            assertEquals(personalHref, pending.remoteHref)
            assertEquals(movedIcs, pending.icalendarData)
            val pendingOp = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, pendingOp.opKind)
            assertTrue(pendingOp.isMoveCleanupOnly)
            assertEquals(personal.id, pendingOp.targetCalendarId)
            assertNull(pendingOp.targetHref)
            assertEquals(work.id, pendingOp.oldCalendarId)
            assertEquals(sourceHref, pendingOp.oldRemoteHref)
            assertEquals(sourceEtag, pendingOp.oldEtag)
            assertEquals(1, pendingOp.attemptCount)
            assertEquals("远端服务暂时不可用（HTTP 503）", pendingOp.lastError)

            // 清理态下禁止再换日历：update 换日历与 move 都被拒绝，SQLite 事件行与 outbox 完全不变
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            val draft = draftOf(pending, editor, shanghai, preserveOriginalAlarms = true).copy(summary = "合成日程（试图换到归档）")
            val before = snapshot(event.id)
            val updateError = assertThrows(IllegalStateException::class.java) { events.update(event.id, draft, archive.id) }
            assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, updateError.message)
            val moveError = assertThrows(IllegalStateException::class.java) { events.move(event.id, archive.id) }
            assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, moveError.message)
            assertEquals(before, snapshot(event.id))
            // 只读快照：事件行仍归 personal 且 href 指向 personal；outbox 仍为 MOVE(target=personal, targetHref=null, old=work)
            val stuck = events.get(event.id)!!
            assertEquals(personal.id, stuck.calendarId)
            assertEquals(personalHref, stuck.remoteHref)
            assertEquals(movedIcs, stuck.icalendarData)
            assertEquals(fake.resource("/user/personal/", "single-9001.ics")!!.etag, stuck.etag)
            assertEquals(SyncStatus.MODIFIED_LOCAL, stuck.syncStatus)
            val stuckOp = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, stuckOp.opKind)
            assertTrue(stuckOp.isMoveCleanupOnly)
            assertEquals(personal.id, stuckOp.targetCalendarId)
            assertNull(stuckOp.targetHref)
            assertEquals(work.id, stuckOp.oldCalendarId)
            assertEquals(sourceHref, stuckOp.oldRemoteHref)
            assertEquals(sourceEtag, stuckOp.oldEtag)
            assertEquals(1, stuckOp.attemptCount)
            assertEquals(listOf(event.id), outbox.listAll().map { it.eventId })
            assertTrue(events.listByCalendar(archive.id).isEmpty())

            // 解除 503、推进时钟越过退避窗口后同步：只补发 DELETE work，事件转 CLEAN 且只在 personal
            fake.beforeProcessing = null
            fake.clearLog()
            clock.current += 60_000L
            val round2 = sync()
            assertEquals(round2.errors.toString(), emptyList<String>(), round2.errors)
            assertEquals(1, round2.pushed)
            assertEquals(0, round2.pushRetrying)
            assertEquals(0, round2.pushErrors)
            assertEquals(listOf("DELETE $sourceHref"), writeRequests())
            assertNull(fake.resource("/user/work/", "single-9001.ics"))
            val serverPersonal = fake.resource("/user/personal/", "single-9001.ics")!!
            val cleaned = events.get(event.id)!!
            assertEquals(SyncStatus.CLEAN, cleaned.syncStatus)
            assertEquals(personal.id, cleaned.calendarId)
            assertEquals(personalHref, cleaned.remoteHref)
            assertEquals(serverPersonal.ics, cleaned.icalendarData)
            assertEquals(serverPersonal.etag, cleaned.etag)
            assertTrue(outbox.listAll().isEmpty())
            assertTrue(events.listByCalendar(work.id).isEmpty())
            assertEquals(listOf(event.id), events.listByCalendar(personal.id).map { it.id })

            // 清理完成后恢复可移动：personal → archive，先 PUT archive 再 DELETE personal，最终只在 archive 存在且 CLEAN
            val archived = events.move(event.id, archive.id)
            assertEquals(archive.id, archived.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, archived.syncStatus)
            assertEquals(personalHref, archived.remoteHref)
            val archiveOp = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, archiveOp.opKind)
            assertFalse(archiveOp.isMoveCleanupOnly)
            assertEquals(archive.id, archiveOp.targetCalendarId)
            assertEquals(archiveHref, archiveOp.targetHref)
            assertEquals(personal.id, archiveOp.oldCalendarId)
            assertEquals(personalHref, archiveOp.oldRemoteHref)
            assertEquals(serverPersonal.etag, archiveOp.oldEtag)
            fake.clearLog()
            val round3 = sync()
            assertEquals(round3.errors.toString(), emptyList<String>(), round3.errors)
            assertEquals(1, round3.pushed)
            assertEquals(0, round3.pushRetrying)
            assertEquals(0, round3.pushErrors)
            assertEquals(0, round3.pulledInserted)
            assertEquals(0, round3.pulledDeleted)
            assertEquals(0, round3.pulledConflicts)
            assertEquals(listOf("PUT $archiveHref", "DELETE $personalHref"), writeRequests())
            assertEquals(0, fake.resourceCount("/user/work/"))
            assertEquals(0, fake.resourceCount("/user/personal/"))
            assertEquals(1, fake.resourceCount("/user/archive/"))
            assertNull(fake.resource("/user/work/", "single-9001.ics"))
            assertNull(fake.resource("/user/personal/", "single-9001.ics"))
            val serverArchive = fake.resource("/user/archive/", "single-9001.ics")!!
            assertEquals(archived.icalendarData, serverArchive.ics)
            val finalRow = events.get(event.id)!!
            assertEquals(SyncStatus.CLEAN, finalRow.syncStatus)
            assertEquals(archive.id, finalRow.calendarId)
            assertEquals(archiveHref, finalRow.remoteHref)
            assertEquals(serverArchive.ics, finalRow.icalendarData)
            assertEquals(serverArchive.etag, finalRow.etag)
            assertTrue(outbox.listAll().isEmpty())
            assertTrue(events.listByCalendar(work.id).isEmpty())
            assertTrue(events.listByCalendar(personal.id).isEmpty())
            assertEquals(listOf(event.id), events.listByCalendar(archive.id).map { it.id })
        }
    }

    // ------------------------------------------------------------------------- 场景 9b：步骤 2 源 DELETE 遇 412 落 ERROR 后禁止更换日历

    @Test
    fun `场景 9b：MOVE 步骤 2 的源 DELETE 遇 412 且源资源已被远端修改落 ERROR 后，update 换日历与 move 均被拒绝且 SQLite 与 outbox 不变`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val sourceHref = "/user/work/single-9001.ics"
            val personalHref = "/user/personal/single-9001.ics"
            val originalIcs = singleEventResource("single-9001", "DTSTART;TZID=Asia/Shanghai:20260610T090000", "DTEND;TZID=Asia/Shanghai:20260610T100000")
            fake.putResource("/user/work/", "single-9001.ics", originalIcs)
            val pull = sync()
            assertEquals(pull.errors.toString(), emptyList<String>(), pull.errors)
            assertEquals(1, pull.pulledInserted)
            val event = events.listByCalendar(work.id).single()
            assertEquals(sourceHref, event.remoteHref)
            assertEquals(SyncStatus.CLEAN, event.syncStatus)
            val sourceEtag = event.etag

            // work → personal：PUT personal 成功之后、DELETE work 之前，另一客户端改了 work 端资源 ⇒ DELETE work 得 412，
            // 回查内容已不同（并非临时写冲突）⇒ 引擎置 ERROR，同时保留仅清理态 MOVE（old_* 指向 work）
            val editedIcs = originalIcs.replace("SUMMARY:single-9001", "SUMMARY:edited-elsewhere")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == sourceHref) fake.putResource("/user/work/", "single-9001.ics", editedIcs)
                null
            }
            val moved = events.move(event.id, personal.id)
            fake.clearLog()
            val round1 = sync()
            fake.beforeProcessing = null
            assertEquals(0, round1.pushed)
            assertEquals(0, round1.pushRetrying)
            assertEquals(0, round1.pushErrors)
            assertEquals(1, round1.pushConflicts)
            assertEquals(listOf("PUT $personalHref", "DELETE $sourceHref"), writeRequests())
            assertEquals("*", fake.requests("PUT").single().getHeader("If-None-Match"))
            val stuck = events.get(event.id)!!
            assertEquals(SyncStatus.ERROR, stuck.syncStatus)
            assertEquals("原日历资源已被修改，请在冲突面板处理", stuck.lastError)
            assertEquals(personal.id, stuck.calendarId)
            assertEquals(personalHref, stuck.remoteHref)
            assertEquals(moved.icalendarData, stuck.icalendarData)
            assertEquals(editedIcs, stuck.conflictRemoteIcs)
            val editedSourceEtag = fake.resource("/user/work/", "single-9001.ics")!!.etag
            assertEquals(editedSourceEtag, stuck.conflictRemoteEtag)
            assertNotEquals(sourceEtag, stuck.conflictRemoteEtag)
            val cleanupOp = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, cleanupOp.opKind)
            assertTrue(cleanupOp.isMoveCleanupOnly)
            assertEquals(personal.id, cleanupOp.targetCalendarId)
            assertEquals(work.id, cleanupOp.oldCalendarId)
            assertEquals(sourceHref, cleanupOp.oldRemoteHref)
            assertEquals(sourceEtag, cleanupOp.oldEtag)
            // 远端：work 端旧资源仍在（已被他人修改），personal 端已写入新副本
            assertEquals(editedIcs, fake.resource("/user/work/", "single-9001.ics")!!.ics)
            assertEquals(moved.icalendarData, fake.resource("/user/personal/", "single-9001.ics")!!.ics)

            // 立刻全量拉取：work 源路径仍在待清理 MOVE 保护范围内，不得把 work 资源拉回制造重复行
            fake.clearLog()
            val repull = sync(forceFullPull = true)
            assertEquals(repull.errors.toString(), emptyList<String>(), repull.errors)
            assertEquals(0, repull.pushed)
            assertEquals(0, repull.pulledInserted)
            assertTrue(events.listByCalendar(work.id).isEmpty())
            assertEquals(listOf(event.id), events.listByCalendar(personal.id).map { it.id })
            assertEquals(stuck, events.get(event.id))

            // 未解决的同步错误：update 换日历与 move 均被拒绝（换到归档或退回 work 同口径），SQLite 事件行与 outbox 完全不变
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            val archiveHref = "/user/archive/single-9001.ics"
            val draft = draftOf(stuck, editor, shanghai, preserveOriginalAlarms = true).copy(summary = "合成日程（试图换到归档）")
            val before = snapshot(event.id)
            val updateError = assertThrows(IllegalStateException::class.java) { events.update(event.id, draft, archive.id) }
            assertEquals("事件存在未解决的同步错误，不能更换日历", updateError.message)
            val moveError = assertThrows(IllegalStateException::class.java) { events.move(event.id, archive.id) }
            assertEquals("事件存在未解决的同步错误，不能更换日历", moveError.message)
            val backError = assertThrows(IllegalStateException::class.java) { events.move(event.id, work.id) }
            assertEquals("事件存在未解决的同步错误，不能更换日历", backError.message)
            assertEquals(before, snapshot(event.id))
            assertEquals(stuck, events.get(event.id))
            assertEquals(listOf(event.id), outbox.listAll().map { it.eventId })
            assertTrue(events.listByCalendar(archive.id).isEmpty())

            // 恢复路径 A（「编辑后重试」）：在 personal 只改标题，outbox 保持仅清理态 MOVE（绝不变成普通 UPDATE(personal)），
            // 此时 B → archive / work 仍被 SOURCE_CLEANUP_PENDING 拒绝；同步在 work 仍冲突时再次落 ERROR，直到 work 清理后才推新标题收敛
            clock.current += 1000L
            val editedDraft = draftOf(stuck, editor, shanghai, preserveOriginalAlarms = true).copy(summary = "在个人编辑后重试")
            val retried = events.update(event.id, editedDraft)
            assertEquals("在个人编辑后重试", retried.summary)
            assertEquals(SyncStatus.MODIFIED_LOCAL, retried.syncStatus)
            assertNull(retried.lastError)
            assertEquals(personal.id, retried.calendarId)
            assertEquals(personalHref, retried.remoteHref)
            val stillCleanup = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, stillCleanup.opKind)
            assertTrue(stillCleanup.isMoveCleanupOnly)
            assertEquals(sourceHref, stillCleanup.oldRemoteHref)

            val moveAfterEdit = assertThrows(IllegalStateException::class.java) { events.move(event.id, archive.id) }
            assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, moveAfterEdit.message)
            val backAfterEdit = assertThrows(IllegalStateException::class.java) { events.move(event.id, work.id) }
            assertEquals(OutboxRepository.SOURCE_CLEANUP_PENDING, backAfterEdit.message)

            fake.clearLog()
            val retryWhileBlocked = sync()
            assertEquals(1, retryWhileBlocked.pushConflicts)
            assertEquals(0, retryWhileBlocked.pushed)
            assertEquals(SyncStatus.ERROR, events.get(event.id)!!.syncStatus)
            assertTrue(outbox.get(event.id)!!.isMoveCleanupOnly)
            assertTrue(events.listByCalendar(work.id).isEmpty())

            // 清掉 work 端冲突资源并清除错误再同步：先完成 DELETE work 并重塑为 UPDATE(personal)，再一轮把新标题推上 personal → CLEAN
            fake.deleteResource("/user/work/", "single-9001.ics")
            events.clearError(event.id)
            val step2Done = sync()
            assertEquals(step2Done.errors.toString(), emptyList<String>(), step2Done.errors)
            assertEquals(1, step2Done.pushed)
            assertNull(fake.resource("/user/work/", "single-9001.ics"))
            assertEquals(SyncStatus.MODIFIED_LOCAL, events.get(event.id)!!.syncStatus)
            assertEquals(OutboxOpKind.UPDATE, outbox.get(event.id)!!.opKind)

            val pushedNewTitle = sync()
            assertEquals(pushedNewTitle.errors.toString(), emptyList<String>(), pushedNewTitle.errors)
            assertEquals(1, pushedNewTitle.pushed)
            assertEquals(SyncStatus.CLEAN, events.get(event.id)!!.syncStatus)
            assertTrue(outbox.listAll().isEmpty())
            assertTrue(fake.resource("/user/personal/", "single-9001.ics")!!.ics.contains("SUMMARY:在个人编辑后重试\r\n"))

            // 清理完毕后才允许继续搬到 archive，并最终收敛
            events.move(event.id, archive.id)
            val finalized = sync()
            assertEquals(finalized.errors.toString(), emptyList<String>(), finalized.errors)
            assertNull(fake.resource("/user/personal/", "single-9001.ics"))
            assertNotNull(fake.resource("/user/archive/", "single-9001.ics"))
            assertEquals(archiveHref, events.get(event.id)!!.remoteHref)
            assertEquals(SyncStatus.CLEAN, events.get(event.id)!!.syncStatus)
            assertTrue(events.listByCalendar(work.id).isEmpty())
            assertTrue(events.listByCalendar(personal.id).isEmpty())
        }
    }

    @Test
    fun `场景 9c：MOVE 步骤 2 源 DELETE 遇 412 后选「还原远端版本」，行回到源日历并删除目标端多余副本`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val sourceHref = "/user/work/single-9002.ics"
            val personalHref = "/user/personal/single-9002.ics"
            val originalIcs = singleEventResource("single-9002", "DTSTART;TZID=Asia/Shanghai:20260611T090000", "DTEND;TZID=Asia/Shanghai:20260611T100000")
            fake.putResource("/user/work/", "single-9002.ics", originalIcs)
            assertEquals(1, sync().pulledInserted)
            val event = events.listByCalendar(work.id).single()

            val editedIcs = originalIcs.replace("SUMMARY:single-9002", "SUMMARY:edited-elsewhere-9002")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == sourceHref) fake.putResource("/user/work/", "single-9002.ics", editedIcs)
                null
            }
            events.move(event.id, personal.id)
            val round1 = sync()
            fake.beforeProcessing = null
            assertEquals(1, round1.pushConflicts)
            val editedEtag = fake.resource("/user/work/", "single-9002.ics")!!.etag
            assertEquals(SyncStatus.ERROR, events.get(event.id)!!.syncStatus)
            assertTrue(outbox.get(event.id)!!.isMoveCleanupOnly)

            // 模拟另一客户端在缓存 v2 之后再次修改了 work 端源资源（v3），并先跑一轮普通同步推进 work 的 CTag/sync-token
            val v3Ics = originalIcs.replace("SUMMARY:single-9002", "SUMMARY:edited-v3-after-error")
            val v3 = fake.putResource("/user/work/", "single-9002.ics", v3Ics)
            val preRestoreSync = sync()
            assertEquals(preRestoreSync.errors.toString(), emptyList<String>(), preRestoreSync.errors)
            assertEquals(SyncStatus.ERROR, events.get(event.id)!!.syncStatus)

            // 恢复路径 B（「放弃本地修改，还原远端版本」）：行回到 work（使用 sourceHref 与缓存的 v2/ETag，绝不写到 personal href），
            // 本地清空 work 的 CTag/sync-token，可见列表中 personal 立即清空，并为 personal 端步骤 1 副本生成 DELETED_LOCAL 墓碑与 DELETE outbox
            clock.current += 1000L
            val restored = events.restoreRemoteVersion(event.id)!!
            assertEquals(work.id, restored.calendarId)
            assertEquals(sourceHref, restored.remoteHref)
            assertEquals(editedEtag, restored.etag)
            assertEquals("edited-elsewhere-9002", restored.summary)
            assertEquals(editedIcs, restored.icalendarData)
            assertEquals(SyncStatus.CLEAN, restored.syncStatus)
            assertNull(restored.lastError)
            assertNull(outbox.get(event.id))
            assertTrue(events.listByCalendar(personal.id).isEmpty())
            val tombstone = events.listByCalendar(personal.id, includeDeleted = true).single()
            assertEquals(SyncStatus.DELETED_LOCAL, tombstone.syncStatus)
            assertEquals(personalHref, tombstone.remoteHref)
            val deleteOp = outbox.get(tombstone.id)!!
            assertEquals(OutboxOpKind.DELETE, deleteOp.opKind)
            assertEquals(personalHref, deleteOp.oldRemoteHref)

            // 墓碑清理前再尝试搬回 personal 被拒绝；若此时 personal 副本也被修改导致墓碑 DELETE 遇 412 落 ERROR（仍保留指向 work 源端的探测门禁），
            // A → B 依然必须被目标墓碑拦截（不得提前解除保护而在后续撞唯一约束）
            val blocked = assertThrows(IllegalStateException::class.java) { events.move(restored.id, personal.id) }
            assertEquals("目标日历有待删除的同名日程，请先同步完成清理", blocked.message)

            fake.putResource("/user/personal/", "single-9002.ics", originalIcs.replace("SUMMARY:single-9002", "SUMMARY:personal-edited"))
            fake.clearLog()
            val tombstoneConflict = sync()
            // 本轮同步在推送墓碑时遇 412 标为 ERROR（保留指向 work 的 sourceHref 探测门禁，work 游标仍保持 NULL 等待门禁解除后再拉 v3）
            assertEquals(1, tombstoneConflict.pushConflicts)
            assertNull(calendars.get(work.id)!!.ctag)
            assertNull(calendars.get(work.id)!!.syncToken)
            assertEquals(SyncStatus.CLEAN, events.get(restored.id)!!.syncStatus)
            val erroredTombstone = events.get(tombstone.id)!!
            assertEquals(SyncStatus.ERROR, erroredTombstone.syncStatus)
            assertNotNull(erroredTombstone.deletedAtMs)
            val retainedAfter412 = outbox.get(tombstone.id)!!
            assertEquals(OutboxOpKind.DELETE, retainedAfter412.opKind)
            assertEquals(sourceHref, retainedAfter412.targetHref)
            assertEquals(personalHref, retainedAfter412.oldRemoteHref)
            val blockedAfterError = assertThrows(IllegalStateException::class.java) { events.move(restored.id, personal.id) }
            assertEquals("目标日历有待删除的同名日程，请先同步完成清理", blockedAfterError.message)

            // 强制删除解决墓碑错误并同步：探测 work 仍存在后删掉 personal 冗余副本，同时将 work 的 v3 拉回本地
            events.resolveConflictKeepLocal(tombstone.id)
            fake.clearLog()
            val cleaned = sync()
            assertEquals(cleaned.errors.toString(), emptyList<String>(), cleaned.errors)
            assertEquals(1, cleaned.pushed)
            assertEquals("edited-v3-after-error", events.get(restored.id)!!.summary)
            assertEquals(v3.etag, events.get(restored.id)!!.etag)
            assertEquals(listOf("DELETE $personalHref"), writeRequests())
            assertNull(fake.resource("/user/personal/", "single-9002.ics"))
            assertEquals(v3Ics, fake.resource("/user/work/", "single-9002.ics")!!.ics)
            assertTrue(events.listByCalendar(personal.id, includeDeleted = true).isEmpty())
            assertEquals(listOf(restored.id), events.listByCalendar(work.id).map { it.id })
            assertEquals(SyncStatus.CLEAN, events.get(restored.id)!!.syncStatus)
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    @Test
    fun `场景 9d：主行与分离例外共迁遇主行源 DELETE 412 后，对主行选「还原远端版本」同事务把例外回迁源日历，不拆散系列`() {
        runBlocking {
            val fixture = seedRecurringPairInWork()
            val seriesRepo = DefaultSeriesRepository(db)
            val masterSourceEdited = fixture.master.icalendarData.replace("SUMMARY:${fixture.master.summary}", "SUMMARY:主行在源端被他人修改")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref) {
                    fake.putResource("/user/work/", "recur-8001.ics", masterSourceEdited)
                }
                null
            }
            movePairToPersonal(fixture)
            val round1 = sync()
            fake.beforeProcessing = null
            // 第 1 轮：例外两侧（PUT personal + DELETE work）完成，成为 CLEAN；主行 PUT personal 成功，但 DELETE work 得 412 落 ERROR
            assertEquals(1, round1.pushed)
            assertEquals(1, round1.pushConflicts)
            assertEquals(SyncStatus.ERROR, events.get(fixture.master.id)!!.syncStatus)
            assertTrue(outbox.get(fixture.master.id)!!.isMoveCleanupOnly)
            assertEquals(SyncStatus.CLEAN, events.get(fixture.exception.id)!!.syncStatus)
            assertEquals(fixture.personal.id, events.get(fixture.exception.id)!!.calendarId)

            // 还原主行远端版本：主行回 work，personal 下同一系列的分离例外同时排 MOVE(personal → work)，且为主行 personal 副本落墓碑
            clock.current += 1000L
            val restoredMaster = events.restoreRemoteVersion(fixture.master.id)!!
            assertEquals(fixture.work.id, restoredMaster.calendarId)
            assertEquals(masterSourceHref, restoredMaster.remoteHref)
            assertEquals("主行在源端被他人修改", restoredMaster.summary)
            assertEquals(SyncStatus.CLEAN, restoredMaster.syncStatus)
            val movedBackException = events.get(fixture.exception.id)!!
            assertEquals(fixture.work.id, movedBackException.calendarId)
            assertEquals(SyncStatus.MODIFIED_LOCAL, movedBackException.syncStatus)
            val exceptionMoveOp = outbox.get(fixture.exception.id)!!
            assertEquals(OutboxOpKind.MOVE, exceptionMoveOp.opKind)
            assertEquals(fixture.work.id, exceptionMoveOp.targetCalendarId)
            assertEquals(exceptionSourceHref, exceptionMoveOp.targetHref)

            // 同步收敛：work 恢复完整主行 + 分离例外，personal 完全清空，第 3 个槽位仍由例外 15 点覆盖
            fake.clearLog()
            val settled = sync()
            assertEquals(settled.errors.toString(), emptyList<String>(), settled.errors)
            assertTrue(events.listByCalendar(fixture.personal.id, includeDeleted = true).isEmpty())
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(setOf(fixture.master.id, fixture.exception.id), events.listByCalendar(fixture.work.id).map { it.id }.toSet())
            assertEquals(recurrenceStarts, occurrenceStarts(fixture.work.id, seriesRepo))
            assertTrue(occurrenceStarts(fixture.personal.id, seriesRepo).isEmpty())
        }
    }

    @Test
    fun `场景 9e：MOVE 步骤 1 在途 PUT 返回前改往第三个日历，响应抵达后不绑定错日历也不早删源资源，随后迁移收敛`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            val sourceHref = "/user/work/single-9003.ics"
            val personalHref = "/user/personal/single-9003.ics"
            val archiveHref = "/user/archive/single-9003.ics"
            val ics = singleEventResource("single-9003", "DTSTART;TZID=Asia/Shanghai:20260612T090000", "DTEND;TZID=Asia/Shanghai:20260612T100000")
            fake.putResource("/user/work/", "single-9003.ics", ics)
            assertEquals(1, sync().pulledInserted)
            val event = events.listByCalendar(work.id).single()

            // A(work) → B(personal)：当步骤 1 的 PUT /personal/single-9003.ics 正在路上（FakeRadicale 处理前）用户改移至 C(archive)
            events.move(event.id, personal.id)
            var triggered = false
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == personalHref && !triggered) {
                    triggered = true
                    clock.current += 1000L
                    events.move(event.id, archive.id)
                }
                null
            }
            fake.clearLog()
            val round1 = sync()
            fake.beforeProcessing = null
            assertTrue(triggered)
            assertEquals(round1.errors.toString(), emptyList<String>(), round1.errors)
            // 响应返回后绝不把 personalHref 绑定给 archive 行，也绝不能发 DELETE work；B 端意外落盘的副本记入墓碑待删
            assertEquals(listOf("PUT $personalHref"), writeRequests())
            assertTrue(fake.requests("DELETE").isEmpty())
            val afterRound1 = events.get(event.id)!!
            assertEquals(archive.id, afterRound1.calendarId)
            assertEquals(sourceHref, afterRound1.remoteHref)
            assertEquals(SyncStatus.MODIFIED_LOCAL, afterRound1.syncStatus)
            val archiveMoveOp = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, archiveMoveOp.opKind)
            assertFalse(archiveMoveOp.isMoveCleanupOnly)
            assertEquals(archive.id, archiveMoveOp.targetCalendarId)
            assertEquals(archiveHref, archiveMoveOp.targetHref)
            assertEquals(work.id, archiveMoveOp.oldCalendarId)
            assertEquals(sourceHref, archiveMoveOp.oldRemoteHref)
            assertNotNull(fake.resource("/user/work/", "single-9003.ics"))
            assertNotNull(fake.resource("/user/personal/", "single-9003.ics"))
            val staleB = events.listByCalendar(personal.id, includeDeleted = true).single()
            assertEquals(SyncStatus.DELETED_LOCAL, staleB.syncStatus)
            assertEquals(personalHref, staleB.remoteHref)

            // 下一轮同步：向 archive 推送并清理 work，同时清理 personal 多余副本
            fake.clearLog()
            val round2 = sync()
            assertEquals(round2.errors.toString(), emptyList<String>(), round2.errors)
            assertEquals(2, round2.pushed)
            assertNull(fake.resource("/user/work/", "single-9003.ics"))
            assertNull(fake.resource("/user/personal/", "single-9003.ics"))
            assertNotNull(fake.resource("/user/archive/", "single-9003.ics"))
            assertTrue(events.listByCalendar(work.id, includeDeleted = true).isEmpty())
            assertTrue(events.listByCalendar(personal.id, includeDeleted = true).isEmpty())
            val finalRow = events.get(event.id)!!
            assertEquals(archive.id, finalRow.calendarId)
            assertEquals(archiveHref, finalRow.remoteHref)
            assertEquals(SyncStatus.CLEAN, finalRow.syncStatus)
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    @Test
    fun `场景 9f：A 移 B 在途 PUT 期间改到 C 且 B 返回 403，不得把 C 标错或清除 C 的 outbox，下轮直接收敛到 C`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            val sourceHref = "/user/work/single-9004.ics"
            val personalHref = "/user/personal/single-9004.ics"
            val archiveHref = "/user/archive/single-9004.ics"
            val ics = singleEventResource("single-9004", "DTSTART;TZID=Asia/Shanghai:20260613T090000", "DTEND;TZID=Asia/Shanghai:20260613T100000")
            fake.putResource("/user/work/", "single-9004.ics", ics)
            assertEquals(1, sync().pulledInserted)
            val event = events.listByCalendar(work.id).single()

            events.move(event.id, personal.id)
            var injected = false
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == personalHref && !injected) {
                    injected = true
                    clock.current += 1000L
                    events.move(event.id, archive.id)
                    MockResponse().setResponseCode(403)
                } else null
            }
            fake.clearLog()
            sync()
            fake.beforeProcessing = null
            assertTrue(injected)
            // C 的行状态与 MOVE(A → C) 必须完整保留，不得因 B 返回 403 被标成 ERROR 或丢掉目标 C 退回 B
            val afterFirst = events.get(event.id)!!
            assertEquals(archive.id, afterFirst.calendarId)
            assertEquals(sourceHref, afterFirst.remoteHref)
            assertEquals(SyncStatus.MODIFIED_LOCAL, afterFirst.syncStatus)
            val op = outbox.get(event.id)!!
            assertEquals(OutboxOpKind.MOVE, op.opKind)
            assertEquals(archive.id, op.targetCalendarId)
            assertEquals(archiveHref, op.targetHref)

            // 撤掉注入后直接同步：向 archive 上传并清理 work；personal 无残留，B 的试探墓碑因 404 自动蒸发
            fake.clearLog()
            val round2 = sync()
            assertEquals(round2.errors.toString(), emptyList<String>(), round2.errors)
            assertNull(fake.resource("/user/work/", "single-9004.ics"))
            assertNull(fake.resource("/user/personal/", "single-9004.ics"))
            assertNotNull(fake.resource("/user/archive/", "single-9004.ics"))
            assertEquals(archiveHref, events.get(event.id)!!.remoteHref)
            assertEquals(SyncStatus.CLEAN, events.get(event.id)!!.syncStatus)
            assertTrue(events.listByCalendar(work.id, includeDeleted = true).isEmpty())
            assertTrue(events.listByCalendar(personal.id, includeDeleted = true).isEmpty())
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    @Test
    fun `场景 9g：A 移 B 在途 PUT 已写入 B 但丢弃响应且同时改到 C，下轮向 C 收敛、B 上未能确认归属的副本保留待人工核对`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            val personalHref = "/user/personal/single-9005.ics"
            val archiveHref = "/user/archive/single-9005.ics"
            val ics = singleEventResource("single-9005", "DTSTART;TZID=Asia/Shanghai:20260614T090000", "DTEND;TZID=Asia/Shanghai:20260614T100000")
            fake.putResource("/user/work/", "single-9005.ics", ics)
            assertEquals(1, sync().pulledInserted)
            val event = events.listByCalendar(work.id).single()

            events.move(event.id, personal.id)
            var switched = false
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == personalHref && !switched) {
                    switched = true
                    clock.current += 1000L
                    events.move(event.id, archive.id)
                }
                null
            }
            var dropped = false
            fake.beforeResponse = { request ->
                if (request.method == "PUT" && request.path == personalHref && !dropped) {
                    dropped = true
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(switched && dropped)
            // personal 服务器端已被写入，本地已为 personal 生成试探清理墓碑，archive 意图完整保留（不退避阻塞）
            assertNotNull(fake.resource("/user/personal/", "single-9005.ics"))
            assertEquals(archive.id, events.get(event.id)!!.calendarId)

            val round2 = sync()
            // Round 30 契约（r30-spec.md Q1 第 3 条「未知记录可产生只读探测待办；已确认的同路径、同版本记录才能派生自动清理许可……同正文也不能自行升级为可删」，
            // 以及 Q2 表第 2 行「MOVE 到新路径……只有预记账 / 503 / 本次 412 ⇒ 只可探测」）：B 上那次写入的结果未知（响应丢失），同正文不能自行升级为可删——
            // 源 A 照常清理、C 照常收敛，B 上的副本保留；同步本身没有出错，只留一条「待人工核对归属」的提示。
            // 旧断言（Round 29 及之前）要求下一轮向 C 收敛时顺带清掉 B 上的孤儿副本，按上述两条裁决改写
            assertTrue(round2.errors.toString(), round2.errors.isEmpty())
            assertTrue(round2.issues.any { it.message == "服务器上留有一份未能确认归属的本事件副本，未删除，待人工核对" })
            assertNull(fake.resource("/user/work/", "single-9005.ics"))
            assertNotNull(fake.resource("/user/personal/", "single-9005.ics"))
            assertNotNull(fake.resource("/user/archive/", "single-9005.ics"))
            // 拉取把 personal 上那份副本作为独立资源交给用户（它不是本行获确认的副本，探测墓碑不拦它）；
            // 用户核对后按普通删除处理它，探测墓碑随后因 404 自行结算
            val pullCheck = sync()
            assertTrue(pullCheck.errors.toString(), pullCheck.errors.isEmpty())
            val orphan = events.listByCalendar(personal.id).filter { it.uid == event.uid }
            assertEquals(1, orphan.size)
            assertEquals(SyncStatus.CLEAN, orphan.single().syncStatus)
            events.delete(orphan.single().id)
            val removed = sync()
            assertTrue(removed.errors.toString(), removed.errors.isEmpty())
            assertNull(fake.resource("/user/personal/", "single-9005.ics"))
            val settled = sync()
            assertTrue(settled.errors.toString(), settled.errors.isEmpty())
            assertTrue(events.listByCalendar(personal.id, includeDeleted = true).isEmpty())
            assertTrue(events.listByCalendar(work.id, includeDeleted = true).isEmpty())
            assertEquals(archiveHref, events.get(event.id)!!.remoteHref)
            assertEquals(SyncStatus.CLEAN, events.get(event.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9h：源日历 REPORT 与并发「还原远端版本」交错时不覆写清空的游标，下轮普通同步拉回最新 v3`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val sourceHref = "/user/work/single-9006.ics"
            val originalIcs = singleEventResource("single-9006", "DTSTART;TZID=Asia/Shanghai:20260615T090000", "DTEND;TZID=Asia/Shanghai:20260615T100000")
            fake.putResource("/user/work/", "single-9006.ics", originalIcs)
            assertEquals(1, sync().pulledInserted)
            val event = events.listByCalendar(work.id).single()

            val v2Ics = originalIcs.replace("SUMMARY:single-9006", "SUMMARY:version-v2")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == sourceHref) fake.putResource("/user/work/", "single-9006.ics", v2Ics)
                null
            }
            events.move(event.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null

            // 远端再更新为 v3，并在对 work 发 REPORT 拉取期间触发 restoreRemoteVersion（并发释放 owned 与清空游标）
            val v3Ics = originalIcs.replace("SUMMARY:single-9006", "SUMMARY:version-v3")
            val v3 = fake.putResource("/user/work/", "single-9006.ics", v3Ics)
            var restoredDuringReport = false
            fake.beforeProcessing = { request ->
                if (request.method == "REPORT" && request.path == "/user/work/" && !restoredDuringReport) {
                    restoredDuringReport = true
                    clock.current += 1000L
                    events.restoreRemoteVersion(event.id)
                }
                null
            }
            val interleaved = sync()
            fake.beforeProcessing = null
            assertTrue(restoredDuringReport)
            assertEquals(interleaved.errors.toString(), emptyList<String>(), interleaved.errors)
            // 本轮 REPORT 虽跳过 owned 的 work/single-9006，但检测到并发释放后保留了空的游标，不推进为新 ctag/token
            val calAfterInterleaved = calendars.get(work.id)!!
            assertNull(calAfterInterleaved.ctag)
            assertNull(calAfterInterleaved.syncToken)
            assertEquals("version-v2", events.get(event.id)!!.summary)

            // 下一轮普通同步（不传 forceFullPull）不得按 ctag 跳过 work，必须拉回最新 v3
            val settled = sync()
            assertEquals(settled.errors.toString(), emptyList<String>(), settled.errors)
            assertEquals(0, settled.skippedByCtag)
            val refreshed = events.get(event.id)!!
            assertEquals("version-v3", refreshed.summary)
            assertEquals(v3.etag, refreshed.etag)
            assertEquals(SyncStatus.CLEAN, refreshed.syncStatus)
        }
    }

    @Test
    fun `场景 9i：系列还原遇例外回迁 PUT 503 暂缓主行墓碑删除不拆散系列，且双行同遇源 DELETE 412 可从任一行整体还原`() {
        runBlocking {
            val fixture = seedRecurringPairInWork()
            val seriesRepo = DefaultSeriesRepository(db)
            val masterSourceEdited = fixture.master.icalendarData.replace("SUMMARY:${fixture.master.summary}", "SUMMARY:双冲突主行A")
            val exSourceEdited = fixture.exception.icalendarData.replace("SUMMARY:${fixture.exception.summary}", "SUMMARY:双冲突例外A")
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref -> fake.putResource("/user/work/", "recur-8001.ics", masterSourceEdited)
                    request.method == "DELETE" && request.path == exceptionSourceHref -> fake.putResource("/user/work/", "recur-8001-ex1.ics", exSourceEdited)
                }
                null
            }
            movePairToPersonal(fixture)
            val round1 = sync()
            fake.beforeProcessing = null
            assertEquals(2, round1.pushConflicts)
            assertEquals(SyncStatus.ERROR, events.get(fixture.master.id)!!.syncStatus)
            assertEquals(SyncStatus.ERROR, events.get(fixture.exception.id)!!.syncStatus)

            // 从主行（或例外）还原均不被兄弟互阻：同事务把主行与例外一并还回 work 并为两者在 personal 落待删墓碑
            clock.current += 1000L
            val restoredMaster = events.restoreRemoteVersion(fixture.master.id)!!
            assertEquals(fixture.work.id, restoredMaster.calendarId)
            assertEquals("双冲突主行A", restoredMaster.summary)
            assertEquals(SyncStatus.CLEAN, restoredMaster.syncStatus)
            val restoredEx = events.get(fixture.exception.id)!!
            assertEquals(fixture.work.id, restoredEx.calendarId)
            assertEquals("双冲突例外A", restoredEx.summary)
            assertEquals(SyncStatus.CLEAN, restoredEx.syncStatus)

            // 推净本轮双还原的 personal 墓碑，准备复用最新 ETag/ICS 的主行与例外对验证 503 暂缓
            val cleanedBoth = sync()
            assertEquals(cleanedBoth.errors.toString(), emptyList<String>(), cleanedBoth.errors)
            assertTrue(events.listByCalendar(fixture.personal.id, includeDeleted = true).isEmpty())
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            assertEquals(2, fake.resourceCount("/user/work/"))

            // 接着验证：9d 情形下主行还回 work、例外在 personal 回迁 work，若例外 PUT /work/... 返回 503，
            // 主行的 personal 墓碑必须暂缓删除（personal 下主行不得提前被删）；503 消失并推过后两人一起回 work
            val refreshedPair = RecurringPairFixture(
                fixture.work, fixture.personal,
                events.get(fixture.master.id)!!, events.get(fixture.exception.id)!!,
            )
            val thirdMasterEdit = refreshedPair.master.icalendarData.replace("SUMMARY:${refreshedPair.master.summary}", "SUMMARY:再冲突主行A")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref) fake.putResource("/user/work/", "recur-8001.ics", thirdMasterEdit)
                null
            }
            movePairToPersonal(refreshedPair)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            clock.current += 1000L
            events.restoreRemoteVersion(fixture.master.id)
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == exceptionSourceHref) MockResponse().setResponseCode(503) else null
            }
            fake.clearLog()
            val blockedBy503 = sync()
            fake.beforeProcessing = null
            assertEquals(1, blockedBy503.pushRetrying)
            assertEquals(0, blockedBy503.pushed)
            assertTrue(fake.requests("DELETE").isEmpty())
            // personal 端主行仍完整保留，未被提前删除！
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNotNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))

            clock.current += 120_000L
            val recovered = sync()
            assertEquals(recovered.errors.toString(), emptyList<String>(), recovered.errors)
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            assertTrue(events.listByCalendar(fixture.personal.id, includeDeleted = true).isEmpty())
            assertEquals(recurrenceStarts, occurrenceStarts(fixture.work.id, seriesRepo))
        }
    }

    @Test
    fun `场景 9j：试探墓碑因无 ETag PUT 遇异物顶替时不误删异物，且清游标后立刻拉回 B 端异物；改标题 CLEAN 兄弟还原用 null ETag 覆盖回源版`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            val personalHref = "/user/personal/single-9007.ics"
            val archiveHref = "/user/archive/single-9007.ics"
            val ics = singleEventResource("single-9007", "DTSTART;TZID=Asia/Shanghai:20260616T090000", "DTEND;TZID=Asia/Shanghai:20260616T100000")
            fake.putResource("/user/work/", "single-9007.ics", ics)
            assertEquals(1, sync().pulledInserted)
            val event = events.listByCalendar(work.id).single()

            // A → B 在途改往 C 且 B 的 201 省略 ETag：随后在回查（首个 GET）前 B 副本被他人删掉并由另一 UID 异物占据
            fake.omitEtagOnPut = true
            events.move(event.id, personal.id)
            val occupantIcs = singleEventResource("foreign-9007", "DTSTART;TZID=Asia/Shanghai:20260616T140000", "DTEND;TZID=Asia/Shanghai:20260616T150000")
            var replacedBeforeLookup = false
            fake.beforeProcessing = { request ->
                when {
                    request.method == "PUT" && request.path == personalHref -> {
                        clock.current += 1000L
                        events.move(event.id, archive.id)
                    }
                    request.method == "GET" && request.path == personalHref && !replacedBeforeLookup -> {
                        replacedBeforeLookup = true
                        fake.putResource("/user/personal/", "single-9007.ics", occupantIcs)
                    }
                }
                null
            }
            val round1 = sync()
            fake.beforeProcessing = null
            fake.omitEtagOnPut = false
            assertTrue(replacedBeforeLookup)
            assertEquals(round1.errors.toString(), emptyList<String>(), round1.errors)
            // personal 试探墓碑绝不记录异物的 ETag：必须保留 etag = null 走下一轮 GET 校验
            val tombstone = events.listByCalendar(personal.id, includeDeleted = true).single()
            assertEquals(SyncStatus.DELETED_LOCAL, tombstone.syncStatus)
            assertNull(tombstone.etag)

            // 第 2 轮：墓碑 GET 发现异物 UID 不匹配，绝不发 DELETE 误删异物；且清空 personal 游标在本轮立刻把异物拉入本地！
            fake.clearLog()
            val round2 = sync()
            assertEquals(round2.errors.toString(), emptyList<String>(), round2.errors)
            assertFalse(fake.requests("DELETE").any { it.path == personalHref })
            assertEquals(occupantIcs, fake.resource("/user/personal/", "single-9007.ics")!!.ics)
            assertEquals(listOf("foreign-9007"), events.listByCalendar(personal.id).map { it.uid })
            assertEquals(listOf(archiveHref), listOfNotNull(events.get(event.id)!!.remoteHref))
            assertEquals(SyncStatus.CLEAN, events.get(event.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9j 附：无 ETag PUT 后的较晚配对 PROPFIND 换版窗口绝不保存中间版标签，服务器回正后才以配对强标签推进`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val href = "/user/work/pair-9012.ics"
            fake.putResource(
                "/user/work/", "pair-9012.ics",
                singleEventResource("pair-9012", "DTSTART;TZID=Asia/Shanghai:20260618T090000", "DTEND;TZID=Asia/Shanghai:20260618T100000"),
            )
            assertEquals(1, sync().pulledInserted)
            val row = events.listByCalendar(work.id).single()
            fun pairedPropfind(body: String, tag: String): MockResponse {
                val escaped = body.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                return MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml; charset=utf-8").setBody(
                    "<d:multistatus xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">" +
                        "<d:response><d:href>$href</d:href><d:propstat><d:prop>" +
                        "<d:getetag>\"$tag\"</d:getetag><c:calendar-data>$escaped</c:calendar-data>" +
                        "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>",
                )
            }

            // A → B → A：条件 PUT 得 412 后，两次回查 GET 都读到同一份正文 A，较晚的配对 PROPFIND 却读到中间版 B（标签 mid-version-tag）。
            // 中间标签绝不保存：本次确认先清空旧标签；服务器随后换回 A（final-version-tag）后，下一次编辑以该强标签精确条件 PUT 推进。
            val edited = events.update(row.id, draftOf(row, editor, shanghai).copy(summary = "ABA 配对本地稿")).icalendarData
            val intermediate = edited.replace("SUMMARY:ABA 配对本地稿", "SUMMARY:中间版本待换出")
            val server = fake.resource("/user/work/", "pair-9012.ics")!!
            server.ics = edited
            server.etag = "server-new-tag"
            fake.omitEtagOnGet = true
            var pairingPropfind = 0
            fake.beforeProcessing = { request ->
                when {
                    request.method == "PROPFIND" && request.path == href -> {
                        pairingPropfind += 1
                        pairedPropfind(intermediate, "mid-version-tag")
                    }
                    else -> null
                }
            }
            fake.clearLog()
            val round1 = sync()
            fake.beforeProcessing = null
            fake.omitEtagOnGet = false
            val pairingRequests = fake.requestLog.filter { it.path == href && it.method in setOf("PUT", "GET", "PROPFIND") }
            val propfindIndex = pairingRequests.indexOfFirst { it.method == "PROPFIND" }
            assertTrue("必须读到配对 PROPFIND", propfindIndex >= 0)
            val pairingSequence = pairingRequests.take(propfindIndex + 1).map { it.method }
            assertEquals(listOf("PUT", "GET", "GET", "PROPFIND"), pairingSequence)
            assertEquals(1, pairingPropfind)
            assertEquals(round1.errors.toString(), emptyList<String>(), round1.errors)
            // Round 30 修复轮 3（任务书 §3.2）：1 次待办恰好就是那 1 次 PUT 成功，没有任何退避
            assertEquals(1, round1.pushed)
            assertEquals(0, round1.pushRetrying)
            assertEquals(0, round1.pushConflicts)
            assertEquals(0, round1.pushErrors)
            assertEquals(edited, fake.resource("/user/work/", "pair-9012.ics")!!.ics)
            val row1 = events.get(row.id)!!
            assertEquals(SyncStatus.CLEAN, row1.syncStatus)
            assertNull(row1.etag)
            assertFalse(events.isPairedTag(row.id, href, "mid-version-tag"))

            // 服务器回正为 A（标签 final-version-tag）：后续编辑以该强标签发精确条件 PUT 推进，绝未使用中间版标签
            server.ics = edited
            server.etag = "final-version-tag"
            fake.clearLog()
            events.update(row.id, draftOf(row1, editor, shanghai).copy(summary = "配对标签后续编辑"))
            val round2 = sync()
            assertEquals(round2.errors.toString(), emptyList<String>(), round2.errors)
            val puts = fake.requests("PUT").filter { it.path == href }
            assertEquals(1, puts.size)
            assertEquals("final-version-tag", puts.single().getHeader("If-Match")?.let(EtagNormalizer::normalize))
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match")?.contains("mid-version-tag") == true })
            assertTrue(fake.resource("/user/work/", "pair-9012.ics")!!.ics.contains("SUMMARY:配对标签后续编辑"))
        }
    }

    @Test
    fun `场景 9k：在途改标题兄弟遇并发源 DELETE 还原绝不丢失唯一主资源，无并发删源时也用 null ETag 拉回源端真本`() {
        runBlocking {
            val fixture = seedRecurringPairInWork()
            val exSourceEdited = fixture.exception.icalendarData.replace("SUMMARY:${fixture.exception.summary}", "SUMMARY:例外源改动")
            val masterTitleDraft = draftOf(events.get(fixture.master.id)!!, editor, shanghai, preserveOriginalAlarms = true)
                .copy(summary = "主行搬家期间改名", location = "新地点")
            events.move(fixture.master.id, fixture.personal.id)
            events.update(fixture.master.id, masterTitleDraft)
            // 第 1 轮：主行清理态 503；例外源 DELETE 得 412 落 ERROR
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    request.method == "DELETE" && request.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", exSourceEdited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            // 先在不删源端（非并发）下还原例外：主行本地切回 work 后 ETag 必须为 null（绝不能用 B 改过的内容 + A 旧 ETag 标 CLEAN 短路拉取），
            // 同步后立即把 work 上的真标题覆盖回本地
            val beforeMasterSummary = fixture.master.summary
            clock.current += 1000L
            events.restoreRemoteVersion(fixture.exception.id)
            assertNull(events.get(fixture.master.id)!!.etag)
            val pulledTrue = sync()
            assertEquals(pulledTrue.errors.toString(), emptyList<String>(), pulledTrue.errors)
            assertEquals(beforeMasterSummary, events.get(fixture.master.id)!!.summary)
            assertEquals(SyncStatus.CLEAN, events.get(fixture.master.id)!!.syncStatus)
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))

            // 接着验证：若重演时主行在途 DELETE work 在服务端处理前一刻并发点还原，绝不两头丢件
            val refreshed = RecurringPairFixture(
                fixture.work, fixture.personal,
                events.get(fixture.master.id)!!, events.get(fixture.exception.id)!!,
            )
            val exSecondEdit = refreshed.exception.icalendarData.replace("SUMMARY:${refreshed.exception.summary}", "SUMMARY:例外源二改")
            events.move(refreshed.master.id, fixture.personal.id)
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    request.method == "DELETE" && request.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", exSecondEdit)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            clock.current += 120_000L
            var restoredInFlight = false
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref && !restoredInFlight) {
                    restoredInFlight = true
                    clock.current += 1000L
                    events.restoreRemoteVersion(refreshed.exception.id)
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(restoredInFlight)
            // 因在途 DELETE 删掉了 work/recur-8001.ics，acknowledgeMoveStep2 原子切回 MOVE(personal → work) 保留唯一备份
            clock.current += 1000L
            val settled = sync()
            assertEquals(settled.errors.toString(), emptyList<String>(), settled.errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNotNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            assertEquals(setOf(refreshed.master.id, refreshed.exception.id), events.listByCalendar(refreshed.work.id).map { it.id }.toSet())
            assertEquals("例外源二改", events.get(refreshed.exception.id)!!.summary)
        }
    }

    @Test
    fun `场景 9l：源 DELETE 遇 503 响应丢失及还原后改标题不丢件，在途 UPDATE 转 MOVE、带空格 UID 与发现阶段均守恒`() {
        runBlocking {
            // 1. 在途 UPDATE A 改移 C 且旧 PUT /A 返回 403/503/412 时，绝不覆写或丢失 MOVE(A→C)
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            val ics = singleEventResource("single-9008", "DTSTART;TZID=Asia/Shanghai:20260617T090000", "DTEND;TZID=Asia/Shanghai:20260617T100000")
            fake.putResource("/user/work/", "single-9008.ics", ics)
            assertEquals(1, sync().pulledInserted)
            val single = events.listByCalendar(work.id).single()

            events.update(single.id, draftOf(single, editor, shanghai).copy(summary = "同历编辑"))
            var switchedDuringUpdate = false
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == "/user/work/single-9008.ics" && !switchedDuringUpdate) {
                    switchedDuringUpdate = true
                    clock.current += 1000L
                    events.move(single.id, archive.id)
                    MockResponse().setResponseCode(403)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(switchedDuringUpdate)
            assertEquals(archive.id, events.get(single.id)!!.calendarId)
            assertEquals(OutboxOpKind.MOVE, outbox.get(single.id)!!.opKind)
            assertEquals(archive.id, outbox.get(single.id)!!.targetCalendarId)

            val movedC = sync()
            assertEquals(movedC.errors.toString(), emptyList<String>(), movedC.errors)
            assertNull(fake.resource("/user/work/", "single-9008.ics"))
            assertNotNull(fake.resource("/user/archive/", "single-9008.ics"))
            assertEquals(SyncStatus.CLEAN, events.get(single.id)!!.syncStatus)

            // 2. 带内部空格的 UID 在途从 personal 改到 archive：personal 试探墓碑仍持有提交凭证（发出 GET 后按 If-Match 或 404 退出，绝不无条件裸 DELETE）
            val spacedUid = "space uid 9008@test"
            val spacedIcs = singleEventResource(spacedUid, "DTSTART;TZID=Asia/Shanghai:20260618T090000", "DTEND;TZID=Asia/Shanghai:20260618T100000")
            fake.putResource("/user/work/", "space%20uid%209008@test.ics", spacedIcs)
            assertEquals(1, sync().pulledInserted)
            val spacedRow = events.listByCalendar(work.id).single()
            events.move(spacedRow.id, personal.id)
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == "/user/personal/space%20uid%209008@test.ics") {
                    clock.current += 1000L
                    events.move(spacedRow.id, archive.id)
                }
                null
            }
            fake.beforeResponse = { request ->
                if (request.method == "PUT" && request.path == "/user/personal/space%20uid%209008@test.ics") {
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            val personalSpaceHref = "/user/personal/space%20uid%209008@test.ics"
            val tomb = events.listByCalendar(personal.id, includeDeleted = true).single { it.deletedAtMs != null }
            // Round 30 契约（r30-spec.md Q1 第 3 条「未知记录可产生只读探测待办……探测墓碑要保留来源与尝试身份，同正文也不能自行升级为可删」，
            // Q2 表第 2 行「MOVE 到新路径……只可探测」）：这次写入的结果未知——墓碑放开 personal 那条路径，拉取把路径上的副本作为独立资源交给用户；
            // 来源与尝试身份留在 outbox 的 old_remote_href 与尝试表里，墓碑上留下的是「未知的尝试」，只供只读探测，不是可删除的授权。
            // 旧断言（Round 29 及之前）要求墓碑继续持有 remote_href 并凭同正文授权 If-Match DELETE，按上述裁决改写
            assertNull(tomb.remoteHref)
            assertEquals(personalSpaceHref, outbox.get(tomb.id)!!.oldRemoteHref)
            assertEquals(SyncStatus.CLEAN, events.listByCalendar(personal.id).single { it.uid == spacedUid }.syncStatus)
            assertNotNull(outbox.putSubmissionRecord(tomb.id))
            assertNull(outbox.putSubmission(tomb.id))
            val unknownAttempt = outbox.putAttemptsAt(tomb.id, personalSpaceHref).single()
            assertEquals(PutResult.UNKNOWN, unknownAttempt.result)
            assertEquals(OutboxOpKind.MOVE, unknownAttempt.opKind)
            fake.clearLog()
            val cleanedSpace = sync()
            // 结果未知的新路径写入不能授权删除：archive 照常收敛，personal 上那份副本保留并报告待人工核对（用户可按普通删除处理它）
            assertTrue(cleanedSpace.errors.toString(), cleanedSpace.errors.isEmpty())
            assertTrue(cleanedSpace.issues.any { it.message == "服务器上留有一份未能确认归属的本事件副本，未删除，待人工核对" })
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/space%20uid%209008@test.ics" })
            assertNotNull(fake.resource("/user/personal/", "space%20uid%209008@test.ics"))
            assertNotNull(fake.resource("/user/archive/", "space%20uid%209008@test.ics"))

            // 3. 源 DELETE 已生效但响应被替换为 503 + 并发还原：探测 404 后通过 MOVE(personal → work) 救回唯一主行；
            //    以及「还原后立即重编辑标题」后再收到迟到 204，同样保住主行与新标题并收敛到 work
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val mRow = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val exRow = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            val exEdited = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:例外源改")

            events.move(mRow.id, personal.id)
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    request.method == "DELETE" && request.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", exEdited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            // Round 2：主行 DELETE work 处理前触发还原，且 FakeRadicale 删完 work 后把 204 替换成 503；
            // 同步线程在发现阶段也不得写回旧 ctag/syncToken
            clock.current += 120_000L
            var restoredPreempted = false
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref && !restoredPreempted) {
                    restoredPreempted = true
                    clock.current += 1000L
                    events.restoreRemoteVersion(exRow.id)
                }
                null
            }
            var forged503 = false
            fake.beforeResponse = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref && !forged503) {
                    forged503 = true
                    MockResponse().setResponseCode(503)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(restoredPreempted && forged503)

            // 下一轮从 personal 迁回 work，两处都不得丢主资源
            clock.current += 1000L
            val savedMaster = sync()
            assertEquals(savedMaster.errors.toString(), emptyList<String>(), savedMaster.errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNotNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))

            // 重演：还原后、迟到 204 返回前再在 work 改一次主行标题，并校验发现阶段期间还原不覆写游标
            val mFresh = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val exFresh = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            val exEdited2 = exFresh.icalendarData.replace("SUMMARY:${exFresh.summary}", "SUMMARY:例外二改")
            events.move(mFresh.id, personal.id)
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    request.method == "DELETE" && request.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", exEdited2)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            clock.current += 120_000L
            var editedAfterRestore = false
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref && !editedAfterRestore) {
                    editedAfterRestore = true
                    clock.current += 1000L
                    events.restoreRemoteVersion(exFresh.id)
                    clock.current += 1000L
                    events.update(mFresh.id, draftOf(events.get(mFresh.id)!!, editor, shanghai).copy(summary = "还原后新标题"))
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(editedAfterRestore)
            val finalConverged = sync()
            assertEquals(finalConverged.errors.toString(), emptyList<String>(), finalConverged.errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertEquals("还原后新标题", events.get(mFresh.id)!!.summary)
            assertEquals(SyncStatus.CLEAN, events.get(mFresh.id)!!.syncStatus)
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))

            // 4. 发现阶段期间（PROPFIND /user/ 处理前）并发执行 restoreRemoteVersion：发现更新不得把旧 ctag/token 写回，当轮 Phase C 必须全量拉取源端 v3
            val discIcs = singleEventResource("disc-9009", "DTSTART;TZID=Asia/Shanghai:20260619T090000", "DTEND;TZID=Asia/Shanghai:20260619T100000")
            fake.putResource("/user/work/", "disc-9009.ics", discIcs)
            assertEquals(1, sync().pulledInserted)
            val discRow = events.listByCalendar(work.id).single { it.uid == "disc-9009" }
            val discV2 = discIcs.replace("SUMMARY:disc-9009", "SUMMARY:disc-v2")
            val discV3 = discIcs.replace("SUMMARY:disc-9009", "SUMMARY:disc-v3")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == "/user/work/disc-9009.ics") fake.putResource("/user/work/", "disc-9009.ics", discV2)
                null
            }
            events.move(discRow.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.putResource("/user/work/", "disc-9009.ics", discV3)
            var restoredDuringDiscovery = false
            fake.beforeProcessing = { request ->
                if (request.method == "PROPFIND" && request.path == "/user/" && !restoredDuringDiscovery) {
                    restoredDuringDiscovery = true
                    clock.current += 1000L
                    events.restoreRemoteVersion(discRow.id)
                }
                null
            }
            val discoverySync = sync()
            fake.beforeProcessing = null
            assertTrue(restoredDuringDiscovery)
            assertEquals(discoverySync.errors.toString(), emptyList<String>(), discoverySync.errors)
            assertEquals("disc-v3", events.get(discRow.id)!!.summary)
            assertEquals(SyncStatus.CLEAN, events.get(discRow.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9m：无 ETag 在途 PUT 转删除不误删异物、还原后立即改第三日历不被迟到 204 吞掉、503 探测异物仍救回且 UPDATE 断线不泄露退避`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. MOVE(work -> personal) 与 CREATE(personal) 的无 ETag PUT 201 在途被删除，回查（首个 GET）前被异物占坑：下轮均不得用异物 ETag 误删它
            fake.omitEtagOnPut = true
            val mvIcs = singleEventResource("move-del-9010", "DTSTART;TZID=Asia/Shanghai:20260620T090000", "DTEND;TZID=Asia/Shanghai:20260620T100000")
            fake.putResource("/user/work/", "move-del-9010.ics", mvIcs)
            assertEquals(1, sync().pulledInserted)
            val mvRow = events.listByCalendar(work.id).single { it.uid == "move-del-9010" }
            val foreignPersonal = singleEventResource("foreign-personal-9010", "DTSTART;TZID=Asia/Shanghai:20260620T110000", "DTEND;TZID=Asia/Shanghai:20260620T120000")
            val foreignCreate = singleEventResource("foreign-create-9010", "DTSTART;TZID=Asia/Shanghai:20260620T130000", "DTEND;TZID=Asia/Shanghai:20260620T140000")
            var deletedDuringMovePut = false
            var occupiedAfterMovePut = false
            events.move(mvRow.id, personal.id)
            fake.beforeProcessing = { request ->
                when {
                    request.method == "PUT" && request.path == "/user/personal/move-del-9010.ics" && !deletedDuringMovePut -> {
                        deletedDuringMovePut = true
                        clock.current += 1000L
                        events.delete(mvRow.id)
                    }
                    request.method == "GET" && request.path == "/user/personal/move-del-9010.ics" && !occupiedAfterMovePut -> {
                        occupiedAfterMovePut = true
                        fake.putResource("/user/personal/", "move-del-9010.ics", foreignPersonal)
                    }
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(deletedDuringMovePut && occupiedAfterMovePut)

            val createdRow = events.create(personal.id, draftOf(mvRow, editor, shanghai).copy(summary = "新建在途删除"))
            val createHref = "/user/personal/${createdRow.uid}.ics"
            var deletedDuringCreatePut = false
            var occupiedAfterCreatePut = false
            fake.beforeProcessing = { request ->
                when {
                    request.method == "PUT" && request.path == createHref && !deletedDuringCreatePut -> {
                        deletedDuringCreatePut = true
                        clock.current += 1000L
                        events.delete(createdRow.id)
                    }
                    request.method == "GET" && request.path == createHref && !occupiedAfterCreatePut -> {
                        occupiedAfterCreatePut = true
                        fake.putResource("/user/personal/", "${createdRow.uid}.ics", foreignCreate)
                    }
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            fake.omitEtagOnPut = false
            assertTrue(deletedDuringCreatePut && occupiedAfterCreatePut)

            fake.clearLog()
            val afterDeleteSync = sync()
            assertEquals(afterDeleteSync.errors.toString(), emptyList<String>(), afterDeleteSync.errors)
            assertNull(fake.resource("/user/work/", "move-del-9010.ics"))
            assertNotNull(fake.resource("/user/personal/", "move-del-9010.ics"))
            assertNotNull(fake.resource("/user/personal/", "${createdRow.uid}.ics"))
            assertTrue(events.listByCalendar(personal.id).any { it.uid == "foreign-personal-9010" })
            assertTrue(events.listByCalendar(personal.id).any { it.uid == "foreign-create-9010" })
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/move-del-9010.ics" || it.path == createHref })

            // 2. 在途 DELETE work 期间从例外行还原，紧接着把主行改往 archive（MOVE work→archive），再放行 204：不得吞掉新 MOVE
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val master = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            val exEdited = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:例外源改-9m")
            events.move(master.id, personal.id)
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    request.method == "DELETE" && request.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", exEdited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            clock.current += 120_000L
            var restoredThenMovedToArchive = false
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref && !restoredThenMovedToArchive) {
                    restoredThenMovedToArchive = true
                    clock.current += 1000L
                    events.restoreRemoteVersion(ex.id)
                    clock.current += 1000L
                    events.move(master.id, archive.id)
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(restoredThenMovedToArchive)
            assertEquals(archive.id, events.get(master.id)!!.calendarId)
            val redirectedMove = outbox.get(master.id)!!
            assertEquals(OutboxOpKind.MOVE, redirectedMove.opKind)
            assertEquals(archive.id, redirectedMove.targetCalendarId)
            assertEquals(personal.id, redirectedMove.oldCalendarId)
            assertEquals("/user/personal/recur-8001.ics", redirectedMove.oldRemoteHref)
            assertTrue(events.listByCalendar(personal.id, includeDeleted = true).none { it.remoteHref == "/user/personal/recur-8001.ics" && it.deletedAtMs != null })

            val movedThird = sync()
            assertEquals(movedThird.errors.toString(), emptyList<String>(), movedThird.errors)
            assertNotNull(fake.resource("/user/archive/", "recur-8001.ics"))
            assertNotNull(fake.resource("/user/archive/", "recur-8001-ex1.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            assertNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
            events.delete(master.id)
            events.delete(ex.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 3. 源 DELETE 已生效但返回 503 + 并发还原，补探 GET work 前被异物占据：仍救回 personal 备份，Phase C 导入异物而不误删唯一主资源
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m2 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex2 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            val ex2Edited = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:例外二改-9m")
            events.move(m2.id, personal.id)
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    request.method == "DELETE" && request.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", ex2Edited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            clock.current += 120_000L
            val occupantWork = singleEventResource("foreign-work-9010", "DTSTART;TZID=Asia/Shanghai:20260621T090000", "DTEND;TZID=Asia/Shanghai:20260621T100000")
            var restoredBefore503 = false
            var forged503 = false
            var foreignOccupiedBeforeProbe = false
            // Round 30 修复轮 2 起，源副本在 DELETE 发出之前就先 GET 预检：异物占坑必须发生在 DELETE 结果未知之后的探测读取之前，
            // 而不是预检读取之前（预检读到异物只会落冲突、不发 DELETE）；分离例外的还原仍在 DELETE 发出之时（断言的三件事与强度不变）
            fake.beforeProcessing = { request ->
                when {
                    request.method == "DELETE" && request.path == masterSourceHref && !restoredBefore503 -> {
                        restoredBefore503 = true
                        clock.current += 1000L
                        events.restoreRemoteVersion(ex2.id)
                    }
                    request.method == "GET" && request.path == masterSourceHref && restoredBefore503 && !foreignOccupiedBeforeProbe -> {
                        foreignOccupiedBeforeProbe = true
                        fake.putResource("/user/work/", "recur-8001.ics", occupantWork)
                    }
                }
                null
            }
            fake.beforeResponse = { request ->
                if (request.method == "DELETE" && request.path == masterSourceHref && !forged503) {
                    forged503 = true
                    MockResponse().setResponseCode(503)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(restoredBefore503 && forged503 && foreignOccupiedBeforeProbe)
            // personal 备份已救回为主行待搬运 MOVE，work 中的本行保持为我们的主行，绝不被异物覆盖或删除 personal 唯一副本
            val rescuedOutbox = outbox.get(m2.id)!!
            assertEquals(OutboxOpKind.MOVE, rescuedOutbox.opKind)
            assertEquals(personal.id, rescuedOutbox.oldCalendarId)
            assertEquals("recur-8001", events.get(m2.id)!!.uid)
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            events.move(m2.id, archive.id)
            assertEquals(emptyList<String>(), sync().errors)
            assertNotNull(fake.resource("/user/archive/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertTrue(events.listByCalendar(work.id).any { it.uid == "foreign-work-9010" })

            // 4. 在途 UPDATE(work) 遇网络断开并已改往 archive：catch 不得给 MOVE(work→archive) 记旧退避，无需推进时钟立刻同步即可完成搬迁
            val netIcs = singleEventResource("net-upd-9010", "DTSTART;TZID=Asia/Shanghai:20260622T090000", "DTEND;TZID=Asia/Shanghai:20260622T100000")
            fake.putResource("/user/work/", "net-upd-9010.ics", netIcs)
            assertEquals(1, sync().pulledInserted)
            val netRow = events.listByCalendar(work.id).single { it.uid == "net-upd-9010" }
            events.update(netRow.id, draftOf(netRow, editor, shanghai).copy(summary = "断线前改名"))
            var switchedDuringDisconnect = false
            fake.beforeProcessing = { request ->
                if (request.method == "PUT" && request.path == "/user/work/net-upd-9010.ics" && !switchedDuringDisconnect) {
                    switchedDuringDisconnect = true
                    clock.current += 1000L
                    events.move(netRow.id, archive.id)
                }
                null
            }
            fake.beforeResponse = { request ->
                if (request.method == "PUT" && request.path == "/user/work/net-upd-9010.ics") {
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(switchedDuringDisconnect)
            val netMoveOutbox = outbox.get(netRow.id)!!
            assertEquals(OutboxOpKind.MOVE, netMoveOutbox.opKind)
            assertEquals(archive.id, netMoveOutbox.targetCalendarId)
            assertEquals(0, netMoveOutbox.attemptCount)

            val immediateArchive = sync()
            assertEquals(immediateArchive.errors.toString(), emptyList<String>(), immediateArchive.errors)
            assertNotNull(fake.resource("/user/archive/", "net-upd-9010.ics"))
            assertNull(fake.resource("/user/work/", "net-upd-9010.ics"))
            assertEquals(SyncStatus.CLEAN, events.get(netRow.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9n：Round 10 五项回归（无 ETag 补查防异物误删、无 etag 还原禁裸删、同 UID 分离例外不误当主事件、503 不定论留门禁、丢响应后异物占 B 仍清墓碑）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val archive = seedCalendar("archive", "/user/archive/", "归档")
            assertEquals(emptyList<String>(), sync().errors)

            // 1a. UPDATE(work) 无 ETag 并在途改往 archive，回查（首个 GET）前被异物取代：MOVE.oldEtag 不得采信异物 ETag 误删它
            fake.omitEtagOnPut = true
            val u1Ics = singleEventResource("r10-upd-9011", "DTSTART;TZID=Asia/Shanghai:20260623T090000", "DTEND;TZID=Asia/Shanghai:20260623T100000")
            val u1Foreign = singleEventResource("r10-foreign-a", "DTSTART;TZID=Asia/Shanghai:20260623T110000", "DTEND;TZID=Asia/Shanghai:20260623T120000")
            fake.putResource("/user/work/", "r10-upd-9011.ics", u1Ics)
            assertEquals(1, sync().pulledInserted)
            val u1Row = events.listByCalendar(work.id).single { it.uid == "r10-upd-9011" }
            val origWorkEtag = u1Row.etag!!
            events.update(u1Row.id, draftOf(u1Row, editor, shanghai).copy(summary = "同历改名-1a"))
            var replacedBeforeLookup = false
            fake.beforeProcessing = { req ->
                when {
                    req.method == "PUT" && req.path == "/user/work/r10-upd-9011.ics" -> {
                        clock.current += 1000L
                        events.move(u1Row.id, archive.id)
                    }
                    req.method == "GET" && req.path == "/user/work/r10-upd-9011.ics" && !replacedBeforeLookup -> {
                        replacedBeforeLookup = true
                        fake.putResource("/user/work/", "r10-upd-9011.ics", u1Foreign)
                    }
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(replacedBeforeLookup)
            assertEquals(origWorkEtag, outbox.get(u1Row.id)!!.oldEtag)
            val step2Blocked = sync()
            assertEquals(1, step2Blocked.pushConflicts)
            assertNotNull(fake.resource("/user/archive/", "r10-upd-9011.ics"))
            assertTrue(fake.resource("/user/work/", "r10-upd-9011.ics")!!.ics.contains("r10-foreign-a"))
            // 清理 1a 事件以便后续复用日历
            events.resolveConflictKeepLocal(u1Row.id)
            events.delete(u1Row.id)
            fake.deleteResource("/user/work/", "r10-upd-9011.ics")
            assertEquals(emptyList<String>(), sync().errors)

            // 1b. 普通 MOVE(work→personal) 步骤 1 无 ETag，回查（首个 GET）前 B 被异物占据：绝不确认步骤 1 去删 work 唯一原副本
            val m1bIcs = singleEventResource("r10-mv-9011", "DTSTART;TZID=Asia/Shanghai:20260624T090000", "DTEND;TZID=Asia/Shanghai:20260624T100000")
            val m1bForeign = singleEventResource("r10-foreign-b", "DTSTART;TZID=Asia/Shanghai:20260624T110000", "DTEND;TZID=Asia/Shanghai:20260624T120000")
            fake.putResource("/user/work/", "r10-mv-9011.ics", m1bIcs)
            assertEquals(1, sync().pulledInserted)
            val m1bRow = events.listByCalendar(work.id).single { it.uid == "r10-mv-9011" }
            events.move(m1bRow.id, personal.id)
            var replacedBeforeMovePropfind = false
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == "/user/personal/r10-mv-9011.ics" && !replacedBeforeMovePropfind) {
                    replacedBeforeMovePropfind = true
                    fake.putResource("/user/personal/", "r10-mv-9011.ics", m1bForeign)
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            fake.omitEtagOnPut = false
            assertTrue(replacedBeforeMovePropfind)
            assertEquals(SyncStatus.ERROR, events.get(m1bRow.id)!!.syncStatus)
            assertNotNull(fake.resource("/user/work/", "r10-mv-9011.ics"))
            assertTrue(fake.resource("/user/personal/", "r10-mv-9011.ics")!!.ics.contains("r10-foreign-b"))
            events.delete(m1bRow.id)
            fake.deleteResource("/user/personal/", "r10-mv-9011.ics")
            assertEquals(emptyList<String>(), sync().errors)

            // 2. 无 ETag 还原后立即改往 archive 且他人已在 work 改写主事件：步骤 2 绝不发无 If-Match 裸 DELETE
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m2 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex2 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            val ex2Edited = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:例外源改-2")
            events.move(m2.id, personal.id)
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    req.method == "DELETE" && req.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", ex2Edited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null
            events.update(m2.id, draftOf(events.get(m2.id)!!, editor, shanghai).copy(summary = "主行B改名-2"))
            events.restoreRemoteVersion(ex2.id)
            assertNull(events.get(m2.id)!!.etag)
            // 清干净 personal 墓碑前他人改写了 work 主事件，用户紧接着把系列移往 archive
            val otherEditWork = mIcs.replace("SUMMARY:recur-8001", "SUMMARY:他人先改work")
            fake.putResource("/user/work/", "recur-8001.ics", otherEditWork)
            clock.current += 1000L
            events.move(m2.id, archive.id)
            fake.clearLog()
            val moveWithNullOldEtag = sync()
            assertEquals(1, moveWithNullOldEtag.pushConflicts)
            assertTrue(fake.requests("DELETE").none { it.path == masterSourceHref && it.getHeader("If-Match") == null })
            assertTrue(fake.resource("/user/work/", "recur-8001.ics")!!.ics.contains("他人先改work"))
            // 清理：还原并删除以继续下面场景
            events.restoreRemoteVersion(m2.id)
            assertEquals(emptyList<String>(), sync().errors)
            events.delete(events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }.id)
            events.delete(events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 3. 在途 DELETE work 丢响应返回 503 且探测前被同 UID 分离例外占坑：识别非主组件并救回 personal 主副本
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m3 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex3 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            events.move(m3.id, personal.id)
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    req.method == "DELETE" && req.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", ex2Edited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            clock.current += 120_000L
            var restoredBeforeDetachedProbe = false
            var forged503_3 = false
            var putDetachedBeforeProbe = false
            // Round 30 修复轮 2 起，源副本在 DELETE 发出之前就先 GET 预检：占坑必须发生在 DELETE 结果未知之后的探测读取之前，
            // 而不是预检读取之前（预检读到异物只会落冲突、不发 DELETE）；分离例外的还原仍在 DELETE 发出之时（断言的三件事与强度不变）
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref && !restoredBeforeDetachedProbe -> {
                        restoredBeforeDetachedProbe = true
                        clock.current += 1000L
                        events.restoreRemoteVersion(ex3.id)
                    }
                    req.method == "GET" && req.path == masterSourceHref && restoredBeforeDetachedProbe && !putDetachedBeforeProbe -> {
                        putDetachedBeforeProbe = true
                        fake.putResource("/user/work/", "recur-8001.ics", exIcs)
                    }
                }
                null
            }
            fake.beforeResponse = { req ->
                if (req.method == "DELETE" && req.path == masterSourceHref && !forged503_3) {
                    forged503_3 = true
                    MockResponse().setResponseCode(503)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(restoredBeforeDetachedProbe && forged503_3 && putDetachedBeforeProbe)
            assertEquals(OutboxOpKind.MOVE, outbox.get(m3.id)!!.opKind)
            assertEquals(personal.id, outbox.get(m3.id)!!.oldCalendarId)
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            events.move(m3.id, archive.id)
            assertEquals(emptyList<String>(), sync().errors)
            assertNotNull(fake.resource("/user/archive/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            events.delete(m3.id)
            events.delete(ex3.id)
            fake.deleteResource("/user/work/", "recur-8001.ics")
            assertEquals(emptyList<String>(), sync().errors)

            // 4. 在途 DELETE work 期间还原并改往 archive，且 DELETE(503 before delete) + probe(503) 双不定论：
            //    必须保留 MOVE(work→archive) 并在下一轮一并清理 work 与 personal，绝不留下 work 永久副本
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m4 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex4 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            events.move(m4.id, personal.id)
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    req.method == "DELETE" && req.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", ex2Edited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            clock.current += 120_000L
            var restoredMovedBefore503 = false
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref -> {
                        if (!restoredMovedBefore503) {
                            restoredMovedBefore503 = true
                            clock.current += 1000L
                            events.restoreRemoteVersion(ex4.id)
                            clock.current += 1000L
                            events.move(m4.id, archive.id)
                        }
                        MockResponse().setResponseCode(503)
                    }
                    // Round 30 修复轮 2 起，源副本在 DELETE 发出之前先 GET 预检：探测读取的 503 只发生在 DELETE 结果未知之后，预检读取本身成功
            req.method == "GET" && req.path == masterSourceHref && restoredMovedBefore503 -> MockResponse().setResponseCode(503)
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(restoredMovedBefore503)
            val keepWorkCleanup = outbox.get(m4.id)!!
            assertEquals(OutboxOpKind.MOVE, keepWorkCleanup.opKind)
            assertEquals(work.id, keepWorkCleanup.oldCalendarId)
            assertEquals(archive.id, keepWorkCleanup.targetCalendarId)

            clock.current += 120_000L
            val converged4 = sync()
            assertEquals(converged4.errors.toString(), emptyList<String>(), converged4.errors)
            assertNotNull(fake.resource("/user/archive/", "recur-8001.ics"))
            assertNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))

            // 5. MOVE(work→personal) PUT(personal) 成功但 NO_RESPONSE，期间已删除事件，随后 personal 同路径被异物占坑：
            //    删除 work 后探测 personal 必须跳过冲突与误删，正常清墓碑并导入 personal 异物
            val d5Ics = singleEventResource("r10-del-9011", "DTSTART;TZID=Asia/Shanghai:20260625T090000", "DTEND;TZID=Asia/Shanghai:20260625T100000")
            val d5Foreign = singleEventResource("r10-del-foreign", "DTSTART;TZID=Asia/Shanghai:20260625T110000", "DTEND;TZID=Asia/Shanghai:20260625T120000")
            fake.putResource("/user/work/", "r10-del-9011.ics", d5Ics)
            assertEquals(1, sync().pulledInserted)
            val d5Row = events.listByCalendar(work.id).single { it.uid == "r10-del-9011" }
            events.move(d5Row.id, personal.id)
            var deletedDuringNoResponsePut = false
            fake.beforeProcessing = { req ->
                if (req.method == "PUT" && req.path == "/user/personal/r10-del-9011.ics" && !deletedDuringNoResponsePut) {
                    deletedDuringNoResponsePut = true
                    clock.current += 1000L
                    events.delete(d5Row.id)
                }
                null
            }
            fake.beforeResponse = { req ->
                if (req.method == "PUT" && req.path == "/user/personal/r10-del-9011.ics") {
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(deletedDuringNoResponsePut)
            fake.putResource("/user/personal/", "r10-del-9011.ics", d5Foreign)

            clock.current += 1000L
            fake.clearLog()
            val cleaned5 = sync()
            assertEquals(cleaned5.errors.toString(), emptyList<String>(), cleaned5.errors)
            assertEquals(0, cleaned5.pushConflicts)
            assertNull(fake.resource("/user/work/", "r10-del-9011.ics"))
            assertTrue(fake.resource("/user/personal/", "r10-del-9011.ics")!!.ics.contains("r10-del-foreign"))
            assertNull(events.get(d5Row.id))
            assertTrue(events.listByCalendar(personal.id).any { it.uid == "r10-del-foreign" })
        }
    }

    @Test
    fun `场景 9o：Round 11 五项回归（412 采纳二次被换不删 A、503 门禁期间再改遇 404 仍救回、Step 2 分离例外不可还原、无 ETag UPDATE 禁裸 PUT、未知写入探测遇异物结算不误删）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. PUT B 丢响应 → 412 → 首次 GET B 缺 ETag → 二次回查前 B 被异物取代：adoptSubmitted 必须放弃确认并保住 work 原资源
            val a1Ics = singleEventResource("r11-adopt-9012", "DTSTART;TZID=Asia/Shanghai:20260626T090000", "DTEND;TZID=Asia/Shanghai:20260626T100000")
            val a1Foreign = singleEventResource("r11-foreign-1", "DTSTART;TZID=Asia/Shanghai:20260626T110000", "DTEND;TZID=Asia/Shanghai:20260626T120000")
            fake.putResource("/user/work/", "r11-adopt-9012.ics", a1Ics)
            assertEquals(1, sync().pulledInserted)
            val a1Row = events.listByCalendar(work.id).single { it.uid == "r11-adopt-9012" }
            events.move(a1Row.id, personal.id)
            fake.beforeResponse = { req ->
                if (req.method == "PUT" && req.path == "/user/personal/r11-adopt-9012.ics") {
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else null
            }
            sync()
            fake.beforeResponse = null
            clock.current += 35_000L

            // Round 30：结果未知的新目标写入不再走「采纳后回查」（只有标签的 PROPFIND 回查已取消，也不会据此认领）。
            // 读到目标上的同身份副本之后、源端核验之前 B 被异物取代：归属不明的副本本来就不认领——work 原资源与 personal 上的异物都保留
            var replacedBeforeSecondLookup = false
            fake.beforeResponse = { req ->
                if (req.method == "GET" && req.path == "/user/personal/r11-adopt-9012.ics" && !replacedBeforeSecondLookup) {
                    val body = fake.resource("/user/personal/", "r11-adopt-9012.ics")!!.ics
                    MockResponse().setResponseCode(200).setBody(body) // 首次 GET 不带 ETag
                } else null
            }
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == "/user/work/r11-adopt-9012.ics" && !replacedBeforeSecondLookup) {
                    replacedBeforeSecondLookup = true
                    fake.putResource("/user/personal/", "r11-adopt-9012.ics", a1Foreign)
                }
                null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(replacedBeforeSecondLookup)
            assertEquals(SyncStatus.ERROR, events.get(a1Row.id)!!.syncStatus)
            assertNotNull(fake.resource("/user/work/", "r11-adopt-9012.ics"))
            assertTrue(fake.resource("/user/personal/", "r11-adopt-9012.ics")!!.ics.contains("r11-foreign-1"))
            events.delete(a1Row.id)
            fake.deleteResource("/user/personal/", "r11-adopt-9012.ics")
            assertEquals(emptyList<String>(), sync().errors)

            // 2. 503 探测不定论挂上备份墓碑门禁后，再本地编辑还原事件：下轮 UPDATE 遇 404 必须立刻救回 B 备份并保留本地编辑，绝不删掉最后副本
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m2 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex2 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            val ex2Edited = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:例外源改-r11")
            events.move(m2.id, personal.id)
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref -> MockResponse().setResponseCode(503)
                    req.method == "DELETE" && req.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", ex2Edited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null

            clock.current += 120_000L
            var restoredBefore503 = false
            var forged503 = false
            // Round 30 修复轮 2 起，源副本在 DELETE 发出之前就先 GET 预检：探测读取的 503 只发生在 DELETE 结果未知之后，
            // 预检读取本身成功；分离例外的还原仍在 DELETE 发出之时（断言的两件事与强度不变）
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref && !restoredBefore503 -> {
                        restoredBefore503 = true
                        clock.current += 1000L
                        events.restoreRemoteVersion(ex2.id)
                        null
                    }
                    req.method == "GET" && req.path == masterSourceHref && restoredBefore503 -> MockResponse().setResponseCode(503)
                    else -> null
                }
            }
            fake.beforeResponse = { req ->
                if (req.method == "DELETE" && req.path == masterSourceHref && !forged503) {
                    forged503 = true
                    MockResponse().setResponseCode(503)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(restoredBefore503 && forged503)
            // 在墓碑门禁仍在且源端已删状态下修改已还原主行，然后未等退避或推进后连续同步
            clock.current += 1000L
            events.update(m2.id, draftOf(events.get(m2.id)!!, editor, shanghai).copy(summary = "门禁期间本地再改"))
            sync()
            assertEquals(OutboxOpKind.MOVE, outbox.get(m2.id)!!.opKind)
            assertEquals(personal.id, outbox.get(m2.id)!!.oldCalendarId)
            assertFalse(events.get(m2.id)!!.conflictRemoteDeleted)
            val pushedBack = sync()
            assertEquals(pushedBack.errors.toString(), emptyList<String>(), pushedBack.errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertEquals("门禁期间本地再改", events.get(m2.id)!!.summary)
            assertEquals(SyncStatus.CLEAN, events.get(m2.id)!!.syncStatus)
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))

            // 3. 普通 MOVE(work→personal) 步骤 2 删除前 work 被同 UID 分离例外占坑：不可作为主事件还原，personal 唯一主副本完好
            val m3 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            events.move(m3.id, personal.id)
            // Round 30 修复轮 2 起，源副本在 DELETE 发出之前就先 GET 预检：work 路径被分离例外占坑发生在这次预检读取之时
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == masterSourceHref) {
                    fake.putResource("/user/work/", "recur-8001.ics", exIcs)
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            assertFalse(events.canRestoreRemoteVersion(events.get(m3.id)!!))
            val restoreRejected = try {
                events.restoreRemoteVersion(m3.id)
                false
            } catch (_: IllegalStateException) {
                true
            }
            assertTrue(restoreRejected)
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            fake.deleteResource("/user/work/", "recur-8001.ics")
            events.clearError(m3.id)
            assertEquals(emptyList<String>(), sync().errors)
            events.delete(m3.id)
            events.delete(ex2.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 4. etag=null 的行更新时 GET 返回无 ETag：绝不退化为无 If-Match 裸 PUT（即使此前他人刚替换 work）
            val noTagIcs = singleEventResource("r11-notag-9012", "DTSTART;TZID=Asia/Shanghai:20260627T090000", "DTEND;TZID=Asia/Shanghai:20260627T100000")
            fake.putResource("/user/work/", "r11-notag-9012.ics", noTagIcs)
            assertEquals(1, sync().pulledInserted)
            val noTagRow = events.listByCalendar(work.id).single { it.uid == "r11-notag-9012" }
            // 造出 etag == null 的本地待更新行（模拟无 ETag 还原场景）
            events.move(noTagRow.id, personal.id)
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == "/user/work/r11-notag-9012.ics" -> MockResponse().setResponseCode(503)
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null
            events.markError(noTagRow.id, "手动标记错误", noTagIcs, null) // 不带 etag 还原（同 Scene 9k 兄弟效果）
            events.restoreRemoteVersion(noTagRow.id)
            assertNull(events.get(noTagRow.id)!!.etag)
            events.update(noTagRow.id, draftOf(events.get(noTagRow.id)!!, editor, shanghai).copy(summary = "无ETag本地改"))
            fake.clearLog()
            fake.beforeResponse = { req ->
                if (req.method == "GET" && req.path == "/user/work/r11-notag-9012.ics") {
                    MockResponse().setResponseCode(200).setBody(noTagIcs)
                } else null
            }
            fake.beforeProcessing = { req ->
                if (req.method == "PROPFIND" && req.path == "/user/work/r11-notag-9012.ics") MockResponse().setResponseCode(503) else null
            }
            sync()
            fake.beforeResponse = null
            fake.beforeProcessing = null
            assertTrue(fake.requests("PUT").none { it.path == "/user/work/r11-notag-9012.ics" && it.getHeader("If-Match") == null })

            // 5. 丢 PUT 响应的 MOVE 删除：探测 GET B 之前 B 已被异物取代。
            //    Round 11 旧契约：条件 DELETE B 前被异物取代遇 412，412 回查 GET 跳过冲突、清 B 游标并导入异物。
            //    Round 30 契约变更（r30-spec.md Q1 第 3 条、Q2 表第 2 行）：结果未知的写入只可只读探测、不得派生删除许可，
            //    因此本轮对 B 不发任何 DELETE；探测读到异物即结算待办、清 B 游标并导入异物，绝不误删异物。
            //    「绝不误删异物、不落冲突、导入异物」三项断言保留，并新增「对 B 零 DELETE」与「待办已结算」两项加强断言。
            val d5Ics = singleEventResource("r11-del412-9012", "DTSTART;TZID=Asia/Shanghai:20260628T090000", "DTEND;TZID=Asia/Shanghai:20260628T100000")
            val d5Foreign = singleEventResource("r11-foreign-5", "DTSTART;TZID=Asia/Shanghai:20260628T110000", "DTEND;TZID=Asia/Shanghai:20260628T120000")
            fake.putResource("/user/work/", "r11-del412-9012.ics", d5Ics)
            assertEquals(1, sync().pulledInserted)
            val d5Row = events.listByCalendar(work.id).single { it.uid == "r11-del412-9012" }
            events.move(d5Row.id, personal.id)
            var deletedDuringPut5 = false
            fake.beforeProcessing = { req ->
                if (req.method == "PUT" && req.path == "/user/personal/r11-del412-9012.ics" && !deletedDuringPut5) {
                    deletedDuringPut5 = true
                    clock.current += 1000L
                    events.delete(d5Row.id)
                }
                null
            }
            fake.beforeResponse = { req ->
                if (req.method == "PUT" && req.path == "/user/personal/r11-del412-9012.ics") {
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(deletedDuringPut5)

            var injectedBeforeProbe = false
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == "/user/personal/r11-del412-9012.ics" && !injectedBeforeProbe) {
                    injectedBeforeProbe = true
                    fake.putResource("/user/personal/", "r11-del412-9012.ics", d5Foreign)
                }
                null
            }
            fake.clearLog()
            val res5 = sync()
            fake.beforeProcessing = null
            assertTrue(injectedBeforeProbe)
            assertEquals(res5.errors.toString(), emptyList<String>(), res5.errors)
            assertEquals(0, res5.pushConflicts)
            // 未知写入的副本只探测不删：本轮对 B 不得出现任何 DELETE（旧契约的「条件 DELETE B」已被 Round 30 撤销）
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/r11-del412-9012.ics" })
            assertEquals(1, fake.requests("GET").count { it.path == "/user/personal/r11-del412-9012.ics" })
            assertNull(fake.resource("/user/work/", "r11-del412-9012.ics"))
            assertTrue(fake.resource("/user/personal/", "r11-del412-9012.ics")!!.ics.contains("r11-foreign-5"))
            val d5Imported = events.listByCalendar(personal.id).single { it.uid == "r11-foreign-5" }
            assertEquals(SyncStatus.CLEAN, d5Imported.syncStatus)
            assertNull(events.get(d5Row.id))
            // 探测读到异物后待办结算：不留墓碑、不留待办，也不再报「未能确认归属的副本」
            assertTrue(events.listByCalendar(personal.id, includeDeleted = true).none { it.uid == "r11-del412-9012" })
            assertTrue(outbox.listAll().isEmpty())
            assertTrue(res5.issues.none { it.kind == SyncIssueKind.UNCONFIRMED_RESIDUE })

            // 6. 已授权路径补回「条件 DELETE → 412 交错」窗口：普通 MOVE 步骤 2 的门禁带着源强标签发出条件 DELETE，
            //    发出前资源被他端改动（新正文 + 新 ETag）⇒ 服务端 412，回查 GET 读到已变正文 ⇒ 保留源副本与冲突快照，
            //    绝不改为无条件 DELETE 或带新标签重删
            val a6Ics = singleEventResource("r11-del412-auth-9012", "DTSTART;TZID=Asia/Shanghai:20260629T090000", "DTEND;TZID=Asia/Shanghai:20260629T100000")
            val a6Edited = a6Ics.replace("SUMMARY:r11-del412-auth-9012", "SUMMARY:他端改动-授权路径")
            fake.putResource("/user/work/", "r11-del412-auth-9012.ics", a6Ics)
            assertEquals(1, sync().pulledInserted)
            val a6Row = events.listByCalendar(work.id).single { it.uid == "r11-del412-auth-9012" }
            val a6Etag = a6Row.etag
            val a6SourceHref = "/user/work/r11-del412-auth-9012.ics"
            val a6PersonalHref = "/user/personal/r11-del412-auth-9012.ics"
            events.move(a6Row.id, personal.id)
            fake.clearLog()
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == a6SourceHref) {
                    fake.putResource("/user/work/", "r11-del412-auth-9012.ics", a6Edited)
                }
                null
            }
            val res6 = sync()
            fake.beforeProcessing = null
            assertEquals(listOf("远端与本地修改冲突"), res6.errors)
            assertEquals(0, res6.pushErrors)
            assertEquals(1, res6.pushConflicts)
            val deletes6 = fake.requests("DELETE").filter { it.path == a6SourceHref }
            assertEquals(1, deletes6.size)
            assertEquals(a6Etag, deletes6.single().getHeader("If-Match")?.let(EtagNormalizer::normalize))
            assertEquals(listOf("PUT $a6PersonalHref", "DELETE $a6SourceHref"), writeRequests())
            val row6 = events.get(a6Row.id)!!
            assertEquals(SyncStatus.ERROR, row6.syncStatus)
            assertEquals("原日历资源已被修改，请在冲突面板处理", row6.lastError)
            assertEquals(a6Edited, row6.conflictRemoteIcs)
            val edited6 = fake.resource("/user/work/", "r11-del412-auth-9012.ics")!!
            assertEquals(a6Edited, edited6.ics)
            assertEquals(edited6.etag, row6.conflictRemoteEtag)
            assertNotEquals(a6Etag, edited6.etag)
            assertEquals(a6Edited, fake.resource("/user/work/", "r11-del412-auth-9012.ics")!!.ics)
            assertTrue(fake.resource("/user/personal/", "r11-del412-auth-9012.ics")!!.ics.contains("SUMMARY:r11-del412-auth-9012"))
            events.delete(a6Row.id)
            fake.deleteResource("/user/work/", "r11-del412-auth-9012.ics")
            assertTrue(sync().errors.isEmpty())
        }
    }

    @Test
    fun `场景 9p：Round 12 三项回归（重试清旧快照防分离例外可还原、先 503 后从兄弟还原带墓碑门禁、W 斜杠强 ETag 保留 If-Match）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. 首次 Step 2 412 留下主事件快照 → 点重试 clearError → work 改为同 UID 分离例外占坑 → 再次 412：
            //    绝不能靠 COALESCE 保留上一轮主事件快照让用户还原并删掉 B 的唯一主副本
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m1 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val mEdited = mIcs.replace("SUMMARY:recur-8001", "SUMMARY:他人改主事件")
            events.move(m1.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == masterSourceHref) fake.putResource("/user/work/", "recur-8001.ics", mEdited)
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            assertNotNull(events.get(m1.id)!!.conflictRemoteIcs)

            events.clearError(m1.id)
            assertNull(events.get(m1.id)!!.conflictRemoteIcs)
            // Round 30 修复轮 2 起，源副本在 DELETE 发出之前就先 GET 预检：work 路径被分离例外占坑发生在这次预检读取之时
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == masterSourceHref) fake.putResource("/user/work/", "recur-8001.ics", exIcs)
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val reErrored = events.get(m1.id)!!
            assertNull(reErrored.conflictRemoteIcs)
            assertFalse(events.canRestoreRemoteVersion(reErrored))
            val rejected = try {
                events.restoreRemoteVersion(m1.id)
                false
            } catch (_: IllegalStateException) {
                true
            }
            assertTrue(rejected)
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            fake.deleteResource("/user/work/", "recur-8001.ics")
            events.clearError(m1.id)
            assertEquals(emptyList<String>(), sync().errors)
            events.delete(m1.id)
            events.delete(events.listByCalendar(personal.id).single { it.uid == "recur-8001" }.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 2. 共迁中主行 DELETE work 已提交但响应 503、分离例外 DELETE work 412，同步结束之后再从例外点还原：
            //    MODIFIED_LOCAL 主行的 personal 备份墓碑必须带探测门禁，下轮探测 404 后自动把主行从 personal 救回 work
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m2 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex2 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            val ex2Edited = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:例外源改-9p")
            events.move(m2.id, personal.id)
            var forgedMaster503 = false
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == exceptionSourceHref) {
                    fake.putResource("/user/work/", "recur-8001-ex1.ics", ex2Edited)
                }
                null
            }
            fake.beforeResponse = { req ->
                if (req.method == "DELETE" && req.path == masterSourceHref && !forgedMaster503) {
                    forgedMaster503 = true
                    MockResponse().setResponseCode(503)
                } else null
            }
            sync()
            fake.beforeProcessing = null
            fake.beforeResponse = null
            assertTrue(forgedMaster503)
            assertNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))

            // 同步完成后再从分离例外还原，且推进退避时间让主行备份墓碑执行探测
            events.restoreRemoteVersion(ex2.id)
            clock.current += 60_000L
            sync()
            val settled = sync()
            assertEquals(settled.errors.toString(), emptyList<String>(), settled.errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNotNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))

            // 3. etag=null 的行更新前预检 GET 返回强 ETag "W/W/"：绝不二次剥离导致省略 If-Match 头
            val wIcs = singleEventResource("r12-wetag-9013", "DTSTART;TZID=Asia/Shanghai:20260629T090000", "DTEND;TZID=Asia/Shanghai:20260629T100000")
            fake.putResource("/user/work/", "r12-wetag-9013.ics", wIcs)
            assertEquals(1, sync().pulledInserted)
            val wRow = events.listByCalendar(work.id).single { it.uid == "r12-wetag-9013" }
            events.move(wRow.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/r12-wetag-9013.ics") MockResponse().setResponseCode(503) else null
            }
            sync()
            fake.beforeProcessing = null
            events.markError(wRow.id, "模拟无 ETag 快照还原", wIcs, null)
            events.restoreRemoteVersion(wRow.id)
            assertNull(events.get(wRow.id)!!.etag)
            events.update(wRow.id, draftOf(events.get(wRow.id)!!, editor, shanghai).copy(summary = "保留 W/W/ If-Match"))

            fake.clearLog()
            fake.beforeResponse = { req ->
                if (req.method == "GET" && req.path == "/user/work/r12-wetag-9013.ics") {
                    MockResponse().setResponseCode(200).setHeader("ETag", "\"W/W/\"").setBody(wIcs)
                } else null
            }
            sync()
            fake.beforeResponse = null
            val puts = fake.requests("PUT").filter { it.path == "/user/work/r12-wetag-9013.ics" }
            assertTrue(puts.isNotEmpty())
            assertEquals("\"W/W/\"", puts.first().getHeader("If-Match"))
            // 首次条件 PUT 被拒（服务器当前的标签并不是预检 GET 给出的那个）之后：回查读到的强 ETag 与刚被拒绝的是同一个 ⇒
            // 同一条件重推只会再被拒一次，不再重推、直接按分叉处理；重推（若有）同样必须带 If-Match，这条路径上绝不出现裸 PUT
            assertEquals("回读到的标签与被拒的相同：不以同一条件重推", 1, puts.size)
            assertTrue(puts.drop(1).all { it.getHeader("If-Match") != null && it.getHeader("If-Match") != "\"W/W/\"" })
        }
    }

    @Test
    fun `源 DELETE 得 412 后重读遇 503 时保留源和目标且不再次删除`() = runBlocking {
        val work = seedCalendar("work", "/user/work/", "工作")
        val personal = seedCalendar("personal", "/user/personal/", "个人")
        val uid = "delete-412-read-503"
        val source = "/user/work/$uid.ics"
        val target = "/user/personal/$uid.ics"
        val ics = singleEventResource(uid, "DTSTART;TZID=Asia/Shanghai:20260620T090000", "DTEND;TZID=Asia/Shanghai:20260620T100000")
        fake.putResource("/user/work/", "$uid.ics", ics)
        assertEquals(1, sync().pulledInserted)
        val event = events.listByCalendar(work.id).single { it.uid == uid }
        events.move(event.id, personal.id)
        fake.clearLog()
        var deleteRejected = false
        var failedRecheck = false
        fake.beforeProcessing = { req ->
            when {
                req.method == "DELETE" && req.path == source && !deleteRejected -> {
                    deleteRejected = true
                    MockResponse().setResponseCode(412)
                }
                req.method == "GET" && req.path == source && deleteRejected && !failedRecheck -> {
                    failedRecheck = true
                    MockResponse().setResponseCode(503)
                }
                else -> null
            }
        }
        val result = sync()
        fake.beforeProcessing = null
        assertTrue(deleteRejected)
        assertTrue(failedRecheck)
        val relevant = fake.requestLog.filter { it.path == source && it.method in setOf("GET", "DELETE") }
        val deleteIndex = relevant.indexOfFirst { it.method == "DELETE" }
        assertTrue(deleteIndex > 0)
        assertEquals("GET", relevant[deleteIndex - 1].method)
        assertEquals("GET", relevant[deleteIndex + 1].method)
        assertEquals(1, relevant.count { it.method == "DELETE" })
        assertNotNull(relevant[deleteIndex].getHeader("If-Match"))
        assertEquals(ics, fake.resource("/user/work/", "$uid.ics")!!.ics)
        assertNotNull(fake.resource("/user/personal/", "$uid.ics"))
        assertEquals(OutboxOpKind.MOVE, outbox.get(event.id)!!.opKind)
        assertNotEquals(SyncStatus.CLEAN, events.get(event.id)!!.syncStatus)
        assertTrue(result.pushRetrying > 0 || result.pushErrors > 0 || result.pushConflicts > 0)
        assertTrue(fake.requestLog.any { it.method == "PUT" && it.path == target })
    }

    @Test
    fun `场景 9q：Round 13 两项回归（编辑后重试清空旧快照防无门禁还原、仅清理态 MOVE 重试前核验 B 已失则退回 A）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. 主行 412 获快照、例外 503 → 对主行「编辑后重试」转 MODIFIED_LOCAL → work 被同 UID 分离例外占坑 + 主行 412 后 GET 返回 503，
            //    同时例外 412 拿到快照 → 从例外还原时主行备份墓碑必须带门禁，绝不删掉 personal 上唯一主副本
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            val mEdited = mIcs.replace("SUMMARY:recur-8001", "SUMMARY:他人先改主行")
            val exEdited = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:他人先改例外")
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m1 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex1 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            events.move(m1.id, personal.id)
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == masterSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001.ics", mEdited)
                        null
                    }
                    req.method == "DELETE" && req.path == exceptionSourceHref -> MockResponse().setResponseCode(503)
                    else -> null
                }
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            assertNotNull(events.get(m1.id)!!.conflictRemoteIcs)

            // 「编辑后重试」必须立刻清掉旧快照
            events.update(m1.id, draftOf(events.get(m1.id)!!, editor, shanghai).copy(summary = "编辑后重试-9q"))
            assertNull(events.get(m1.id)!!.conflictRemoteIcs)

            clock.current += 60_000L
            var swappedBefore503 = false
            // Round 30 修复轮 2 起，源副本在 DELETE 发出之前就先 GET 预检：work 槽位被分离例外占坑发生在这次预检读取之时，
            // 且这次读取本身回 503——占坑已发生但本轮不定论（与原先「DELETE 412 后重读 503」的中间状态相同）
            fake.beforeProcessing = { req ->
                when {
                    req.method == "GET" && req.path == masterSourceHref && !swappedBefore503 -> {
                        swappedBefore503 = true
                        fake.putResource("/user/work/", "recur-8001.ics", exIcs)
                        MockResponse().setResponseCode(503)
                    }
                    req.method == "DELETE" && req.path == exceptionSourceHref -> {
                        fake.putResource("/user/work/", "recur-8001-ex1.ics", exEdited)
                        null
                    }
                    else -> null
                }
            }
            sync()
            fake.beforeProcessing = null
            assertTrue(swappedBefore503)

            events.restoreRemoteVersion(ex1.id)
            // personal 主副本墓碑仍待探测 work 槽位；移开 work 的纯分离例外再探测（或直接以当前纯分离例外触发！）：
            // work 此时仅住着同 UID 分离例外（无主事件），探测识别「非我方主事件」后必须撤回 personal 墓碑并救回 B 主副本！
            clock.current += 60_000L
            sync()
            val rescuedOutbox = outbox.get(m1.id)!!
            assertEquals(OutboxOpKind.MOVE, rescuedOutbox.opKind)
            assertEquals(personal.id, rescuedOutbox.oldCalendarId)
            assertEquals(work.id, rescuedOutbox.targetCalendarId)
            assertNotNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertEquals("编辑后重试-9q", events.get(m1.id)!!.summary)

            fake.deleteResource("/user/work/", "recur-8001.ics")
            assertEquals(emptyList<String>(), sync().errors)
            events.delete(m1.id)
            events.delete(ex1.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 2. 仅清理态 MOVE 重试前，他端已把 B 副本删掉：重推前 GET B 发现 404，必须退回为 UPDATE(A) 而非去删掉唯一存活的 A
            val singleIcs = singleEventResource("r13-gone-9014", "DTSTART;TZID=Asia/Shanghai:20260630T090000", "DTEND;TZID=Asia/Shanghai:20260630T100000")
            fake.putResource("/user/work/", "r13-gone-9014.ics", singleIcs)
            assertEquals(1, sync().pulledInserted)
            val row = events.listByCalendar(work.id).single { it.uid == "r13-gone-9014" }
            events.move(row.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/r13-gone-9014.ics") MockResponse().setResponseCode(503) else null
            }
            assertEquals(1, sync().pushRetrying)
            fake.beforeProcessing = null
            assertNotNull(fake.resource("/user/work/", "r13-gone-9014.ics"))
            assertNotNull(fake.resource("/user/personal/", "r13-gone-9014.ics"))

            // 同步间隙 B 副本被他端删除
            fake.deleteResource("/user/personal/", "r13-gone-9014.ics")
            clock.current += 60_000L
            fake.clearLog()
            sync()
            assertTrue(fake.requests("DELETE").none { it.path == "/user/work/r13-gone-9014.ics" })
            assertNotNull(fake.resource("/user/work/", "r13-gone-9014.ics"))
            val recoveredRow = events.get(row.id)!!
            assertEquals(work.id, recoveredRow.calendarId)
            assertEquals(OutboxOpKind.UPDATE, outbox.get(row.id)!!.opKind)

            val finalSynced = sync()
            assertEquals(finalSynced.errors.toString(), emptyList<String>(), finalSynced.errors)
            assertNotNull(fake.resource("/user/work/", "r13-gone-9014.ics"))
            assertEquals(work.id, events.get(row.id)!!.calendarId)
            assertEquals(SyncStatus.CLEAN, events.get(row.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9r：Round 14 三项回归（共迁清理 B 缺主行协同退 A 不撕裂、412 快照还原后 A 已删仍救回 B、B 删 503 后门禁保留不删唯一 B）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. 主行与分离例外共迁 work→personal，Steps 1 均成功，Steps 2 均遇 503；同期 B 端主行被他端删除：
            //    重试退回 work 时，仍在清理态的分离例外必须一并退回 work 并给 B 端例外落门禁墓碑，系列不得撕裂在 work/personal 两处
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m1 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex1 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            events.move(m1.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && (req.path == masterSourceHref || req.path == exceptionSourceHref)) {
                    MockResponse().setResponseCode(503)
                } else null
            }
            assertEquals(2, sync().pushRetrying)
            fake.beforeProcessing = null

            fake.deleteResource("/user/personal/", "recur-8001.ics")
            clock.current += 60_000L
            sync()
            assertEquals(work.id, events.get(m1.id)!!.calendarId)
            assertEquals(work.id, events.get(ex1.id)!!.calendarId)
            val converged1 = sync()
            assertEquals(converged1.errors.toString(), emptyList<String>(), converged1.errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertNotNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            assertEquals(work.id, events.get(m1.id)!!.calendarId)
            assertEquals(work.id, events.get(ex1.id)!!.calendarId)
            events.delete(m1.id)
            events.delete(ex1.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 2. 单事件 work→personal，412 缓存了 work 快照；点击「还原远端版本」前他端把 work 删掉；
            //    还原生成带探测门禁的 personal 墓碑，下轮同步 GET work 404 后自动撤墓碑救回 personal 唯一副本！
            val s2Ics = singleEventResource("r14-cached-9015", "DTSTART;TZID=Asia/Shanghai:20260701T090000", "DTEND;TZID=Asia/Shanghai:20260701T100000")
            val s2Edited = s2Ics.replace("SUMMARY:r14-cached-9015", "SUMMARY:缓存的412源版本")
            fake.putResource("/user/work/", "r14-cached-9015.ics", s2Ics)
            assertEquals(1, sync().pulledInserted)
            val s2Row = events.listByCalendar(work.id).single { it.uid == "r14-cached-9015" }
            events.move(s2Row.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/r14-cached-9015.ics") {
                    fake.putResource("/user/work/", "r14-cached-9015.ics", s2Edited)
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            // 他端在点击还原前删掉 work
            fake.deleteResource("/user/work/", "r14-cached-9015.ics")
            events.restoreRemoteVersion(s2Row.id)
            sync()
            assertEquals(OutboxOpKind.MOVE, outbox.get(s2Row.id)!!.opKind)
            assertEquals(personal.id, outbox.get(s2Row.id)!!.oldCalendarId)
            assertNotNull(fake.resource("/user/personal/", "r14-cached-9015.ics"))
            val rescued2 = sync()
            assertEquals(rescued2.errors.toString(), emptyList<String>(), rescued2.errors)
            assertNotNull(fake.resource("/user/work/", "r14-cached-9015.ics"))
            assertNull(fake.resource("/user/personal/", "r14-cached-9015.ics"))
            assertEquals(SyncStatus.CLEAN, events.get(s2Row.id)!!.syncStatus)

            // 3. 带探测门禁的还原墓碑：首次 GET work 200（work 还在）后 DELETE personal 返回 503；
            //    同期 work 被他端删掉：门禁未因 DELETE 失败而提前清除，下轮重探 work 404 后救回 personal 唯一副本！
            val s3Ics = singleEventResource("r14-gate-9015", "DTSTART;TZID=Asia/Shanghai:20260702T090000", "DTEND;TZID=Asia/Shanghai:20260702T100000")
            val s3Edited = s3Ics.replace("SUMMARY:r14-gate-9015", "SUMMARY:他端改work")
            fake.putResource("/user/work/", "r14-gate-9015.ics", s3Ics)
            assertEquals(1, sync().pulledInserted)
            val s3Row = events.listByCalendar(work.id).single { it.uid == "r14-gate-9015" }
            events.move(s3Row.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/r14-gate-9015.ics") {
                    fake.putResource("/user/work/", "r14-gate-9015.ics", s3Edited)
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null

            events.restoreRemoteVersion(s3Row.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/r14-gate-9015.ics") MockResponse().setResponseCode(503) else null
            }
            sync()
            fake.beforeProcessing = null
            // DELETE personal 503 后，work 被他端删掉
            fake.deleteResource("/user/work/", "r14-gate-9015.ics")
            clock.current += 60_000L
            fake.clearLog()
            sync()
            assertTrue(fake.requests("GET").any { it.path == "/user/work/r14-gate-9015.ics" })
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/r14-gate-9015.ics" })
            assertNotNull(fake.resource("/user/personal/", "r14-gate-9015.ics"))
            val rescued3 = sync()
            assertEquals(rescued3.errors.toString(), emptyList<String>(), rescued3.errors)
            assertNotNull(fake.resource("/user/work/", "r14-gate-9015.ics"))
            assertNull(fake.resource("/user/personal/", "r14-gate-9015.ics"))
            assertEquals(SyncStatus.CLEAN, events.get(s3Row.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9s：Round 15 三项回归（带门禁墓碑 403 重试不丢门禁、回迁入冲突仍保墓碑探测、例外占 uid 路径时主行避让不撞 412）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. 带门禁的备份删除遇 403 → 他端删 A → 用户「重试删除」clearError 必须保留探测门禁并救回 B，绝不删掉唯一 B
            val s1Ics = singleEventResource("r15-403-9016", "DTSTART;TZID=Asia/Shanghai:20260703T090000", "DTEND;TZID=Asia/Shanghai:20260703T100000")
            val s1Edited = s1Ics.replace("SUMMARY:r15-403-9016", "SUMMARY:他端先改403")
            fake.putResource("/user/work/", "r15-403-9016.ics", s1Ics)
            assertEquals(1, sync().pulledInserted)
            val s1Row = events.listByCalendar(work.id).single { it.uid == "r15-403-9016" }
            events.move(s1Row.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/r15-403-9016.ics") {
                    fake.putResource("/user/work/", "r15-403-9016.ics", s1Edited)
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            events.restoreRemoteVersion(s1Row.id)
            val tomb1 = events.listByCalendar(personal.id, includeDeleted = true).single { it.deletedAtMs != null }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/r15-403-9016.ics") MockResponse().setResponseCode(403) else null
            }
            assertEquals(1, sync().pushErrors)
            fake.beforeProcessing = null
            assertEquals("/user/work/r15-403-9016.ics", outbox.get(tomb1.id)!!.targetHref)

            fake.deleteResource("/user/work/", "r15-403-9016.ics")
            events.clearError(tomb1.id)
            assertEquals("/user/work/r15-403-9016.ics", outbox.get(tomb1.id)!!.targetHref)
            fake.clearLog()
            sync()
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/r15-403-9016.ics" })
            assertNotNull(fake.resource("/user/personal/", "r15-403-9016.ics"))
            assertEquals(emptyList<String>(), sync().errors)
            assertNotNull(fake.resource("/user/work/", "r15-403-9016.ics"))
            assertNull(fake.resource("/user/personal/", "r15-403-9016.ics"))
            events.delete(s1Row.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 2. 回迁成员 UPDATE(A) 遇 412 进入 CONFLICT（conflictRemoteIcs!=null）且同期 DELETE B 503 → 他端删 A：
            //    preemptedSourceOwner 仍识别该冲突行并从 B 救回唯一副本
            val mIcs = recurringMasterResource()
            val exIcs = detachedExceptionResource()
            val exRemoteEdit = exIcs.replace("SUMMARY:recur-8001", "SUMMARY:例外他人改A")
            fake.putResource("/user/work/", "recur-8001.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m2 = events.listByCalendar(work.id).single { it.remoteHref == masterSourceHref }
            val ex2 = events.listByCalendar(work.id).single { it.remoteHref == exceptionSourceHref }
            events.move(m2.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && (req.path == masterSourceHref || req.path == exceptionSourceHref)) {
                    MockResponse().setResponseCode(503)
                } else null
            }
            assertEquals(2, sync().pushRetrying)
            fake.beforeProcessing = null

            // 删掉 B 主行触发主+例外一起退 A；同步注入 A 例外改写（让回迁 PUT 412 入 CONFLICT）以及 DELETE personal/ex 503
            fake.deleteResource("/user/personal/", "recur-8001.ics")
            clock.current += 60_000L
            sync()
            fake.putResource("/user/work/", "recur-8001-ex1.ics", exRemoteEdit)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/recur-8001-ex1.ics") MockResponse().setResponseCode(503) else null
            }
            sync()
            fake.beforeProcessing = null
            assertEquals(SyncStatus.CONFLICT, events.get(ex2.id)!!.syncStatus)

            // 他端删掉 A 例外，推进退避重试：门禁墓碑必须探测 A 404 后撤回墓碑救回 personal 例外！
            fake.deleteResource("/user/work/", "recur-8001-ex1.ics")
            clock.current += 60_000L
            fake.clearLog()
            sync()
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/recur-8001-ex1.ics" })
            assertNotNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            assertEquals(emptyList<String>(), sync().errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001-ex1.ics"))
            assertNull(fake.resource("/user/personal/", "recur-8001-ex1.ics"))
            events.delete(m2.id)
            events.delete(ex2.id)
            assertEquals(emptyList<String>(), sync().errors)

            // 3. A 用 custom.ics 存主事件、用 <uid>.ics 存分离例外；共迁到 B 且主完成 A 清理、例外 A 清理 503；再删 B 例外：
            //    例外退回 A/<uid>.ics 并预留该路径，主事件回迁 A 时避开 <uid>.ics（不撞 412），两成员在 A 收敛
            fake.putResource("/user/work/", "custom.ics", mIcs)
            fake.putResource("/user/work/", "recur-8001.ics", exIcs)
            assertEquals(2, sync().pulledInserted)
            val m3 = events.listByCalendar(work.id).single { it.remoteHref == "/user/work/custom.ics" }
            val ex3 = events.listByCalendar(work.id).single { it.remoteHref == "/user/work/recur-8001.ics" }
            events.move(m3.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/recur-8001.ics") MockResponse().setResponseCode(503) else null
            }
            assertEquals(1, sync().pushRetrying)
            fake.beforeProcessing = null
            val bExHref = events.get(ex3.id)!!.remoteHref!!
            fake.deleteResource("/user/personal/", bExHref.substringAfterLast('/'))

            clock.current += 60_000L
            sync()
            assertEquals(work.id, events.get(ex3.id)!!.calendarId)
            assertEquals("/user/work/recur-8001.ics", outbox.get(ex3.id)!!.targetHref)
            assertEquals(work.id, events.get(m3.id)!!.calendarId)
            assertTrue(outbox.get(m3.id)!!.targetHref != "/user/work/recur-8001.ics")

            val converged3 = sync()
            assertEquals(converged3.errors.toString(), emptyList<String>(), converged3.errors)
            assertNotNull(fake.resource("/user/work/", "recur-8001.ics"))
            assertEquals(2, fake.resourceCount("/user/work/"))
            assertEquals(0, fake.resourceCount("/user/personal/"))
        }
    }

    @Test
    fun `场景 9t：Round 16 三项回归（412 保留探测门禁、ERROR 门禁保持游标失效、含空格 UID 编码判重防撞 412）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // Subcase 1：备份 DELETE B 遇 412 后再删除 A，选「强制删除远端」仍须先探测 A 并在 404 时救回 B
            val u1 = "single-9t-probe"
            val u1Ics = singleEventResource(u1, "DTSTART;TZID=Asia/Shanghai:20260420T090000", "DTEND;TZID=Asia/Shanghai:20260420T100000")
            fake.putResource("/user/work/", "$u1.ics", u1Ics)
            assertEquals(1, sync().pulledInserted)
            val e1 = events.listByCalendar(work.id).single { it.uid == u1 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u1.ics") {
                    fake.putResource("/user/work/", "$u1.ics", u1Ics.replace("SUMMARY:$u1", "SUMMARY:probe-v2-elsewhere"))
                }
                null
            }
            events.move(e1.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored1 = events.restoreRemoteVersion(e1.id)!!
            val tombstone1 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u1 && it.deletedAtMs != null }
            fake.putResource("/user/personal/", "$u1.ics", u1Ics.replace("SUMMARY:$u1", "SUMMARY:probe-b-edited"))
            val conflictRes = sync()
            assertEquals(1, conflictRes.pushConflicts)
            assertEquals(SyncStatus.ERROR, events.get(tombstone1.id)!!.syncStatus)
            assertEquals("/user/work/$u1.ics", outbox.get(tombstone1.id)!!.targetHref)

            // 另一客户端删掉 A 后点击「强制删除远端」：下轮同步探测 A 404，立刻救回 B 而不误删唯一副本
            fake.deleteResource("/user/work/", "$u1.ics")
            events.resolveConflictKeepLocal(tombstone1.id)
            assertEquals("/user/work/$u1.ics", outbox.get(tombstone1.id)!!.targetHref)
            val rescued = sync()
            assertEquals(rescued.errors.toString(), emptyList<String>(), rescued.errors)
            val converged1 = sync()
            assertEquals(converged1.errors.toString(), emptyList<String>(), converged1.errors)
            assertNotNull(fake.resource("/user/work/", "$u1.ics"))
            assertNull(fake.resource("/user/personal/", "$u1.ics"))
            assertEquals("probe-v2-elsewhere", events.get(restored1.id)!!.summary)
            assertEquals(SyncStatus.CLEAN, events.get(restored1.id)!!.syncStatus)

            // Subcase 2：备份 DELETE B 遇 403 标为 ERROR 时，A 推进到 v3 后本轮拉取不得推进 A 游标；重试删除 B 成功后必须拉回 A v3
            val u2 = "single-9t-403-cursor"
            val u2Ics = singleEventResource(u2, "DTSTART;TZID=Asia/Shanghai:20260421T090000", "DTEND;TZID=Asia/Shanghai:20260421T100000")
            fake.putResource("/user/work/", "$u2.ics", u2Ics)
            assertEquals(1, sync().pulledInserted)
            val e2 = events.listByCalendar(work.id).single { it.uid == u2 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u2.ics") {
                    fake.putResource("/user/work/", "$u2.ics", u2Ics.replace("SUMMARY:$u2", "SUMMARY:cursor-v2"))
                }
                null
            }
            events.move(e2.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored2 = events.restoreRemoteVersion(e2.id)!!
            val tombstone2 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u2 && it.deletedAtMs != null }
            fake.putResource("/user/work/", "$u2.ics", u2Ics.replace("SUMMARY:$u2", "SUMMARY:cursor-v3"))
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/$u2.ics") MockResponse().setResponseCode(403) else null
            }
            val forbiddenRes = sync()
            fake.beforeProcessing = null
            assertEquals(1, forbiddenRes.pushErrors)
            assertEquals(SyncStatus.ERROR, events.get(tombstone2.id)!!.syncStatus)
            assertNotNull(outbox.get(tombstone2.id)?.targetHref)
            // work 游标仍应为 NULL（因 A 上仍有 ERROR 态探测门禁），本地还原行仍保持 v2
            assertNull(calendars.get(work.id)!!.ctag)
            assertNull(calendars.get(work.id)!!.syncToken)
            assertEquals("cursor-v2", events.get(restored2.id)!!.summary)

            // 解除 403 后点击「重试删除」：本轮删掉 B 备份并把 A 的 v3 拉回本地
            events.clearError(tombstone2.id)
            val afterRetry = sync()
            assertEquals(afterRetry.errors.toString(), emptyList<String>(), afterRetry.errors)
            assertNull(fake.resource("/user/personal/", "$u2.ics"))
            assertEquals("cursor-v3", events.get(restored2.id)!!.summary)
            assertEquals(SyncStatus.CLEAN, events.get(restored2.id)!!.syncStatus)

            // Subcase 3：UID 含空格（recur 8001）时，custom.ics（主行）与 recur%208001.ics（例外行）共迁 B 不得以编码/未编码差撞 412
            val spaceUid = "recur 8001"
            val spaceMasterIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$spaceUid
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:20260501T090000
                DTEND;TZID=Asia/Shanghai:20260501T100000
                RRULE:FREQ=WEEKLY;COUNT=4
                SUMMARY:space-master
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            val spaceExIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$spaceUid
                RECURRENCE-ID;TZID=Asia/Shanghai:20260508T090000
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:20260508T110000
                DTEND;TZID=Asia/Shanghai:20260508T120000
                SUMMARY:space-ex
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            fake.putResource("/user/work/", "custom.ics", spaceMasterIcs)
            fake.putResource("/user/work/", "recur%208001.ics", spaceExIcs)
            assertEquals(2, sync().pulledInserted)
            val mSpace = events.listByCalendar(work.id).single { it.uid == spaceUid && it.recurrenceId == null }
            val exSpace = events.listByCalendar(work.id).single { it.uid == spaceUid && it.recurrenceId != null }
            events.move(mSpace.id, personal.id)
            assertEquals("/user/personal/recur%208001.ics", outbox.get(mSpace.id)!!.targetHref)
            assertEquals("/user/personal/recur%208001-${exSpace.id}.ics", outbox.get(exSpace.id)!!.targetHref)

            val movedSpace = sync()
            assertEquals(movedSpace.errors.toString(), emptyList<String>(), movedSpace.errors)
            assertNull(fake.resource("/user/work/", "custom.ics"))
            assertNull(fake.resource("/user/work/", "recur%208001.ics"))
            assertNotNull(fake.resource("/user/personal/", "recur%208001.ics"))
            assertNotNull(fake.resource("/user/personal/", "recur%208001-${exSpace.id}.ics"))
            assertEquals(SyncStatus.CLEAN, events.get(mSpace.id)!!.syncStatus)
            assertEquals(SyncStatus.CLEAN, events.get(exSpace.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9u：Round 17 三项回归（探测与删备份间隙失源不丢、MOVE转DELETE还原清理B副本、等价百分号编码判重防撞）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. 探测 GET A 返回 200 后、DELETE B 执行前另一客户端删除 A：DELETE B 后复核发现 A 已失，必须立即重建救回 A
            val u1 = "single-9u-window"
            val u1Ics = singleEventResource(u1, "DTSTART;TZID=Asia/Shanghai:20260422T090000", "DTEND;TZID=Asia/Shanghai:20260422T100000")
            fake.putResource("/user/work/", "$u1.ics", u1Ics)
            assertEquals(1, sync().pulledInserted)
            val e1 = events.listByCalendar(work.id).single { it.uid == u1 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u1.ics") {
                    fake.putResource("/user/work/", "$u1.ics", u1Ics.replace("SUMMARY:$u1", "SUMMARY:window-v2"))
                }
                null
            }
            events.move(e1.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored1 = events.restoreRemoteVersion(e1.id)!!
            val tombstone1 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u1 && it.deletedAtMs != null }

            // 模拟：pre-probe GET work 返回 200 后，DELETE personal 到达瞬间 work 上的资源已被他端删去
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/$u1.ics") {
                    fake.deleteResource("/user/work/", "$u1.ics")
                }
                null
            }
            val windowRes = sync()
            fake.beforeProcessing = null
            assertEquals(windowRes.errors.toString(), emptyList<String>(), windowRes.errors)
            assertNotNull(fake.resource("/user/work/", "$u1.ics"))
            assertNull(fake.resource("/user/personal/", "$u1.ics"))
            val rescued1 = events.get(restored1.id)!!
            assertEquals(work.id, rescued1.calendarId)
            assertEquals("window-v2", rescued1.summary)
            assertEquals(SyncStatus.CLEAN, rescued1.syncStatus)
            assertNull(events.get(tombstone1.id))
            assertTrue(outbox.listAll().isEmpty())

            // 2. MOVE(A→B) 写 B 成功后源 DELETE A 503 → 本地删除（MOVE 转 DELETE）→ A 412 → 「放弃删除，恢复事件」必须生成 B 备份墓碑并清理 B
            val u2 = "single-9u-move-del"
            val u2Ics = singleEventResource(u2, "DTSTART;TZID=Asia/Shanghai:20260423T090000", "DTEND;TZID=Asia/Shanghai:20260423T100000")
            fake.putResource("/user/work/", "$u2.ics", u2Ics)
            assertEquals(1, sync().pulledInserted)
            val e2 = events.listByCalendar(work.id).single { it.uid == u2 }
            events.move(e2.id, personal.id)
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u2.ics") MockResponse().setResponseCode(503) else null
            }
            assertEquals(1, sync().pushRetrying)
            fake.beforeProcessing = null

            // 本地删除使清理态 MOVE 转为同时指向 A/B 的 DELETE，接着 A 遇 412
            events.delete(e2.id)
            fake.putResource("/user/work/", "$u2.ics", u2Ics.replace("SUMMARY:$u2", "SUMMARY:move-del-v2"))
            assertEquals(1, sync().pushConflicts)
            val restored2 = events.restoreRemoteVersion(e2.id)!!
            assertEquals(work.id, restored2.calendarId)
            assertEquals("move-del-v2", restored2.summary)
            assertEquals(SyncStatus.CLEAN, restored2.syncStatus)
            val tomb2 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u2 && it.deletedAtMs != null }
            assertEquals("/user/personal/$u2.ics", tomb2.remoteHref)
            assertEquals("/user/work/$u2.ics", outbox.get(tomb2.id)!!.targetHref)

            val cleaned2 = sync()
            assertEquals(cleaned2.errors.toString(), emptyList<String>(), cleaned2.errors)
            assertNull(fake.resource("/user/personal/", "$u2.ics"))
            assertNotNull(fake.resource("/user/work/", "$u2.ics"))
            assertTrue(events.listByCalendar(personal.id, includeDeleted = true).isEmpty())
            assertTrue(outbox.listAll().isEmpty())

            // 3. 等价百分号编码（%72ecur%208001.ics 与 recur%208001.ics）在跨日历共迁时必须判重避让
            val eqUid = "recur 8001"
            val eqMasterIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$eqUid
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:20260601T090000
                DTEND;TZID=Asia/Shanghai:20260601T100000
                RRULE:FREQ=WEEKLY;COUNT=4
                SUMMARY:eq-master
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            val eqExIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$eqUid
                RECURRENCE-ID;TZID=Asia/Shanghai:20260608T090000
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:20260608T110000
                DTEND;TZID=Asia/Shanghai:20260608T120000
                SUMMARY:eq-ex
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            fake.putResource("/user/work/", "custom-eq.ics", eqMasterIcs)
            fake.putResource("/user/work/", "%72ecur%208001.ics", eqExIcs)
            assertEquals(2, sync().pulledInserted)
            val mEq = events.listByCalendar(work.id).single { it.uid == eqUid && it.recurrenceId == null }
            val exEq = events.listByCalendar(work.id).single { it.uid == eqUid && it.recurrenceId != null }
            events.move(mEq.id, personal.id)
            assertEquals("/user/personal/recur%208001.ics", outbox.get(mEq.id)!!.targetHref)
            assertEquals("/user/personal/recur%208001-${exEq.id}.ics", outbox.get(exEq.id)!!.targetHref)

            fake.clearLog()
            val movedEq = sync()
            assertEquals(movedEq.errors.toString(), emptyList<String>(), movedEq.errors)
            assertNull(fake.resource("/user/work/", "custom-eq.ics"))
            assertNull(fake.resource("/user/work/", "%72ecur%208001.ics"))
            assertNotNull(fake.resource("/user/personal/", "recur%208001.ics"))
            assertNotNull(fake.resource("/user/personal/", "recur%208001-${exEq.id}.ics"))
            assertEquals(SyncStatus.CLEAN, events.get(mEq.id)!!.syncStatus)
            assertEquals(SyncStatus.CLEAN, events.get(exEq.id)!!.syncStatus)
        }
    }

    @Test
    fun `场景 9v：Round 18 三项回归（B迁回A期间A再失不丢、A被异物占用换路径重建、例外发起共迁兄弟不撞发起行目标）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. 首次探测 A 即 404 ⇒ 恢复改排为 B→A 的 MOVE；写回 A 后、删除 B 期间 A 再次消失：步骤 2 之后必须复核目标副本，绝不能确认成功后被 Phase C 删掉本地行
            val u1 = "single-9v-lost-again"
            val u1Ics = singleEventResource(u1, "DTSTART;TZID=Asia/Shanghai:20260422T090000", "DTEND;TZID=Asia/Shanghai:20260422T100000")
            fake.putResource("/user/work/", "$u1.ics", u1Ics)
            assertEquals(1, sync().pulledInserted)
            val e1 = events.listByCalendar(work.id).single { it.uid == u1 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u1.ics") {
                    fake.putResource("/user/work/", "$u1.ics", u1Ics.replace("SUMMARY:$u1", "SUMMARY:lost-again-v2"))
                }
                null
            }
            events.move(e1.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored1 = events.restoreRemoteVersion(e1.id)!!
            val tombstone1 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u1 && it.deletedAtMs != null }
            assertEquals("/user/work/$u1.ics", outbox.get(tombstone1.id)!!.targetHref)

            // 他端先删掉 A：备份墓碑的探测门禁首次探测即 404，恢复改排为 B→A 的 MOVE
            fake.deleteResource("/user/work/", "$u1.ics")
            val requeued1 = sync()
            assertEquals(requeued1.errors.toString(), emptyList<String>(), requeued1.errors)
            assertNull(fake.resource("/user/work/", "$u1.ics"))
            assertNotNull(fake.resource("/user/personal/", "$u1.ics"))
            assertNull(events.get(tombstone1.id))
            assertEquals(OutboxOpKind.MOVE, outbox.get(restored1.id)!!.opKind)
            assertEquals("/user/work/$u1.ics", outbox.get(restored1.id)!!.targetHref)

            // MOVE 步骤 1 写回 A 成功；步骤 2 删除 B 到达瞬间 A 再次被他端删去
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/$u1.ics") {
                    fake.deleteResource("/user/work/", "$u1.ics")
                }
                null
            }
            val againRes = sync()
            fake.beforeProcessing = null
            assertEquals(againRes.errors.toString(), emptyList<String>(), againRes.errors)
            assertNotNull(fake.resource("/user/work/", "$u1.ics"))
            assertNull(fake.resource("/user/personal/", "$u1.ics"))
            val againRow = events.get(restored1.id)!!
            assertEquals(work.id, againRow.calendarId)
            assertEquals("/user/work/$u1.ics", againRow.remoteHref)
            assertEquals("lost-again-v2", againRow.summary)
            assertEquals(SyncStatus.CLEAN, againRow.syncStatus)
            assertTrue(outbox.listAll().isEmpty())

            // 2. 删除 B 后二次探测发现 A 已被不同 UID 占用：重建必须改用 <uid>-<id>.ics，而不是对原路径 CREATE 撞 412 落 ERROR
            val u2 = "single-9v-occupied"
            val foreignUid = "single-9v-foreign"
            val u2Ics = singleEventResource(u2, "DTSTART;TZID=Asia/Shanghai:20260423T090000", "DTEND;TZID=Asia/Shanghai:20260423T100000")
            fake.putResource("/user/work/", "$u2.ics", u2Ics)
            assertEquals(1, sync().pulledInserted)
            val e2 = events.listByCalendar(work.id).single { it.uid == u2 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u2.ics") {
                    fake.putResource("/user/work/", "$u2.ics", u2Ics.replace("SUMMARY:$u2", "SUMMARY:occupied-v2"))
                }
                null
            }
            events.move(e2.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored2 = events.restoreRemoteVersion(e2.id)!!
            val tombstone2 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u2 && it.deletedAtMs != null }
            assertEquals("/user/work/$u2.ics", outbox.get(tombstone2.id)!!.targetHref)

            val foreignIcs = singleEventResource(foreignUid, "DTSTART;TZID=Asia/Shanghai:20260424T090000", "DTEND;TZID=Asia/Shanghai:20260424T100000")
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/$u2.ics") {
                    fake.putResource("/user/work/", "$u2.ics", foreignIcs)
                }
                null
            }
            val occupiedRes = sync()
            fake.beforeProcessing = null
            assertEquals(occupiedRes.errors.toString(), emptyList<String>(), occupiedRes.errors)
            assertEquals(0, occupiedRes.pushErrors)
            assertNull(fake.resource("/user/personal/", "$u2.ics"))
            assertTrue(fake.resource("/user/work/", "$u2.ics")!!.ics.contains("UID:$foreignUid"))
            assertNotNull(fake.resource("/user/work/", "$u2-${restored2.id}.ics"))
            val rescued2 = events.get(restored2.id)!!
            assertEquals(work.id, rescued2.calendarId)
            assertEquals("/user/work/$u2-${restored2.id}.ics", rescued2.remoteHref)
            assertEquals("occupied-v2", rescued2.summary)
            assertEquals(SyncStatus.CLEAN, rescued2.syncStatus)
            assertNull(events.get(tombstone2.id))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == foreignUid && it.syncStatus == SyncStatus.CLEAN })
            assertTrue(outbox.listAll().isEmpty())

            // 3. 从分离例外发起共迁：发起行按自身文件名（等价解码后为 custom.ics）选定目标后，兄弟例外不得再被分配到同一路径
            val coUid = "co-migrate-9v"
            val coMasterIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$coUid
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:20260706T090000
                DTEND;TZID=Asia/Shanghai:20260706T100000
                RRULE:FREQ=WEEKLY;COUNT=4
                SUMMARY:co-master
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            fun coException(recurrenceId: String, summary: String) = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$coUid
                RECURRENCE-ID;TZID=Asia/Shanghai:$recurrenceId
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:${recurrenceId}
                DTEND;TZID=Asia/Shanghai:${recurrenceId.substring(0, 8)}120000
                SUMMARY:$summary
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            fake.putResource("/user/work/", "$coUid.ics", coMasterIcs)
            fake.putResource("/user/work/", "custom.ics", coException("20260713T090000", "co-ex-1"))
            fake.putResource("/user/work/", "%63ustom.ics", coException("20260720T090000", "co-ex-2"))
            assertEquals(3, sync().pulledInserted)
            val mCo = events.listByCalendar(work.id).single { it.uid == coUid && it.recurrenceId == null }
            val exCo1 = events.listByCalendar(work.id).single { it.remoteHref == "/user/work/custom.ics" }
            val exCo2 = events.listByCalendar(work.id).single { it.remoteHref == "/user/work/%63ustom.ics" }
            events.move(exCo2.id, personal.id)
            assertEquals("/user/personal/custom.ics", outbox.get(exCo2.id)!!.targetHref)
            assertEquals("/user/personal/$coUid.ics", outbox.get(mCo.id)!!.targetHref)
            assertEquals("/user/personal/$coUid-${exCo1.id}.ics", outbox.get(exCo1.id)!!.targetHref)

            val coRes = sync()
            assertEquals(coRes.errors.toString(), emptyList<String>(), coRes.errors)
            assertEquals(0, coRes.pushErrors)
            assertNull(fake.resource("/user/work/", "custom.ics"))
            assertNull(fake.resource("/user/work/", "%63ustom.ics"))
            assertNull(fake.resource("/user/work/", "$coUid.ics"))
            assertNotNull(fake.resource("/user/personal/", "custom.ics"))
            assertNotNull(fake.resource("/user/personal/", "$coUid.ics"))
            assertNotNull(fake.resource("/user/personal/", "$coUid-${exCo1.id}.ics"))
            assertEquals(SyncStatus.CLEAN, events.get(mCo.id)!!.syncStatus)
            assertEquals(SyncStatus.CLEAN, events.get(exCo1.id)!!.syncStatus)
            assertEquals(SyncStatus.CLEAN, events.get(exCo2.id)!!.syncStatus)
            assertEquals(3, events.listByCalendar(personal.id).count { it.uid == coUid })
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    @Test
    fun `场景 9w：Round 19 补充回归（仅清理态 MOVE 重试时目标与源皆已不在则在目标日历重建、例外自身文件名已被目标日历同 UID 存活行占用时避让）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. 还原改排为 B→A 的 MOVE：步骤 1 写回 A 成功、步骤 2 删 B 被 503 拦下（停在仅清理态）；
            //    其间他端把 A 与 B 都删掉：下轮清理入口预检发现目标已失、源也已不在 ⇒ 两端皆无，必须直接在 A 重建，而不是退回源日历后再落 ERROR
            val u1 = "single-9w-both-gone"
            val u1Ics = singleEventResource(u1, "DTSTART;TZID=Asia/Shanghai:20260425T090000", "DTEND;TZID=Asia/Shanghai:20260425T100000")
            fake.putResource("/user/work/", "$u1.ics", u1Ics)
            assertEquals(1, sync().pulledInserted)
            val e1 = events.listByCalendar(work.id).single { it.uid == u1 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u1.ics") {
                    fake.putResource("/user/work/", "$u1.ics", u1Ics.replace("SUMMARY:$u1", "SUMMARY:both-gone-v2"))
                }
                null
            }
            events.move(e1.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored1 = events.restoreRemoteVersion(e1.id)!!
            val tombstone1 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u1 && it.deletedAtMs != null }
            fake.deleteResource("/user/work/", "$u1.ics")
            assertEquals(emptyList<String>(), sync().errors)
            assertNull(events.get(tombstone1.id))
            assertEquals(OutboxOpKind.MOVE, outbox.get(restored1.id)!!.opKind)

            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/$u1.ics") MockResponse().setResponseCode(503) else null
            }
            val retryRes = sync()
            fake.beforeProcessing = null
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), retryRes.errors)
            assertEquals(1, retryRes.pushRetrying)
            assertNotNull(fake.resource("/user/work/", "$u1.ics"))
            assertNotNull(fake.resource("/user/personal/", "$u1.ics"))
            val cleanupOp = outbox.get(restored1.id)!!
            assertEquals(OutboxOpKind.MOVE, cleanupOp.opKind)
            assertNull(cleanupOp.targetHref)
            assertEquals("/user/personal/$u1.ics", cleanupOp.oldRemoteHref)

            clock.current += 60_000L
            fake.deleteResource("/user/work/", "$u1.ics")
            fake.deleteResource("/user/personal/", "$u1.ics")
            val rebuiltRes = sync()
            assertEquals(rebuiltRes.errors.toString(), emptyList<String>(), rebuiltRes.errors)
            assertEquals(0, rebuiltRes.pushErrors)
            assertEquals(0, rebuiltRes.pushRetrying)
            assertNull(fake.resource("/user/personal/", "$u1.ics"))
            assertTrue(fake.resource("/user/work/", "$u1.ics")!!.ics.contains("SUMMARY:both-gone-v2"))
            val rebuilt1 = events.get(restored1.id)!!
            assertEquals(work.id, rebuilt1.calendarId)
            assertEquals("/user/work/$u1.ics", rebuilt1.remoteHref)
            assertEquals("both-gone-v2", rebuilt1.summary)
            assertEquals(SyncStatus.CLEAN, rebuilt1.syncStatus)
            assertTrue(outbox.listAll().isEmpty())

            // 2. 例外自身文件名 custom.ics 在目标日历已被同 UID 的存活例外占用：迁入时必须避让到 <uid>-<id>.ics，而不是撞 412 落 ERROR
            val ocUid = "co-occupied-9w"
            val ocMasterIcs = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$ocUid
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:20260803T090000
                DTEND;TZID=Asia/Shanghai:20260803T100000
                RRULE:FREQ=WEEKLY;COUNT=4
                SUMMARY:oc-master
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            fun ocException(recurrenceId: String, summary: String) = """
                BEGIN:VCALENDAR
                VERSION:2.0
                PRODID:-//CalWidgetTest//EN
                BEGIN:VEVENT
                UID:$ocUid
                RECURRENCE-ID;TZID=Asia/Shanghai:$recurrenceId
                DTSTAMP:20260401T000000Z
                DTSTART;TZID=Asia/Shanghai:${recurrenceId}
                DTEND;TZID=Asia/Shanghai:${recurrenceId.substring(0, 8)}120000
                SUMMARY:$summary
                END:VEVENT
                END:VCALENDAR
            """.trimIndent()
            fake.putResource("/user/work/", "$ocUid.ics", ocMasterIcs)
            fake.putResource("/user/work/", "custom.ics", ocException("20260810T090000", "oc-ex-1"))
            fake.putResource("/user/personal/", "custom.ics", ocException("20260817T090000", "oc-ex-2"))
            assertEquals(3, sync().pulledInserted)
            val mOc = events.listByCalendar(work.id).single { it.uid == ocUid && it.recurrenceId == null }
            val exOc1 = events.listByCalendar(work.id).single { it.remoteHref == "/user/work/custom.ics" }
            val exOc2 = events.listByCalendar(personal.id).single { it.remoteHref == "/user/personal/custom.ics" }
            events.move(exOc1.id, personal.id)
            assertEquals("/user/personal/$ocUid-${exOc1.id}.ics", outbox.get(exOc1.id)!!.targetHref)
            assertEquals("/user/personal/$ocUid.ics", outbox.get(mOc.id)!!.targetHref)

            val ocRes = sync()
            assertEquals(ocRes.errors.toString(), emptyList<String>(), ocRes.errors)
            assertEquals(0, ocRes.pushErrors)
            assertNull(fake.resource("/user/work/", "custom.ics"))
            assertNull(fake.resource("/user/work/", "$ocUid.ics"))
            assertTrue(fake.resource("/user/personal/", "custom.ics")!!.ics.contains("SUMMARY:oc-ex-2"))
            assertNotNull(fake.resource("/user/personal/", "$ocUid.ics"))
            assertTrue(fake.resource("/user/personal/", "$ocUid-${exOc1.id}.ics")!!.ics.contains("SUMMARY:oc-ex-1"))
            assertEquals("/user/personal/$ocUid-${exOc1.id}.ics", events.get(exOc1.id)!!.remoteHref)
            assertEquals(SyncStatus.CLEAN, events.get(mOc.id)!!.syncStatus)
            assertEquals(SyncStatus.CLEAN, events.get(exOc1.id)!!.syncStatus)
            assertEquals(SyncStatus.CLEAN, events.get(exOc2.id)!!.syncStatus)
            assertEquals(3, events.listByCalendar(personal.id).count { it.uid == ocUid })
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    @Test
    fun `场景 9x：Round 20 三项回归（备用路径撞 412 采纳自有旧版以 If-Match 重推不吞在途编辑、备份删除前发现源被占不删唯一副本、备份已删后源被占经 503 退避仍本地重建）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            assertEquals(emptyList<String>(), sync().errors)

            // 1. sol Round 19 P1：B→A 回迁期间，DELETE B 在途 A 被外来 UID 占用：重建 PUT 改走备用路径，服务端已落盘但响应丢失（503）⇒ 退避保留；
            //    期间本地改标题。重试撞 412 时备用路径上正是本行自己提交过、但结果未知的那份旧版本。
            //    Round 30 契约（r30-spec.md Q2 表第 2 行：备用路径「只有预记账、503 或本次 412 ⇒ 只可探测……已有同正文亦不绑定、不发 If-Match、不删源、不把行变 CLEAN」）：
            //    结果未知的新目标写入不能凭提交记录认领 ⇒ 行进入可处理的 ERROR（不绑定、不重推），
            //    备用路径上的副本与本地最新稿都保留；用户核对后「使用远端版本」建立绑定，再补回本地标题才是合法的 If-Match 条件 UPDATE。
            val u1 = "single-9x-fallback-412"
            val foreign1 = "single-9x-foreign-1"
            val u1Ics = singleEventResource(u1, "DTSTART;TZID=Asia/Shanghai:20260427T090000", "DTEND;TZID=Asia/Shanghai:20260427T100000")
            fake.putResource("/user/work/", "$u1.ics", u1Ics)
            assertEquals(1, sync().pulledInserted)
            val e1 = events.listByCalendar(work.id).single { it.uid == u1 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u1.ics") {
                    fake.putResource("/user/work/", "$u1.ics", u1Ics.replace("SUMMARY:$u1", "SUMMARY:fallback-412-v2"))
                }
                null
            }
            events.move(e1.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored1 = events.restoreRemoteVersion(e1.id)!!
            val tombstone1 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u1 && it.deletedAtMs != null }
            assertEquals("/user/work/$u1.ics", outbox.get(tombstone1.id)!!.targetHref)
            val fallback1 = "/user/work/$u1-${restored1.id}.ics"
            val foreign1Ics = singleEventResource(foreign1, "DTSTART;TZID=Asia/Shanghai:20260428T090000", "DTEND;TZID=Asia/Shanghai:20260428T100000")
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == "/user/personal/$u1.ics" -> {
                        fake.putResource("/user/work/", "$u1.ics", foreign1Ics)
                        null
                    }
                    // 重建 PUT 已被服务端保存，响应丢失
                    req.method == "PUT" && req.path == fallback1 && req.getHeader("If-None-Match") == "*" -> {
                        fake.putResource("/user/work/", "$u1-${restored1.id}.ics", req.body.readUtf8())
                        MockResponse().setResponseCode(503)
                    }
                    else -> null
                }
            }
            val res1a = sync()
            fake.beforeProcessing = null
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res1a.errors)
            assertEquals(1, res1a.pushRetrying)
            assertEquals(0, res1a.pushErrors)
            assertNull(fake.resource("/user/personal/", "$u1.ics"))
            assertTrue(fake.resource("/user/work/", "$u1.ics")!!.ics.contains("UID:$foreign1"))
            assertTrue(fake.resource("/user/work/", fallback1.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:fallback-412-v2"))
            // 丢失的提交之后、重试之前，本地又编辑了标题
            clock.current += 1000L
            events.update(restored1.id, draftOf(events.get(restored1.id)!!, editor, shanghai).copy(summary = "inflight-edit-9x"))
            clock.current += 120_000L
            // 下面只核对这一轮（重试撞 412）的请求：res1a 里的两次 DELETE（回迁的源 DELETE、备份 B 的 DELETE）都是已确认路径上的合法清理
            fake.clearLog()
            val res1 = sync()
            fake.beforeProcessing = null
            assertEquals(res1.errors.toString(), listOf("服务器返回了无法处理的响应"), res1.errors)
            assertEquals(1, res1.pushErrors)
            assertEquals(0, res1.pushConflicts)
            assertNull(fake.resource("/user/personal/", "$u1.ics"))
            assertTrue(fake.resource("/user/work/", "$u1.ics")!!.ics.contains("UID:$foreign1"))
            assertTrue(fake.resource("/user/work/", "$u1-${restored1.id}.ics")!!.ics.contains("SUMMARY:fallback-412-v2"))
            assertTrue(fake.requests("PUT").none { it.path == fallback1 && it.getHeader("If-Match") != null })
            assertTrue(fake.requests("DELETE").isEmpty())
            val row1 = events.get(restored1.id)!!
            assertEquals(work.id, row1.calendarId)
            assertNull(row1.remoteHref)
            assertEquals("inflight-edit-9x", row1.summary)
            assertEquals(SyncStatus.ERROR, row1.syncStatus)
            assertEquals(fallback1, row1.conflictRemoteHref)
            assertTrue(events.canRestoreRemoteVersion(row1))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == foreign1 && it.syncStatus == SyncStatus.CLEAN })
            // 用户核对后选择「使用远端版本」：以备用路径上那份副本建立绑定，此后它才是本行已确认的路径
            val adopted1 = events.restoreRemoteVersion(restored1.id)!!
            assertEquals(fallback1, adopted1.remoteHref)
            assertEquals("fallback-412-v2", adopted1.summary)
            assertEquals(SyncStatus.CLEAN, adopted1.syncStatus)
            // 在已确认绑定的路径上补回本地标题 ⇒ 合法的 If-Match 条件 UPDATE（对象只可能是用户刚绑定的这份副本）
            fake.clearLog()
            events.update(restored1.id, draftOf(events.get(restored1.id)!!, editor, shanghai).copy(summary = "inflight-edit-9x"))
            val res1x = sync()
            assertEquals(res1x.errors.toString(), emptyList<String>(), res1x.errors)
            assertEquals(0, res1x.pushErrors + res1x.pushConflicts)
            assertEquals(listOf(fallback1), fake.requests("PUT").map { it.path })
            assertNotNull(fake.requests("PUT").single().getHeader("If-Match"))
            assertNull(fake.resource("/user/personal/", "$u1.ics"))
            assertTrue(fake.resource("/user/work/", fallback1.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:inflight-edit-9x"))
            val row1x = events.get(restored1.id)!!
            assertEquals(work.id, row1x.calendarId)
            assertEquals(fallback1, row1x.remoteHref)
            assertEquals("inflight-edit-9x", row1x.summary)
            assertEquals(SyncStatus.CLEAN, row1x.syncStatus)
            assertNull(events.get(tombstone1.id))
            assertTrue(outbox.listAll().isEmpty())

            // 1b. 同一竞态窗口的原时序（Round 28 改写前 9x §1 的顺序）：本地编辑发生在备份 DELETE B 在途、即重建提交之前——
            //     重建 PUT 带出去的就是编辑后的正文，服务端已落盘、响应丢失（503）⇒ 退避；重试撞 412 时备用路径上正是本行提交过的正文。
            //     Round 30 契约：同正文也不绑定（无法与独立写入的相同副本区分）⇒ 可处理的 ERROR、不重推；用户核对后「使用远端版本」即绑定
            val u1b = "single-9x-edit-before-submit"
            val foreign1b = "single-9x-foreign-1b"
            val u1bIcs = singleEventResource(u1b, "DTSTART;TZID=Asia/Shanghai:20260427T090000", "DTEND;TZID=Asia/Shanghai:20260427T100000")
            fake.putResource("/user/work/", "$u1b.ics", u1bIcs)
            assertEquals(1, sync().pulledInserted)
            val e1b = events.listByCalendar(work.id).single { it.uid == u1b }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u1b.ics") {
                    fake.putResource("/user/work/", "$u1b.ics", u1bIcs.replace("SUMMARY:$u1b", "SUMMARY:fallback-412-v2"))
                }
                null
            }
            events.move(e1b.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored1b = events.restoreRemoteVersion(e1b.id)!!
            val tombstone1b = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u1b && it.deletedAtMs != null }
            val fallback1b = "/user/work/$u1b-${restored1b.id}.ics"
            val foreign1bIcs = singleEventResource(foreign1b, "DTSTART;TZID=Asia/Shanghai:20260428T090000", "DTEND;TZID=Asia/Shanghai:20260428T100000")
            var submitted1b: String? = null
            fake.beforeProcessing = { req ->
                when {
                    // 备份 DELETE B 在途：本地此刻改标题（早于重建提交）；A 同时被外来 UID 占用
                    req.method == "DELETE" && req.path == "/user/personal/$u1b.ics" -> {
                        clock.current += 1000L
                        events.update(restored1b.id, draftOf(events.get(restored1b.id)!!, editor, shanghai).copy(summary = "inflight-edit-9x-early"))
                        fake.putResource("/user/work/", "$u1b.ics", foreign1bIcs)
                        null
                    }
                    // 重建 PUT 已被服务端保存，响应丢失
                    req.method == "PUT" && req.path == fallback1b && req.getHeader("If-None-Match") == "*" -> {
                        submitted1b = req.body.readUtf8()
                        fake.putResource("/user/work/", "$u1b-${restored1b.id}.ics", submitted1b)
                        MockResponse().setResponseCode(503)
                    }
                    else -> null
                }
            }
            fake.clearLog()
            val res1b = sync()
            fake.beforeProcessing = null
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res1b.errors)
            assertEquals(1, res1b.pushRetrying)
            assertEquals(0, res1b.pushErrors)
            // 重建提交带出去的已是编辑后的正文
            assertEquals(1, fake.requests("PUT").size)
            assertTrue(checkNotNull(submitted1b).contains("SUMMARY:inflight-edit-9x-early"))
            assertTrue(fake.resource("/user/work/", fallback1b.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:inflight-edit-9x-early"))
            assertEquals("inflight-edit-9x-early", events.get(restored1b.id)!!.summary)
            assertNull(fake.resource("/user/personal/", "$u1b.ics"))
            clock.current += 120_000L
            fake.clearLog()
            val res1c = sync()
            assertEquals(res1c.errors.toString(), listOf("服务器返回了无法处理的响应"), res1c.errors)
            assertEquals(1, res1c.pushErrors)
            assertEquals(0, res1c.pushConflicts)
            // 没有任何带 If-Match 的 PUT、也没有 DELETE：备用路径上的副本与本地稿都原样保留
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            assertTrue(fake.requests("DELETE").isEmpty())
            assertNull(fake.resource("/user/personal/", "$u1b.ics"))
            assertTrue(fake.resource("/user/work/", "$u1b.ics")!!.ics.contains("UID:$foreign1b"))
            assertTrue(fake.resource("/user/work/", fallback1b.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:inflight-edit-9x-early"))
            val row1b = events.get(restored1b.id)!!
            assertEquals(work.id, row1b.calendarId)
            assertNull(row1b.remoteHref)
            assertEquals("inflight-edit-9x-early", row1b.summary)
            assertEquals(SyncStatus.ERROR, row1b.syncStatus)
            assertEquals(fallback1b, row1b.conflictRemoteHref)
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == foreign1b && it.syncStatus == SyncStatus.CLEAN })
            // 用户核对后「使用远端版本」：绑定这份副本；本地与之一致，无需再写
            val adopted1b = events.restoreRemoteVersion(restored1b.id)!!
            assertEquals(fallback1b, adopted1b.remoteHref)
            assertEquals(SyncStatus.CLEAN, adopted1b.syncStatus)
            assertEquals("inflight-edit-9x-early", adopted1b.summary)
            assertNull(events.get(tombstone1b.id))
            assertTrue(outbox.listAll().isEmpty())

            // 1c. 更窄的窗口：重建 PUT 已发出、响应尚未返回时本地改标题（提交记录里是旧标题），响应丢失（503）⇒ 退避；
            //     Round 30 契约：重试撞 412 不凭提交记录采纳 ⇒ 可处理的 ERROR；用户「使用远端版本」建立绑定后补回本地标题 ⇒ 合法的 If-Match UPDATE
            val u1c = "single-9x-edit-in-put"
            val foreign1c = "single-9x-foreign-1c"
            val u1cIcs = singleEventResource(u1c, "DTSTART;TZID=Asia/Shanghai:20260427T090000", "DTEND;TZID=Asia/Shanghai:20260427T100000")
            fake.putResource("/user/work/", "$u1c.ics", u1cIcs)
            assertEquals(1, sync().pulledInserted)
            val e1c = events.listByCalendar(work.id).single { it.uid == u1c }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u1c.ics") {
                    fake.putResource("/user/work/", "$u1c.ics", u1cIcs.replace("SUMMARY:$u1c", "SUMMARY:fallback-412-v2"))
                }
                null
            }
            events.move(e1c.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored1c = events.restoreRemoteVersion(e1c.id)!!
            val tombstone1c = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u1c && it.deletedAtMs != null }
            val fallback1c = "/user/work/$u1c-${restored1c.id}.ics"
            val foreign1cIcs = singleEventResource(foreign1c, "DTSTART;TZID=Asia/Shanghai:20260428T090000", "DTEND;TZID=Asia/Shanghai:20260428T100000")
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == "/user/personal/$u1c.ics" -> {
                        fake.putResource("/user/work/", "$u1c.ics", foreign1cIcs)
                        null
                    }
                    // PUT 在途：此刻本地改标题；服务端已保存请求里的旧标题，响应丢失
                    req.method == "PUT" && req.path == fallback1c && req.getHeader("If-None-Match") == "*" -> {
                        clock.current += 1000L
                        events.update(restored1c.id, draftOf(events.get(restored1c.id)!!, editor, shanghai).copy(summary = "inflight-edit-9x-put"))
                        fake.putResource("/user/work/", "$u1c-${restored1c.id}.ics", req.body.readUtf8())
                        MockResponse().setResponseCode(503)
                    }
                    else -> null
                }
            }
            val res1d = sync()
            fake.beforeProcessing = null
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res1d.errors)
            assertEquals(1, res1d.pushRetrying)
            assertEquals(0, res1d.pushErrors)
            assertNull(fake.resource("/user/personal/", "$u1c.ics"))
            assertTrue(fake.resource("/user/work/", fallback1c.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:fallback-412-v2"))
            assertEquals("inflight-edit-9x-put", events.get(restored1c.id)!!.summary)
            clock.current += 120_000L
            val res1e = sync()
            assertEquals(res1e.errors.toString(), listOf("服务器返回了无法处理的响应"), res1e.errors)
            assertEquals(1, res1e.pushErrors)
            assertEquals(0, res1e.pushConflicts)
            assertNull(fake.resource("/user/personal/", "$u1c.ics"))
            assertTrue(fake.resource("/user/work/", "$u1c.ics")!!.ics.contains("UID:$foreign1c"))
            // 备用路径上仍是在途那次 PUT 带出去的旧标题；本地在途编辑保留在 ERROR 行里
            assertTrue(fake.resource("/user/work/", fallback1c.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:fallback-412-v2"))
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            val row1e = events.get(restored1c.id)!!
            assertEquals(work.id, row1e.calendarId)
            assertNull(row1e.remoteHref)
            assertEquals("inflight-edit-9x-put", row1e.summary)
            assertEquals(SyncStatus.ERROR, row1e.syncStatus)
            assertEquals(fallback1c, row1e.conflictRemoteHref)
            // 用户核对后「使用远端版本」：绑定备用路径上的副本；再补回在途编辑 ⇒ 合法的 If-Match 条件 UPDATE，不被旧标题覆盖
            val adopted1c = events.restoreRemoteVersion(restored1c.id)!!
            assertEquals(fallback1c, adopted1c.remoteHref)
            assertEquals("fallback-412-v2", adopted1c.summary)
            fake.clearLog()
            events.update(restored1c.id, draftOf(events.get(restored1c.id)!!, editor, shanghai).copy(summary = "inflight-edit-9x-put"))
            val res1f = sync()
            assertEquals(res1f.errors.toString(), emptyList<String>(), res1f.errors)
            assertEquals(listOf(fallback1c), fake.requests("PUT").map { it.path })
            assertNotNull(fake.requests("PUT").single().getHeader("If-Match"))
            assertNull(fake.resource("/user/personal/", "$u1c.ics"))
            assertTrue(fake.resource("/user/work/", "$u1c.ics")!!.ics.contains("UID:$foreign1c"))
            assertTrue(fake.resource("/user/work/", fallback1c.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:inflight-edit-9x-put"))
            val row1f = events.get(restored1c.id)!!
            assertEquals(work.id, row1f.calendarId)
            assertEquals(fallback1c, row1f.remoteHref)
            assertEquals("inflight-edit-9x-put", row1f.summary)
            assertEquals(SyncStatus.CLEAN, row1f.syncStatus)
            assertNull(events.get(tombstone1c.id))
            assertTrue(outbox.listAll().isEmpty())

            // 2. sol Round 19 P2：还原后、备份墓碑首次探测前 A 已被外来 UID 占用：不得先撤回墓碑再对原路径 MOVE 撞 412 落 ERROR；
            //    删备份前核验 B 仍是本事件 ⇒ 撤回墓碑并把回迁目标改到备用路径，下轮从 B 迁往备用路径后才删除 B
            val u2 = "single-9x-preprobe-occupied"
            val foreign2 = "single-9x-foreign-2"
            val u2Ics = singleEventResource(u2, "DTSTART;TZID=Asia/Shanghai:20260429T090000", "DTEND;TZID=Asia/Shanghai:20260429T100000")
            fake.putResource("/user/work/", "$u2.ics", u2Ics)
            assertEquals(1, sync().pulledInserted)
            val e2 = events.listByCalendar(work.id).single { it.uid == u2 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u2.ics") {
                    fake.putResource("/user/work/", "$u2.ics", u2Ics.replace("SUMMARY:$u2", "SUMMARY:preprobe-v2"))
                }
                null
            }
            events.move(e2.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored2 = events.restoreRemoteVersion(e2.id)!!
            val tombstone2 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u2 && it.deletedAtMs != null }
            assertEquals("/user/work/$u2.ics", outbox.get(tombstone2.id)!!.targetHref)
            val fallback2 = "/user/work/$u2-${restored2.id}.ics"
            fake.putResource("/user/work/", "$u2.ics", singleEventResource(foreign2, "DTSTART;TZID=Asia/Shanghai:20260430T090000", "DTEND;TZID=Asia/Shanghai:20260430T100000"))
            val preRes = sync()
            assertEquals(preRes.errors.toString(), emptyList<String>(), preRes.errors)
            assertEquals(0, preRes.pushErrors)
            assertNull(events.get(tombstone2.id))
            val midOp2 = outbox.get(restored2.id)!!
            assertEquals(OutboxOpKind.MOVE, midOp2.opKind)
            assertEquals(fallback2, midOp2.targetHref)
            assertNotNull(fake.resource("/user/personal/", "$u2.ics"))
            val finRes2 = sync()
            assertEquals(finRes2.errors.toString(), emptyList<String>(), finRes2.errors)
            assertEquals(0, finRes2.pushErrors)
            assertNotNull(fake.resource("/user/work/", "$u2-${restored2.id}.ics"))
            assertTrue(fake.resource("/user/work/", "$u2-${restored2.id}.ics")!!.ics.contains("SUMMARY:preprobe-v2"))
            assertNull(fake.resource("/user/personal/", "$u2.ics"))
            assertTrue(fake.resource("/user/work/", "$u2.ics")!!.ics.contains("UID:$foreign2"))
            val row2 = events.get(restored2.id)!!
            assertEquals(work.id, row2.calendarId)
            assertEquals(fallback2, row2.remoteHref)
            assertEquals(SyncStatus.CLEAN, row2.syncStatus)
            assertTrue(outbox.listAll().isEmpty())

            // 3. sol Round 19 P2 变体：DELETE B 到达瞬间 A 被外来 UID 顶替，删除后复查恰逢一次 503 ⇒ 退避结束后下轮首次探测发现源被占且 B 已删：
            //    必须删除已成事实的墓碑并在备用路径本地重建，而不是对原路径回迁撞 412 落 ERROR、让事件在服务器上再无副本
            val u3 = "single-9x-postprobe-503"
            val foreign3 = "single-9x-foreign-3"
            val u3Ics = singleEventResource(u3, "DTSTART;TZID=Asia/Shanghai:20260504T090000", "DTEND;TZID=Asia/Shanghai:20260504T100000")
            fake.putResource("/user/work/", "$u3.ics", u3Ics)
            assertEquals(1, sync().pulledInserted)
            val e3 = events.listByCalendar(work.id).single { it.uid == u3 }
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/work/$u3.ics") {
                    fake.putResource("/user/work/", "$u3.ics", u3Ics.replace("SUMMARY:$u3", "SUMMARY:postprobe-503-v2"))
                }
                null
            }
            events.move(e3.id, personal.id)
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            val restored3 = events.restoreRemoteVersion(e3.id)!!
            val tombstone3 = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == u3 && it.deletedAtMs != null }
            assertEquals("/user/work/$u3.ics", outbox.get(tombstone3.id)!!.targetHref)
            val fallback3 = "/user/work/$u3-${restored3.id}.ics"
            val foreign3Ics = singleEventResource(foreign3, "DTSTART;TZID=Asia/Shanghai:20260505T090000", "DTEND;TZID=Asia/Shanghai:20260505T100000")
            var postProbe503 = false
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == "/user/personal/$u3.ics" -> {
                        fake.putResource("/user/work/", "$u3.ics", foreign3Ics)
                        postProbe503 = true
                        null
                    }
                    req.method == "GET" && req.path == "/user/work/$u3.ics" && postProbe503 -> {
                        postProbe503 = false
                        MockResponse().setResponseCode(503)
                    }
                    else -> null
                }
            }
            val res3a = sync()
            fake.beforeProcessing = null
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res3a.errors)
            assertNull(fake.resource("/user/personal/", "$u3.ics"))
            assertNotNull(events.get(tombstone3.id))
            assertEquals("远端服务暂时不可用（HTTP 503）", outbox.get(tombstone3.id)!!.lastError)
            assertEquals("/user/work/$u3.ics", outbox.get(tombstone3.id)!!.targetHref)
            assertNotNull(events.get(restored3.id))
            clock.current += 120_000L
            val res3b = sync()
            assertEquals(res3b.errors.toString(), emptyList<String>(), res3b.errors)
            assertEquals(0, res3b.pushErrors)
            assertEquals(0, res3b.pushConflicts)
            assertNotNull(fake.resource("/user/work/", "$u3-${restored3.id}.ics"))
            assertTrue(fake.resource("/user/work/", "$u3-${restored3.id}.ics")!!.ics.contains("SUMMARY:postprobe-503-v2"))
            assertNull(fake.resource("/user/personal/", "$u3.ics"))
            assertTrue(fake.resource("/user/work/", "$u3.ics")!!.ics.contains("UID:$foreign3"))
            val row3 = events.get(restored3.id)!!
            assertEquals(work.id, row3.calendarId)
            assertEquals(fallback3, row3.remoteHref)
            assertEquals(SyncStatus.CLEAN, row3.syncStatus)
            assertNull(events.get(tombstone3.id))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == foreign3 && it.syncStatus == SyncStatus.CLEAN })
            assertTrue(outbox.listAll().isEmpty())
        }
    }

    /** 同一资源内含「主事件 + 远端新增的分离 RECURRENCE-ID 例外」（RRULE:FREQ=DAILY;COUNT=3，UTC 时间，SEQUENCE 较高）。 */
    private fun resourceWithRemoteException(uid: String, title: String): String = (
        listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Synthetic//WorkFidelity//ZH",
            "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261001T120000Z", "SUMMARY:$title",
            "DTSTART:20261002T120000Z", "DTEND:20261002T130000Z", "RRULE:FREQ=DAILY;COUNT=3", "SEQUENCE:10", "END:VEVENT",
            "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261001T130000Z", "SUMMARY:remote-only-exception",
            "RECURRENCE-ID:20261003T120000Z", "DTSTART:20261003T150000Z", "DTEND:20261003T160000Z", "END:VEVENT",
            "END:VCALENDAR",
        )
        ).joinToString("\r\n", postfix = "\r\n")

    @Test
    fun `场景 9y：Round 20 七项回归（分叉正文不覆盖、分叉备份不删、403 不吞编辑、UPDATE 失源核验、已知旧副本对账、占位不改派目标）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val third = seedCalendar("third", "/user/third/", "第三")
            assertEquals(emptyList<String>(), sync().errors)

            /** 「步骤 2 源 DELETE 被抢先 → 冲突面板还原」前奏：还原行在 work（标题 [v2Summary]），备份墓碑在 personal 且 outbox 指回 work 原路径。 */
            suspend fun rehomed(tag: String, v2Summary: String): Triple<Event, Event, String> {
                val uid = "single-9y-$tag"
                val ics = singleEventResource(uid, "DTSTART;TZID=Asia/Shanghai:20260427T090000", "DTEND;TZID=Asia/Shanghai:20260427T100000")
                fake.putResource("/user/work/", "$uid.ics", ics)
                assertEquals(1, sync().pulledInserted)
                val original = events.listByCalendar(work.id).single { it.uid == uid }
                fake.beforeProcessing = { req ->
                    if (req.method == "DELETE" && req.path == "/user/work/$uid.ics") {
                        fake.putResource("/user/work/", "$uid.ics", ics.replace("SUMMARY:$uid", "SUMMARY:$v2Summary"))
                    }
                    null
                }
                events.move(original.id, personal.id)
                assertEquals(1, sync().pushConflicts)
                fake.beforeProcessing = null
                val restored = events.restoreRemoteVersion(original.id)!!
                val tombstone = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == uid && it.deletedAtMs != null }
                assertEquals("/user/work/$uid.ics", outbox.get(tombstone.id)!!.targetHref)
                fake.clearLog()
                return Triple(restored, tombstone, "/user/work/$uid-${restored.id}.ics")
            }
            fun foreignResource(tag: String): String = singleEventResource(
                "single-9y-foreign-$tag", "DTSTART;TZID=Asia/Shanghai:20260428T090000", "DTEND;TZID=Asia/Shanghai:20260428T100000",
            )

            // 1. sol Round 20 P1：DELETE B 在途 A 被占、本地改标题，备用路径上住着同 UID 的新版本（远端改标题并新增分离例外）时，
            //    重建 PUT 的 412 不得凭身份认领再 If-Match 整份覆盖：分叉正文原样保留在服务器上并作为快照挂到行上，行落 ERROR，
            //    本地在途编辑不被覆盖，也不插出重复行
            val (restored1, tombstone1, fallback1) = rehomed("divergent-fallback", "divergent-v2")
            val uid1 = restored1.uid
            fake.beforeProcessing = { req ->
                if (req.method == "DELETE" && req.path == "/user/personal/$uid1.ics") {
                    clock.current += 1000L
                    events.update(restored1.id, draftOf(events.get(restored1.id)!!, editor, shanghai).copy(summary = "inflight-divergent-9y"))
                    fake.putResource("/user/work/", "$uid1.ics", foreignResource("1"))
                    fake.putResource("/user/work/", "$uid1-${restored1.id}.ics", resourceWithRemoteException(uid1, "new remote title"))
                }
                null
            }
            val res1 = sync()
            fake.beforeProcessing = null
            assertEquals(listOf("服务器返回了无法处理的响应"), res1.errors)
            assertEquals(1, res1.pushErrors)
            assertNull(fake.resource("/user/personal/", "$uid1.ics"))
            assertTrue(fake.resource("/user/work/", "$uid1-${restored1.id}.ics")!!.ics.contains("SUMMARY:remote-only-exception"))
            assertTrue(fake.resource("/user/work/", "$uid1-${restored1.id}.ics")!!.ics.contains("SUMMARY:new remote title"))
            val row1 = events.get(restored1.id)!!
            assertEquals(SyncStatus.ERROR, row1.syncStatus)
            assertEquals("目标路径上已有本事件的其它版本", row1.lastError)
            assertEquals("inflight-divergent-9y", row1.summary)
            assertNull(row1.remoteHref)
            assertTrue(row1.conflictRemoteIcs!!.contains("SUMMARY:remote-only-exception"))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == uid1 })
            assertEquals(0, events.listByCalendar(personal.id).count { it.uid == uid1 })
            assertNull(events.get(tombstone1.id))
            assertTrue(outbox.listAll().isEmpty())

            // 2. sol Round 20 P1：删备份前核验 B 时发现 B 已被他端修改（新标题 + 新增例外）：不得用刚读到的 B 新 ETag 授权删除；
            //    迁回后步骤 2 的 DELETE 只以墓碑记录的已知 ETag 为前置 ⇒ 412 ⇒ 冲突面板，B 与其例外原样保留
            val (restored2, tombstone2, fallback2) = rehomed("changed-backup", "changed-backup-v2")
            val uid2 = restored2.uid
            fake.putResource("/user/work/", "$uid2.ics", foreignResource("2"))
            fake.putResource("/user/personal/", "$uid2.ics", resourceWithRemoteException(uid2, "new backup title"))
            val newBackupEtag = fake.resource("/user/personal/", "$uid2.ics")!!.etag
            val res2a = sync()
            val res2b = sync()
            assertEquals(res2a.errors.toString(), emptyList<String>(), res2a.errors)
            assertEquals(listOf("远端与本地修改冲突"), res2b.errors)
            assertEquals(0, res2b.pushErrors)
            assertEquals(1, res2b.pushConflicts)
            assertNotNull(fake.resource("/user/personal/", "$uid2.ics"))
            assertTrue(fake.resource("/user/personal/", "$uid2.ics")!!.ics.contains("SUMMARY:remote-only-exception"))
            // Round 30 修复轮 3（终审裁决 §3 / §4）：B 已被他端换版，步骤 2 的 DELETE 只以墓碑记录的已知 ETag 为前置——预检已读到换版，
            // 禁止发送已知过期的 If-Match ⇒ 零 DELETE，直接以这次 B 的读取落冲突；B 与其例外原样保留
            //（原断言：恰好 1 次对 B 的 DELETE 且不带新 ETag）
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/$uid2.ics" })
            assertTrue(fake.resource("/user/work/", "$uid2-${restored2.id}.ics")!!.ics.contains("SUMMARY:changed-backup-v2"))
            val row2 = events.get(restored2.id)!!
            assertEquals(SyncStatus.ERROR, row2.syncStatus)
            assertEquals("changed-backup-v2", row2.summary)
            assertEquals(fallback2, row2.remoteHref)
            assertTrue(row2.conflictRemoteIcs!!.contains("SUMMARY:remote-only-exception"))
            assertEquals(EtagNormalizer.normalize(newBackupEtag), EtagNormalizer.normalize(row2.conflictRemoteEtag!!))
            val op2 = outbox.get(restored2.id)!!
            assertEquals(OutboxOpKind.MOVE, op2.opKind)
            assertNull(op2.targetHref)
            assertNull(events.get(tombstone2.id))

            // 3. sol Round 20 P1：备用路径上本行自己提交过、结果未知的旧版本（重建 PUT 已被服务端保存、响应丢失），重试撞 412。
            //    Round 30 契约：结果未知的新目标写入不凭提交记录认领 ⇒ 先落可处理的 ERROR；用户「使用远端版本」绑定后补回本地标题，
            //    这次 If-Match UPDATE 被永久拒绝（403）且远端已被换成新正文：行仍落 ERROR，Phase C 不得用远端正文覆盖本地编辑；
            //    远端只存为快照，也不插出重复行
            val (restored3, tombstone3, fallback3) = rehomed("fallback-403", "fallback-403-v2")
            val uid3 = restored3.uid
            val baseline3 = events.get(restored3.id)!!.icalendarData
            var rejectUpdate = false
            var rebuildLost = false
            fake.beforeProcessing = { req ->
                when {
                    req.method == "DELETE" && req.path == "/user/personal/$uid3.ics" -> {
                        fake.putResource("/user/work/", "$uid3.ics", foreignResource("3"))
                        null
                    }
                    // 重建 PUT 已被服务端保存，响应丢失（退避后再试）
                    req.method == "PUT" && req.path == fallback3 && req.getHeader("If-None-Match") == "*" && !rebuildLost -> {
                        rebuildLost = true
                        fake.putResource("/user/work/", "$uid3-${restored3.id}.ics", req.body.readUtf8())
                        MockResponse().setResponseCode(503)
                    }
                    req.method == "PUT" && req.path == fallback3 && req.getHeader("If-Match") != null && rejectUpdate -> {
                        fake.putResource("/user/work/", "$uid3-${restored3.id}.ics", baseline3.replace("SUMMARY:fallback-403-v2", "SUMMARY:fallback-403-v4"))
                        MockResponse().setResponseCode(403)
                    }
                    else -> null
                }
            }
            // （DELETE B 后复查才发现 A 被占 ⇒ 当场在备用路径重建，响应丢失 ⇒ 退避）
            val res3a = sync(forceFullPull = true)
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res3a.errors)
            assertEquals(1, res3a.pushRetrying)
            assertEquals(0, res3a.pushErrors)
            assertNull(fake.resource("/user/personal/", "$uid3.ics"))
            assertTrue(fake.resource("/user/work/", "$uid3-${restored3.id}.ics")!!.ics.contains("SUMMARY:fallback-403-v2"))
            assertEquals("fallback-403-v2", events.get(restored3.id)!!.summary)
            // 丢失的提交之后、重试之前，本地又编辑了标题
            clock.current += 1000L
            events.update(restored3.id, draftOf(events.get(restored3.id)!!, editor, shanghai).copy(summary = "inflight-403-9y"))
            // 退避后重试：Round 30 契约——412 不凭提交记录认领，行先进入可处理的 ERROR（不绑定迁入路径，不重推）
            clock.current += 120_000L
            val res3 = sync()
            fake.beforeProcessing = null
            assertEquals(res3.errors.toString(), listOf("服务器返回了无法处理的响应"), res3.errors)
            assertEquals(1, res3.pushErrors)
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            assertEquals(SyncStatus.ERROR, events.get(restored3.id)!!.syncStatus)
            assertNull(events.get(restored3.id)!!.remoteHref)
            // 用户核对后「使用远端版本」：绑定备用路径上的副本；在已确认绑定的路径上补回本地标题 ⇒ 合法的 If-Match UPDATE，被永久拒绝（403）
            val adopted3 = events.restoreRemoteVersion(restored3.id)!!
            assertEquals(fallback3, adopted3.remoteHref)
            assertEquals("fallback-403-v2", adopted3.summary)
            events.update(restored3.id, draftOf(events.get(restored3.id)!!, editor, shanghai).copy(summary = "inflight-403-9y"))
            fake.beforeProcessing = { req ->
                when {
                    req.method == "PUT" && req.path == fallback3 && req.getHeader("If-Match") != null -> {
                        fake.putResource("/user/work/", "$uid3-${restored3.id}.ics", baseline3.replace("SUMMARY:fallback-403-v2", "SUMMARY:fallback-403-v4"))
                        MockResponse().setResponseCode(403)
                    }
                    else -> null
                }
            }
            val res3upd = sync()
            fake.beforeProcessing = null
            assertEquals(1, res3upd.pushErrors)
            // Round 24 起：UPDATE 被永久拒绝时推送阶段先 GET 绑定路径并存快照（来源 href = 绑定路径），拉取按同 ETag 去重，不再补报冲突
            assertEquals(0, res3upd.pulledConflicts)
            assertEquals(listOf("服务器拒绝访问"), res3upd.errors.map { it.substringBefore("（") })
            val row3 = events.get(restored3.id)!!
            assertEquals("inflight-403-9y", row3.summary)
            assertEquals(SyncStatus.ERROR, row3.syncStatus)
            assertTrue(row3.conflictRemoteIcs!!.contains("SUMMARY:fallback-403-v4"))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == uid3 })
            assertTrue(fake.resource("/user/work/", "$uid3-${restored3.id}.ics")!!.ics.contains("SUMMARY:fallback-403-v4"))
            assertNull(events.get(tombstone3.id))
            // 3a. 同一场景的原时序（Round 28 改写前 9y §3 的顺序）：第一次本地编辑发生在备份 DELETE B 在途、即重建提交之前，
            //     重建 PUT 带出去的是这一次编辑后的正文，服务端已落盘、响应丢失（503）；丢失之后、重试之前本地又编辑了一次。
            //     Round 30 契约：退避后重试撞 412 不凭提交记录采纳 ⇒ 先落可处理的 ERROR；用户「使用远端版本」绑定后补回第二次编辑，
            //     这次 If-Match UPDATE 被永久拒绝（403）且远端已被换成新正文：行仍落 ERROR，Phase C 不得用远端正文覆盖第二次编辑，
            //     远端只存为快照，也不插出重复行
            val (restored3a, tombstone3a, fallback3a) = rehomed("fallback-403-early", "fallback-403-early-v2")
            val uid3a = restored3a.uid
            val base3a = events.get(restored3a.id)!!.icalendarData
            var rejectUpdate3a = false
            var rebuildLost3a = false
            fake.beforeProcessing = { req ->
                when {
                    // 备份 DELETE B 在途：本地此刻第一次改标题（早于重建提交）；A 同时被外来 UID 占用
                    req.method == "DELETE" && req.path == "/user/personal/$uid3a.ics" -> {
                        clock.current += 1000L
                        events.update(restored3a.id, draftOf(events.get(restored3a.id)!!, editor, shanghai).copy(summary = "inflight-403-9y-first"))
                        fake.putResource("/user/work/", "$uid3a.ics", foreignResource("3a"))
                        null
                    }
                    // 重建 PUT 已被服务端保存，响应丢失（退避后再试）
                    req.method == "PUT" && req.path == fallback3a && req.getHeader("If-None-Match") == "*" && !rebuildLost3a -> {
                        rebuildLost3a = true
                        fake.putResource("/user/work/", "$uid3a-${restored3a.id}.ics", req.body.readUtf8())
                        MockResponse().setResponseCode(503)
                    }
                    req.method == "PUT" && req.path == fallback3a && req.getHeader("If-Match") != null && rejectUpdate3a -> {
                        fake.putResource("/user/work/", "$uid3a-${restored3a.id}.ics", base3a.replace("SUMMARY:fallback-403-early-v2", "SUMMARY:fallback-403-early-v4"))
                        MockResponse().setResponseCode(403)
                    }
                    else -> null
                }
            }
            // （DELETE B 后复查才发现 A 被占 ⇒ 当场在备用路径重建，响应丢失 ⇒ 退避）
            val res3aa = sync(forceFullPull = true)
            assertTrue(rebuildLost3a)
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res3aa.errors)
            assertEquals(1, res3aa.pushRetrying)
            assertEquals(0, res3aa.pushErrors)
            assertNull(fake.resource("/user/personal/", "$uid3a.ics"))
            // 重建提交带出去的是第一次编辑后的正文
            assertTrue(fake.resource("/user/work/", "$uid3a-${restored3a.id}.ics")!!.ics.contains("SUMMARY:inflight-403-9y-first"))
            assertEquals("inflight-403-9y-first", events.get(restored3a.id)!!.summary)
            // 丢失的提交之后、重试之前，第二次编辑
            clock.current += 1000L
            events.update(restored3a.id, draftOf(events.get(restored3a.id)!!, editor, shanghai).copy(summary = "inflight-403-9y-second"))
            // 退避后重试：Round 30 契约——412 不凭提交记录认领，行先进入可处理的 ERROR（不绑定迁入路径，不重推）
            clock.current += 120_000L
            val res3ab = sync()
            fake.beforeProcessing = null
            assertEquals(res3ab.errors.toString(), listOf("服务器返回了无法处理的响应"), res3ab.errors)
            assertEquals(1, res3ab.pushErrors)
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            assertEquals(SyncStatus.ERROR, events.get(restored3a.id)!!.syncStatus)
            assertNull(events.get(restored3a.id)!!.remoteHref)
            // 用户核对后「使用远端版本」：绑定备用路径上的副本；在已确认绑定的路径上补回第二次编辑 ⇒ 合法的 If-Match UPDATE，被永久拒绝（403）
            val adopted3a = events.restoreRemoteVersion(restored3a.id)!!
            assertEquals(fallback3a, adopted3a.remoteHref)
            assertEquals("inflight-403-9y-first", adopted3a.summary)
            events.update(restored3a.id, draftOf(events.get(restored3a.id)!!, editor, shanghai).copy(summary = "inflight-403-9y-second"))
            fake.beforeProcessing = { req ->
                when {
                    req.method == "PUT" && req.path == fallback3a && req.getHeader("If-Match") != null -> {
                        fake.putResource("/user/work/", "$uid3a-${restored3a.id}.ics", base3a.replace("SUMMARY:fallback-403-early-v2", "SUMMARY:fallback-403-early-v4"))
                        MockResponse().setResponseCode(403)
                    }
                    else -> null
                }
            }
            val res3au = sync()
            fake.beforeProcessing = null
            assertEquals(1, res3au.pushErrors)
            assertEquals(0, res3au.pulledConflicts)
            assertEquals(listOf("服务器拒绝访问"), res3au.errors.map { it.substringBefore("（") })
            val row3a = events.get(restored3a.id)!!
            assertEquals("inflight-403-9y-second", row3a.summary)
            assertEquals(SyncStatus.ERROR, row3a.syncStatus)
            assertTrue(row3a.conflictRemoteIcs!!.contains("SUMMARY:fallback-403-early-v4"))
            assertEquals(fallback3a, row3a.remoteHref)
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == uid3a })
            assertTrue(fake.resource("/user/work/", "$uid3a-${restored3a.id}.ics")!!.ics.contains("SUMMARY:fallback-403-early-v4"))
            assertNull(events.get(tombstone3a.id))

            // 3b. Round 23：ERROR 行的远端快照确属行当前绑定的备用路径（远端 ETag 已变）⇒ 允许「还原远端版本」；
            //     还原后行即远端 v4 + 远端 ETag，下一轮同步既无推送也无报错（旧版引擎遗留的来源不明快照仍被拒绝，见 EventRepositoryTest）
            assertTrue(events.canRestoreRemoteVersion(row3))
            assertTrue(row3.conflictRemoteHref!!.endsWith("$uid3-${restored3.id}.ics"))
            val restoredRow3 = events.restoreRemoteVersion(row3.id)!!
            assertEquals(SyncStatus.CLEAN, restoredRow3.syncStatus)
            assertTrue(restoredRow3.icalendarData.contains("SUMMARY:fallback-403-v4"))
            assertEquals(fake.resource("/user/work/", "$uid3-${restored3.id}.ics")!!.etag, restoredRow3.etag)
            assertNull(restoredRow3.conflictRemoteHref)
            val res3b = sync()
            assertTrue(res3b.errors.toString(), res3b.errors.isEmpty())
            assertEquals(0, res3b.pushErrors + res3b.pushConflicts + res3b.pushRetrying)
            assertTrue(fake.resource("/user/work/", "$uid3-${restored3.id}.ics")!!.ics.contains("SUMMARY:fallback-403-v4"))

            // 4. sol Round 20 P2：B 的备份核验退避期间用户编辑还原行，UPDATE 撞 412（A 被占）时不得绕过备份核验直接回迁原路径：
            //    复用备份核验发现 B 已删 ⇒ 以本地最新正文在备用路径重建
            val (restored4, tombstone4, fallback4) = rehomed("update-bypass", "update-bypass-v2")
            val uid4 = restored4.uid
            fake.putResource("/user/work/", "$uid4.ics", foreignResource("4"))
            fake.deleteResource("/user/personal/", "$uid4.ics")
            var backup503 = true
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == "/user/personal/$uid4.ics" && backup503) {
                    backup503 = false
                    MockResponse().setResponseCode(503)
                } else {
                    null
                }
            }
            val res4a = sync()
            fake.beforeProcessing = null
            assertEquals(1, res4a.pushRetrying)
            assertNotNull(events.get(tombstone4.id))
            assertEquals("/user/work/$uid4.ics", outbox.get(tombstone4.id)!!.targetHref)
            events.update(restored4.id, draftOf(events.get(restored4.id)!!, editor, shanghai).copy(summary = "edited-while-backed-off"))
            assertEquals(OutboxOpKind.UPDATE, outbox.get(restored4.id)!!.opKind)
            val res4b = sync()
            assertEquals(res4b.errors.toString(), emptyList<String>(), res4b.errors)
            assertEquals(0, res4b.pushErrors)
            clock.current += 120_000L
            val res4c = sync()
            assertEquals(res4c.errors.toString(), emptyList<String>(), res4c.errors)
            assertEquals(0, res4c.pushErrors)
            assertTrue(fake.resource("/user/work/", "$uid4-${restored4.id}.ics")!!.ics.contains("SUMMARY:edited-while-backed-off"))
            assertTrue(fake.resource("/user/work/", "$uid4.ics")!!.ics.contains("UID:single-9y-foreign-4"))
            val row4 = events.get(restored4.id)!!
            assertEquals(SyncStatus.CLEAN, row4.syncStatus)
            assertEquals(fallback4, row4.remoteHref)
            assertEquals("edited-while-backed-off", row4.summary)
            assertNull(events.get(tombstone4.id))
            assertTrue(outbox.listAll().none { it.eventId == restored4.id || it.eventId == tombstone4.id })

            // 5. sol Round 20 P2 变体（Round 28 证据模型）：A 被占、B 完好，备用路径上住着一份与 B 正文一致的旧副本（本行从未向该路径提交过）：
            //    回迁 MOVE 步骤 1 的 412 不得凭「源端仍是已知版本、正文整份相同」授权覆盖——源端的状态不能替迁入路径上的副本签发覆盖许可
            //    （它可能是他端恰好同正文的独立资源）。行落 ERROR、快照取已核验的源副本 B；B 与备用路径上的副本都原样保留，不删 B
            val (restored5, tombstone5, fallback5) = rehomed("older-copy-at-fallback", "older-copy-v2")
            val uid5 = restored5.uid
            fake.putResource("/user/work/", "$uid5.ics", foreignResource("5"))
            val olderCopy5 = fake.resource("/user/personal/", "$uid5.ics")!!.ics
            fake.putResource("/user/work/", "$uid5-${restored5.id}.ics", olderCopy5)
            val res5a = sync()
            assertEquals(res5a.errors.toString(), emptyList<String>(), res5a.errors)
            assertEquals(OutboxOpKind.MOVE, outbox.get(restored5.id)!!.opKind)
            assertEquals(fallback5, outbox.get(restored5.id)!!.targetHref)
            assertNotNull(fake.resource("/user/personal/", "$uid5.ics"))
            val res5b = sync()
            assertEquals(1, res5b.pushErrors)
            val row5 = events.get(restored5.id)!!
            assertEquals(SyncStatus.ERROR, row5.syncStatus)
            assertEquals("older-copy-v2", row5.summary)
            assertTrue(row5.conflictRemoteIcs!!.contains("SUMMARY:$uid5"))
            assertEquals("/user/personal/$uid5.ics", row5.conflictRemoteHref)
            assertNull(outbox.get(restored5.id))
            assertTrue(fake.requests("DELETE").none { it.path == "/user/personal/$uid5.ics" })
            assertEquals(olderCopy5, fake.resource("/user/personal/", "$uid5.ics")!!.ics)
            assertEquals(olderCopy5, fake.resource("/user/work/", "$uid5-${restored5.id}.ics")!!.ics)
            // 行落 ERROR 后备份墓碑撤回：B 在 personal 里重新是一条普通的 CLEAN 行，用户可在错误面板上选择保留哪一份
            assertNull(events.get(tombstone5.id))
            // 行落 ERROR 后备份墓碑撤回：这条残留行本身仍绑在 B 上（remote_href = B 的路径、日历栏为目标日历），
            // 快照就是 B 的正文；之后的全量拉取不得再把 B 插成 personal 里的第二条行
            assertEquals("/user/personal/$uid5.ics", row5.remoteHref)
            assertEquals(work.id, row5.calendarId)
            assertTrue(outbox.listAll().none { it.eventId == restored5.id || it.eventId == tombstone5.id })
            val res5c = sync(forceFullPull = true)
            assertEquals(res5c.errors.toString(), emptyList<String>(), res5c.errors)
            val rows5 = listOf(work.id, personal.id).flatMap { events.listByCalendar(it) }.filter { it.uid == uid5 }
            assertEquals(listOf(restored5.id), rows5.filter { it.syncStatus == SyncStatus.ERROR }.map { it.id })
            // 迁入路径上的那份副本是服务器上另一份独立资源，在目标日历里单独成一条 CLEAN 行；残留行保持出错态与快照，不被全量拉取改写
            val copy5 = rows5.single { it.syncStatus == SyncStatus.CLEAN }
            assertEquals(fallback5, copy5.remoteHref)
            assertEquals("single-9y-older-copy-at-fallback", copy5.summary)
            val residue5 = events.get(restored5.id)!!
            assertEquals("/user/personal/$uid5.ics", residue5.conflictRemoteHref)
            assertTrue(residue5.conflictRemoteIcs!!.contains("SUMMARY:$uid5"))

            // 6. sol Round 20 P2：核验 B 期间用户把事件改往第三日历 C：A 的占位结果不得套到尚未探测的 C 目标路径上改写用户选定的目标；
            //    回迁事务保持 C 的默认路径，下轮迁入 C 后才删除 B
            val (restored6, tombstone6, _) = rehomed("inflight-retarget", "inflight-retarget-v2")
            val uid6 = restored6.uid
            fake.putResource("/user/work/", "$uid6.ics", foreignResource("6"))
            fake.putResource("/user/third/", "$uid6-${restored6.id}.ics", foreignResource("6b"))
            var retargeted = false
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == "/user/personal/$uid6.ics" && !retargeted) {
                    clock.current += 1000L
                    events.move(restored6.id, third.id)
                    retargeted = true
                }
                null
            }
            val res6a = sync()
            fake.beforeProcessing = null
            assertEquals(res6a.errors.toString(), emptyList<String>(), res6a.errors)
            assertNull(events.get(tombstone6.id))
            val op6 = outbox.get(restored6.id)!!
            assertEquals(OutboxOpKind.MOVE, op6.opKind)
            assertEquals(third.id, op6.targetCalendarId)
            assertEquals("/user/third/$uid6.ics", op6.targetHref)
            assertEquals("/user/personal/$uid6.ics", op6.oldRemoteHref)
            assertNotNull(fake.resource("/user/personal/", "$uid6.ics"))
            val res6b = sync()
            assertEquals(res6b.errors.toString(), emptyList<String>(), res6b.errors)
            assertEquals(0, res6b.pushErrors)
            assertNotNull(fake.resource("/user/third/", "$uid6.ics"))
            assertNull(fake.resource("/user/personal/", "$uid6.ics"))
            assertTrue(fake.resource("/user/work/", "$uid6.ics")!!.ics.contains("UID:single-9y-foreign-6"))
            assertTrue(fake.resource("/user/third/", "$uid6-${restored6.id}.ics")!!.ics.contains("UID:single-9y-foreign-6b"))
            val row6 = events.get(restored6.id)!!
            assertEquals(third.id, row6.calendarId)
            assertEquals("/user/third/$uid6.ics", row6.remoteHref)
            assertEquals(SyncStatus.CLEAN, row6.syncStatus)
            assertEquals(1, events.listByCalendar(third.id).count { it.uid == uid6 })
            assertTrue(outbox.listAll().none { it.eventId == restored6.id || it.eventId == tombstone6.id })

            // 7. 普通 MOVE：目标日历里已有与源资源整份一致的副本（如他端先行拷贝）：同正文不是授权——不凭它认领目标、不删源，
            //    以已核验的源副本作快照落 ERROR 交用户决定（源资源与目标副本都原样保留）
            val uid7 = "single-9y-known-copy-at-target"
            val ics7 = singleEventResource(uid7, "DTSTART;TZID=Asia/Shanghai:20260506T090000", "DTEND;TZID=Asia/Shanghai:20260506T100000")
            fake.putResource("/user/work/", "$uid7.ics", ics7)
            assertEquals(1, sync().pulledInserted)
            val e7 = events.listByCalendar(work.id).single { it.uid == uid7 }
            fake.putResource("/user/personal/", "$uid7.ics", ics7)
            events.move(e7.id, personal.id)
            fake.clearLog()
            val res7 = sync()
            assertEquals(1, res7.pushErrors)
            assertTrue(fake.requests("DELETE").isEmpty())
            assertNotNull(fake.resource("/user/work/", "$uid7.ics"))
            assertEquals(ics7, fake.resource("/user/personal/", "$uid7.ics")!!.ics)
            val row7 = events.get(e7.id)!!
            assertEquals(personal.id, row7.calendarId)
            assertEquals(SyncStatus.ERROR, row7.syncStatus)
            assertEquals("迁入路径上已有本事件的其它版本", row7.lastError)
            assertEquals("/user/work/$uid7.ics", row7.conflictRemoteHref)
            assertEquals(ics7, row7.conflictRemoteIcs)
            // 迁入路径上那份副本是独立资源：成为它自己的一行，不并入出错的 MOVE
            val targetCopy7 = events.listByCalendar(personal.id).single { it.uid == uid7 && it.id != e7.id }
            assertEquals(SyncStatus.CLEAN, targetCopy7.syncStatus)
            assertEquals("/user/personal/$uid7.ics", targetCopy7.remoteHref)
            assertTrue(outbox.listAll().none { it.eventId == e7.id })
        }
    }

    /** 「步骤 2 源 DELETE 被抢先 → 冲突面板还原」前奏（Round 21 版）：可选在首次 MOVE 的源 DELETE 在途时编辑同一行。 */
    private class Rehomed9z(val owner: Event, val tombstone: Event, val uploadedIcs: String, val inflightIcs: String?) {
        val fallback: String get() = "/user/work/${owner.uid}-${owner.id}.ics"
    }

    @Test
    fun `场景 9z：Round 21 八项回归（墓碑已知正文、源版本核验、还原绑定备用路径、同 ETag 分叉、未知新目标重试撞 412 不认领、源读 503）`() {
        runBlocking {
            val work = seedCalendar("work", "/user/work/", "工作")
            val personal = seedCalendar("personal", "/user/personal/", "个人")
            val third = seedCalendar("third", "/user/third/", "第三")
            assertEquals(emptyList<String>(), sync().errors)

            suspend fun rehomed(tag: String, v2Summary: String, editDuringFirstMove: Boolean = false): Rehomed9z {
                val uid = "single-9z-$tag"
                val ics = singleEventResource(uid, "DTSTART;TZID=Asia/Shanghai:20260427T090000", "DTEND;TZID=Asia/Shanghai:20260427T100000")
                fake.putResource("/user/work/", "$uid.ics", ics)
                assertEquals(1, sync().pulledInserted)
                val original = events.listByCalendar(work.id).single { it.uid == uid }
                var inflight: String? = null
                fake.beforeProcessing = { req ->
                    if (req.method == "DELETE" && req.path == "/user/work/$uid.ics") {
                        if (editDuringFirstMove) {
                            clock.current += 1000L
                            events.update(original.id, draftOf(events.get(original.id)!!, editor, shanghai).copy(summary = "inflight-9z"))
                            inflight = events.get(original.id)!!.icalendarData
                        }
                        fake.putResource("/user/work/", "$uid.ics", ics.replace("SUMMARY:$uid", "SUMMARY:$v2Summary"))
                    }
                    null
                }
                events.move(original.id, personal.id)
                assertEquals(1, sync().pushConflicts)
                fake.beforeProcessing = null
                val uploaded = fake.resource("/user/personal/", "$uid.ics")!!.ics
                val restored = events.restoreRemoteVersion(original.id)!!
                val tombstone = events.listByCalendar(personal.id, includeDeleted = true).single { it.uid == uid && it.deletedAtMs != null }
                assertEquals("/user/work/$uid.ics", outbox.get(tombstone.id)!!.targetHref)
                fake.clearLog()
                return Rehomed9z(restored, tombstone, uploaded, inflight)
            }
            fun foreignResource(tag: String): String = singleEventResource(
                "single-9z-foreign-$tag", "DTSTART;TZID=Asia/Shanghai:20260428T090000", "DTEND;TZID=Asia/Shanghai:20260428T100000",
            )
            fun editOwner(owner: Event, summary: String) {
                clock.current += 1000L
                events.update(owner.id, draftOf(events.get(owner.id)!!, editor, shanghai).copy(summary = summary))
            }
            fun forceFallbackOnBackupDelete(owner: Event, contents: () -> String) {
                fake.beforeProcessing = { req ->
                    if (req.method == "DELETE" && req.path == "/user/personal/${owner.uid}.ics") {
                        editOwner(owner, "new-local-9z")
                        fake.putResource("/user/work/", "${owner.uid}.ics", foreignResource("f"))
                        fake.putResource("/user/work/", "${owner.uid}-${owner.id}.ics", contents())
                    }
                    null
                }
            }

            // 1. sol Round 21 P1：首次 MOVE 的源 DELETE 在途时编辑同一行 ⇒ 冲突面板还原后，备份墓碑的已知正文必须是备份副本上
            //    最后一次获确认（已上传）的正文，而不是从未上传的在途编辑；他端恰把 B 改成那份在途正文（新 ETag）时不得被当作「备份未变」删掉
            val h1 = rehomed("unsubmitted-tombstone", "unsubmitted-v2", editDuringFirstMove = true)
            val uid1 = h1.owner.uid
            val inflight1 = h1.inflightIcs!!
            assertTrue(inflight1.contains("SUMMARY:inflight-9z"))
            assertEquals(h1.uploadedIcs, events.get(h1.tombstone.id)!!.icalendarData)
            assertFalse(h1.uploadedIcs.contains("SUMMARY:inflight-9z"))
            fake.putResource("/user/personal/", "$uid1.ics", inflight1)
            assertNotEquals(h1.tombstone.etag, fake.resource("/user/personal/", "$uid1.ics")!!.etag)
            fake.putResource("/user/work/", "$uid1.ics", foreignResource("1"))
            val res1a = sync()
            assertEquals(emptyList<String>(), res1a.errors)
            assertEquals(OutboxOpKind.MOVE, outbox.get(h1.owner.id)!!.opKind)
            val res1b = sync()
            assertEquals(listOf("远端与本地修改冲突"), res1b.errors)
            assertEquals(1, res1b.pushConflicts)
            assertEquals(0, res1b.pushErrors)
            assertEquals(inflight1, fake.resource("/user/personal/", "$uid1.ics")!!.ics)
            val row1 = events.get(h1.owner.id)!!
            assertEquals(SyncStatus.ERROR, row1.syncStatus)
            assertEquals("unsubmitted-v2", row1.summary)
            assertEquals(h1.fallback, row1.remoteHref)
            assertEquals(inflight1, row1.conflictRemoteIcs)
            assertTrue(events.canRestoreRemoteVersion(row1))
            assertNull(events.get(h1.tombstone.id))
            assertTrue(outbox.listAll().none { it.eventId == h1.tombstone.id })

            // 2. sol Round 21 P1：迁入路径与源 B 都含远端新增的分离例外（B 已被他端改动）：步骤 1 的 412 不得凭「与源正文相同」
            //    以 If-Match 覆盖迁入路径上的副本（他端若在核验后删掉 B，它就是唯一副本）；行落 ERROR，B 与迁入路径副本原样保留
            val h2 = rehomed("live-source", "live-source-v2")
            val uid2 = h2.owner.uid
            fake.putResource("/user/work/", "$uid2.ics", foreignResource("2"))
            val res2a = sync()
            assertEquals(emptyList<String>(), res2a.errors)
            assertEquals(OutboxOpKind.MOVE, outbox.get(h2.owner.id)!!.opKind)
            assertEquals(h2.fallback, outbox.get(h2.owner.id)!!.targetHref)
            val changed2 = resourceWithRemoteException(uid2, "concurrent remote revision")
            fake.putResource("/user/personal/", "$uid2.ics", changed2)
            fake.putResource("/user/work/", "$uid2-${h2.owner.id}.ics", changed2)
            var interleaved = false
            fake.beforeProcessing = { req ->
                if (!interleaved && req.method == "PUT" && req.path == h2.fallback && req.getHeader("If-Match") != null) {
                    interleaved = true
                    fake.deleteResource("/user/personal/", "$uid2.ics")
                }
                null
            }
            fake.clearLog()
            val res2b = sync()
            fake.beforeProcessing = null
            assertFalse(interleaved)
            assertTrue(fake.requests("PUT").none { it.path == h2.fallback && it.getHeader("If-Match") != null })
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(changed2, fake.resource("/user/work/", "$uid2-${h2.owner.id}.ics")!!.ics)
            assertEquals(changed2, fake.resource("/user/personal/", "$uid2.ics")!!.ics)
            assertEquals(1, res2b.pushErrors)
            val row2 = events.get(h2.owner.id)!!
            assertEquals(SyncStatus.ERROR, row2.syncStatus)
            assertEquals("迁入路径上已有本事件的其它版本", row2.lastError)
            assertEquals("live-source-v2", row2.summary)
            // 快照取自已核验的源副本 B、行也绑在 B 上：按 Round 24 原则这是本行绑定资源的可还原版本。还原后必须绑回 B 的真实 href
            //（日历 personal），而不是 remote_href 为空；B 与备用路径上的副本都原样保留
            assertTrue(events.canRestoreRemoteVersion(row2))
            val restored2 = events.restoreRemoteVersion(h2.owner.id)!!
            assertEquals(SyncStatus.CLEAN, restored2.syncStatus)
            assertEquals(personal.id, restored2.calendarId)
            assertEquals("/user/personal/$uid2.ics", restored2.remoteHref)
            assertEquals(changed2, restored2.icalendarData)
            assertEquals(changed2, fake.resource("/user/work/", "$uid2-${h2.owner.id}.ics")!!.ics)
            assertEquals(changed2, fake.resource("/user/personal/", "$uid2.ics")!!.ics)
            assertTrue(outbox.listAll().none { it.eventId == h2.owner.id })
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == uid2 })

            // 3. sol Round 21 P2：备用路径上的分叉正文（远端新增例外）不能认领 ⇒ 行 ERROR + 快照；冲突面板还原该快照后必须绑定
            //    备用路径的真实 href（而不是 remote_href 为空），紧接着的编辑排成指向备用路径的 UPDATE 并收敛
            val h3 = rehomed("restore-fallback-snapshot", "restore-fallback-v2")
            val uid3 = h3.owner.uid
            val divergent3 = resourceWithRemoteException(uid3, "remote revision")
            forceFallbackOnBackupDelete(h3.owner) { divergent3 }
            val res3 = sync()
            fake.beforeProcessing = null
            assertEquals(1, res3.pushErrors)
            val row3 = events.get(h3.owner.id)!!
            assertEquals(SyncStatus.ERROR, row3.syncStatus)
            assertEquals("new-local-9z", row3.summary)
            assertEquals(divergent3, row3.conflictRemoteIcs)
            assertTrue(events.canRestoreRemoteVersion(row3))
            assertNull(events.get(h3.tombstone.id))
            val restored3 = events.restoreRemoteVersion(h3.owner.id)!!
            assertEquals(divergent3, restored3.icalendarData)
            assertEquals(h3.fallback, restored3.remoteHref)
            editOwner(h3.owner, "edited-after-restore")
            val op3 = outbox.get(h3.owner.id)!!
            assertEquals(OutboxOpKind.UPDATE, op3.opKind)
            assertEquals(h3.fallback, op3.targetHref)
            val res3b = sync()
            assertEquals(emptyList<String>(), res3b.errors)
            val row3b = events.get(h3.owner.id)!!
            assertEquals(SyncStatus.CLEAN, row3b.syncStatus)
            assertEquals(h3.fallback, row3b.remoteHref)
            assertEquals("edited-after-restore", row3b.summary)
            assertTrue(fake.resource("/user/work/", "$uid3-${h3.owner.id}.ics")!!.ics.contains("SUMMARY:edited-after-restore"))
            assertNull(fake.resource("/user/personal/", "$uid3.ics"))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == uid3 })

            // 4. sol Round 21 P2：备用路径上的重建 PUT 已被服务端保存、响应丢失（503），之后本地又有编辑；退避后重试撞 412。
            //    Round 30 契约：结果未知的新目标写入不凭提交记录认领 ⇒ 可处理的 ERROR（不绑定、不重推），本地编辑保留、远端只存为快照、不插重复行；
            //    用户「使用远端版本」绑定后补回本地编辑，这次 If-Match UPDATE 被永久拒绝（403）且远端未再改动（ETag 相同）：
            //    Phase C 不得因「同 ETag」短路而漏存分叉快照
            val h4 = rehomed("same-etag-403", "same-etag-403-v2")
            val uid4 = h4.owner.uid
            val fallback4 = "/user/work/$uid4-${h4.owner.id}.ics"
            var lost4 = false
            fake.beforeProcessing = { req ->
                when {
                    // 步骤 2 删 B 的同一刻 A 被异物占用 ⇒ 回迁 A 撞 412，改走备用路径
                    req.method == "DELETE" && req.path == "/user/personal/$uid4.ics" -> {
                        fake.putResource("/user/work/", "$uid4.ics", foreignResource("f"))
                        null
                    }
                    // 重建 PUT 已被服务端保存，响应丢失（退避后再试）
                    req.method == "PUT" && req.path == fallback4 && req.getHeader("If-None-Match") == "*" && !lost4 -> {
                        lost4 = true
                        fake.putResource("/user/work/", "$uid4-${h4.owner.id}.ics", req.body.readUtf8())
                        MockResponse().setResponseCode(503)
                    }
                    req.method == "PUT" && req.path == fallback4 && req.getHeader("If-Match") != null -> MockResponse().setResponseCode(403)
                    else -> null
                }
            }
            val res4a = sync()
            assertTrue(lost4)
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res4a.errors)
            assertEquals(1, res4a.pushRetrying)
            assertTrue(fake.resource("/user/work/", "$uid4-${h4.owner.id}.ics")!!.ics.contains("SUMMARY:same-etag-403-v2"))
            // 丢失的提交之后本地又有编辑：Round 30 契约——重试撞 412 不凭提交记录认领，行进入可处理的 ERROR、不绑定迁入路径、不重推
            editOwner(h4.owner, "new-local-9z")
            clock.current += 120_000L
            val res4 = sync(forceFullPull = true)
            assertEquals(1, res4.pushErrors)
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            val row4 = events.get(h4.owner.id)!!
            assertEquals(SyncStatus.ERROR, row4.syncStatus)
            assertEquals("new-local-9z", row4.summary)
            assertNull(row4.remoteHref)
            assertNull(row4.etag)
            assertEquals(h4.fallback, row4.conflictRemoteHref)
            assertEquals(fake.resource("/user/work/", "$uid4-${h4.owner.id}.ics")!!.etag, row4.conflictRemoteEtag)
            assertTrue(editor.sameContent(h4.owner.icalendarData, row4.conflictRemoteIcs!!, h4.owner.uid, shanghai))
            assertTrue(events.canRestoreRemoteVersion(row4))
            // 用户核对后「使用远端版本」：绑定备用路径上的副本；在已确认绑定的路径上补回本地编辑 ⇒ 合法的 If-Match UPDATE，
            // 被永久拒绝（403）且远端未再改动（ETag 相同）：Phase C 不得因「同 ETag」短路而漏存分叉快照
            val adopted4 = events.restoreRemoteVersion(h4.owner.id)!!
            assertEquals(h4.fallback, adopted4.remoteHref)
            editOwner(h4.owner, "new-local-9z-after-restore")
            val res4u = sync(forceFullPull = true)
            fake.beforeProcessing = null
            assertEquals(1, res4u.pushErrors)
            val row4u = events.get(h4.owner.id)!!
            assertEquals(SyncStatus.ERROR, row4u.syncStatus)
            assertEquals("new-local-9z-after-restore", row4u.summary)
            assertEquals(h4.fallback, row4u.remoteHref)
            assertEquals(adopted4.etag, row4u.etag)
            assertEquals(h4.owner.icalendarData, row4u.conflictRemoteIcs)
            assertEquals(adopted4.etag, row4u.conflictRemoteEtag)
            assertTrue(events.canRestoreRemoteVersion(row4u))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == uid4 })

            // 4a. 同一场景的原时序（Round 28 改写前 9z §4 的顺序）：第一次本地编辑发生在备份 DELETE B 在途、即迁往备用路径的提交之前，
            //     步骤 1 PUT 带出去的是这一次编辑后的正文，服务端已落盘、响应丢失（503）；丢失之后、重试之前本地又编辑了一次。
            //     Round 30 契约：退避后重试撞 412 不凭提交记录认领 ⇒ 可处理的 ERROR（不绑定、不重推），本地编辑保留、
            //     远端正文（第一次编辑后的版本）可还原、不插重复行；用户「使用远端版本」绑定后补回第二次编辑，
            //     这次 If-Match UPDATE 被永久拒绝（403），远端未再改动（ETag 相同）
            val h4a = rehomed("same-etag-403-early", "same-etag-403-early-v2")
            val uid4a = h4a.owner.uid
            val fallback4a = "/user/work/$uid4a-${h4a.owner.id}.ics"
            var lost4a = false
            fake.beforeProcessing = { req ->
                when {
                    // 步骤 2 删 B 的同一刻：本地第一次改标题（早于迁往备用路径的提交）；A 被异物占用 ⇒ 回迁 A 撞 412，改走备用路径
                    req.method == "DELETE" && req.path == "/user/personal/$uid4a.ics" -> {
                        clock.current += 1000L
                        events.update(h4a.owner.id, draftOf(events.get(h4a.owner.id)!!, editor, shanghai).copy(summary = "new-local-9z-first"))
                        fake.putResource("/user/work/", "$uid4a.ics", foreignResource("g"))
                        null
                    }
                    // 迁往备用路径的 PUT 已被服务端保存，响应丢失（退避后再试）
                    req.method == "PUT" && req.path == fallback4a && req.getHeader("If-None-Match") == "*" && !lost4a -> {
                        lost4a = true
                        fake.putResource("/user/work/", "$uid4a-${h4a.owner.id}.ics", req.body.readUtf8())
                        MockResponse().setResponseCode(503)
                    }
                    req.method == "PUT" && req.path == fallback4a && req.getHeader("If-Match") != null -> MockResponse().setResponseCode(403)
                    else -> null
                }
            }
            val res4aa = sync()
            assertTrue(lost4a)
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res4aa.errors)
            assertEquals(1, res4aa.pushRetrying)
            assertEquals(0, res4aa.pushErrors)
            assertTrue(fake.resource("/user/work/", fallback4a.substringAfter("/user/work/"))!!.ics.contains("SUMMARY:new-local-9z-first"))
            assertEquals("new-local-9z-first", events.get(h4a.owner.id)!!.summary)
            // 丢失的提交之后本地第二次编辑：Round 30 契约——重试撞 412 不凭提交记录认领，行进入可处理的 ERROR、不绑定迁入路径、不重推
            editOwner(h4a.owner, "new-local-9z-second")
            clock.current += 120_000L
            val res4ab = sync(forceFullPull = true)
            assertEquals(1, res4ab.pushErrors)
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            val row4a = events.get(h4a.owner.id)!!
            assertEquals(SyncStatus.ERROR, row4a.syncStatus)
            assertEquals("new-local-9z-second", row4a.summary)
            assertNull(row4a.remoteHref)
            assertNull(row4a.etag)
            assertEquals(h4a.fallback, row4a.conflictRemoteHref)
            assertEquals(fake.resource("/user/work/", fallback4a.substringAfter("/user/work/"))!!.etag, row4a.conflictRemoteEtag)
            assertTrue(row4a.conflictRemoteIcs!!.contains("SUMMARY:new-local-9z-first"))
            assertTrue(events.canRestoreRemoteVersion(row4a))
            // 用户核对后「使用远端版本」：绑定备用路径上的副本；在已确认绑定的路径上补回第二次编辑 ⇒ 合法的 If-Match UPDATE，被永久拒绝（403）
            val adopted4a = events.restoreRemoteVersion(h4a.owner.id)!!
            assertEquals(h4a.fallback, adopted4a.remoteHref)
            editOwner(h4a.owner, "new-local-9z-after-restore")
            val res4au = sync(forceFullPull = true)
            fake.beforeProcessing = null
            assertEquals(1, res4au.pushErrors)
            val row4au = events.get(h4a.owner.id)!!
            assertEquals(SyncStatus.ERROR, row4au.syncStatus)
            assertEquals("new-local-9z-after-restore", row4au.summary)
            assertEquals(h4a.fallback, row4au.remoteHref)
            assertEquals(adopted4a.etag, row4au.etag)
            assertTrue(row4au.conflictRemoteIcs!!.contains("SUMMARY:new-local-9z-first"))
            assertEquals(adopted4a.etag, row4au.conflictRemoteEtag)
            assertTrue(events.canRestoreRemoteVersion(row4au))
            assertEquals(1, events.listByCalendar(work.id).count { it.uid == uid4a })

            // 5. sol Round 21 P2（仓储层）：ERROR 行远端 ETag 未变但正文与本地相同 ⇒ 采纳并清错
            val uid5 = "single-9z-same-etag-equal-body"
            fake.putResource("/user/work/", "$uid5.ics", singleEventResource(uid5, "DTSTART;TZID=Asia/Shanghai:20260507T090000", "DTEND;TZID=Asia/Shanghai:20260507T100000"))
            assertEquals(1, sync().pulledInserted)
            val e5 = events.listByCalendar(work.id).single { it.uid == uid5 }
            val remote5 = events.upsertFromRemote(work.id, uid5, "/user/work/$uid5.ics", "remote-tag-9z", e5.icalendarData, shanghai).event
            editOwner(e5, remote5.summary)
            val equivalent5 = events.get(e5.id)!!
            assertTrue(editor.sameContent(remote5.icalendarData, equivalent5.icalendarData, uid5, shanghai))
            events.markPermanentPushError(e5.id, "test 403", expectedTargetCalendarId = work.id)
            assertEquals(SyncStatus.ERROR, events.get(e5.id)!!.syncStatus)
            events.upsertFromRemote(work.id, uid5, "/user/work/$uid5.ics", "remote-tag-9z", remote5.icalendarData, shanghai)
            assertEquals(SyncStatus.CLEAN, events.get(e5.id)!!.syncStatus)

            // 6. sol Round 21 P2（仓储层）：ERROR 行远端分叉 ⇒ 存快照不计重复；同 ETag 同正文再拉 ⇒ 静默；ETag 变化 ⇒ 刷新快照 ETag；
            //    本地正文始终保留；远端回到与本地相同 ⇒ 采纳并清错
            val uid6 = "single-9z-changed-etag"
            fake.putResource("/user/work/", "$uid6.ics", singleEventResource(uid6, "DTSTART;TZID=Asia/Shanghai:20260508T090000", "DTEND;TZID=Asia/Shanghai:20260508T100000"))
            assertEquals(1, sync().pulledInserted)
            val e6 = events.listByCalendar(work.id).single { it.uid == uid6 }
            editOwner(e6, "local-9z")
            val local6 = events.get(e6.id)!!.icalendarData
            events.markPermanentPushError(e6.id, "test 403", expectedTargetCalendarId = work.id)
            val remote6 = resourceWithRemoteException(uid6, "diverged")
            val href6 = "/user/work/$uid6.ics"
            assertTrue(events.upsertFromRemote(work.id, uid6, href6, "first", remote6, shanghai) is EventRepository.RemoteUpsertResult.MarkedConflict)
            assertTrue(events.upsertFromRemote(work.id, uid6, href6, "first", remote6, shanghai) is EventRepository.RemoteUpsertResult.Unchanged)
            assertTrue(events.upsertFromRemote(work.id, uid6, href6, "second", remote6, shanghai) is EventRepository.RemoteUpsertResult.MarkedConflict)
            assertEquals(local6, events.get(e6.id)!!.icalendarData)
            assertEquals("second", events.get(e6.id)!!.conflictRemoteEtag)
            assertTrue(events.upsertFromRemote(work.id, uid6, href6, "third", local6, shanghai) is EventRepository.RemoteUpsertResult.UpdatedClean)
            assertEquals(SyncStatus.CLEAN, events.get(e6.id)!!.syncStatus)

            // 7. sol Round 21 P2（Round 28 证据模型 → Round 30 契约改写）：A 被占后改走备用路径的重建 PUT 已被服务端保存、响应丢失（503），之后本地又有编辑；
            //    退避后重试撞 412。Round 28 旧断言：按提交记录认领这份本行确实写过的旧版本，再以 If-Match 重推新正文（GET 与条件 PUT 之间被改 ⇒ 再次 412 退避）。
            //    Round 30 契约变更（r30-spec.md Q2 表第 2 行、Q2 性质测试第 39 行）：只有预记账 / 503 / 本次 412 的新目标写入不凭提交记录认领 ⇒
            //    不绑定、不发 If-Match、不删源、不把行变 CLEAN；在同身份且可读的占用情形保留本地最新稿、保存带来源的冲突信息、进入可处理的 ERROR。
            //    本段另在重试前把迁入路径副本改成他端版本：源 B 仍在且已核验 ⇒ 可还原快照取源 B（r30-spec.md:33「已有源快照的恢复动作仍指向源」），
            //    迁入路径上的占用正文作为独立目标原样留在它的字面路径上，不被「还原」误绑、也不排队删源。
            //    能走通的路径（r30-spec.md:33「错误面板必须有至少一条能完成的路径」）：「使用远端版本」回到源 B 的绑定，其后的本地编辑是对源 B 的正常 If-Match UPDATE。
            //    原始输入、本地编辑、独立目标与源的保全断言全部保留；合法补发正例由 Round30IndependentReviewTest 的绑定 UPDATE 用例承接（Q2 性质测试第 38 行）。
            val h7 = rehomed("second-412", "second-412-v2")
            val uid7 = h7.owner.uid
            fake.putResource("/user/work/", "$uid7.ics", foreignResource("7"))
            val backupBody7 = fake.resource("/user/personal/", "$uid7.ics")!!.ics
            val backupEtag7 = fake.resource("/user/personal/", "$uid7.ics")!!.etag
            val fallback7 = "/user/work/$uid7-${h7.owner.id}.ics"
            var lost7 = false
            fake.beforeProcessing = { req ->
                if (req.method == "PUT" && req.path == fallback7 && req.getHeader("If-None-Match") == "*" && !lost7) {
                    lost7 = true
                    fake.putResource("/user/work/", "$uid7-${h7.owner.id}.ics", req.body.readUtf8())
                    MockResponse().setResponseCode(503)
                } else null
            }
            // 前面各段留下的仅清理态 MOVE 每轮都会再次上报其步骤 2 冲突，故只断言本次注入的 503 在错误列表里
            // 前奏：墓碑 DELETE B 首探发现 A 被异物占用 ⇒ 撤回墓碑，还原行改为从 B 迁往本行专用备用路径（本轮不推送新建的 MOVE）
            val res7a = sync()
            assertTrue(res7a.errors.toString(), res7a.errors.isEmpty())
            assertNull(events.get(h7.tombstone.id))
            val op7 = outbox.get(h7.owner.id)!!
            assertEquals(OutboxOpKind.MOVE, op7.opKind)
            assertEquals(h7.fallback, op7.targetHref)
            assertEquals(backupBody7, fake.resource("/user/personal/", "$uid7.ics")!!.ics)
            // 迁往备用路径的步骤 1 PUT 已被服务端保存、响应丢失（503）⇒ 退避保留 MOVE
            fake.clearLog()
            clock.current += 1000L
            val res7b = sync()
            assertTrue(lost7)
            assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), res7b.errors)
            assertEquals(1, res7b.pushRetrying)
            assertEquals(backupBody7, fake.resource("/user/personal/", "$uid7.ics")!!.ics)
            // 丢失的提交之后本地又有编辑，且重试之前迁入路径上的副本已被他端改成另一份正文（带新 ETag）：
            // Round 30 契约——重试仍以 If-None-Match: * 条件创建，撞 412 后不凭提交记录认领、不发 If-Match、不删源
            editOwner(h7.owner, "new-local-7")
            val newTarget7 = resourceWithRemoteException(uid7, "target changed before retry")
            fake.putResource("/user/work/", "$uid7-${h7.owner.id}.ics", newTarget7)
            val newTargetEtag7 = fake.resource("/user/work/", "$uid7-${h7.owner.id}.ics")!!.etag
            fake.clearLog()
            clock.current += 120_000L
            val res7c = sync()
            fake.beforeProcessing = null
            assertEquals(listOf(fallback7), fake.requests("PUT").map { it.path })
            assertEquals("*", fake.requests("PUT").single().getHeader("If-None-Match"))
            assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(1, res7c.pushErrors)
            assertEquals(0, res7c.pushRetrying)
            // 行落 ERROR、不绑定迁入路径：源 B 上既有绑定原样保留（remote_href / etag 不变），可还原快照取已核验的源 B（带来源 href = B），
            // 本地编辑保留；源 B 与迁入路径上的独立目标均原样保留、不删源，没有任何操作排队
            val row7 = events.get(h7.owner.id)!!
            assertEquals(SyncStatus.ERROR, row7.syncStatus)
            assertEquals("new-local-7", row7.summary)
            assertEquals("/user/personal/$uid7.ics", row7.remoteHref)
            assertEquals(backupEtag7, row7.etag)
            assertEquals("/user/personal/$uid7.ics", row7.conflictRemoteHref)
            assertEquals(backupEtag7, row7.conflictRemoteEtag)
            assertTrue(editor.sameContent(backupBody7, row7.conflictRemoteIcs!!, uid7, shanghai))
            assertTrue(events.canRestoreRemoteVersion(row7))
            assertNull(outbox.get(h7.owner.id))
            assertEquals(newTarget7, fake.resource("/user/work/", "$uid7-${h7.owner.id}.ics")!!.ics)
            assertEquals(newTargetEtag7, fake.resource("/user/work/", "$uid7-${h7.owner.id}.ics")!!.etag)
            assertEquals(backupBody7, fake.resource("/user/personal/", "$uid7.ics")!!.ics)
            // 迁入路径上那份与本行提交无关的占用正文是独立目标（UID 相同、字面路径不同、正文不同）：作为独立行留在 work 供查看
            // （r30-spec.md:33「目标 B1 可作为独立行/有明确来源的快照供查看」），本行仍只绑定源 B；不插重复行指本行不被复制
            val workRows7 = events.listByCalendar(work.id).filter { it.uid == uid7 }
            assertEquals(listOf("/user/personal/$uid7.ics", fallback7), workRows7.map { checkNotNull(it.remoteHref) }.sorted())
            val independent7 = workRows7.single { it.remoteHref == fallback7 }
            assertTrue(editor.sameContent(newTarget7, independent7.icalendarData, uid7, shanghai))
            assertEquals(newTargetEtag7, independent7.etag)
            // 用户核对后「使用远端版本」：恢复动作仍指向源 B（r30-spec.md:33），不误绑迁入路径上的独立目标，也不排队删除任何一份远端副本
            val adopted7 = events.restoreRemoteVersion(h7.owner.id)!!
            assertEquals("/user/personal/$uid7.ics", adopted7.remoteHref)
            assertEquals(backupEtag7, adopted7.etag)
            assertTrue(editor.sameContent(backupBody7, adopted7.icalendarData, uid7, shanghai))
            assertNull(outbox.get(h7.owner.id))
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(backupBody7, fake.resource("/user/personal/", "$uid7.ics")!!.ics)
            assertEquals(newTarget7, fake.resource("/user/work/", "$uid7-${h7.owner.id}.ics")!!.ics)
            // 回到源绑定之后的本地编辑是对源 B 的合法 If-Match UPDATE：恰好一次、带还原时的标签，收敛为 CLEAN；
            // 迁入路径上的独立目标原样保留（不被覆盖、不被删除），没有任何 DELETE
            editOwner(h7.owner, "after-restore-7")
            assertEquals(OutboxOpKind.UPDATE, outbox.get(h7.owner.id)!!.opKind)
            assertEquals("/user/personal/$uid7.ics", outbox.get(h7.owner.id)!!.targetHref)
            fake.clearLog()
            val res7d = sync()
            val row7d = events.get(h7.owner.id)!!
            assertEquals(SyncStatus.CLEAN, row7d.syncStatus)
            assertEquals("/user/personal/$uid7.ics", row7d.remoteHref)
            assertEquals("after-restore-7", row7d.summary)
            val replay7 = fake.requests("PUT").filter { it.path == "/user/personal/$uid7.ics" && it.getHeader("If-Match") != null }
            assertEquals(1, replay7.size)
            assertEquals(backupEtag7, EtagNormalizer.normalize(replay7.single().getHeader("If-Match")))
            assertTrue(fake.requests("PUT").none { it.path == fallback7 })
            assertTrue(fake.requests("DELETE").isEmpty())
            assertTrue(fake.resource("/user/personal/", "$uid7.ics")!!.ics.contains("SUMMARY:after-restore-7"))
            assertEquals(newTarget7, fake.resource("/user/work/", "$uid7-${h7.owner.id}.ics")!!.ics)

            // 8. sol Round 21 P2（Round 28 证据模型）：迁入路径上住着一份本行没有写过的同事件副本，MOVE 步骤 1 的 412 对账须先核验源端；
            //    源端 GET 暂时失败（503）⇒ 只退避重试、MOVE 保留，不判成正文分叉落 ERROR；服务恢复后源端仍是已知版本，但源端的状态
            //    不能替迁入路径上的副本签发覆盖许可 ⇒ 行落 ERROR、快照取已核验的源副本，源与副本均原样保留、不删源
            //    （前奏：A 空闲时备份墓碑正常收敛——B 删除、还原行留在 A）
            val h8 = rehomed("source-503", "source-503-v2")
            val uid8 = h8.owner.uid
            // 段 1 留下的仅清理态 MOVE 每轮都会再次上报其步骤 2 冲突，故此处不校验全局错误列表
            val res8a = sync()
            assertNull(events.get(h8.tombstone.id))
            assertNull(fake.resource("/user/personal/", "$uid8.ics"))
            assertEquals("/user/work/$uid8.ics", events.get(h8.owner.id)!!.remoteHref)
            assertEquals(SyncStatus.CLEAN, events.get(h8.owner.id)!!.syncStatus)
            val sourceBody8 = fake.resource("/user/work/", "$uid8.ics")!!.ics
            clock.current += 1000L
            events.move(h8.owner.id, third.id)
            editOwner(h8.owner, "new-local-8")
            // 迁入路径上的副本与源资源整份相同（如他端先行整份拷贝）
            val thirdCopy8 = sourceBody8
            fake.putResource("/user/third/", "$uid8.ics", thirdCopy8)
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == "/user/work/$uid8.ics") MockResponse().setResponseCode(503) else null
            }
            val res8b = sync()
            fake.beforeProcessing = null
            assertEquals(OutboxOpKind.MOVE, outbox.get(h8.owner.id)!!.opKind)
            assertEquals(1, res8b.pushRetrying)
            assertEquals(0, res8b.pushErrors)
            assertNotNull(fake.resource("/user/work/", "$uid8.ics"))
            assertNotNull(fake.resource("/user/third/", "$uid8.ics"))
            clock.current += 120_000L
            fake.clearLog()
            val res8c = sync()
            assertEquals(1, res8c.pushErrors)
            val row8 = events.get(h8.owner.id)!!
            assertEquals(SyncStatus.ERROR, row8.syncStatus)
            assertEquals("new-local-8", row8.summary)
            assertEquals("/user/work/$uid8.ics", row8.conflictRemoteHref)
            assertTrue(editor.sameContent(sourceBody8, row8.conflictRemoteIcs!!, uid8, shanghai))
            assertNull(outbox.get(h8.owner.id))
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(sourceBody8, fake.resource("/user/work/", "$uid8.ics")!!.ics)
            assertEquals(thirdCopy8, fake.resource("/user/third/", "$uid8.ics")!!.ics)
            assertEquals(1, events.listByCalendar(third.id).count { it.uid == uid8 })

            // 8b. 与 8 相同的源 GET 503 退避窗口，但迁入路径上的副本不是源副本的同文复制，而是「同 UID、含独立分离例外」的
            //     另一份正文（独立目标）：退避重试后源端仍是已知版本，但源端也不能替这份分叉副本签发覆盖许可 ⇒
            //     行落 ERROR、快照取已核验的源副本，源与独立副本均原样保留、不删源
            val h8b = rehomed("source-503-ex", "source-503-ex-v2")
            val uid8b = h8b.owner.uid
            val res8ba = sync()
            assertNull(events.get(h8b.tombstone.id))
            assertNull(fake.resource("/user/personal/", "$uid8b.ics"))
            assertEquals("/user/work/$uid8b.ics", events.get(h8b.owner.id)!!.remoteHref)
            assertEquals(SyncStatus.CLEAN, events.get(h8b.owner.id)!!.syncStatus)
            val sourceBody8b = fake.resource("/user/work/", "$uid8b.ics")!!.ics
            clock.current += 1000L
            events.move(h8b.owner.id, third.id)
            editOwner(h8b.owner, "new-local-8b")
            val thirdCopy8b = resourceWithRemoteException(uid8b, "source-503-ex")
            fake.putResource("/user/third/", "$uid8b.ics", thirdCopy8b)
            fake.beforeProcessing = { req ->
                if (req.method == "GET" && req.path == "/user/work/$uid8b.ics") MockResponse().setResponseCode(503) else null
            }
            val res8bb = sync()
            fake.beforeProcessing = null
            assertEquals(OutboxOpKind.MOVE, outbox.get(h8b.owner.id)!!.opKind)
            assertEquals(1, res8bb.pushRetrying)
            assertEquals(0, res8bb.pushErrors)
            assertNotNull(fake.resource("/user/work/", "$uid8b.ics"))
            assertNotNull(fake.resource("/user/third/", "$uid8b.ics"))
            clock.current += 120_000L
            fake.clearLog()
            val res8bc = sync()
            assertEquals(1, res8bc.pushErrors)
            val row8b = events.get(h8b.owner.id)!!
            assertEquals(SyncStatus.ERROR, row8b.syncStatus)
            assertEquals("new-local-8b", row8b.summary)
            assertEquals("/user/work/$uid8b.ics", row8b.conflictRemoteHref)
            assertTrue(editor.sameContent(sourceBody8b, row8b.conflictRemoteIcs!!, uid8b, shanghai))
            assertNull(outbox.get(h8b.owner.id))
            assertTrue(fake.requests("DELETE").isEmpty())
            assertEquals(sourceBody8b, fake.resource("/user/work/", "$uid8b.ics")!!.ics)
            assertEquals(thirdCopy8b, fake.resource("/user/third/", "$uid8b.ics")!!.ics)
            assertEquals(1, events.listByCalendar(third.id).count { it.uid == uid8b })
        }
    }

    private companion object {
        const val NOW = 1_768_000_000_000L
        const val ORIGINAL_SUMMARY = "合成周会（标题待改）"
        const val RENAMED = "合成周会（已改名，仅验证保真）"
        const val FIRST_EDIT = "合成周会（第一次搬家）"
        const val THIRD_EDIT = "合成周会（第三次改名）"
    }
}
