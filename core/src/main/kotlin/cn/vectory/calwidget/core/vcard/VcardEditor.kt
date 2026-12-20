package cn.vectory.calwidget.core.vcard

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** 带标签/类型/偏好标记的多值字段投影（如 `TEL`、`EMAIL`）。 */
data class VcardLabeledValue(
    val propIndex: Int,
    val group: String?,
    val label: String?,
    val types: List<String>,
    val isPref: Boolean,
    val value: String,
)

/** 结构化姓名 `N` 五槽位投影（RFC 2426 §3.1.2）。 */
data class VcardStructuredName(
    val family: String,
    val given: String,
    val additional: String,
    val prefix: String,
    val suffix: String,
)

/** 结构化地址 `ADR` 七槽位投影（RFC 2426 §3.2.1）。 */
data class VcardAddress(
    val propIndex: Int,
    val group: String?,
    val label: String?,
    val types: List<String>,
    val poBox: String,
    val extended: String,
    val street: String,
    val locality: String,
    val region: String,
    val postalCode: String,
    val country: String,
)

/** 解析后的 vCard 3.0 只读投影及底层无损文档句柄。 */
data class ParsedVcard(
    val version: String,
    val uid: String?,
    val displayName: String,
    val structuredName: VcardStructuredName?,
    val nickname: String?,
    val phones: List<VcardLabeledValue>,
    val emails: List<VcardLabeledValue>,
    val org: String?,
    val title: String?,
    val bday: String?,
    val addresses: List<VcardAddress>,
    val note: String?,
    val rev: String?,
    val quarantineReason: String?,
    val document: VcardDocument,
)

/**
 * 纯 Kotlin 无损 vCard 3.0 解析、创建、外科编辑与语义比对引擎。
 *
 * - 未修改属性逐字保留其原始物理行（含原始折行与行尾）；
 * - 底层外科编辑方法（[replaceSingleProperty]、[updatePropertyByIndex]、[appendProperty]）接收已转义/已拼装的原始值，
 *   避免误伤 `N` / `ADR` / `ORG` 等结构化分隔符；文本转义与结构化拆分使用 [escape] / [unescape] /
 *   [splitStructured] / [joinStructured]。
 */
object VcardEditor {

    private const val HEX = "0123456789abcdef"

    private val KNOWN_BARE_TYPES = setOf(
        "HOME", "WORK", "CELL", "VOICE", "FAX", "MAIN", "MSG", "PAGER",
        "BBS", "MODEM", "CAR", "ISDN", "VIDEO", "PCS", "INTERNET",
        "DOM", "INTL", "POSTAL", "PARCEL", "X400",
    )

    private val CASE_INSENSITIVE_PARAM_VALUES = setOf(
        "TYPE", "VALUE", "ENCODING", "LANGUAGE", "FMTTYPE",
    )

    private val BDAY_DATE_PATTERN = Regex("""^\d{4}-?\d{2}-?\d{2}$""")

    /** 解析 vCard 原始文本为 [ParsedVcard]。 */
    fun parse(raw: String): ParsedVcard {
        val doc = VcardDocument.parse(raw)
        val groupLabels = collectGroupLabels(doc)

        val uid = doc.firstProperty("UID")?.rawValue?.let(::unescape)?.takeIf { it.isNotEmpty() }
        val displayName = doc.firstProperty("FN")?.rawValue?.let(::unescape) ?: ""
        val structuredName = doc.firstProperty("N")?.rawValue?.let { nRaw ->
            val parts = splitStructured(nRaw, ';')
            VcardStructuredName(
                family = parts.getOrElse(0) { "" },
                given = parts.getOrElse(1) { "" },
                additional = parts.getOrElse(2) { "" },
                prefix = parts.getOrElse(3) { "" },
                suffix = parts.getOrElse(4) { "" },
            )
        }
        val nickname = doc.firstProperty("NICKNAME")?.rawValue?.let(::unescape)
        val phones = doc.findProperties("TEL").map { toLabeledValue(it, groupLabels) }
        val emails = doc.findProperties("EMAIL").map { toLabeledValue(it, groupLabels) }
        val org = doc.firstProperty("ORG")?.rawValue?.let(::unescape)
        val title = doc.firstProperty("TITLE")?.rawValue?.let(::unescape)
        val bday = doc.firstProperty("BDAY")?.rawValue?.trim()?.takeIf { it.isNotEmpty() }
        val addresses = doc.findProperties("ADR").map { toAddress(it, groupLabels) }
        val note = doc.firstProperty("NOTE")?.rawValue?.let(::unescape)
        val rev = doc.firstProperty("REV")?.rawValue?.trim()?.takeIf { it.isNotEmpty() }

        return ParsedVcard(
            version = doc.version ?: "",
            uid = uid,
            displayName = displayName,
            structuredName = structuredName,
            nickname = nickname,
            phones = phones,
            emails = emails,
            org = org,
            title = title,
            bday = bday,
            addresses = addresses,
            note = note,
            rev = rev,
            quarantineReason = doc.quarantineReason,
            document = doc,
        )
    }

