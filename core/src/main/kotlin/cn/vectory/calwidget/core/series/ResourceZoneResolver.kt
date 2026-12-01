package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.DefaultTimezoneResolver
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.ResolvedDateTime
import java.time.ZoneId

/** 一个 VCALENDAR 的声明，以及缺失声明时可读的唯一主资源声明。 */
class ResourceZoneResolver(
    ownVtimezones: Map<String, String>,
    val fallback: ZoneId = DefaultTimezoneResolver.utc,
    masterVtimezones: Map<String, String> = emptyMap(),
) {
    val ownVtimezones: Map<String, String> = snapshotMap(ownVtimezones)
    private val inheritedVtimezones = snapshotMap(masterVtimezones.filterKeys { it !in ownVtimezones })
    private val ownBindings = bindings(this.ownVtimezones)
    private val inheritedBindings = bindings(inheritedVtimezones)

    /** 声明可定位但无法得到偏移的自定义 TZID。UTC 零偏移的合法声明不在此集合。 */
    val malformedTzids: Set<String> = snapshotSet(
        (ownBindings.entries + inheritedBindings.entries).filter { it.value == null }.map { it.key },
    )

    fun resolve(tzid: String): ZoneId =
        DefaultTimezoneResolver.builtin.resolveKnown(tzid) ?: ownBindings[tzid] ?: inheritedBindings[tzid] ?: fallback

    fun resolve(value: IcsDateTime, systemZone: ZoneId): ResolvedDateTime =
        value.resolve(systemZone, zoneOfTzid = ::resolve)

    private fun bindings(declarations: Map<String, String>): Map<String, ZoneId?> =
        declarations.filterKeys { DefaultTimezoneResolver.builtin.resolveKnown(it) == null }
            .mapValues { DefaultTimezoneResolver.resolveDeclaration(it.value) }

    override fun equals(other: Any?): Boolean = other is ResourceZoneResolver &&
        ownBindings == other.ownBindings && inheritedBindings == other.inheritedBindings && fallback == other.fallback

    override fun hashCode(): Int = 31 * (31 * ownBindings.hashCode() + inheritedBindings.hashCode()) + fallback.hashCode()
}
