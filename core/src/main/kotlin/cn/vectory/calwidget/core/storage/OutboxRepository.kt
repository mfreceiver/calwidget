package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.sync.SeriesRemovalBlock
import java.time.ZoneId
import java.util.PriorityQueue

/** 一次新的本地操作意图（尚未与 outbox 既有条目合并）。 */
sealed interface NewOp {
    /** 尚未上传的新事件（或冲突后以新资源重新创建）：PUT 到 [calendarId]/[href]，`If-None-Match: *`。 */
    data class Create(val calendarId: String, val href: String) : NewOp

    /**
     * 修改已存在的远端事件：PUT 到 [targetCalendarId]；[href] 为 null 表示「沿用事件行当前的 remote_href」。
     * [targetCalendarId] 与事件当前日历不同 ⇒ 跨日历移动。
     */
    data class Update(val targetCalendarId: String, val href: String? = null) : NewOp

    /** 删除远端事件：以 [remoteHref]/[etag]（null 时取事件行当前值）执行 DELETE。 */
    data class Delete(val remoteHref: String? = null, val etag: String? = null) : NewOp
}

/**
 * `sync_outbox` 仓储。合并语义（[merge]）逐行实现 docs/DESIGN.md §4.2 的状态机；[event] 必须传入「本次操作发生之前」的事件行，
 * 因为 MOVE 的 old_* 与 DELETE 的 old_* 都取自该状态。
 */
class OutboxRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val removalGuards = SeriesRemovalGuards()

    /** 到期待推送条目。写入优先；同级按原入队时间。 */
    fun listDue(nowMs: Long): List<OutboxEntry> = db.transaction { tx ->
        tx.query("$SELECT_OUTBOX WHERE next_attempt_at_ms IS NULL OR next_attempt_at_ms <= ? ORDER BY op_kind = 'DELETE', created_at_ms, id", nowMs) { it.toOutboxEntry() }
    }

    internal fun pushOrder(entries: List<OutboxEntry>): List<OutboxEntry> = db.transaction { tx ->
        if (entries.isEmpty()) return@transaction entries
        val weights = entries.associate { entry ->
            entry.eventId to when {
                entry.opKind != OutboxOpKind.DELETE -> 0
                tx.selectEventById(entry.eventId)?.let(removalGuards::isMasterResource) == true -> 1
                else -> 2
            }
        }
        val priority = compareBy<OutboxEntry>({ weights.getValue(it.eventId) }, { it.createdAtMs }, { it.id })
        val byEvent = entries.associateBy { it.eventId }
        val dependents = mutableMapOf<String, MutableList<OutboxEntry>>()
        val remaining = mutableMapOf<String, Int>()
        val edges = tx.query("SELECT DISTINCT event_id, master_event_id FROM series_removal_guards") {
            it.string(0) to it.string(1)
        }
        for ((eventId, masterId) in edges) {
            val entry = byEvent[eventId] ?: continue
            if (masterId == eventId || masterId !in byEvent) continue
            dependents.getOrPut(masterId) { mutableListOf() } += entry
            remaining[eventId] = (remaining[eventId] ?: 0) + 1
        }
        val ready = PriorityQueue(priority)
        ready.addAll(entries.filter { it.eventId !in remaining })
        val ordered = mutableListOf<OutboxEntry>()
        while (ready.isNotEmpty()) {
            val entry = ready.remove()
            ordered += entry
            for (dependent in dependents[entry.eventId].orEmpty()) {
                val count = remaining.getValue(dependent.eventId) - 1
                remaining[dependent.eventId] = count
                if (count == 0) ready += dependent
            }
        }
        // 循环依赖仍交给发送前的重验记录阻塞原因。
        ordered + entries.filter { (remaining[it.eventId] ?: 0) > 0 }.sortedWith(priority)
    }

    internal fun pushReadiness(entry: OutboxEntry, event: Event, zone: ZoneId): PushReadiness = db.transaction { tx ->
        if (tx.selectOutbox(entry.eventId) != entry || tx.selectEventById(entry.eventId) != event) {
            return@transaction PushReadiness.Stale
        }
        removalGuards.readiness(tx, entry, event, zone)
    }

    internal fun recordBlocked(entry: OutboxEntry, reason: String) {
        db.transaction { tx ->
            if (tx.selectOutbox(entry.eventId) == entry) {
                tx.exec("UPDATE sync_outbox SET last_error = ? WHERE event_id = ?", reason, entry.eventId)
            }
        }
    }

    /**
     * 每一次真实发出的 PUT 在发送前各自留痕（[PutSubmission]）：同一事务内重读 outbox 条目与事件行（操作世代、路径、行版本）、
     * 请求条件与待发原文，保存唯一尝试号后返回；调用方在收到响应后按尝试号回写结果——
     * - 2xx：[confirmPutSubmission]（在任何后续补读或可能失败的步骤之前）；
     * - 412 / 404 / 410 / 其它明确拒绝的终局响应：[rejectPutSubmission]；
     * - 网络失败 / 5xx / 进程消失：保持未知。
     * 每次发送都是新的一次尝试：被替换掉的旧尝试留在 `sync_put_attempts` 里（结果不改写），不再转存为重建基线。
     * 返回 null 表示 outbox 条目或事件行在发送前已变（本次不发）。
     */
    internal fun beginPut(
        entry: OutboxEntry, event: Event, href: String, condKind: PutCondition = PutCondition.NONE, condEtag: String? = null,
    ): PutSubmission? = db.transaction { tx ->
        if (tx.selectOutbox(entry.eventId) != entry || tx.selectEventById(entry.eventId) != event) return@transaction null
        tx.insertPutAttempt(entry, event, href, condKind, condEtag, PutResult.UNKNOWN, directEtag = null, nowMs = clock())
            ?.also { tx.projectPutSubmission(entry.eventId, it) }
    }

    /**
     * 这次 PUT 的 2xx 已到达：按尝试号把结果记为「已确认」，并把响应自带的 ETag 原样保存。
     * 只对仍是未知的尝试生效——迟到的结果不会改写已确认或被拒的记录，更不会写到新的一次尝试上。
     * 留痕可能已随路径转交给另一条行（在途写入落盘后本地已转向的墓碑）：结果按尝试号落到它现在所属的行上。
     */
    internal fun confirmPutSubmission(eventId: String, submitted: PutSubmission, directEtag: String?) {
        val attemptNo = submitted.attemptNo ?: return
        db.transaction { tx ->
            tx.exec(
                "UPDATE sync_put_attempts SET result = ?, direct_etag = ? WHERE attempt_no = ? AND result = ?",
                PutResult.CONFIRMED.name, directEtag, attemptNo, PutResult.UNKNOWN.name,
            )
            tx.reprojectAfterResultChange(eventId, attemptNo)
        }
    }

    /**
     * 2xx 响应没带 ETag 的确认：把随后按整份正文核验过的服务器强标签 [strongEtag]（已规范化、非弱校验）补到这次尝试上
     * （只补仍是「已确认」且标签为空的记录）。没有标签的确认记录只能按正文作证据；补上之后它才能参与「读回的标签必须仍是本行确认的那一个」的核对。
     */
    internal fun bindConfirmedEtag(eventId: String, submitted: PutSubmission, strongEtag: String) {
        val attemptNo = submitted.attemptNo ?: return
        val strong = strongEtag.trim()
        if (strong.isEmpty() || strong.startsWith("W/") || strong.startsWith("w/")) return
        db.transaction { tx ->
            tx.exec(
                "UPDATE sync_put_attempts SET direct_etag = ? WHERE attempt_no = ? AND result = ? AND direct_etag IS NULL",
                strong, attemptNo, PutResult.CONFIRMED.name,
            )
            tx.reprojectAfterResultChange(eventId, attemptNo)
        }
    }

    /** 本行「已确认」的提交（该次写入的 2xx 已持久化，最近一次）：认领新目标、删除授权、基线转存都只认它。 */
    internal fun putSubmission(eventId: String): PutSubmission? = db.transaction { it.selectPutSubmission(eventId) }

    /** 本行「未拒」（已确认或结果未知）的提交（最近一次）：只回答「是否可能已经在服务器上」。 */
    internal fun putSubmissionUnrejected(eventId: String): PutSubmission? = db.transaction { it.selectUnrejectedPutSubmission(eventId) }

    /**
     * 未决操作世代 [generation] 内结果仍未知的那次提交（最近一次）：它可能已经在服务器上。
     * 它不是归属证据（不能凭它认领新目标、覆盖或删除），只用于只读探测与绑定路径上的按值恢复。
     */
    internal fun pendingPutSubmission(eventId: String, generation: Long): PutSubmission? =
        db.transaction { it.selectPendingPutSubmission(eventId, generation) }

    /** 本行全部未知尝试（任意世代，最近在前）：只读探测待办的来源。 */
    internal fun pendingPutSubmissions(eventId: String): List<PutSubmission> = db.transaction { it.selectPendingPutSubmissions(eventId) }

    /** 最近一次尝试（任意状态）：只用于识别「步骤 1 失败残留」，不是证据。 */
    internal fun putSubmissionRecord(eventId: String): PutSubmission? = db.transaction { it.selectPutSubmissionRecord(eventId) }

    /** 本行在字面路径 [href] 上发过的已确认与未知尝试（已确认在前，各自最近在前）：调用方按整份正文比对后决定证据种类。 */
    internal fun putAttemptsAt(eventId: String, href: String): List<PutSubmission> = db.transaction { it.selectPutAttemptsAt(eventId, href) }

    /** 本行在字面路径 [href] 上每一次真实发出的 PUT，按发出顺序，含被拒的（留痕核对用，不是证据）。 */
    internal fun putAttemptLog(eventId: String, href: String): List<PutSubmission> = db.transaction { it.selectPutAttemptLog(eventId, href) }

    /**
     * 本次发出的提交被服务器明确拒绝（PUT 返回 412 / 404 / 410 / 永久 4xx）：按尝试号记为「被拒」。
     * 被拒记录只用于定位失败残留，不再是证据；一次被拒不证明更早的未知尝试没有落盘，那些尝试各自保持未知。
     */
    internal fun rejectPutSubmission(eventId: String, submitted: PutSubmission) {
        val attemptNo = submitted.attemptNo ?: return
        db.transaction { tx ->
            tx.exec(
                "UPDATE sync_put_attempts SET result = ? WHERE attempt_no = ? AND result = ?",
                PutResult.REJECTED.name, attemptNo, PutResult.UNKNOWN.name,
            )
            tx.reprojectAfterResultChange(eventId, attemptNo)
        }
    }

    /**
     * 同 UID 的兄弟行（主事件与同事务共迁的分离 `RECURRENCE-ID` 例外）在目标日历的写入是否尚未获确认。
     * - 本行是 `MOVE`：兄弟有未确认 `MOVE`（`target_href` 非空且源日历相同）或步骤 1 `ERROR`（`calendarId == targetCalendarId` 且 `remote_href != sub.href`）；
     * - 本行是 `DELETE`（如系列还原生成在中间日历的副本墓碑）：同 UID 兄弟仍有待确认迁移离开该日历（`oldCalendarId == targetCalendarId` 或源 `remote_href` 归属于该源日历且目标写入未确认 / 步骤 1 `ERROR`）。
     *
     * 为 true 时本行的源清理或副本墓碑删除必须暂缓，避免远端系列撕裂在两个日历。事务只读。
     */
    internal fun siblingTargetPutPending(eventId: String): Boolean = db.transaction { tx ->
        val me = tx.selectEventById(eventId) ?: return@transaction false
        val mine = tx.selectOutbox(eventId) ?: return@transaction false
        val expectedSourceCal = when (mine.opKind) {
            OutboxOpKind.MOVE -> mine.oldCalendarId
            OutboxOpKind.DELETE -> mine.targetCalendarId
            else -> return@transaction false
        }
        val expectedSource = expectedSourceCal?.let(tx::selectCalendarById)
        tx.selectEvents("uid = ? AND id != ? AND deleted_at_ms IS NULL", arrayOf(me.uid, me.id)).any { sib ->
            val queued = tx.selectOutbox(sib.id)
            val movePending = queued?.opKind == OutboxOpKind.MOVE && queued.targetHref != null && queued.oldCalendarId == expectedSourceCal
            val failedStep1 = sib.syncStatus == SyncStatus.ERROR &&
                when (mine.opKind) {
                    OutboxOpKind.DELETE -> sib.calendarId != expectedSourceCal &&
                        expectedSource != null && sib.remoteHref != null && calendarOwnsHref(expectedSource.remoteUrl, sib.remoteHref)
                    OutboxOpKind.MOVE -> sib.calendarId == mine.targetCalendarId
                    OutboxOpKind.CREATE, OutboxOpKind.UPDATE -> false
                } &&
                tx.selectPutSubmissionRecord(sib.id)?.let { sub -> sib.remoteHref != null && sib.remoteHref != sub.href } == true
            movePending || failedStep1
        }
    }

    /**
     * 同 UID 的兄弟行中仍在向 [targetCalendarId] 迁移、且处于仅清理态（步骤 1 已确认、源尚未删除）的条目及其行：
     * 同批共迁的成员在第一条源 DELETE 之前必须整组通过目标复核，任一成员分叉即停止本组余下清理。事务只读。
     */
    internal fun cleanupMoveSiblings(eventId: String, targetCalendarId: String): List<Pair<OutboxEntry, Event>> =
        cleanupMoveGroup(eventId, targetCalendarId).filter { it.second.id != eventId }

    /** [cleanupMoveSiblings] 连同本行在内（本行也仍是迁往该日历的仅清理态 MOVE 时）。事务只读。 */
    internal fun cleanupMoveGroup(eventId: String, targetCalendarId: String): List<Pair<OutboxEntry, Event>> = db.transaction { tx ->
        val me = tx.selectEventById(eventId) ?: return@transaction emptyList()
        (listOf(me) + tx.selectEvents("uid = ? AND id != ? AND deleted_at_ms IS NULL", arrayOf(me.uid, me.id))).mapNotNull { row ->
            val queued = tx.selectOutbox(row.id) ?: return@mapNotNull null
            if (queued.opKind != OutboxOpKind.MOVE || queued.targetCalendarId != targetCalendarId || !queued.isMoveCleanupOnly) {
                null
            } else {
                queued to row
            }
        }
    }

    /**
     * 本行所属同批共迁组（[MoveCohortMember]）已持久化的成员，先按现状修剪：成员仍是迁往 [targetCalendarId] 的仅清理态 MOVE ⇒ 待清理；
     * 已结算的保留（它的行与 outbox 可以已经不在）；其余（行已不在且从未结算、操作已被取消 / 还原 / 删除 / 抢占替换）⇒ 从组里移除。
     * 修剪后组里没有待清理的成员 ⇒ 整组结清，记录删除、返回空。没有记录时返回空（由调用方按 [cleanupMoveGroup] 建组）。
     */
    internal fun recordedMoveCohort(eventId: String, targetCalendarId: String): List<MoveCohortMember> = db.transaction { tx ->
        val me = tx.selectEventById(eventId) ?: return@transaction emptyList()
        val recorded = tx.selectMoveCohort(me.uid, targetCalendarId)
        if (recorded.isEmpty()) return@transaction emptyList()
        val kept = recorded.filter { member ->
            val live = tx.selectEventById(member.eventId)
                ?.let { row -> tx.selectOutbox(row.id) }
                ?.let { op -> op.opKind == OutboxOpKind.MOVE && op.targetCalendarId == targetCalendarId && op.isMoveCleanupOnly } == true
            if (live || member.settled) {
                true
            } else {
                tx.removeMoveCohortMember(member.eventId)
                false
            }
        }
        if (kept.none { !it.settled }) {
            kept.forEach { tx.removeMoveCohortMember(it.eventId) }
            return@transaction emptyList()
        }
        kept
    }

    /** 组成员记录（获确认的目标副本）：供引擎在不点名存储层类型的情况下组装登记内容。 */
    internal fun cohortMember(eventId: String, href: String, ics: String, etag: String?) =
        MoveCohortMember(eventId, href, ics, etag, settled = false)

    /** 按本行的 UID 与目标日历登记共迁组成员（幂等覆盖）。 */
    internal fun recordMoveCohort(eventId: String, targetCalendarId: String, members: Collection<MoveCohortMember>) =
        db.transaction { tx ->
            val me = tx.selectEventById(eventId) ?: return@transaction
            tx.recordMoveCohort(me.uid, targetCalendarId, members, clock())
        }

    /**
     * 步骤 1 失败（412 / 永久 4xx）落为 ERROR 的跨日历 MOVE 残留行：outbox 已移除，`remote_href` 仍指向源日历的旧资源，
     * 而 `sync_put_submissions` 记录着从未获确认的目标写入。源资源仍由本引擎负责（重试后继续 MOVE），拉取时不能当作新事件拉回。
     */
    internal fun failedMoveResidues(): List<Event> = db.transaction { tx ->
        tx.selectEvents(
            """sync_status = 'ERROR' AND remote_href IS NOT NULL AND EXISTS (
                SELECT 1 FROM sync_put_submissions s WHERE s.event_id = events.id AND s.href != events.remote_href
            )""",
        )
    }

    fun listAll(): List<OutboxEntry> = db.transaction { tx ->
        tx.query("$SELECT_OUTBOX ORDER BY created_at_ms, id") { it.toOutboxEntry() }
    }

    /**
     * 源 `DELETE` 已获成功确认：在 outbox 行上记下这一阶段。标记的是仍是同一源路径（[oldRemoteHref]）的 MOVE，
     * 以及由它合并而来、`old_remote_href` 仍是这条源路径的 DELETE——MOVE 的源 `DELETE` 结果未知期间本行被删除时，
     * 未决的请求阶段随合并带到墓碑上，续跑读到源已不在时同样在这里记下「源已删」；两种操作的阶段含义相同，
     * 置位后引擎对源路径的处理也相同（跳过，不碰）。
     * 用户在 DELETE 在途期间把行改派去别处（源路径已换）时，这条记录对新的操作没有意义，不标记。
     * 传入 [expectedGeneration] 时还要求行仍是发起这次 DELETE 的那一世代：读取 / 发包期间行已被新世代的操作替换则不标记
     * （新操作的源删除阶段由它自己的门禁决定）。返回是否标记成功。
     * 置位后续跑只复核目标副本（墓碑只处理其余目标路径），不再对源路径发出任何 `DELETE`（无条件或条件都不行）。
     */
    fun markSourceDeleted(eventId: String, oldRemoteHref: String, expectedGeneration: Long? = null): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE sync_outbox SET source_deleted = 1, source_delete_etag = NULL
               WHERE event_id = ? AND op_kind IN (?, ?) AND old_remote_href = ? AND (? IS NULL OR generation = ?)""",
            eventId, OutboxOpKind.MOVE.storageKey, OutboxOpKind.DELETE.storageKey, oldRemoteHref, expectedGeneration, expectedGeneration,
        )
        tx.changes() > 0
    }

    /**
     * 源 `DELETE` 发包之前落库：这次请求的条件（`If-Match` 的强标签 [etag]）与所属世代。响应结果未知
     * （网络失败 / 5xx / 202 / 进程消失）时这条记录保留——续跑只有在该标签仍是源副本当前标签时才会重发，
     * 标签已变即视为他端删除后重建的副本，不再删。行已不是这一世代的 MOVE 时不记录（请求对新的操作没有意义）。
     */
    fun recordSourceDeleteRequest(eventId: String, expectedGeneration: Long, oldRemoteHref: String, etag: String): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE sync_outbox SET source_delete_etag = ?
               WHERE event_id = ? AND op_kind = ? AND old_remote_href = ? AND generation = ?""",
            etag, eventId, OutboxOpKind.MOVE.storageKey, oldRemoteHref, expectedGeneration,
        )
        tx.changes() > 0
    }

    /** 源 `DELETE` 已有明确结果（成功、412、永久拒绝）：这次请求不再悬而未决。 */
    fun clearSourceDeleteRequest(eventId: String, expectedGeneration: Long) {
        db.transaction { tx ->
            tx.exec(
                "UPDATE sync_outbox SET source_delete_etag = NULL WHERE event_id = ? AND generation = ?",
                eventId, expectedGeneration,
            )
        }
    }

    fun get(eventId: String): OutboxEntry? = db.transaction { tx -> tx.selectOutbox(eventId) }

    fun delete(eventId: String) {
        db.transaction { tx -> tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", eventId) }
    }

    /**
     * 推送失败：记录原因、次数与下次尝试时间；传入 [expectedTargetCalendarId] 时在同一事务条件内校验当前目标仍未改派，
     * 传入 [expectedGeneration] 时还要求 outbox 仍是发起这次推送的那一代（迟到 / 被拒的响应不改写新世代的待办与退避）。
     */
    fun recordFailure(
        eventId: String,
        errorMessage: String,
        attemptCount: Int,
        nextAttemptAtMs: Long,
        expectedTargetCalendarId: String? = null,
        expectedGeneration: Long? = null,
    ): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE sync_outbox SET last_error = ?, attempt_count = ?, next_attempt_at_ms = ?
               WHERE event_id = ? AND (? IS NULL OR target_calendar_id = ?) AND (? IS NULL OR generation = ?)""",
            errorMessage, attemptCount, nextAttemptAtMs, eventId, expectedTargetCalendarId, expectedTargetCalendarId,
            expectedGeneration, expectedGeneration,
        )
        tx.changes() > 0
    }

    /**
     * 入队并合并（docs/DESIGN.md §4.2）。返回 null 表示 CREATE 与 DELETE 抵消：事件行与 outbox 一起物理删除。
     * 调用方需在写完事件行之后调用，以便合并结果（如退化回 UPDATE 时恢复 remote_href）能回写到事件行。
     */
    fun enqueue(existing: OutboxEntry?, event: Event, newOp: NewOp) {
        val merged = merge(existing, event, newOp)
        if (merged == null) {
            db.transaction { tx ->
                tx.exec("DELETE FROM sync_outbox WHERE event_id = ?", event.id)
                tx.exec("DELETE FROM events WHERE id = ?", event.id)
            }
            return
        }
        replace(merged)
    }

    /** 以合并结果覆盖该事件的 outbox 行（event_id 唯一；保留最初 created_at_ms 以稳定推送顺序）。 */
    fun replace(entry: OutboxEntry) {
        db.transaction { tx -> tx.writeOutbox(entry) }
    }

    /**
     * 纯合并函数（docs/DESIGN.md §4.2 表逐行实现）。
     *
     * | 既有 | 新操作 | 结果 |
     * |---|---|---|
     * | — | CREATE | CREATE(target=new) |
     * | — | UPDATE | 同日历 → UPDATE(target_href=事件 remote_href)；跨日历 → MOVE(old_*=事件当前日历/href/etag) |
     * | — | DELETE | DELETE(old_*=事件当前 href/etag) |
     * | CREATE | UPDATE | 保持 CREATE，更新 target_calendar_id/target_href，重置退避 |
     * | CREATE | DELETE | 抵消 → null（调用方物理删除事件行）；但 CREATE 的 PUT 已发出且可能落盘（[unconfirmedCreateLanded]）→ DELETE(old_*=CREATE 的目标路径，old_etag 空)，这一行自己成为清理墓碑 |
     * | UPDATE | UPDATE | 保持 UPDATE，更新 target_*，重置退避 |
     * | UPDATE | DELETE | DELETE(old_*=事件当前 href/etag) |
     * | MOVE | UPDATE | 换回 old_calendar_id → 退化 UPDATE(target_href=old_remote_href, old_* 清空)；否则保持 MOVE 并更新 target_*、保留原始 old_*；清理态再换日历 → 抛出 |
     * | MOVE | DELETE | DELETE(old_*=MOVE 的 old_remote_href/old_etag) |
     * | UPDATE/MOVE | CREATE | 不一致（事件从未上传却又在队列中）→ 抛出 |
     * | DELETE | CREATE/UPDATE | 不一致 → 抛出；DELETE+DELETE 幂等 |
     */
    fun merge(
        existing: OutboxEntry?,
        event: Event,
        newOp: NewOp,
        nowMs: Long = clock(),
        unconfirmedCreateLanded: Boolean = false,
    ): OutboxEntry? {
        val merged = merge0(existing, event, newOp, nowMs, unconfirmedCreateLanded) ?: return null
        if (existing == null) return merged
        // 操作世代：改派（换操作、换目标日历或换目标路径）才划代；同一路径上的编辑只重置退避。新操作的世代由 [writeOutbox] 按尝试历史分配
        val retargeted = merged.opKind != existing.opKind ||
            merged.targetCalendarId != existing.targetCalendarId || merged.targetHref != existing.targetHref
        return merged.copy(generation = if (retargeted) existing.generation + 1 else existing.generation)
    }

    private fun merge0(existing: OutboxEntry?, event: Event, newOp: NewOp, nowMs: Long, unconfirmedCreateLanded: Boolean): OutboxEntry? {
        return when (newOp) {
            is NewOp.Create -> when (existing?.opKind) {
                null -> build(event.id, OutboxOpKind.CREATE, newOp.calendarId, newOp.href, null, null, null, nowMs)
                OutboxOpKind.CREATE -> existing.copy(
                    targetCalendarId = newOp.calendarId,
                    targetHref = newOp.href,
                    attemptCount = 0,
                    lastError = null,
                    nextAttemptAtMs = nowMs,
                )
                OutboxOpKind.UPDATE, OutboxOpKind.MOVE, OutboxOpKind.DELETE ->
                    throw IllegalStateException("outbox 状态不一致：事件 ${event.id} 已有 ${existing.opKind}，不能再 CREATE")
            }

            is NewOp.Update -> when (existing?.opKind) {
                null -> {
                    val href = newOp.href ?: event.remoteHref
                    if (newOp.targetCalendarId == event.calendarId) {
                        build(event.id, OutboxOpKind.UPDATE, event.calendarId, href, null, null, null, nowMs)
                    } else {
                        // 远端对象仍在事件当前日历；本地可能处于 MOVE 中间态，优先取队列里的原始 old_*
                        val oldCal = event.calendarId
                        val oldHref = event.remoteHref
                        val oldEtag = event.etag
                        build(event.id, OutboxOpKind.MOVE, newOp.targetCalendarId, href, oldCal, oldHref, oldEtag, nowMs)
                    }
                }
                OutboxOpKind.CREATE -> existing.copy(
                    targetCalendarId = newOp.targetCalendarId,
                    targetHref = newOp.href ?: existing.targetHref,
                    attemptCount = 0,
                    lastError = null,
                    nextAttemptAtMs = nowMs,
                )
                OutboxOpKind.UPDATE -> {
                    if (newOp.targetCalendarId == existing.targetCalendarId) {
                        existing.copy(targetHref = newOp.href ?: existing.targetHref, attemptCount = 0, lastError = null, nextAttemptAtMs = nowMs)
                    } else {
                        build(
                            event.id, OutboxOpKind.MOVE, newOp.targetCalendarId, newOp.href ?: existing.targetHref,
                            oldCalendarId = existing.targetCalendarId,
                            oldRemoteHref = event.remoteHref ?: existing.targetHref,
                            oldEtag = event.etag,
                            nowMs = nowMs,
                        )
                    }
                }
                OutboxOpKind.MOVE -> {
                    // 清理态（步骤 1 已完成）不能再 PUT 目标：保持 target_href = NULL，编辑内容待步骤 2 完成后由 acknowledgePushed 塑形为 UPDATE。
                    // 此时换日历也不会对新目标 PUT、只会删旧资源，目标内容会遗留在中间日历 ⇒ 必须先同步完成清理（与 EventRepository 换日历前置校验同文案）
                    if (existing.isMoveCleanupOnly && newOp.targetCalendarId != existing.targetCalendarId) {
                        throw IllegalStateException(SOURCE_CLEANUP_PENDING)
                    }
                    val href = if (existing.isMoveCleanupOnly) null else newOp.href ?: existing.targetHref ?: event.remoteHref
                    if (newOp.targetCalendarId == existing.oldCalendarId) {
                        // 换回原日历：远端对象从未被移动过（或已被本引擎删掉，见 acknowledgeMoveStep1 后的 remote_href），退化为 UPDATE
                        build(event.id, OutboxOpKind.UPDATE, newOp.targetCalendarId, existing.oldRemoteHref ?: event.remoteHref ?: href, null, null, null, nowMs)
                    } else {
                        existing.copy(targetCalendarId = newOp.targetCalendarId, targetHref = href, attemptCount = 0, lastError = null, nextAttemptAtMs = nowMs)
                    }
                }
                OutboxOpKind.DELETE -> throw IllegalStateException("outbox 状态不一致：事件 ${event.id} 已删除，不能再修改")
            }

            is NewOp.Delete -> when (existing?.opKind) {
                null -> build(event.id, OutboxOpKind.DELETE, event.calendarId, null, null, newOp.remoteHref ?: event.remoteHref, newOp.etag ?: event.etag, nowMs)
                // CREATE 的 PUT 已发出且可能落盘：服务器上可能留有这份副本，抵消成物理删除会丢掉清理义务——这一行转为删除墓碑
                // （old_* = CREATE 的目标路径，old_etag 空：从未获确认，由引擎按留痕只读探测 / 按正文核对后处理）
                OutboxOpKind.CREATE -> if (unconfirmedCreateLanded && existing.targetHref != null) {
                    build(event.id, OutboxOpKind.DELETE, existing.targetCalendarId, null, null, existing.targetHref, null, nowMs)
                } else null
                OutboxOpKind.UPDATE -> build(
                    event.id, OutboxOpKind.DELETE, existing.targetCalendarId, null, null,
                    oldRemoteHref = newOp.remoteHref ?: event.remoteHref ?: existing.targetHref,
                    oldEtag = newOp.etag ?: event.etag,
                    nowMs = nowMs,
                )
                OutboxOpKind.MOVE -> build(
                    event.id, OutboxOpKind.DELETE, existing.oldCalendarId ?: event.calendarId, null, null,
                    oldRemoteHref = existing.oldRemoteHref ?: newOp.remoteHref ?: event.remoteHref,
                    oldEtag = existing.oldEtag ?: newOp.etag ?: event.etag,
                    nowMs = nowMs,
                    // 源删除阶段随操作带过去：步骤 2 已确认删掉源的，DELETE 不再碰源路径；结果未知的请求条件也一并带过去
                ).copy(sourceDeleted = existing.sourceDeleted, sourceDeleteEtag = existing.sourceDeleteEtag)
                OutboxOpKind.DELETE -> existing
            }
        }
    }

    private fun build(
        eventId: String,
        opKind: OutboxOpKind,
        targetCalendarId: String,
        targetHref: String?,
        oldCalendarId: String?,
        oldRemoteHref: String?,
        oldEtag: String?,
        nowMs: Long,
    ): OutboxEntry = OutboxEntry(
        id = 0L,
        generation = 0,
        eventId = eventId,
        opKind = opKind,
        targetCalendarId = targetCalendarId,
        targetHref = targetHref,
        oldCalendarId = oldCalendarId,
        oldRemoteHref = oldRemoteHref,
        oldEtag = oldEtag,
        attemptCount = 0,
        lastError = null,
        nextAttemptAtMs = nowMs,
        createdAtMs = nowMs,
    )

    companion object {
        /** 清理态 MOVE（目标已写入、源资源待删）期间拒绝再换日历的统一文案。 */
        internal const val SOURCE_CLEANUP_PENDING = "原日历旧资源尚未清理完成，请先同步后再更换日历"
    }
}

internal fun SqlTx.selectOutbox(eventId: String): OutboxEntry? =
    query("$SELECT_OUTBOX WHERE event_id = ? LIMIT 1", eventId) { it.toOutboxEntry() }.firstOrNull()

/** 事件行是否需要 outbox 条目（CLEAN/CONFLICT 由显式冲突处理管理，不在此判断内）。 */
internal fun SyncStatus.wantsOutbox(): Boolean = this == SyncStatus.NEW_LOCAL || this == SyncStatus.MODIFIED_LOCAL || this == SyncStatus.DELETED_LOCAL

/**
 * 以 [entry] 覆盖该事件的 outbox 行（event_id 唯一；ON CONFLICT 时保留最初 created_at_ms 以稳定推送顺序）。
 * 操作世代在同一事务内分配：新操作取「超过本行全部历史世代」的下一个值，[OutboxRepository.merge] 判定的改派至少前进一代；
 * 世代一旦分配就不会因为同路径编辑而改变——被拒 / 未知的尝试始终归属于发出它的那个操作。
 */
internal fun SqlTx.writeOutbox(entry: OutboxEntry) {
    val stored = selectOutbox(entry.eventId)
    val history = query("SELECT IFNULL(MAX(generation), 0) FROM sync_put_attempts WHERE event_id = ?", entry.eventId) { it.long(0) }.first()
    val generation = when {
        stored == null -> history + 1
        entry.generation > stored.generation -> maxOf(entry.generation, history + 1)
        stored.generation == 0L -> history
        else -> stored.generation
    }
    val resolved = entry.copy(generation = generation)
    exec(
        """INSERT INTO sync_outbox
           (event_id, op_kind, target_calendar_id, target_href, old_calendar_id, old_remote_href, old_etag,
            attempt_count, last_error, next_attempt_at_ms, created_at_ms, generation,
            confirmed_target_href, confirmed_target_ics, confirmed_target_etag, source_deleted, source_delete_etag)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(event_id) DO UPDATE SET
               source_deleted = excluded.source_deleted,
               source_delete_etag = excluded.source_delete_etag,
               op_kind = excluded.op_kind,
               target_calendar_id = excluded.target_calendar_id,
               target_href = excluded.target_href,
               old_calendar_id = excluded.old_calendar_id,
               old_remote_href = excluded.old_remote_href,
               old_etag = excluded.old_etag,
               attempt_count = excluded.attempt_count,
               last_error = excluded.last_error,
               next_attempt_at_ms = excluded.next_attempt_at_ms,
               generation = excluded.generation,
               confirmed_target_href = excluded.confirmed_target_href,
               confirmed_target_ics = excluded.confirmed_target_ics,
               confirmed_target_etag = excluded.confirmed_target_etag""",
        resolved.eventId, resolved.opKind.storageKey, resolved.targetCalendarId, resolved.targetHref, resolved.oldCalendarId,
        resolved.oldRemoteHref, resolved.oldEtag, resolved.attemptCount, resolved.lastError, resolved.nextAttemptAtMs, resolved.createdAtMs,
        resolved.generation, resolved.confirmedTargetHref, resolved.confirmedTargetIcs, resolved.confirmedTargetEtag,
        if (resolved.sourceDeleted) 1 else 0, resolved.sourceDeleteEtag,
    )
}

internal sealed interface PushReadiness {
    data object Stale : PushReadiness
    data class Blocked(val detail: SeriesRemovalBlock) : PushReadiness
    data class Ready(val remoteMasters: List<RemoteMasterCheck>) : PushReadiness
}

/** 一次 PUT 的请求条件。 */
internal enum class PutCondition { IF_NONE_MATCH_ANY, IF_MATCH, NONE }

/** 一次 PUT 的结果：未知（网络失败 / 5xx / 进程消失）、被拒（明确拒绝的终局响应）、已确认（可确认该次写入完成的 2xx）。 */
internal enum class PutResult { UNKNOWN, REJECTED, CONFIRMED }

/**
 * 本行的一次 PUT 尝试。[confirmed]：该次写入的 2xx 已持久化，是本行在这个字面路径上唯一的归属证据。
 * [rejected]：被服务器明确拒绝，只用于定位失败残留。两者皆否 ⇒ 结果未知：可能已经落盘，只能探测，或用于绑定路径上的按值恢复。
 * [attemptNo] 为 null 只出现在升级前的投影记录上（不可授权）。
 */
internal data class PutSubmission(
    val href: String,
    val ics: String,
    val eventVersion: Long,
    val result: PutResult = PutResult.UNKNOWN,
    val attemptNo: Long? = null,
    /** 发出这次尝试时所属的未决操作世代。 */
    val generation: Long = 0,
    val condKind: PutCondition = PutCondition.NONE,
    val condEtag: String? = null,
    /** PUT 2xx 响应自带的标签（步骤 1 补记时为最终确认的目标标签）；用于源删除门禁核对目标版本。 */
    val directEtag: String? = null,
    /** 发出这次尝试时的操作类型（升级前留下的投影记录为 null）。 */
    val opKind: OutboxOpKind? = null,
    /** 发出这次尝试时操作的目标日历（升级前的投影记录为 null）：同一路径换日历后，旧日历上的尝试对新操作没有授权。 */
    val calendarId: String? = null,
) {
    val confirmed: Boolean get() = result == PutResult.CONFIRMED
    val rejected: Boolean get() = result == PutResult.REJECTED
    /** 结果仍未知：可能已经落盘（只能探测，或用于绑定路径上的按值恢复）。 */
    val unknown: Boolean get() = result == PutResult.UNKNOWN

    /**
     * 不参与相等比较：它描述的是「这一次返回」而不是这条记录——同一份记录，[OutboxRepository.beginPut] 返回的那一份为 true，
     * 从库里读出的一律为 false。
     */
    var freshAttempt: Boolean = false
}

private const val ATTEMPT_COLUMNS =
    "attempt_no, event_id, generation, href, icalendar_data, event_version, cond_kind, cond_etag, result, direct_etag, op_kind, calendar_id"

private fun SqlRow.toPutSubmission(): PutSubmission = PutSubmission(
    href = string(3),
    ics = string(4),
    eventVersion = long(5),
    result = stringOrNull(8)?.let { key -> PutResult.entries.firstOrNull { it.name == key } } ?: PutResult.UNKNOWN,
    attemptNo = longOrNull(0),
    generation = longOrNull(2) ?: 0L,
    condKind = stringOrNull(6)?.let { key -> PutCondition.entries.firstOrNull { it.name == key } } ?: PutCondition.NONE,
    condEtag = stringOrNull(7),
    directEtag = stringOrNull(9),
    opKind = stringOrNull(10)?.let { key -> OutboxOpKind.entries.firstOrNull { it.name == key } },
    calendarId = stringOrNull(11),
)

/** 插入一次尝试（调用方指定结果：真实发送前为未知；步骤 1 获确认而引擎没有单独留痕时补记为已确认）。 */
internal fun SqlTx.insertPutAttempt(
    entry: OutboxEntry, event: Event, href: String, condKind: PutCondition, condEtag: String?,
    result: PutResult, directEtag: String?, nowMs: Long,
    /** 写入这次尝试的操作类型：补记步骤 1 的确认事实时，接手的条目可能已是别的操作（如 DELETE），按真实的写入操作留痕。 */
    opKind: OutboxOpKind? = null,
): PutSubmission? {
    val attemptNo = execInsert(
        """INSERT INTO sync_put_attempts
           (event_id, generation, op_kind, calendar_id, href, icalendar_data, event_version, cond_kind, cond_etag, result, direct_etag, created_at_ms)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        entry.eventId, entry.generation, (opKind ?: entry.opKind).storageKey, entry.targetCalendarId, href, event.icalendarData, event.updatedAtMs,
        condKind.name, condEtag, result.name, directEtag, nowMs,
    )
    return query("SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE attempt_no = ?", attemptNo) { it.toPutSubmission() }.firstOrNull()
        ?.also { it.freshAttempt = true }
}