    /** 创建标准 vCard 3.0 文本（RFC 2426 / UTF-8 75 字节安全折行 + `CRLF`）。 */
    fun create(
        uid: String,
        displayName: String,
        structuredName: VcardStructuredName? = null,
        phones: List<VcardLabeledValue> = emptyList(),
        emails: List<VcardLabeledValue> = emptyList(),
        org: String? = null,
        title: String? = null,
        nickname: String? = null,
        bday: String? = null,
        addresses: List<VcardAddress> = emptyList(),
        note: String? = null,
        rev: String? = null,
    ): String {
        val props = ArrayList<VcardProperty>()
        var nextIndex = 0
        fun emit(
            name: String,
            rawValue: String,
            params: List<VcardParam> = emptyList(),
            group: String? = null,
        ) {
            props += VcardProperty.folded(
                index = nextIndex++,
                group = group,
                name = name,
                params = params,
                rawValue = rawValue,
            )
        }

        val usedGroups = HashSet<String>()
        phones.forEach { it.group?.lowercase()?.let(usedGroups::add) }
        emails.forEach { it.group?.lowercase()?.let(usedGroups::add) }
        addresses.forEach { it.group?.lowercase()?.let(usedGroups::add) }

        var nextGroupNumber = 1
        fun allocateGroup(requested: String?, hasLabel: Boolean): String? {
            if (!requested.isNullOrEmpty()) return requested
            if (!hasLabel) return null
            while (true) {
                val candidate = "item$nextGroupNumber"
                nextGroupNumber++
                if (usedGroups.add(candidate.lowercase())) return candidate
            }
        }

        emit("BEGIN", "VCARD")
        emit("VERSION", VcardDocument.SUPPORTED_VERSION)
        emit("UID", escape(uid))
        emit("FN", escape(displayName))

        // RFC 2426 §3.1.2：N 的基数为 1*1（必须存在）；新建 vCard 即使未填写结构化姓名也写出空 N，保证与严格服务器互通
        val rawN = if (structuredName != null) {
            joinStructured(
                listOf(
                    structuredName.family,
                    structuredName.given,
                    structuredName.additional,
                    structuredName.prefix,
                    structuredName.suffix,
                ),
                ';',
            )
        } else {
            joinStructured(listOf("", "", "", "", ""), ';')
        }
        emit("N", rawN)
        if (nickname != null) {
            emit("NICKNAME", escape(nickname))
        }

        for (phone in phones) {
            val group = allocateGroup(phone.group, phone.label != null)
            emit("TEL", escape(phone.value), buildTypeParams(phone.types, phone.isPref), group)
            if (phone.label != null && group != null) {
                emit("X-ABLabel", escape(phone.label), emptyList(), group)
            }
        }

        for (email in emails) {
            val group = allocateGroup(email.group, email.label != null)
            emit("EMAIL", escape(email.value), buildTypeParams(email.types, email.isPref), group)
            if (email.label != null && group != null) {
                emit("X-ABLabel", escape(email.label), emptyList(), group)
            }
        }

        if (org != null) {
            emit("ORG", escape(org))
        }
        if (title != null) {
            emit("TITLE", escape(title))
        }
        if (bday != null) {
            val bdayParams = if (BDAY_DATE_PATTERN.matches(bday.trim())) {
                listOf(VcardParam("VALUE", listOf("DATE")))
            } else {
                emptyList()
            }
            emit("BDAY", bday.trim(), bdayParams)
        }

        for (addr in addresses) {
            val group = allocateGroup(addr.group, addr.label != null)
            val rawAdr = joinStructured(
                listOf(
                    addr.poBox,
                    addr.extended,
                    addr.street,
                    addr.locality,
                    addr.region,
                    addr.postalCode,
                    addr.country,
                ),
                ';',
            )
            emit("ADR", rawAdr, buildTypeParams(addr.types, isPref = false), group)
            if (addr.label != null && group != null) {
                emit("X-ABLabel", escape(addr.label), emptyList(), group)
            }
        }

        if (note != null) {
            emit("NOTE", escape(note))
        }
        if (rev != null) {
            emit("REV", rev.trim())
        }
        emit("END", "VCARD")

        return VcardDocument(props).serialize()
    }

