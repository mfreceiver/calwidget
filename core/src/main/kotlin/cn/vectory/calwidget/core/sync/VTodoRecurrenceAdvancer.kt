package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.domain.TodoChecklist
import cn.vectory.calwidget.core.caldav.CalDavClient
import cn.vectory.calwidget.core.caldav.CalDavException
import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.VTodoEditor
import cn.vectory.calwidget.core.ical.VTodoIndex
import cn.vectory.calwidget.core.ical.VTodoRecurrenceMath
import cn.vectory.calwidget.core.ical.VTodoRecurrenceNext
import cn.vectory.calwidget.core.ical.VTodoSemantic
import cn.vectory.calwidget.core.storage.CalendarRepository
import cn.vectory.calwidget.core.storage.ResourceSyncStatus
import cn.vectory.calwidget.core.storage.SqlDatabase
import cn.vectory.calwidget.core.storage.TagPairSource
import cn.vectory.calwidget.core.storage.TodoFields
import cn.vectory.calwidget.core.storage.TodoOutboxRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRecord
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpRepository
import cn.vectory.calwidget.core.storage.TodoRecurrenceOpState
import cn.vectory.calwidget.core.storage.TodoRecord
import cn.vectory.calwidget.core.storage.TodoRepository
import java.time.Instant
import java.time.ZoneId

/** 本地完成一次重复待办的结果。 */
sealed interface CompleteRecurringResult {
    /** 已落盘归档副本与 `PENDING` 两步日志，并推进主任务到本地下一期（等待同步收敛）。 */
    data class Advanced(val op: TodoRecurrenceOpRecord, val archive: TodoRecord, val master: TodoRecord) : CompleteRecurringResult

    /** 最后一期（`COUNT = 1` 或超出 `UNTIL`）：未生成归档副本，主任务已置 COMPLETED 并保留原 `RRULE`。 */
    data class Finalized(val master: TodoRecord) : CompleteRecurringResult

    /** 被拒绝（活跃互斥、非重复、隔离、`COUNT = 0` 或含 `RECURRENCE-ID` 例外）。 */
    data class Rejected(val reason: String, val message: String) : CompleteRecurringResult
}

/** 单次远端收敛结果。 */
enum class RecurrenceConvergenceResult {
    CONVERGED_DONE,
    ARCHIVE_CONFIRMED_WAITING_MASTER,
    CONFLICT,
    RETRY_LATER,
}

/**
 * 重复待办「归档 + 推进」两步幂等协调器（docs/DESIGN.md §13.4 第 3 节）。
 *
 * - 本地发起时冻结 `origin_calendar_id`、`master_uid/href/etag/generation`、`origin_rrule`、
 *   `expected_next_due/rrule` 与 `archive_content_fp`；
 * - 活跃日志（`state != DONE`）期间拒绝再次完成、硬删、跨集合 `MOVE` 与 `RRULE`/`COUNT` 改写；
 * - 远端归档 `PUT If-None-Match: *` 命中 `412` 或 `403 no-uid-conflict` 时按确定性 UID 回查并忽略易变时间比对语义；
 * - 远端主任务 `PUT 412` 时**仅当**远端同时匹配 `expected_next_due` 与 `expected_next_rrule` 才判为已收敛，
 *   绝不把用户手工改期误判为完成。
 */
