package cn.vectory.calwidget.core.series

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Base64
import java.util.Locale

interface OccurrenceIdCodec {
    fun encode(id: OccurrenceId): String
    fun decode(encoded: String): OccurrenceId?
}

object DefaultOccurrenceIdCodec : OccurrenceIdCodec {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val wallFormat = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

    override fun encode(id: OccurrenceId): String {
        val key = id.seriesKey
        val prefix = "o1.${encodeText(key.calendarId)}.${encodeText(key.uid)}."
        return prefix + when (id) {
            is OccurrenceId.Single -> "s"
            is OccurrenceId.Recurring -> when (val slot = id.originalSlot) {
                is RecurrenceSlot.CivilDate -> "d.${slot.date.toEpochDay()}"
                is RecurrenceSlot.ExactInstant -> "i.${slot.at.epochSecond}"
                is RecurrenceSlot.FloatingWall -> "w.${wallFormat.format(slot.wall)}"
            }
        }
    }

    override fun decode(encoded: String): OccurrenceId? {
        val parts = encoded.split('.', limit = 6)
        if (parts.size !in 4..5 || parts[0] != "o1") return null
        return try {
            val key = SeriesKey(decodeText(parts[1]), decodeText(parts[2]))
            val id = if (parts.size == 4 && parts[3] == "s") {
                OccurrenceId.Single(key)
            } else {
                if (parts.size != 5) return null
                val value = parts[4]
                val slot = when (parts[3]) {
                    "d" -> RecurrenceSlot.CivilDate(LocalDate.ofEpochDay(value.toLong()))
                    "i" -> RecurrenceSlot.ExactInstant(Instant.ofEpochSecond(value.toLong()))
                    "w" -> RecurrenceSlot.FloatingWall(LocalDateTime.parse(value, wallFormat))
                    else -> return null
                }
                OccurrenceId.Recurring(key, slot)
            }
            id.takeIf { encode(it) == encoded }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        } catch (_: DateTimeException) {
            null
        }
    }

    private fun encodeText(value: String): String = encoder.encodeToString(strictUtf8(value))

    private fun decodeText(value: String): String =
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(decoder.decode(value))).toString()
}

object OccurrenceIdOrder : Comparator<OccurrenceId> {
    override fun compare(a: OccurrenceId, b: OccurrenceId): Int {
        val calendar = compareUtf8(a.seriesKey.calendarId, b.seriesKey.calendarId)
        if (calendar != 0) return calendar
        val uid = compareUtf8(a.seriesKey.uid, b.seriesKey.uid)
        if (uid != 0) return uid
        if (a is OccurrenceId.Single) return if (b is OccurrenceId.Single) 0 else -1
        if (b is OccurrenceId.Single) return 1
        return RecurrenceSlotOrder.compare(
            (a as OccurrenceId.Recurring).originalSlot,
            (b as OccurrenceId.Recurring).originalSlot,
        )
    }
}

internal object RecurrenceSlotOrder : Comparator<RecurrenceSlot> {
    override fun compare(a: RecurrenceSlot, b: RecurrenceSlot): Int = when (a) {
        is RecurrenceSlot.CivilDate -> if (b is RecurrenceSlot.CivilDate) a.date.compareTo(b.date) else -1
        is RecurrenceSlot.ExactInstant -> when (b) {
            is RecurrenceSlot.CivilDate -> 1
            is RecurrenceSlot.ExactInstant -> a.at.compareTo(b.at)
            is RecurrenceSlot.FloatingWall -> -1
        }
        is RecurrenceSlot.FloatingWall -> if (b is RecurrenceSlot.FloatingWall) a.wall.compareTo(b.wall) else 1
    }
}

internal fun strictUtf8(value: String): ByteArray = try {
    val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value))
    ByteArray(encoded.remaining()).also { encoded.get(it) }
} catch (error: CharacterCodingException) {
    throw IllegalArgumentException("Invalid Unicode text", error)
}

internal fun compareUtf8(a: String, b: String): Int {
    val first = strictUtf8(a)
    val second = strictUtf8(b)
    for (i in 0 until minOf(first.size, second.size)) {
        val diff = (first[i].toInt() and 0xff) - (second[i].toInt() and 0xff)
        if (diff != 0) return diff
    }
    return first.size.compareTo(second.size)
}
