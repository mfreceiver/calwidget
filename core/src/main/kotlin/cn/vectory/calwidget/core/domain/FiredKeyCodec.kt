package cn.vectory.calwidget.core.domain

import java.time.Instant

/** f1 投递键包含提醒身份及该次预约的原到期时刻。 */
object FiredKeyCodec {
    fun encode(id: AlarmId, expected: Instant): String {
        require(expected.nano == 0)
        return "f1.${encodeKeyPart(AlarmIdCodec.encode(id))}.${expected.epochSecond}"
    }

    fun decode(token: String): Pair<AlarmId, Instant>? {
        val parts = token.split('.', limit = 4)
        if (parts.size != 3 || parts[0] != "f1") return null
        val seconds = parts[2].toLongOrNull() ?: return null
        return decodeKey {
            val id = AlarmIdCodec.decode(decodeKeyPart(parts[1])) ?: return null
            val expected = Instant.ofEpochSecond(seconds)
            (id to expected).takeIf { encode(id, expected) == token }
        }
    }
}
