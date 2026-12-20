package cn.vectory.calwidget.core.storage

/** 联系人跨库待确认操作类型（`contact_pending_system_ops.op_kind`，docs/DESIGN.md §13.3、§13.6）。 */
enum class PendingSystemOpKind(val storageKey: String) {
    ACK_DIRTY("ACK_DIRTY"),
    ACK_DELETE("ACK_DELETE"),
    MIRROR_CREATE("MIRROR_CREATE"),
    MIRROR_UPDATE("MIRROR_UPDATE"),
    MIRROR_DELETE("MIRROR_DELETE"),
    ;

    /**
     * 未结算前暂缓推送旧 Outbox 操作，防止用户撤销或再次修改未摄入前推送过期数据。
     * 仅 [ACK_DIRTY] 与 [ACK_DELETE] 为 `true`。
     */
    val blocksOutboxPush: Boolean
        get() = this == ACK_DIRTY || this == ACK_DELETE

    /** 墓碑结算类型：确认后删除 `system_contact_links` 并清除 pending，严禁晋升空候选基线。 */
    val isTombstoneSettlement: Boolean
        get() = this == ACK_DELETE || this == MIRROR_DELETE

    companion object {
        private val byKey = entries.associateBy { it.storageKey }

        fun fromStorageKey(key: String): PendingSystemOpKind =
            byKey[key] ?: throw IllegalArgumentException("未知的 PendingSystemOpKind：$key")
    }
}

/** `contact_pending_system_ops` 行记录（完整映射全部 13 列：与已确认基线严格分离）。 */
data class ContactPendingSystemOpRecord(
    val contactId: String,
    val accountGeneration: Int,
    val opKind: PendingSystemOpKind,
    val targetRawContactId: Long?,
    val targetSourceId: String?,
    val expectedVersion: Int?,
    val localGeneration: Long?,
    val inputSystemSnapshotJson: String?,
    val candidateSystemSnapshotJson: String?,
    val candidateVcardData: String?,
    val candidateEtag: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/**
 * `contact_pending_system_ops` 表仓储（docs/DESIGN.md §13.3、§13.6）。
 *
 * 与 [SystemContactLinkRepository] 严格分离：跨库 `applyBatch` 确认生效前不得覆盖已确认基线，
 * 确认后再经 [promoteAndClear] 在同一 SQLite 事务内原子结算。
 */
class ContactPendingSystemOpRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun upsert(record: ContactPendingSystemOpRecord): ContactPendingSystemOpRecord {
        require(record.contactId.isNotBlank()) { "contactId 不能为空" }
        return db.transaction { tx ->
            tx.exec(
                """INSERT INTO contact_pending_system_ops
                   ($PENDING_SYSTEM_OP_COLUMNS)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(contact_id) DO UPDATE SET
                       account_generation = excluded.account_generation,
                       op_kind = excluded.op_kind,
                       target_raw_contact_id = excluded.target_raw_contact_id,
                       target_source_id = excluded.target_source_id,
                       expected_version = excluded.expected_version,
                       local_generation = excluded.local_generation,
                       input_system_snapshot_json = excluded.input_system_snapshot_json,
                       candidate_system_snapshot_json = excluded.candidate_system_snapshot_json,
                       candidate_vcard_data = excluded.candidate_vcard_data,
                       candidate_etag = excluded.candidate_etag,
                       created_at_ms = excluded.created_at_ms,
                       updated_at_ms = excluded.updated_at_ms""",
                record.contactId,
                record.accountGeneration,
                record.opKind.storageKey,
                record.targetRawContactId,
                record.targetSourceId,
                record.expectedVersion,
                record.localGeneration,
                record.inputSystemSnapshotJson,
                record.candidateSystemSnapshotJson,
                record.candidateVcardData,
                record.candidateEtag,
                record.createdAtMs,
                record.updatedAtMs,
            )
            tx.selectPendingSystemOp(record.contactId)
                ?: throw IllegalStateException("写入 contact_pending_system_ops 后读取失败：${record.contactId}")
        }
    }

    fun get(contactId: String): ContactPendingSystemOpRecord? = db.transaction { tx ->
        tx.selectPendingSystemOp(contactId)
    }

    fun listAll(): List<ContactPendingSystemOpRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_PENDING_SYSTEM_OP ORDER BY created_at_ms, contact_id",
        ) { it.toPendingSystemOpRecord() }
    }

    fun listByGeneration(accountGeneration: Int): List<ContactPendingSystemOpRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_PENDING_SYSTEM_OP WHERE account_generation = ? ORDER BY created_at_ms, contact_id",
            accountGeneration,
        ) { it.toPendingSystemOpRecord() }
    }

    /** 返回当前阻塞 Outbox 推送的 `contact_id` 集合（仅含 `ACK_DIRTY` 与 `ACK_DELETE`）。 */
    fun listBlockingPushContactIds(): Set<String> = db.transaction { tx ->
        tx.query(
            "SELECT contact_id FROM contact_pending_system_ops WHERE op_kind IN (?, ?)",
            PendingSystemOpKind.ACK_DIRTY.storageKey,
            PendingSystemOpKind.ACK_DELETE.storageKey,
        ) { it.string(0) }.toSet()
    }

    fun delete(contactId: String): Boolean = db.transaction { tx ->
        tx.deletePendingSystemOpInTx(contactId)
    }

    /** 账户重建递增代次后清理旧代次 pending（`account_generation < currentGeneration`）。 */
    fun deleteStaleGenerations(currentGeneration: Int): Int = db.transaction { tx ->
        tx.exec("DELETE FROM contact_pending_system_ops WHERE account_generation < ?", currentGeneration)
        tx.changes().toInt()
    }

    /**
     * 原子跨库确认晋升：在同一 SQLite 事务内核验 `pending` 的 `op_kind` 与 `account_generation` 匹配：
     * - 不存在或不匹配：返回 `false`，不修改基线与 pending；
     * - [PendingSystemOpKind.ACK_DELETE] / [PendingSystemOpKind.MIRROR_DELETE]（墓碑结算）：
     *   **严禁机械晋升空候选基线**，删除 `system_contact_links` 对应行并清除 pending；
     * - 其余（[PendingSystemOpKind.ACK_DIRTY] / [PendingSystemOpKind.MIRROR_CREATE] / [PendingSystemOpKind.MIRROR_UPDATE]）：
     *   将 `candidate_*` 与确认后的 `(rawContactId, sourceId, newVersion)` 晋升写入 `system_contact_links.last_aligned_*`，
     *   并删除该 pending 行。
     *
     * 若非墓碑操作缺少必要的候选快照、vCard 正文或确认后的系统身份，则抛 [IllegalArgumentException] 并整体回滚。
     */
    fun promoteAndClear(
        contactId: String,
        expectedOpKind: PendingSystemOpKind,
        accountGeneration: Int,
        confirmedRawContactId: Long? = null,
        confirmedSourceId: String? = null,
        newSystemVersion: Int? = null,
        syncedAtMs: Long = clock(),
    ): Boolean = db.transaction { tx ->
        val pending = tx.selectPendingSystemOp(contactId) ?: return@transaction false
        if (pending.opKind != expectedOpKind || pending.accountGeneration != accountGeneration) {
            return@transaction false
        }

        if (pending.opKind.isTombstoneSettlement) {
            tx.deleteSystemContactLinkByContactIdInTx(contactId)
            tx.deletePendingSystemOpInTx(contactId)
            return@transaction true
        }

        val snapshotJson = pending.candidateSystemSnapshotJson
        val vcardData = pending.candidateVcardData
        val rawContactId = confirmedRawContactId ?: pending.targetRawContactId
        val sourceId = (confirmedSourceId ?: pending.targetSourceId)?.takeIf { it.isNotBlank() }

        require(!snapshotJson.isNullOrBlank()) {
            "非墓碑 pending($contactId/${pending.opKind}) 缺少 candidate_system_snapshot_json，拒绝晋升"
        }
        require(!vcardData.isNullOrBlank()) {
            "非墓碑 pending($contactId/${pending.opKind}) 缺少 candidate_vcard_data，拒绝晋升"
        }
        requireNotNull(rawContactId) {
            "非墓碑 pending($contactId/${pending.opKind}) 缺少 confirmedRawContactId，拒绝晋升"
        }
        requireNotNull(sourceId) {
            "非墓碑 pending($contactId/${pending.opKind}) 缺少 confirmedSourceId，拒绝晋升"
        }

        tx.upsertSystemContactLinkInTx(
            SystemContactLinkRecord(
                contactId = contactId,
                accountGeneration = pending.accountGeneration,
                systemRawContactId = rawContactId,
                systemSourceId = sourceId,
                lastSystemVersion = newSystemVersion,
                lastAlignedSystemSnapshotJson = snapshotJson,
                lastAlignedVcardData = vcardData,
                lastAlignedEtag = pending.candidateEtag,
                syncedAtMs = syncedAtMs,
            ),
        )
        tx.deletePendingSystemOpInTx(contactId)
        true
    }
}

