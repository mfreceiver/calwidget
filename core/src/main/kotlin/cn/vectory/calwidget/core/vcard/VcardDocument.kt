package cn.vectory.calwidget.core.vcard

import java.nio.charset.StandardCharsets

/**
 * vCard 属性参数（如 `TYPE=HOME,VOICE`、`TYPE="HOME,VOICE"`、`PREF`、`VALUE=DATE`）。
 *
 * - [name] 保留原始大小写（比较时大小写不敏感）；
 * - [values] 保留原始值顺序（已去引号）；裸参数（如 `PREF`）的 [values] 为空且 [hasEquals] 为 `false`；
 * - [hasEquals] 区分裸参数 `PREF` 与空值参数 `TYPE=`。
 */
data class VcardParam(
    val name: String,
    val values: List<String>,
    val hasEquals: Boolean = values.isNotEmpty(),
) {
    fun firstValue(): String? = values.firstOrNull()

    fun serialize(): String = if (!hasEquals) {
        name
    } else {
        "$name=${values.joinToString(",") { formatParamValue(it) }}"
    }

    private companion object {
        fun formatParamValue(value: String): String {
            val needsQuote = value.any { it == ',' || it == ';' || it == ':' }
            return if (needsQuote && !(value.length >= 2 && value.startsWith('"') && value.endsWith('"'))) {
                "\"$value\""
            } else {
                value
            }
        }
    }
}

/**
 * vCard 无损逻辑属性模型。
 *
 * - [index] 文档内稳定顺序索引（编辑/删除其余属性时不重排已有属性索引）；
 * - [rawLines] 原始物理行列表（含原始折行形态与原始行尾 `\r\n`/`\n`/`\r`）；
 *   未修改属性序列化时逐字原样输出，修改/新建属性使用按 RFC 2426 / UTF-8 75 字节折行且以 `CRLF` 结尾的新物理行；
 * - [group] 可选属性组前缀（如 `item1`），保留原始大小写；
 * - [name] 大写属性名（如 `TEL`、`X-ABLABEL`、`FN`、`N`）；
 * - [params] 保留参数名大小写与原始值顺序，支持 `TYPE=HOME,VOICE`、多组 `TYPE=`、带引号参数及裸参数；
 * - [rawValue] 展开续行后的原始值，保留转义分隔符（如 `\;`、`\,`、`\n`、`\\`）。
 */
class VcardProperty(
    val index: Int,
    val rawLines: List<String>,
    val group: String?,
    val name: String,
    val params: List<VcardParam>,
    val rawValue: String,
    internal val rawHeader: String? = null,
) {
    /** 构造本属性的逻辑行（未折行、无行尾）。优先使用保留原始参数格式的 [rawHeader]。 */
    fun toLogicalLine(): String {
        val header = rawHeader ?: buildHeader(group, name, params)
        return "$header:$rawValue"
    }

    /** 按参数名大小写不敏感查找所有同名参数。 */
    fun paramsNamed(paramName: String): List<VcardParam> =
        params.filter { it.name.equals(paramName, ignoreCase = true) }

    /** 按参数名大小写不敏感获取首个参数值。 */
    fun paramValue(paramName: String): String? =
        paramsNamed(paramName).firstOrNull()?.firstValue()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VcardProperty) return false
        return index == other.index &&
            rawLines == other.rawLines &&
            group == other.group &&
            name == other.name &&
            params == other.params &&
            rawValue == other.rawValue
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + rawLines.hashCode()
        result = 31 * result + (group?.hashCode() ?: 0)
        result = 31 * result + name.hashCode()
        result = 31 * result + params.hashCode()
        result = 31 * result + rawValue.hashCode()
        return result
    }

    override fun toString(): String = "VcardProperty(index=$index, group=$group, name=$name, params=$params, rawValue=$rawValue)"

    internal companion object {
        fun buildHeader(group: String?, name: String, params: List<VcardParam>): String {
            val sb = StringBuilder()
            if (!group.isNullOrEmpty()) sb.append(group).append('.')
            sb.append(name)
            for (p in params) {
                sb.append(';').append(p.serialize())
            }
            return sb.toString()
        }

        /** 创建修改/新增后的属性，物理行按 UTF-8 75 字节安全折行并使用 `CRLF`。 */
        fun folded(
            index: Int,
            group: String?,
            name: String,
            params: List<VcardParam>,
            rawValue: String,
            rawHeader: String? = null,
        ): VcardProperty {
            val upperName = name.uppercase()
            val header = rawHeader ?: buildHeader(group, upperName, params)
            val logical = "$header:$rawValue"
            val lines = VcardFolding.fold(logical).map { "$it\r\n" }
            return VcardProperty(
                index = index,
                rawLines = lines,
                group = group,
                name = upperName,
                params = params,
                rawValue = rawValue,
                rawHeader = header,
            )
        }
    }
}

