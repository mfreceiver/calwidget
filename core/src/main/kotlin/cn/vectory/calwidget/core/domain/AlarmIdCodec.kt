package cn.vectory.calwidget.core.domain

import cn.vectory.calwidget.core.series.AlarmSpec
import cn.vectory.calwidget.core.series.DefaultOccurrenceIdCodec
import cn.vectory.calwidget.core.series.OccurrenceId
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.Base64

data class AlarmId(val occurrenceId: OccurrenceId, val index: Int, val trigger: AlarmSpec) {
    init { require(index >= 0) }
}

/**
 * 统一提醒身份（docs/DESIGN.md §13.2）：事件提醒 [EventAlarm] 保留 `a1.` / `f1.` 原语义；
 * 待办提醒 [TodoAlarm] 使用 `ta1.` / `tf1.` 并携带 `(todoId, slotKey, alarmKey)`。
 */
sealed interface AlarmIdentity {
    data class EventAlarm(val alarmId: AlarmId) : AlarmIdentity
    data class TodoAlarm(val todoId: String, val slotKey: String, val alarmKey: String) : AlarmIdentity {
        init {
            require(todoId.isNotBlank())
            require(slotKey.isNotBlank())
            require(alarmKey.isNotBlank())
        }
    }
}

/** a1 / ta1 提醒身份编码。 */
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

    /**
     * 统一编码：[AlarmIdentity.EventAlarm] 委托 [encode]（`a1.`）；[AlarmIdentity.TodoAlarm] 编为
     * `ta1.<todoId>.<slotKey>.<alarmKey>`，各段为无填充 URL-safe base64 的严格 UTF-8（非 ASCII 的 slotKey / alarmKey 不会被替换）。
     */
    fun encodeIdentity(identity: AlarmIdentity): String = when (identity) {
        is AlarmIdentity.EventAlarm -> encode(identity.alarmId)
        is AlarmIdentity.TodoAlarm -> "ta1.${encodeUtf8KeyPart(identity.todoId)}." +
            "${encodeUtf8KeyPart(identity.slotKey)}.${encodeUtf8KeyPart(identity.alarmKey)}"
    }

    /**
     * 统一解码：`a1.` 委托 [decode]；`ta1.` 要求恰好 4 个以 `.` 分隔的段，各段按严格 UTF-8 解码且非空白，
     * 并以 `encodeIdentity(it) == token` 的规范往返校验拒绝填充、多余 `.` 与非规范 base64（尾随非零位）；其余前缀一律返回 null。
     */
    fun decodeIdentity(token: String): AlarmIdentity? = when {
        token.startsWith("ta1.") -> {
            val parts = token.split('.', limit = 5)
            if (parts.size != 4) null else decodeKey {
                AlarmIdentity.TodoAlarm(
                    todoId = decodeUtf8KeyPart(parts[1]),
                    slotKey = decodeUtf8KeyPart(parts[2]),
                    alarmKey = decodeUtf8KeyPart(parts[3]),
                ).takeIf { encodeIdentity(it) == token }
            }
        }
        token.startsWith("a1.") -> decode(token)?.let { AlarmIdentity.EventAlarm(it) }
        else -> null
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

/**
 * 严格 UTF-8 编码（未配对代理项抛 [IllegalArgumentException]）。与 `core.series.strictUtf8` 同机制，
 * 此处不复用是因为 `core.domain -> core.series` 遗留边受架构守卫基线钉死，不得新增引用。
 */
internal fun encodeStrictUtf8(text: String): ByteArray = try {
    val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
    ByteArray(encoded.remaining()).also { encoded.get(it) }
} catch (error: CharacterCodingException) {
    throw IllegalArgumentException("Invalid Unicode text", error)
}

/** 待办身份各段按严格 UTF-8 编码（[encodeKeyPart] 的 US_ASCII 会把非 ASCII 字符替换成 `?`，不可用于 slotKey / alarmKey）。 */
internal fun encodeUtf8KeyPart(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(encodeStrictUtf8(text))

/** 与 [encodeUtf8KeyPart] 对称的严格解码：非法 base64 或非法 UTF-8 字节均抛 [IllegalArgumentException]，由 [decodeKey] 归一为 null。 */
internal fun decodeUtf8KeyPart(token: String): String = try {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(token))).toString()
} catch (error: CharacterCodingException) {
    throw IllegalArgumentException("Invalid UTF-8 text", error)
}
