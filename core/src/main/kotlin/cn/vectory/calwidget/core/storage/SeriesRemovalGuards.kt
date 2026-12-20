package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Event
import cn.vectory.calwidget.core.model.OutboxEntry
import cn.vectory.calwidget.core.model.OutboxOpKind
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import cn.vectory.calwidget.core.series.ResourceNormalizer
import cn.vectory.calwidget.core.series.SeriesKey
import cn.vectory.calwidget.core.series.SourceComponent
import java.time.ZoneId

enum class SeriesRemovalBlockReason {
    INVALID_GUARD,
    MASTER_STILL_IN_OUTBOX,
    MASTER_CONFLICT,
    MASTER_ERROR,
    MASTER_REMOVAL_UNCONFIRMED,
    MASTER_NOT_EXCLUDED_REMOTELY,
    MASTER_PATH_UNAVAILABLE,
    MASTER_GONE,
    MASTER_CHANGED_REMOTELY,
}

data class SeriesRemovalBlock(
    val seriesKey: SeriesKey?,
    // Recurring 标识原槽，Single 标识移除整组，旧队列可能缺少意图。
    val intent: OccurrenceId?,
    val reason: SeriesRemovalBlockReason,
) {
    internal fun storedError(): String = buildString {
        append("SERIES_REMOVAL_BLOCKED reason=").append(reason.name)
        if (intent != null) {
            append(" intent=").append(DefaultOccurrenceIdCodec.encode(intent))
        } else if (seriesKey != null) {
            append(" series=").append(DefaultOccurrenceIdCodec.encode(OccurrenceId.Single(seriesKey)))
        }
    }
}

internal fun SqlTx.clearSeriesRemovalGuards(eventId: String) {
    exec("DELETE FROM series_removal_guards WHERE event_id = ?", eventId)
}

internal data class RemoteMasterCheck(val event: Event, val intent: OccurrenceId.Recurring)

internal class SeriesRemovalGuards {
    private val normalizer = ResourceNormalizer()

    fun isMasterResource(event: Event): Boolean = normalizer.read(event).any { it.node != null && !it.hasRid }

    /** 本地证据齐备后，返回仍需在服务器上核验的主资源。 */
    fun readiness(tx: SqlTx, op: OutboxEntry, event: Event, zone: ZoneId): PushReadiness {
        val confirmed = linkedMapOf<String, RemoteMasterCheck>()
        val records = tx.query(
            """SELECT occurrence_key, master_event_id FROM series_removal_guards
                WHERE event_id = ? ORDER BY occurrence_key, master_event_id""", event.id,
        ) { it.string(0) to it.string(1) }.groupBy({ it.first }, { it.second })

        val checks = mutableMapOf<SeriesKey, MutableMap<OccurrenceId, List<String>>>()
        for ((token, masterIds) in records) {
            val intent = DefaultOccurrenceIdCodec.decode(token)
                ?: return PushReadiness.Blocked(SeriesRemovalBlock(null, null, SeriesRemovalBlockReason.INVALID_GUARD))
            checks.getOrPut(intent.seriesKey) { mutableMapOf() }[intent] = masterIds
        }
        // 旧版队列及无主命令用墓碑原文重新识别同资源的全部 UID。
        if (op.opKind == OutboxOpKind.DELETE) {
            val original = normalizer.read(event)
            val inline = original.filterNot { it.hasRid }.mapTo(hashSetOf()) { it.key }
            for (source in original.filter { it.hasRid && it.key !in inline }) {
                checks.getOrPut(source.key) { mutableMapOf() }
            }
        }
        for ((key, intents) in checks) {
            val calendarRows = tx.selectEvents(
                "calendar_id = ? OR id IN (SELECT event_id FROM sync_outbox WHERE old_calendar_id = ?)",
                arrayOf(key.calendarId, key.calendarId),
            )
            // 主 UID 已从多 UID 资源移除时，原行仍须收到 UPDATE/MOVE 的确认。
            for ((intent, masterIds) in intents) {
                for (masterId in masterIds) {
                    if (masterId == event.id) continue
                    val row = tx.selectEventById(masterId) ?: continue
                    val reason = tx.unconfirmedMaster(row) ?: continue
                    return PushReadiness.Blocked(SeriesRemovalBlock(key, intent, reason))
                }
            }
            val removal = intents.keys.filterIsInstance<OccurrenceId.Single>().firstOrNull()
            val slots = intents.keys.filterIsInstance<OccurrenceId.Recurring>()
            for (row in calendarRows) {
                if (row.id == event.id) continue
                val scoped = if (row.calendarId == key.calendarId) row else row.copy(calendarId = key.calendarId)
                val masters = normalizer.read(scoped).filter { it.key == key && !it.hasRid }
                if (masters.isEmpty()) continue
                val reason = tx.unconfirmedMaster(row)
                if (reason != null) {
                    return PushReadiness.Blocked(SeriesRemovalBlock(key, intents.keys.firstOrNull(), reason))
                }
                if (removal != null) {
                    return PushReadiness.Blocked(SeriesRemovalBlock(key, removal, SeriesRemovalBlockReason.MASTER_REMOVAL_UNCONFIRMED))
                }
                for (intent in slots) {
                    if (row.remoteHref == null || masters.any { !excludesOriginalSlot(it, intent, zone) }) {
                        val missingEvidence = if (row.remoteHref == null) SeriesRemovalBlockReason.MASTER_PATH_UNAVAILABLE
                        else SeriesRemovalBlockReason.MASTER_NOT_EXCLUDED_REMOTELY
                        return PushReadiness.Blocked(SeriesRemovalBlock(key, intent, missingEvidence))
                    }
                    confirmed.putIfAbsent(row.id, RemoteMasterCheck(row, intent))
                }
            }
        }
        return PushReadiness.Ready(confirmed.values.toList())
    }

    private fun SqlTx.unconfirmedMaster(row: Event): SeriesRemovalBlockReason? = when {
        row.syncStatus == SyncStatus.CONFLICT -> SeriesRemovalBlockReason.MASTER_CONFLICT
        row.syncStatus == SyncStatus.ERROR -> SeriesRemovalBlockReason.MASTER_ERROR
        row.syncStatus != SyncStatus.CLEAN || selectOutbox(row.id) != null -> SeriesRemovalBlockReason.MASTER_STILL_IN_OUTBOX
        else -> null
    }

    private fun excludesOriginalSlot(source: SourceComponent, intent: OccurrenceId.Recurring, zone: ZoneId): Boolean {
        if (source.ambiguousIdentity || (!source.cancelled && (source.hasInvalidStart() || source.hasInvalidBaseLists()))) {
            return false
        }
        val master = normalizer.bind(source, zone, null)
        return master.exclusionProbeZones(intent.originalSlot, zone).all { master.suppresses(intent.originalSlot, it) }
    }
}
