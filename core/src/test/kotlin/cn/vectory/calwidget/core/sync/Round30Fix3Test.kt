package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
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
 * Round 30 修复轮 3 的聚焦单测（终审裁决 11 项必修中没有被评审轮 3 用例直接覆盖的几处）。
 *
 * - [cohort412RecheckReadsSiblingsBeforeOwnTargetAndOwnTargetLast]：P1.2 有界补发与统一读取顺序——
 *   412 之后的补发前，兄弟成员的目标先复核、自有目标最后复核，自有目标 GET 是 DELETE 前的最后一次读取；单轮最多两次 DELETE。
 * - [sourceDeleteInFlightTargetChangeKeepsTargetSnapshot]：P1.2 抢占路径事后核验统一——
 *   源副本删掉之后目标副本换版，不确认、以这次读到的目标副本作快照落冲突。
 * - [legacyCleanupWithoutFingerprintedPairingKeepsSource]：P1.5 子项 B——遗留清理态只有未配对的 `events.etag` 时零 DELETE、保留源并落 ERROR。
 * - [remoteMatchingNewerDraftDoesNotStampOlderPendingAttempt]：P2.6 UPDATE 快路径尝试归属——
 *   远端恰为更新的本地稿 B 时不把旧尝试 A 标成「带 B 标签的已确认」。
 * - [settledReadSuppliesItsOwnTagAfterTargetChangedAgain]：P2.6 [DefaultSyncEngine] 的 `resolveVerifiedEtag`——
 *   补 GET 读到换了标签的另一份正文时，冲突快照只用最后一次 GET 自己读到的正文与标签。
 *
 * 收尾轮（终审补充裁决，源 DELETE 结果未知后的续删口径）的三条负例——与 [Round30ReviewR3Test] 两条改正为
 * 「同标签、同完整表示则续删收敛」的正例成对：
 * - [unknownDeleteKeepsRecreatedSourceWhenStrongTagChanged]：强标签已换 ⇒ 零 DELETE、保留源、落冲突。
 * - [unknownDeleteKeepsRecreatedSourceWhenBodyChangedUnderReusedTag]：MOVE 步骤 2 的门禁——同标签异正文，
 *   即便放回的正文恰好就是获确认的目标版本，也不得回退到与目标版本比对后续删。
 * - [unknownSourceDeleteAfterMoveBecomesDeleteKeepsChangedBodyUnderReusedTag]：MOVE→DELETE 合并分支——同标签异正文，
 *   不得落到只按本地行正文的常规核验放行。
 *
 * 收尾补遗（补充裁决 §1.3）：
 * - [unknownSourceDeleteAbsentAfterMoveBecomesDeleteLocksSourcePath]：MOVE→DELETE 合并分支读到源 404 时同样记 `source_deleted`，
 *   此后不再碰源路径——同一操作本轮没走完时，续跑只处理其余目标，哪怕他端已在源路径放回同正文。
 */
class Round30Fix3Test {
    @get:Rule val temp = TemporaryFolder()

    private val home = "/dav/home/"
    private val work = "/dav/work/"
    private val uid = "round30-fix3"
    private val name = "$uid.ics"
    private val zone = ZoneId.of("UTC")
    private val editor = DefaultIcsEditor()

    private fun ics(title: String): String = listOf(
        "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//CalWidget//Round 30//ZH", "BEGIN:VEVENT",
        "UID:$uid", "DTSTAMP:20261101T080000Z", "DTSTART:20261102T090000Z", "DTEND:20261102T100000Z", "SUMMARY:$title",
        "END:VEVENT", "END:VCALENDAR", "",
    ).joinToString("\r\n")

    private inner class Fixture : AutoCloseable {
        val fake = FakeRadicale()
        var now = 1793433600000L
        private var ids = 0
        val db = JdbcSqlDatabase(temp.newFile("round30-fix3.db").absolutePath).also { SchemaMigrator.migrate(it) }
        val calendars = CalendarRepository(db) { now }
        val outbox = OutboxRepository(db) { now }
        val events = EventRepository(db, editor, zone, { now }, { "round30-fix3-${++ids}" }, outbox)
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

        override fun close() {
            fake.shutdown()
            db.close()
        }
    }

