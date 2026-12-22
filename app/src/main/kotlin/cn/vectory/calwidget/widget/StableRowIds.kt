package cn.vectory.calwidget.widget

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Collections

/**
 * 通用稳定行 ID 分配器（FNV-1a 64-bit + 线性探测去碰撞）。
 * 在同一 `RemoteViewsFactory` 生命周期内保留已分配的 ID，避免刷新/滚动时行闪烁或串位。
 * 调用方传入带命名空间前缀的键（如 `ev:` / `td:` / `hdr:`）以隔离不同实体类型。
 */
internal class StableRowIds(private val hash: (String) -> Long = ::fnv1a64) {
    private val ids = HashMap<String, Long>()
    private val keysById = HashMap<Long, String>()

    fun ensure(keys: Collection<String>) {
        for (key in keys) {
            if (key !in ids) {
                ids[key] = allocate(key)
            }
        }
    }

    fun idFor(key: String): Long = ids.getOrPut(key) { allocate(key) }

    fun clear() {
        ids.clear()
        keysById.clear()
    }

    private fun allocate(key: String): Long {
        var id = hash(key) and Long.MAX_VALUE
        while (id in keysById) {
            id = (id + 1L) and Long.MAX_VALUE
        }
        keysById[id] = key
        return id
    }
}

internal fun fnv1a64(token: String): Long {
    var hash = -3750763034362895579L
    for (byte in token.toByteArray(Charsets.UTF_8)) {
        hash = (hash xor (byte.toLong() and 0xFF)) * 1099511628211L
    }
    return hash
}

/**
 * 为 `(widgetId, mode)` 生成确定性且相互隔离的 `PendingIntent` requestCode，
 * 杜绝多个挂件实例或不同入口共用固定 `REQ_ADD` + `FLAG_UPDATE_CURRENT` 导致模式串用。
 */
internal fun widgetAddRequestCode(widgetId: Int, mode: String): Int {
    val raw = fnv1a64("widget-add|$widgetId|$mode")
    val folded = (raw xor (raw ushr 32)).toInt() and Int.MAX_VALUE
    return if (folded == 0) 1 else folded
}

/** 对应 `(widgetId, mode)` 的唯一 Intent data URI 字符串。 */
internal fun widgetAddDataString(widgetId: Int, mode: String): String =
    "calwidget://widget-add/$widgetId/$mode"

/** 为 `(widgetId, channel)` 生成独立的 `PendingIntent` requestCode（表头、空态、列表模板等）。 */
internal fun widgetChannelRequestCode(widgetId: Int, channel: String): Int {
    val raw = fnv1a64("widget-channel|$widgetId|$channel")
    val folded = (raw xor (raw ushr 32)).toInt() and Int.MAX_VALUE
    return if (folded == 0) 1 else folded
}

/**
 * 从完整未截断可见数据集中计算下一次挂件本地重绘时刻：
 * `min(下一条可见定时日程结束时刻, 下一条可见未完成待办跨入逾期时刻, 次日本地 00:00)`。
 */
internal fun computeNextRerenderInstant(
    now: Instant,
    zone: ZoneId,
    nextEventEnd: Instant?,
    nextTodoOverdue: Instant?,
): Instant {
    val midnight = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
    val candidates = ArrayList<Instant>(3)
    candidates += midnight
    if (nextEventEnd != null && nextEventEnd.isAfter(now)) candidates += nextEventEnd
    if (nextTodoOverdue != null && nextTodoOverdue.isAfter(now)) candidates += nextTodoOverdue
    return candidates.min()
}