/** 把一次尝试投影到 `sync_put_submissions`（本行最近一次尝试：供既有的失败残留识别与旧读取使用）。 */
internal fun SqlTx.projectPutSubmission(eventId: String, submitted: PutSubmission) {
    exec(
        """INSERT INTO sync_put_submissions (event_id, href, icalendar_data, event_version, rejected, attempt_no, generation, confirmed)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(event_id) DO UPDATE SET
               href = excluded.href, icalendar_data = excluded.icalendar_data, event_version = excluded.event_version,
               rejected = excluded.rejected, attempt_no = excluded.attempt_no, generation = excluded.generation, confirmed = excluded.confirmed""",
        eventId, submitted.href, submitted.ics, submitted.eventVersion, if (submitted.rejected) 1 else 0,
        submitted.attemptNo, submitted.generation, if (submitted.confirmed) 1 else 0,
    )
}

/** 尝试结果变化后，把本行最近一次尝试重新投影到 `sync_put_submissions`。 */
internal fun SqlTx.reprojectPutSubmission(eventId: String) {
    val latest = selectLatestPutAttempt(eventId)
    if (latest != null) {
        projectPutSubmission(eventId, latest)
    } else {
        // 尝试已随路径转交给了别的行：这条行的投影一并撤掉（升级前留下的无尝试号记录不属于任何尝试，原样保留）
        exec("DELETE FROM sync_put_submissions WHERE event_id = ? AND attempt_no IS NOT NULL", eventId)
    }
}

