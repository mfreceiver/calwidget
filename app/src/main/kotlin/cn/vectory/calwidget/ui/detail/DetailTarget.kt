package cn.vectory.calwidget.ui.detail

import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.storage.LegacyOccurrenceRef
import cn.vectory.calwidget.core.storage.LegacyResolveResult
import cn.vectory.calwidget.core.storage.SeriesRepository
import cn.vectory.calwidget.data.OCCURRENCE_READ_BUDGET
import java.time.ZoneId

internal sealed interface DetailTarget {
    data class Token(val value: String) : DetailTarget
    data class Legacy(val ref: LegacyOccurrenceRef) : DetailTarget
    data class Resource(val rowId: String) : DetailTarget
    data object Expired : DetailTarget
}

internal fun readOccurrenceDetail(series: SeriesRepository, target: DetailTarget, zone: ZoneId): LegacyResolveResult =
    when (target) {
        is DetailTarget.Token -> DefaultOccurrenceIdCodec.decode(target.value)?.let {
            LegacyResolveResult.Found(series.lookup(it, zone, OCCURRENCE_READ_BUDGET))
        } ?: LegacyResolveResult.Expired
        is DetailTarget.Legacy -> series.resolveLegacy(target.ref, zone, OCCURRENCE_READ_BUDGET)
        else -> LegacyResolveResult.Expired
    }

internal fun legacyDetailTarget(
    eventId: String?,
    conflict: Boolean,
    occurrenceStart: String?,
    allDayDate: String?,
    targetStart: String?,
    targetDate: String?,
): DetailTarget {
    val id = eventId?.takeIf { it.isNotBlank() } ?: return DetailTarget.Expired
    if (conflict) return DetailTarget.Resource(id)
    val fields = listOf(occurrenceStart, allDayDate, targetStart, targetDate).map { it?.takeIf(String::isNotEmpty) }
    val values = fields.map { it?.toLongOrNull() }
    if (fields.indices.any { fields[it] != null && values[it] == null }) return DetailTarget.Expired
    return DetailTarget.Legacy(LegacyOccurrenceRef(id, values[0], values[1], values[2], values[3]))
}
