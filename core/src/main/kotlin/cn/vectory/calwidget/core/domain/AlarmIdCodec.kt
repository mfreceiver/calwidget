package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.Base64

data class AlarmId(val occurrenceId: OccurrenceId, val index: Int, val trigger: AlarmSpec) {
    init { require(index >= 0) }
}

/** a1 提醒身份编码。 */
object AlarmIdCodec {
    fun encode(id: AlarmId): String {
        val token = encodeKeyPart(DefaultOccurrenceIdCodec.encode(id.occurrenceId))
        val spec = when (val trigger = id.trigger) {
            is AlarmSpec.Absolute -> {
                require(trigger.fireAt.nano == 0)
                "a.${trigger.fireAt.epochSecond}"
            }
            is AlarmSpec.Relative -> {
                require(trigger.offset.nano == 0)
                "r.${trigger.offset.seconds}"
            }
        }
        return "a1.$token.${id.index}.$spec"
    }

    fun decode(token: String): AlarmId? {
        val parts = token.split('.', limit = 6)
        if (parts.size != 5 || parts[0] != "a1") return null
        val index = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val seconds = parts[4].toLongOrNull() ?: return null
        return decodeKey {
            val occurrence = DefaultOccurrenceIdCodec.decode(decodeKeyPart(parts[1])) ?: return null
            val trigger = when (parts[3]) {
                "a" -> AlarmSpec.Absolute(Instant.ofEpochSecond(seconds))
                "r" -> AlarmSpec.Relative(Duration.ofSeconds(seconds))
                else -> return null
            }
            AlarmId(occurrence, index, trigger).takeIf { encode(it) == token }
        }
    }
}

internal fun encodeKeyPart(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.US_ASCII))

internal fun decodeKeyPart(token: String): String =
    String(Base64.getUrlDecoder().decode(token), Charsets.US_ASCII)

internal inline fun <T> decodeKey(block: () -> T?): T? = try {
    block()
} catch (_: IllegalArgumentException) {
    null
} catch (_: DateTimeException) {
    null
}