/** 一次尝试的结果变化后：发起它的行与这条尝试此刻所属的行（转交后可能不同）都按最近一次尝试重新投影。 */
internal fun SqlTx.reprojectAfterResultChange(eventId: String, attemptNo: Long) {
    reprojectPutSubmission(eventId)
    val owner = query("SELECT event_id FROM sync_put_attempts WHERE attempt_no = ?", attemptNo) { it.string(0) }.firstOrNull()
    if (owner != null && owner != eventId) reprojectPutSubmission(owner)
}

/**
 * 把 [fromEventId] 在字面路径 [href] 上的全部尝试转交给 [toEventId]：结果、操作类型、世代、请求条件原样保留。
 * 在途写入落盘后本地已转向时，这条路径由接手的墓碑负责清理；它凭这些留痕判断「已确认」还是「只可探测」，不删也不改写记录。
 */
internal fun SqlTx.transferPutAttempts(fromEventId: String, toEventId: String, href: String) {
    if (fromEventId == toEventId) return
    val moved = query("SELECT COUNT(*) FROM sync_put_attempts WHERE event_id = ? AND href = ?", fromEventId, href) { it.long(0) }.firstOrNull() ?: 0L
    if (moved > 0) {
        exec("UPDATE sync_put_attempts SET event_id = ? WHERE event_id = ? AND href = ?", toEventId, fromEventId, href)
        reprojectPutSubmission(fromEventId)
        reprojectPutSubmission(toEventId)
    }
}

