package cn.vectory.calwidget.core.storage

/** `contact_outbox` 行记录（完整映射全部列）。 */
data class ContactOutboxRecord(
    val id: Long,
    val contactId: String,
    val generation: Long,
    val opKind: ResourceOpKind,
    val targetAddressbookId: String,
    val targetHref: String?,
    val oldAddressbookId: String?,
    val oldRemoteHref: String?,
    val oldEtag: String?,
    val confirmedTargetHref: String?,
    val confirmedTargetVcard: String?,
    val confirmedTargetEtag: String?,
    val sourceDeleted: Boolean,
    val sourceDeleteEtag: String?,
    val attemptCount: Int,
    val lastError: String?,
    val nextAttemptAtMs: Long?,
    val createdAtMs: Long,
) {
    /** MOVE 步骤 1 已获确认、仅剩源资源清理阶段。 */
    val isMoveCleanupOnly: Boolean
        get() = opKind == ResourceOpKind.MOVE && targetHref == null && confirmedTargetHref != null
}

/** 联系人新本地操作意图（尚未与既有 `contact_outbox` 合并）。 */
internal sealed interface NewContactOp {
    data class Create(val addressbookId: String, val href: String) : NewContactOp
    data class Update(val targetAddressbookId: String, val href: String? = null) : NewContactOp
    data class Delete(val remoteHref: String? = null, val etag: String? = null) : NewContactOp
}

/**
 * `contact_outbox` 仓储：实现与 `docs/DESIGN.md §4.2` 完全等价的合并状态机与操作世代护栏。
 *
 * - `CREATE + UPDATE(含换通讯录)` → 保持 `CREATE`，更新目标与路径，清零退避
 * - `CREATE + DELETE` → 删除 outbox 并物理删除 `contacts` 行（若已有未拒 PUT 尝试则转为清理墓碑 `DELETE`）
 * - `UPDATE + MOVE` → 升级 `MOVE`，保留最初 `old_*`
 * - `MOVE + UPDATE(换回原通讯录)` → 退化回 `UPDATE`，恢复 `old_remote_href`
 * - `UPDATE/MOVE + DELETE` → 转为 `DELETE`（`MOVE` 态保留源 `old_*`、`source_deleted`、`source_delete_etag`）
 */
class ContactOutboxRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun get(contactId: String): ContactOutboxRecord? = db.transaction { tx -> tx.selectContactOutbox(contactId) }

    fun listAll(): List<ContactOutboxRecord> = db.transaction { tx ->
        tx.query("$SELECT_CONTACT_OUTBOX ORDER BY created_at_ms, id") { it.toContactOutboxRecord() }
    }

    /** 到期待推送条目：写入优先，同级按入队时间与自增 ID 排序。 */
    fun listDue(nowMs: Long): List<ContactOutboxRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_CONTACT_OUTBOX WHERE next_attempt_at_ms IS NULL OR next_attempt_at_ms <= ? " +
                "ORDER BY op_kind = 'DELETE', created_at_ms, id",
            nowMs,
        ) { it.toContactOutboxRecord() }
    }

    fun enqueueCreate(contactId: String, targetAddressbookId: String, targetHref: String): ContactOutboxRecord =
        db.transaction { tx ->
            val snapshot = tx.requireContactMeta(contactId)
            val existing = tx.selectContactOutbox(contactId)
            val merged = checkNotNull(
                merge(
                    existing = existing,
                    currentAddressbookId = snapshot.addressbookId,
                    currentRemoteHref = snapshot.remoteHref,
                    currentEtag = snapshot.etag,
                    newOp = NewContactOp.Create(targetAddressbookId, targetHref),
                    nowMs = clock(),
                    contactId = contactId,
                ),
            )
            tx.writeContactOutbox(merged)
        }

    fun enqueueUpdate(
        contactId: String,
        targetAddressbookId: String,
        targetHref: String? = null,
        currentAddressbookId: String? = null,
        currentRemoteHref: String? = null,
        currentEtag: String? = null,
    ): ContactOutboxRecord = db.transaction { tx ->
        val snapshot = tx.requireContactMeta(contactId)
        val existing = tx.selectContactOutbox(contactId)
        val merged = checkNotNull(
            merge(
                existing = existing,
                currentAddressbookId = currentAddressbookId ?: snapshot.addressbookId,
                currentRemoteHref = currentRemoteHref ?: snapshot.remoteHref,
                currentEtag = currentEtag ?: snapshot.etag,
                newOp = NewContactOp.Update(targetAddressbookId, targetHref),
                nowMs = clock(),
                contactId = contactId,
            ),
        )
        tx.writeContactOutbox(merged)
    }

    fun enqueueMove(
        contactId: String,
        targetAddressbookId: String,
        targetHref: String? = null,
        oldAddressbookId: String? = null,
        oldRemoteHref: String? = null,
        oldEtag: String? = null,
    ): ContactOutboxRecord = db.transaction { tx ->
        val snapshot = tx.requireContactMeta(contactId)
        val existing = tx.selectContactOutbox(contactId)
        val merged = checkNotNull(
            merge(
                existing = existing,
                currentAddressbookId = oldAddressbookId ?: snapshot.addressbookId,
                currentRemoteHref = oldRemoteHref ?: snapshot.remoteHref,
                currentEtag = oldEtag ?: snapshot.etag,
                newOp = NewContactOp.Update(targetAddressbookId, targetHref),
                nowMs = clock(),
                contactId = contactId,
            ),
        )
        tx.writeContactOutbox(merged)
    }

    /**
     * 入队删除并执行合并。
     * - `CREATE + DELETE` 且无可能落盘的未拒尝试时：删除 `contact_outbox` 与 `contacts` 行并返回 `null`；
     * - 否则写入合并后的 `DELETE` 记录并返回。
     */
    fun enqueueDelete(
        contactId: String,
        remoteHref: String? = null,
        etag: String? = null,
        unconfirmedCreateLanded: Boolean? = null,
    ): ContactOutboxRecord? = db.transaction { tx ->
        val snapshot = tx.requireContactMeta(contactId)
        val existing = tx.selectContactOutbox(contactId)
        val landed = unconfirmedCreateLanded ?: tx.hasUnrejectedPutAttempt(contactId)
        val merged = merge(
            existing = existing,
            currentAddressbookId = snapshot.addressbookId,
            currentRemoteHref = snapshot.remoteHref,
            currentEtag = snapshot.etag,
            newOp = NewContactOp.Delete(remoteHref, etag),
            nowMs = clock(),
            unconfirmedCreateLanded = landed,
            contactId = contactId,
        )
        if (merged == null) {
            tx.exec("DELETE FROM contact_outbox WHERE contact_id = ?", contactId)
            tx.exec("DELETE FROM contacts WHERE id = ?", contactId)
            null
        } else {
            tx.writeContactOutbox(merged)
        }
    }

    /** 记录一次推送退避（世代护栏：只更新仍是 [generation] 的待办）。 */
    fun recordBackoff(contactId: String, generation: Long, nextAttemptAtMs: Long, error: String): Boolean =
        db.transaction { tx ->
            tx.exec(
                """UPDATE contact_outbox
                   SET attempt_count = attempt_count + 1, next_attempt_at_ms = ?, last_error = ?
                   WHERE contact_id = ? AND generation = ?""",
                nextAttemptAtMs, error, contactId, generation,
            )
            tx.changes() > 0
        }

    /**
     * 记录步骤 1 已获确认的目标副本（世代护栏）。
     * 对 `MOVE` 操作同时将 `target_href` 置空，进入仅清理源副本阶段。
     */
    fun markConfirmedTarget(
        contactId: String,
        generation: Long,
        targetHref: String,
        targetVcard: String,
        targetEtag: String?,
    ): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE contact_outbox
               SET confirmed_target_href = ?,
                   confirmed_target_vcard = ?,
                   confirmed_target_etag = ?,
                   target_href = CASE WHEN op_kind = 'MOVE' THEN NULL ELSE target_href END
               WHERE contact_id = ? AND generation = ?""",
            targetHref, targetVcard, targetEtag, contactId, generation,
        )
        tx.changes() > 0
    }

    /** 源 `DELETE` 发包前落库 `If-Match` 强标签（世代护栏且要求源尚未标记已删）。 */
    fun recordSourceDeleteRequest(contactId: String, generation: Long, expectedEtag: String): Boolean {
        require(isStrongEtag(expectedEtag)) { "源 DELETE If-Match 标签必须为强 ETag：$expectedEtag" }
        return db.transaction { tx ->
            tx.exec(
                """UPDATE contact_outbox
                   SET source_delete_etag = ?
                   WHERE contact_id = ? AND generation = ? AND op_kind IN ('MOVE', 'DELETE') AND source_deleted = 0""",
                expectedEtag, contactId, generation,
            )
            tx.changes() > 0
        }
    }

    /** 源 `DELETE` 已获成功确认（世代护栏），清除悬而未决的 `source_delete_etag`。 */
    fun markSourceDeleted(contactId: String, generation: Long): Boolean = db.transaction { tx ->
        tx.exec(
            """UPDATE contact_outbox
               SET source_deleted = 1, source_delete_etag = NULL
               WHERE contact_id = ? AND generation = ? AND op_kind IN ('MOVE', 'DELETE')""",
            contactId, generation,
        )
        tx.changes() > 0
    }

    /** 仅当 outbox 仍属于 [generation] 时移除该条目。 */
    fun complete(contactId: String, generation: Long): Boolean = db.transaction { tx ->
        tx.exec("DELETE FROM contact_outbox WHERE contact_id = ? AND generation = ?", contactId, generation)
        tx.changes() > 0
    }

    /** 纯合并函数（`docs/DESIGN.md §4.2` 状态机）。返回 `null` 表示 `CREATE + DELETE` 抵消。 */
    internal fun merge(
        existing: ContactOutboxRecord?,
        currentAddressbookId: String,
        currentRemoteHref: String?,
        currentEtag: String?,
        newOp: NewContactOp,
        nowMs: Long = clock(),
        unconfirmedCreateLanded: Boolean = false,
        contactId: String? = existing?.contactId,
    ): ContactOutboxRecord? {
        val id = contactId ?: throw IllegalArgumentException("contactId 不能为空")
        val merged = merge0(existing, id, currentAddressbookId, currentRemoteHref, currentEtag, newOp, nowMs, unconfirmedCreateLanded)
            ?: return null
        if (existing == null) return merged
        val retargeted = merged.opKind != existing.opKind ||
            merged.targetAddressbookId != existing.targetAddressbookId ||
            merged.targetHref != existing.targetHref
        return merged.copy(generation = if (retargeted) existing.generation + 1 else existing.generation)
    }

    internal fun enqueueInTx(
        tx: SqlTx,
        contactId: String,
        currentAddressbookId: String,
        currentRemoteHref: String?,
        currentEtag: String?,
        newOp: NewContactOp,
        nowMs: Long = clock(),
        unconfirmedCreateLanded: Boolean? = null,
    ): ContactOutboxRecord? {
        val existing = tx.selectContactOutbox(contactId)
        val landed = unconfirmedCreateLanded ?: if (newOp is NewContactOp.Delete) tx.hasUnrejectedPutAttempt(contactId) else false
        val merged = merge(
            existing = existing,
            currentAddressbookId = currentAddressbookId,
            currentRemoteHref = currentRemoteHref,
            currentEtag = currentEtag,
            newOp = newOp,
            nowMs = nowMs,
            unconfirmedCreateLanded = landed,
            contactId = contactId,
        )
        if (merged == null) {
            tx.exec("DELETE FROM contact_outbox WHERE contact_id = ?", contactId)
            tx.exec("DELETE FROM contacts WHERE id = ?", contactId)
            return null
        }
        return tx.writeContactOutbox(merged)
    }

    private fun merge0(
        existing: ContactOutboxRecord?,
        contactId: String,
        currentAddressbookId: String,
        currentRemoteHref: String?,
        currentEtag: String?,
        newOp: NewContactOp,
        nowMs: Long,
        unconfirmedCreateLanded: Boolean,
    ): ContactOutboxRecord? = when (newOp) {
        is NewContactOp.Create -> when (existing?.opKind) {
            null -> buildRecord(contactId, ResourceOpKind.CREATE, newOp.addressbookId, newOp.href, null, null, null, nowMs)
            ResourceOpKind.CREATE -> existing.copy(
                targetAddressbookId = newOp.addressbookId,
                targetHref = newOp.href,
                attemptCount = 0,
                lastError = null,
                nextAttemptAtMs = nowMs,
            )
            ResourceOpKind.UPDATE, ResourceOpKind.MOVE, ResourceOpKind.DELETE ->
                throw IllegalStateException("contact_outbox 状态不一致：联系人 $contactId 已有 ${existing.opKind}，不能再 CREATE")
        }

        is NewContactOp.Update -> when (existing?.opKind) {
            null -> {
                val href = newOp.href ?: currentRemoteHref
                if (newOp.targetAddressbookId == currentAddressbookId) {
                    buildRecord(contactId, ResourceOpKind.UPDATE, currentAddressbookId, href, null, null, null, nowMs)
                } else {
                    buildRecord(
                        contactId = contactId,
                        opKind = ResourceOpKind.MOVE,
                        targetAddressbookId = newOp.targetAddressbookId,
                        targetHref = href,
                        oldAddressbookId = currentAddressbookId,
                        oldRemoteHref = currentRemoteHref,
                        oldEtag = currentEtag,
                        nowMs = nowMs,
                    )
                }
            }
            ResourceOpKind.CREATE -> existing.copy(
                targetAddressbookId = newOp.targetAddressbookId,
                targetHref = newOp.href ?: existing.targetHref,
                attemptCount = 0,
                lastError = null,
                nextAttemptAtMs = nowMs,
            )
            ResourceOpKind.UPDATE -> {
                if (newOp.targetAddressbookId == existing.targetAddressbookId) {
                    existing.copy(
                        targetHref = newOp.href ?: existing.targetHref,
                        attemptCount = 0,
                        lastError = null,
                        nextAttemptAtMs = nowMs,
                    )
                } else {
                    buildRecord(
                        contactId = contactId,
                        opKind = ResourceOpKind.MOVE,
                        targetAddressbookId = newOp.targetAddressbookId,
                        targetHref = newOp.href ?: existing.targetHref,
                        oldAddressbookId = existing.targetAddressbookId,
                        oldRemoteHref = currentRemoteHref ?: existing.targetHref,
                        oldEtag = currentEtag,
                        nowMs = nowMs,
                    )
                }
            }
            ResourceOpKind.MOVE -> {
                if (existing.isMoveCleanupOnly && newOp.targetAddressbookId != existing.targetAddressbookId) {
                    throw IllegalStateException(SOURCE_CLEANUP_PENDING)
                }
                val href = if (existing.isMoveCleanupOnly) null else newOp.href ?: existing.targetHref ?: currentRemoteHref
                if (newOp.targetAddressbookId == existing.oldAddressbookId) {
                    buildRecord(
                        contactId = contactId,
                        opKind = ResourceOpKind.UPDATE,
                        targetAddressbookId = newOp.targetAddressbookId,
                        targetHref = existing.oldRemoteHref ?: currentRemoteHref ?: href,
                        oldAddressbookId = null,
                        oldRemoteHref = null,
                        oldEtag = null,
                        nowMs = nowMs,
                    )
                } else {
                    existing.copy(
                        targetAddressbookId = newOp.targetAddressbookId,
                        targetHref = href,
                        attemptCount = 0,
                        lastError = null,
                        nextAttemptAtMs = nowMs,
                    )
                }
            }
            ResourceOpKind.DELETE ->
                throw IllegalStateException("contact_outbox 状态不一致：联系人 $contactId 已删除，不能再修改")
        }

        is NewContactOp.Delete -> when (existing?.opKind) {
            null -> buildRecord(
                contactId = contactId,
                opKind = ResourceOpKind.DELETE,
                targetAddressbookId = currentAddressbookId,
                targetHref = null,
                oldAddressbookId = null,
                oldRemoteHref = newOp.remoteHref ?: currentRemoteHref,
                oldEtag = newOp.etag ?: currentEtag,
                nowMs = nowMs,
            )
            ResourceOpKind.CREATE -> if (unconfirmedCreateLanded && existing.targetHref != null) {
                buildRecord(
                    contactId = contactId,
                    opKind = ResourceOpKind.DELETE,
                    targetAddressbookId = existing.targetAddressbookId,
                    targetHref = null,
                    oldAddressbookId = null,
                    oldRemoteHref = existing.targetHref,
                    oldEtag = null,
                    nowMs = nowMs,
                )
            } else {
                null
            }
            ResourceOpKind.UPDATE -> buildRecord(
                contactId = contactId,
                opKind = ResourceOpKind.DELETE,
                targetAddressbookId = existing.targetAddressbookId,
                targetHref = null,
                oldAddressbookId = null,
                oldRemoteHref = newOp.remoteHref ?: currentRemoteHref ?: existing.targetHref,
                oldEtag = newOp.etag ?: currentEtag,
                nowMs = nowMs,
            )
            ResourceOpKind.MOVE -> buildRecord(
                contactId = contactId,
                opKind = ResourceOpKind.DELETE,
                targetAddressbookId = existing.oldAddressbookId ?: currentAddressbookId,
                targetHref = null,
                oldAddressbookId = existing.oldAddressbookId,
                oldRemoteHref = existing.oldRemoteHref ?: newOp.remoteHref ?: currentRemoteHref,
                oldEtag = existing.oldEtag ?: newOp.etag ?: currentEtag,
                nowMs = nowMs,
            ).copy(
                sourceDeleted = existing.sourceDeleted,
                sourceDeleteEtag = existing.sourceDeleteEtag,
            )
            ResourceOpKind.DELETE -> existing
        }
    }

    private fun buildRecord(
        contactId: String,
        opKind: ResourceOpKind,
        targetAddressbookId: String,
        targetHref: String?,
        oldAddressbookId: String?,
        oldRemoteHref: String?,
        oldEtag: String?,
        nowMs: Long,
    ): ContactOutboxRecord = ContactOutboxRecord(
        id = 0L,
        contactId = contactId,
        generation = 0L,
        opKind = opKind,
        targetAddressbookId = targetAddressbookId,
        targetHref = targetHref,
        oldAddressbookId = oldAddressbookId,
        oldRemoteHref = oldRemoteHref,
        oldEtag = oldEtag,
        confirmedTargetHref = null,
        confirmedTargetVcard = null,
        confirmedTargetEtag = null,
        sourceDeleted = false,
        sourceDeleteEtag = null,
        attemptCount = 0,
        lastError = null,
        nextAttemptAtMs = nowMs,
        createdAtMs = nowMs,
    )

    companion object {
        internal const val SOURCE_CLEANUP_PENDING = "原通讯录旧资源尚未清理完成，请先同步后再更换通讯录"
    }
}

private data class ContactMeta(
    val addressbookId: String,
    val remoteHref: String?,
    val etag: String?,
)

private const val CONTACT_OUTBOX_COLUMNS =
    "id, contact_id, generation, op_kind, target_addressbook_id, target_href, " +
        "old_addressbook_id, old_remote_href, old_etag, " +
        "confirmed_target_href, confirmed_target_vcard, confirmed_target_etag, " +
        "source_deleted, source_delete_etag, attempt_count, last_error, next_attempt_at_ms, created_at_ms"

private const val SELECT_CONTACT_OUTBOX = "SELECT $CONTACT_OUTBOX_COLUMNS FROM contact_outbox"

private fun SqlTx.requireContactMeta(contactId: String): ContactMeta =
    query(
        "SELECT addressbook_id, remote_href, etag FROM contacts WHERE id = ? LIMIT 1",
        contactId,
    ) { ContactMeta(it.string(0), it.stringOrNull(1), it.stringOrNull(2)) }.firstOrNull()
        ?: throw NoSuchElementException("联系人不存在：$contactId")

private fun SqlTx.hasUnrejectedPutAttempt(contactId: String): Boolean =
    query(
        "SELECT 1 FROM contact_put_attempts WHERE contact_id = ? AND result != ? LIMIT 1",
        contactId, ResourcePutResult.REJECTED.name,
    ) { it.long(0) }.isNotEmpty()

internal fun SqlTx.selectContactOutbox(contactId: String): ContactOutboxRecord? =
    query("$SELECT_CONTACT_OUTBOX WHERE contact_id = ? LIMIT 1", contactId) { it.toContactOutboxRecord() }.firstOrNull()

internal fun SqlTx.writeContactOutbox(entry: ContactOutboxRecord): ContactOutboxRecord {
    val stored = selectContactOutbox(entry.contactId)
    val history = query(
        "SELECT IFNULL(MAX(generation), 0) FROM contact_put_attempts WHERE contact_id = ?",
        entry.contactId,
    ) { it.long(0) }.first()
    val generation = when {
        stored == null -> maxOf(history + 1L, 1L)
        entry.generation > stored.generation -> maxOf(entry.generation, history + 1L)
        stored.generation == 0L -> maxOf(history, 1L)
        else -> stored.generation
    }
    val resolved = entry.copy(generation = generation)
    exec(
        """INSERT INTO contact_outbox
           (contact_id, generation, op_kind, target_addressbook_id, target_href,
            old_addressbook_id, old_remote_href, old_etag,
            confirmed_target_href, confirmed_target_vcard, confirmed_target_etag,
            source_deleted, source_delete_etag, attempt_count, last_error, next_attempt_at_ms, created_at_ms)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(contact_id) DO UPDATE SET
               generation = excluded.generation,
               op_kind = excluded.op_kind,
               target_addressbook_id = excluded.target_addressbook_id,
               target_href = excluded.target_href,
               old_addressbook_id = excluded.old_addressbook_id,
               old_remote_href = excluded.old_remote_href,
               old_etag = excluded.old_etag,
               confirmed_target_href = excluded.confirmed_target_href,
               confirmed_target_vcard = excluded.confirmed_target_vcard,
               confirmed_target_etag = excluded.confirmed_target_etag,
               source_deleted = excluded.source_deleted,
               source_delete_etag = excluded.source_delete_etag,
               attempt_count = excluded.attempt_count,
               last_error = excluded.last_error,
               next_attempt_at_ms = excluded.next_attempt_at_ms""",
        resolved.contactId,
        resolved.generation,
        resolved.opKind.storageKey,
        resolved.targetAddressbookId,
        resolved.targetHref,
        resolved.oldAddressbookId,
        resolved.oldRemoteHref,
        resolved.oldEtag,
        resolved.confirmedTargetHref,
        resolved.confirmedTargetVcard,
        resolved.confirmedTargetEtag,
        if (resolved.sourceDeleted) 1 else 0,
        resolved.sourceDeleteEtag,
        resolved.attemptCount,
        resolved.lastError,
        resolved.nextAttemptAtMs,
        resolved.createdAtMs,
    )
    return selectContactOutbox(resolved.contactId) ?: resolved
}

private fun SqlRow.toContactOutboxRecord(): ContactOutboxRecord = ContactOutboxRecord(
    id = long(0),
    contactId = string(1),
    generation = long(2),
    opKind = ResourceOpKind.fromStorageKey(string(3)),
    targetAddressbookId = string(4),
    targetHref = stringOrNull(5),
    oldAddressbookId = stringOrNull(6),
    oldRemoteHref = stringOrNull(7),
    oldEtag = stringOrNull(8),
    confirmedTargetHref = stringOrNull(9),
    confirmedTargetVcard = stringOrNull(10),
    confirmedTargetEtag = stringOrNull(11),
    sourceDeleted = bool(12),
    sourceDeleteEtag = stringOrNull(13),
    attemptCount = long(14).toInt(),
    lastError = stringOrNull(15),
    nextAttemptAtMs = longOrNull(16),
    createdAtMs = long(17),
)
