package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.storage.AccountRepository
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.EventRepository
import cn.vectory.calwidget.core.storage.OutboxRepository
import cn.vectory.calwidget.core.storage.draftOf
import cn.vectory.calwidget.core.storage.openInMemorySchema
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class Round20IndependentReviewTest {
    private val a = "/user/alpha/"
    private val b = "/user/bravo/"
    private val uid = "independent-review"
    private val name = "$uid.ics"

    private fun body(id: String, title: String, sequence: Int = 0): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Round20//Review//EN", "BEGIN:VEVENT",
        "UID:$id", "DTSTAMP:20261001T120000Z", "DTSTART:20261002T120000Z", "DTEND:20261002T130000Z",
        "SEQUENCE:$sequence", "SUMMARY:$title", "RRULE:FREQ=DAILY;COUNT=3", "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    private fun bodyWithNewException(title: String): String {
        val exception = listOf(
            "BEGIN:VEVENT", "UID:$uid", "DTSTAMP:20261001T130000Z", "RECURRENCE-ID:20261003T120000Z",
            "DTSTART:20261003T150000Z", "DTEND:20261003T160000Z", "SUMMARY:remote-only-exception", "END:VEVENT",
            "END:VCALENDAR",
        ).joinToString("\r\n")
        return body(uid, title, 10).replace("END:VCALENDAR", exception)
    }

    private inner class Fixture {
        val fake = FakeRadicale()
        val db = openInMemorySchema()
        var now = 1790870400000L
        var id = 0
        val editor = DefaultIcsEditor()
        val zone = ZoneId.of("UTC")
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "review-${++id}" }, outbox)
        lateinit var owner: Event
        lateinit var backup: Event
        val fallbackName get() = "$uid-${owner.id}.ics"
        val fallback get() = a + fallbackName
        val backupBody get() = fake.resource(b, name)!!.ics

        suspend fun sync(forceFullPull: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "user", "pass"), forceFullPull = forceFullPull)

        suspend fun restoreAfterMoveConflict() {
            fake.start()
            AccountRepository(db) { now }.upsert(Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "user", "user", null, null, now, now))
            for ((id, path) in listOf("a" to a, "b" to b)) {
                fake.addCalendar(path, id, true)
                calendars.upsert(Calendar(id, Account.SINGLE_ACCOUNT_ID, path, id, null, null, true, false, false, true, null, null, 0, now))
            }
            fake.putResource(a, name, body(uid, "original"))
            assertTrue(sync().errors.isEmpty())
            val original = events.listByCalendar("a").single()
            now += 1000
            events.move(original.id, "b")
            fake.beforeProcessing = { request ->
                if (request.method == "DELETE" && request.path == a + name) {
                    fake.putResource(a, name, body(uid, "restored-source", 2))
                }
                null
            }
            assertEquals(1, sync().pushConflicts)
            fake.beforeProcessing = null
            owner = checkNotNull(events.restoreRemoteVersion(original.id))
            backup = events.listByCalendar("b", includeDeleted = true).single()
            assertEquals(a + name, outbox.get(backup.id)?.targetHref)
            fake.clearLog()
        }

        fun occupyA() {
            fake.putResource(a, name, body("foreign", "unrelated event"))
        }
        fun editOwner() {
            now += 1000
            val current = checkNotNull(events.get(owner.id))
            events.update(owner.id, draftOf(current, editor, zone).copy(summary = "new local title"))
        }

        fun assertFinished(title: String) {
            val row = checkNotNull(events.get(owner.id))
            assertEquals(SyncStatus.CLEAN, row.syncStatus)
            assertEquals(fallback, row.remoteHref)
            assertEquals(title, row.summary)
            assertNull(events.get(backup.id))
            assertTrue(outbox.listAll().isEmpty())
            assertNull(fake.resource(b, name))
            assertTrue(fake.resource(a, name)!!.ics.contains("UID:foreign"))
            assertTrue(fake.resource(a, fallbackName)!!.ics.contains("SUMMARY:$title"))
        }
    }

    private fun exercise(test: suspend Fixture.() -> Unit) {
        val f = Fixture()
        try {
            runBlocking {
                f.restoreAfterMoveConflict()
                f.test()
            }
        } finally {
            f.fake.shutdown()
            f.db.close()
        }
    }

    @Test fun round19LocalEditSurvivesFallback412() = exercise {
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == b + name) {
                editOwner()
                occupyA()
                fake.putResource(a, fallbackName, owner.icalendarData)
            }
            null
        }
        // Round 28 证据模型：备用路径上的这份正文由测试端预置，本行从未向这条路径 PUT 过——同正文不证明是本行写的，不能认领后以 If-Match 覆盖。
        // 本地编辑原样保留，双方正文都在，交用户处理
        sync()
        assertEquals(listOf(true), fake.requests("PUT").map { it.getHeader("If-None-Match") == "*" })
        assertTrue("preplaced fallback must not be overwritten: ${fake.requests("PUT").map { it.path to it.getHeader("If-Match") }}",
            fake.requests("PUT").none { it.getHeader("If-Match") != null })
        val row = checkNotNull(events.get(owner.id))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("目标路径上已有本事件的其它版本", row.lastError)
        assertEquals("new local title", row.summary)
        // 被拒的目标路径不是本行获确认的资源：行不绑定它，快照记住它的位置
        assertNull(row.remoteHref)
        assertEquals(fallback, row.conflictRemoteHref)
        assertEquals(owner.icalendarData, row.conflictRemoteIcs)
        assertTrue(fake.resource(a, fallbackName)!!.ics.contains("SUMMARY:restored-source"))
        // 出错行不再推送；之后的全量拉取也不覆盖任何一方、不插成第二条行
        fake.clearLog()
        sync(forceFullPull = true)
        assertTrue(fake.requests("PUT").isEmpty())
        assertEquals(1, events.listByCalendar("a").count { it.uid == uid })
        assertTrue(fake.resource(a, fallbackName)!!.ics.contains("SUMMARY:restored-source"))
        assertEquals("new local title", events.get(owner.id)?.summary)
    }

    @Test fun round19OccupiedABeforeDeletingB() = exercise {
        occupyA()
        assertTrue(sync().errors.isEmpty())
        assertEquals(OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
        assertEquals(fallback, outbox.get(owner.id)?.targetHref)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertNotNull(fake.resource(b, name))
        assertTrue(sync().errors.isEmpty())
        assertFinished("restored-source")
    }

    @Test fun round19OccupiedAAfterDeletingBAndPostProbe503() = exercise {
        var deletedBackup = false
        fake.beforeProcessing = { req ->
            when {
                req.method == "DELETE" && req.path == b + name -> {
                    deletedBackup = true
                    occupyA()
                    null
                }
                deletedBackup && req.method == "GET" && req.path == a + name -> MockResponse().setResponseCode(503)
                else -> null
            }
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(fake.resource(b, name))
        assertEquals(a + name, outbox.get(backup.id)?.targetHref)
        fake.beforeProcessing = null
        now += 120_000
        assertTrue(sync().errors.isEmpty())
        assertFinished("restored-source")
    }

    @Test fun foreignBackupAndTemporary503ConvergeWithoutDeletingForeign() = exercise {
        occupyA()
        fake.putResource(b, name, body("different-backup-uid", "foreign backup"))
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == b + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertEquals(a + name, outbox.get(backup.id)?.targetHref)
        assertTrue(fake.requests("DELETE").isEmpty())
        now += 120_000
        fake.beforeProcessing = null
        assertTrue(sync().errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertEquals(fallback, events.get(owner.id)?.remoteHref)
        assertTrue(fake.resource(b, name)!!.ics.contains("UID:different-backup-uid"))
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue(outbox.listAll().isEmpty())
    }

    @Test fun fallback412MustNotOverwriteNewRemoteComponents() = exercise {
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == b + name) {
                editOwner()
                occupyA()
                fake.putResource(a, fallbackName, bodyWithNewException("new remote title"))
            }
            null
        }
        val result = sync()
        val live = checkNotNull(fake.resource(a, fallbackName)).ics
        assertTrue("Remote exception was overwritten. Sync errors: ${result.errors}. Remote body: $live",
            live.contains("SUMMARY:remote-only-exception"))
    }

    @Test fun changedBackupMustNotBeDeletedWithNewEtagAndOldBody() = exercise {
        occupyA()
        val changedBackup = fake.putResource(b, name, bodyWithNewException("new backup title"))
        assertNotEquals(backup.etag, changedBackup.etag)
        val first = sync()
        val following = sync()
        val remaining = listOfNotNull(fake.resource(b, name)?.ics, fake.resource(a, fallbackName)?.ics)
        assertTrue("Backup's remote exception vanished. Reports: ${first.errors}, ${following.errors}. " +
            "DELETE If-Match: ${fake.requests("DELETE").map { it.getHeader("If-Match") }}. Remaining: $remaining",
            remaining.any { it.contains("SUMMARY:remote-only-exception") })
    }

    @Test fun preplacedOlderVersionAtFallbackIsNotOverwrittenByRehomedMove() = exercise {
        occupyA()
        fake.putResource(a, fallbackName, backupBody)
        // Round 28 证据模型：A 被占用后回迁的 MOVE 以备用路径为目标，但备用路径上预置的旧版本（B 上的副本）不是本行在备用路径上
        // 写过的正文，不得以 If-Match 覆盖；本地正文（restored-source）原样保留并带快照，源副本 B 不动，可还原到那份远端版本
        sync()
        assertEquals(OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
        assertEquals(fallback, outbox.get(owner.id)?.targetHref)
        val following = sync()
        assertTrue("Rehomed MOVE must expose a recoverable conflict. Errors: ${following.errors}",
            following.errors.isNotEmpty())
        var row = checkNotNull(events.get(owner.id))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("迁入路径上已有本事件的其它版本", row.lastError)
        assertEquals("restored-source", row.summary)
        assertEquals(b + name, row.remoteHref)
        assertEquals(backupBody, row.conflictRemoteIcs)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").none { it.path == b + name })
        assertEquals(backupBody, fake.resource(a, fallbackName)!!.ics)
        assertEquals(backupBody, fake.resource(b, name)!!.ics)
        sync()
        assertEquals(backupBody, fake.resource(a, fallbackName)!!.ics)
        assertEquals(backupBody, fake.resource(b, name)!!.ics)
        assertEquals("restored-source", events.get(owner.id)?.summary)
        // 还原远端版本 = 放弃这次移动，回到源副本（与快照同一份正文）；预置的副本不归本行，原样留在服务器上
        row = checkNotNull(events.restoreRemoteVersion(owner.id))
        assertEquals(b + name, row.remoteHref)
        assertTrue(sync().errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertEquals("original", events.get(owner.id)?.summary)
        assertEquals(backupBody, fake.resource(a, fallbackName)!!.ics)
        assertEquals(backupBody, fake.resource(b, name)!!.ics)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").none { it.path == b + name })
    }
    @Test fun fallbackPathWithOnlyAnUnknownWriteIsNotAdoptedOnRetry() = exercise {
        // Round 28 证据模型：可认领的备用路径副本必须是本行确实 PUT 过、结果未知的那一份——服务器已落盘、响应 503 丢失，提交记录在案
        var lost = false
        fake.beforeProcessing = { req ->
            when {
                req.method == "DELETE" && req.path == b + name -> {
                    occupyA()
                    null
                }
                !lost && req.method == "PUT" && req.path == fallback && req.getHeader("If-None-Match") == "*" -> {
                    lost = true
                    fake.putResource(a, fallbackName, req.body.readUtf8())
                    MockResponse().setResponseCode(503)
                }
                req.method == "PUT" && req.path == fallback && req.getHeader("If-Match") != null ->
                    MockResponse().setResponseCode(503)
                else -> null
            }
        }
        assertEquals(1, sync().pushRetrying)
        editOwner()
        fake.clearLog()
        val second = sync()
        // Round 30 契约（astra Q2 方案 C）：备用路径上只有结果未知的那次写入（服务器已落盘、响应丢失），之后本地又有编辑——新目标上的这份
        // 副本即使就是本行发出的正文，对客户端也与他端独立写入的副本不可区分：不认领、不发 If-Match 覆盖、不删被占的源；
        // 本地最新稿与备用路径上的副本都保留，行进入可处理的 ERROR（快照取自备用路径）
        assertEquals(second.errors.toString(), 1, second.errors.size)
        assertTrue(fake.requests("PUT").none { it.path == fallback && it.getHeader("If-Match") != null })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(SyncStatus.ERROR, events.get(owner.id)?.syncStatus)
        assertEquals("new local title", events.get(owner.id)?.summary)
        val uploaded = fake.resource(a, fallbackName)!!.ics
        assertEquals(uploaded, events.get(owner.id)?.conflictRemoteIcs)
        assertEquals(fallback, events.get(owner.id)?.conflictRemoteHref)
        // 已进入待处理状态：之后的同步不再向备用路径重发
        fake.beforeProcessing = null
        fake.clearLog()
        now += 120_000
        assertTrue(sync().errors.isEmpty())
        assertTrue(fake.requests("PUT").isEmpty())
        assertTrue(fake.requests("DELETE").isEmpty())
        // 可完成的路径：用户确认「还原远端版本」——行以这份核对过的正文及其标签绑定备用路径；此后再编辑就是已绑定路径上的 UPDATE，
        // 以绑定的强标签做条件 PUT 是合法的（这里仍遭 503，进入退避）
        val restored = events.restoreRemoteVersion(owner.id)!!
        assertEquals(fallback, restored.remoteHref)
        val boundTag = checkNotNull(restored.etag)
        now += 1000
        events.update(owner.id, draftOf(restored, editor, zone).copy(summary = "Edited after restore"))
        fake.clearLog()
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == fallback && req.getHeader("If-Match") != null) MockResponse().setResponseCode(503) else null
        }
        val retrying = sync()
        assertEquals(retrying.errors.toString(), 1, retrying.pushRetrying)
        val conditional = fake.requests("PUT").filter { it.path == fallback }
        assertEquals(listOf(boundTag), conditional.map { it.getHeader("If-Match")?.removeSurrounding("\"") })
        assertEquals("Edited after restore", events.get(owner.id)?.summary)
        assertEquals(SyncStatus.MODIFIED_LOCAL, events.get(owner.id)?.syncStatus)
        fake.beforeProcessing = null
        now += 120_000
        val following = sync()
        assertTrue("Owner did not recover: ${following.errors}; queued: ${outbox.get(owner.id)}; row: ${events.get(owner.id)?.syncStatus}",
            following.errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertEquals("Edited after restore", events.get(owner.id)?.summary)
        assertTrue(fake.requests("DELETE").none { it.path == b + name })
    }

    @Test fun occupiedAWhileBackupIsBackedOffDoesNotBypassBackupCheckOnUpdate() = exercise {
        occupyA()
        fake.deleteResource(b, name)
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == b + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNotNull(outbox.get(backup.id))
        fake.beforeProcessing = null
        editOwner()
        assertEquals(OutboxOpKind.UPDATE, outbox.get(owner.id)?.opKind)
        assertTrue(sync().errors.isEmpty())
        now += 120_000
        val following = sync()
        assertTrue("Owner did not recover: ${following.errors}; queued: ${outbox.get(owner.id)}; row: ${events.get(owner.id)?.syncStatus}",
            following.errors.isEmpty())
        assertFinished("new local title")
    }

    @Test fun occupiedADoesNotRedirectAnInFlightMoveToAnUnprobedPathInC() = exercise {
        val c = "/user/charlie/"
        fake.addCalendar(c, "c", true)
        calendars.upsert(Calendar("c", Account.SINGLE_ACCOUNT_ID, c, "c", null, null, true, false, false, true, null, null, 0, now))
        occupyA()
        fake.putResource(c, fallbackName, body("foreign-in-c", "untouched in C"))
        var chosen: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == b + name && chosen == null) {
                now += 1000
                events.move(owner.id, "c")
                chosen = outbox.get(owner.id)?.targetHref
            }
            null
        }
        assertTrue(sync().errors.isEmpty())
        fake.beforeProcessing = null
        assertEquals(c + name, chosen)
        val actual = outbox.get(owner.id)?.targetHref
        val result = sync()
        assertEquals("Chosen C path was redirected. Sync errors: ${result.errors}; state: ${events.get(owner.id)?.syncStatus}", chosen, actual)
        assertTrue(result.errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertNotNull(fake.resource(c, name))
    }

    @Test fun phaseCMustKeepLocalEditWhenFallbackUpdateGets403() = exercise {
        fake.beforeProcessing = { req ->
            when {
                req.method == "DELETE" && req.path == b + name -> {
                    editOwner()
                    occupyA()
                    fake.putResource(a, fallbackName, owner.icalendarData)
                    null
                }
                req.method == "PUT" && req.path == fallback && req.getHeader("If-Match") != null -> {
                    fake.putResource(a, fallbackName, body(uid, "restored-source", 4))
                    MockResponse().setResponseCode(403)
                }
                else -> null
            }
        }
        val result = sync(forceFullPull = true)
        val row = checkNotNull(events.get(owner.id))
        assertEquals(1, result.pushErrors)
        assertEquals("Local edit was replaced in Phase C after the 403. Status: ${row.syncStatus}; remote href: ${row.remoteHref}",
            "new local title", row.summary)
    }

}
