package cn.vectory.calwidget.core.storage

/** 混合集合统一资源类型索引的组件分类（`collection_resource_index.component_kind`）。 */
enum class ResourceComponentKind(val storageKey: String) {
    VEVENT("VEVENT"),
    VTODO("VTODO"),
    MIXED_UNSUPPORTED("MIXED_UNSUPPORTED"),
    UNKNOWN("UNKNOWN"),
    ;

    companion object {
        private val byKey = entries.associateBy { it.storageKey }

        fun fromStorageKey(key: String): ResourceComponentKind =
            byKey[key] ?: throw IllegalArgumentException("Unknown component_kind: $key")
    }
}

/** 混合集合资源类型索引条目。 */
data class CollectionResourceEntry(
    val calendarId: String,
    val remoteHref: String,
    val componentKind: ResourceComponentKind,
    val etag: String?,
    val updatedAtMs: Long,
)

/** `collection_resource_index` 表仓储。 */
class CollectionResourceIndexRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun get(calendarId: String, remoteHref: String): CollectionResourceEntry? = db.transaction { tx ->
        tx.query(
            "$SELECT_INDEX WHERE calendar_id = ? AND remote_href = ? LIMIT 1",
            calendarId, remoteHref,
        ) { it.toCollectionResourceEntry() }.firstOrNull()
    }

    fun listByCalendar(calendarId: String): List<CollectionResourceEntry> = db.transaction { tx ->
        tx.query(
            "$SELECT_INDEX WHERE calendar_id = ? ORDER BY remote_href",
            calendarId,
        ) { it.toCollectionResourceEntry() }
    }

    fun upsert(
        calendarId: String,
        remoteHref: String,
        kind: ResourceComponentKind,
        etag: String?,
        updatedAtMs: Long = clock(),
    ) {
        db.transaction { tx ->
            tx.exec(
                """INSERT INTO collection_resource_index (calendar_id, remote_href, component_kind, etag, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?)
                   ON CONFLICT(calendar_id, remote_href) DO UPDATE SET
                       component_kind = excluded.component_kind,
                       etag = excluded.etag,
                       updated_at_ms = excluded.updated_at_ms""",
                calendarId, remoteHref, kind.storageKey, etag, updatedAtMs,
            )
        }
    }

    fun delete(calendarId: String, remoteHref: String) {
        db.transaction { tx ->
            tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ? AND remote_href = ?", calendarId, remoteHref)
        }
    }

    fun deleteByCalendar(calendarId: String) {
        db.transaction { tx ->
            tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ?", calendarId)
        }
    }

    fun replaceAllForCalendar(calendarId: String, entries: List<CollectionResourceEntry>) {
        db.transaction { tx ->
            tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ?", calendarId)
            for (entry in entries) {
                require(entry.calendarId == calendarId) {
                    "条目所属集合 ${entry.calendarId} 与目标集合 $calendarId 不一致"
                }
                tx.exec(
                    """INSERT INTO collection_resource_index (calendar_id, remote_href, component_kind, etag, updated_at_ms)
                       VALUES (?, ?, ?, ?, ?)
                       ON CONFLICT(calendar_id, remote_href) DO UPDATE SET
                           component_kind = excluded.component_kind,
                           etag = excluded.etag,
                           updated_at_ms = excluded.updated_at_ms""",
                    entry.calendarId, entry.remoteHref, entry.componentKind.storageKey, entry.etag, entry.updatedAtMs,
                )
            }
        }
    }

    private companion object {
        const val SELECT_INDEX =
            "SELECT calendar_id, remote_href, component_kind, etag, updated_at_ms FROM collection_resource_index"

        fun SqlRow.toCollectionResourceEntry(): CollectionResourceEntry = CollectionResourceEntry(
            calendarId = string(0),
            remoteHref = string(1),
            componentKind = ResourceComponentKind.fromStorageKey(string(2)),
            etag = stringOrNull(3),
            updatedAtMs = long(4),
        )
    }
}