class VTodoRecurrenceAdvancer(
    private val db: SqlDatabase,
    private val calendars: CalendarRepository = CalendarRepository(db),
    private val todos: TodoRepository = TodoRepository(db),
    private val outbox: TodoOutboxRepository = TodoOutboxRepository(db),
    private val recurrenceOps: TodoRecurrenceOpRepository = TodoRecurrenceOpRepository(db),
    private val editor: VTodoEditor = VTodoEditor(),
) {
    /** 本地发起一次重复待办完成（互斥保护 + 冻结版本）。 */
    fun completeRecurring(
        masterTodoId: String,
        completedAt: Instant = Instant.now(),
        systemZone: ZoneId = ZoneId.systemDefault(),
        expectedIcalendarData: String? = null,
        expectedCalendarId: String? = null,
    ): CompleteRecurringResult {
        val master = todos.get(masterTodoId)
            ?: return CompleteRecurringResult.Rejected("NOT_FOUND", "待办不存在")
        if ((expectedIcalendarData != null && master.icalendarData != expectedIcalendarData) ||
            (expectedCalendarId != null && master.calendarId != expectedCalendarId)
        ) {
            return CompleteRecurringResult.Rejected("STALE", "待办已发生变化，请刷新后重试")
        }
        if (master.isQuarantined) {
            return CompleteRecurringResult.Rejected(master.quarantineReason ?: "READ_ONLY", "待办只读，禁止完成推进")
        }
        val uid = master.uid?.takeIf { it.isNotBlank() }
            ?: return CompleteRecurringResult.Rejected("MISSING_UID", "缺少 UID，禁止完成推进")
        if (recurrenceOps.hasActiveOp(master.id)) {
            return CompleteRecurringResult.Rejected("ACTIVE_OP_EXISTS", "该重复待办有未收敛的推进操作，请先等待同步或处理冲突")
        }
        val cal = calendars.get(master.calendarId)
            ?: return CompleteRecurringResult.Rejected("CALENDAR_MISSING", "所属集合不存在")
        val originRrule = master.rrule?.takeIf { it.isNotBlank() }
            ?: return CompleteRecurringResult.Rejected("NOT_RECURRING", "非重复待办")

        return when (val result = VTodoRecurrenceMath.advance(master.icalendarData, uid, completedAt, systemZone, TodoChecklist::reset)) {
            is VTodoRecurrenceNext.Rejected -> CompleteRecurringResult.Rejected(result.reason, result.message)
            is VTodoRecurrenceNext.Finalized -> {
                val index = editor.index(result.masterIcs, uid, systemZone)
                val updated = todos.updateLocal(
                    id = master.id,
                    icalendarData = result.masterIcs,
                    fields = index.toTodoFields(),
                    rruleChanged = false,
                    expectedIcalendarData = master.icalendarData,
                    expectedCalendarId = master.calendarId,
                )
                CompleteRecurringResult.Finalized(updated)
            }
            is VTodoRecurrenceNext.Advanced -> {
                val (archiveUid, archiveHref) = VTodoSemantic.archiveUidAndHref(cal.remoteUrl, uid, result.slotKey)
                // 把归档副本的 UID 改写成确定性 archiveUid，保证跨端幂等
                val archiveIcs = rewriteVTodoUid(result.archiveIcs, result.archiveUid, archiveUid)
                val archiveIndex = editor.index(archiveIcs, archiveUid, systemZone)
                val archiveFp = editor.representationFingerprint(archiveIcs)
                val masterIndex = editor.index(result.masterIcs, uid, systemZone)
                val (archive, updatedMaster, op) = todos.commitRecurringAdvanceAtomically(
                    masterId = master.id,
                    archiveUid = archiveUid,
                    archiveHref = archiveHref,
                    archiveIcs = archiveIcs,
                    archiveFields = archiveIndex.toTodoFields(),
                    archiveFp = archiveFp,
                    masterIcs = result.masterIcs,
                    masterFields = masterIndex.toTodoFields(),
                    slotKey = result.slotKey,
                    originCalendarId = master.calendarId,
                    masterUid = uid,
                    masterHref = master.remoteHref,
                    masterEtag = master.etag,
                    originRrule = originRrule,
                    expectedNextDue = result.expectedNextDue,
                    expectedNextRrule = result.expectedNextRrule,
                    expectedMasterIcalendarData = master.icalendarData,
                    expectedCalendarId = master.calendarId,
                )
                CompleteRecurringResult.Advanced(
                    op = op,
                    archive = archive,
                    master = updatedMaster,
                )
            }
        }
    }

    /** 远端执行单条活跃 `todo_recurrence_ops` 日志的两步收敛。 */
    suspend fun reconcileRemoteOp(
        client: CalDavClient,
        op: TodoRecurrenceOpRecord,
        systemZone: ZoneId = ZoneId.systemDefault(),
        calendarAllowed: (String) -> Boolean = { true },
    ): RecurrenceConvergenceResult {
        if (op.state == TodoRecurrenceOpState.DONE) return RecurrenceConvergenceResult.CONVERGED_DONE

        // 若已处于 CONFLICT 且未由用户显式消解，不再盲目重推
        if (op.state == TodoRecurrenceOpState.CONFLICT) return RecurrenceConvergenceResult.CONFLICT

        var current = op
        // Step 1: 确认归档副本在远端已幂等落盘
        if (current.state == TodoRecurrenceOpState.PENDING) {
            val step1 = confirmArchiveRemote(client, current, systemZone, calendarAllowed)
            if (step1 != RecurrenceConvergenceResult.ARCHIVE_CONFIRMED_WAITING_MASTER) return step1
            current = recurrenceOps.get(current.masterTodoId, current.slotKey) ?: return RecurrenceConvergenceResult.RETRY_LATER
        }

        // Step 2: 确认主任务推进已在远端收敛
        if (current.state == TodoRecurrenceOpState.ARCHIVE_CONFIRMED) {
            val step2 = confirmMasterRemote(client, current, systemZone, calendarAllowed)
            if (step2 != RecurrenceConvergenceResult.CONVERGED_DONE) return step2
            current = recurrenceOps.get(current.masterTodoId, current.slotKey) ?: return RecurrenceConvergenceResult.CONVERGED_DONE
        }

        if (current.state == TodoRecurrenceOpState.MASTER_CONFIRMED) {
            recurrenceOps.markDone(current.masterTodoId, current.slotKey)
        }
        return RecurrenceConvergenceResult.CONVERGED_DONE
    }

    private suspend fun confirmArchiveRemote(
        client: CalDavClient,
        op: TodoRecurrenceOpRecord,
        systemZone: ZoneId,
        calendarAllowed: (String) -> Boolean,
    ): RecurrenceConvergenceResult {
        val archive = op.archiveTodoId?.let(todos::get)
            ?: todos.getByHref(op.originCalendarId, op.archiveHref)
        val archiveUrl = HrefNormalizer.toUrl(client.serverUrl, op.archiveHref)
            ?: return failConflict(op, "归档路径无法解析为合法 URL")

        // 若归档行已经在远端确认 CLEAN，直接推进操作日志
        if (archive != null && archive.syncStatus == ResourceSyncStatus.CLEAN && !archive.remoteHref.isNullOrBlank()) {
            recurrenceOps.markArchiveConfirmed(
                masterTodoId = op.masterTodoId,
                slotKey = op.slotKey,
                archiveTodoId = archive.id,
                archiveEtag = archive.etag,
                archiveContentFp = op.archiveContentFp ?: editor.representationFingerprint(archive.icalendarData),
            )
            return RecurrenceConvergenceResult.ARCHIVE_CONFIRMED_WAITING_MASTER
        }

        val body = archive?.icalendarData ?: return failConflict(op, "本地缺少归档副本原文")
        if (!canSend(op, calendarAllowed)) return RecurrenceConvergenceResult.RETRY_LATER
        val response = try {
            client.put(archiveUrl, body, contentType = ICAL_CONTENT_TYPE, ifNoneMatchAny = true)
        } catch (e: CalDavException) {
            return RecurrenceConvergenceResult.RETRY_LATER
        }

        return when {
            response.code in 200..299 && response.code != HTTP_ACCEPTED -> {
                val etag = EtagNormalizer.forStorage(response.header("ETag"))
                val fp = if (EtagNormalizer.strongToken(etag) != null) editor.representationFingerprint(body) else null
                if (archive.id.isNotBlank()) {
                    outbox.get(archive.id)?.let { aOp ->
                        todos.settlePushSuccess(archive.id, aOp.generation, archive.version, op.originCalendarId, op.archiveHref, etag, fp, TagPairSource.PUT)
                    }
                }
                recurrenceOps.markArchiveConfirmed(op.masterTodoId, op.slotKey, archive.id, etag, fp ?: op.archiveContentFp)
                RecurrenceConvergenceResult.ARCHIVE_CONFIRMED_WAITING_MASTER
            }
            response.code == HTTP_ACCEPTED -> RecurrenceConvergenceResult.RETRY_LATER
            response.code == HTTP_PRECONDITION_FAILED || isNoUidConflict(response.code, response.body) -> {
                val resolvedUrl = if (response.code == HTTP_PRECONDITION_FAILED) {
                    archiveUrl
                } else {
                    locateArchiveHrefByUid(client, op.originCalendarId, op.archiveUid)
                        ?.let { HrefNormalizer.toUrl(client.serverUrl, it) }
                        ?: return failConflict(op, "403 no-uid-conflict 且无法按 UID 定位既有归档副本")
                }
                val check = try {
                    client.get(resolvedUrl)
                } catch (_: CalDavException) {
                    return RecurrenceConvergenceResult.RETRY_LATER
                }
                if (check.code !in 200..299) {
                    return if (check.code in 500..599) RecurrenceConvergenceResult.RETRY_LATER
                    else failConflict(op, "回查已有归档失败：HTTP ${check.code}")
                }
                val same = VTodoSemantic.equal(check.body, body, op.archiveUid, systemZone, ignoreVolatile = true)
                if (!same) {
                    return failConflict(op, "归档副本已存在且内容分叉，保留远端副本")
                }
                val remoteEtag = EtagNormalizer.forStorage(check.header("ETag"))
                val remoteFp = if (EtagNormalizer.strongToken(remoteEtag) != null) editor.representationFingerprint(check.body) else null
                val remoteHref = HrefNormalizer.canonicalize(check.finalUrl ?: resolvedUrl, client.serverUrl) ?: op.archiveHref
                outbox.get(archive.id)?.let { aOp ->
                    todos.settlePushSuccess(archive.id, aOp.generation, archive.version, op.originCalendarId, remoteHref, remoteEtag, remoteFp, TagPairSource.GET)
                }
                recurrenceOps.markArchiveConfirmed(op.masterTodoId, op.slotKey, archive.id, remoteEtag, remoteFp ?: op.archiveContentFp)
                RecurrenceConvergenceResult.ARCHIVE_CONFIRMED_WAITING_MASTER
            }
            response.code in 500..599 || response.code == HTTP_REQUEST_TIMEOUT || response.code == HTTP_TOO_MANY_REQUESTS ->
                RecurrenceConvergenceResult.RETRY_LATER
            else -> failConflict(op, "归档写入失败：HTTP ${response.code}")
        }
    }

    private suspend fun confirmMasterRemote(
        client: CalDavClient,
        op: TodoRecurrenceOpRecord,
        systemZone: ZoneId,
        calendarAllowed: (String) -> Boolean,
    ): RecurrenceConvergenceResult {
        val master = todos.get(op.masterTodoId)
            ?: return failConflict(op, "主任务已被删除，保留归档核对记录")
        val masterHref = op.masterHref ?: master.remoteHref
            ?: return failConflict(op, "主任务缺少远端路径")
        val masterUrl = HrefNormalizer.toUrl(client.serverUrl, masterHref)
            ?: return failConflict(op, "主任务路径无法解析为合法 URL")

        // 先检测本地是否已经无待推 outbox（已同步 CLEAN）
        val masterOp = outbox.get(master.id)
        if (masterOp == null && master.syncStatus == ResourceSyncStatus.CLEAN) {
            // 仍须核实远端不是被删除或被他端改期
            val check = try {
                client.get(masterUrl)
            } catch (_: CalDavException) {
                return RecurrenceConvergenceResult.RETRY_LATER
            }
            if (check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE) {
                return failConflict(op, "归档已成功，但主任务已在远端删除")
            }
            if (check.code !in 200..299) return RecurrenceConvergenceResult.RETRY_LATER
            val matched = VTodoRecurrenceMath.matchesExpectedNext(
                remoteIcs = check.body,
                uid = op.masterUid,
                expectedNextDue = op.expectedNextDue,
                expectedNextRrule = op.expectedNextRrule,
                systemZone = systemZone,
            )
            return if (matched) {
                recurrenceOps.markMasterConfirmed(op.masterTodoId, op.slotKey)
                recurrenceOps.markDone(op.masterTodoId, op.slotKey)
                RecurrenceConvergenceResult.CONVERGED_DONE
            } else {
                failConflict(op, "归档已成功，但远端主任务与预期下一期不一致（可能被他端改期）")
            }
        }

        val strongEtag = EtagNormalizer.strongToken(op.masterEtag ?: master.etag)
        if (strongEtag == null) {
            val probe = try {
                client.get(masterUrl)
            } catch (_: CalDavException) {
                return RecurrenceConvergenceResult.RETRY_LATER
            }
            if (probe.code == HTTP_NOT_FOUND || probe.code == HTTP_GONE) {
                return failConflict(op, "归档已成功，但主任务已在远端删除")
            }
            if (probe.code !in 200..299) return RecurrenceConvergenceResult.RETRY_LATER
            if (VTodoRecurrenceMath.matchesExpectedNext(probe.body, op.masterUid, op.expectedNextDue, op.expectedNextRrule, systemZone)) {
                val remoteEtag = EtagNormalizer.forStorage(probe.header("ETag"))
                val remoteFp = if (EtagNormalizer.strongToken(remoteEtag) != null) editor.representationFingerprint(probe.body) else null
                settleMasterPreservingLaterEdits(op, master, masterHref, masterOp, remoteEtag, remoteFp, probe.body, TagPairSource.GET, systemZone)
                recurrenceOps.markMasterConfirmed(op.masterTodoId, op.slotKey)
                recurrenceOps.markDone(op.masterTodoId, op.slotKey)
                return RecurrenceConvergenceResult.CONVERGED_DONE
            }
            return failConflict(op, "归档已成功，但缺少强 ETag 且远端主任务与预期下一期不一致")
        }

        if (!canSend(op, calendarAllowed)) return RecurrenceConvergenceResult.RETRY_LATER
        val put = try {
            client.put(masterUrl, master.icalendarData, contentType = ICAL_CONTENT_TYPE, ifMatchEtag = strongEtag)
        } catch (_: CalDavException) {
            return RecurrenceConvergenceResult.RETRY_LATER
        }

        return when {
            put.code in 200..299 && put.code != HTTP_ACCEPTED -> {
                val etag = EtagNormalizer.forStorage(put.header("ETag"))
                val fp = if (EtagNormalizer.strongToken(etag) != null) editor.representationFingerprint(master.icalendarData) else null
                settleMasterPreservingLaterEdits(op, master, masterHref, masterOp, etag, fp, master.icalendarData, TagPairSource.PUT, systemZone)
                recurrenceOps.markMasterConfirmed(op.masterTodoId, op.slotKey)
                recurrenceOps.markDone(op.masterTodoId, op.slotKey)
                RecurrenceConvergenceResult.CONVERGED_DONE
            }
            put.code == HTTP_ACCEPTED -> RecurrenceConvergenceResult.RETRY_LATER
            put.code == HTTP_NOT_FOUND || put.code == HTTP_GONE -> {
                failConflict(op, "归档已成功，但主任务已在远端删除")
            }
            put.code == HTTP_PRECONDITION_FAILED -> {
                val check = try {
                    client.get(masterUrl)
                } catch (_: CalDavException) {
                    return RecurrenceConvergenceResult.RETRY_LATER
                }
                if (check.code == HTTP_NOT_FOUND || check.code == HTTP_GONE) {
                    return failConflict(op, "归档已成功，但主任务已在远端删除")
                }
                if (check.code !in 200..299) return RecurrenceConvergenceResult.RETRY_LATER
                // 关键：仅当同时匹配 expected_next_due 与 expected_next_rrule 才判为他端已完成该期
                if (VTodoRecurrenceMath.matchesExpectedNext(check.body, op.masterUid, op.expectedNextDue, op.expectedNextRrule, systemZone)) {
                    val remoteEtag = EtagNormalizer.forStorage(check.header("ETag"))
                    val remoteFp = if (EtagNormalizer.strongToken(remoteEtag) != null) editor.representationFingerprint(check.body) else null
                    settleMasterPreservingLaterEdits(op, master, masterHref, masterOp, remoteEtag, remoteFp, check.body, TagPairSource.GET, systemZone)
                    recurrenceOps.markMasterConfirmed(op.masterTodoId, op.slotKey)
                    recurrenceOps.markDone(op.masterTodoId, op.slotKey)
                    RecurrenceConvergenceResult.CONVERGED_DONE
                } else {
                    failConflict(op, "主任务 412 冲突：远端未匹配预期下一期（禁止吞掉手工改期）")
                }
            }
            put.code in 500..599 || put.code == HTTP_REQUEST_TIMEOUT || put.code == HTTP_TOO_MANY_REQUESTS ->
                RecurrenceConvergenceResult.RETRY_LATER
            else -> failConflict(op, "主任务推进写入失败：HTTP ${put.code}")
        }
    }

    /** 每次发包前重读两端和清单；待核验的清单保持操作日志与 outbox 原样。 */
    private fun canSend(op: TodoRecurrenceOpRecord, calendarAllowed: (String) -> Boolean): Boolean {
        val current = recurrenceOps.get(op.masterTodoId, op.slotKey) ?: return false
        if (current.state != op.state) return false
        val master = todos.get(op.masterTodoId) ?: return false
        val archive = op.archiveTodoId?.let(todos::get) ?: todos.getByHref(op.originCalendarId, op.archiveHref) ?: return false
        if (listOf(master, archive).any {
                it.calendarId != op.originCalendarId || it.isDeleted || it.isQuarantined ||
                    it.syncStatus == ResourceSyncStatus.CONFLICT || it.syncStatus == ResourceSyncStatus.ERROR
            }) return false
        val cal = calendars.get(op.originCalendarId) ?: return false
        if (!calendarAllowed(cal.id) || !cal.canWriteTodo(newTask = false)) return false
        return db.query(
            "SELECT 1 FROM todo_list_ops WHERE account_id = ? AND (calendar_id = ? OR remote_url = ?) LIMIT 1",
            cal.accountId, cal.id, cal.remoteUrl,
        ) { it.long(0) }.isEmpty()
    }

    private suspend fun locateArchiveHrefByUid(client: CalDavClient, calendarId: String, archiveUid: String): String? {
        val cal = calendars.get(calendarId) ?: return null
        val calUrl = HrefNormalizer.toUrl(client.serverUrl, cal.remoteUrl) ?: return null
        val escapedUid = archiveUid.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val queryBody = """<?xml version="1.0" encoding="utf-8"?><c:calendar-query xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:prop><d:getetag/></d:prop><c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VTODO"><c:prop-filter name="UID"><c:text-match collation="i;octet">$escapedUid</c:text-match></c:prop-filter></c:comp-filter></c:comp-filter></c:filter></c:calendar-query>"""
        val resp = try {
            client.report(calUrl, queryBody, depth = 1)
        } catch (_: CalDavException) {
            return null
        }
        if (resp.code !in 200..299) return null
        val parsed = try {
            SyncDavReader.readReport(resp.body)
        } catch (_: SyncProtocolException) {
            return null
        }
        val firstHref = parsed.items.firstOrNull { it.statusCode == null || it.statusCode in 200..299 }?.href ?: return null
        return HrefNormalizer.canonicalize(firstHref, resp.finalUrl ?: calUrl)
    }

    /**
     * P1-2：结算主任务推进时严格核对冻结的 `op.masterGeneration` 与远端正文语义：
     * 若当前 outbox 世代已变或本地正文含未上传修改（如普通字段编辑），传 `expectedVersion = -1`
     * 仅更新 ETag/配对并保留 `MODIFIED_LOCAL`，严禁把未上传编辑误标为 `CLEAN`。
     */
    private fun settleMasterPreservingLaterEdits(
        op: TodoRecurrenceOpRecord,
        master: TodoRecord,
        masterHref: String,
        masterOp: cn.vectory.calwidget.core.storage.TodoOutboxRecord?,
        remoteEtag: String?,
        remoteFp: String?,
        remoteBody: String,
        source: TagPairSource,
        zone: ZoneId,
    ) {
        if (masterOp == null) return
        val sameFrozenGen = masterOp.generation == op.masterGeneration
        val sameBody = VTodoSemantic.equal(remoteBody, master.icalendarData, op.masterUid, zone, ignoreVolatile = false)
        val expectedVer = if (sameFrozenGen && sameBody) master.version else -1
        todos.settlePushSuccess(
            id = master.id,
            expectedGeneration = masterOp.generation,
            expectedVersion = expectedVer,
            calendarId = op.originCalendarId,
            remoteHref = masterHref,
            etag = remoteEtag,
            contentFp = remoteFp,
            source = source,
        )
    }

    private fun failConflict(op: TodoRecurrenceOpRecord, message: String): RecurrenceConvergenceResult {
        recurrenceOps.markConflict(op.masterTodoId, op.slotKey, message)
        return RecurrenceConvergenceResult.CONFLICT
    }

    private fun isNoUidConflict(status: Int, body: String): Boolean =
        status == HTTP_FORBIDDEN && body.contains("no-uid-conflict", ignoreCase = true)

    private fun TodoRecurrenceOpRepository.markArchiveConfirmedOrKeepPending(op: TodoRecurrenceOpRecord, archiveId: String) {
        db.transaction { tx ->
            tx.exec(
                "UPDATE todo_recurrence_ops SET archive_todo_id = ? WHERE master_todo_id = ? AND slot_key = ? AND archive_todo_id IS NULL",
                archiveId,
                op.masterTodoId,
                op.slotKey,
            )
        }
    }

    private fun rewriteVTodoUid(ics: String, oldUid: String, newUid: String): String {
        if (oldUid == newUid) return ics
        val lineBreak = if (ics.contains("\r\n")) "\r\n" else "\n"
        var replaced = false
        val lines = ics.split(Regex("\r\n|\n|\r")).map { line ->
            if (!replaced && line.startsWith("UID:", ignoreCase = true)) {
                replaced = true
                "UID:$newUid"
            } else {
                line
            }
        }
        return lines.joinToString(lineBreak)
    }

    companion object {
        private const val ICAL_CONTENT_TYPE = "text/calendar; charset=utf-8"
        private const val HTTP_ACCEPTED = 202
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_REQUEST_TIMEOUT = 408
        private const val HTTP_GONE = 410
        private const val HTTP_PRECONDITION_FAILED = 412
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}

/** 将 [VTodoIndex] 投影为 [TodoFields]（`core.sync` 依赖 `core.ical` 与 `core.storage`，保持单向分层）。 */
fun VTodoIndex.toTodoFields(): TodoFields = TodoFields(
    summary = summary,
    description = description,
    status = status ?: "NEEDS-ACTION",
    percentComplete = percentComplete,
    priority = priority ?: 0,
    dtstartIsAllDay = hasDtStart && dueIsAllDay && startEpochMs != null && duration == null && !hasDue,
    dtstartEpochMs = startEpochMs,
    dtstartDate = if (hasDtStart && dueIsAllDay && dueDate != null && !hasDue) dueDate else null,
    durationSpec = duration,
    dueIsAllDay = dueIsAllDay,
    dueEpochMs = if (hasDue) effectiveDueEpochMs else null,
    dueDate = dueDate,
    effectiveDueEpochMs = effectiveDueEpochMs,
    timezoneId = timezoneId,
    isFloating = isFloating,
    completedAtMs = completedAtEpochMs,
    parentUid = parentUid,
    rrule = rrule,
    reminderMinutes = reminderMinutes,
)