/**
 * RFC 2426 / UTF-8 安全折行工具。
 *
 * 首行 ≤ [limit] UTF-8 字节，续行以单个空格开头且含该空格在内 ≤ [limit] UTF-8 字节；
 * 按 Unicode 码点累加字节数，绝不截断多字节 UTF-8 字符或代理对。
 */
object VcardFolding {
    const val LINE_BYTES_LIMIT = 75

    fun fold(line: String, limit: Int = LINE_BYTES_LIMIT): List<String> {
        val total = line.toByteArray(StandardCharsets.UTF_8).size
        if (total <= limit) return listOf(line)
        require(limit >= 5) { "折行上限过小: $limit" }

        val out = ArrayList<String>()
        val sb = StringBuilder()
        var octets = 0
        var i = 0
        while (i < line.length) {
            val codePoint = line.codePointAt(i)
            val bytes = utf8Octets(codePoint)
            val capacity = if (out.isEmpty()) limit else limit - 1
            if (octets + bytes > capacity) {
                out += (if (out.isEmpty()) "" else " ") + sb.toString()
                sb.setLength(0)
                octets = 0
            }
            sb.appendCodePoint(codePoint)
            octets += bytes
            i += Character.charCount(codePoint)
        }
        out += (if (out.isEmpty()) "" else " ") + sb.toString()
        return out
    }

    /** 按 `\r\n` / `\n` / `\r` 拆分物理行，每行末尾保留其原始行尾终止符。 */
    internal fun splitPhysicalLinesPreservingEnding(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val n = text.length
        var start = 0
        var i = 0
        while (i < n) {
            val c = text[i]
            if (c == '\r') {
                val end = if (i + 1 < n && text[i + 1] == '\n') i + 2 else i + 1
                out += text.substring(start, end)
                i = end
                start = i
            } else if (c == '\n') {
                val end = i + 1
                out += text.substring(start, end)
                i = end
                start = i
            } else {
                i++
            }
        }
        if (start < n) out += text.substring(start)
        return out
    }

    /** 剥离单个物理行末尾的行终止符（`\r\n` / `\n` / `\r`）。 */
    internal fun stripLineEnding(line: String): String = when {
        line.endsWith("\r\n") -> line.substring(0, line.length - 2)
        line.endsWith("\n") || line.endsWith("\r") -> line.substring(0, line.length - 1)
        else -> line
    }

    private fun utf8Octets(codePoint: Int): Int = when {
        codePoint < 0x80 -> 1
        codePoint < 0x800 -> 2
        codePoint < 0x10000 -> 3
        else -> 4
    }
}

/**
 * 无损物理行保留的 vCard 3.0 文档模型（不可变）。
 *
 * - 未修改属性序列化时直接输出其原始 [VcardProperty.rawLines]（含原始折行与行尾）；
 * - 修改/新增属性按 RFC 2426 / UTF-8 75 字节上限安全折行并统一使用 `CRLF`；
 * - 兼容 `CRLF` 与 `LF`、UTF-8 BOM、任意长度未折行长行、`[ \t]` 折叠续行；
 * - 不丢弃任何未知属性（`PHOTO`、Base64 折行、`CATEGORIES`、`X-*`、`item1.X-ABLabel` 原样保留）；
 * - vCard 4.0、非 3.0 版本、缺失 `BEGIN:VCARD`/`END:VCARD` 或损坏文本写入 [quarantineReason]。
 */
