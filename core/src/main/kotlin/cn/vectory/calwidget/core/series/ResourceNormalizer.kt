package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.AlarmTrigger
import cn.vectory.calwidget.core.ical.DefaultIcsEditor
import cn.vectory.calwidget.core.ical.IcsContainer
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.IcsDocument
import cn.vectory.calwidget.core.ical.IcsNode
import cn.vectory.calwidget.core.ical.IcsText
import cn.vectory.calwidget.core.ical.ParsedValarm
import cn.vectory.calwidget.core.model.Event
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class ResourceNormalizer {
    private val editor = DefaultIcsEditor()

    internal fun read(event: Event): List<SourceComponent> {
        val doc = IcsDocument.parse(event.icalendarData)
        val calendars = doc.findComponents("VCALENDAR")
        val scopes: List<IcsContainer> = calendars.ifEmpty { listOf(doc.root) }
        val sourceIndices = doc.findComponents("VEVENT").mapIndexed { index, node -> node.begin to index }.toMap()
        val sources = scopes.flatMap { scope ->
            val zones = ResourceZoneResolver(editor.collectVtimezones(scope))
            scope.children.filter { IcsText.nameEquals(it.name, "VEVENT") }.flatMap { node ->
                val uids = node.props("UID").map { IcsText.unescape(it.value) }.distinct()
                val keys = uids.mapNotNull { seriesKey(event.calendarId, it) }
                val unambiguous = uids.size == 1 && keys.size == 1 && calendars.size <= 1
                val candidateKeys = if (unambiguous) keys else (keys + listOfNotNull(seriesKey(event.calendarId, event.uid))).distinct()
                val ridLines = node.props("RECURRENCE-ID")
                val rid = ridLines.firstOrNull()?.let(DefaultIcsEditor::parseDateTime)
                val invalidRid = ridLines.isNotEmpty() && (rid == null || ridLines.map { it.raw }.distinct().size > 1)
                candidateKeys.map { key ->
                    SourceComponent(
                        key = key,
                        ref = ComponentRef(event, sourceIndices.getValue(node.begin)),
                        node = node,
                        zones = zones,
                        rid = rid,
                        sequence = node.prop("SEQUENCE")?.value?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: 0,
                        stamp = node.prop("DTSTAMP")?.let(DefaultIcsEditor::parseDateTime)
                            ?.takeIf { it.isUtc }?.let { it.toInstant(zones, ZoneOffset.UTC) },
                        cancelled = node.prop("STATUS")?.value?.trim()?.equals("CANCELLED", ignoreCase = true) == true,
                        hasRid = ridLines.isNotEmpty(),
                        ridRange = ridLines.asSequence().flatMap { it.params.asSequence() }
                            .filter { IcsText.nameEquals(it.name, "RANGE") }.flatMap { it.values.asSequence() }
                            .firstOrNull { it.isNotEmpty() },
                        ambiguousIdentity = !unambiguous || invalidRid,
                    )
                }
            }
        }

        // 设计条款 C（损坏数据）的解释：仅在无法确定键时用行级 UID 报告不可用。
        return sources.ifEmpty {
            listOfNotNull(seriesKey(event.calendarId, event.uid)?.let {
                SourceComponent(it, ComponentRef(event, 0), null, ResourceZoneResolver(emptyMap()), ambiguousIdentity = true)
            })
        }
    }

    internal fun bind(source: SourceComponent, systemZone: ZoneId, masterZones: ResourceZoneResolver?): ComponentSpec {
        val zones = if (masterZones == null) source.zones else
            ResourceZoneResolver(source.zones.ownVtimezones, masterVtimezones = masterZones.ownVtimezones)
        val node = checkNotNull(source.node)
        val parsed = editor.parseEvent(node, systemZone, zones::resolve)
        val alarms = parsed?.alarms ?: editor.parseAlarms(node, systemZone, zones::resolve)
        val effective = EffectiveEvent(
            summary = node.prop("SUMMARY")?.value?.let(IcsText::unescape) ?: "",
            location = node.prop("LOCATION")?.value?.let(IcsText::unescape),
            description = node.prop("DESCRIPTION")?.value?.let(IcsText::unescape),
            alarms = snapshotList(alarms.mapIndexedNotNull { index, alarm ->
                displayTrigger(alarm, parsed?.dtStart?.isDateOnly == true)?.let { DisplayAlarm(index, it) }
            }),
        )
        return ComponentSpec(source.ref, source.rid, source.sequence, source.stamp, source.cancelled, parsed, zones, effective, source.ridRange)
    }

    private fun displayTrigger(alarm: ParsedValarm, allDay: Boolean): AlarmSpec? {
        if (!alarm.isDisplay) return null
        return when (val trigger = alarm.trigger) {
            is AlarmTrigger.Relative -> trigger.duration.takeIf { trigger.relatedStart && (allDay || it.isNegative || it.isZero) }
                ?.let(AlarmSpec::Relative)
            is AlarmTrigger.Absolute -> AlarmSpec.Absolute(trigger.instant)
            null -> null
        }
    }

    private fun seriesKey(calendarId: String, uid: String): SeriesKey? =
        try {
            SeriesKey(calendarId, uid)
        } catch (_: IllegalArgumentException) {
            null
        }
}

internal data class SourceComponent(
    val key: SeriesKey,
    val ref: ComponentRef,
    val node: IcsNode?,
    val zones: ResourceZoneResolver,
    val rid: IcsDateTime? = null,
    val sequence: Int = 0,
    val stamp: Instant? = null,
    val cancelled: Boolean = false,
    val hasRid: Boolean = false,
    val ridRange: String? = null,
    val ambiguousIdentity: Boolean = false,
) {
    fun hasInvalidStart(): Boolean =
        node?.props("DTSTART")?.map { it.raw }?.distinct()?.size != 1

    fun ruleProblem(): StopReason? {
        val rules = checkNotNull(node).props("RRULE").map { it.value.trim() }.distinct()
        return when {
            rules.any(String::isEmpty) -> StopReason.INVALID_DATA
            rules.size > 1 -> StopReason.UNSUPPORTED
            else -> null
        }
    }

    fun hasInvalidBaseLists(): Boolean =
        checkNotNull(node).let {
            (it.props("RDATE") + it.props("EXDATE")).any { line ->
                DefaultIcsEditor.dateListMembers(line).any { value -> value == null }
            }
        }
}
