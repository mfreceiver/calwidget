package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.ical.IcsDocument

private val contentName = Regex("[A-Za-z0-9-]+")

/** 缺失或损坏的结构保留未知标记，只有明确无 RDATE 才返回 false。 */
internal fun resourceHasRdate(ics: String): Boolean {
    val components = ArrayDeque<String>()
    var sawEvent = false
    for (line in IcsDocument.parse(ics).lines) {
        if (!contentName.matches(line.name) || line.raw == line.name) return true
        when (val name = line.name.uppercase()) {
            "BEGIN" -> {
                val component = line.value.uppercase()
                if (!contentName.matches(component) || line.paramsText.isNotEmpty()) return true
                if (components.isEmpty() && component != "VCALENDAR") return true
                if (component == "VEVENT") {
                    if (components.lastOrNull() != "VCALENDAR") return true
                    sawEvent = true
                }
                components.addLast(component)
            }
            "END" -> if (line.paramsText.isNotEmpty() || components.removeLastOrNull() != line.value.uppercase()) {
                return true
            }
            else -> {
                if (components.isEmpty()) return true
                if (name == "RDATE" && components.last() == "VEVENT") return true
            }
        }
    }
    return !sawEvent || components.isNotEmpty()
}