    private fun test(block: suspend Fixture.() -> Unit) {
        Fixture().use { fixture -> runBlocking { fixture.block() } }
    }

    private fun <T> ordered(log: List<T>, vararg items: T): List<Int> = items.map { item ->
        log.indexOfFirst { it == item }.also { check(it >= 0) { "请求未出现在日志中：$item" } }
    }

    @Test fun cohort412RecheckReadsSiblingsBeforeOwnTargetAndOwnTargetLast() = test {
        init(ics("Master").replace("SUMMARY:Master", "RRULE:FREQ=DAILY;COUNT=4\r\nSUMMARY:Master"))
        val exceptionName = "detached.ics"
        fake.putResource(home, exceptionName, ics("Detached").replace("SUMMARY:Detached", "RECURRENCE-ID:20261102T090000Z\r\nSUMMARY:Detached"))
        sync(force = true)
        val detached = events.listByCalendar("home").single { it.recurrenceId != null }
        now += 1000
        events.move(id, "work")
        events.move(detached.id, "work")
        // 第一轮：主事件的目标写好之后源预检 503 退避；分离例外的目标写好之后源 DELETE 503 退避——两行都停在仅清理态，
        // 第二轮主事件的 412 补发才有「仍在清理中的兄弟成员」可复核
        fake.beforeResponse = { req ->
            if (req.method == "GET" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + exceptionName) MockResponse().setResponseCode(503) else null
        }
        val stalled = sync()
        fake.beforeResponse = null
        fake.beforeProcessing = null
        assertEquals(2, stalled.pushRetrying)
        assertTrue(outbox.get(id)!!.isMoveCleanupOnly)
        assertTrue(outbox.get(detached.id)!!.isMoveCleanupOnly)
        // 第二轮：主事件的源 DELETE 第一次被 412 明确拒绝（请求未处理）；补发的那一次放行
        var rejected = false
        now += 120_000L
        fake.beforeProcessing = { req ->
            if (req.method == "DELETE" && req.path == home + name && !rejected) {
                rejected = true
                MockResponse().setResponseCode(412)
            } else {
                null
            }
        }
        fake.clearLog()
        val report = sync()
        fake.beforeProcessing = null
        assertTrue(rejected)
        assertTrue(report.errors.toString(), report.errors.isEmpty())
        val ownDeletes = fake.requests("DELETE").filter { it.path == home + name }
        // 单轮严格最多两次 DELETE（初发 + 一次补发），绝无第三次
        assertEquals(2, ownDeletes.size)
        val firstDelete = fake.requestLog.indexOf(ownDeletes[0])
        val secondDelete = fake.requestLog.indexOf(ownDeletes[1])
        assertTrue(firstDelete < secondDelete)
        val readsBetween = fake.requestLog.subList(firstDelete + 1, secondDelete).filter { it.method == "GET" }
        val siblingTarget = work + exceptionName
        val ownTarget = work + name
        // 兄弟成员（分离例外）的目标先复核，自有目标最后复核：自有目标 GET 是补发 DELETE 前的最后一次读取
        val (siblingAt, ownAt) = ordered(readsBetween.map { it.path }, siblingTarget, ownTarget)
        assertTrue("兄弟目标 GET 应早于自有目标 GET：$readsBetween", siblingAt < ownAt)
        assertEquals(readsBetween.last().path, ownTarget)
        assertEquals(fake.requestLog[secondDelete - 1].path, ownTarget)
        assertNull(fake.resource(home, name))
        assertNull(fake.resource(home, exceptionName))
        assertNotNull(fake.resource(work, name))
        assertNotNull(fake.resource(work, exceptionName))
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertNull(entry)
        assertEquals(SyncStatus.CLEAN, events.get(detached.id)!!.syncStatus)
    }

