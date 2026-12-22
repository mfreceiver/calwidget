package cn.vectory.calwidget.ui.editor

import android.os.Bundle
import androidx.core.os.bundleOf
import java.time.LocalDate
import java.time.LocalTime

/** 从快捷创建交给目标编辑器导航项的草稿。 */
object DraftHandoff {
    const val EXTRA_TODO = "todoQuickHandoff"
    const val KEY_HANDOFF = "quick_create_handoff"
    const val EXTRA_HANDOFF = "cn.vectory.calwidget.extra.DRAFT_HANDOFF"

    data class Pending(
        val sessionId: String,
        val title: String,
        val calendarId: String?,
        val allDay: Boolean,
        val startDate: LocalDate,
        val startTime: LocalTime,
        /** 全天结束日期包含最后一天。 */
        val endDate: LocalDate,
        val endTime: LocalTime,
    ) {
        fun toBundle(): Bundle = bundleOf(
            "sessionId" to sessionId, "title" to title, "calendarId" to calendarId,
            "allDay" to allDay, "startDate" to startDate.toString(), "startTime" to startTime.toString(),
            "endDate" to endDate.toString(), "endTime" to endTime.toString(),
        )
    }

    // Bundle 的单值 getter 会把类型错误折算成缺省值，需要检查原始类型。
    @Suppress("DEPRECATION")
    fun fromBundle(bundle: Bundle): Pending? = runCatching {
        val calendarId = bundle["calendarId"]
        require(bundle.containsKey("calendarId") && (calendarId == null || calendarId is String && calendarId.isNotBlank()))
        Pending(
            sessionId = (bundle["sessionId"] as String).also { require(it.isNotBlank()) },
            title = bundle["title"] as String,
            calendarId = calendarId,
            allDay = bundle["allDay"] as Boolean,
            startDate = LocalDate.parse(bundle["startDate"] as String),
            startTime = LocalTime.parse(bundle["startTime"] as String),
            endDate = LocalDate.parse(bundle["endDate"] as String),
            endTime = LocalTime.parse(bundle["endTime"] as String),
        ).also { require(!it.endDate.isBefore(it.startDate)) }
    }.getOrNull()
}
