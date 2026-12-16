package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.caldav.HrefNormalizer
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.EventIndex
import cn.vectory.calwidget.core.ical.IcsDocument
import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.ComponentSpec
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.DefaultSeriesExpander
import cn.vectory.calwidget.core.series.ExpansionBudget
import cn.vectory.calwidget.core.series.ExclusionInput
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.RecurrenceSlot
import cn.vectory.calwidget.core.series.ResolveResult
import cn.vectory.calwidget.core.series.ResourceNormalizer
import cn.vectory.calwidget.core.series.SeriesAssembler
import cn.vectory.calwidget.core.series.SeriesAssembly
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.StopReason
import cn.vectory.calwidget.core.series.compile
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

internal class SeriesMutations(
    private val db: SqlDatabase,
    private val assembler: SeriesAssembler,
    private val expander: DefaultSeriesExpander,
) {
    private val editor = DefaultIcsEditor()
    private val normalizer = ResourceNormalizer()
    private val outbox = OutboxRepository(db)

    fun delete(key: SeriesKey, id: OccurrenceId?, expected: ExpectedRows, zone: ZoneId, now: Instant): MutationResult =
        db.transaction { tx ->
            val calendar = tx.selectCalendarById(key.calendarId)?.takeIf { it.isVisible }
                ?: return@transaction MutationResult.RefreshRequired
            val rows = tx.selectEvents("$LIVE_EVENT AND calendar_id = ?", arrayOf(key.calendarId), orderBy = "id")
            val series = assembler.assemble(rows, zone)[key]
                ?: return@transaction if (id is OccurrenceId.Recurring) MutationResult.AlreadyAbsent else MutationResult.RefreshRequired
            if (series is SeriesAssembly.Unavailable) {
                val current = seriesRows(rows, key)
                return@transaction if (current != expected) MutationResult.RefreshRequired else MutationResult.Undetermined(series.reason)
            }
            series as SeriesAssembly.Ready
            val resolved = series.series
            val slot = (id as? OccurrenceId.Recurring)?.originalSlot
            // 仅本次的重复提交以当前集合证明幂等。分支已改变则需重新确认。
            if (slot != null && !resolved.recurring) return@transaction MutationResult.RefreshRequired
            val result = id?.let { expander.resolve(resolved, it, ExpansionBudget(1_000_000, 500)) }
            if (slot != null && result == ResolveResult.Absent) return@transaction MutationResult.AlreadyAbsent
            val current = resolved.components.associate { it.ref.event.id to it.ref.event }
            if (current != expected || (id is OccurrenceId.Single && resolved.recurring)) return@transaction MutationResult.RefreshRequired
            if (result is ResolveResult.Indeterminate) return@transaction MutationResult.Undetermined(result.reason)
            if (result == ResolveResult.Absent) return@transaction MutationResult.AlreadyAbsent
            if (calendar.isReadonly) return@transaction MutationResult.ReadOnly

            val masters = resolved.components.filter { it.rid == null }.groupBy { it.ref.event.id }
            val edits = mutableListOf<ResourceEdit>()
            // 先准备所有资源写入，任何不能无损表达的操作在第一笔 SQL 写入前结束。
            for ((event, components) in resolved.components.groupBy { it.ref.event }) {
                val remove = components.filter {
                    when (id) {
                        null -> true
                        is OccurrenceId.Single -> it.rid == null
                        is OccurrenceId.Recurring -> series.originalSlots[it.ref] == slot
                    }
                }.mapTo(linkedSetOf()) { it.ref.index }
                val resourceMasters = masters[event.id].orEmpty()
                val raw = try {
                    var ics = event.icalendarData
                    if (remove.isNotEmpty()) {
                        val nodes = IcsDocument.parse(ics).findComponents("VEVENT")
                        require(remove.all { nodes[it].hasEnd })
                    }
                    if (slot != null) {
                        val sources = normalizer.read(event).associateBy { it.ref.index }
                        for (master in resourceMasters) {
                            if (master.cancelled) continue
                            val source = sources.getValue(master.ref.index)
                            require(source.node?.hasEnd == true && !source.hasInvalidStart() && !source.hasInvalidBaseLists())
                            val probe = master.exclusionProbeZones(slot, zone).firstOrNull { !master.suppresses(slot, it) } ?: continue
                            val bumpRevision = master.ref == resolved.master?.ref && master.sequence != Int.MAX_VALUE
                            ics = appendExdate(ics, master.ref.index, slot, now, probe, bumpRevision)
                        }
                    }
                    editor.removeComponents(ics, remove, now, zone)
                } catch (_: IllegalArgumentException) {
                    return@transaction MutationResult.Undetermined(StopReason.INVALID_DATA)
                } catch (_: DateTimeException) {
                    return@transaction MutationResult.Undetermined(StopReason.INVALID_DATA)
                }
                if (raw == event.icalendarData) continue
                val queued = tx.selectOutbox(event.id)
                val versionKnown = when (event.syncStatus) {
                    SyncStatus.CLEAN -> queued == null && event.remoteHref != null && EtagNormalizer.normalize(event.etag) != null
                    SyncStatus.NEW_LOCAL -> event.remoteHref == null && queued?.opKind == OutboxOpKind.CREATE && queued.targetHref != null
                    SyncStatus.MODIFIED_LOCAL -> when (queued?.opKind) {
                        OutboxOpKind.MOVE -> queued.oldCalendarId != null && queued.oldRemoteHref != null &&
                            EtagNormalizer.normalize(queued.oldEtag) != null &&
                            (!queued.isMoveCleanupOnly || (event.remoteHref != null && EtagNormalizer.normalize(event.etag) != null))
                        OutboxOpKind.UPDATE -> event.remoteHref != null && EtagNormalizer.normalize(event.etag) != null
                        else -> false
                    }
                    else -> false
                }
                if (!versionKnown) return@transaction MutationResult.RefreshRequired
                // 被明确拒绝的提交（rejected）从未落到目标路径上：按「尚未开始上传」对待，不把它变成墓碑或目标核对条件；
                // 结果未知的那次只用来生成只读探测墓碑（Round 30：不授权删除，引擎只探测该路径）
                val submitted = tx.selectUnrejectedPutSubmission(event.id)
                val target = queued?.targetHref
                if (submitted != null && target != null) {
                    val origin = tx.query("SELECT server_url FROM accounts WHERE id = ?", calendar.accountId) { it.string(0) }.single()
                    if (HrefNormalizer.canonicalize(target, origin) != submitted.href) return@transaction MutationResult.RefreshRequired
                }
                if (queued?.oldCalendarId?.let { tx.selectCalendarById(it)?.isReadonly != false } == true) {
                    return@transaction MutationResult.ReadOnly
                }
                val indexed = raw?.let { reindex(event, it, zone) ?: return@transaction MutationResult.Undetermined(StopReason.INVALID_DATA) }
                val dependencies = if (resourceMasters.isEmpty() && remove.isNotEmpty()) masters.keys else emptySet()
                edits += ResourceEdit(event, queued, raw, indexed, dependencies, submitted)
            }
            for (edit in edits) tx.apply(edit, id ?: OccurrenceId.Single(key), now)
            MutationResult.Applied
        }

    private fun appendExdate(
        ics: String, index: Int, slot: RecurrenceSlot, now: Instant, zone: ZoneId, bumpRevision: Boolean,
    ): String {
        val edited = editor.addExdate(ics, index, slot, now, zone)
        if (bumpRevision) return edited

        // 次要主版本只追加排除值，保留其 SEQUENCE/DTSTAMP，避免改变其它实例的胜者。
        val original = IcsDocument.parse(ics)
        val node = original.findComponents("VEVENT")[index]
        require(node.hasEnd)
        val editedNode = IcsDocument.parse(edited).findComponents("VEVENT")[index]
        val previous = node.props("EXDATE").mapTo(hashSetOf()) { it.raw }
        val newExdate = requireNotNull(editedNode.props("EXDATE").singleOrNull { it.raw !in previous })
        return IcsDocument(original.lines.toMutableList().apply { add(node.end, newExdate) }).serialize(preserveFolding = true)
    }

    private fun reindex(event: Event, raw: String, zone: ZoneId): Pair<String, EventIndex>? {
        val sources = normalizer.read(event.copy(icalendarData = raw)).filter {
            !it.ambiguousIdentity && it.node?.hasEnd == true && !it.hasInvalidStart()
        }
        val ordered = sources.sortedWith(compareBy({ it.key.uid != event.uid }, { it.key.uid == event.uid && it.hasRid }, { it.ref.index }))
        val indices = IcsDocument.parse(raw).findComponents("VEVENT").indices
        for (source in ordered) {
            val uid = source.key.uid
            try {
                // 索引选中的源组件。写回仍使用含全部剩余组件的原文。
                val selected = requireNotNull(editor.removeComponents(raw, indices.toSet() - source.ref.index, Instant.EPOCH, zone))
                return uid to editor.index(selected, uid, zone)
            } catch (_: IllegalArgumentException) {
                // 源序中继续找可索引的组件。
            } catch (_: DateTimeException) {
                // 超出可索引的时间范围。
            }
        }
        return null
    }

    private fun SqlTx.apply(edit: ResourceEdit, intent: OccurrenceId, now: Instant) {
        val (event, queued, raw, indexed, dependencies, submitted) = edit
        val nowMs = now.toEpochMilli()
        // 同一毫秒内连改也必须让正在上传旧原文的确认识别到新版本。
        if (queued?.isMoveCleanupOnly == true && submitted == null && event.remoteHref != null) {
            // 仅清理态意味着步骤 1 已获服务器确认：行此刻的正文就是已确认上传的那一份，按「已确认」尝试留痕（不是无结果的投影记录）
            insertPutAttempt(
                queued, event, event.remoteHref!!, PutCondition.IF_NONE_MATCH_ANY, null, PutResult.CONFIRMED, null, nowMs,
            )?.let { projectPutSubmission(event.id, it) }
        }
        val version = maxOf(nowMs, event.updatedAtMs + 1)
        val op = if (raw == null) NewOp.Delete() else NewOp.Update(event.calendarId)
        val pendingCreate = submitted?.takeIf { raw == null && queued?.opKind == OutboxOpKind.CREATE }
        val merged = if (pendingCreate == null) {
            outbox.merge(queued, event, op, nowMs)
        } else {
            // PUT 已开始且尚未确认，不能把 CREATE 当作从未上传而撤销。
            outbox.merge(null, event, NewOp.Delete(pendingCreate.href), nowMs)
        }
        if (merged == null) {
            exec("DELETE FROM events WHERE id = ?", event.id)
            return
        }
        if (indexed == null) {
            exec(
                """UPDATE events SET sync_status = 'DELETED_LOCAL', deleted_at_ms = ?, last_error = NULL,
                   remote_href = COALESCE(remote_href, ?), updated_at_ms = ? WHERE id = ?""",
                nowMs, pendingCreate?.href, version, event.id,
            )
        } else {
            val (uid, index) = indexed
            val status = if (event.syncStatus == SyncStatus.NEW_LOCAL) SyncStatus.NEW_LOCAL else SyncStatus.MODIFIED_LOCAL
            writeEventIndex(event.id, checkNotNull(raw), index, version, ", uid = ?, sync_status = ?, last_error = NULL", uid, status.storageKey)
        }
        writeOutbox(merged)
        for (masterId in dependencies) {
            exec(
                "INSERT OR IGNORE INTO series_removal_guards(event_id, occurrence_key, master_event_id) VALUES (?, ?, ?)",
                event.id, DefaultOccurrenceIdCodec.encode(intent), masterId,
            )
        }
    }

    private data class ResourceEdit(
        val event: Event,
        val queued: OutboxEntry?,
        val raw: String?,
        val indexed: Pair<String, EventIndex>?,
        val dependencies: Set<String>,
        val submitted: PutSubmission?,
    )
}

internal fun seriesRows(rows: List<Event>, key: SeriesKey): ExpectedRows {
    val normalizer = ResourceNormalizer()
    return rows.filter { row -> normalizer.read(row).any { it.key == key } }.associateBy { it.id }
}

internal fun ComponentSpec.exclusionProbeZones(slot: RecurrenceSlot, zone: ZoneId): List<ZoneId> =
    if (slot is RecurrenceSlot.ExactInstant && parsed?.dtStart?.let { !it.isDateOnly && !it.isUtc && it.tzid == null } == true) {
        // 浮动主的 DATE 排除会按设备时区匹配绝对槽。UTC 与两端覆盖所有可能的民用日。
        listOf(zone, ZoneOffset.UTC, ZoneOffset.MIN, ZoneOffset.MAX)
    } else listOf(zone)

/** 用本组件的时区作用域验证原槽。 */
internal fun ComponentSpec.suppresses(slot: RecurrenceSlot, zone: ZoneId): Boolean {
    if (cancelled) return true
    val event = parsed ?: return false
    val exclusions = compile(ExclusionInput(event.dtStart, event.exdates, zones), startZone(ZoneOffset.UTC))
    return exclusions.excludes(slot, startZone(zone))
}