    @Test fun sourceDeleteInFlightTargetChangeKeepsTargetSnapshot() = test {
        init()
        edit("Local edit")
        move()
        val peer = ics("Peer edit while the source was being deleted")
        var replaced = false
        fake.beforeProcessing = { req ->
            // 源 DELETE 在途时目标副本被他端换版：事后复核读到的已不是获确认的那一版
            if (req.method == "DELETE" && req.path == home + name && !replaced) {
                replaced = true
                fake.putResource(work, name, peer)
            }
            null
        }
        fake.clearLog()
        val report = sync()
        fake.beforeProcessing = null
        assertTrue(replaced)
        assertEquals(1, report.pushConflicts)
        assertTrue(report.errors.toString(), report.errors.all { it == "远端与本地修改冲突" })
        // 源副本已删、目标已换版：不确认这次迁移，以这次读到的目标副本（路径、正文、标签）作快照落冲突，他端那一版原样保留
        assertNull(fake.resource(home, name))
        val target = checkNotNull(fake.resource(work, name))
        assertEquals(peer, target.ics)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals("源副本删除后目标副本已被改动，请核对目标日历中的副本", row.lastError)
        assertEquals(Triple(work + name, peer, target.etag), Triple(row.conflictRemoteHref, row.conflictRemoteIcs, row.conflictRemoteEtag))
    }