    /**
     * 替换单个单值属性（如 `FN`/`N`/`ORG`/`TITLE`/`NICKNAME`/`BDAY`/`NOTE`/`REV`）。
     *
     * - [newValue] 为 `null` 时删除该属性（及其独占的 `X-ABLabel`）；
     * - [newValue] 为原始属性值（已按需要转义/拼装结构化槽位）；
     * - 已存在时原地替换首个实例（若 [params] 为空则保留其原始参数与头格式），并去除多余同名实例；
     * - 不存在时插入在 `END:VCARD` 之前。
     */
    fun replaceSingleProperty(
        doc: VcardDocument,
        name: String,
        newValue: String?,
        params: List<VcardParam> = emptyList(),
    ): VcardDocument {
        val upperName = name.uppercase()
        if (newValue == null) {
            val matchingIndices = doc.properties
                .filter { it.name == upperName }
                .map { it.index }
            var current = doc
            for (idx in matchingIndices) {
                current = removePropertyByIndex(current, idx)
            }
            return current
        }

        val matches = doc.properties.filter { it.name == upperName }
        if (matches.isEmpty()) {
            return appendProperty(doc, upperName, newValue, params, group = null)
        }

        val primary = matches.first()
        val extraIndices = matches.drop(1).map { it.index }.toSet()
        val replacement = if (params.isEmpty()) {
            VcardProperty.folded(
                index = primary.index,
                group = primary.group,
                name = upperName,
                params = primary.params,
                rawValue = newValue,
                rawHeader = primary.rawHeader,
            )
        } else {
            VcardProperty.folded(
                index = primary.index,
                group = primary.group,
                name = upperName,
                params = params,
                rawValue = newValue,
            )
        }

        val updated = ArrayList<VcardProperty>(doc.properties.size)
        for (prop in doc.properties) {
            when {
                prop.index == primary.index -> updated += replacement
                prop.index in extraIndices -> Unit
                else -> updated += prop
            }
        }
        return VcardDocument(
            properties = updated,
            hasBom = doc.hasBom,
            quarantineReason = doc.quarantineReason,
        )
    }

    /**
     * 按文档内稳定 [propIndex] 定点移除单个属性实例（如单个 `TEL`/`EMAIL`/`ADR`）。
     * 若被移除属性带有 `group`，且该 `group` 下不再有其他非 `X-ABLabel` 属性，同步移除关联的 `X-ABLabel`。
     */
    fun removePropertyByIndex(doc: VcardDocument, propIndex: Int): VcardDocument {
        val target = doc.findByIndex(propIndex) ?: return doc
        val targetGroup = target.group
        val removeGroupLabels = targetGroup != null &&
            !target.name.equals("X-ABLABEL", ignoreCase = true) &&
            doc.properties.none { other ->
                other.index != target.index &&
                    other.group != null &&
                    other.group.equals(targetGroup, ignoreCase = true) &&
                    !other.name.equals("X-ABLABEL", ignoreCase = true)
            }

        val remaining = doc.properties.filterNot { prop ->
            prop.index == propIndex ||
                (removeGroupLabels &&
                    prop.group != null &&
                    prop.group.equals(targetGroup, ignoreCase = true) &&
                    prop.name.equals("X-ABLABEL", ignoreCase = true))
        }
        return VcardDocument(
            properties = remaining,
            hasBom = doc.hasBom,
            quarantineReason = doc.quarantineReason,
        )
    }

