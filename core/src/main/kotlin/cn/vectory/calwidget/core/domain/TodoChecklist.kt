package cn.vectory.calwidget.core.domain

/** Markdown task lines in a VTODO DESCRIPTION. Other text is never rewritten implicitly. */
object TodoChecklist {
    private val item = Regex("^([ \t]*- \\[)([ xX])(\\] )(.*)$")

    data class Item(val text: String, val checked: Boolean)

    /** Convert nonblank lines to task lines, preserving existing task markers. */
    fun toChecklist(text: String): String = if (isPureChecklist(text)) text else text.lines().filter { it.isNotBlank() }
        .joinToString("\n") { if (item.matches(it)) it else "- [ ] $it" }

    fun items(text: String): List<Item> = if (!isPureChecklist(text)) emptyList() else
        text.lines().mapNotNull(item::matchEntire).map { Item(it.groupValues[4], it.groupValues[2] != " ") }

    fun toggle(text: String, index: Int): String {
        if (!isPureChecklist(text) || index < 0) return text
        val matches = Regex("(?m)^([ \t]*- \\[)([ xX])(\\] )").findAll(text).toList()
        val match = matches.getOrNull(index) ?: return text
        val position = match.groups[2]!!.range.first
        return text.replaceRange(position, position + 1, if (text[position] == ' ') "x" else " ")
    }

    private fun taskRanges(text: String): List<IntRange> =
        Regex("[^\\r\\n]+").findAll(text).filter { item.matches(it.value) }.map { it.range }.toList()

    /** Edit only the selected task line; interpret Markdown only when pasting multiple lines. */
    fun edit(text: String, index: Int, edited: String): String {
        if (!isPureChecklist(text)) return text
        val range = taskRanges(text).getOrNull(index) ?: return text
        val old = text.substring(range)
        val match = item.matchEntire(old) ?: return text
        val parts = edited.split("\n").map { it.removeSuffix("\r") }
        val separator = if (text.contains("\r\n")) "\r\n" else "\n"
        val first = if (parts.size > 1 && match.groupValues[4].isEmpty() && item.matches(parts.first())) {
            parts.first()
        } else {
            old.substring(0, match.groups[4]!!.range.first) + parts.first()
        }
        val replacement = (listOf(first) + parts.drop(1).map {
            if (item.matches(it)) it else "- [ ] $it"
        }).joinToString(separator)
        return text.replaceRange(range.first, range.last + 1, replacement)
    }

    fun add(text: String): String {
        if (text.isBlank()) return text + (if (text.isNotEmpty() && !text.endsWith("\n")) "\n" else "") + "- [ ] "
        if (!isPureChecklist(text)) return text
        val separator = if (text.contains("\r\n")) "\r\n" else "\n"
        return text + (if (text.endsWith("\n")) "" else separator) + "- [ ] "
    }

    fun remove(text: String, index: Int): String {
        if (!isPureChecklist(text)) return text
        val range = taskRanges(text).getOrNull(index) ?: return text
        var end = range.last + 1
        if (text.startsWith("\r\n", end)) end += 2 else if (text.startsWith("\n", end)) end++
        return text.removeRange(range.first, end)
    }

    /** Move task lines between their existing slots, keeping intervening whitespace intact. */
    fun move(text: String, from: Int, to: Int): String {
        if (!isPureChecklist(text)) return text
        val ranges = taskRanges(text)
        if (from !in ranges.indices || to !in ranges.indices || from == to) return text
        val lines = ranges.map { text.substring(it) }.toMutableList()
        lines.add(to, lines.removeAt(from))
        val result = StringBuilder(text)
        for (i in ranges.indices.reversed()) result.replace(ranges[i].first, ranges[i].last + 1, lines[i])
        return result.toString()
    }

    data class Progress(val completed: Int, val total: Int)

    fun isPureChecklist(text: String): Boolean {
        val nonempty = text.lines().filter { it.isNotBlank() }
        return nonempty.isNotEmpty() && nonempty.all { item.matches(it) }
    }

    fun progress(text: String): Progress? {
        if (!isPureChecklist(text)) return null
        val matches = text.lines().mapNotNull(item::matchEntire)
        return Progress(matches.count { it.groupValues[2] != " " }, matches.size)
    }

    /** Preserve whitespace, content and line separators while resetting checked items. */
    fun reset(text: String): String {
        if (!isPureChecklist(text)) return text
        return Regex("(?m)^([ \t]*- \\[)[xX](\\] )").replace(text, "$1 $2")
    }
}