class VcardDocument(
    val properties: List<VcardProperty>,
    val hasBom: Boolean = false,
    val quarantineReason: String? = null,
) {
    /** 规范化后的 `VERSION` 属性值（去除首尾空白）；缺失时为 `null`。 */
    val version: String?
        get() = firstProperty("VERSION")?.rawValue?.trim()

    /** 返回首个名称匹配 [name]（大小写不敏感）的属性。 */
    fun firstProperty(name: String): VcardProperty? =
        properties.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** 返回所有名称匹配 [name]（大小写不敏感）的属性（保持文档顺序）。 */
    fun findProperties(name: String): List<VcardProperty> =
        properties.filter { it.name.equals(name, ignoreCase = true) }

    /** 按文档内稳定索引 [index] 查找属性。 */
    fun findByIndex(index: Int): VcardProperty? =
        properties.firstOrNull { it.index == index }

    /**
     * 序列化文档：未修改属性直接逐字输出原始物理行（含原始折行与行尾）；
     * 修改或新增属性按 RFC 2426 / UTF-8 75 字节折行并输出 `CRLF`。
     */
    fun serialize(): String {
        val sb = StringBuilder(properties.size * 48)
        if (hasBom) sb.append('\uFEFF')
        for (prop in properties) {
            for (line in prop.rawLines) {
                sb.append(line)
            }
        }
        return sb.toString()
    }

    companion object {
        const val LINE_BYTES_LIMIT = VcardFolding.LINE_BYTES_LIMIT
        const val SUPPORTED_VERSION = "3.0"

        /**
         * 解析 vCard 原始文本。绝不假设输入行 ≤ 75 字节；绝不丢弃任何未知属性。
         */
        fun parse(raw: String): VcardDocument {
            val hasBom = raw.startsWith("\uFEFF")
            val body = if (hasBom) raw.substring(1) else raw
            val physicalLines = VcardFolding.splitPhysicalLinesPreservingEnding(body)

            val properties = ArrayList<VcardProperty>()
            var currentUnfolded: StringBuilder? = null
            val currentRawLines = ArrayList<String>()
            var syntaxError: String? = null

            fun flush() {
                val unfolded = currentUnfolded ?: return
                val rawLinesCopy = currentRawLines.toList()
                val parsed = parseLogicalLine(properties.size, unfolded.toString(), rawLinesCopy)
                if (parsed == null) {
                    if (syntaxError == null) {
                        syntaxError = "INVALID_VCARD_SYNTAX:MALFORMED_LINE"
                    }
                    // 保留无法解析的物理行以免丢失原文
                    properties += VcardProperty(
                        index = properties.size,
                        rawLines = rawLinesCopy,
                        group = null,
                        name = "",
                        params = emptyList(),
                        rawValue = unfolded.toString(),
                    )
                } else {
                    properties += parsed
                }
                currentUnfolded = null
                currentRawLines.clear()
            }

            for (physical in physicalLines) {
                val content = VcardFolding.stripLineEnding(physical)
                if (content.isEmpty()) continue
                val isContinuation = content[0] == ' ' || content[0] == '\t'
                if (isContinuation) {
                    val active = currentUnfolded
                    if (active != null) {
                        active.append(content, 1, content.length)
                        currentRawLines += physical
                    } else {
                        if (syntaxError == null) {
                            syntaxError = "INVALID_VCARD_SYNTAX:ORPHAN_CONTINUATION"
                        }
                        val sb = StringBuilder()
                        sb.append(content, 1, content.length)
                        currentUnfolded = sb
                        currentRawLines += physical
                    }
                } else {
                    flush()
                    val sb = StringBuilder(content.length)
                    sb.append(content)
                    currentUnfolded = sb
                    currentRawLines += physical
                }
            }
            flush()

            val quarantineReason = syntaxError ?: validateStructure(properties)
            return VcardDocument(
                properties = properties,
                hasBom = hasBom,
                quarantineReason = quarantineReason,
            )
        }

        private fun validateStructure(properties: List<VcardProperty>): String? {
            if (properties.isEmpty()) return "INVALID_VCARD:EMPTY"
            val first = properties.first()
            if (first.name != "BEGIN" || !first.rawValue.trim().equals("VCARD", ignoreCase = true)) {
                return "INVALID_VCARD:MISSING_BEGIN"
            }
            val last = properties.last()
            if (last.name != "END" || !last.rawValue.trim().equals("VCARD", ignoreCase = true)) {
                return "INVALID_VCARD:MISSING_END"
            }
            val beginCount = properties.count { it.name == "BEGIN" }
            val endCount = properties.count { it.name == "END" }
            if (beginCount != 1 || endCount != 1) {
                return "UNSUPPORTED_MULTI_VCARD"
            }
            val versionProp = properties.firstOrNull { it.name == "VERSION" }
                ?: return "MISSING_VCARD_VERSION"
            val versionValue = versionProp.rawValue.trim()
            if (versionValue != SUPPORTED_VERSION) {
                return "UNSUPPORTED_VCARD_VERSION:$versionValue"
            }
            return null
        }

        private fun parseLogicalLine(
            index: Int,
            unfolded: String,
            rawLines: List<String>,
        ): VcardProperty? {
            val colonIndex = findFirstUnquoted(unfolded, ':')
            if (colonIndex <= 0) return null

            val rawHeader = unfolded.substring(0, colonIndex)
            val rawValue = unfolded.substring(colonIndex + 1)

            val headerParts = splitUnquoted(rawHeader, ';')
            if (headerParts.isEmpty()) return null

            val namePart = headerParts[0]
            if (namePart.isEmpty()) return null

            val dotIndex = namePart.indexOf('.')
            val group: String?
            val rawName: String
            if (dotIndex >= 0) {
                group = namePart.substring(0, dotIndex).takeIf { it.isNotEmpty() }
                rawName = namePart.substring(dotIndex + 1)
            } else {
                group = null
                rawName = namePart
            }
            if (rawName.isEmpty() || rawName.any { it.isWhitespace() }) return null

            val params = ArrayList<VcardParam>(headerParts.size - 1)
            for (i in 1 until headerParts.size) {
                val segment = headerParts[i]
                if (segment.isEmpty()) continue
                val eqIndex = findFirstUnquoted(segment, '=')
                if (eqIndex < 0) {
                    params += VcardParam(name = segment, values = emptyList(), hasEquals = false)
                } else {
                    val paramName = segment.substring(0, eqIndex).trim()
                    if (paramName.isEmpty()) return null
                    val rawParamValue = segment.substring(eqIndex + 1)
                    val values = splitUnquoted(rawParamValue, ',').map(::unquote)
                    params += VcardParam(name = paramName, values = values, hasEquals = true)
                }
            }

            return VcardProperty(
                index = index,
                rawLines = rawLines,
                group = group,
                name = rawName.uppercase(),
                params = params,
                rawValue = rawValue,
                rawHeader = rawHeader,
            )
        }

        private fun findFirstUnquoted(text: String, target: Char): Int {
            var inQuotes = false
            for (i in text.indices) {
                val c = text[i]
                if (c == '"') {
                    inQuotes = !inQuotes
                } else if (c == target && !inQuotes) {
                    return i
                }
            }
            return -1
        }

        private fun splitUnquoted(text: String, delimiter: Char): List<String> {
            val out = ArrayList<String>()
            var inQuotes = false
            var start = 0
            for (i in text.indices) {
                val c = text[i]
                if (c == '"') {
                    inQuotes = !inQuotes
                } else if (c == delimiter && !inQuotes) {
                    out += text.substring(start, i)
                    start = i + 1
                }
            }
            out += text.substring(start)
            return out
        }

        private fun unquote(value: String): String {
            return if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
                value.substring(1, value.length - 1)
            } else {
                value
            }
        }
    }
}