    /**
     * 按文档内稳定 [propIndex] 定点更新单个属性实例，保留其原始 `group` 与未知参数。
     *
     * - [newValue] 为原始属性值（已按需要转义/拼装结构化槽位）；
     * - [newParams] 为 `null` 时原样保留原始参数与头格式（含引号与裸参数）；
     * - [newParams] 非 `null` 时仅覆盖 [newParams] 中出现的参数名（大小写不敏感），其余未知/未提及参数原样保留。
     */
    fun updatePropertyByIndex(
        doc: VcardDocument,
        propIndex: Int,
        newValue: String,
        newParams: List<VcardParam>? = null,
    ): VcardDocument {
        val target = doc.findByIndex(propIndex) ?: return doc
        val replacement = if (newParams == null) {
            VcardProperty.folded(
                index = target.index,
                group = target.group,
                name = target.name,
                params = target.params,
                rawValue = newValue,
                rawHeader = target.rawHeader,
            )
        } else {
            val overriddenNames = newParams.map { it.name.uppercase() }.toSet()
            val preservedParams = target.params.filterNot { it.name.uppercase() in overriddenNames }
            val mergedParams = newParams + preservedParams
            VcardProperty.folded(
                index = target.index,
                group = target.group,
                name = target.name,
                params = mergedParams,
                rawValue = newValue,
            )
        }

        val updated = doc.properties.map { prop ->
            if (prop.index == propIndex) replacement else prop
        }
        return VcardDocument(
            properties = updated,
            hasBom = doc.hasBom,
            quarantineReason = doc.quarantineReason,
        )
    }

    /** 在 `END:VCARD` 之前追加新属性（若不存在 `END:VCARD` 则追加至末尾）。 */
    fun appendProperty(
        doc: VcardDocument,
        name: String,
        value: String,
        params: List<VcardParam> = emptyList(),
        group: String? = null,
    ): VcardDocument {
        val nextIndex = (doc.properties.maxOfOrNull { it.index } ?: -1) + 1
        val newProp = VcardProperty.folded(
            index = nextIndex,
            group = group,
            name = name,
            params = params,
            rawValue = value,
        )
        val endPosition = doc.properties.indexOfLast { it.name == "END" }
        val updated = ArrayList<VcardProperty>(doc.properties.size + 1)
        if (endPosition >= 0) {
            updated.addAll(doc.properties.subList(0, endPosition))
            updated += newProp
            updated.addAll(doc.properties.subList(endPosition, doc.properties.size))
        } else {
            updated.addAll(doc.properties)
            updated += newProp
        }
        return VcardDocument(
            properties = updated,
            hasBom = doc.hasBom,
            quarantineReason = doc.quarantineReason,
        )
    }

    /** 更新或追加 `REV` 属性。 */
    fun touchRev(doc: VcardDocument, isoUtcRev: String): VcardDocument =
        replaceSingleProperty(doc, "REV", isoUtcRev.trim())