    @Test fun legacyCleanupWithoutFingerprintedPairingKeepsSource() = test {
        init()
        edit("Local edit")
        move()
        // 目标写好之后源预检 503 退避：行停在仅清理态，源 DELETE 从未发出（没有结果未知的请求阶段）
        fake.beforeResponse = { req ->
            if (req.method == "GET" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(outbox.get(id)!!.sourceDeleteEtag)
        // 遗留清理态：没有步骤 1 的确认记录与确认正文，行上只剩一枚目标强标签，且它没有带指纹的配对记录
        db.transaction { tx ->
            tx.exec("UPDATE sync_outbox SET confirmed_target_href = NULL, confirmed_target_ics = NULL, confirmed_target_etag = NULL WHERE event_id = ?", id)
            tx.exec("DELETE FROM sync_put_attempts WHERE event_id = ?", id)
            tx.exec("DELETE FROM sync_tag_pairs WHERE event_id = ?", id)
        }
        assertNotNull(row.etag)
        fake.beforeResponse = null
        fake.clearLog()
        now += 120_000L
        val legacySync = sync()
        assertTrue(fake.requests("DELETE").isEmpty())
        // 门禁落冲突是本轮唯一的用户可见问题
        assertEquals(legacySync.issues.toString(), 1, legacySync.issues.count { it.kind == SyncIssueKind.CONFLICT })
        assertEquals(1, legacySync.pushConflicts + legacySync.pushErrors)
        assertEquals(1, legacySync.pushConflicts + legacySync.pushErrors)
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertTrue(row.lastError.orEmpty().contains("迁移清理缺少获确认的目标版本"))
        assertNotNull(fake.resource(home, name))
        assertNotNull(fake.resource(work, name))
    }

    @Test fun remoteMatchingNewerDraftDoesNotStampOlderPendingAttempt() = test {
        init()
        edit("Draft A")
        // 稿 A 的 PUT 已被服务器处理、回执丢失：这次尝试结果未知
        fake.beforeResponse = { req -> if (req.method == "PUT") MockResponse().setResponseCode(503) else null }
        assertEquals(1, sync().pushRetrying)
        val pendingA = outbox.putAttemptsAt(id, home + name).single()
        assertTrue(pendingA.unknown)
        fake.beforeResponse = null
        // 本地继续编辑成稿 B，远端恰好也已是稿 B
        edit("Draft B")
        val tagB = fake.putResource(home, name, row.icalendarData).etag
        now += 120_000L
        fake.clearLog()
        val report = sync()
        assertTrue(report.errors.toString(), report.errors.isEmpty())
        assertEquals(SyncStatus.CLEAN, row.syncStatus)
        assertEquals(home + name, row.remoteHref)
        assertTrue(fake.requests("PUT").isEmpty())
        assertEquals(tagB, fake.resource(home, name)!!.etag)
        // 稿 A 的未决尝试没有被标成「带 B 标签的已确认」就随行收尾一并清除：B 的标签只属于 B，不能倒填给 A
        assertTrue(outbox.putAttemptsAt(id, home + name).none { it.confirmed && it.directEtag == tagB })
    }

    @Test fun settledReadSuppliesItsOwnTagAfterTargetChangedAgain() = test {
        init()
        edit("Local edit")
        // PUT 2xx 不带标签、补读的 GET 也不带标签：只能靠成对的 PROPFIND 取证
        fake.omitEtagOnPut = true
        fake.omitEtagOnGet = true
        val seenByPropfind = ics("Peer version seen by PROPFIND")
        val seenByLastGet = ics("Peer version seen by the last GET")
        var propfindTag: String? = null
        var getsAfterPropfind = 0
        fake.beforeProcessing = { req ->
            when {
                // 成对的 PROPFIND 读到另一份正文（中间观测）……（FakeRadicale 的 Depth 0 不回正文，这里手写成对响应）
                req.method == "PROPFIND" && req.path == home + name -> {
                    propfindTag = fake.putResource(home, name, seenByPropfind).etag
                    fake.omitEtagOnGet = false
                    MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml; charset=utf-8").setBody(
                        "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\" xmlns:c=\"urn:ietf:params:xml:ns:caldav\">" +
                            "<d:response><d:href>${home + name}</d:href><d:propstat><d:prop><d:getetag>\"$propfindTag\"</d:getetag>" +
                            "<c:calendar-data>${seenByPropfind.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</c:calendar-data>" +
                            "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>",
                    )
                }
                // ……最后一次补 GET 之前目标又换了一版
                req.method == "GET" && req.path == home + name && propfindTag != null && ++getsAfterPropfind == 1 -> {
                    fake.putResource(home, name, seenByLastGet)
                    null
                }
                else -> null
            }
        }
        fake.clearLog()
        val report = sync()
        fake.beforeProcessing = null
        assertNotNull(propfindTag)
        assertEquals(1, getsAfterPropfind)
        // 分叉是本轮唯一的用户可见问题（行落 CONFLICT 由冲突面板处理）
        assertEquals("远端与本地修改冲突", report.errors.first())
        // 分叉快照只取最后一次 GET 自己读到的正文与标签，不回退用 PROPFIND 成对读到的中间标签
        val last = checkNotNull(fake.resource(home, name))
        assertEquals(seenByLastGet, last.ics)
        assertNotEquals(propfindTag, last.etag)
        assertEquals(SyncStatus.CONFLICT, row.syncStatus)
        // 推送阶段写下的快照出自最后一次 GET；随后的拉取会用 REPORT 读到的同一份资源重写 CONFLICT 行的快照正文
        //（XML 解析后行尾是 LF）。这里只吸收行尾差异：内容仍是最后一次 GET 读到的那一版，而不是 PROPFIND 的中间版
        fun lf(text: String) = text.replace("\r\n", "\n")
        assertEquals(home + name, row.conflictRemoteHref)
        assertEquals(lf(seenByLastGet), lf(row.conflictRemoteIcs!!))
        assertNotEquals(lf(seenByPropfind), lf(row.conflictRemoteIcs!!))
        assertEquals(last.etag, row.conflictRemoteEtag)
    }

    /** 源 DELETE 已被服务端处理、回执却是 503：请求阶段落库，行停在仅清理态；随后退避期满。 */
    private suspend fun Fixture.sourceDeleteResultUnknown() {
        fake.beforeResponse = { req ->
            if (req.method == "DELETE" && req.path == home + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(fake.resource(home, name))
        assertNotNull(entry?.sourceDeleteEtag)
        fake.beforeResponse = null
        now += 120_000L
    }

    @Test fun unknownDeleteKeepsRecreatedSourceWhenStrongTagChanged() = test {
        init()
        val original = fake.resource(home, name)!!
        move()
        sourceDeleteResultUnknown()
        // 他端在同一字面路径放回同一份正文，强标签已是新的一枚：与「本行的 DELETE 尚未生效」无法区分，保留源
        val newTag = fake.putResource(home, name, original.ics).etag
        assertNotEquals(original.etag, newTag)
        fake.clearLog()
        val report = sync()
        assertTrue(fake.requests("DELETE").isEmpty())
        assertEquals(original.ics, fake.resource(home, name)?.ics)
        assertNotNull(fake.resource(work, name))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(newTag, row.conflictRemoteEtag)
        assertEquals(1, report.pushConflicts)
    }

    @Test fun unknownDeleteKeepsRecreatedSourceWhenBodyChangedUnderReusedTag() = test {
        init()
        // 带着编辑迁移：源副本是 V0，获确认的目标副本（也是本地正文）是 V1
        val sourceVersion = fake.resource(home, name)!!
        edit("Moved with an edit")
        move()
        sourceDeleteResultUnknown()
        // 源路径上放回的是另一份正文——恰好就是获确认的目标版本 V1——强标签却仍是原来那一枚（同标签异正文）。
        // 原强标签的配对指纹登记的是 V0：按远端正文核对配对不成立，不得回退到「与目标版本整份一致」当可接受版本续删
        val targetVersion = fake.resource(work, name)!!
        assertNotEquals(sourceVersion.ics, targetVersion.ics)
        fake.putResource(home, name, targetVersion.ics).etag = sourceVersion.etag
        fake.clearLog()
        val report = sync()
        assertTrue("同标签异正文不得续删：${fake.requests("DELETE").joinToString { it.method + " " + it.path }}", fake.requests("DELETE").isEmpty())
        assertEquals(targetVersion.ics, fake.resource(home, name)?.ics)
        assertNotNull(fake.resource(work, name))
        assertEquals(SyncStatus.ERROR, row.syncStatus)
        assertEquals(sourceVersion.etag, row.conflictRemoteEtag)
        assertEquals(1, report.pushConflicts)
    }

    @Test fun unknownSourceDeleteAfterMoveBecomesDeleteKeepsChangedBodyUnderReusedTag() = test {
        init()
        val sourceVersion = fake.resource(home, name)!!
        edit("Moved with an edit")
        move()
        sourceDeleteResultUnknown()
        val pendingTag = checkNotNull(entry?.sourceDeleteEtag)
        // MOVE 期间本行被删除：合并成 DELETE，结果未知的源 DELETE 请求随合并带了过来
        events.delete(id)
        assertEquals(pendingTag, entry?.sourceDeleteEtag)
        val targetVersion = fake.resource(work, name)!!
        assertNotEquals(sourceVersion.ics, targetVersion.ics)
        // 同标签异正文：合并分支必须按这次 GET 读到的远端正文核对，不得落到只按本地行正文的常规核验放行
        fake.putResource(home, name, targetVersion.ics).etag = sourceVersion.etag
        fake.clearLog()
        val report = sync()
        val sourceDeletes = fake.requests("DELETE").filter { it.path == home + name }
        assertTrue("合并分支不得对同标签异正文的源续删：${fake.requests("DELETE").joinToString { it.method + " " + it.path }}", sourceDeletes.isEmpty())
        assertEquals(targetVersion.ics, fake.resource(home, name)?.ics)
        assertEquals(1, report.pushConflicts)
        assertTrue(report.errors.toString(), report.errors.isNotEmpty())
        assertNotNull(row.lastError)
    }

    @Test fun unknownSourceDeleteAbsentAfterMoveBecomesDeleteLocksSourcePath() = test {
        init()
        val original = fake.resource(home, name)!!
        move()
        sourceDeleteResultUnknown()
        // MOVE 期间本行被删除：合并成 DELETE，结果未知的源 DELETE 请求随合并带了过来
        events.delete(id)
        assertNotNull(entry?.sourceDeleteEtag)
        // 本轮：源已不在（那次 DELETE 实际已生效）⇒ 记下「源已删」并清掉请求阶段；目标 DELETE 的回执未知 ⇒ 退避
        fake.beforeResponse = { req ->
            if (req.method == "DELETE" && req.path == work + name) MockResponse().setResponseCode(503) else null
        }
        assertEquals(1, sync().pushRetrying)
        assertNull(entry?.sourceDeleteEtag)
        assertTrue("源已不在时须记 source_deleted", entry?.sourceDeleted == true)
        fake.beforeResponse = null
        // 他端在源路径放回同一份正文：源缺席已获确认，墓碑不再碰源路径，只处理其余目标
        fake.putResource(home, name, original.ics)
        fake.clearLog()
        now += 120_000L
        val report = sync()
        val deletes = fake.requests("DELETE")
        assertTrue("源路径不得再发 DELETE：${deletes.joinToString { it.method + " " + it.path }}", deletes.none { it.path == home + name })
        assertEquals(listOf(work + name), deletes.map { it.path })
        assertNull(fake.resource(work, name))
        assertEquals(original.ics, fake.resource(home, name)?.ics)
        assertEquals(0, report.pushConflicts)
        assertTrue(report.errors.toString(), report.errors.isEmpty())
        assertNull(entry)
        assertNull(events.get(id))
    }
}
