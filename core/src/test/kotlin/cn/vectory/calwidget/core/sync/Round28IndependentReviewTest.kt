package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.SlotVerdict
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.RemoteSnapshot
import cn.vectory.calwidget.core.storage.RestoreRejectedException
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.draftOf
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Round 28 回归（独立于外部评审用例）——证据 / 身份模型：
 * 服务器上的一句「同 UID 正文」只有出自本行确实发出过的提交记录，才是本行可支配的版本；认领之后的新正文按 If-Match 条件重推，
 * 步骤 2 清理只认实际获确认的版本。还原占位核对里「正文相同」即同一版本，强标签不同不挡还原；快照带弱标签过不了还原门槛。
 * 实例身份：资源自带 VTIMEZONE 的自定义 TZID 按固定偏移证明两个写法指向同一实例；未知 TZID 无法定论。
 */
class Round28IndependentReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round28-regression"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 28//ZH", "BEGIN:VEVENT",
        "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z", "DTEND:20261102T100000Z", "SUMMARY:$title",
        "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    /** 自带 VTIMEZONE（固定 +01:00、无夏令时）的日循环系列，带一个分离例外；[recurrenceIdLine] 是例外上的整条 `RECURRENCE-ID` 属性行。 */
    private fun series(seriesUid: String, recurrenceIdLine: String): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 28//ZH",
        "BEGIN:VTIMEZONE", "TZID:X-CALW-ZONE", "BEGIN:STANDARD", "DTSTART:19700101T000000", "TZOFFSETFROM:+0100", "TZOFFSETTO:+0100", "END:STANDARD", "END:VTIMEZONE",
        "BEGIN:VEVENT", "UID:$seriesUid", "DTSTAMP:20261101T080000Z",
        "DTSTART;TZID=X-CALW-ZONE:20261102T090000", "DTEND;TZID=X-CALW-ZONE:20261102T100000", "RRULE:FREQ=DAILY;COUNT=5", "SUMMARY:Series",
        "END:VEVENT",
        "BEGIN:VEVENT", "UID:$seriesUid", "DTSTAMP:20261101T080000Z", recurrenceIdLine,
        "DTSTART:20261103T120000Z", "DTEND:20261103T130000Z", "SUMMARY:Moved",
        "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    private fun sameBody(a: String, b: String) = editor.sameContent(a, b, uid, zone)

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile("round28.db").absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "round28-${++ids}" }, outbox)
        lateinit var id: String
        val row get() = checkNotNull(events.get(id))
        val entry get() = outbox.get(id)

        suspend fun init(initial: String = ics("Initial")) {
            fake.start()
            AccountRepository(db) { now }.upsert(
                Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "mar", "mar", null, null, now, now),
            )
            for ((calendarId, path) in listOf("home" to home, "work" to work)) {
                fake.addCalendar(path, calendarId)
                calendars.upsert(
                    Calendar(calendarId, Account.SINGLE_ACCOUNT_ID, path, calendarId, null, null, true, false, false, true, null, null, 0, now),
                )
            }
            fake.putResource(home, name, initial)
            assertTrue(sync().errors.toString(), sync().errors.isEmpty())
            id = events.listByCalendar("home").single { it.uid == uid }.id
        }

        suspend fun sync(force: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "mar", "secret"), forceFullPull = force)

        fun move() {
            now += 1000
            events.move(id, "work")
        }

        fun edit(title: String) {
            now += 1000
            events.update(id, draftOf(row, editor, zone).copy(summary = title))
        }

        /** 迁入路径上的步骤 1 PUT：服务器保存后回 503（响应丢失），之后一切照常。 */
        fun loseFirstStep1Put() {
            var lost = false
            fake.beforeProcessing = { request ->
                if (!lost && request.method == "PUT" && request.path == work + name && request.getHeader("If-None-Match") == "*") {
                    lost = true
                    fake.putResource(work, name, request.body.readUtf8())
                    MockResponse().setResponseCode(503)
                } else null
            }
        }

        fun conditionalPuts() = fake.requests("PUT").filter { it.getHeader("If-Match") != null }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }

    @Test fun lostStep1PutWithLaterEditReplaysConditionallyAndCleanupStaysConditional() = test {
        init()
        edit("Local edit")
        move()
        loseFirstStep1Put()
        val lost = sync()
        assertEquals(listOf("远端服务暂时不可用（HTTP 503）"), lost.errors)
        assertEquals(1, lost.pushRetrying)
        assertEquals(OutboxOpKind.MOVE, entry?.opKind)
        assertTrue(fake.requests("DELETE").isEmpty())
        // 丢失的提交之后本地又有编辑；与此同时源副本被他端改动
        edit("Later local edit")
        val peer = ics("Peer edit at source")
        fake.putResource(home, name, peer)
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000L
        val retried = sync()
        // 重试撞 412：按提交记录认领本行确实写过的那份旧版本，再以 If-Match 条件重推新正文（不是 If-None-Match 覆盖，也不是放弃本地编辑）
        val replay = conditionalPuts().singleOrNull()
        assertNotNull("应恰有一次 If-Match 条件重推，实际：" + fake.requests("PUT").map { it.path + " " + it.getHeader("If-Match") }, replay)
        assertTrue(replay!!.body.readUtf8().contains("SUMMARY:Later local edit"))
        assertTrue(sameBody(peer, fake.resource(home, name)!!.ics))
        assertTrue(fake.resource(work, name)!!.ics.contains("SUMMARY:Later local edit"))
        assertEquals("Later local edit", row.summary)
        // 步骤 2 清理只认实际获确认的版本：源已被他端改动 ⇒ 条件 DELETE 被 412 拒绝，源副本原样保留，绝无不带条件的 DELETE
        assertTrue(fake.requests("DELETE").isNotEmpty() && fake.requests("DELETE").all { it.getHeader("If-Match") != null })
        assertEquals(1, retried.pushConflicts)
        assertTrue(fake.resource(home, name)!!.ics.contains("SUMMARY:Peer edit at source"))
    }

    @Test fun lostStep1PutReplacedByPeerVersionIsNotAdoptedAndKeepsBothCopies() = test {
        init()
        edit("Local edit")
        move()
        loseFirstStep1Put()
        assertEquals(1, sync().pushRetrying)
        // 另一客户端把迁入路径上的副本改成了别的版本：它不再是本行提交的那一份
        val peer = ics("Peer replaced the target")
        fake.putResource(work, name, peer)
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000L
        val retried = sync()
        assertEquals(1, retried.pushErrors)
        assertTrue("不得以 If-Match 覆盖他端版本", conditionalPuts().isEmpty())
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("Local edit", row.summary)
        assertEquals(home + name, row.remoteHref)
        assertEquals(home + name, row.conflictRemoteHref)
        assertTrue(sameBody(ics("Initial"), row.conflictRemoteIcs!!))
        assertNull(entry)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(sameBody(peer, fake.resource(work, name)!!.ics))
        assertTrue(sameBody(ics("Initial"), fake.resource(home, name)!!.ics))
    }

    @Test fun identicalBodyUnderADifferentStrongTagDoesNotBlockTheRestoreEntry() = test {
        init()
        move()
        fake.deleteResource(home, name)
        val target = ics("Target snapshot")
        fake.putResource(work, name, target)
        val failed = sync()
        assertEquals(1, failed.pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(work + name, row.conflictRemoteHref)
        val snapshotTag = row.conflictRemoteEtag
        assertNotNull(snapshotTag)
        // 阶段 C 已把迁入路径上的副本拉成一条 CLEAN 行；之后服务器以新的强标签保存了同一份正文
        val occupantBefore = events.listByCalendar("work").single { it.uid == uid && it.id != id }
        assertEquals(SyncStatus.CLEAN, occupantBefore.syncStatus)
        fake.putResource(work, name, target)
        assertTrue(sync(force = true).errors.toString(), sync(force = true).errors.isEmpty())
        val occupant = events.listByCalendar("work").single { it.uid == uid && it.id != id }
        assertNotEquals(snapshotTag, occupant.etag)
        assertTrue(sameBody(target, occupant.icalendarData))
        // 正文相同就是同一版本：还原入口不再被挡住，也不把快照改写成「更新的版本」
        assertTrue(events.canRestoreRemoteVersion(row))
        assertEquals(snapshotTag, row.conflictRemoteEtag)
        events.restoreRemoteVersion(id)
        assertEquals(listOf(work + name), events.listByCalendar("work").filter { it.uid == uid }.map { it.remoteHref })
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertTrue(sameBody(target, row.icalendarData))
    }

    @Test fun weakSnapshotTagKeepsItsMarkerAndFailsTheRestoreGate() = test {
        init()
        move()
        fake.deleteResource(home, name)
        val target = ics("Target snapshot")
        fake.putResource(work, name, target)
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == work + name) MockResponse().setResponseCode(200).setHeader("ETag", "W/\"weak-tag\"").setBody(target)
            else null
        }
        val failed = sync()
        fake.beforeProcessing = null
        assertEquals(1, failed.pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("W/\"weak-tag\"", row.conflictRemoteEtag)
        assertFalse(events.canRestoreRemoteVersion(row))
        assertTrue(sameBody(target, fake.resource(work, name)!!.ics))
        assertNull(fake.resource(home, name))
    }

    @Test fun declaredCustomZoneProvesTheSameInstanceAcrossEquivalentSpellings() {
        val a = series("round28-series", "RECURRENCE-ID;TZID=X-CALW-ZONE:20261103T090000")
        val sameInstant = series("round28-series", "RECURRENCE-ID:20261103T080000Z")
        val otherInstant = series("round28-series", "RECURRENCE-ID:20261103T090000Z")
        val recurrenceId = "20261103T090000"
        // +01:00 的 09:00 与 UTC 的 08:00 是同一个实例；资源自带的 VTIMEZONE 给出了确定偏移
        assertTrue(editor.sameRecurrenceSlot(a, sameInstant, "round28-series", recurrenceId, zone))
        assertEquals(SlotVerdict.Same, editor.slotVerdict(a, sameInstant, "round28-series", recurrenceId, zone))
        assertFalse(editor.slotUncertain(a, sameInstant, "round28-series", recurrenceId, zone))
        // 差一小时是另一个实例，同样可以定论
        assertEquals(SlotVerdict.Different, editor.slotVerdict(a, otherInstant, "round28-series", recurrenceId, zone))
        assertFalse(editor.slotUncertain(a, otherInstant, "round28-series", recurrenceId, zone))
    }

    @Test fun undeclaredTzidOnRecurrenceIdIsUncertainRatherThanADifferentInstance() {
        val unknown = series("round28-series", "RECURRENCE-ID;TZID=Mars/Olympus:20261103T090000")
        val candidate = series("round28-series", "RECURRENCE-ID:20261103T080000Z")
        val recurrenceId = "20261103T090000"
        // 时区无法严格确定：既不能把对方当成同一实例的副本，也不能断定是另一个实例
        assertTrue(editor.slotUncertain(unknown, candidate, "round28-series", recurrenceId, zone))
        assertEquals(SlotVerdict.Unknown, editor.slotVerdict(unknown, candidate, "round28-series", recurrenceId, zone))
        assertFalse(editor.sameRecurrenceSlot(unknown, candidate, "round28-series", recurrenceId, zone))
        // 两段原文写法完全相同也一样无法定论（相同的字面不证明相同的时刻）
        assertEquals(SlotVerdict.Unknown, editor.slotVerdict(unknown, unknown, "round28-series", recurrenceId, zone))
        // 主事件不涉及时区，恒为同一实例
        assertEquals(SlotVerdict.Same, editor.slotVerdict(unknown, candidate, "round28-series", null, zone))
    }

    @Test fun restoreUsesTheExactSnapshotTheUserSaw() = test {
        init()
        edit("Local edit")
        val path = home + name
        val s1 = ics("Remote one")
        events.markError(id, "远端同路径资源 UID 不一致", s1, "s1", remoteHref = path)
        val seen = row
        assertEquals(RemoteSnapshot(path, "s1", false, s1), RemoteSnapshot.of(seen))
        assertTrue(events.canRestoreRemoteVersion(seen))
        val localBody = seen.icalendarData
        // 用户看到 S1 之后，后台同步把行内快照换成了同一路径上的 S2
        val s2 = ics("Remote two")
        events.markError(id, "远端同路径资源 UID 不一致", s2, "s2", remoteHref = path)
        val rejected = runCatching { events.restoreRemoteVersion(id, RemoteSnapshot.of(seen)) }.exceptionOrNull()
        assertTrue(rejected.toString(), rejected is RestoreRejectedException)
        assertEquals("远端快照已变化，请确认后再次还原", rejected?.message)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue(sameBody(s2, checkNotNull(row.conflictRemoteIcs)))
        assertEquals(localBody, row.icalendarData)
        assertNotNull(entry)
        // 只有标签变了（正文相同）同样拒绝：用户确认的是带标签的那一份
        events.markError(id, "远端同路径资源 UID 不一致", s2, "s2b", remoteHref = path)
        val staleTag = runCatching { events.restoreRemoteVersion(id, RemoteSnapshot.of(row).copy(etag = "s2")) }.exceptionOrNull()
        assertTrue(staleTag.toString(), staleTag is RestoreRejectedException)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        // 看过新快照之后再还原：落地的正是用户这次看到的那一份
        val restored = checkNotNull(events.restoreRemoteVersion(id, RemoteSnapshot.of(row)))
        assertEquals(SyncStatus.CLEAN, restored.syncStatus)
        assertTrue(sameBody(s2, restored.icalendarData))
        assertEquals("s2b", restored.etag)
        assertNull(restored.conflictRemoteIcs)
        assertNull(entry)
    }

    @Test fun takeRemoteRejectsWhenTheConflictSnapshotChangedAfterTheUserChose() = test {
        init()
        edit("Local edit")
        fake.putResource(home, name, ics("Remote one"))
        val conflicted = sync()
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        assertEquals(0, conflicted.pushErrors)
        val seen = row
        assertTrue(sameBody(ics("Remote one"), checkNotNull(seen.conflictRemoteIcs)))
        assertEquals(home + name, seen.conflictRemoteHref)
        val localBody = seen.icalendarData
        // 用户盯着冲突面板时，后台同步又拉到了更新的远端版本：行内快照随之刷新
        val s2 = ics("Remote two")
        fake.putResource(home, name, s2)
        sync()
        val refreshed = row
        assertTrue(sameBody(s2, checkNotNull(refreshed.conflictRemoteIcs)))
        assertNotEquals(RemoteSnapshot.of(seen), RemoteSnapshot.of(refreshed))
        // 按用户看到的那份快照执行「使用远端」或「还原远端版本」：拒绝且不改动任何数据
        val takeRejected = runCatching { events.resolveConflictTakeRemote(id, RemoteSnapshot.of(seen)) }.exceptionOrNull()
        assertTrue(takeRejected.toString(), takeRejected is RestoreRejectedException)
        val restoreRejected = runCatching { events.restoreRemoteVersion(id, RemoteSnapshot.of(seen)) }.exceptionOrNull()
        assertTrue(restoreRejected.toString(), restoreRejected is RestoreRejectedException)
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        assertTrue(sameBody(s2, checkNotNull(row.conflictRemoteIcs)))
        assertEquals(localBody, row.icalendarData)
        assertNull(entry)
        // 看过新版本后再选一次：落地的才是用户这次看到的
        val taken = checkNotNull(events.resolveConflictTakeRemote(id, RemoteSnapshot.of(row)))
        assertEquals(SyncStatus.CLEAN, taken.syncStatus)
        assertTrue(sameBody(s2, taken.icalendarData))
        assertNull(taken.conflictRemoteIcs)
        assertNull(entry)
    }
    /** 同一规范路径的另一种等价写法（`r` 的百分号编码）。 */
    private val aliasName get() = "%72" + name.substring(1)

    @Test fun moveStep1DoesNotEvictIndependentResourceReportedUnderAnotherSpelling() = test {
        init()
        // 服务器在 work 上用两种等价写法各报一份独立资源（与本行 UID 不同）：此后这两种写法在它眼里是两份资源
        val bystander = ics("Bystander").replace("UID:$uid", "UID:round28-bystander")
        fake.putResource(work, name, bystander)
        fake.putResource(work, aliasName, bystander.replace("20261102T", "20261103T"))
        val imported = sync(force = true)
        assertTrue(imported.errors.toString(), imported.errors.isEmpty())
        val other = events.getByHref("work", work + aliasName)!!
        assertEquals("Bystander", other.summary)
        // 字面写法那份随后被他端删除：它是本行迁入路径上的占位，在步骤 1 获确认时淘汰；另一种写法那份仍在服务器上，是独立资源
        fake.freezeCtag = true
        fake.deleteResource(work, name)
        move()
        val moved = sync()
        assertTrue(moved.errors.toString(), moved.errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(work + name, row.remoteHref)
        val kept = requireNotNull(events.get(other.id)) { "另一种写法上的独立资源行被淘汰了" }
        assertEquals("Bystander", kept.summary)
        assertEquals(work + aliasName, kept.remoteHref)
        assertEquals(SyncStatus.CLEAN, kept.syncStatus)
    }

    @Test fun restoreIgnoresIndependentResourceUnderAnotherSpellingOfTheTargetPath() = test {
        init()
        move()
        fake.deleteResource(home, name)
        val target = ics("Target snapshot")
        fake.putResource(work, name, target)
        val failed = sync()
        assertEquals(1, failed.pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(work + name, row.conflictRemoteHref)
        // 服务器用另一种等价写法报回一份独立资源（正文不同）：这条路径上区分多种写法
        fake.putResource(work, aliasName, ics("Independent resource").replace("20261102T", "20261103T"))
        val pulled = sync(force = true)
        assertTrue(pulled.errors.toString(), pulled.errors.isEmpty())
        assertEquals(2, events.listByCalendar("work").count { it.id != id })
        // 字面写法上的占位随后被他端删除（全量对账清掉它的行）：目标路径的字面写法上已没有占位
        fake.deleteResource(work, name)
        val reconciled = sync(force = true)
        assertTrue(reconciled.errors.toString(), reconciled.errors.isEmpty())
        val others = events.listByCalendar("work").filter { it.id != id }
        assertEquals(listOf(work + aliasName), others.map { it.remoteHref })
        // 另一种写法上的独立资源不是这条路径的占位：既不挡还原，也不被当成「更新的版本」写进快照，更不会被淘汰
        assertEquals(work + name, row.conflictRemoteHref)
        assertTrue(events.canRestoreRemoteVersion(row))
        val restored = events.restoreRemoteVersion(id)!!
        assertEquals(SyncStatus.CLEAN, restored.syncStatus)
        assertEquals(work + name, restored.remoteHref)
        assertTrue(sameBody(target, restored.icalendarData))
        val kept = requireNotNull(events.get(others.single().id)) { "另一种写法上的独立资源行被淘汰了" }
        assertEquals("Independent resource", kept.summary)
        assertEquals(SyncStatus.CLEAN, kept.syncStatus)
    }
}