    /** vCard TEXT 转义：`\` → `\\`，`;` → `\;`，`,` → `\,`，`CRLF`/`CR`/`LF` → `\n`。 */
    fun escape(text: String): String {
        if (text.none { it == '\\' || it == ';' || it == ',' || it == '\r' || it == '\n' }) return text
        val sb = StringBuilder(text.length + 8)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when (c) {
                '\\' -> sb.append("\\\\")
                ';' -> sb.append("\\;")
                ',' -> sb.append("\\,")
                '\n' -> sb.append("\\n")
                '\r' -> {
                    sb.append("\\n")
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                }
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    /**
     * vCard TEXT 反转义：识别 `\\`、`\;`、`\,`、`\n`/`\N`；
     * 未知转义原样保留（无损）；末尾孤立反斜杠原样保留。
     */
    fun unescape(text: String): String {
        if (text.indexOf('\\') < 0 && text.indexOf('\r') < 0 && text.indexOf('\n') < 0) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r') {
                sb.append('\n')
                i += if (i + 1 < text.length && text[i + 1] == '\n') 2 else 1
            } else if (c == '\n') {
                sb.append('\n')
                i++
            } else if (c == '\\' && i + 1 < text.length) {
                when (val next = text[i + 1]) {
                    'n', 'N' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    ';' -> sb.append(';')
                    ',' -> sb.append(',')
                    else -> sb.append('\\').append(next)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 拆分结构化值（如 `N`、`ADR`、`ORG`），正确跳过转义分隔符（如 `\;`、`\\;`）并保留全部空槽位。
     * 每个返回槽位均已完成 [unescape]。
     */
    fun splitStructured(rawValue: String, delimiter: Char = ';'): List<String> {
        val parts = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < rawValue.length) {
            val c = rawValue[i]
            if (c == '\\' && i + 1 < rawValue.length) {
                i += 2
            } else if (c == delimiter) {
                parts += unescape(rawValue.substring(start, i))
                i++
                start = i
            } else {
                i++
            }
        }
        parts += unescape(rawValue.substring(start))
        return parts
    }

    /** 拼装结构化值（如 `N`、`ADR`、`ORG`）：对每个槽位做 [escape]，并完整保留全部空槽位。 */
    fun joinStructured(parts: List<String>, delimiter: Char = ';'): String =
        parts.joinToString(delimiter.toString()) { escape(it) }

    /**
     * 计算规范化逻辑属性的 SHA-256 十六进制指纹。
     * 折行形态、CRLF/LF 行尾风格、UTF-8 BOM、属性名大小写与多组 `TYPE=` 写法等传输差异不改变指纹。
     */
    fun contentFingerprint(raw: String): String {
        val doc = VcardDocument.parse(raw)
        val canonical = canonicalRepresentation(doc, ignoreRev = false)
        return sha256Hex(canonical)
    }

    /**
     * 语义等价比对：折行、行尾、BOM、参数名大小写与 `TYPE=` 组合形式不计；
     * 任一输入被隔离（无法可靠解析或非 vCard 3.0）时返回 `false`。
     */
    fun semanticEqual(a: String, b: String, ignoreRev: Boolean = false): Boolean {
        val docA = VcardDocument.parse(a)
        val docB = VcardDocument.parse(b)
        if (docA.quarantineReason != null || docB.quarantineReason != null) return false
        return canonicalRepresentation(docA, ignoreRev) == canonicalRepresentation(docB, ignoreRev)
    }

    private fun canonicalRepresentation(doc: VcardDocument, ignoreRev: Boolean): String {
        if (doc.quarantineReason != null) {
            val normalizedLines = doc.properties.joinToString("\n") { prop ->
                prop.toLogicalLine()
            }
            return "QUARANTINE:${doc.quarantineReason}\u0001$normalizedLines"
        }

        // 按属性名分组并排序（忽略无关属性排列顺序），同一属性名内部保留原始文档顺序（保留重复电话顺序）
        val grouped = LinkedHashMap<String, MutableList<String>>()
        for (prop in doc.properties) {
            if (prop.name == "BEGIN" || prop.name == "END") continue
            if (ignoreRev && prop.name == "REV") continue
            val value = if (prop.name == "VERSION") prop.rawValue.trim() else prop.rawValue
            val key = canonicalPropertyKey(prop.group, prop.name, prop.params, value)
            grouped.getOrPut(prop.name) { ArrayList() } += key
        }
        return grouped.keys.sorted().flatMap { grouped.getValue(it) }.joinToString("\u0001")
    }

    private fun canonicalPropertyKey(
        group: String?,
        name: String,
        params: List<VcardParam>,
        rawValue: String,
    ): String {
        val normalizedGroup = group?.lowercase() ?: ""
        val typeTokens = LinkedHashSet<String>()
        var isPref = false
        val otherParams = ArrayList<String>()

        for (p in params) {
            val pName = p.name.uppercase()
            when {
                pName == "TYPE" -> {
                    for (v in p.values) {
                        for (token in v.split(',')) {
                            val upper = token.trim().uppercase()
                            if (upper == "PREF") {
                                isPref = true
                            } else if (upper.isNotEmpty()) {
                                typeTokens += upper
                            }
                        }
                    }
                }
                !p.hasEquals && pName == "PREF" -> {
                    isPref = true
                }
                pName == "PREF" && p.firstValue()?.trim()?.let { it == "1" || it.equals("TRUE", ignoreCase = true) } == true -> {
                    isPref = true
                }
                !p.hasEquals && pName in KNOWN_BARE_TYPES -> {
                    typeTokens += pName
                }
                !p.hasEquals -> {
                    otherParams += "$pName!"
                }
                else -> {
                    val values = if (pName in CASE_INSENSITIVE_PARAM_VALUES) {
                        p.values.map { it.uppercase() }
                    } else {
                        p.values
                    }
                    otherParams += "$pName=${values.joinToString("\u0002") { "${it.length}:${escapeKey(it)}" }}"
                }
            }
        }

        val paramParts = ArrayList<String>(otherParams.size + 2)
        if (typeTokens.isNotEmpty()) {
            paramParts += "TYPE=${typeTokens.sorted().joinToString(",")}"
        }
        if (isPref) {
            paramParts += "PREF!"
        }
        paramParts.addAll(otherParams.sorted())

        return "$normalizedGroup.$name;${paramParts.joinToString(";")}:${rawValue.length}:$rawValue"
    }

    private fun escapeKey(value: String): String {
        if (value.none { it <= '\u0002' }) return value
        return buildString(value.length + 8) {
            for (c in value) {
                if (c <= '\u0002') {
                    append('\u0001')
                    append(c.code.toString(16).padStart(4, '0'))
                } else {
                    append(c)
                }
            }
        }
    }

    private fun collectGroupLabels(doc: VcardDocument): Map<String, String> {
        val labels = HashMap<String, String>()
        for (prop in doc.properties) {
            val group = prop.group ?: continue
            if (prop.name.equals("X-ABLABEL", ignoreCase = true)) {
                labels.putIfAbsent(group.lowercase(), unescape(prop.rawValue))
            }
        }
        return labels
    }

    private fun toLabeledValue(prop: VcardProperty, groupLabels: Map<String, String>): VcardLabeledValue {
        val (types, isPref) = extractTypesAndPref(prop.params)
        val label = prop.group?.lowercase()?.let { groupLabels[it] }
        return VcardLabeledValue(
            propIndex = prop.index,
            group = prop.group,
            label = label,
            types = types,
            isPref = isPref,
            value = unescape(prop.rawValue),
        )
    }

    private fun toAddress(prop: VcardProperty, groupLabels: Map<String, String>): VcardAddress {
        val (types, _) = extractTypesAndPref(prop.params)
        val label = prop.group?.lowercase()?.let { groupLabels[it] }
        val parts = splitStructured(prop.rawValue, ';')
        return VcardAddress(
            propIndex = prop.index,
            group = prop.group,
            label = label,
            types = types,
            poBox = parts.getOrElse(0) { "" },
            extended = parts.getOrElse(1) { "" },
            street = parts.getOrElse(2) { "" },
            locality = parts.getOrElse(3) { "" },
            region = parts.getOrElse(4) { "" },
            postalCode = parts.getOrElse(5) { "" },
            country = parts.getOrElse(6) { "" },
        )
    }

    private fun extractTypesAndPref(params: List<VcardParam>): Pair<List<String>, Boolean> {
        val types = LinkedHashSet<String>()
        var isPref = false
        for (p in params) {
            val pName = p.name.uppercase()
            when {
                pName == "TYPE" -> {
                    for (v in p.values) {
                        for (token in v.split(',')) {
                            val upper = token.trim().uppercase()
                            if (upper.isEmpty()) continue
                            if (upper == "PREF") isPref = true
                            types += upper
                        }
                    }
                }
                !p.hasEquals && pName == "PREF" -> {
                    isPref = true
                }
                pName == "PREF" && p.firstValue()?.trim()?.let { it == "1" || it.equals("TRUE", ignoreCase = true) } == true -> {
                    isPref = true
                }
                !p.hasEquals && pName in KNOWN_BARE_TYPES -> {
                    types += pName
                }
            }
        }
        return types.toList() to isPref
    }

    private fun buildTypeParams(types: List<String>, isPref: Boolean): List<VcardParam> {
        val merged = LinkedHashSet<String>()
        for (t in types) {
            val upper = t.trim().uppercase()
            if (upper.isNotEmpty()) merged += upper
        }
        if (isPref) merged += "PREF"
        return if (merged.isEmpty()) emptyList() else listOf(VcardParam("TYPE", merged.toList()))
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return out.toString()
    }
}
