package cn.vectory.calwidget.core.sync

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

/**
 * Round 30 回归（独立于外部评审用例）——证据按次留痕：
 * 每一次真实发出的 PUT 各有一条尝试记录（操作世代、字面路径、条件、正文、结果），迟到或被拒的结果只落在自己那一次尝试上；
 * 「已确认」的尝试才是认领新目标、授权清理的唯一依据，结果未知的尝试只用于只读探测与绑定路径上的按值恢复，且只在它所属的操作世代内有效；
 * 步骤 2 的门禁只认步骤 1 固定下来的确认版本，源副本删除之后仍要复核目标仍是这一版。
 */
class Round30ReviewR2Test {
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

        /** 绑定路径上的第一次条件 PUT：服务器保存后回 503（响应丢失），之后一切照常。 */
        fun loseFirstUpdatePut() {
            var lost = false
            fake.beforeProcessing = { request ->
                if (!lost && request.method == "PUT" && request.path == home + name && request.getHeader("If-Match") != null) {
                    lost = true
                    fake.putResource(home, name, request.body.readUtf8())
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

    private fun tagOnly(path: String, tag: String): String = """
        <d:response><d:href>$path</d:href><d:propstat>
        <d:prop><d:getetag>"$tag"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status>
        </d:propstat></d:response>
    """.trimIndent()

    private fun reportXml(body: String, token: String = "review-r2-next"): MockResponse = MockResponse().setResponseCode(207)
        .setBody("""<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">$body<d:sync-token>$token</d:sync-token></d:multistatus>""")

    private fun fullPair(path: String, body: String, tag: String): MockResponse = reportXml("""
        <d:response><d:href>$path</d:href><d:propstat>
        <d:prop><d:getetag>"$tag"</d:getetag><c:calendar-data>$body</c:calendar-data></d:prop>
        <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
    """.trimIndent())

    @Test fun lostDeleteMustNotDeleteSameBodyRecreationOnRestart() = test {
        init()
        move()
        fake.beforeResponse = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(fake.resource(home, name))
        val recreated = fake.putResource(home, name, fake.resource(work, name)!!.ics)
        fake.beforeResponse = null
        fake.clearLog()
        now += 120_000
        sync()
        assertEquals("DELETE count / recreated tag", 0 to recreated.etag,
            fake.requests("DELETE").size to fake.resource(home, name)?.etag)
    }

    @Test fun recheckMustValidateLocalGenerationAfterLastNetworkRead() = test {
        init()
        move()
        var rejected = false
        var newGeneration: Long? = null
        fake.beforeProcessing = { req ->
            when {
                req.method == "DELETE" && req.path == home + name && !rejected -> {
                    rejected = true
                    fake.putResource(home, name, fake.resource(work, name)!!.ics)
                    MockResponse().setResponseCode(412)
                }
                else -> null
            }
        }
        fake.beforeResponse = { req ->
            if (rejected && req.method == "GET" && req.path == work + name && newGeneration == null) {
                val active = checkNotNull(entry)
                outbox.replace(active.copy(generation = active.generation + 1))
                newGeneration = entry!!.generation
            }
            null
        }
        fake.clearLog()
        sync()
        assertNotNull(newGeneration)
        assertEquals("late retry DELETE must preserve replacement and active outbox",
            Triple(1, true, newGeneration),
            Triple(fake.requests("DELETE").size, fake.resource(home, name) != null, entry?.generation))
    }

    @Test fun sameCurrentBodyAfterUnknownPutMustNotSendStaleConditionalWrite() = test {
        init()
        edit("New user draft")
        loseFirstUpdatePut()
        assertEquals(1, sync().pushRetrying)
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000
        sync()
        assertEquals("matching read should settle directly", 0 to SyncStatus.CLEAN,
            conditionalPuts().size to row.syncStatus)
    }

    @Test fun sourcePreflightDifferentUidWithReusedEtagMustStopDeletion() = test {
        init()
        move()
        val independent = ics("Independent source occupant").replace("UID:$uid", "UID:other-event")
        val reusedTag = fake.resource(home, name)!!.etag
        fake.putResource(home, name, independent).etag = reusedTag
        fake.clearLog()
        sync()
        assertEquals("changed slot / old ETag must never authorize source deletion",
            0 to independent, fake.requests("DELETE").size to fake.resource(home, name)?.ics)
    }

    @Test fun sourcePreflight503CannotUseOldTagToBypassRead() = test {
        init()
        move()
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        fake.clearLog()
        sync()
        assertEquals("unconfirmed source preflight must defer deletion",
            0 to true, fake.requests("DELETE").size to (fake.resource(home, name) != null))
    }

    @Test fun reportMemberGet503HoldsBothCursors() = test {
        init()
        val before = calendars.get("home")!!
        val late = "tag-only-retry.ics"
        val added = fake.putResource(home, late, ics("Retry this member"))
        fake.beforeProcessing = { req ->
            when {
                req.method == "REPORT" && req.path == home -> reportXml(tagOnly(home + late, added.etag))
                req.method == "GET" && req.path == home + late -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        val result = sync()
        val after = calendars.get("home")!!
        assertTrue(result.issues.any { it.phase == SyncPhase.PULL })
        assertEquals("token and ctag after unobservable member", before.syncToken to before.ctag, after.syncToken to after.ctag)
    }

    @Test fun reportReadsExactOwnedAliasToKeepIndependentTagOnlyTwins() = test {
        init()
        edit("Pending local edit")
        val first = fake.resource(home, name)!!
        val secondName = "%72" + name.drop(1)
        val second = fake.putResource(home, secondName, ics("Independent member"))
        fake.beforeProcessing = { req ->
            when {
                req.method == "PUT" && req.path == home + name -> MockResponse().setResponseCode(503)
                req.method == "REPORT" && req.path == home ->
                    reportXml(tagOnly(home + name, first.etag) + tagOnly(home + secondName, second.etag))
                else -> null
            }
        }
        fake.clearLog()
        sync(force = true)
        assertEquals("independent spelling must be imported while exact path is owned",
            setOf(home + name, home + secondName), events.listByCalendar("home").map { it.remoteHref }.toSet())
    }

    @Test fun samePathQueryRedirectCannotWitnessMoveTarget() = test {
        init()
        move()
        fake.beforeProcessing = { req ->
            when {
                req.method == "GET" && req.path == work + name ->
                    MockResponse().setResponseCode(302).setHeader("Location", work + name + "?variant=independent")
                req.method == "GET" && req.path == work + name + "?variant=independent" -> {
                    val target = fake.resource(work, name)!!
                    MockResponse().setResponseCode(200).setBody(target.ics).setHeader("ETag", "\""+target.etag+"\"")
                }
                else -> null
            }
        }
        fake.clearLog()
        sync(realClient = true)
        assertTrue(fake.requests("GET").any { it.path == work + name })
        assertEquals(0, fake.requests("DELETE").size)
    }

    @Test fun redirectedPropfindPairCannotSetMemberTag() = test {
        init()
        edit("Update with redirected calendar-data")
        val alias = home + "other.ics"
        fake.omitEtagOnPut = true
        fake.omitEtagOnGet = true
        fake.beforeProcessing = { req ->
            when {
                req.method == "PROPFIND" && req.path == home + name ->
                    MockResponse().setResponseCode(302).setHeader("Location", alias)
                req.method == "PROPFIND" && req.path == alias ->
                    fullPair(alias, fake.resource(home, name)!!.ics, "unrelated-redirected-etag")
                req.method == "REPORT" && req.path == home -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        sync(realClient = true)
        assertNotEquals("unrelated-redirected-etag", row.etag?.trim('"'))
    }

    @Test fun pairedPropfindSupportsBoundUpdateWhenGetHasNoTag() = test {
        init()
        val stored = fake.resource(home, name)!!
        db.transaction { it.exec("UPDATE events SET etag = NULL WHERE id = ?", id) }
        edit("Draft eligible for conditional update")
        fake.omitEtagOnGet = true
        fake.beforeProcessing = { req ->
            if (req.method == "PROPFIND" && req.path == home + name) fullPair(home + name, stored.ics, stored.etag) else null
        }
        fake.clearLog()
        sync()
        assertEquals("one protected update", listOf(stored.etag), conditionalPuts().map { it.getHeader("If-Match")?.trim('"') })
        assertEquals("Draft eligible for conditional update", row.summary)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
    }

    @Test fun member207WithFailureMustNotConfirmCreate() = test {
        init()
        val owner = events.create("home", draftOf(row, editor, zone).copy(summary = "Create still pending"))
        val path = checkNotNull(outbox.get(owner.id)?.targetHref)
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == path)
                reportXml("""<d:response><d:href>$path</d:href><d:status>HTTP/1.1 424 Failed Dependency</d:status></d:response>""")
                    .setHeader("ETag", "\"not-committed\"")
            else null
        }
        sync()
        assertEquals("uncommitted CREATE must keep its action",
            true to true, (events.get(owner.id)?.syncStatus != SyncStatus.CLEAN) to (outbox.get(owner.id) != null))
    }

    @Test fun lateMove409MustNotRemoveNewOperationInSameCalendar() = test {
        init()
        move()
        val first = checkNotNull(entry)
        var replaced: Long? = null
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == work + name && replaced == null) {
                outbox.replace(first.copy(generation = first.generation + 1))
                replaced = entry!!.generation
                MockResponse().setResponseCode(409)
            } else null
        }
        sync()
        assertNotNull(replaced)
        assertEquals("explicit rejection only settles its own generation", replaced, entry?.generation)
    }

    @Test fun acceptedSourceDeleteKeepsCleanupPending() = test {
        init()
        move()
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(202) else null
        }
        val result = sync()
        assertTrue(result.issues.any { it.phase == SyncPhase.PUSH && it.httpStatus == 202 })
        assertEquals(false, entry?.sourceDeleted)
        assertNotNull(fake.resource(home, name))
        assertNotNull(fake.resource(work, name))
    }

    @Test fun targetSnapshotRestoreMustBindObservedTargetAndKeepSource() = test {
        init()
        val original = fake.resource(home, name)!!.ics
        move()
        val replacement = ics("Target changed after first PUT")
        fake.beforeResponse = { req ->
            if (req.method == "PUT" && req.path == work + name) fake.putResource(work, name, replacement)
            null
        }
        sync()
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(work + name, row.conflictRemoteHref)
        assertEquals(replacement, row.conflictRemoteIcs)
        val confirmed = events.restoreRemoteVersion(id, cn.vectory.calwidget.core.storage.RemoteSnapshot.of(row))
        assertEquals(Triple("work", work + name, false),
            Triple(confirmed?.calendarId, confirmed?.remoteHref,
                outbox.listAll().any { it.opKind == OutboxOpKind.DELETE && it.oldRemoteHref == work + name }))
        assertEquals(original, fake.resource(home, name)?.ics)
    }

    @Test fun deleteAfterConfirmedMoveSourceDeletionMustLeaveRecreatedSourceAlone() = test {
        init()
        move()
        var sourceDeleted = false
        fake.beforeResponse = { req ->
            when {
                req.method == "DELETE" && req.path == home + name -> {
                    sourceDeleted = true
                    null
                }
                req.method == "GET" && req.path == work + name && sourceDeleted -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        assertEquals(1, sync().pushRetrying)
        assertEquals(true, entry?.sourceDeleted)
        assertNull(fake.resource(home, name))
        val priorTag = entry!!.oldEtag!!.trim('"')
        val replacement = ics("Independent recreation with reused source tag")
        fake.putResource(home, name, replacement).etag = priorTag
        events.delete(id)
        fake.beforeResponse = null
        fake.clearLog()
        sync()
        assertEquals(0 to replacement,
            fake.requests("DELETE").count { it.path == home + name } to fake.resource(home, name)?.ics)
        assertNull(fake.resource(work, name))
    }

    @Test fun sourceCleanupRejectsTargetReorderedInPlaceUnderSameEtag() = test {
        init()
        move()
        var reordered: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == work + name && reordered == null) {
                val target = fake.resource(work, name)!!
                val lines = target.ics.split("\r\n").toMutableList()
                val summaryIndex = lines.indexOfFirst { it.startsWith("SUMMARY:") }
                val stampIndex = lines.indexOfFirst { it.startsWith("DTSTAMP:") }
                val summary = lines[summaryIndex]
                lines[summaryIndex] = lines[stampIndex]
                lines[stampIndex] = summary
                reordered = lines.joinToString("\r\n")
                assertNotEquals(target.ics, reordered)
                assertTrue(sameBody(target.ics, reordered!!))
                val originalEtag = target.etag
                fake.putResource(work, name, reordered!!).etag = originalEtag
            }
            null
        }
        fake.clearLog()
        sync()
        assertNotNull(reordered)
        assertEquals(0, fake.requests("DELETE").size)
    }

    @Test fun pairedPropfindRejectsDuplicatePropertiesForeignNamespaceAndAbsentStatus() {
        val path = home + name
        val url = "https://example.test$path"
        val correct = "<d:getetag>\"expected\"</d:getetag><c:calendar-data>body</c:calendar-data>"
        val valid = "<d:status>HTTP/1.1 200 OK</d:status>"
        fun document(properties: String, status: String) =
            """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav" xmlns:x="urn:other">
              <d:response><d:href>$path</d:href><d:propstat><d:prop>$properties</d:prop>$status</d:propstat></d:response>
            </d:multistatus>"""
        val malformed = listOf(
            document(correct + "<d:getetag>\"conflict\"</d:getetag>", valid),
            document(correct.replace("d:getetag", "x:getetag"), valid),
            document(correct, ""),
        )
        assertEquals("\"expected\"" to "body", SyncDavReader.readEtagWithBody(document(correct, valid), url))
        assertEquals(listOf(null, null, null), malformed.map { SyncDavReader.readEtagWithBody(it, url) })
    }

    @Test fun laterPropfindDifferentBodyMustStayVisibleAsUpdateConflict() = test {
        init()
        edit("Local update before peer edit")
        fake.omitEtagOnPut = true
        fake.omitEtagOnGet = true
        val peer = ics("Unique peer change observed by paired PROPFIND")
        fake.beforeProcessing = { req ->
            when {
                req.method == "PROPFIND" && req.path == home + name -> {
                    val result = fake.putResource(home, name, peer)
                    fullPair(home + name, result.ics, result.etag)
                }
                req.method == "REPORT" && req.path == home -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        sync()
        assertEquals(SyncStatus.CONFLICT to peer.trim(), row.syncStatus to row.conflictRemoteIcs?.trim())
    }

    @Test fun actualV5UpgradeKeepsOldTagUnpairedAndPreservesPendingBody() = test {
        init()
        val legacyPath = temp.newFile("old-v5.db").absolutePath
        JdbcSqlDatabase(legacyPath).use { legacy ->
            cn.vectory.calwidget.core.storage.Schema.MIGRATIONS.filter { it.to <= 5 }.forEach { migration ->
                legacy.transaction { tx ->
                    migration.apply(tx)
                    tx.exec("PRAGMA user_version = ${migration.to}")
                }
            }
            val homeCal = calendars.get("home")!!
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
            val text = ics("Legacy pending local draft")
            val snapshot = ics("Legacy snapshot")
            legacy.transaction { tx ->
                tx.exec("""INSERT INTO events (id,calendar_id,uid,remote_href,etag,icalendar_data,summary,start_epoch_ms,end_epoch_ms,sync_status,conflict_remote_ics,created_at_ms,updated_at_ms)
                    VALUES ('legacy','home',?,?, 'legacy-opaque',?,'Legacy pending local draft',0,0,'MODIFIED_LOCAL',?,1,1)""",
                    uid, home + name, text, snapshot)
                tx.exec("INSERT INTO sync_outbox(event_id,op_kind,target_calendar_id,target_href,next_attempt_at_ms,created_at_ms) VALUES ('legacy','UPDATE','home',?,0,1)", home + name)
            }
            SchemaMigrator.migrate(legacy)
            SchemaMigrator.migrate(legacy)
            val legacyCalendars = CalendarRepository(legacy) { now }
            val legacyOutbox = OutboxRepository(legacy) { now }
            val legacyEvents = EventRepository(legacy, editor, zone, { now }, { "new-id" }, legacyOutbox)
            assertEquals(cn.vectory.calwidget.core.storage.Schema.VERSION, legacy.userVersion())
            assertEquals(text to snapshot, legacyEvents.get("legacy")?.icalendarData to legacyEvents.get("legacy")?.conflictRemoteIcs)
            assertEquals(home + name, legacyOutbox.get("legacy")?.targetHref)
            assertFalse(legacyEvents.isPairedTag("legacy", home + name, "legacy-opaque"))
        }
    }

    @Test fun boundUpdateMatchThenRecreationMustNotOverwritePeerWithStaleTag() = test {
        init()
        val old = fake.resource(home, name)!!.etag
        edit("Submitted before timeout")
        loseFirstUpdatePut()
        assertEquals(1, sync().pushRetrying)
        fake.beforeProcessing = null
        var replaced = false
        val peer = ics("New independent peer version")
        fake.beforeResponse = { req ->
            if (!replaced && req.method == "GET" && req.path == home + name) {
                replaced = true
                fake.putResource(home, name, peer).etag = old
            }
            null
        }
        now += 120_000
        fake.clearLog()
        sync()
        assertTrue(replaced)
        assertEquals(0 to peer, conditionalPuts().size to fake.resource(home, name)?.ics)
    }

    @Test fun createRetryCannotClaimSameBodyReplacementAfterTaglessSuccessAndLaterPair() = test {
        init()
        val owner = events.create("home", draftOf(row, editor, zone).copy(summary = "Initial CREATE draft"))
        val path = checkNotNull(outbox.get(owner.id)?.targetHref)
        val file = path.substringAfterLast('/')
        fake.omitEtagOnPut = true
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == path) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        val first = fake.resource(home, file)!!
        val submitted = outbox.putAttemptLog(owner.id, path).single()
        assertEquals(PutResult.CONFIRMED, submitted.result)
        outbox.bindConfirmedEtag(owner.id, submitted, first.etag)
        val replacement = fake.putResource(home, file, first.ics)
        assertNotEquals(first.etag, replacement.etag)
        now += 120_000
        val waiting = checkNotNull(events.get(owner.id))
        events.update(owner.id, draftOf(waiting, editor, zone).copy(summary = "New user CREATE draft"))
        fake.beforeProcessing = null
        fake.omitEtagOnPut = false
        fake.clearLog()
        sync()
        assertEquals(Triple(0, replacement.etag, replacement.ics),
            Triple(conditionalPuts().size, fake.resource(home, file)?.etag, fake.resource(home, file)?.ics))
    }

    @Test fun movedAwayGenerationCannotLendConfirmationToCurrentSamePathMove() = test {
        init()
        move()
        val first = checkNotNull(entry)
        val path = work + name
        val attempt = checkNotNull(outbox.beginPut(first, row, path, PutCondition.IF_NONE_MATCH_ANY))
        val oldRemote = fake.putResource(work, name, row.icalendarData)
        outbox.confirmPutSubmission(id, attempt, oldRemote.etag)
        outbox.replace(first.copy(generation = first.generation + 1))
        edit("New generation draft")
        fake.clearLog()
        sync()
        assertEquals(Triple(0, 0, oldRemote.ics),
            Triple(conditionalPuts().size, fake.requests("DELETE").size, fake.resource(work, name)?.ics))
    }

    @Test fun migratedV5SpeculativeTombstoneCannotDeleteIndependentSameBody() = test {
        init()
        val body = ics("Previously attempted CREATE")
        val target = "legacy-probe.ics"
        val path = home + target
        val independent = fake.putResource(home, target, body)
        JdbcSqlDatabase(temp.newFile("old-v5-tombstone.db").absolutePath).use { legacy ->
            cn.vectory.calwidget.core.storage.Schema.MIGRATIONS.filter { it.to <= 5 }.forEach { migration ->
                legacy.transaction { tx ->
                    migration.apply(tx)
                    tx.exec("PRAGMA user_version = ${migration.to}")
                }
            }
            val homeCal = calendars.get("home")!!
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
                tx.exec("""INSERT INTO events (id,calendar_id,uid,icalendar_data,summary,start_epoch_ms,end_epoch_ms,sync_status,deleted_at_ms,created_at_ms,updated_at_ms)
                    VALUES ('legacy-tomb','home',?,?,'Legacy probe',0,0,'DELETED_LOCAL',1,1,1)""", uid, body)
                tx.exec("""INSERT INTO sync_outbox(event_id,op_kind,target_calendar_id,old_remote_href,next_attempt_at_ms,created_at_ms)
                    VALUES ('legacy-tomb','DELETE','home',?,0,1)""", path)
                tx.exec("INSERT INTO sync_put_submissions (event_id,href,icalendar_data,event_version,rejected) VALUES ('legacy-tomb',?,?,1,0)", path, body)
            }
            SchemaMigrator.migrate(legacy)
            val legacyCalendars = CalendarRepository(legacy) { now }
            val legacyOutbox = OutboxRepository(legacy) { now }
            val legacyEvents = EventRepository(legacy, editor, zone, { now }, { "new-legacy-id" }, legacyOutbox)
            fake.clearLog()
            DefaultSyncEngine(SimpleHttpClient(fake.baseUrl), legacyCalendars, legacyEvents, legacyOutbox, editor, { now }, zoneProvider = { zone })
                .sync(CalDavCredentials(fake.baseUrl, "mar", "secret"))
            assertEquals(0 to independent.etag,
                fake.requests("DELETE").count { it.path == path } to fake.resource(home, target)?.etag)
        }
    }
}
