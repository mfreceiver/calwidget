package cn.vectory.calwidget.core.ical

import java.time.DateTimeException
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 三级 TZID 解析（docs/DESIGN.md §5）：绝不抛异常，解析不出来时返回 [systemZone]。
 *
 * 1. 旧式 Windows / Outlook 显示名（不区分大小写）：`China Standard Time` → `Asia/Shanghai` 等；
 * 2. `GMT+8` / `UTC+08:00` / `GMT-05:00` 等偏移写法 → `Etc/GMT-8`（注意 Etc 区域符号相反）或 `GMT+05:30` 固定偏移；
 * 3. 直接 `ZoneId.of`（IANA 名、`Etc/GMT±h`、`+08:00` 形式）；
 * 4. 已知前缀剥离：`/mozilla.org/20070129_1/Asia/Shanghai`、`/freeassociation.sourceforge.net/Asia/Shanghai`、
 *    `/apple.com/Asia/Shanghai`、`…/build/Asia/Shanghai` → 取能构成合法 ZoneId 的最长路径后缀；
 * 5. 内嵌 VTIMEZONE：取 STANDARD / DAYLIGHT 子组件的 `TZOFFSETTO`（优先没有 DTSTART 的，其次 STANDARD，否则第一个）
 *    → `ZoneId.ofOffset("GMT", offset)`；
 * 6. 兜底 [systemZone]。
 */
class DefaultTimezoneResolver : TimezoneResolver {

    override fun resolve(tzid: String, vtimezoneIcs: String?, systemZone: ZoneId): ZoneId =
        resolveKnown(tzid) ?: resolveDeclaration(vtimezoneIcs) ?: systemZone

    internal fun resolveKnown(tzid: String): ZoneId? {
        val text = tzid.trim().trimStart('/')
        if (text.isEmpty()) return null

        legacyZone(text)?.let { return it }
        OFFSET_PATTERN.matchEntire(text)?.let { return it.toZone() }
        ofZone(text)?.let { return it }

        if ('/' in text) {
            val segments = text.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            for (size in segments.size - 1 downTo 1) {
                val candidate = segments.subList(segments.size - size, segments.size).joinToString("/")
                if (size == 1) legacyZone(candidate)?.let { return it }
                ofZone(candidate)?.let { return it }
            }
        }
        return null
    }

