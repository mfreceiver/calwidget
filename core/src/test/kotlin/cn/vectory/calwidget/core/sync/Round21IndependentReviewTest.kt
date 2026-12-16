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

class Round21IndependentReviewTest {
    private val a = "/user/alpha/"
    private val b = "/user/bravo/"
    private val c = "/user/charlie/"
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
        var inFlightEdit: String? = null
        val fallbackName get() = "$uid-${owner.id}.ics"
        val fallback get() = a + fallbackName
        val backupBody get() = fake.resource(b, name)!!.ics

        suspend fun sync(forceFullPull: Boolean = false): SyncReport = DefaultSyncEngine(
            SimpleHttpClient(fake.baseUrl), calendars, events, outbox, editor, { now }, zoneProvider = { zone },
        ).sync(CalDavCredentials(fake.baseUrl, "user", "pass"), forceFullPull = forceFullPull)

        suspend fun restoreAfterMoveConflict(editDuringFirstMove: Boolean = false) {
            fake.start()
            AccountRepository(db) { now }.upsert(Account(Account.SINGLE_ACCOUNT_ID, fake.baseUrl, "user", "user", null, null, now, now))
            for ((id, path) in listOf("a" to a, "b" to b, "c" to c)) {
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
                    if (editDuringFirstMove) {
                        now += 1000
                        val current = checkNotNull(events.get(original.id))
                        inFlightEdit = events.update(original.id, draftOf(current, editor, zone).copy(summary = "in-flight edit")).icalendarData
                    }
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

    private fun exercise(editDuringFirstMove: Boolean = false, test: suspend Fixture.() -> Unit) {
        val f = Fixture()
        try {
            runBlocking {
                f.restoreAfterMoveConflict(editDuringFirstMove)
                f.test()
            }
        } finally {
            f.fake.shutdown()
            f.db.close()
        }
    }

    private fun detached(title: String): String = body(uid, title).replace(
        "DTSTART:20261002T120000Z",
        "RECURRENCE-ID:20261003T120000Z\r\nDTSTART:20261002T120000Z",
    )

    private fun Fixture.forceFallbackOnBackupDelete(contents: () -> String) {
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == b + name) {
                editOwner()
                occupyA()
                fake.putResource(a, fallbackName, contents())
            }
            null
        }
    }

    @Test fun changedBackupMatchingUnsubmittedTombstoneBodyMustSurvive() = exercise(editDuringFirstMove = true) {
        val edited = checkNotNull(inFlightEdit)
        assertTrue(editor.sameContent(backup.icalendarData, backupBody, uid, zone))
        assertFalse(editor.sameContent(backup.icalendarData, edited, uid, zone))
        assertTrue(edited.contains("SUMMARY:in-flight edit"))
        val changed = fake.putResource(b, name, edited)
        assertNotEquals(backup.etag, changed.etag)
        occupyA()
        sync()
        sync()
        val retained = listOfNotNull(
            fake.resource(b, name)?.ics, fake.resource(a, fallbackName)?.ics,
            events.get(owner.id)?.conflictRemoteIcs,
        )
        assertTrue("Unmigrated B edit vanished. DELETE If-Match: ${fake.requests("DELETE").map { it.getHeader("If-Match") }}. Remaining: $retained",
            retained.any { it.contains("SUMMARY:in-flight edit") })
    }

