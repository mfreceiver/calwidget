package cn.vectory.calwidget.core.ical

/** Evidence used by storage to conservatively identify calendar resources. */
object ResourceIcsEvidence {
    private val editor = VTodoEditor()

    fun validTodoWithUid(ics: String, uid: String?): Boolean =
        editor.classify(ics) == null && editor.parse(ics)?.uid == uid

    fun todoHasUid(ics: String, uid: String?): Boolean = editor.parse(ics)?.uid == uid

    fun representationFingerprint(ics: String): String? = editor.representationFingerprint(ics)

    private val contentName = Regex("[A-Za-z0-9-]+")

    /** 缺失或损坏的结构保留未知标记，只有明确无 RDATE 才返回 false。 */
    fun resourceHasRdate(ics: String): Boolean {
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

    /** A deliberately narrow proof: one master and the complete unfolded document must match. */
    fun sameTodoExceptRevision(a: String, b: String, uid: String): Boolean {
        fun normalized(text: String): List<String>? {
            if (text.startsWith("\uFEFF")) return null
            val physical = text.split(Regex("\r\n|\r|\n"))
            if (physical.dropLastWhile { it.isEmpty() }.any { it.isEmpty() }) return null
            if (physical.firstOrNull()?.firstOrNull()?.isWhitespace() == true) return null
            if (IcsDocument.representationFingerprint(text) == null) return null
            val doc = IcsDocument.parse(text)
            val todos = doc.findComponents("VTODO")
            if (todos.size != 1) return null
            val todo = todos.single()
            val uids = todo.props.map { doc.lines[it] }.filter { it.name.equals("UID", true) }
            if (uids.size != 1 || uids.single().value != uid) return null
            val ignored = todo.props.filter { doc.lines[it].name.uppercase() in setOf("DTSTAMP", "LAST-MODIFIED", "SEQUENCE") }.toSet()
            return doc.lines.mapIndexedNotNull { index, line -> if (index in ignored) null else line.raw }
        }
        val left = normalized(a) ?: return false
        return left == normalized(b)
    }

}
