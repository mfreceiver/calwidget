package cn.vectory.calwidget.core.storage

/** `system_contact_links` 行记录（完整映射全部 9 列：仅存已确认共同祖先基线）。 */
data class SystemContactLinkRecord(
    val contactId: String,
    val accountGeneration: Int,
    val systemRawContactId: Long,
    val systemSourceId: String,
    val lastSystemVersion: Int?,
    val lastAlignedSystemSnapshotJson: String,
    val lastAlignedVcardData: String,
    val lastAlignedEtag: String?,
    val syncedAtMs: Long,
)

/**
 * `system_contact_links` 表仓储（docs/DESIGN.md §13.3、§13.6）。
 *
 * 仅持久化已获系统端确认对齐的共同祖先基线；未确认改动写入 [ContactPendingSystemOpRepository]，
 * 确认生效后再经原子事务晋升写入本表。
 */
class SystemContactLinkRepository(
    private val db: SqlDatabase,
    @Suppress("unused")
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun getByContactId(contactId: String): SystemContactLinkRecord? = db.transaction { tx ->
        tx.selectSystemContactLinkByContactId(contactId)
    }

    fun getByRawContactId(accountGeneration: Int, rawContactId: Long): SystemContactLinkRecord? = db.transaction { tx ->
        tx.query(
            "$SELECT_SYSTEM_CONTACT_LINK WHERE account_generation = ? AND system_raw_contact_id = ? LIMIT 1",
            accountGeneration, rawContactId,
        ) { it.toSystemContactLinkRecord() }.firstOrNull()
    }

    fun getBySourceId(accountGeneration: Int, sourceId: String): SystemContactLinkRecord? = db.transaction { tx ->
        tx.query(
            "$SELECT_SYSTEM_CONTACT_LINK WHERE account_generation = ? AND system_source_id = ? LIMIT 1",
            accountGeneration, sourceId,
        ) { it.toSystemContactLinkRecord() }.firstOrNull()
    }

    fun listByGeneration(accountGeneration: Int): List<SystemContactLinkRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_SYSTEM_CONTACT_LINK WHERE account_generation = ? ORDER BY contact_id",
            accountGeneration,
        ) { it.toSystemContactLinkRecord() }
    }

    /**
     * 按主键 `contact_id` 插入或更新基线映射。
     * 若 `(account_generation, system_raw_contact_id)` 或 `(account_generation, system_source_id)`
     * 与另一 `contact_id` 冲突，将由 SQLite 唯一约束直接报错（fail-loud），不会静默覆盖他人映射。
     */
    fun upsert(record: SystemContactLinkRecord): SystemContactLinkRecord {
        require(record.contactId.isNotBlank()) { "contactId 不能为空" }
        require(record.systemSourceId.isNotBlank()) { "systemSourceId 不能为空" }
        return db.transaction { tx ->
            tx.upsertSystemContactLinkInTx(record)
            tx.selectSystemContactLinkByContactId(record.contactId)
                ?: throw IllegalStateException("写入 system_contact_links 后读取失败：${record.contactId}")
        }
    }

    fun deleteByContactId(contactId: String): Boolean = db.transaction { tx ->
        tx.deleteSystemContactLinkByContactIdInTx(contactId)
    }

    /** 账户重建递增代次后清理旧代次映射（`account_generation < currentGeneration`），防串绑。 */
    fun deleteStaleGenerations(currentGeneration: Int): Int = db.transaction { tx ->
        tx.exec("DELETE FROM system_contact_links WHERE account_generation < ?", currentGeneration)
        tx.changes().toInt()
    }
}

internal const val SYSTEM_CONTACT_LINK_COLUMNS =
    "contact_id, account_generation, system_raw_contact_id, system_source_id, last_system_version, " +
        "last_aligned_system_snapshot_json, last_aligned_vcard_data, last_aligned_etag, synced_at_ms"

internal const val SELECT_SYSTEM_CONTACT_LINK = "SELECT $SYSTEM_CONTACT_LINK_COLUMNS FROM system_contact_links"

internal fun SqlTx.selectSystemContactLinkByContactId(contactId: String): SystemContactLinkRecord? =
    query(
        "$SELECT_SYSTEM_CONTACT_LINK WHERE contact_id = ? LIMIT 1",
        contactId,
    ) { it.toSystemContactLinkRecord() }.firstOrNull()

internal fun SqlTx.upsertSystemContactLinkInTx(record: SystemContactLinkRecord) {
    exec(
        """INSERT INTO system_contact_links
           ($SYSTEM_CONTACT_LINK_COLUMNS)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(contact_id) DO UPDATE SET
               account_generation = excluded.account_generation,
               system_raw_contact_id = excluded.system_raw_contact_id,
               system_source_id = excluded.system_source_id,
               last_system_version = excluded.last_system_version,
               last_aligned_system_snapshot_json = excluded.last_aligned_system_snapshot_json,
               last_aligned_vcard_data = excluded.last_aligned_vcard_data,
               last_aligned_etag = excluded.last_aligned_etag,
               synced_at_ms = excluded.synced_at_ms""",
        record.contactId,
        record.accountGeneration,
        record.systemRawContactId,
        record.systemSourceId,
        record.lastSystemVersion,
        record.lastAlignedSystemSnapshotJson,
        record.lastAlignedVcardData,
        record.lastAlignedEtag,
        record.syncedAtMs,
    )
}

internal fun SqlTx.deleteSystemContactLinkByContactIdInTx(contactId: String): Boolean {
    exec("DELETE FROM system_contact_links WHERE contact_id = ?", contactId)
    return changes() > 0
}

private fun SqlRow.toSystemContactLinkRecord(): SystemContactLinkRecord = SystemContactLinkRecord(
    contactId = string(0),
    accountGeneration = long(1).toInt(),
    systemRawContactId = long(2),
    systemSourceId = string(3),
    lastSystemVersion = intOrNull(4),
    lastAlignedSystemSnapshotJson = string(5),
    lastAlignedVcardData = string(6),
    lastAlignedEtag = stringOrNull(7),
    syncedAtMs = long(8),
)
