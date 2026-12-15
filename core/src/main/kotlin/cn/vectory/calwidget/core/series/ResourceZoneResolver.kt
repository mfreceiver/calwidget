package cn.vectory.calwidget.core.series

import cn.vectory.calwidget.core.ical.DefaultTimezoneResolver
import cn.vectory.calwidget.core.ical.IcsDateTime
import cn.vectory.calwidget.core.ical.ResolvedDateTime
import java.time.Instant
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

    /** TZID 的严格解释结果：[Known]（能确定到一个时区）或 [Unknown]（资源内的声明不是单一固定偏移；没有声明时区库也不认识）。 */
    sealed interface ZoneBinding {
        class Known(val zone: ZoneId) : ZoneBinding

        data object Unknown : ZoneBinding
    }

    /**
     * 严格解释 [tzid]：资源内有同名声明时只认声明——它是单一固定偏移才是 [ZoneBinding.Known]，季节性或残缺的声明是 [ZoneBinding.Unknown]
     * （不回退到时区库：同名声明既然存在就说明资源另有定义，按另一个定义算出的偏移在换时点正好相反）。
     * 没有声明时只认时区库已知的名字。
     */
    fun bind(tzid: String): ZoneBinding {
        declaration(tzid)?.let { declaration ->
            return DefaultTimezoneResolver.fixedOffsetDeclaration(declaration)?.let { ZoneBinding.Known(it) } ?: ZoneBinding.Unknown
        }
        return DefaultTimezoneResolver.builtin.resolveKnown(tzid)?.let { ZoneBinding.Known(it) } ?: ZoneBinding.Unknown
    }

    /** 资源内关于 [tzid] 的声明原文：自身的优先，其次主事件资源的；都没有则 null。 */
    fun declaration(tzid: String): String? = ownVtimezones[tzid] ?: inheritedVtimezones[tzid]

    private fun bindings(declarations: Map<String, String>): Map<String, ZoneId?> =
        declarations.filterKeys { DefaultTimezoneResolver.builtin.resolveKnown(it) == null }
            .mapValues { DefaultTimezoneResolver.resolveDeclaration(it.value) }

    override fun equals(other: Any?): Boolean = other is ResourceZoneResolver &&
        ownBindings == other.ownBindings && inheritedBindings == other.inheritedBindings && fallback == other.fallback

    override fun hashCode(): Int = 31 * (31 * ownBindings.hashCode() + inheritedBindings.hashCode()) + fallback.hashCode()
}

/** 定时值的瞬时；全天值为 null（不做任何兜底，调用方自行决定如何处理）。 */
internal fun IcsDateTime.instantIn(systemZone: ZoneId, zoneOfTzid: (String) -> ZoneId?): Instant? =
    (resolve(systemZone, zoneOfTzid = zoneOfTzid) as? ResolvedDateTime.AtInstant)?.instant

/** 定时值的瞬时（时区按 [zones] 解析，解析不到用其兜底时区）；全天值抛 [IllegalStateException]。 */
internal fun IcsDateTime.toInstant(zones: ResourceZoneResolver, systemZone: ZoneId): Instant =
    (zones.resolve(this, systemZone) as ResolvedDateTime.AtInstant).instant
