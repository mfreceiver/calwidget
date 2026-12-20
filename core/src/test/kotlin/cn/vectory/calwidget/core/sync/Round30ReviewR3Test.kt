package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.JdbcSqlDatabase
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.PutCondition
import cn.vectory.calwidget.core.storage.PutResult
import cn.vectory.calwidget.core.storage.SchemaMigrator
import cn.vectory.calwidget.core.storage.draftOf
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Round30ReviewR3Test {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round30-regression"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 30//ZH", "BEGIN:VEVENT",
        "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z", "DTEND:20261102T100000Z", "SUMMARY:$title",
        "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    private fun sameBody(a: String, b: String) = editor.sameContent(a, b, uid, zone)

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile("round30.db").absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "round30-${++ids}" }, outbox)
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
            val initialReport = sync()
            assertTrue(initialReport.errors.toString(), initialReport.errors.isEmpty())
            id = events.listByCalendar("home").single { it.uid == uid }.id
        }

        suspend fun sync(force: Boolean = false, realClient: Boolean = false): SyncReport = DefaultSyncEngine(
            if (realClient) cn.vectory.calwidget.core.caldav.OkHttpCalDavClient(fake.baseUrl, "mar", "secret") else SimpleHttpClient(fake.baseUrl),
            calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "mar", "secret"), forceFullPull = force)

        fun move() {
            now += 1000
            events.move(id, "work")
        }

        fun edit(title: String) {
            now += 1000
            events.update(id, draftOf(row, editor, zone).copy(summary = title))
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }


    @Test fun unknownDeleteCannotDeleteRecreatedSourceWithReusedTag() = test {
        init()
        val original = fake.resource(home, name)!!
        move()
        fake.beforeResponse = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(fake.resource(home, name))
        assertNotNull(entry?.sourceDeleteEtag)
        fake.putResource(home, name, original.ics).etag = original.etag
        fake.beforeResponse = null
        fake.clearLog()
        now += 120_000
        sync()
        // 契约（终审补充裁决，修复轮 3 收尾）：客户端可观测的状态是「结果未知的 DELETE + 同一强标签 + 同一完整表示」，
        // 与 503 / 202 只是瞬时未处理、服务器尚未生效不可区分，按续删收敛；强标签已换、同标签异正文的负例见 Round30Fix3Test
        val deletes = fake.requests("DELETE")
        assertEquals(1, deletes.size)
        assertEquals(EtagNormalizer.normalize(original.etag), EtagNormalizer.normalize(deletes.single().getHeader("If-Match")))
        assertNull(fake.resource(home, name))
        assertNotNull(fake.resource(work, name))
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertNull(entry)
    }

    @Test fun alreadyAbsentSourceStaysSettledAcrossFailedPostflight() = test {
        init()
        val original = fake.resource(home, name)!!
        move()
        fake.deleteResource(home, name)
        var targetReads = 0
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == work + name && ++targetReads == 2) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertEquals(2, targetReads)
        val recorded = entry?.sourceDeleted
        fake.putResource(home, name, original.ics).etag = original.etag
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000
        sync()
        assertEquals(Triple(true, 0, original.ics), Triple(recorded, fake.requests("DELETE").size, fake.resource(home, name)?.ics))
    }

    @Test fun changedSourceIsNotSentAnAlreadyKnownStaleCondition() = test {
        init()
        move()
        val peer = ics("Source changed before preflight")
        val peerTag = fake.putResource(home, name, peer).etag
        fake.clearLog()
        sync()
        assertEquals(Triple(0, peer, peerTag),
            Triple(fake.requests("DELETE").size, fake.resource(home, name)?.ics, row.conflictRemoteEtag))
    }

    @Test fun sourceWithoutOldTagRequiresFullRepresentation() = test {
        init()
        move()
        outbox.replace(checkNotNull(entry).copy(oldEtag = null))
        val original = fake.resource(home, name)!!.ics
        val changed = original.replace("DTEND:20261102T100000Z\r\nSUMMARY:Initial", "SUMMARY:Initial\r\nDTEND:20261102T100000Z")
        assertNotEquals(original, changed)
        assertTrue(sameBody(original, changed))
        fake.putResource(home, name, changed)
        fake.clearLog()
        sync()
        assertEquals(0 to changed, fake.requests("DELETE").size to fake.resource(home, name)?.ics)
    }

    @Test fun secondPreconditionFailureNeverSendsAThirdDelete() = test {
        init()
        move()
        var forced = 0
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name && ++forced <= 3) MockResponse().setResponseCode(412) else null
        }
        sync()
        assertEquals(2 to ics("Initial"), fake.requests("DELETE").size to fake.resource(home, name)?.ics)
    }

    @Test fun changedTargetDuring412RecheckIsSavedWithTargetProvenance() = test {
        init()
        move()
        val peer = ics("Target changed at first DELETE")
        var targetTag: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name && targetTag == null) {
                targetTag = fake.putResource(work, name, peer).etag
                MockResponse().setResponseCode(412)
            } else null
        }
        sync()
        assertEquals(1, fake.requests("DELETE").size)
        assertNotNull(fake.resource(home, name))
        assertEquals(Triple(work + name, peer, targetTag), Triple(row.conflictRemoteHref, row.conflictRemoteIcs, row.conflictRemoteEtag))
    }

    @Test fun latePostflightSuccessCannotSettleReplacementGeneration() = test {
        init()
        move()
        var replacement: Long? = null
        fake.beforeResponse = { req ->
            if (req.method == "GET" && req.path == work + name && fake.requests("DELETE").isNotEmpty() && replacement == null) {
                val old = checkNotNull(entry)
                outbox.replace(old.copy(generation = old.generation + 1))
                replacement = checkNotNull(entry).generation
            }
            null
        }
        sync()
        assertNotNull(replacement)
        assertEquals(replacement, entry?.generation)
    }

    @Test fun lateTargetConflictCannotFreezeReplacementGeneration() = test {
        init()
        move()
        var replacement: Long? = null
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == work + name && replacement == null) {
                val old = checkNotNull(entry)
                outbox.replace(old.copy(generation = old.generation + 1))
                replacement = checkNotNull(entry).generation
                fake.putResource(work, name, ics("Old generation target divergence"))
            }
            null
        }
        sync()
        assertNotNull(replacement)
        assertEquals(Triple(replacement, SyncStatus.MODIFIED_LOCAL, null),
            Triple(entry?.generation, row.syncStatus, row.conflictRemoteHref))
    }

    @Test fun ordinaryDeleteWithFailed207MustKeepTombstone() = test {
        init()
        events.delete(id)
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(207)
                .setBody("""<d:multistatus xmlns:d="DAV:"><d:response><d:href>${home + name}</d:href><d:status>HTTP/1.1 423 Locked</d:status></d:response></d:multistatus>""")
            else null
        }
        val report = sync()
        assertNotNull(fake.resource(home, name))
        assertEquals(0, report.pushed)
    }

    @Test fun ordinaryDeleteWith206MustKeepTombstone() = test {
        init()
        events.delete(id)
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(206) else null
        }
        val report = sync()
        assertNotNull(fake.resource(home, name))
        assertEquals(Triple(0, 1, OutboxOpKind.DELETE), Triple(report.pushed, report.pushRetrying, entry?.opKind))
    }

    @Test fun ordinaryDeleteWith202BacksOff() = test {
        init()
        events.delete(id)
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(202) else null
        }
        val report = sync()
        assertEquals(1, report.pushRetrying)
        assertTrue(checkNotNull(checkNotNull(entry).nextAttemptAtMs) > now)
        assertTrue(report.issues.any { it.kind == SyncIssueKind.ACCEPTED_PENDING })
        fake.clearLog()
        sync()
        assertTrue(fake.requests("DELETE").isEmpty())
    }

    @Test fun memberReadsCannotEquateEncodedReservedQueryValues() = test {
        init()
        val exact = fake.baseUrl.trimEnd('/') + home + name
        val original = cn.vectory.calwidget.core.caldav.DavResponse(200, emptyMap(), "", "$exact?view=a/b")
        val equivalent = cn.vectory.calwidget.core.caldav.DavResponse(200, emptyMap(), "", "$exact?view=a%2Fb")
        assertFalse(original.landedOn("$exact?view=a%2Fb"))
        assertTrue(equivalent.landedOn("$exact?view=a%2Fb"))
    }

    @Test fun sourceVersionIncludesTrailingWhitespaceInTextValue() = test {
        init()
        val source = checkNotNull(fake.resource(home, name))
        val changed = source.ics.replace("SUMMARY:Initial\r\n", "SUMMARY:Initial \r\n")
        assertNotEquals(source.ics, changed)
        move()
        fake.putResource(home, name, changed).etag = source.etag
        fake.clearLog()
        sync()
        assertEquals(0 to changed, fake.requests("DELETE").size to fake.resource(home, name)?.ics)
    }

    @Test fun unknownSourceDeleteRemainsUnresolvedAfterMoveBecomesDelete() = test {
        init()
        val initial = fake.resource(home, name)!!
        move()
        fake.beforeResponse = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(fake.resource(home, name))
        val pendingTag = checkNotNull(entry?.sourceDeleteEtag)
        events.delete(id)
        assertEquals(pendingTag, entry?.sourceDeleteEtag)
        fake.putResource(home, name, initial.ics).etag = initial.etag
        fake.beforeResponse = null
        fake.clearLog()
        now += 120_000
        sync()
        // 契约与 MOVE 步骤 2 同一口径（终审补充裁决）：合并分支读到同强标签、同完整表示的源，沿用原强标签续发一次条件 DELETE，
        // 源与目标都清掉；同标签异正文的负例见 Round30Fix3Test
        val sourceDeletes = fake.requests("DELETE").filter { it.path == home + name }
        assertEquals(1, sourceDeletes.size)
        assertEquals(EtagNormalizer.normalize(initial.etag), EtagNormalizer.normalize(sourceDeletes.single().getHeader("If-Match")))
        assertNull(fake.resource(home, name))
        assertNull(fake.resource(work, name))
        assertTrue(outbox.listAll().isEmpty())
    }

    @Test fun newlyTaggedSnapshotNeedsConfirmationBeforeEvictingOccupant() = test {
        init()
        val occupant = row
        val preview = ics("Snapshot without tag")
        val owner = events.create("home", draftOf(occupant, editor, zone))
        db.transaction { tx ->
            tx.exec("UPDATE events SET uid = ?, icalendar_data = ? WHERE id = ?", uid, preview, owner.id)
            tx.exec("UPDATE sync_outbox SET op_kind = 'DELETE', target_href = ?, old_remote_href = ? WHERE event_id = ?",
                home + name, home + name, owner.id)
        }
        events.markError(owner.id, "等待核对", preview, null, replaceSnapshot = true, remoteHref = home + name)
        val blocked = events.snapshotsBlockedByCleanOccupant().single { it.row.id == owner.id }
        assertEquals(occupant.id, blocked.occupant.id)
        assertTrue(events.resolveBlockedSnapshot(blocked, preview, "observed"))
        assertEquals("observed" to occupant.icalendarData,
            events.get(owner.id)?.conflictRemoteEtag to events.get(occupant.id)?.icalendarData)
    }

    @Test fun actualEarlierV6DatabaseOpensTwiceAndKeepsExistingAttemptAndBody() {
        val path = temp.newFile("actual-earlier-v6.db").absolutePath
        val body = ics("Earlier v6 event")
        JdbcSqlDatabase(path).use { old ->
            cn.vectory.calwidget.core.storage.Round30EarlierSchemaMigrator.migrate(old)
            assertEquals(6, old.userVersion())
            old.transaction { tx ->
                tx.exec(
                    """INSERT INTO accounts (id, server_url, username, display_name, principal_url, home_set_url, created_at_ms, updated_at_ms)
                       VALUES (?, 'http://localhost', 'local', '', NULL, NULL, 1, 1)""",
                    Account.SINGLE_ACCOUNT_ID,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, remote_color, local_color, is_visible, is_local_readonly,
                            remote_readonly, supports_sync_token, ctag, sync_token, sort_order, updated_at_ms)
                       VALUES ('home', ?, ?, 'home', NULL, NULL, 1, 0, 0, 1, NULL, NULL, 0, 1)""",
                    Account.SINGLE_ACCOUNT_ID, home,
                )
            }
            old.transaction { tx ->
                tx.exec("INSERT INTO events (id,calendar_id,uid,remote_href,icalendar_data,start_epoch_ms,end_epoch_ms,created_at_ms,updated_at_ms) VALUES ('event','home',?,?,?,0,0,1,1)", uid, home + name, body)
                tx.exec("INSERT INTO sync_outbox (event_id,op_kind,target_calendar_id,old_remote_href,created_at_ms) VALUES ('event','MOVE','home',?,1)", home + name)
                tx.exec("INSERT INTO sync_put_attempts (event_id,generation,op_kind,calendar_id,href,icalendar_data,event_version,cond_kind,result,created_at_ms) VALUES ('event',0,'MOVE','home',?,?,1,'IF_NONE_MATCH_ANY','CONFIRMED',1)", home + name, body)
                tx.exec("INSERT INTO sync_tag_pairs (event_id,href,etag,icalendar_data,observed_at_ms) VALUES ('event',?,'old-tag',?,1)", home + name, body)
            }
        }
        repeat(2) {
            JdbcSqlDatabase(path).use { reopened ->
                SchemaMigrator.ensureCurrentOnOpen(reopened)
                assertEquals(6, reopened.userVersion())
                val outbox = OutboxRepository(reopened)
                val events = EventRepository(reopened, editor)
                assertEquals(body, events.get("event")?.icalendarData)
                assertFalse(events.isPairedTag("event", home + name, "old-tag", body))
                assertEquals("home", outbox.putAttemptsAt("event", home + name).single().calendarId)
                assertNull(outbox.get("event")?.sourceDeleteEtag)
                assertEquals(listOf("sync_move_cohorts"), reopened.transaction { tx ->
                    tx.query("SELECT name FROM sqlite_master WHERE name = 'sync_move_cohorts'") { it.string(0) }
                })
            }
        }
    }

    @Test fun tagOnlyOwnedEntryDoesNotEstablishIndependentReportMembers() = test {
        init()
        edit("Pending edit")
        val oldTag = fake.resource(home, name)!!.etag
        fake.deleteResource(home, name)
        val alias = "%72" + name.drop(1)
        val aliasBody = ics("Only live alias")
        val aliasTag = fake.putResource(home, alias, aliasBody).etag
        fake.beforeProcessing = { req ->
            when {
                req.method == "PUT" && req.path == home + name -> MockResponse().setResponseCode(503)
                req.method == "REPORT" && req.path == home -> MockResponse().setResponseCode(207).setBody("""
                    <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                      <d:response><d:href>${home + name}</d:href>
                        <d:propstat><d:prop><d:getetag>"$oldTag"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                      </d:response>
                      <d:response><d:href>${home + alias}</d:href>
                        <d:propstat><d:prop><d:getetag>"$aliasTag"</d:getetag><c:calendar-data>$aliasBody</c:calendar-data></d:prop>
                        <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                      </d:response>
                      <d:sync-token>independent-entries</d:sync-token>
                    </d:multistatus>
                """.trimIndent())
                else -> null
            }
        }
        fake.clearLog()
        sync(force = true)
        assertEquals(true to false,
            fake.requests("GET").any { it.path == home + name } to (home + name in events.sharedPathKeys("home")))
    }

    @Test fun settledMasterStillGuardsRemainingExceptionSource() = test {
        init(ics("Master").replace("SUMMARY:Master", "RRULE:FREQ=DAILY;COUNT=4\r\nSUMMARY:Master"))
        val exceptionName = "detached.ics"
        val exceptionBody = ics("Detached").replace("SUMMARY:Detached", "RECURRENCE-ID:20261102T090000Z\r\nSUMMARY:Detached")
        fake.putResource(home, exceptionName, exceptionBody)
        sync(force = true)
        val exception = events.listByCalendar("home").single { it.recurrenceId != null }
        move()
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == home + exceptionName) MockResponse().setResponseCode(503) else null
        }
        sync()
        assertNull(entry)
        assertNull(fake.resource(home, name))
        assertTrue(outbox.get(exception.id)?.isMoveCleanupOnly == true)
        assertEquals(exceptionBody, fake.resource(home, exceptionName)?.ics)
        val masterTargetName = checkNotNull(row.remoteHref).substringAfterLast('/')
        val oldTarget = checkNotNull(fake.resource(work, masterTargetName))
        val replacement = oldTarget.ics.replace("SUMMARY:Master", "SUMMARY:Master changed after settlement")
        assertNotEquals(oldTarget.ics, replacement)
        fake.putResource(work, masterTargetName, replacement)
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000
        sync()
        assertEquals(0 to exceptionBody,
            fake.requests("DELETE").count { it.path == home + exceptionName } to fake.resource(home, exceptionName)?.ics)
        assertEquals(SyncStatus.ERROR, events.get(exception.id)?.syncStatus)
        assertEquals(replacement, fake.resource(work, masterTargetName)?.ics)
    }

    @Test fun sameMemberMaySupplyTagAndCalendarDataInSeparatePropstats() {
        val url = "http://localhost/dav/home/member.ics"
        val xml = """
            <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
              <d:response><d:href>member.ics</d:href>
                <d:propstat><d:prop><d:getetag>"pair"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                <d:propstat><d:prop><c:calendar-data>calendar body</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        assertEquals("\"pair\"" to "calendar body", SyncDavReader.readEtagWithBody(xml, url))
    }

    @Test fun duplicateMemberResponseCannotSupplyPairedProperties() {
        val url = "http://localhost/dav/home/member.ics"
        val xml = """
            <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
              <d:response><d:href>member.ics</d:href>
                <d:propstat><d:prop><d:getetag>"pair"</d:getetag><c:calendar-data>calendar body</c:calendar-data></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
              <d:response><d:href>/dav/home/member.ics</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>
            </d:multistatus>
        """.trimIndent()
        assertNull(SyncDavReader.readEtagWithBody(xml, url))
    }

    @Test fun upgradedV5ProbeShowsIndependentMemberAlongsideOrdinaryDelete() = test {
        init()
        val probePath = home + "legacy-probe.ics"
        val normalPath = home + "legacy-bound.ics"
        val probeBody = ics("Independent calendar copy").replace("UID:$uid", "UID:v5-probe")
        val normalBody = ics("Previously bound copy").replace("UID:$uid", "UID:v5-bound")
        val probeResource = fake.putResource(home, "legacy-probe.ics", probeBody)
        val normalResource = fake.putResource(home, "legacy-bound.ics", normalBody)
        JdbcSqlDatabase(temp.newFile("historical-v5.db").absolutePath).use { legacy ->
            cn.vectory.calwidget.core.storage.Schema.MIGRATIONS.filter { it.to <= 5 }.forEach { migration ->
                legacy.transaction { tx ->
                    migration.apply(tx)
                    tx.exec("PRAGMA user_version = ${migration.to}")
                }
            }
            val homeCal = checkNotNull(calendars.get("home"))
            legacy.transaction { tx ->
                tx.exec(
                    """INSERT INTO accounts (id, server_url, username, display_name, principal_url, home_set_url, created_at_ms, updated_at_ms)
                       VALUES (?, ?, 'mar', 'mar', NULL, NULL, ?, ?)""",
                    Account.SINGLE_ACCOUNT_ID, fake.baseUrl, now, now,
                )
                tx.exec(
                    """INSERT INTO calendars (id, account_id, remote_url, display_name, remote_color, local_color, is_visible, is_local_readonly,
                            remote_readonly, supports_sync_token, ctag, sync_token, sort_order, updated_at_ms)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    homeCal.id, homeCal.accountId, homeCal.remoteUrl, homeCal.displayName, homeCal.remoteColor, homeCal.localColor,
                    homeCal.isVisible, homeCal.isLocalReadonly, homeCal.remoteReadonly, homeCal.supportsSyncToken, homeCal.ctag, homeCal.syncToken,
                    homeCal.sortOrder, homeCal.updatedAtMs,
                )
            }
            legacy.transaction { tx ->
                val insertEvent = "INSERT INTO events (id,calendar_id,uid,remote_href,etag,icalendar_data,summary,start_epoch_ms,end_epoch_ms,sync_status,deleted_at_ms,created_at_ms,updated_at_ms) VALUES (?, 'home', ?, ?, ?, ?, '旧库', 0, 0, 'DELETED_LOCAL', 1, 1, 1)"
                tx.exec(insertEvent, "probe", "v5-probe", null, null, probeBody)
                tx.exec(insertEvent, "normal", "v5-bound", normalPath, normalResource.etag, normalBody)
                val insertDelete = "INSERT INTO sync_outbox(event_id,op_kind,target_calendar_id,old_remote_href,next_attempt_at_ms,created_at_ms) VALUES (?, 'DELETE', 'home', ?, 0, 1)"
                tx.exec(insertDelete, "probe", probePath)
                tx.exec(insertDelete, "normal", normalPath)
                tx.exec("INSERT INTO sync_put_submissions (event_id,href,icalendar_data,event_version,rejected) VALUES ('probe',?,?,1,0)", probePath, probeBody)
            }
            SchemaMigrator.migrate(legacy)
            val legacyCalendars = CalendarRepository(legacy) { now }
            val legacyOutbox = OutboxRepository(legacy) { now }
            var nextId = 0
            val legacyEvents = EventRepository(legacy, editor, zone, { now }, { "fresh-${++nextId}" }, legacyOutbox)
            fake.clearLog()
            DefaultSyncEngine(
                SimpleHttpClient(fake.baseUrl), legacyCalendars, legacyEvents, legacyOutbox, editor, { now }, zoneProvider = { zone },
            ).sync(CalDavCredentials(fake.baseUrl, "mar", "secret"), forceFullPull = true)
            assertNull(legacyOutbox.get("normal"))
            assertNull(fake.resource(home, "legacy-bound.ics"))
            assertEquals(0, fake.requests("DELETE").count { it.path == probePath })
            assertEquals(probeResource.etag, fake.resource(home, "legacy-probe.ics")?.etag)
            val exposed = legacyEvents.listByCalendar("home").singleOrNull { it.remoteHref == probePath && it.deletedAtMs == null }
            assertNotNull("只读探测中的远端日程应可见", exposed)
        }
    }
}
