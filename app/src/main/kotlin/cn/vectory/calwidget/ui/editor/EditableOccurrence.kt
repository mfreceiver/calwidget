package cn.vectory.calwidget.ui.editor

import cn.vectory.calwidget.core.ical.IcsDocument
import cn.vectory.calwidget.core.ical.IcsText
import cn.vectory.calwidget.core.model.SyncStatus
import cn.vectory.calwidget.core.series.ResolvedOccurrence

/** 完整编辑器按资源行的索引 UID 打开主组件。确认它会编辑快照中选定的主组件。 */
internal fun ResolvedOccurrence.editorRowId(): String? {
    val source = master ?: return null
    val event = source.event
    if (event.uid != id.seriesKey.uid || event.recurrenceId != null || event.deletedAtMs != null ||
        event.syncStatus !in setOf(SyncStatus.CLEAN, SyncStatus.NEW_LOCAL, SyncStatus.MODIFIED_LOCAL)
    ) return null
    val doc = IcsDocument.parse(event.icalendarData)
    val masterNode = doc.findComponents("VEVENT").getOrNull(source.index) ?: return null
    val scope = doc.findComponents("VCALENDAR").firstOrNull() ?: doc.root
    val editorNode = scope.findAll("VEVENT").firstOrNull {
        it.prop("RECURRENCE-ID") == null && it.prop("UID")?.value?.let(IcsText::unescape) == event.uid
    }
    return event.id.takeIf { editorNode?.begin == masterNode.begin }
}