private fun SqlTx.selectLatestPutAttempt(eventId: String): PutSubmission? =
    query("SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE event_id = ? ORDER BY attempt_no DESC LIMIT 1", eventId) {
        it.toPutSubmission()
    }.firstOrNull()

/** 本行「已确认」的最近一次提交：认领新目标、对账、删除授权都只认它。被拒与未知的都不返回。 */
internal fun SqlTx.selectPutSubmission(eventId: String): PutSubmission? =
    query("SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE event_id = ? AND result = ? ORDER BY attempt_no DESC LIMIT 1", eventId, PutResult.CONFIRMED.name) {
        it.toPutSubmission()
    }.firstOrNull()

/**
 * 本行最近一次「未拒」的提交（已确认或结果未知）：只回答「是否可能已经在服务器上」，不是归属证据。
 * 不只看最近一次尝试：后一次尝试被拒（如 412）推翻不了前一次结果未知的写入已经落盘的可能，那条记录同样构成清理义务。
 */
internal fun SqlTx.selectUnrejectedPutSubmission(eventId: String): PutSubmission? =
    query(
        "SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE event_id = ? AND result != ? ORDER BY attempt_no DESC LIMIT 1",
        eventId, PutResult.REJECTED.name,
    ) { it.toPutSubmission() }.firstOrNull() ?: legacyPutSubmission(eventId)

