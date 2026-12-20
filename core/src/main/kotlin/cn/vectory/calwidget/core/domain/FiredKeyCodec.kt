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

    /** 统一编码：[AlarmIdentity.EventAlarm] 委托 [encode]（`f1.`）；[AlarmIdentity.TodoAlarm] 编为 `tf1.<ta1 身份>.<expectedEpochSecond>`。 */
    fun encodeIdentity(identity: AlarmIdentity, expected: Instant): String {
        require(expected.nano == 0)
        return when (identity) {
            is AlarmIdentity.EventAlarm -> encode(identity.alarmId, expected)
            is AlarmIdentity.TodoAlarm ->
                "tf1.${encodeUtf8KeyPart(AlarmIdCodec.encodeIdentity(identity))}.${expected.epochSecond}"
        }
    }

    /**
     * 统一解码：`f1.` 委托 [decode]；`tf1.` 要求恰好 3 个以 `.` 分隔的段，内层身份必须是 `ta1.` 待办身份
     * （`tf1.` 包裹 `a1.` / `f1.` 等跨前缀令牌一律拒绝），秒数须为规范十进制，并以 `encodeIdentity` 往返校验收口；其余前缀返回 null。
     */
    fun decodeIdentity(token: String): Pair<AlarmIdentity, Instant>? = when {
        token.startsWith("tf1.") -> decodeTodo(token)
        token.startsWith("f1.") -> decode(token)?.let { (id, at) -> AlarmIdentity.EventAlarm(id) to at }
        else -> null
    }

    private fun decodeTodo(token: String): Pair<AlarmIdentity, Instant>? {
        val parts = token.split('.', limit = 4)
        if (parts.size != 3) return null
        val seconds = parts[2].toLongOrNull() ?: return null
        return decodeKey {
            val identity = AlarmIdCodec.decodeIdentity(decodeUtf8KeyPart(parts[1])) as? AlarmIdentity.TodoAlarm ?: return null
            val expected = Instant.ofEpochSecond(seconds)
            (identity to expected).takeIf { encodeIdentity(it.first, it.second) == token }
        }
    }
}
