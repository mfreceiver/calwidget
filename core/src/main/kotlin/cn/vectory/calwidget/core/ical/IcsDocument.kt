package cn.vectory.calwidget.core.ical

/**
 * 无损 iCalendar 行模型（RFC 5545 §3.1，docs/DESIGN.md §5 第 1 点）。
 *
 * - [parse] 只做「拆物理行 → 合并续行」：每条内容行的原文（名称、参数、值，含未知 `X-` 属性与未知参数）逐字保存在
 *   [IcsContentLine.raw]；VTIMEZONE / VALARM / VTODO / VJOURNAL 等嵌套组件原样保留；
 * - [root] 提供组件树视图（只读，索引指向 [lines]）；
 * - [serialize] 输出 `\r\n` 行尾并按 75 UTF-8 字节折行（续行以单个空格开头、不切断多字节字符）。
 *   `preserveFolding = true` 时未改动的行沿用原文折行形态——外科编辑只重折改动过的行。
 *
 * 本类不可变：编辑 = 复制 [lines] 修改后构造新的 IcsDocument。
 */
class IcsDocument(val lines: List<IcsContentLine>) {

    /** 顶层块：组件树之外游离的属性行 + 根组件（正常输入下只有一个 VCALENDAR）。 */
    val root: IcsBlock = IcsBlock.build(lines)

    /** 深度优先（文档顺序）收集所有名为 [name] 的组件，含嵌套组件。名称大小写不敏感。 */
    fun findComponents(name: String): List<IcsNode> = root.children.flatMap { it.findComponents(name) }

    /**
     * 序列化。[preserveFolding]=false（规范形态：每行按 75 字节重新折行）；
     * =true 时凡带原文物理行的内容行原样输出，新建 / 改动过的行按 75 字节折行。
     */
    fun serialize(preserveFolding: Boolean = false): String {
        val sb = StringBuilder(lines.size * 48)
        for (line in lines) {
            val physical = if (preserveFolding && line.physicalLines != null) line.physicalLines else fold(line.raw)
            for (p in physical) sb.append(p).append("\r\n")
        }
        return sb.toString()
    }

    companion object {
        /** RFC 5545 §3.1：每行最多 75 UTF-8 字节（不含行终止符）。 */
        const val LINE_BYTES_LIMIT = 75

        /**
         * 解析：按 `\r\n` / `\n` / `\r` 拆物理行，`[ \t]` 开头的续行合并到上一行（`\r\n[ \t]` / `\n[ \t]` / `\r[ \t]`），
         * 空行丢弃，UTF-8 BOM 剥离；其余内容逐字保留。
         */
        fun parse(text: String): IcsDocument {
            val physical = splitPhysicalLines(text.removePrefix("\uFEFF"))
            val content = ArrayList<IcsContentLine>(physical.size)
            val current = StringBuilder()
            val currentPhysical = ArrayList<String>()

            fun flush() {
                if (currentPhysical.isNotEmpty()) {
                    content += IcsContentLine(current.toString(), currentPhysical.toList())
                    current.setLength(0)
                    currentPhysical.clear()
                }
            }

            for (p in physical) {
                if (p.isEmpty()) continue
                val startsWithSpace = p[0] == ' ' || p[0] == '\t'
                if (startsWithSpace && currentPhysical.isNotEmpty()) {
                    current.append(p, 1, p.length)
                } else {
                    flush()
                    if (startsWithSpace) current.append(p, 1, p.length) else current.append(p)
                }
                currentPhysical += p
            }
            flush()
            return IcsDocument(content)
        }

        /**
         * 整份表示的明确指纹：解析后的内容行（续行已合并、行尾已归一）按原顺序拼接后取 SHA-256 十六进制。
         * 折行形态、行尾风格、BOM 等传输差异不改变指纹；任何内容行（含 `X-` 属性与嵌套组件）的增删改都会改变它。
         * 行内值尾部的空白属于版本的一部分（`SUMMARY:Initial ` 与 `SUMMARY:Initial` 是两个远端版本）：指纹不裁掉行尾空白，
         * 否则「同标签下正文只多了尾随空格」会被当成未换版。
         * 文本解析不出来（不是 iCalendar）时返回 `null`——调用方必须按「没有指纹、不得当作匹配」处理。
         */
        fun representationFingerprint(text: String): String? {
            val document = parse(text)
            if (!isWellFormedCalendar(document)) return null
            val canonical = document.lines.joinToString("\n") { line -> line.raw }
            return sha256Hex(canonical)
        }

        /** 整篇恰好是一个闭合的 `VCALENDAR` 组件（可含嵌套组件，全部闭合），顶层没有游离的属性行；[parse] 本身宽容，不替调用方把关。 */
        private fun isWellFormedCalendar(document: IcsDocument): Boolean {
            val root = document.root
            if (root.props.isNotEmpty() || root.children.size != 1) return false
            val calendar = root.children.single()
            if (!IcsText.nameEquals(calendar.name, "VCALENDAR") || !calendar.hasEnd) return false
            fun allClosed(node: IcsNode): Boolean = node.hasEnd && node.children.all(::allClosed)
            return calendar.children.all(::allClosed)
        }

        private fun sha256Hex(text: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            val out = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xff
                out.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
            }
            return out.toString()
        }