/** 未决操作世代 [generation] 内结果未知的那次提交（最近一次）。 */
internal fun SqlTx.selectPendingPutSubmission(eventId: String, generation: Long): PutSubmission? =
    query(
        "SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE event_id = ? AND generation = ? AND result = ? ORDER BY attempt_no DESC LIMIT 1",
        eventId, generation, PutResult.UNKNOWN.name,
    ) { it.toPutSubmission() }.firstOrNull()

/** 全部未知尝试（任意世代，最近在前）。 */
internal fun SqlTx.selectPendingPutSubmissions(eventId: String): List<PutSubmission> =
    query("SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE event_id = ? AND result = ? ORDER BY attempt_no DESC", eventId, PutResult.UNKNOWN.name) {
        it.toPutSubmission()
    }.toList()

/** 某个字面路径上全部尝试，按发出顺序（含被拒的）：只用于核对留痕，不构成任何证据。 */
internal fun SqlTx.selectPutAttemptLog(eventId: String, href: String): List<PutSubmission> =
    query("SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE event_id = ? AND href = ? ORDER BY attempt_no", eventId, href) {
        it.toPutSubmission()
    }.toList()

/** 某个字面路径上已确认与未知的尝试（已确认在前，各自最近在前）。 */
internal fun SqlTx.selectPutAttemptsAt(eventId: String, href: String): List<PutSubmission> =
    query(
        "SELECT $ATTEMPT_COLUMNS FROM sync_put_attempts WHERE event_id = ? AND href = ? AND result != ? " +
            "ORDER BY result = ? DESC, attempt_no DESC",
        eventId, href, PutResult.REJECTED.name, PutResult.CONFIRMED.name,
    ) { it.toPutSubmission() }.toList()

