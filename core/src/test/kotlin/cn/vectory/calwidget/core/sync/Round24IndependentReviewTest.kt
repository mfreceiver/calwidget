package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.draftOf
import cn.vectory.calwidget.core.storage.recordRecreateBaseline
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round24IndependentReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val a = "/user/alpha/"
    private val b = "/user/bravo/"
    private val c = "/user/charlie/"
    private val uid = "round22-independent"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun body(title: String, id: String = uid, exception: Boolean = false): String {
        val main = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Review//EN", "BEGIN:VEVENT",
            "UID:$id", "DTSTAMP:20261001T120000Z", "DTSTART:20261002T120000Z",
            "DTEND:20261002T130000Z", "SUMMARY:$title", "RRULE:FREQ=DAILY;COUNT=3", "END:VEVENT",
        )
        val extra = listOf(
            "BEGIN:VEVENT", "UID:$id", "DTSTAMP:20261001T130000Z", "RECURRENCE-ID:20261003T120000Z",
            "DTSTART:20261003T150000Z", "DTEND:20261003T160000Z", "SUMMARY:remote-only-exception", "END:VEVENT",
        )
        return (main + (if (exception) extra else emptyList()) + listOf("END:VCALENDAR", "")).joinToString("\r\n")
    }

    private fun same(expected: String, actual: String?): Boolean =
        actual != null && editor.sameContent(expected, actual, uid, zone)

    private inner class Fixture {
        val fake = FakeRadicale()
        val dbPath = temp.newFile("review.db").absolutePath
        var db = JdbcSqlDatabase(dbPath).also { SchemaMigrator.migrate(it) }
        var now = 1790870400000L
        var count = 0
        var calendars = CalendarRepository(db) { now }
        var outbox = OutboxRepository(db) { now }
        var events = repository()
        lateinit var eventId: String
        val row get() = checkNotNull(events.get(eventId))
        val entry get() = outbox.get(eventId)
        val fallbackName get() = "$uid-$eventId.ics"
        val fallback get() = a + fallbackName

        fun repository() = EventRepository(db, editor, zone, { now }, { "review-${++count}" }, outbox)

        fun reopen() {
            db.close()
            db = JdbcSqlDatabase(dbPath).also { SchemaMigrator.migrate(it) }
            calendars = CalendarRepository(db) { now }
            outbox = OutboxRepository(db) { now }
            events = repository()
        }

        suspend fun init(etagless: Boolean) {
            fake.start()
            AccountRepository(db) { now }.upsert(Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "user", "user", null, null, now, now))
            for ((id, path) in listOf("a" to a, "b" to b, "c" to c)) {
                fake.addCalendar(path, id, true)
                calendars.upsert(Calendar(id, Account.SINGLE_ACCOUNT_ID, path, id, null, null, true, false, false, true, null, null, 0, now))
            }
            val initial = body("source-original")
            fake.putResource(a, name, initial)
            if (etagless) {
                eventId = events.upsertFromRemote("a", uid, a + name, null, initial, zone).event.id
            } else {
                assertTrue(sync().errors.isEmpty())
                eventId = events.listByCalendar("a").single().id
            }
        }

        suspend fun sync(force: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "user", "pass"), forceFullPull = force)

        fun edit(summary: String): Event {
            now += 1000
            return events.update(eventId, draftOf(row, editor, zone).copy(summary = summary))
        }

        fun move(to: String) {
            now += 1000
            events.move(eventId, to)
        }

        fun due() { now += 6 * 60_000L }

        fun occupySource() { fake.putResource(a, name, body("foreign occupant", "foreign")) }

        suspend fun rehome(duringDelete: () -> Unit = {}): Event {
            move("b")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == a + name) {
                    duringDelete()
                    fake.putResource(a, name, body("source-restored"))
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            events.restoreRemoteVersion(eventId)
            return events.listByCalendar("b", includeDeleted = true).single()
        }

        fun forceFallbackCreate() {
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == b + name) {
                    occupySource()
                    edit("local-before-create")
                }
                null
            }
        }
    }

    private fun test(etagless: Boolean = false, exercise: suspend Fixture.() -> Unit) {
        val f = Fixture()
        try {
            runBlocking {
                f.init(etagless)
                f.exercise()
            }
        } finally {
            f.fake.shutdown()
            f.db.close()
        }
    }

    @Test fun fullPullKeepsSourceSnapshotWhenTargetForkIsListed() = test {
        val source = row
        move("c")
        val local = edit("unsent change")
        val fork = body("independent C master", exception = true)
        val detached = fork.substringBefore("BEGIN:VEVENT") +
            "BEGIN:VEVENT" + fork.substringAfter("END:VEVENT\r\nBEGIN:VEVENT")
        fake.putResource(c, name, fork.substringBefore("END:VEVENT") + "END:VEVENT\r\nEND:VCALENDAR\r\n")
        fake.putResource(c, "detached.ics", detached)
        fake.clearLog()
        val report = sync(force = true)
        val independent = events.getByHref("c", c + name)
        val exception = events.getByHref("c", c + "detached.ics")
        assertEquals("rows=${events.listByCalendar("c").map { Triple(it.id, it.remoteHref, it.recurrenceId) }}; report=$report",
            a + name, row.conflictRemoteHref)
        assertEquals(source.icalendarData.replace("\r\n", "\n"), row.conflictRemoteIcs?.replace("\r\n", "\n"))
        assertEquals(local.icalendarData, row.icalendarData)
        assertNotNull(independent)
        assertNotEquals(eventId, independent?.id)
        assertNotNull(exception?.recurrenceId)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun fullPullCannotClaimTargetWithMatchingEventAndDifferentEnvelope() = test {
        move("c")
        val local = edit("same event, independent resource")
        val target = local.icalendarData.replace("VERSION:2.0", "VERSION:2.0\r\nX-CALENDAR-NOTE:independent C")
        fake.putResource(c, name, target)
        val report = sync(force = true)
        assertEquals("report=$report; bound=${row.remoteHref}; summary=${row.summary}", SyncStatus.ERROR, row.syncStatus)
        assertEquals(a + name, row.remoteHref)
        assertEquals(local.icalendarData, row.icalendarData)
        // 全量拉取的正文来自 REPORT 内联 calendar-data，经 XML 解析后只剩 LF 且无收尾换行（SyncDavXml 读取 element.textContent）：
        // 只比较行尾规范化并去收尾空白后的整份资源
        assertEquals(
            target.replace("\r\n", "\n").trimEnd(),
            events.getByHref("c", c + name)?.icalendarData?.replace("\r\n", "\n")?.trimEnd(),
        )
        assertNotEquals(eventId, events.getByHref("c", c + name)?.id)
    }

    @Test fun divergentMoveDoesNotStoreForeignSourceReplacement() = test {
        move("c")
        val local = edit("moving")
        val fork = body("independent C fork", exception = true)
        fake.putResource(c, name, fork)
        occupySource()
        fake.beforeProcessing = { request ->
            if (request.method == "REPORT") MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(local.icalendarData, row.icalendarData)
        // Round 25 起：源端被异物顶替时绝不存异物；目标路径上这份同身份的分叉是本事件在服务器上仅存的版本，
        // 与「源端已不在」同一规则（Round 22 item8），存为快照且来源 href = 迁入路径
        assertTrue("An unrelated UID was stored as the source snapshot: ${row.conflictRemoteIcs}", same(fork, row.conflictRemoteIcs))
        assertEquals(c + name, row.conflictRemoteHref)
    }

    @Test fun update403GetIdentityGateRejectsDifferentUidAndClearsCursor() = test {
        val local = edit("local")
        occupySource()
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == a + name -> MockResponse().setResponseCode(403)
                request.method == "REPORT" -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        fake.clearLog()
        assertEquals(1, sync().pushErrors)
        assertTrue(fake.requests("GET").any { it.path == a + name })
        assertTrue(fake.requests("REPORT").any { it.path == a })
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(local.icalendarData, row.icalendarData)
        assertNull(row.conflictRemoteIcs)
    }

    @Test fun update403Get404ForcesReportEvenWhenCalendarDidNotChange() = test {
        val source = row
        val local = edit("local")
        assertNotNull(calendars.get("a")?.syncToken)
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == a + name -> MockResponse().setResponseCode(403)
                request.method == "GET" && request.path == a + name -> MockResponse().setResponseCode(404)
                else -> null
            }
        }
        fake.clearLog()
        assertEquals(1, sync().pushErrors)
        assertTrue(fake.requests("GET").any { it.path == a + name })
        assertTrue(fake.requests("REPORT").any {
            it.path == a && it.body.clone().readUtf8().let { xml ->
                xml.contains("<d:sync-collection") && !xml.contains("<d:sync-token")
            }
        })
        assertEquals(source.icalendarData, row.conflictRemoteIcs)
        assertEquals(a + name, row.conflictRemoteHref)
        assertEquals(local.icalendarData, row.icalendarData)
    }

    @Test fun update403SnapshotDoesNotConsumeRetargetedMove() = test {
        val local = edit("move after forbidden")
        var moved = false
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == a + name -> MockResponse().setResponseCode(403)
                request.method == "GET" && request.path == a + name && !moved -> {
                    move("c")
                    moved = true
                    null
                }
                else -> null
            }
        }
        val report = sync()
        assertTrue(moved)
        assertEquals(0, report.pushErrors)
        assertEquals(OutboxOpKind.MOVE, entry?.opKind)
        assertEquals("c", entry?.targetCalendarId)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertNull(row.conflictRemoteIcs)
    }

    @Test fun update403SnapshotDoesNotSuspendNewDeleteQueuedDuringGet() = test {
        edit("update that will be refused")
        var deleted = false
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == a + name -> MockResponse().setResponseCode(403)
                request.method == "GET" && request.path == a + name && !deleted -> {
                    now += 1000
                    events.delete(eventId)
                    deleted = true
                    null
                }
                else -> null
            }
        }
        val report = sync()
        assertTrue(deleted)
        assertEquals(OutboxOpKind.DELETE, entry?.opKind)
        assertEquals("The obsolete UPDATE refusal stopped the new DELETE; report=$report", SyncStatus.DELETED_LOCAL, row.syncStatus)
        fake.beforeProcessing = null
        sync()
        assertNull(fake.resource(a, name))
    }

    @Test fun removingEtagDoesNotKeepStaleSnapshotTag() = test {
        edit("local edit")
        val remote = body("remote fork")
        events.markPermanentPushError(eventId, "fixture", remote, "old-tag", "a", a + name)
        val pulled = events.upsertFromRemote("a", uid, a + name, null, remote, zone)
        assertNull("Latest snapshot without ETag was ignored: $pulled", row.conflictRemoteEtag)
    }

    @Test fun cleanPullClearsBaselinesAfterConfirmedRemoteBody() = test {
        // 同日历 UPDATE 形态：出错行仍绑在自己的远端路径上，该路径上的远端正文已是本行提交的正文（被代理回成失败的写入其实已生效）
        val local = edit("ready")
        val target = a + name
        checkNotNull(outbox.beginPut(checkNotNull(entry), local, target))
        db.transaction { it.recordRecreateBaseline(eventId, a + name, body("old submitted source")) }
        events.markError(eventId, "fixture preserving baseline")
        outbox.delete(eventId)
        val pulled = events.upsertFromRemote("a", uid, target, "confirmed-tag", local.icalendarData, zone)
        assertTrue("pulled=$pulled", pulled is EventRepository.RemoteUpsertResult.UpdatedClean)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertTrue(events.recreateBaselines(eventId).isEmpty())
    }

    @Test fun cleanPullDoesNotAdoptErrorRowThroughUnconfirmedTargetPath() = test {
        // 步骤 1 被拒的跨日历 MOVE 残留（行已切到目标日历、仍绑着源资源、outbox 已移除、迁入路径上留着从未获确认的提交）：
        // 迁入路径上后来出现的相同正文只是一份相同的副本，不代表这次推送获确认——不认领（行保持出错态与移动意图）、不改写行上的任何状态，
        // 这份远端资源单独成行；恢复走推送阶段带核验的认领或由用户处理
        move("c")
        val local = edit("ready")
        val target = c + name
        checkNotNull(outbox.beginPut(checkNotNull(entry), local, target))
        db.transaction { it.recordRecreateBaseline(eventId, a + name, body("old submitted source")) }
        events.markError(eventId, "fixture preserving baseline")
        outbox.delete(eventId)
        // 此刻的基线：夹具显式登记的那份，加上行第一次产生本地改动（move）时记下的编辑基线（行在源路径上确认过的正文）
        val before = events.recreateBaselines(eventId).map { it.href to it.ics }.toSet()
        assertEquals(2, before.size)
        assertTrue(before.contains(a + name to body("old submitted source")))
        val pulled = events.upsertFromRemote("c", uid, target, "confirmed-tag", local.icalendarData, zone)
        assertTrue("pulled=$pulled", pulled is EventRepository.RemoteUpsertResult.Inserted)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(a + name, row.remoteHref)
        assertTrue(same(local.icalendarData, row.icalendarData))
        // 经未确认路径到达的资源不动这条出错行：既有的基线一份不少、也一份不多（没有把这份远端正文登记成基线）
        assertEquals(before, events.recreateBaselines(eventId).map { it.href to it.ics }.toSet())
        assertEquals(c + name, events.listByCalendar("c").single { it.id != eventId }.remoteHref)
    }

    @Test fun saveAsCopyUsesTheSameRestoreCleanup() = test {
        val original = row
        val local = edit("local edit")
        db.transaction { it.recordRecreateBaseline(eventId, a + name, local.icalendarData) }
        events.markUpdateConflictIfUnchanged(eventId, "a", a + name, uid, original.etag, original.icalendarData, false, zone)
        val copy = events.resolveConflictSaveAsCopy(eventId)
        assertEquals(SyncStatus.NEW_LOCAL, copy.syncStatus)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertTrue(events.recreateBaselines(eventId).isEmpty())
    }

    @Test fun differentlyEscapedEquivalentHrefStillRecognizesOwnBaseline() = test {
        val original = row
        val previous = body("previously sent version")
        fake.putResource(a, name, previous)
        db.transaction { it.recordRecreateBaseline(eventId, a + "%72" + name.drop(1), previous) }
        val local = edit("latest version")
        assertNotEquals(original.etag, fake.resource(a, name)?.etag)
        val report = sync()
        assertEquals("Equivalent percent-encoded href failed to match; report=$report", SyncStatus.CLEAN, row.syncStatus)
        assertTrue(same(local.icalendarData, fake.resource(a, name)?.ics))
    }

    @Test fun caseAndTrailingSlashCannotAuthorizeAtAnotherPath() = test {
        val previous = body("independent target")
        fake.putResource(a, name, previous)
        db.transaction {
            it.recordRecreateBaseline(eventId, a + name.replaceFirstChar(Char::uppercase), previous)
            it.recordRecreateBaseline(eventId, a + name + "/", previous)
        }
        edit("latest version")
        assertEquals(1, sync().pushConflicts)
        assertEquals(previous, fake.resource(a, name)?.ics)
    }

    @Test fun quotedParameterTrailingSpaceMustNotAuthorizeDeletingChangedBackup() = test {
        val original = row.icalendarData.replace("SUMMARY:", "SUMMARY;X-NOTE=\"Alpha\":")
        fake.putResource(a, name, original)
        assertTrue(sync().errors.isEmpty())
        val tombstone = rehome()
        val before = checkNotNull(fake.resource(b, name)).ics
        assertTrue(before.contains("X-NOTE=\"Alpha\""))
        val changed = before.replace("X-NOTE=\"Alpha\"", "X-NOTE=\"Alpha \"")
        val new = fake.putResource(b, name, changed)
        assertNotEquals(tombstone.etag, new.etag)
        occupySource()
        fake.clearLog()
        sync()
        sync()
        assertTrue(
            "B=${fake.resource(b, name)?.ics}; fallback=${fake.resource(a, fallbackName)?.ics}; DELETE=${fake.requests("DELETE").map { it.path to it.getHeader("If-Match") }}",
            listOfNotNull(fake.resource(b, name)?.ics, fake.resource(a, fallbackName)?.ics, row.conflictRemoteIcs)
                .any { it.contains("X-NOTE=\"Alpha \"") },
        )
    }

    @Test fun nestedComponentsPreserveComponentNameAndHierarchy() {
        val alarm = "BEGIN:VALARM\r\nTRIGGER:-PT15M\r\nACTION:DISPLAY\r\nDESCRIPTION:test\r\nEND:VALARM"
        val original = body("alarm").replace("END:VEVENT", "$alarm\r\nEND:VEVENT")
        assertFalse(same(original, original.replace("VALARM", "X-REMOTE-ALARM")))
    }

    @Test fun endExtensionBelongsToItsOriginalProperty() {
        val end = body("end").replace("DTEND:", "DTEND;X-MEASURE=remote:")
        val duration = end.replace("DTEND;X-MEASURE=remote:20261002T130000Z", "DURATION;X-MEASURE=remote:PT1H")
        assertFalse(same(end, duration))
    }

    @Test fun dtEndFloatingAndZonedEndsStayDistinct() {
        val floating = body("floating").replace("20261002T120000Z", "20261002T120000").replace("20261002T130000Z", "20261002T130000")
        val fixedEnd = floating.replace("DTEND:20261002T130000", "DTEND;TZID=UTC:20261002T130000")
        assertFalse(same(floating, fixedEnd))
    }

    @Test fun parameterValueWithLiteralSeparatorRetainsItsBoundary() {
        val original = body("subject").replace("SUMMARY:", "SUMMARY;X-NOTE=\"a\u00021:b\":")
        val different = original.replace("\"a\u00021:b\"", "a,b")
        assertFalse(same(original, different))
    }

    @Test fun unknownMultiValueParameterOrderIsPreserved() {
        val original = body("subject").replace("SUMMARY:", "SUMMARY;X-PRIORITY-LIST=first,second:")
        assertFalse(same(original, original.replace("first,second", "second,first")))
    }

    @Test fun knownMemberOrderDoesNotMatterButCalendarAddressCaseDoes() {
        val original = body("subject").replace("END:VEVENT", "ATTENDEE;MEMBER=\"mailto:A@example.test\",\"mailto:B@example.test\":mailto:who@example.test\r\nEND:VEVENT")
        assertTrue(same(original, original.replace("\"mailto:A@example.test\",\"mailto:B@example.test\"", "\"mailto:B@example.test\",\"mailto:A@example.test\"")))
        assertFalse(same(original, original.replace("mailto:A@", "mailto:a@")))
    }

    @Test fun periodAndTriggerRelatedKeepTheirOwnSemantics() {
        val original = body("period").replace("END:VEVENT", """RDATE;VALUE=PERIOD:20261009T120000Z/PT2H
BEGIN:VALARM
TRIGGER;RELATED=END:-PT15M
ACTION:DISPLAY
DESCRIPTION:hello
END:VALARM
END:VEVENT""".replace("\n", "\r\n"))
        assertTrue(same(original, original.replace("RELATED=END", "related=end")))
        assertFalse(same(original, original.replace("RELATED=END", "RELATED=START")))
        assertFalse(same(original, original.replace("PT2H", "PT3H")))
    }

    @Test fun dtStartFloatingDoesNotBecomeBoundToTheCurrentZone() {
        val floating = body("start").replace("DTSTART:20261002T120000Z", "DTSTART:20261002T120000")
        val fixed = floating.replace("DTSTART:20261002T120000", "DTSTART;TZID=UTC:20261002T120000")
        assertFalse(same(floating, fixed))
    }

    private fun detached(title: String): String {
        val full = body(title, exception = true)
        return full.substringBefore("BEGIN:VEVENT") + "BEGIN:VEVENT" +
            full.substringAfter("END:VEVENT\r\nBEGIN:VEVENT").replace("remote-only-exception", title)
    }

    @Test fun claimedForkMustNotReleaseSourceDetachedCleanup() = test {
        val sourceDetached = detached("A exception")
        fake.putResource(a, "a-exception.ics", sourceDetached)
        sync(force = true)
        val sourceExceptionId = checkNotNull(events.getByHref("a", a + "a-exception.ics")).id
        move("c")
        val local = edit("pending migrated master")
        val target = local.icalendarData.replace("VERSION:2.0", "VERSION:2.0\r\nX-CALENDAR-NOTE:independent C master")
        fake.putResource(c, name, target)
        fake.putResource(c, "c-exception.ics", detached("independent C exception"))
        val first = sync(force = true)
        val queued = outbox.get(sourceExceptionId)
        val second = sync(force = true)
        assertTrue("first=$first; second=$second; queued=$queued; master=${row.syncStatus}; DELETE=${fake.requests("DELETE").map { it.path }}",
            fake.resource(a, "a-exception.ics")?.ics == sourceDetached)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(OutboxOpKind.MOVE, outbox.get(sourceExceptionId)?.opKind)
    }

    @Test fun seriesRestoreClearsBothRowsBaselines() = test {
        fake.putResource(a, "a-exception.ics", detached("A exception"))
        sync(force = true)
        val peer = checkNotNull(events.getByHref("a", a + "a-exception.ics"))
        move("b")
        fake.beforeProcessing = { request ->
            when {
                request.method == "DELETE" && request.path == a + name && fake.resource(a, name)?.ics?.contains("edited-master") == false ->
                    fake.putResource(a, name, body("edited-master"))
                request.method == "DELETE" && request.path == a + "a-exception.ics" && fake.resource(a, "a-exception.ics")?.ics?.contains("edited-peer") == false ->
                    fake.putResource(a, "a-exception.ics", detached("edited-peer"))
            }
            null
        }
        assertEquals(2, sync().pushConflicts)
        assertTrue(outbox.get(peer.id)?.isMoveCleanupOnly == true)
        db.transaction {
            it.recordRecreateBaseline(eventId, a + name, body("previous master submission"))
            it.recordRecreateBaseline(peer.id, a + "a-exception.ics", detached("previous detached submission"))
        }
        events.restoreRemoteVersion(eventId)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(SyncStatus.CLEAN, events.get(peer.id)?.syncStatus)
        assertEquals("a", events.get(peer.id)?.calendarId)
        assertTrue(events.recreateBaselines(eventId).isEmpty())
        assertTrue(events.recreateBaselines(peer.id).isEmpty())
    }

    @Test fun rehomeCannotRelabelSourceSnapshotAsBaselineForThirdCalendar() = test {
        rehome()
        val previouslySeenAtA = checkNotNull(fake.resource(a, name)).ics
        var moved = false
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == b + name && !moved) {
                occupySource()
                move("c")
                edit("unsent moving edit")
                fake.putResource(c, name, previouslySeenAtA)
                moved = true
            }
            null
        }
        val report = sync()
        assertTrue(moved)
        assertEquals("report=$report; PUT=${fake.requests("PUT").map { it.path to it.getHeader("If-Match") }}",
            previouslySeenAtA, fake.resource(c, name)?.ics)
        assertEquals("unsent moving edit", row.summary)
    }

    @Test fun inFlightSourceGetCannotOverwriteFormerMoveTarget() = test {
        val original = row
        move("c")
        edit("pending move to C")
        fake.putResource(c, name, original.icalendarData)
        var redirected = false
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == a + name && !redirected) {
                move("b")
                edit("now moving to B")
                redirected = true
            }
            null
        }
        fake.clearLog()
        val report = sync()
        assertTrue(redirected)
        assertEquals("b", entry?.targetCalendarId)
        assertEquals("report=$report; PUT=${fake.requests("PUT").map { it.path to it.getHeader("If-Match") }}",
            original.icalendarData, fake.resource(c, name)?.ics)
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun update403PullMustNotPublishForeignOccupantAsBoundSnapshot() = test {
        val local = edit("pending edit")
        occupySource()
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == a + name) MockResponse().setResponseCode(403) else null
        }
        assertEquals(1, sync(force = true).pushErrors)
        assertEquals(local.icalendarData, row.icalendarData)
        assertNull("Phase C put a different UID in the snapshot after resource GET rejected it", row.conflictRemoteIcs)
    }

    @Test fun dtStartUnknownExtensionParticipatesInComparison() {
        val original = body("start")
        val changed = original.replace("DTSTART:", "DTSTART;X-TIME-SOURCE=other-device:")
        assertFalse(same(original, changed))
    }

    @Test fun sourceSnapshotCanBeRestoredOnlyAtItsOriginalCalendar() = test {
        val original = row
        move("c")
        edit("pending move")
        val target = body("independent C", exception = true)
        fake.putResource(c, name, target)
        fake.beforeProcessing = { request ->
            if (request.method == "REPORT") MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushErrors)
        assertEquals(a + name, row.conflictRemoteHref)
        assertEquals(original.icalendarData.replace("\r\n", "\n"), row.conflictRemoteIcs?.replace("\r\n", "\n"))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue("A snapshot is accepted only if its restored row is rebound to A",
            events.canRestoreRemoteVersion(row))
        val restored = checkNotNull(events.restoreRemoteVersion(eventId))
        assertEquals("a", restored.calendarId)
        assertEquals(a + name, restored.remoteHref)
        assertEquals(target, fake.resource(c, name)?.ics)
    }
}