    @Test fun liveSourceComparisonMustNotDestroyTheOnlyCopyOfNewRemoteException() = exercise {
        occupyA()
        sync()
        assertEquals(OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
        val changed = bodyWithNewException("concurrent remote revision")
        fake.putResource(b, name, changed)
        fake.putResource(a, fallbackName, changed)
        var deletionInterleaved = false
        fake.beforeProcessing = { req ->
            if (!deletionInterleaved && req.method == "PUT" && req.path == fallback && req.getHeader("If-Match") != null) {
                deletionInterleaved = true
                fake.deleteResource(b, name)
            }
            null
        }
        val report = sync()
        val remote = fake.resource(a, fallbackName)?.ics.orEmpty()
        val row = checkNotNull(events.get(owner.id))
        assertTrue("New exception lost after a fresh GET of B authorized overwriting fallback. " +
            "Interleaved B deletion: $deletionInterleaved; remaining: $remote; snapshot: ${row.conflictRemoteIcs}; errors: ${report.errors}",
            remote.contains("SUMMARY:remote-only-exception") ||
                row.conflictRemoteIcs.orEmpty().contains("SUMMARY:remote-only-exception"))
    }

    @Test fun restoringFallbackSnapshotMustBindTheExactRemoteHref() = exercise {
        val divergent = bodyWithNewException("remote revision")
        forceFallbackOnBackupDelete { divergent }
        sync()
        val error = checkNotNull(events.get(owner.id))
        assertEquals(SyncStatus.ERROR, error.syncStatus)
        assertEquals(divergent, error.conflictRemoteIcs)
        assertEquals("new local title", error.summary)
        assertTrue(events.canRestoreRemoteVersion(error))
        val restored = checkNotNull(events.restoreRemoteVersion(owner.id))
        assertEquals(divergent, restored.icalendarData)
        editOwner()
        assertEquals("Immediate edit after accepting fallback snapshot must target its real href; queue: ${outbox.get(owner.id)}",
            fallback, outbox.get(owner.id)?.targetHref)
    }

    @Test fun sameStoredEtagWithDifferentLocalBodyStillNeedsConflictSnapshot() = exercise {
        // Round 28 证据模型：可认领的备用路径旧版本必须是本行确实 PUT 过、结果未知的那一份（服务器已落盘、响应 503 丢失，提交记录在案）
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
                else -> null
            }
        }
        assertEquals(1, sync().pushRetrying)
        // Round 30 契约：结果未知的提交（响应 503 丢失）不授权认领新目标，那一分支见 Round 30 独立回归；
        // 这里承接合法补发——这次落盘有明确成功回执（2xx 已落库为「已确认」），只是行尚未绑定目标路径
        outbox.confirmPutSubmission(owner.id, checkNotNull(outbox.putSubmissionRecord(owner.id)), fake.resource(a, fallbackName)?.etag)
        editOwner()
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == fallback && req.getHeader("If-Match") != null) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertEquals(OutboxOpKind.UPDATE, outbox.get(owner.id)?.opKind)

        // 认领后行上的 ETag 与远端相同，但本地正文不同：全量拉取不能按「同 ETag 未变」跳过，冲突快照照常保留
        fake.beforeProcessing = { req ->
            if (req.method == "PUT" && req.path == fallback && req.getHeader("If-Match") != null) MockResponse().setResponseCode(403) else null
        }
        now += 600_000
        assertEquals(1, sync(forceFullPull = true).pushErrors)

        val row = checkNotNull(events.get(owner.id))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("new local title", row.summary)
        assertEquals(fake.resource(a, fallbackName)?.etag, row.etag)
        assertTrue(editor.sameContent(owner.icalendarData, checkNotNull(row.conflictRemoteIcs), uid, zone))
        assertTrue(events.canRestoreRemoteVersion(row))
    }

    @Test fun sameStoredEtagWithEqualBodyClearsError() = exercise {
        val result = events.upsertFromRemote("a", uid, a + name, "remote-tag", owner.icalendarData, zone)
        val updated = result.event
        editOwner()
        now += 1000
        val edited = checkNotNull(events.get(owner.id))
        events.update(owner.id, draftOf(edited, editor, zone).copy(summary = updated.summary))
        val equivalent = checkNotNull(events.get(owner.id))
        assertTrue(editor.sameContent(updated.icalendarData, equivalent.icalendarData, uid, zone))
        events.markPermanentPushError(owner.id, "test 403", expectedTargetCalendarId = "a")
        events.upsertFromRemote("a", uid, a + name, "remote-tag", updated.icalendarData, zone)
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
    }

    @Test fun changedEtagWithDifferentBodyRetainsLocalThenMatchClearsError() = exercise {
        editOwner()
        val local = checkNotNull(events.get(owner.id)).icalendarData
        events.markPermanentPushError(owner.id, "test 403", expectedTargetCalendarId = "a")
        val remote = bodyWithNewException("diverged")
        assertTrue(events.upsertFromRemote("a", uid, a + name, "first", remote, zone) is EventRepository.RemoteUpsertResult.MarkedConflict)
        assertTrue(events.upsertFromRemote("a", uid, a + name, "first", remote, zone) is EventRepository.RemoteUpsertResult.Unchanged)
        assertTrue(events.upsertFromRemote("a", uid, a + name, "second", remote, zone) is EventRepository.RemoteUpsertResult.MarkedConflict)
        assertEquals(local, events.get(owner.id)?.icalendarData)
        assertEquals("second", events.get(owner.id)?.conflictRemoteEtag)
        assertTrue(events.upsertFromRemote("a", uid, a + name, "third", local, zone) is EventRepository.RemoteUpsertResult.UpdatedClean)
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
    }

    @Test fun changedBackupBetweenProbeAndDeleteRetainsExceptionWithSnapshot() = exercise {
        occupyA()
        val freshTag = fake.putResource(b, name, backupBody).etag
        assertNotEquals(backup.etag, freshTag)
        sync()
        assertEquals(freshTag, outbox.get(owner.id)?.oldEtag)
        val changed = bodyWithNewException("B changed in delete gap")
        var injected = false
        fake.beforeProcessing = { req ->
            if (!injected && req.method == "DELETE" && req.path == b + name) {
                injected = true
                fake.putResource(b, name, changed)
            }
            null
        }
        val report = sync()
        assertTrue(injected)
        assertEquals(1, report.pushConflicts)
        assertEquals(changed, fake.resource(b, name)?.ics)
        assertEquals(changed, events.get(owner.id)?.conflictRemoteIcs)
        assertTrue(events.canRestoreRemoteVersion(checkNotNull(events.get(owner.id))))
        assertEquals(OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
    }

    @Test fun recognizedTargetSecond412RetriesAndNeverDeletesSource() = exercise {
        val originalBackup = backupBody
        occupyA()
        // A 被占、B 上仍有本事件 ⇒ owner 行改绑 B，意图转为回迁 MOVE（目标 = 备用路径）。
        // Round 28 证据模型：迁入路径上可条件重推的副本必须是本行步骤 1 确实 PUT 过、结果未知的那一份
        // （服务器已落盘、响应 503 丢失，提交记录在案）；测试端预置的同正文副本不构成授权
        var lost = false
        fake.beforeProcessing = { req ->
            if (!lost && req.method == "PUT" && req.path == fallback && req.getHeader("If-None-Match") == "*") {
                lost = true
                fake.putResource(a, fallbackName, req.body.readUtf8())
                MockResponse().setResponseCode(503)
            } else null
        }
        // 第一轮只在全量拉取里改绑（不推送），第二轮才执行步骤 1
        assertEquals(0, sync().pushRetrying)
        assertEquals(OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
        assertEquals(1, sync().pushRetrying)
        assertEquals(OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
        val lostTarget = owner.icalendarData
        assertEquals(lostTarget, fake.resource(a, fallbackName)?.ics)
        // Round 30 契约：结果未知的提交不授权认领迁入路径（见 Round 30 独立回归）；这里把这次落盘改成有明确成功回执：
        // 2xx 已落库为「已确认」，只是步骤 1 的目标确认尚未落盘
        outbox.confirmPutSubmission(owner.id, checkNotNull(outbox.putSubmissionRecord(owner.id)), fake.resource(a, fallbackName)?.etag)
        // 落盘的旧提交之后本地又有编辑：重试时以 If-Match 条件重推新正文，PUT 在途期间远端被改
        editOwner()
        val newTarget = bodyWithNewException("target changed in PUT gap")
        var injected = false
        fake.beforeProcessing = { req ->
            if (!injected && req.method == "PUT" && req.path == fallback && req.getHeader("If-Match") != null) {
                injected = true
                fake.putResource(a, fallbackName, newTarget)
                null
            } else null
        }
        fake.clearLog()
        now += 120_000
        val retry = sync()
        assertTrue(injected)
        val queued = checkNotNull(outbox.get(owner.id))
        assertEquals(fallback, queued.targetHref)
        assertEquals(OutboxOpKind.MOVE, queued.opKind)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(newTarget, fake.resource(a, fallbackName)?.ics)
        assertEquals(originalBackup, backupBody)
        val rejectedAt = now
        now += 120_000
        val final = sync()
        assertEquals(1, final.pushErrors)
        assertEquals(SyncStatus.ERROR, events.get(owner.id)?.syncStatus)
        assertEquals("迁入路径上已有本事件的其它版本", events.get(owner.id)?.lastError)
        // 分叉落 ERROR：快照是已核验的源副本（移动前的已知版本），迁入路径上被他端改写的正文原样保留、不被覆盖
        val failed = checkNotNull(events.get(owner.id))
        assertEquals(originalBackup, failed.conflictRemoteIcs)
        assertEquals(b + name, failed.conflictRemoteHref)
        assertEquals("new local title", failed.summary)
        assertEquals(newTarget, fake.resource(a, fallbackName)?.ics)
        assertEquals(originalBackup, backupBody)
        assertTrue(fake.requests("DELETE").isEmpty())
        assertTrue("Conditional 412 recorded nextAttemptAtMs=${queued.nextAttemptAtMs} at now=$rejectedAt with ${retry.issues}",
            retry.pushRetrying == 1 && checkNotNull(queued.nextAttemptAtMs) > rejectedAt)
    }

    @Test fun sameUidDifferentRecurrenceSlotIsNeverClaimedOrRestorable() = exercise {
        val foreignSlot = detached("same UID, different slot")
        forceFallbackOnBackupDelete { foreignSlot }
        val report = sync()
        assertEquals(1, report.pushErrors)
        val row = checkNotNull(events.get(owner.id))
        assertEquals("new local title", row.summary)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertFalse(events.canRestoreRemoteVersion(row))
        assertEquals(foreignSlot, fake.resource(a, fallbackName)?.ics)
        assertEquals(1, fake.requests("GET").count { it.path == fallback })
        assertTrue(fake.requests("PUT").none { it.path == fallback && it.getHeader("If-Match") != null })
    }

    // Round 28 候选断言的是旧规则：备用路径上恰好等于当前本地正文的副本被认领（一次 GET + 一次 If-Match 重推即完成迁回）。
    // 证据模型下它不构成授权——本行在备用路径上既无提交记录也无基线，那份正文可能是另一端独立写入的同一份内容：
    // 不认领、不以 If-Match 覆盖，落 ERROR 并以它作快照交用户决定（与 Round 28 外部用例 rebuiltCreateDoesNotClaimAnExactIndependentFallback 同一规则）
    @Test fun matchingCurrentLocalButNotBaselineIsNotClaimed() = exercise {
        var placed: String? = null
        forceFallbackOnBackupDelete { checkNotNull(events.get(owner.id)).icalendarData.also { placed = it } }
        val report = sync()
        assertEquals(1, report.pushErrors)
        val row = checkNotNull(events.get(owner.id))
        assertEquals("new local title", row.summary)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("目标路径上已有本事件的其它版本", row.lastError)
        assertNull(row.remoteHref)
        assertEquals(fallback, row.conflictRemoteHref)
        assertEquals(placed, row.conflictRemoteIcs)
        assertEquals(placed, fake.resource(a, fallbackName)?.ics)
        assertTrue(fake.requests("PUT").none { it.path == fallback && it.getHeader("If-Match") != null })
        assertTrue(outbox.listAll().isEmpty())
    }

    @Test fun editingInFlightFallbackCreateMustNotDeleteTheOnlyServerCopy() = exercise {
        var sent: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == b + name) {
                editOwner()
                occupyA()
            }
            null
        }
        fake.beforeResponse = { req ->
            if (req.method == "PUT" && req.path == fallback && sent == null) {
                sent = fake.resource(a, fallbackName)?.ics
                now += 1000
                val current = checkNotNull(events.get(owner.id))
                events.update(owner.id, draftOf(current, editor, zone).copy(summary = "later local edit"))
                MockResponse().setResponseCode(503)
            } else null
        }
        assertEquals(1, sync().pushRetrying)
        assertEquals(sent, fake.resource(a, fallbackName)?.ics)
        // 实际发到服务器的那份正文留在提交记录里（只作路径提示，不授权认领）；本地最新编辑另存于行正文
        assertTrue(editor.sameContent(checkNotNull(sent), checkNotNull(outbox.putSubmissionRecord(owner.id)).ics, uid, zone))
        assertNotEquals(sent, events.get(owner.id)?.icalendarData)
        fake.beforeProcessing = null
        fake.beforeResponse = null
        now += 120_000
        val report = sync()
        val pending = checkNotNull(events.get(owner.id))
        assertEquals("later local edit", pending.summary)
        assertNotNull("An edit retargeted CREATE to occupied A and scheduled DELETE of its only server copy. " +
            "Errors: ${report.errors}, queue: ${outbox.listAll()}, DELETEs: ${fake.requests("DELETE").map { it.path }}",
            fake.resource(a, fallbackName))
        // Round 30 契约（astra Q2 方案 C）：新目标上那次 PUT 的结果未知，之后本地又有编辑 ⇒ 重试撞 412 时读到的旧稿无法确认归属，
        // 不认领、不以 If-Match 覆盖：行落 ERROR（快照 = 备用路径上那份正文），本地最新编辑与服务器上唯一副本都原样保留
        assertEquals("Errors: ${report.errors}, queue: ${outbox.listAll()}", 1, report.errors.size)
        assertEquals(SyncStatus.ERROR, pending.syncStatus)
        assertEquals("later local edit", pending.summary)
        assertTrue(editor.sameContent(checkNotNull(sent), checkNotNull(pending.conflictRemoteIcs), uid, zone))
        assertEquals(fallback, pending.conflictRemoteHref)
        assertTrue(events.canRestoreRemoteVersion(pending))
        assertEquals(sent, fake.resource(a, fallbackName)?.ics)
        // 绝不向被占的 A 写入，也不删除服务器上唯一副本
        assertTrue(
            "A later edit PUT to the occupied default path A: " + fake.requests("PUT").map { it.path },
            fake.requests("PUT").none { it.path == a + name },
        )
        assertTrue(fake.requests("DELETE").none { it.path == fallback })
        assertEquals(sent, fake.resource(a, fallbackName)?.ics)
    }

    @Test fun editingInFlightFallbackCreateWithReceiptKeepsServerCopyAndFinishes() = exercise {
        var sent: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == b + name) {
                editOwner()
                occupyA()
            }
            null
        }
        fake.beforeResponse = { req ->
            if (req.method == "PUT" && req.path == fallback && sent == null) {
                sent = fake.resource(a, fallbackName)?.ics
                now += 1000
                val current = checkNotNull(events.get(owner.id))
                events.update(owner.id, draftOf(current, editor, zone).copy(summary = "later local edit"))
                // 有明确成功回执：这次 PUT 已被服务器接受（204），响应到达时本地已有更新的编辑
                MockResponse().setResponseCode(204)
            } else null
        }
        val first = sync()
        assertTrue("Errors: ${first.errors}", first.errors.isEmpty())
        assertEquals(sent, fake.resource(a, fallbackName)?.ics)
        assertTrue(
            "A later edit PUT to the occupied default path A: " + fake.requests("PUT").map { it.path },
            fake.requests("PUT").none { it.path == a + name },
        )
        assertTrue(sync().errors.isEmpty())
        assertFinished("later local edit")
    }

    @Test fun movingToCDuringBackup404KeepsUnprobedCPath() = exercise {
        occupyA()
        fake.deleteResource(b, name)
        fake.putResource(c, fallbackName, body("foreign-in-c", "untouched in C"))
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == b + name) {
                now += 1000
                events.move(owner.id, "c")
            }
            null
        }
        assertTrue(sync().errors.isEmpty())
        assertEquals(c + name, events.get(owner.id)?.remoteHref)
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertEquals("foreign-in-c", events.getByHref("c", c + fallbackName)?.uid)
        assertEquals(1, fake.requests("PUT").size)
        assertEquals(c + name, fake.requests("PUT").single().path)
    }

    @Test fun lostSourceAfterBackupWasProcessedLeavesRecoverableLocalConflict() = exercise {
        assertTrue(sync().errors.isEmpty())
        assertNull(events.get(backup.id))
        fake.deleteResource(a, name)
        editOwner()
        fake.clearLog()
        assertEquals(1, sync().pushConflicts)
        val row = checkNotNull(events.get(owner.id))
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        assertTrue(row.conflictRemoteDeleted)
        assertEquals("new local title", row.summary)
        assertTrue(fake.requests("GET").none { it.path == b + name })
        events.resolveConflictKeepLocal(owner.id)
        assertTrue(sync().errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertTrue(fake.resource(a, name)!!.ics.contains("SUMMARY:new local title"))
    }

    @Test fun priorSubmissionAtStableHrefSafelyPreservesLaterLocalEdit() = exercise {
        val source = a + name
        var sent: String? = null
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == b + name) {
                fake.deleteResource(a, name)
                editOwner()
            }
            null
        }
        fake.beforeResponse = { req ->
            if (req.method == "PUT" && req.path == source && sent == null) {
                sent = fake.resource(a, name)?.ics
                now += 1000
                val current = checkNotNull(events.get(owner.id))
                events.update(owner.id, draftOf(current, editor, zone).copy(summary = "later local edit"))
                MockResponse().setResponseCode(503)
            } else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNotNull(sent)
        // 实际发到服务器的那份正文（href + 版本）留在提交记录里（结果未知时只作路径提示，不授权认领）；本地最新编辑另存于行正文
        assertEquals(sent, outbox.putSubmissionRecord(owner.id)?.ics)
        assertEquals(source, outbox.putSubmissionRecord(owner.id)?.href)
        assertNotEquals(sent, events.get(owner.id)?.icalendarData)
        fake.beforeProcessing = null
        fake.beforeResponse = null
        now += 120_000
        // Round 30 契约：新目标上结果未知的提交不授权认领（那一分支见 editingInFlightFallbackCreateMustNotDeleteTheOnlyServerCopy 与 Round 30 独立回归）；
        // 这里承接合法补发：这次落盘有明确成功回执（2xx 已落库为「已确认」），只是行尚未绑定目标路径
        outbox.confirmPutSubmission(owner.id, checkNotNull(outbox.putSubmissionRecord(owner.id)), fake.resource(a, name)?.etag)
        assertTrue(sync().errors.isEmpty())
        // 本行既往写入的旧版本按已知自有版本对账后，If-Match 重推可在同一轮完成（Round 23 起 UPDATE 同样留存提交记录）
        assertEquals("later local edit", events.get(owner.id)?.summary)
        assertTrue(sync().errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, events.get(owner.id)?.syncStatus)
        assertTrue(fake.resource(a, name)!!.ics.contains("SUMMARY:later local edit"))
    }

    @Test fun etaglessUpdateWithBackedOffBackupRechecksThatBackupBeforeRescue() = exercise {
        events.upsertFromRemote("a", uid, a + name, null, owner.icalendarData, zone)
        assertNull(events.get(owner.id)?.etag)
        occupyA()
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == b + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        editOwner()
        fake.clearLog()
        assertEquals(1, sync().pushRetrying)
        assertEquals(1, fake.requests("GET").count { it.path == b + name })
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(OutboxOpKind.UPDATE, outbox.get(owner.id)?.opKind)
        fake.beforeProcessing = null
        assertTrue(sync().errors.isEmpty())
        assertEquals(OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
        assertNotNull(fake.resource(b, name))
        assertTrue(sync().errors.isEmpty())
        assertFinished("new local title")
    }

    @Test fun moveTargetReconciliationCanContinueAfterTemporarySource503() = exercise {
        now += 1000
        events.move(owner.id, "c")
        editOwner()
        fake.putResource(c, name, owner.icalendarData)
        fake.beforeProcessing = { req ->
            if (req.method == "GET" && req.path == a + name) MockResponse().setResponseCode(503) else null
        }
        val result = sync()
        assertEquals("A transient source GET during MOVE reconciliation must preserve the MOVE outbox. ${result.issues}",
            OutboxOpKind.MOVE, outbox.get(owner.id)?.opKind)
        assertNotNull(fake.resource(a, name))
        assertNotNull(fake.resource(c, name))
        fake.beforeProcessing = null
        now += 120_000
        // Round 28 证据模型：迁入路径上的副本由测试端预置、本行从未向它 PUT 过——不是本行写的正文，不能凭它条件覆盖；
        // 源读恢复后按分叉落 ERROR（快照 = 迁入路径上的副本），源、迁入副本、本地编辑三方原样保留
        val following = sync()
        assertEquals("second sync: $following", 1, following.pushErrors)
        val row = checkNotNull(events.get(owner.id))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("迁入路径上已有本事件的其它版本", row.lastError)
        assertEquals("new local title", row.summary)
        // 源副本仍是已知版本：快照取已核验的源副本（与迁入路径上的副本同一份正文，来源 href = 源路径）
        assertEquals(a + name, row.conflictRemoteHref)
        assertEquals(owner.icalendarData, row.conflictRemoteIcs)
        assertEquals(owner.icalendarData, fake.resource(a, name)?.ics)
        assertEquals(owner.icalendarData, fake.resource(c, name)?.ics)
        assertTrue(fake.requests("PUT").none { it.getHeader("If-Match") != null })
        // MOVE 的源副本不被删除（备份行自己的 DELETE 墓碑照常执行）
        assertTrue(fake.requests("DELETE").none { it.path == a + name })
        assertTrue(events.canRestoreRemoteVersion(row))
    }
}
