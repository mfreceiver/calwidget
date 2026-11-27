package cn.vectory.calwidget.core.model

/**
 * outbox 待执行操作类型（docs/DESIGN.md §4.1 DDL：`sync_outbox.op_kind`）。
 *
 * 同一事件只有一行 outbox（event_id UNIQUE）；新操作到达时按 docs/DESIGN.md §4.2 的合并表
 * 折叠成这四种之一，因此不会出现「同一事件同时有 CREATE 和 DELETE」这类互相打架的队列。
 */
enum class OutboxOpKind(val storageKey: String) {
    /** PUT 到 target_href，`If-None-Match: *`。 */
    CREATE("CREATE"),

    /** 以 stored remote_href + If-Match: etag 更新同一日历下的远端事件。 */
    UPDATE("UPDATE"),

    /** 跨日历移动：目标日历 PUT（If-None-Match: *）成功后，再以 old_etag DELETE 旧 href。 */
    MOVE("MOVE"),

    /** 以 old_remote_href + old_etag DELETE 远端事件。 */
    DELETE("DELETE"),
    ;

    companion object {
        private val byKey = entries.associateBy { it.storageKey }

        fun fromStorageKey(key: String): OutboxOpKind =
            byKey[key] ?: throw IllegalArgumentException("Unknown op_kind: $key")
    }
}
