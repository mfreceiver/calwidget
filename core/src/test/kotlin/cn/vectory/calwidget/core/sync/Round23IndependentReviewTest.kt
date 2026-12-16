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
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round23IndependentReviewTest {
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

    @Test fun updateSubmissionAtSourceCannotAuthorizeOverwritingAnotherCalendar() = test {
        val earlier = edit("earlier-local-at-a")
        fake.beforeProcessing = { request ->
            if (request.method == "PUT" && request.path == a + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        // Round 30：结果未知的那次只读得到「记录」，不是有效证据（有效证据查询为空）
        assertEquals(a + name, outbox.putSubmissionRecord(eventId)?.href)
        assertNull(outbox.putSubmission(eventId))
        assertFalse(same(earlier.icalendarData, fake.resource(a, name)?.ics))
        move("c")
        val latest = edit("latest-local-moving-to-c")
        fake.putResource(c, name, earlier.icalendarData)
        fake.beforeProcessing = null
        fake.clearLog()
        val report = sync()
        assertTrue(same(latest.icalendarData, row.icalendarData))
        assertTrue(
            "Independent C changed after prior submission only at A; report=$report, C=${fake.resource(c, name)?.ics}, " +
                "writes=${fake.requests("PUT").map { it.path to it.getHeader("If-Match") }}",
            same(earlier.icalendarData, fake.resource(c, name)?.ics),
        )
        assertNotNull(fake.resource(a, name))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        // Round 25 起：快照取已核验的源副本（行真正的远端资源，来源 href = A）；目标 C 上的同 UID 资源由 Phase C 作为
        // 独立资源拉取成另一行，不改写本行快照（Round 24 `fullPullKeepsSourceSnapshotWhenTargetForkIsListed`）
        assertEquals(a + name, row.conflictRemoteHref)
        assertTrue(same(fake.resource(a, name)!!.ics, row.conflictRemoteIcs))
    }

    @Test fun acceptingRemoteConflictExpiresBaselinesBeforeLaterRemoteExceptionRemoval() = test {
        val attempted = edit("local-old")
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == a + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertTrue(same(attempted.icalendarData, fake.resource(a, name)?.ics))
        fake.beforeResponse = null
        edit("local-next")
        val second = body("local-old", exception = true)
        fake.putResource(a, name, second)
        due()
        assertEquals(1, sync().pushConflicts)
        assertEquals(a + name, row.conflictRemoteHref)
        events.restoreRemoteVersion(eventId)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        val baselinesWhenClean = events.recreateBaselines(eventId)
        val newEdit = edit("edit-after-explicit-remote-restore")
        assertTrue(newEdit.icalendarData.contains("RECURRENCE-ID"))
        fake.putResource(a, name, attempted.icalendarData)
        fake.clearLog()
        val report = sync()
        assertTrue(
            "Stale baselines after CLEAN=${baselinesWhenClean.map { it.href }}, state=${row.syncStatus}, report=$report",
            same(attempted.icalendarData, fake.resource(a, name)?.ics),
        )
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        assertTrue(same(newEdit.icalendarData, row.icalendarData))
        assertEquals(a + name, row.conflictRemoteHref)
        assertTrue(baselinesWhenClean.isEmpty())
    }

    @Test fun changedDtendExtensionMustNotAuthorizeDeletingBackupWithFreshTag() = test {
        val original = row.icalendarData.replace("DTEND:", "DTEND;X-BACKUP-ANNOTATION=Original:")
        fake.putResource(a, name, original)
        assertTrue(sync().errors.isEmpty())
        val tombstone = rehome()
        val before = checkNotNull(fake.resource(b, name)).ics
        assertTrue(before.contains("X-BACKUP-ANNOTATION=Original"))
        val modified = before.replace("X-BACKUP-ANNOTATION=Original", "X-BACKUP-ANNOTATION=Changed")
        val new = fake.putResource(b, name, modified)
        assertNotEquals(tombstone.etag, new.etag)
        occupySource()
        fake.clearLog()
        sync()
        sync()
        assertTrue(
            "B=${fake.resource(b, name)?.ics}, fallback=${fake.resource(a, fallbackName)?.ics}, " +
                "DELETE tags=${fake.requests("DELETE").map { it.getHeader("If-Match") }}",
            listOfNotNull(fake.resource(b, name)?.ics, fake.resource(a, fallbackName)?.ics, row.conflictRemoteIcs)
                .any { it.contains("X-BACKUP-ANNOTATION=Changed") },
        )
    }

    @Test fun sourceGetWithoutStrongTagCannotAuthorizeAnOverwrite() = test {
        val source = row
        move("c")
        val local = edit("keep-local-unsent")
        assertNotNull(entry?.oldEtag)
        fake.putResource(c, name, source.icalendarData)
        fake.beforeResponse = { request ->
            if (request.method == "GET" && request.path == a + name) {
                MockResponse().setResponseCode(200).setBody(source.icalendarData)
            } else null
        }
        fake.clearLog()
        assertEquals(1, sync().pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(same(source.icalendarData, fake.resource(c, name)?.ics))
        // Round 25 起：快照取已核验的源副本（来源 href = A），不改自目标路径上的副本
        assertEquals(a + name, row.conflictRemoteHref)
    }

    @Test fun moveCleanupSnapshotTracksTheSourceAcrossRestartAndRestoresThere() = test {
        move("b")
        val fork = body("source-edited-during-delete", exception = true)
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == a + name) fake.putResource(a, name, fork)
            null
        }
        assertEquals(1, sync().pushConflicts)
        assertTrue(same(fork, row.conflictRemoteIcs))
        assertEquals(a + name, row.conflictRemoteHref)
        assertEquals(b + name, row.remoteHref)
        assertTrue(entry?.isMoveCleanupOnly == true)
        reopen()
        assertTrue(events.canRestoreRemoteVersion(row))
        val restored = checkNotNull(events.restoreRemoteVersion(eventId))
        assertEquals("a", restored.calendarId)
        assertEquals(a + name, restored.remoteHref)
        assertNull(restored.conflictRemoteHref)
        assertTrue(same(fork, restored.icalendarData))
    }

    @Test fun sameCalendarLostUpdateResponseRetriesWithFreshEtag() = test {
        val originalTag = row.etag
        val first = edit("server-stored-before-lost-ack")
        fake.beforeResponse = { request ->
            if (request.method == "PUT" && request.path == a + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        val saved = checkNotNull(fake.resource(a, name))
        assertTrue(same(first.icalendarData, saved.ics))
        // 结果未知的尝试只留痕（路径提示 / 绑定路径按值恢复的依据），不构成有效证据
        assertEquals(first.icalendarData, outbox.putSubmissionRecord(eventId)?.ics)
        assertNull(outbox.putSubmission(eventId))
        val latest = edit("newer-revision")
        due()
        reopen()
        fake.beforeResponse = null
        fake.clearLog()
        assertTrue(sync().errors.isEmpty())
        // Round 30 契约变更（r30-spec.md:23 Q2 表第 1 行「条件 PUT 结果未知后，GET 同字面路径…可用该标签条件重推当前本地版本一次」、:38）：
        // 结果未知的那次之后，重试先 GET 同字面路径；远端正是未决的那次提交且 GET 自带强标签 ⇒ 只以读到的标签条件重推恰好一次，
        // 不再把上一次（结果未知）的标签原样发一遍去撞 412。旧断言 [originalTag, saved.etag] 的第一次 PUT 即属此种重发
        assertNotEquals(originalTag, saved.etag)
        assertEquals(listOf(saved.etag), fake.requests("PUT").map { EtagNormalizer.normalize(it.getHeader("If-Match")) })
        assertTrue(same(latest.icalendarData, fake.resource(a, name)?.ics))
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertNull(entry)
        assertNull(outbox.putSubmission(eventId))
        assertTrue(events.recreateBaselines(eventId).isEmpty())
    }

    @Test fun etaglessSnapshotDedupMustConsiderCalendarEnvelope() = test {
        val local = edit("local-pending")
        events.markPermanentPushError(eventId, "fixture 403", expectedTargetCalendarId = "a")
        val first = body("peer").replace("VERSION:2.0", "VERSION:2.0\r\nX-SERVER-NOTE:first")
        val second = first.replace("X-SERVER-NOTE:first", "X-SERVER-NOTE:second")
        assertTrue(events.upsertFromRemote("a", uid, a + name, null, first, zone) is EventRepository.RemoteUpsertResult.MarkedConflict)
        val changed = events.upsertFromRemote("a", uid, a + name, null, second, zone)
        assertEquals(local.icalendarData, row.icalendarData)
        assertEquals(a + name, row.conflictRemoteHref)
        assertTrue("Second snapshot returned $changed", changed is EventRepository.RemoteUpsertResult.MarkedConflict)
        assertEquals(second, row.conflictRemoteIcs)
    }

    @Test fun etaglessSnapshotDedupMustConsiderSourceHref() = test {
        val local = edit("local-pending")
        fake.beforeProcessing = { request ->
            if (request.method == "PUT") MockResponse().setResponseCode(403) else null
        }
        assertEquals(1, sync().pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue(same(local.icalendarData, row.icalendarData))
        val peer = body("independent-resource-at-c")
        // Round 25 起：出错的行仍绑在它的远端路径 A 上（被拒的 UPDATE 落 ERROR 时已把绑定路径上的正文存为快照）；
        // 这里把已有的无 ETag 快照改记成另一条来源路径（C）。同一正文从行绑定的路径 A 到达时，来源已由 C 变为 A，
        // 必须整组更新而不是按「正文相同」判为重复
        events.markError(eventId, "fixture existing snapshot", remoteIcs = peer, remoteHref = c + name)
        val changed = events.upsertFromRemote("a", uid, a + name, null, peer, zone)
        assertEquals(a + name, row.conflictRemoteHref)
        assertTrue("Second snapshot returned $changed", changed is EventRepository.RemoteUpsertResult.MarkedConflict)
        val duplicate = events.upsertFromRemote("a", uid, a + name, null, peer, zone)
        assertTrue("Unchanged etagless payload reported as $duplicate", duplicate is EventRepository.RemoteUpsertResult.Unchanged)
    }

    @Test fun rejectedUpdateCanSnapshotByGetEvenWhenReportIsUnavailable() = test {
        val source = row
        val local = edit("keep-this-local-edit")
        fake.beforeProcessing = { request ->
            when {
                request.method == "PUT" && request.path == a + name -> MockResponse().setResponseCode(403)
                request.method == "REPORT" && request.path == a -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        fake.clearLog()
        assertEquals(1, sync().pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertEquals(
            "Resource GET was available; GET paths=${fake.requests("GET").map { it.path }}",
            a + name, row.conflictRemoteHref,
        )
        assertTrue(same(source.icalendarData, row.conflictRemoteIcs))
    }

    @Test fun staleMoveRejectionDoesNotApplySnapshotAfterRetargeting() = test {
        move("b")
        val local = edit("keep-local-on-new-target")
        val fork = body("b-independent-fork", exception = true)
        fake.putResource(b, name, fork)
        var changedTarget = false
        fake.beforeProcessing = { request ->
            if (request.method == "GET" && request.path == b + name && !changedTarget) {
                changedTarget = true
                move("c")
            }
            null
        }
        fake.clearLog()
        assertTrue(sync().errors.isEmpty())
        assertTrue(changedTarget)
        assertEquals("c", row.calendarId)
        assertEquals("c", entry?.targetCalendarId)
        assertEquals(c + name, entry?.targetHref)
        assertNull(row.conflictRemoteHref)
        assertNull(row.conflictRemoteIcs)
        assertTrue(same(local.icalendarData, row.icalendarData))
        assertTrue(same(fork, fake.resource(b, name)?.ics))
        assertTrue(fake.requests("PUT").none { it.path == b + name && it.getHeader("If-Match") != null })
    }

    @Test fun triggerRelatedEnumIsCaseInsensitive() {
        val withAlarm = body("alarm").replace("END:VEVENT", listOf(
            "BEGIN:VALARM", "TRIGGER;RELATED=END:-PT15M", "ACTION:DISPLAY", "DESCRIPTION:alarm", "END:VALARM", "END:VEVENT",
        ).joinToString("\r\n"))
        assertTrue(same(withAlarm, withAlarm.replace("RELATED=END", "related=end")))
    }

    @Test fun caseSensitivePropertyValuesKeepSignificantTextWhitespace() {
        val original = body("description").replace("END:VEVENT", "DESCRIPTION:a literal value\r\nEND:VEVENT")
        assertFalse(same(original, original.replace("value\r\n", "value \r\n")))
    }

    @Test fun parameterFingerprintKeepsQuotedValueBoundaries() {
        val original = body("extension").replace("SUMMARY:", "SUMMARY;X-REVIEW=\"one,two\":")
        val different = original.replace("\"one,two\"", "\"one\",\"two\"")
        assertFalse(same(original, different))
    }
}
