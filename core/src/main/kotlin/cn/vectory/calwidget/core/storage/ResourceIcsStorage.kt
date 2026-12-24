package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.ical.ResourceIcsEvidence

internal fun resourceHasRdate(ics: String): Boolean = ResourceIcsEvidence.resourceHasRdate(ics)
internal fun sameTodoExceptRevision(a: String, b: String, uid: String): Boolean = ResourceIcsEvidence.sameTodoExceptRevision(a, b, uid)
internal fun validTodoWithUid(ics: String, uid: String?): Boolean = ResourceIcsEvidence.validTodoWithUid(ics, uid)
internal fun todoHasUid(ics: String, uid: String?): Boolean = ResourceIcsEvidence.todoHasUid(ics, uid)
internal fun resourceFingerprint(ics: String): String? = ResourceIcsEvidence.representationFingerprint(ics)
