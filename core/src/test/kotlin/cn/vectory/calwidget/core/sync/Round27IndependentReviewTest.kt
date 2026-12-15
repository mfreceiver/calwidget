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
 * Round 27 回归（独立于外部评审用例）：路径身份按等价写法归一（换拼写的拉取不插行、不误判冲突、不重导入在途清理的源副本；
 * 同一响应里服务器用多种写法报回的多份资源仍各自成行）、删除迁出源副本只认目标路径上已获确认的正文、
 * `DTEND` / `DURATION` 同义改写、弱 ETag 原样落库。
 */
class Round27IndependentReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round27-regression"
    private val name = "$uid.ics"
    private val alias = home + "%72ound27-regression.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String, end: String = "DTEND:20261102T100000Z"): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 27//ZH", "BEGIN:VEVENT",
        "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z", end, "SUMMARY:$title",
        "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    private fun item(href: String, etag: String, body: String) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:getetag>\"$etag\"</d:getetag>" +
            "<c:calendar-data>$body</c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun gone(href: String) = "<d:response><d:href>$href</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>"

    private fun report(vararg responses: String): MockResponse = MockResponse().setResponseCode(207)
        .setHeader("Content-Type", "application/xml")
        .setBody(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\" " +
                "xmlns:c=\"urn:ietf:params:xml:ns:caldav\">${responses.joinToString("")}" +
                "<d:response><d:href>$home</d:href><d:propstat><d:prop><d:sync-token>999</d:sync-token>" +
                "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>",
        )

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile("round27.db").absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "round27-${++ids}" }, outbox)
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
            assertTrue(sync().errors.isEmpty())
            id = events.listByCalendar("home").single().id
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

        /** home 日历的全量 `REPORT` 一律回给定的多状态响应（服务器换了一种路径拼写）。 */
        fun reportHome(vararg responses: String) {
            fake.beforeProcessing = { request ->
                if (request.method == "REPORT" && request.path == home) report(*responses) else null
            }
        }

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }

    @Test fun resourceReportedUnderEquivalentSpellingUpdatesTheBoundRow() = test {
        init()
        val updated = fake.putResource(home, name, ics("Changed remotely"))
        reportHome(item(alias, updated.etag, updated.ics))
        sync(force = true)
        assertEquals(listOf(id), events.listByCalendar("home").map { it.id })
        assertEquals("Changed remotely", row.summary)
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(updated.etag, row.etag)
        assertNull(entry)
    }

    @Test fun resourceReportedGoneUnderEquivalentSpellingRemovesTheCleanRow() = test {
        init()
        reportHome(gone(alias))
        sync(force = true)
        assertTrue(events.listByCalendar("home").isEmpty())
    }

    @Test fun getByHrefAcceptsEquivalentSpellingOnlyWithinTheBoundCalendar() = test {
        init()
        assertEquals(id, events.getByHref("home", home + name)?.id)
        assertEquals(id, events.getByHref("home", alias)?.id)
        assertNull(events.getByHref("work", alias))
    }

    @Test fun sameResourceUnderAnotherSpellingIsNotAConflictForAnUnchangedLocalEdit() = test {
        init()
        edit("Keep mine")
        val remote = fake.resource(home, name)!!
        val result = events.upsertFromRemote("home", uid, alias, remote.etag, remote.ics, zone)
        assertEquals(id, result.event.id)
        assertEquals(SyncStatus.MODIFIED_LOCAL, row.syncStatus)
        assertEquals("Keep mine", row.summary)
        assertEquals(OutboxOpKind.UPDATE, entry!!.opKind)
        assertEquals(1, events.listByCalendar("home").size)
    }

    @Test fun backupReSavedWithTheConfirmedTargetBodyIsCleanedByConditionalDelete() = test {
        init()
        move()
        val confirmed = row.icalendarData
        var swapped = false
        fake.beforeProcessing = { request ->
            if (request.method == "DELETE" && request.path == home + name && !swapped) {
                // 他端把备份副本原样重新保存一遍：正文与已获确认的目标副本相同，ETag 变了
                fake.putResource(home, name, confirmed)
                swapped = true
            }
            null
        }
        val report = sync()
        fake.beforeProcessing = null
        assertTrue(swapped)
        assertTrue(report.errors.toString(), report.errors.isEmpty())
        assertNull(fake.resource(home, name))
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(work + name, row.remoteHref)
        assertNull(entry)
    }

    @Test fun resourcesReportedUnderEquivalentSpellingsInOneResponseStaySeparate() = test {
        init()
        val first = fake.putResource(home, name, ics("First"))
        val second = fake.putResource(home, "%72ound27-regression.ics", ics("Second"))
        reportHome(item(home + name, first.etag, first.ics), item(alias, second.etag, second.ics))
        val both = sync(force = true)
        assertTrue(both.errors.toString(), both.errors.isEmpty())
        val rows = events.listByCalendar("home")
        assertEquals(setOf(home + name, alias), rows.map { it.remoteHref }.toSet())
        assertEquals(setOf("First", "Second"), rows.map { it.summary }.toSet())
        assertEquals("First", row.summary)

        // 之后其中一份变了、两份仍都在：变化落在它自己那行上，另一份原样不动
        val third = fake.putResource(home, "%72ound27-regression.ics", ics("Third"))
        reportHome(item(home + name, first.etag, first.ics), item(alias, third.etag, third.ics))
        val incremental = sync(force = true)
        assertTrue(incremental.errors.toString(), incremental.errors.isEmpty())
        assertEquals(setOf("First", "Third"), events.listByCalendar("home").map { it.summary }.toSet())
        assertEquals(setOf(home + name, alias), events.listByCalendar("home").map { it.remoteHref }.toSet())

        // Round 28：服务器已证明区分这两种写法 ⇒ 全量报告里没出现的字面拼写就是已经不在了，按字面删除，不再按等价路径合并保留
        reportHome(item(alias, third.etag, third.ics))
        val full = sync(force = true)
        assertTrue(full.errors.toString(), full.errors.isEmpty())
        assertEquals(listOf("Third"), events.listByCalendar("home").map { it.summary })
        assertEquals(listOf(alias), events.listByCalendar("home").map { it.remoteHref })
    }

    @Test fun durationAndEndOfTheSameUtcEventAreOneContent() {
        val byEnd = ics("Lunch")
        assertTrue(editor.sameContent(byEnd, ics("Lunch", end = "DURATION:PT1H"), uid, zone))
        assertFalse(editor.sameContent(byEnd, ics("Lunch", end = "DURATION:PT2H"), uid, zone))
        assertFalse(editor.sameContent(byEnd, ics("Dinner", end = "DURATION:PT1H"), uid, zone))
    }

    @Test fun weakEtagKeepsItsWeakMarkerWhereverStored() = test {
        assertEquals("W/\"weak-1\"", EtagNormalizer.forStorage("W/\"weak-1\""))
        assertEquals("strong-1", EtagNormalizer.forStorage("\"strong-1\""))
        init()
        val weakUid = "$uid-weak"
        events.upsertFromRemote("home", weakUid, "$home$weakUid.ics", "W/\"weak-1\"", ics("Lunch").replace("UID:$uid", "UID:$weakUid"), zone)
        assertEquals("W/\"weak-1\"", events.listByCalendar("home").single { it.uid == weakUid }.etag)
    }
}
