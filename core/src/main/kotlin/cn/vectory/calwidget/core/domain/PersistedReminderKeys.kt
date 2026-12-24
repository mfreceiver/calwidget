package cn.vectory.calwidget.core.domain

import java.time.Instant

/** Operations on persisted reminder keys used when reconciling task identities. */
object PersistedReminderKeys {
    fun snoozeTodoId(key: String): String? = (AlarmIdCodec.decodeIdentity(key) as? AlarmIdentity.TodoAlarm)?.todoId
    fun firedTodoId(key: String): String? = (FiredKeyCodec.decodeIdentity(key)?.first as? AlarmIdentity.TodoAlarm)?.todoId

    fun moveSnooze(key: String, fromId: String, toId: String): String? {
        val identity = AlarmIdCodec.decodeIdentity(key) as? AlarmIdentity.TodoAlarm ?: return null
        if (identity.todoId != fromId) return null
        return AlarmIdCodec.encodeIdentity(identity.copy(todoId = toId))
    }

    fun moveFired(key: String, fromId: String, toId: String): String? {
        val (identity, expected) = FiredKeyCodec.decodeIdentity(key) ?: return null
        if (identity !is AlarmIdentity.TodoAlarm || identity.todoId != fromId) return null
        return FiredKeyCodec.encodeIdentity(identity.copy(todoId = toId), expected)
    }

    fun legacyFired(id: AlarmId, expected: Instant): String = FiredKeyCodec.encode(id, expected)
}
