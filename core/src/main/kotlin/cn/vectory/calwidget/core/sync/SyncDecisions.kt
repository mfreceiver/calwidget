package cn.vectory.calwidget.core.sync

import cn.vectory.calwidget.core.caldav.EtagNormalizer
import cn.vectory.calwidget.core.ical.IcsDocument
import cn.vectory.calwidget.core.model.OutboxEntry
import kotlinx.coroutines.CancellationException

/** 强标签对应的正文配对优先，已存在配对时禁止回退到目标副本。 */
internal fun mayResumeSourceDelete(
    prior: String,
    current: String?,
    hasPair: () -> Boolean,
    matchesPair: () -> Boolean,
    matchesTarget: () -> Boolean,
): Boolean = EtagNormalizer.sameStrong(prior, current) && if (hasPair()) matchesPair() else matchesTarget()

/** 仅采纳已提交的整个资源，避免同 UID 的旧内容被当作本次写入成功。 */
internal fun sameGenerationAndTarget(currentOp: OutboxEntry, expectedGeneration: Long?, expectedTargetCalendarId: String?): Boolean =
    (expectedGeneration == null || currentOp.generation == expectedGeneration) &&
        (expectedTargetCalendarId == null || currentOp.targetCalendarId == expectedTargetCalendarId)

internal fun classifyIcsComponentKind(ics: String): String {
    val doc = try {
        IcsDocument.parse(ics)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        return "UNKNOWN"
    }
    val hasEvent = doc.findComponents("VEVENT").isNotEmpty()
    val hasTodo = doc.findComponents("VTODO").isNotEmpty()
    return when {
        hasEvent && hasTodo -> "MIXED_UNSUPPORTED"
        hasEvent -> "VEVENT"
        hasTodo -> "VTODO"
        else -> "UNKNOWN"
    }
}