    companion object {
        internal val builtin = DefaultTimezoneResolver()
        internal val utc: ZoneId = ZoneId.of("UTC")
        private val OFFSET_PATTERN =
            Regex("^(?:GMT|UTC)([+-])(\\d{1,2})(?::?(\\d{2}))?(?::(\\d{2}))?$", RegexOption.IGNORE_CASE)

        /** 旧式时区名 → IANA（键为小写）。 */
        private val LEGACY: Map<String, ZoneId> = buildMap {
            val names = linkedMapOf(
                "utc" to "UTC", "gmt" to "UTC", "z" to "UTC", "universal" to "UTC", "zulu" to "UTC", "uct" to "UTC",
                "china standard time" to "Asia/Shanghai",
                "china daylight time" to "Asia/Shanghai",
                "taiwan standard time" to "Asia/Taipei",
                "tokyo standard time" to "Asia/Tokyo",
                "korea standard time" to "Asia/Seoul",
                "singapore standard time" to "Asia/Singapore",
                "hong kong standard time" to "Asia/Hong_Kong",
                "india standard time" to "Asia/Kolkata",
                "sri lanka standard time" to "Asia/Colombo",
                "nepal standard time" to "Asia/Kathmandu",
                "bangladesh standard time" to "Asia/Dhaka",
                "myanmar standard time" to "Asia/Yangon",
                "se asia standard time" to "Asia/Bangkok",
                "indochina time" to "Asia/Bangkok",
                "china time" to "Asia/Shanghai",
                "north asia standard time" to "Asia/Krasnoyarsk",
                "north asia east standard time" to "Asia/Irkutsk",
                "yakutsk time" to "Asia/Yakutsk",
                "vladivostok standard time" to "Asia/Vladivostok",
                "magadan standard time" to "Asia/Magadan",
                "kamchatka standard time" to "Asia/Kamchatka",
                "central asia standard time" to "Asia/Almaty",
                "afghanistan standard time" to "Asia/Kabul",
                "pakistan standard time" to "Asia/Karachi",
                "west asia standard time" to "Asia/Tashkent",
                "caucasus standard time" to "Asia/Yerevan",
                "georgian standard time" to "Asia/Tbilisi",
                "azerbaijan standard time" to "Asia/Baku",
                "arabian standard time" to "Asia/Dubai",
                "arabic standard time" to "Asia/Baghdad",
                "iran standard time" to "Asia/Tehran",
                "israel standard time" to "Asia/Jerusalem",
                "syria standard time" to "Asia/Damascus",
                "jordan standard time" to "Asia/Amman",
                "libya standard time" to "Africa/Tripoli",
                "egypt standard time" to "Africa/Cairo",
                "south africa standard time" to "Africa/Johannesburg",
                "russian standard time" to "Europe/Moscow",
                "belarus standard time" to "Europe/Minsk",
                "fle standard time" to "Europe/Kiev",
                "gtb standard time" to "Europe/Bucharest",
                "romance standard time" to "Europe/Paris",
                "central europe standard time" to "Europe/Budapest",
                "central european standard time" to "Europe/Prague",
                "w. europe standard time" to "Europe/Berlin",
                "swiss standard time" to "Europe/Zurich",
                "gmt standard time" to "Europe/London",
                "greenwich standard time" to "Atlantic/Reykjavik",
                "portugal standard time" to "Europe/Lisbon",
                "e. europe standard time" to "Europe/Chisinau",
                "finland standard time" to "Europe/Helsinki",
                "greek standard time" to "Europe/Athens",
                "romania standard time" to "Europe/Bucharest",
                "turkey standard time" to "Europe/Istanbul",
                "eastern standard time" to "America/New_York",
                "central standard time" to "America/Chicago",
                "mountain standard time" to "America/Denver",
                "us mountain standard time" to "America/Phoenix",
                "pacific standard time" to "America/Los_Angeles",
                "alaskan standard time" to "America/Anchorage",
                "hawaiian standard time" to "Pacific/Honolulu",
                "atlantic standard time" to "America/Halifax",
                "newfoundland standard time" to "America/St_Johns",
                "venezuela standard time" to "America/Caracas",
                "paraguay standard time" to "America/Asuncion",
                "argentina standard time" to "America/Argentina/Buenos_Aires",
                "e. south america standard time" to "America/Sao_Paulo",
                "sa pacific standard time" to "America/Bogota",
                "brazil standard time" to "America/Sao_Paulo",
                "greenland standard time" to "America/Godthab",
                "montevideo standard time" to "America/Montevideo",
                "pacific sa standard time" to "America/Santiago",
                "cuban standard time" to "America/Havana",
                "haiti standard time" to "America/Port-au-Prince",
                "bolivia standard time" to "America/La_Paz",
                "ecuador standard time" to "America/Guayaquil",
                "peru standard time" to "America/Lima",
                "guyana standard time" to "America/Guyana",
                "bogota standard time" to "America/Bogota",
                "belize standard time" to "America/Belize",
                "central america standard time" to "America/Guatemala",
                "costa rica standard time" to "America/Costa_Rica",
                "el salvador standard time" to "America/El_Salvador",
                "guatemala standard time" to "America/Guatemala",
                "honduras standard time" to "America/Tegucigalpa",
                "nicaragua standard time" to "America/Managua",
                "panama standard time" to "America/Panama",
                "canada central standard time" to "America/Regina",
                "saskatchewan standard time" to "America/Regina",
                "tonga standard time" to "Pacific/Tongatapu",
                "samoa standard time" to "Pacific/Apia",
                "new zealand standard time" to "Pacific/Auckland",
                "fiji standard time" to "Pacific/Fiji",
                "aus eastern standard time" to "Australia/Sydney",
                "e. australia standard time" to "Australia/Brisbane",
                "cen. australia standard time" to "Australia/Adelaide",
                "aus central standard time" to "Australia/Darwin",
                "w. australia standard time" to "Australia/Perth",
                "tasmania standard time" to "Australia/Hobart",
                "malay peninsula standard time" to "Asia/Kuala_Lumpur",
                "mid-atlantic standard time" to "Atlantic/South_Georgia",
                "azores standard time" to "Atlantic/Azores",
                "cape verde standard time" to "Atlantic/Cape_Verde",
                "morocco standard time" to "Africa/Casablanca",
                "senegal standard time" to "Africa/Dakar",
                "greenwich mean time" to "Europe/London",
                "coordinated universal time" to "UTC",
                "international date line west" to "Etc/GMT+12",
                "utc-11" to "Etc/GMT+11",
                "utc-02" to "Etc/GMT+2",
                "utc+12" to "Etc/GMT-12",
                "utc+13" to "Etc/GMT-13",
                "dateline standard time" to "Etc/GMT+12",
            )
            for ((key, id) in names) {
                ofZone(id)?.let { put(key, it) }
            }
        }

        private fun ofZone(id: String): ZoneId? = try {
            ZoneId.of(id)
        } catch (e: DateTimeException) {
            null
        }

        private fun legacyZone(name: String): ZoneId? = LEGACY[name.lowercase()]

        private fun MatchResult.toZone(): ZoneId? {
            val negative = groupValues[1] == "-"
            val hours = groupValues[2].toInt()
            val minutes = groupValues[3].ifEmpty { "0" }.toInt()
            val seconds = groupValues[4].ifEmpty { "0" }.toInt()
            if (minutes > 59 || seconds > 59) return null
            val total = (hours * 3600 + minutes * 60 + seconds).let { if (negative) -it else it }
            if (total == 0) return ZoneOffset.UTC
            if (minutes == 0 && seconds == 0 && hours in 1..14) {
                // Etc 区域的符号约定与偏移相反：Etc/GMT-8 == UTC+8
                ofZone(if (total > 0) "Etc/GMT-$hours" else "Etc/GMT+$hours")?.let { return it }
            }
            return try {
                ZoneId.ofOffset("GMT", ZoneOffset.ofTotalSeconds(total))
            } catch (e: DateTimeException) {
                null
            }
        }

        internal fun resolveDeclaration(vtimezoneIcs: String?): ZoneId? {
            if (vtimezoneIcs.isNullOrBlank()) return null
            val doc = try {
                IcsDocument.parse(vtimezoneIcs)
            } catch (e: RuntimeException) {
                return null
            }
            val zone = doc.findComponents("VTIMEZONE").firstOrNull() ?: doc.root.children.firstOrNull() ?: return null
            if (!zone.hasMatchingEnd()) return null
            val subComponents = zone.children.filter {
                IcsText.nameEquals(it.name, "STANDARD") || IcsText.nameEquals(it.name, "DAYLIGHT")
            }
            val candidate = subComponents.firstOrNull { it.prop("DTSTART") == null }
                ?: subComponents.firstOrNull { IcsText.nameEquals(it.name, "STANDARD") }
                ?: subComponents.firstOrNull()
            if (candidate != null && !candidate.hasMatchingEnd()) return null
            val offsets = (candidate?.props("TZOFFSETTO")?.takeIf { it.isNotEmpty() } ?: zone.props("TZOFFSETTO"))
                .map { it.value.trim() }.distinct()
            val offsetText = offsets.singleOrNull() ?: return null
            return try {
                ZoneId.ofOffset("GMT", ZoneOffset.of(offsetText))
            } catch (e: DateTimeException) {
                null
            }
        }

        /**
         * 声明是否为单一固定偏移：VTIMEZONE 闭合且结构完整（[completeZoneDeclaration]），没有观测期带 RRULE / RDATE，
         * 且每一处 TZOFFSETFROM / TZOFFSETTO 都是同一个偏移。季节性（或残缺）的声明拿不到确定的偏移，返回 null——
         * 只取其中一个观测期的偏移会把带时区的时间算错。
         */
        internal fun fixedOffsetDeclaration(vtimezoneIcs: String?): ZoneId? {
            val declaration = completeZoneDeclaration(vtimezoneIcs) ?: return null
            if (declaration.recurring) return null
            val offset = (declaration.from + declaration.to).distinct().singleOrNull() ?: return null
            return ZoneId.ofOffset("GMT", offset)
        }

        /** 结构完整的 VTIMEZONE 声明：每个观测期的 `TZOFFSETFROM` / `TZOFFSETTO`；[recurring] 表示有观测期带 RRULE / RDATE。 */
        private class CompleteDeclaration(val from: List<ZoneOffset>, val to: List<ZoneOffset>, val recurring: Boolean)

        /**
         * 资源内嵌 VTIMEZONE 声明的结构是否完整（RFC 5545 §3.6.5）：恰有一个闭合的 VTIMEZONE，至少一个闭合的 STANDARD / DAYLIGHT 观测期，
         * 每个观测期恰有一个 DATE-TIME 形式的 `DTSTART`、一个 `TZOFFSETFROM` 与一个 `TZOFFSETTO`（偏移值可解析），VTIMEZONE 自身不带偏移属性。
         * 残缺的声明（只剩一个 `TZOFFSETTO`、缺 `DTSTART` 或 `TZOFFSETFROM`）证明不了任何偏移——它没有确定的规则，
         * 不同实现会给同一个墙钟补出不同的时刻；两份相同的残缺声明也证明不了两处写法指向同一实例。
         * 结构完整不等于单一固定偏移（季节性声明也完整），后者见 [fixedOffsetDeclaration]。展示用的宽松解释见 [resolveDeclaration]。
         */
        internal fun hasCompleteZoneDeclaration(vtimezoneIcs: String?): Boolean = completeZoneDeclaration(vtimezoneIcs) != null

        private fun completeZoneDeclaration(vtimezoneIcs: String?): CompleteDeclaration? {
            if (vtimezoneIcs.isNullOrBlank()) return null
            val doc = try {
                IcsDocument.parse(vtimezoneIcs)
            } catch (e: RuntimeException) {
                return null
            }
            val zone = doc.findComponents("VTIMEZONE").singleOrNull()
                ?: doc.root.children.singleOrNull()?.takeIf { IcsText.nameEquals(it.name, "VTIMEZONE") }
                ?: return null
            if (!zone.hasMatchingEnd()) return null
            if (zone.props("TZOFFSETFROM").isNotEmpty() || zone.props("TZOFFSETTO").isNotEmpty()) return null
            val children = zone.children
            if (children.isEmpty()) return null
            val from = mutableListOf<ZoneOffset>()
            val to = mutableListOf<ZoneOffset>()
            var recurring = false
            for (child in children) {
                if (!child.hasMatchingEnd() || !(IcsText.nameEquals(child.name, "STANDARD") || IcsText.nameEquals(child.name, "DAYLIGHT"))) return null
                // 观测期的 DTSTART 必须恰好是一个不带任何参数的本地形式 DATE-TIME：显式 UTC（Z）、带 TZID 等参数（即使同名）、
                // 纯 DATE 或无法解析的值都证明不了这份声明确定的时刻——参数在宽松解析时会被丢弃，所以必须检查原始属性行
                val starts = child.props("DTSTART")
                if (starts.size != 1) return null
                val start = starts.single()
                val parsedStart = DefaultIcsEditor.parseDateTime(start)
                if (parsedStart == null || parsedStart.isDateOnly || parsedStart.isUtc || start.paramsText.isNotBlank()) return null
                if (child.props("RRULE").isNotEmpty() || child.props("RDATE").isNotEmpty()) recurring = true
                from += singleOffset(child, "TZOFFSETFROM") ?: return null
                to += singleOffset(child, "TZOFFSETTO") ?: return null
            }
            return CompleteDeclaration(from, to, recurring)
        }

        /** 恰好一个、且可解析的偏移属性。 */
        private fun singleOffset(node: IcsNode, name: String): ZoneOffset? {
            val props = node.props(name)
            if (props.size != 1) return null
            return try {
                ZoneOffset.of(props.single().value.trim())
            } catch (e: DateTimeException) {
                null
            }
        }

        private fun IcsNode.hasMatchingEnd(): Boolean = hasEnd && IcsText.nameEquals(name, lines[end].value)

        /** 是否为 UTC（固定 0 偏移，含 `Etc/UTC`、`GMT`、`Z`、`UCT` 等）。 */
        fun isUtc(zone: ZoneId): Boolean = try {
            val rules = zone.rules
            rules.isFixedOffset && rules.getOffset(java.time.Instant.EPOCH).totalSeconds == 0
        } catch (e: DateTimeException) {
            false
        }
    }
}
