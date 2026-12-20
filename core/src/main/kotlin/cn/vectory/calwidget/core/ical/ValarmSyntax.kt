package cn.vectory.calwidget.core.ical

import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * 共享 `VALARM` 语法解析与无损块操作辅助（供 [DefaultIcsEditor] 处理 `VEVENT` 与 [VTodoEditor] 处理 `VTODO` 复用）。
 *
 * - 解析支持多条提醒、相对（`RELATED=START` / `RELATED=END`）与绝对（`DATE-TIME`）触发器；
 * - 序列化与原地合并仅管理 `ACTION:DISPLAY` 提醒块，非 `DISPLAY`（`AUDIO` / `EMAIL` / 未知 `ACTION`）逐字保留原文；
 * - 无 Android 依赖、纯函数。
 */
internal object ValarmSyntax {

    private val DURATION_LIKE = Regex("^[+-]?P", RegexOption.IGNORE_CASE)

    fun parseAlarms(
        node: IcsNode,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
    ): List<ParsedValarm> =
        node.children
            .filter { IcsText.nameEquals(it.name, "VALARM") }
            .map { parseValarm(it, systemZone, zoneOfTzid) }
            .toList()

    fun parseValarm(
        node: IcsNode,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
    ): ParsedValarm =
        ParsedValarm(
            action = node.prop("ACTION")?.value?.trim()?.takeIf { it.isNotEmpty() },
            trigger = node.prop("TRIGGER")?.let { parseTrigger(it, systemZone, zoneOfTzid) },
            description = node.prop("DESCRIPTION")?.value?.let(IcsText::unescape),
        )

    fun parseTrigger(
        line: IcsContentLine,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
    ): AlarmTrigger? {
        val value = line.value.trim()
        if (value.isEmpty()) return null
        val relatedStart = !line.hasParam("RELATED", "END")
        val valueParam = line.paramValue("VALUE")?.uppercase()
        val isDuration = valueParam == "DURATION" || (valueParam == null && DURATION_LIKE.containsMatchIn(value))
        if (isDuration) {
            val duration = try {
                IcsDuration.parse(value)
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: ArithmeticException) {
                return null
            }
            return AlarmTrigger.Relative(duration, relatedStart)
        }
        val dt = DefaultIcsEditor.parseDateTime(line) ?: return null
        val resolved = resolveDateTimeOrNull(dt, systemZone, zoneOfTzid) as? ResolvedDateTime.AtInstant ?: return null
        return AlarmTrigger.Absolute(resolved.instant, resolved.zone)
    }

    /**
     * 构造单个 `DISPLAY` `VALARM` 块（不含 `BEGIN`/`END` 行）。
     * - [relatedEnd] = true 时写 `;RELATED=END`（如 `VTODO` 锚定 `DUE` / 推导截止）；
     * - 否则 [explicitRelated] = true 时写 `;RELATED=START`（如 `VEVENT` 全天提醒）；
     * - 否则省略 `RELATED` 参数（RFC 5545 默认 `RELATED=START`）。
     */
    fun alarmBlock(
        description: String,
        duration: Duration,
        explicitRelated: Boolean,
        relatedEnd: Boolean = false,
    ): List<IcsContentLine> {
        val params = when {
            relatedEnd -> ";RELATED=END"
            explicitRelated -> ";RELATED=START"
            else -> ""
        }
        return listOf(
            IcsContentLine.of("ACTION", "DISPLAY"),
            IcsContentLine.of("DESCRIPTION", IcsText.escape(description)),
            IcsContentLine.of("TRIGGER", IcsDuration.format(duration), params),
        )
    }

    /** 构造绝对时刻触发的 `DISPLAY` `VALARM` 块（不含 `BEGIN`/`END` 行）。 */
    fun absoluteAlarmBlock(description: String, triggerInstant: Instant): List<IcsContentLine> = listOf(
        IcsContentLine.of("ACTION", "DISPLAY"),
        IcsContentLine.of("DESCRIPTION", IcsText.escape(description)),
        IcsContentLine.of("TRIGGER", IcsFormat.utc(triggerInstant), ";VALUE=DATE-TIME"),
    )

    fun isDisplayAlarm(node: IcsNode): Boolean =
        node.prop("ACTION")?.value?.trim()?.equals("DISPLAY", ignoreCase = true) == true

    /**
     * 原位复用完全相同的 `DISPLAY` `VALARM` 块（保留其原始折行），其余删除；多出的新块追加到组件正文末尾。
     * 非 `DISPLAY` `VALARM` 一律不动。
     */
    fun applyDisplayAlarms(body: MutableList<IcsContentLine>, wanted: List<List<IcsContentLine>>) {
        val display = IcsBlock.build(body).children.filter(::isDisplayAlarm)
        for (i in display.indices.reversed()) {
            val node = display[i]
            val rangeStart = node.begin
            val rangeEnd = if (node.hasEnd) node.end else body.size - 1
            val w = wanted.getOrNull(i)
            if (w != null && node.bodyLines.map { it.raw } == w.map { it.raw }) continue
            body.subList(rangeStart, rangeEnd + 1).clear()
            if (w != null) {
                val block = ArrayList<IcsContentLine>(w.size + 2)
                block += IcsContentLine.begin("VALARM")
                block += w
                block += IcsContentLine.end("VALARM")
                body.addAll(rangeStart, block)
            }
        }
        for (i in display.size until wanted.size) {
            body += IcsContentLine.begin("VALARM")
            body += wanted[i]
            body += IcsContentLine.end("VALARM")
        }
    }

    /**
     * 将已解析触发器换算为绝对触发时刻；缺少对应锚点或发生时间溢出时返回 `null`。
     */
    fun resolveTriggerInstant(
        trigger: AlarmTrigger,
        startInstant: Instant?,
        endInstant: Instant?,
    ): Instant? = when (trigger) {
        is AlarmTrigger.Absolute -> trigger.instant
        is AlarmTrigger.Relative -> {
            val anchor = if (trigger.relatedStart) startInstant else endInstant
            anchor?.let {
                try {
                    it.plus(trigger.duration)
                } catch (_: ArithmeticException) {
                    null
                }
            }
        }
    }

    private fun resolveDateTimeOrNull(
        dt: IcsDateTime,
        systemZone: ZoneId,
        zoneOfTzid: (String) -> ZoneId,
    ): ResolvedDateTime? = try {
        dt.resolve(systemZone, systemZone, zoneOfTzid)
    } catch (_: DateTimeException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}