/** 最近一次尝试（任意状态）；升级前的投影记录（没有尝试号）也在这里返回：不是证据。 */
internal fun SqlTx.selectPutSubmissionRecord(eventId: String): PutSubmission? = selectLatestPutAttempt(eventId) ?: legacyPutSubmission(eventId)

/** 升级前留下的投影记录：没有尝试号，结果无法区分（按存储的 rejected / confirmed 列读出，默认未知）。 */
private fun SqlTx.legacyPutSubmission(eventId: String): PutSubmission? =
    query(
        """SELECT attempt_no, event_id, generation, href, icalendar_data, event_version, NULL, NULL,
                  CASE WHEN confirmed = 1 THEN 'CONFIRMED' WHEN rejected = 1 THEN 'REJECTED' ELSE 'UNKNOWN' END, NULL, NULL, NULL
           FROM sync_put_submissions WHERE event_id = ? AND attempt_no IS NULL""",
        eventId,
    ) { it.toPutSubmission() }.firstOrNull()

/** [href] 是否位于集合 [collectionUrl] 之下（仅去协议与主机后按大小写敏感路径匹配，区分 `/user/Work/` 与 `/user/work/`，兼容绝对 URL 与 origin-relative 路径）。 */
internal fun calendarOwnsHref(collectionUrl: String, href: String): Boolean {
    fun pathOf(value: String): String {
        val path = if ("://" in value) value.substringAfter("://").substringAfter('/', "") else value
        return path.trim('/')
    }
    val folder = pathOf(collectionUrl)
    return folder.isNotEmpty() && pathOf(href).startsWith("$folder/")
}