        private const val HEX = "0123456789abcdef"
    }
}

/** 内容行参数（如 `TZID=Asia/Shanghai`、`VALUE=DATE`、`MEMBER="mailto:a@b:c"`）；名称大小写不敏感，值已去引号。 */
data class IcsParam(val name: String, val values: List<String>) {
    fun firstValue(): String? = values.firstOrNull()
}

/**
 * 一条已合并续行的内容行：`name *( ";" param ) ":" value`。
 * 原文逐字保存在 [raw]；[name] / [params] / [value] 为解析视图（参数值可含引号内的 `:` 与 `;`）。
 * [physicalLines] 记录原文中的物理行（折行形态）；新建或改动过的行该字段为 null，序列化时按 75 字节折行。
 */
class IcsContentLine(val raw: String, val physicalLines: List<String>? = null) {
    /** 属性 / 组件名原文（`BEGIN` / `END` 亦为普通内容行）。 */
    val name: String
    /** 参数原文（含前导 `;`），无参数时为空串。 */
    val paramsText: String
    val params: List<IcsParam>
    /** 第一个不在引号内的 `:` 之后的全部文本（未反转义）。 */
    val value: String
    private val valuePrefix: String

    init {
        var i = 0
        var inQuotes = false
        var nameEnd = -1
        var colon = -1
        scan@ while (i < raw.length) {
            val c = raw[i]
            if (inQuotes) {
                if (c == '"') inQuotes = false
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ';' -> if (nameEnd < 0) nameEnd = i
                    ':' -> {
                        if (nameEnd < 0) nameEnd = i
                        colon = i
                        break@scan
                    }
                }
            }
            i++
        }
        if (colon >= 0) {
            name = raw.substring(0, nameEnd)
            paramsText = raw.substring(nameEnd, colon)
            valuePrefix = raw.substring(0, colon + 1)
            value = raw.substring(colon + 1)
        } else {
            name = raw
            paramsText = ""
            valuePrefix = "$raw:"
            value = ""
        }
        params = parseParams(paramsText)
    }

    fun param(name: String): IcsParam? = params.firstOrNull { IcsText.nameEquals(it.name, name) }

    fun paramValue(name: String): String? = param(name)?.firstValue()

    fun hasParam(name: String, value: String): Boolean =
        param(name)?.values?.any { it.equals(value, ignoreCase = true) } == true

    /** 仅替换值，名称与参数原文（含未知参数、顺序）逐字保留。 */
    fun withValue(newValue: String): IcsContentLine = IcsContentLine(valuePrefix + newValue)

    /** 替换参数串（[newParamsText] 为空或以 `;` 开头），值与名称原文保留。 */
    fun withParamsText(newParamsText: String): IcsContentLine =
        IcsContentLine(name + normalizeParamsText(newParamsText) + ":" + value)

    override fun toString(): String = raw

    companion object {
        fun of(name: String, value: String, paramsText: String = ""): IcsContentLine =
            IcsContentLine(name + normalizeParamsText(paramsText) + ":" + value)

        fun begin(component: String): IcsContentLine = IcsContentLine("BEGIN:$component")

        fun end(component: String): IcsContentLine = IcsContentLine("END:$component")

        private fun normalizeParamsText(paramsText: String): String =
            if (paramsText.isEmpty() || paramsText.startsWith(";")) paramsText else ";$paramsText"

        private fun parseParams(paramsText: String): List<IcsParam> {
            if (paramsText.isEmpty()) return emptyList()
            val out = ArrayList<IcsParam>()
            for (part in splitRespectingQuotes(paramsText, ';')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val name = if (eq >= 0) part.substring(0, eq) else part
                val rawValues = if (eq >= 0) part.substring(eq + 1) else ""
                val values = if (rawValues.isEmpty()) emptyList() else splitRespectingQuotes(rawValues, ',').map(IcsText::unquote)
                out += IcsParam(name.trim(), values)
            }
            return out
        }

        /** 按不在引号内的 [separator] 切分。 */
        fun splitRespectingQuotes(text: String, separator: Char): List<String> {
            val out = ArrayList<String>()
            val sb = StringBuilder()
            var inQuotes = false
            for (c in text) {
                when {
                    c == '"' -> {
                        inQuotes = !inQuotes
                        sb.append(c)
                    }
                    c == separator && !inQuotes -> {
                        out += sb.toString()
                        sb.setLength(0)
                    }
                    else -> sb.append(c)
                }
            }
            out += sb.toString()
            return out
        }
    }
}