private const val PENDING_SYSTEM_OP_COLUMNS =
    "contact_id, account_generation, op_kind, target_raw_contact_id, target_source_id, " +
        "expected_version, local_generation, input_system_snapshot_json, " +
        "candidate_system_snapshot_json, candidate_vcard_data, candidate_etag, " +
        "created_at_ms, updated_at_ms"

private const val SELECT_PENDING_SYSTEM_OP = "SELECT $PENDING_SYSTEM_OP_COLUMNS FROM contact_pending_system_ops"

private fun SqlTx.selectPendingSystemOp(contactId: String): ContactPendingSystemOpRecord? =
    query(
        "$SELECT_PENDING_SYSTEM_OP WHERE contact_id = ? LIMIT 1",
        contactId,
    ) { it.toPendingSystemOpRecord() }.firstOrNull()

private fun SqlTx.deletePendingSystemOpInTx(contactId: String): Boolean {
    exec("DELETE FROM contact_pending_system_ops WHERE contact_id = ?", contactId)
    return changes() > 0
}

private fun SqlRow.toPendingSystemOpRecord(): ContactPendingSystemOpRecord = ContactPendingSystemOpRecord(
    contactId = string(0),
    accountGeneration = long(1).toInt(),
    opKind = PendingSystemOpKind.fromStorageKey(string(2)),
    targetRawContactId = longOrNull(3),
    targetSourceId = stringOrNull(4),
    expectedVersion = intOrNull(5),
    localGeneration = longOrNull(6),
    inputSystemSnapshotJson = stringOrNull(7),
    candidateSystemSnapshotJson = stringOrNull(8),
    candidateVcardData = stringOrNull(9),
    candidateEtag = stringOrNull(10),
    createdAtMs = long(11),
    updatedAtMs = long(12),
)