/** 操作结束（已确认 CLEAN、人工消解、行物理删除）：提交投影与全部尝试一起清除。 */
internal fun SqlTx.clearPutSubmission(eventId: String) {
    exec("DELETE FROM sync_put_submissions WHERE event_id = ?", eventId)
    exec("DELETE FROM sync_put_attempts WHERE event_id = ?", eventId)
}

/**
 * 操作被替换（救回重建 / 迁回 / 改派）前：只有「已确认」的提交才转存为重建基线（它是服务器上确实有过的版本）；
 * 未知的尝试对新路径上的资源没有授权，不再转存。投影与尝试一并清除。
 */
internal fun SqlTx.rolloverSubmissionToBaseline(eventId: String) {
    selectPutSubmission(eventId)?.let { recordRecreateBaseline(eventId, it.href, it.ics, RecreateBaselineKind.CONFIRMED) }
    clearPutSubmission(eventId)
}

/**
 * 基线：本行在某个路径上已知写过 / 同步过的远端正文及其 href。
 * - [RecreateBaselineKind.CONFIRMED]：有独立依据的版本——已确认的提交、本地改动之前已同步的正文、经准确路径核验过的源副本；
 * - [RecreateBaselineKind.LEGACY]：升级前混存的记录，来源无法区分，不授权任何覆盖或删除。
 * 基线只在产生它的那条路径上有效，服务器已分别报告的等价拼写之间互不通用。
 */
internal enum class RecreateBaselineKind { CONFIRMED, LEGACY }

internal data class RecreateBaseline(val href: String, val ics: String, val kind: RecreateBaselineKind) {
    /** 有独立依据的版本（已确认的提交 / 同步过的正文 / 准确路径核验过的源副本）；[RecreateBaselineKind.LEGACY] 记录不授权任何覆盖或删除。 */
    val isConfirmed: Boolean get() = kind == RecreateBaselineKind.CONFIRMED
}

internal fun SqlTx.recordRecreateBaseline(
    eventId: String, href: String?, ics: String, kind: RecreateBaselineKind = RecreateBaselineKind.CONFIRMED,
) {
    if (href.isNullOrBlank()) return
    exec(
        """INSERT INTO sync_recreate_baselines (event_id, href, icalendar_data, kind) VALUES (?, ?, ?, ?)
           ON CONFLICT(event_id, href, icalendar_data) DO UPDATE SET kind = excluded.kind""",
        eventId, href, ics, kind.name,
    )
}

internal fun SqlTx.selectRecreateBaselines(eventId: String): List<RecreateBaseline> =
    query("SELECT href, icalendar_data, kind FROM sync_recreate_baselines WHERE event_id = ? ORDER BY rowid", eventId) {
        // 无法识别的来源一律按 LEGACY（不授权）处理，而不是拒绝整行读取
        val kindName = it.string(2)
        RecreateBaseline(it.string(0), it.string(1), RecreateBaselineKind.entries.firstOrNull { kind -> kind.name == kindName } ?: RecreateBaselineKind.LEGACY)
    }.toList()

internal fun SqlTx.clearRecreateBaseline(eventId: String) {
    exec("DELETE FROM sync_recreate_baselines WHERE event_id = ?", eventId)
}