/** 一个行范围（整篇文档或某个组件）的结构视图：直接属性行索引 + 直接子组件（文档顺序）。 */
interface IcsContainer {
    val lines: List<IcsContentLine>
    val props: List<Int>
    val children: List<IcsNode>

    /** 第一个名为 [name] 的直接属性（大小写不敏感），不存在返回 null。 */
    fun prop(name: String): IcsContentLine? = props.firstOrNull { IcsText.nameEquals(lines[it].name, name) }?.let { lines[it] }

    /** 所有名为 [name] 的直接属性。 */
    fun props(name: String): List<IcsContentLine> = props.filter { IcsText.nameEquals(lines[it].name, name) }.map { lines[it] }

    /** 深度优先收集名为 [componentName] 的后代组件（不含自身）。 */
    fun findAll(componentName: String): List<IcsNode> = children.flatMap { it.findComponents(componentName) }
}

/**
 * 组件节点：`lines[begin]` 为 `BEGIN:<name>`，`lines[end]` 为 `END:<name>`（原文未闭合时 [end] == lines.size）。
 * [props] 为直接属于本组件的属性行索引（不含嵌套组件内的行），[children] 为直接子组件（文档顺序）。
 */
class IcsNode(
    override val lines: List<IcsContentLine>,
    val name: String,
    val begin: Int,
    val end: Int,
    override val props: List<Int>,
    override val children: List<IcsNode>,
) : IcsContainer {
    val hasEnd: Boolean get() = end < lines.size

    /** 组件正文（不含 BEGIN / END 行）。 */
    val bodyLines: List<IcsContentLine> get() = lines.subList(begin + 1, end)

    /** 含 BEGIN / END 的完整组件行（未闭合时不含 END）。 */
    val componentLines: List<IcsContentLine> get() = lines.subList(begin, if (hasEnd) end + 1 else end)

    /** 深度优先收集名为 [componentName] 的后代组件（含自身）。 */
    fun findComponents(componentName: String): List<IcsNode> = buildList {
        if (IcsText.nameEquals(name, componentName)) add(this@IcsNode)
        for (child in children) addAll(child.findComponents(componentName))
    }

    override fun toString(): String = "$name[$begin..$end]"
}

/** 一个扁平范围（整篇文档或某个组件正文）的结构视图：直接属性行索引 + 直接子组件。 */
class IcsBlock(
    override val lines: List<IcsContentLine>,
    override val props: List<Int>,
    override val children: List<IcsNode>,
) : IcsContainer {
    companion object {
        /** 宽容构建：`END` 与栈顶名称不匹配也照常闭合；游离的 `END` 忽略；未闭合的组件延伸到列表末尾。 */
        fun build(lines: List<IcsContentLine>): IcsBlock {
            val rootProps = ArrayList<Int>()
            val rootChildren = ArrayList<IcsNode>()
            val stack = ArrayDeque<Partial>()
            for (i in lines.indices) {
                val line = lines[i]
                when (line.name.trim().uppercase()) {
                    "BEGIN" -> stack.addLast(Partial(line.value.trim(), i))
                    "END" -> {
                        val top = stack.removeLastOrNull() ?: continue
                        top.end = i
                        attach(top, stack, rootChildren, lines)
                    }
                    else -> (stack.lastOrNull()?.props ?: rootProps).add(i)
                }
            }
            while (stack.isNotEmpty()) {
                val top = stack.removeLast()
                top.end = lines.size
                attach(top, stack, rootChildren, lines)
            }
            return IcsBlock(lines, rootProps, rootChildren)
        }

        private fun attach(node: Partial, stack: ArrayDeque<Partial>, rootChildren: MutableList<IcsNode>, lines: List<IcsContentLine>) {
            val built = node.toNode(lines)
            (stack.lastOrNull()?.children ?: rootChildren).add(built)
        }

        private class Partial(val name: String, val begin: Int) {
            var end = 0
            val props = ArrayList<Int>()
            val children = ArrayList<IcsNode>()
            fun toNode(lines: List<IcsContentLine>) = IcsNode(lines, name, begin, end, props.toList(), children.toList())
        }
    }
}
