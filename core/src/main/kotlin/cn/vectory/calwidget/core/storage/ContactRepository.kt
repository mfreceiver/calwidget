package cn.vectory.calwidget.core.storage

import java.util.UUID

/** `contacts` 表索引展示字段快照。 */
data class ContactFields(
    val displayName: String = "",
    val structuredName: String? = null,
    val phonesJson: String? = null,
    val emailsJson: String? = null,
    val org: String? = null,
    val title: String? = null,
    val bday: String? = null,
    val note: String? = null,
)

/** `contacts` 行记录（完整映射全部列）。 */
data class ContactRecord(
    val id: String,
    val addressbookId: String,
    val uid: String?,
    val remoteHref: String?,
    val etag: String?,
    val version: Int,
    val vcardData: String,
    val vcardVersion: String,
    val quarantineReason: String?,
    val displayName: String,
    val structuredName: String?,
    val phonesJson: String?,
    val emailsJson: String?,
    val org: String?,
    val title: String?,
    val bday: String?,
    val note: String?,
    val syncStatus: ResourceSyncStatus,
    val conflictRemoteVcard: String?,
    val conflictRemoteEtag: String?,
    val conflictRemoteHref: String?,
    val conflictRemoteDeleted: Boolean,
    val systemConflictSnapshotJson: String?,
    val systemConflictVersion: Int?,
    val lastError: String?,
    val deletedAtMs: Long?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isQuarantined: Boolean get() = !quarantineReason.isNullOrBlank()
    val isDeleted: Boolean get() = deletedAtMs != null || syncStatus == ResourceSyncStatus.DELETED_LOCAL
}

/** 远端拉取联系人落库结果分类。 */
sealed interface ContactUpsertResult {
    val contact: ContactRecord

    data class Inserted(override val contact: ContactRecord) : ContactUpsertResult
    data class UpdatedClean(override val contact: ContactRecord) : ContactUpsertResult
    data class Unchanged(override val contact: ContactRecord) : ContactUpsertResult
    data class SkippedDirty(override val contact: ContactRecord) : ContactUpsertResult
    data class MarkedConflict(override val contact: ContactRecord) : ContactUpsertResult
}

/** 冲突「另存副本」消解结果。 */
data class ContactCopyResult(
    val resolvedOriginal: ContactRecord,
    val copy: ContactRecord,
)

/**
 * `contacts` 表仓储：零外部解析器耦合（直接接受 `vcardData` / `contentFp` 基础类型）。
 *
 * - 远端更新绝不静默覆盖脏行，分叉时标记 `CONFLICT` 并保留独立远端快照；
 * - 异常资源（无 UID、vCard 4.0、解析失败）通过 [quarantineFromRemote] 只读隔离，绝不覆盖；
 * - 系统端三方分叉快照 `system_conflict_snapshot_json` 与远端冲突快照 `conflict_remote_vcard` 严格独立。
 */
enum class ContactWriteSource { APP, SYSTEM, CONFLICT }

class ContactRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    private val safety: ResourceSafetyStore = ResourceSafetyStore(db, ResourceTableSet.CONTACT, clock),
    private val outbox: ContactOutboxRepository = ContactOutboxRepository(db, clock),
) {

    fun get(id: String): ContactRecord? = db.transaction { tx -> tx.selectContactById(id) }

    fun getByHref(addressbookId: String, href: String): ContactRecord? = db.transaction { tx ->
        tx.selectContactByHref(addressbookId, href)
    }

    /** 待人工消解的冲突联系人（服务器分叉 `CONFLICT` / `ERROR` 或系统分叉），不含已删除行，按显示名排序。 */
    fun listConflicted(): List<ContactRecord> = db.transaction { tx ->
        tx.query(
            "$SELECT_CONTACT WHERE deleted_at_ms IS NULL AND (sync_status IN (?, ?) OR system_conflict_snapshot_json IS NOT NULL) " +
                "ORDER BY display_name COLLATE NOCASE, id",
            ResourceSyncStatus.CONFLICT.storageKey,
            ResourceSyncStatus.ERROR.storageKey,
        ) { it.toContactRecord() }
    }

    fun listByAddressBook(addressbookId: String, includeDeleted: Boolean = false): List<ContactRecord> =
        db.transaction { tx ->
            if (includeDeleted) {
                tx.query(
                    "$SELECT_CONTACT WHERE addressbook_id = ? ORDER BY display_name COLLATE NOCASE, id",
                    addressbookId,
                ) { it.toContactRecord() }
            } else {
                tx.query(
                    "$SELECT_CONTACT WHERE addressbook_id = ? AND deleted_at_ms IS NULL AND sync_status != ? " +
                        "ORDER BY display_name COLLATE NOCASE, id",
                    addressbookId, ResourceSyncStatus.DELETED_LOCAL.storageKey,
                ) { it.toContactRecord() }
            }
        }

    fun search(addressbookId: String, query: String): List<ContactRecord> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return listByAddressBook(addressbookId, includeDeleted = false)
        val escaped = trimmed
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        val pattern = "%$escaped%"
        return db.transaction { tx ->
            tx.query(
                """$SELECT_CONTACT
                   WHERE addressbook_id = ?
                     AND deleted_at_ms IS NULL
                     AND sync_status != ?
                     AND (display_name LIKE ? ESCAPE '\' COLLATE NOCASE
                          OR structured_name LIKE ? ESCAPE '\' COLLATE NOCASE
                          OR phones_json LIKE ? ESCAPE '\' COLLATE NOCASE
                          OR emails_json LIKE ? ESCAPE '\' COLLATE NOCASE
                          OR org LIKE ? ESCAPE '\' COLLATE NOCASE
                          OR title LIKE ? ESCAPE '\' COLLATE NOCASE
                          OR note LIKE ? ESCAPE '\' COLLATE NOCASE)
                   ORDER BY display_name COLLATE NOCASE, id""",
                addressbookId,
                ResourceSyncStatus.DELETED_LOCAL.storageKey,
                pattern, pattern, pattern, pattern, pattern, pattern, pattern,
            ) { it.toContactRecord() }
        }
    }

    fun insertLocal(
        addressbookId: String,
        uid: String,
        targetHref: String,
        vcardData: String,
        fields: ContactFields = ContactFields(),
        vcardVersion: String = "3.0",
        id: String = ids(),
        source: ContactWriteSource = ContactWriteSource.APP,
    ): ContactRecord {
        require(source != ContactWriteSource.CONFLICT) { "冲突来源不能新建联系人" }
        require(uid.isNotBlank()) { "本地新建联系人 UID 不能为空" }
        require(targetHref.isNotBlank()) { "本地新建联系人 targetHref 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            tx.requireUserAddressBookWritable(addressbookId, source)
            val record = ContactRecord(
                id = id,
                addressbookId = addressbookId,
                uid = uid,
                remoteHref = null,
                etag = null,
                version = 1,
                vcardData = vcardData,
                vcardVersion = vcardVersion,
                quarantineReason = null,
                displayName = fields.displayName,
                structuredName = fields.structuredName,
                phonesJson = fields.phonesJson,
                emailsJson = fields.emailsJson,
                org = fields.org,
                title = fields.title,
                bday = fields.bday,
                note = fields.note,
                syncStatus = ResourceSyncStatus.NEW_LOCAL,
                conflictRemoteVcard = null,
                conflictRemoteEtag = null,
                conflictRemoteHref = null,
                conflictRemoteDeleted = false,
                systemConflictSnapshotJson = null,
                systemConflictVersion = null,
                lastError = null,
                deletedAtMs = null,
                createdAtMs = now,
                updatedAtMs = now,
            )
            tx.insertContact(record)
            outbox.enqueueInTx(
                tx = tx,
                contactId = record.id,
                currentAddressbookId = addressbookId,
                currentRemoteHref = null,
                currentEtag = null,
                newOp = NewContactOp.Create(addressbookId, targetHref),
                nowMs = now,
            )
            tx.selectContactById(record.id) ?: record
        }
    }

    fun updateLocal(
        id: String,
        vcardData: String,
        fields: ContactFields,
        targetAddressbookId: String? = null,
        targetHref: String? = null,
        vcardVersion: String = "3.0",
        expectedVersion: Int? = null,
        source: ContactWriteSource = ContactWriteSource.APP,
    ): ContactRecord {
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactById(id) ?: throw NoSuchElementException("联系人不存在：$id")
            if (expectedVersion != null && existing.version != expectedVersion) {
                throw IllegalStateException("联系人已在同步或其他页面更新，请返回刷新后再编辑")
            }
            check(!existing.isQuarantined) { "隔离联系人只读，禁止修改：${existing.quarantineReason}" }
            check(!existing.isDeleted) { "已删除联系人禁止修改：$id" }
            val nextAddressbookId = targetAddressbookId ?: existing.addressbookId
            tx.requireUserAddressBookWritable(existing.addressbookId, source)
            if (nextAddressbookId != existing.addressbookId) tx.requireUserAddressBookWritable(nextAddressbookId, source)
            if (existing.syncStatus == ResourceSyncStatus.CLEAN && !existing.remoteHref.isNullOrBlank()) {
                safety.recordRecreateBaselineInTx(
                    tx = tx,
                    entityId = existing.id,
                    href = existing.remoteHref,
                    body = existing.vcardData,
                    kind = BaselineKind.CONFIRMED,
                )
            }
            val mergedOutbox = checkNotNull(
                outbox.enqueueInTx(
                    tx = tx,
                    contactId = existing.id,
                    currentAddressbookId = existing.addressbookId,
                    currentRemoteHref = existing.remoteHref,
                    currentEtag = existing.etag,
                    newOp = NewContactOp.Update(nextAddressbookId, targetHref),
                    nowMs = now,
                ),
            )
            val nextStatus = when (existing.syncStatus) {
                ResourceSyncStatus.NEW_LOCAL -> ResourceSyncStatus.NEW_LOCAL
                else -> ResourceSyncStatus.MODIFIED_LOCAL
            }
            val nextRemoteHref = when {
                mergedOutbox.opKind == ResourceOpKind.UPDATE &&
                    mergedOutbox.targetAddressbookId == nextAddressbookId &&
                    existing.addressbookId != nextAddressbookId -> mergedOutbox.targetHref ?: existing.remoteHref
                else -> existing.remoteHref
            }
            val nextVersion = existing.version + 1
            tx.exec(
                """UPDATE contacts
                   SET addressbook_id = ?, remote_href = ?, version = ?, vcard_data = ?, vcard_version = ?,
                       display_name = ?, structured_name = ?, phones_json = ?, emails_json = ?,
                       org = ?, title = ?, bday = ?, note = ?, sync_status = ?, updated_at_ms = ?
                   WHERE id = ?""",
                nextAddressbookId,
                nextRemoteHref,
                nextVersion,
                vcardData,
                vcardVersion,
                fields.displayName,
                fields.structuredName,
                fields.phonesJson,
                fields.emailsJson,
                fields.org,
                fields.title,
                fields.bday,
                fields.note,
                nextStatus.storageKey,
                now,
                id,
            )
            tx.selectContactById(id) ?: throw IllegalStateException("更新后读取联系人失败：$id")
        }
    }

    /**
     * 本地标记删除（递增 `version`）。
     * 若与尚未上云的 `CREATE` 抵消且无未拒 PUT 尝试，则物理删除 outbox 与联系人行并返回 `null`。
     */
    fun markDeletedLocal(id: String, source: ContactWriteSource = ContactWriteSource.APP): ContactRecord? {
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactById(id) ?: return@transaction null
            tx.requireUserAddressBookWritable(existing.addressbookId, source)
            val merged = outbox.enqueueInTx(
                tx = tx,
                contactId = existing.id,
                currentAddressbookId = existing.addressbookId,
                currentRemoteHref = existing.remoteHref,
                currentEtag = existing.etag,
                newOp = NewContactOp.Delete(existing.remoteHref, existing.etag),
                nowMs = now,
            ) ?: return@transaction null
            tx.exec(
                """UPDATE contacts
                   SET version = version + 1, sync_status = ?, deleted_at_ms = ?, updated_at_ms = ?
                   WHERE id = ?""",
                ResourceSyncStatus.DELETED_LOCAL.storageKey,
                now,
                now,
                id,
            )
            tx.selectContactById(id)?.also {
                check(merged.opKind == ResourceOpKind.DELETE)
            }
        }
    }

    /** 远端拉取联系人落库：区分新增、干净更新、未变更、跳过脏行、标记冲突，并登记 `contact_tag_pairs` 指纹。 */
    fun upsertFromRemote(
        addressbookId: String,
        uid: String,
        remoteHref: String,
        etag: String?,
        vcardData: String,
        contentFp: String,
        fields: ContactFields = ContactFields(),
        vcardVersion: String = "3.0",
        source: TagPairSource = TagPairSource.PULL,
        markConflictWhenDirty: Boolean = true,
    ): ContactUpsertResult {
        require(uid.isNotBlank()) { "正常远端联系人 UID 不能为空；无 UID 资源请使用 quarantineFromRemote" }
        require(remoteHref.isNotBlank()) { "remoteHref 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactByHref(addressbookId, remoteHref)
            if (existing == null) {
                val created = ContactRecord(
                    id = ids(),
                    addressbookId = addressbookId,
                    uid = uid,
                    remoteHref = remoteHref,
                    etag = etag,
                    version = 1,
                    vcardData = vcardData,
                    vcardVersion = vcardVersion,
                    quarantineReason = null,
                    displayName = fields.displayName,
                    structuredName = fields.structuredName,
                    phonesJson = fields.phonesJson,
                    emailsJson = fields.emailsJson,
                    org = fields.org,
                    title = fields.title,
                    bday = fields.bday,
                    note = fields.note,
                    syncStatus = ResourceSyncStatus.CLEAN,
                    conflictRemoteVcard = null,
                    conflictRemoteEtag = null,
                    conflictRemoteHref = null,
                    conflictRemoteDeleted = false,
                    systemConflictSnapshotJson = null,
                    systemConflictVersion = null,
                    lastError = null,
                    deletedAtMs = null,
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                tx.insertContact(created)
                if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                    safety.recordTagPairInTx(tx, created.id, remoteHref, etag, contentFp, source, 0L)
                }
                return@transaction ContactUpsertResult.Inserted(created)
            }

            if (existing.syncStatus == ResourceSyncStatus.CLEAN) {
                if (existing.etag == etag && existing.vcardData == vcardData && existing.quarantineReason == null) {
                    if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                        safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, source, 0L)
                    }
                    return@transaction ContactUpsertResult.Unchanged(existing)
                }
                if (etag != existing.etag) {
                    safety.reclaimOtherTagPairsInTx(tx, existing.id, remoteHref, etag)
                }
                tx.exec(
                    """UPDATE contacts
                       SET uid = ?, etag = ?, version = version + 1, vcard_data = ?, vcard_version = ?, quarantine_reason = NULL,
                           display_name = ?, structured_name = ?, phones_json = ?, emails_json = ?,
                           org = ?, title = ?, bday = ?, note = ?,
                           sync_status = ?, conflict_remote_vcard = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0,
                           last_error = NULL, deleted_at_ms = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    uid,
                    etag,
                    vcardData,
                    vcardVersion,
                    fields.displayName,
                    fields.structuredName,
                    fields.phonesJson,
                    fields.emailsJson,
                    fields.org,
                    fields.title,
                    fields.bday,
                    fields.note,
                    ResourceSyncStatus.CLEAN.storageKey,
                    now,
                    existing.id,
                )
                if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                    safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, source, 0L)
                }
                safety.clearRecreateBaselinesInTx(tx, existing.id)
                val updated = tx.selectContactById(existing.id) ?: existing
                return@transaction ContactUpsertResult.UpdatedClean(updated)
            }

            // 脏行绝不静默覆盖；若远端无实质变化或调用方禁止标记冲突，则直接跳过。
            val unchangedRemote = existing.etag != null && etag != null && existing.etag == etag && existing.vcardData == vcardData
            val sameConflictSnapshot = existing.syncStatus == ResourceSyncStatus.CONFLICT &&
                !existing.conflictRemoteDeleted &&
                existing.conflictRemoteHref == remoteHref &&
                existing.conflictRemoteEtag == etag &&
                existing.conflictRemoteVcard == vcardData
            if (!markConflictWhenDirty || unchangedRemote || sameConflictSnapshot) {
                return@transaction ContactUpsertResult.SkippedDirty(existing)
            }

            tx.exec(
                """UPDATE contacts
                   SET sync_status = ?, conflict_remote_vcard = ?, conflict_remote_etag = ?,
                       conflict_remote_href = ?, conflict_remote_deleted = 0, updated_at_ms = ?
                   WHERE id = ?""",
                ResourceSyncStatus.CONFLICT.storageKey,
                vcardData,
                etag,
                remoteHref,
                now,
                existing.id,
            )
            if (!etag.isNullOrBlank() && contentFp.isNotBlank()) {
                safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, source, 0L)
            }
            val conflicted = tx.selectContactById(existing.id) ?: existing
            ContactUpsertResult.MarkedConflict(conflicted)
        }
    }

    /** 远端已删除该路径资源：干净行直接移除，脏行标记 `CONFLICT(remoteDeleted = true)`（保留 `system_conflict_*`）。 */
    fun markDeletedRemote(
        addressbookId: String,
        remoteHref: String,
        markConflictWhenDirty: Boolean = true,
    ): ContactRecord? {
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactByHref(addressbookId, remoteHref) ?: return@transaction null
            when (existing.syncStatus) {
                ResourceSyncStatus.CLEAN -> {
                    tx.exec("DELETE FROM contacts WHERE id = ?", existing.id)
                    null
                }
                ResourceSyncStatus.DELETED_LOCAL -> {
                    tx.exec("DELETE FROM contact_outbox WHERE contact_id = ?", existing.id)
                    tx.exec("DELETE FROM contacts WHERE id = ?", existing.id)
                    null
                }
                ResourceSyncStatus.NEW_LOCAL -> existing
                ResourceSyncStatus.MODIFIED_LOCAL,
                ResourceSyncStatus.CONFLICT,
                ResourceSyncStatus.ERROR,
                -> {
                    if (!markConflictWhenDirty) return@transaction existing
                    tx.exec(
                        """UPDATE contacts
                           SET sync_status = ?, conflict_remote_vcard = NULL, conflict_remote_etag = NULL,
                               conflict_remote_href = ?, conflict_remote_deleted = 1, updated_at_ms = ?
                           WHERE id = ?""",
                        ResourceSyncStatus.CONFLICT.storageKey,
                        remoteHref,
                        now,
                        existing.id,
                    )
                    tx.selectContactById(existing.id)
                }
            }
        }
    }

    /**
     * 只读隔离异常远端资源（无 `UID` / vCard 4.0 / 解析失败）。
     * 若该路径已存在脏本地行，绝不覆盖本地修改。
     */
    fun quarantineFromRemote(
        addressbookId: String,
        remoteHref: String,
        etag: String?,
        vcardData: String,
        reason: String,
        uid: String? = null,
        vcardVersion: String = "unknown",
        displayName: String = "",
        contentFp: String? = null,
    ): ContactRecord {
        require(remoteHref.isNotBlank()) { "remoteHref 不能为空" }
        require(reason.isNotBlank()) { "quarantineReason 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactByHref(addressbookId, remoteHref)
            if (existing != null && existing.syncStatus != ResourceSyncStatus.CLEAN && !existing.isQuarantined) {
                return@transaction existing
            }
            if (existing == null) {
                val created = ContactRecord(
                    id = ids(),
                    addressbookId = addressbookId,
                    uid = uid,
                    remoteHref = remoteHref,
                    etag = etag,
                    version = 1,
                    vcardData = vcardData,
                    vcardVersion = vcardVersion,
                    quarantineReason = reason,
                    displayName = displayName,
                    structuredName = null,
                    phonesJson = null,
                    emailsJson = null,
                    org = null,
                    title = null,
                    bday = null,
                    note = null,
                    syncStatus = ResourceSyncStatus.CLEAN,
                    conflictRemoteVcard = null,
                    conflictRemoteEtag = null,
                    conflictRemoteHref = null,
                    conflictRemoteDeleted = false,
                    systemConflictSnapshotJson = null,
                    systemConflictVersion = null,
                    lastError = null,
                    deletedAtMs = null,
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                tx.insertContact(created)
                if (!etag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                    safety.recordTagPairInTx(tx, created.id, remoteHref, etag, contentFp, TagPairSource.PULL, 0L)
                }
                created
            } else {
                tx.exec(
                    """UPDATE contacts
                       SET uid = ?, etag = ?, vcard_data = ?, vcard_version = ?, quarantine_reason = ?,
                           display_name = ?, sync_status = ?, last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    uid,
                    etag,
                    vcardData,
                    vcardVersion,
                    reason,
                    displayName,
                    ResourceSyncStatus.CLEAN.storageKey,
                    now,
                    existing.id,
                )
                if (!etag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                    safety.recordTagPairInTx(tx, existing.id, remoteHref, etag, contentFp, TagPairSource.PULL, 0L)
                }
                tx.selectContactById(existing.id) ?: existing
            }
        }
    }

    /** 冲突消解：保留本地版本（远端已删则转 `NEW_LOCAL` 重建，否则按远端最新 ETag 重推）。 */
    fun resolveConflictKeepLocal(
        id: String,
        newTargetHrefForRecreate: String? = null,
        approvedRemoteContentFp: String? = null,
        source: ContactWriteSource = ContactWriteSource.CONFLICT,
    ): ContactRecord {
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactById(id) ?: throw NoSuchElementException("联系人不存在：$id")
            check(existing.syncStatus == ResourceSyncStatus.CONFLICT || existing.syncStatus == ResourceSyncStatus.ERROR) {
                "联系人当前不是冲突/错误状态：${existing.syncStatus}"
            }
            tx.requireUserAddressBookWritable(existing.addressbookId, source)
            if (existing.conflictRemoteDeleted) {
                val recreateHref = newTargetHrefForRecreate ?: existing.remoteHref
                    ?: throw IllegalStateException("远端已删重建时必须提供目标 href")
                tx.exec(
                    """UPDATE contacts
                       SET remote_href = NULL, etag = NULL, version = version + 1,
                           sync_status = ?, conflict_remote_vcard = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL,
                           deleted_at_ms = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    ResourceSyncStatus.NEW_LOCAL.storageKey,
                    now,
                    id,
                )
                tx.exec("DELETE FROM contact_outbox WHERE contact_id = ?", id)
                outbox.enqueueInTx(
                    tx = tx,
                    contactId = id,
                    currentAddressbookId = existing.addressbookId,
                    currentRemoteHref = null,
                    currentEtag = null,
                    newOp = NewContactOp.Create(existing.addressbookId, recreateHref),
                    nowMs = now,
                )
            } else {
                val nextEtag = existing.conflictRemoteEtag ?: existing.etag
                val nextHref = existing.conflictRemoteHref ?: existing.remoteHref
                val isTombstone = existing.deletedAtMs != null
                val nextStatus = if (isTombstone) ResourceSyncStatus.DELETED_LOCAL else ResourceSyncStatus.MODIFIED_LOCAL
                tx.exec(
                    """UPDATE contacts
                       SET remote_href = ?, etag = ?, version = version + 1,
                           sync_status = ?, conflict_remote_vcard = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0, last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    nextHref,
                    nextEtag,
                    nextStatus.storageKey,
                    now,
                    id,
                )
                val op = if (isTombstone) {
                    NewContactOp.Delete(nextHref, nextEtag)
                } else {
                    NewContactOp.Update(existing.addressbookId, nextHref)
                }
                val enqueued = outbox.enqueueInTx(
                    tx = tx,
                    contactId = id,
                    currentAddressbookId = existing.addressbookId,
                    currentRemoteHref = nextHref,
                    currentEtag = nextEtag,
                    newOp = op,
                    nowMs = now,
                )
                // 用户明确选择覆盖其在冲突中心看到的远端版本：登记「该远端强 ETag + 该远端正文的指纹」为授权配对，
                // 推送时只凭这一个强 ETag 作 If-Match；远端此后再变即 412 重新落冲突，绝不盲写。
                if (!isTombstone && nextHref != null && nextEtag != null && isStrongEtag(nextEtag) &&
                    !approvedRemoteContentFp.isNullOrBlank()
                ) {
                    safety.recordTagPairInTx(
                        tx, id, nextHref, nextEtag, approvedRemoteContentFp, TagPairSource.USER_OVERRIDE, enqueued?.generation ?: 0L,
                    )
                }
            }
            tx.selectContactById(id) ?: throw IllegalStateException("冲突消解后读取联系人失败：$id")
        }
    }

    /** 冲突消解：采用远端快照（若远端已删则物理删除本地行并返回 `null`；保留独立 `system_conflict_*`）。 */
    fun resolveConflictKeepRemote(
        id: String,
        fields: ContactFields = ContactFields(),
        contentFp: String? = null,
        source: ContactWriteSource = ContactWriteSource.CONFLICT,
    ): ContactRecord? {
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactById(id) ?: throw NoSuchElementException("联系人不存在：$id")
            tx.requireUserAddressBookWritable(existing.addressbookId, source)
            tx.applyKeepRemote(id, fields, contentFp, now)
        }
    }

    /** 冲突消解：原行恢复为远端版本，本地内容作为新联系人另存副本并入队 `CREATE`。 */
    fun resolveConflictSaveAsCopy(
        id: String,
        newUid: String,
        newTargetHref: String,
        copyVcardData: String,
        copyFields: ContactFields = ContactFields(),
        remoteFields: ContactFields = ContactFields(),
        remoteContentFp: String? = null,
        copyId: String = ids(),
        source: ContactWriteSource = ContactWriteSource.CONFLICT,
    ): ContactCopyResult {
        require(newUid.isNotBlank()) { "副本 UID 不能为空" }
        require(newTargetHref.isNotBlank()) { "副本 targetHref 不能为空" }
        val now = clock()
        return db.transaction { tx ->
            val existing = tx.selectContactById(id) ?: throw NoSuchElementException("联系人不存在：$id")
            tx.requireUserAddressBookWritable(existing.addressbookId, source)
            val resolved = tx.applyKeepRemote(id, remoteFields, remoteContentFp, now)
                ?: throw IllegalStateException("远端已删除，无法在恢复原行的同时另存副本：$id")
            val copy = ContactRecord(
                id = copyId,
                addressbookId = existing.addressbookId,
                uid = newUid,
                remoteHref = null,
                etag = null,
                version = 1,
                vcardData = copyVcardData,
                vcardVersion = existing.vcardVersion,
                quarantineReason = null,
                displayName = copyFields.displayName,
                structuredName = copyFields.structuredName,
                phonesJson = copyFields.phonesJson,
                emailsJson = copyFields.emailsJson,
                org = copyFields.org,
                title = copyFields.title,
                bday = copyFields.bday,
                note = copyFields.note,
                syncStatus = ResourceSyncStatus.NEW_LOCAL,
                conflictRemoteVcard = null,
                conflictRemoteEtag = null,
                conflictRemoteHref = null,
                conflictRemoteDeleted = false,
                systemConflictSnapshotJson = null,
                systemConflictVersion = null,
                lastError = null,
                deletedAtMs = null,
                createdAtMs = now,
                updatedAtMs = now,
            )
            tx.insertContact(copy)
            outbox.enqueueInTx(
                tx = tx,
                contactId = copy.id,
                currentAddressbookId = copy.addressbookId,
                currentRemoteHref = null,
                currentEtag = null,
                newOp = NewContactOp.Create(copy.addressbookId, newTargetHref),
                nowMs = now,
            )
            ContactCopyResult(resolved, tx.selectContactById(copy.id) ?: copy)
        }
    }

    /** 记录独立的系统端冲突快照，绝不覆盖 `conflict_remote_vcard` / `conflict_remote_etag` / `conflict_remote_href`。 */
    fun recordSystemConflict(id: String, snapshotJson: String, systemVersion: Int?): ContactRecord {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """UPDATE contacts
                   SET system_conflict_snapshot_json = ?, system_conflict_version = ?, updated_at_ms = ?
                   WHERE id = ?""",
                snapshotJson,
                systemVersion,
                now,
                id,
            )
            if (tx.changes() == 0L) throw NoSuchElementException("联系人不存在：$id")
            tx.selectContactById(id) ?: throw IllegalStateException("记录系统冲突后读取失败：$id")
        }
    }

    /** 清除独立的系统端冲突快照，不影响远端冲突字段。 */
    fun clearSystemConflict(id: String): ContactRecord? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """UPDATE contacts
                   SET system_conflict_snapshot_json = NULL, system_conflict_version = NULL, updated_at_ms = ?
                   WHERE id = ?""",
                now,
                id,
            )
            if (tx.changes() == 0L) null else tx.selectContactById(id)
        }
    }

    /**
     * 回滚一次因系统端条件 `applyBatch` 断言失败而未获确认的 `ACK_DIRTY` 本地合并：
     * 仅当 `contact_outbox.generation == expectedGeneration`、版本未发生合并后的并发本地编辑（[expectedVersion]）、
     * 且当前状态仍为可回滚的 `MODIFIED_LOCAL`/`NEW_LOCAL` 时，精确恢复合并前的 vCard、字段、etag、状态与 outbox，
     * 绝不覆盖合并前已拉取的远端变更或合并前已有的本地待推修改。
     */
    fun rollbackUnconfirmedSystemEdit(
        id: String,
        expectedGeneration: Long,
        restoredVcard: String,
        restoredFields: ContactFields,
        restoredEtag: String?,
        restoredStatus: ResourceSyncStatus = ResourceSyncStatus.CLEAN,
        restoredOutbox: ContactOutboxRecord? = null,
        expectedVersion: Int? = null,
        restoredVcardVersion: String? = null,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectContactOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration) return@transaction false
            val existing = tx.selectContactById(id) ?: return@transaction false
            if (expectedVersion != null && existing.version != expectedVersion) return@transaction false
            if (existing.syncStatus != ResourceSyncStatus.MODIFIED_LOCAL && existing.syncStatus != ResourceSyncStatus.NEW_LOCAL) {
                return@transaction false
            }
            val nextVcardVersion = restoredVcardVersion ?: existing.vcardVersion
            tx.exec(
                """UPDATE contacts
                   SET vcard_data = ?, vcard_version = ?, display_name = ?, structured_name = ?, phones_json = ?, emails_json = ?,
                       org = ?, title = ?, bday = ?, note = ?, etag = ?, sync_status = ?, updated_at_ms = ?
                   WHERE id = ?""",
                restoredVcard,
                nextVcardVersion,
                restoredFields.displayName,
                restoredFields.structuredName,
                restoredFields.phonesJson,
                restoredFields.emailsJson,
                restoredFields.org,
                restoredFields.title,
                restoredFields.bday,
                restoredFields.note,
                restoredEtag,
                restoredStatus.storageKey,
                now,
                id,
            )
            when {
                restoredStatus == ResourceSyncStatus.CLEAN && restoredOutbox == null -> {
                    tx.exec("DELETE FROM contact_outbox WHERE contact_id = ? AND generation = ?", id, expectedGeneration)
                }
                restoredOutbox != null -> {
                    tx.exec(
                        """UPDATE contact_outbox
                           SET op_kind = ?, target_addressbook_id = ?, target_href = ?,
                               old_addressbook_id = ?, old_remote_href = ?, old_etag = ?,
                               confirmed_target_href = ?, confirmed_target_vcard = ?, confirmed_target_etag = ?,
                               source_deleted = ?, source_delete_etag = ?,
                               attempt_count = ?, last_error = ?, next_attempt_at_ms = ?
                           WHERE contact_id = ? AND generation = ?""",
                        restoredOutbox.opKind.storageKey,
                        restoredOutbox.targetAddressbookId,
                        restoredOutbox.targetHref,
                        restoredOutbox.oldAddressbookId,
                        restoredOutbox.oldRemoteHref,
                        restoredOutbox.oldEtag,
                        restoredOutbox.confirmedTargetHref,
                        restoredOutbox.confirmedTargetVcard,
                        restoredOutbox.confirmedTargetEtag,
                        if (restoredOutbox.sourceDeleted) 1 else 0,
                        restoredOutbox.sourceDeleteEtag,
                        restoredOutbox.attemptCount,
                        restoredOutbox.lastError,
                        restoredOutbox.nextAttemptAtMs,
                        id,
                        expectedGeneration,
                    )
                }
            }
            true
        }
    }

    /**
     * 回滚一次因系统端条件 `applyBatch` 断言失败而未获确认的 `NEW_LOCAL` 系统新增摄入：
     * 仅当 `contact_outbox.generation == expectedGeneration`、`op_kind == CREATE`、尚未绑定 `remote_href`
     * 且无未拒 `PUT` 尝试时删除本地临时行与 outbox。
     */
    fun rollbackUnconfirmedSystemCreate(id: String, expectedGeneration: Long): Boolean = db.transaction { tx ->
        val currentOutbox = tx.selectContactOutbox(id) ?: return@transaction false
        if (currentOutbox.generation != expectedGeneration || currentOutbox.opKind != ResourceOpKind.CREATE) {
            return@transaction false
        }
        val existing = tx.selectContactById(id) ?: return@transaction false
        if (existing.syncStatus != ResourceSyncStatus.NEW_LOCAL || !existing.remoteHref.isNullOrBlank()) {
            return@transaction false
        }
        val hasPutAttempts = tx.query(
            "SELECT 1 FROM contact_put_attempts WHERE contact_id = ? AND result != ? LIMIT 1",
            id, ResourcePutResult.REJECTED.name,
        ) { it.long(0) }.isNotEmpty()
        if (hasPutAttempts) return@transaction false
        tx.exec("DELETE FROM contact_outbox WHERE contact_id = ? AND generation = ?", id, expectedGeneration)
        tx.exec("DELETE FROM contacts WHERE id = ?", id)
        true
    }

    /** 物理删除联系人行（外键级联清理 outbox、尝试、配对、基线与系统映射）。 */
    fun deleteHard(id: String): Boolean = db.transaction { tx ->
        tx.exec("DELETE FROM contacts WHERE id = ?", id)
        tx.changes() > 0
    }

    /**
     * 推送成功后原子结算（世代 + 版本双护栏）：
     * - 若 `contact_outbox.generation` 已变化，则不覆盖并发新意图，返回 `false`；
     * - 若 `version` 未变（无并发本地编辑）：写入 `remoteHref`/`etag`、置 `CLEAN`、清冲突与错误、登记标签配对、清基线并删除 outbox；
     * - 若 `version` 已变（飞行期间发生本地编辑）：仅推进 `addressbookId`/`remoteHref`/`etag` 与标签配对，保持 `MODIFIED_LOCAL` 并确保 outbox 转为 `UPDATE`，避免丢改或重复 `CREATE`。
     */
    fun settlePushSuccess(
        id: String,
        expectedGeneration: Long,
        expectedVersion: Int,
        addressbookId: String,
        remoteHref: String,
        etag: String?,
        contentFp: String?,
        source: TagPairSource = TagPairSource.PUT,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectContactOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration) return@transaction false
            val existing = tx.selectContactById(id) ?: return@transaction false
            if (!etag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                safety.reclaimOtherTagPairsInTx(tx, id, remoteHref, etag)
                safety.recordTagPairInTx(tx, id, remoteHref, etag, contentFp, source, expectedGeneration)
            }
            if (existing.version == expectedVersion) {
                tx.exec(
                    """UPDATE contacts
                       SET addressbook_id = ?, remote_href = ?, etag = ?, sync_status = ?,
                           conflict_remote_vcard = NULL, conflict_remote_etag = NULL,
                           conflict_remote_href = NULL, conflict_remote_deleted = 0,
                           last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    addressbookId,
                    remoteHref,
                    etag,
                    ResourceSyncStatus.CLEAN.storageKey,
                    now,
                    id,
                )
                safety.clearRecreateBaselinesInTx(tx, id)
                tx.exec("DELETE FROM contact_outbox WHERE contact_id = ? AND generation = ?", id, expectedGeneration)
            } else {
                tx.exec(
                    """UPDATE contacts
                       SET addressbook_id = ?, remote_href = ?, etag = ?,
                           sync_status = CASE WHEN sync_status = ? THEN ? ELSE sync_status END,
                           last_error = NULL, updated_at_ms = ?
                       WHERE id = ?""",
                    addressbookId,
                    remoteHref,
                    etag,
                    ResourceSyncStatus.NEW_LOCAL.storageKey,
                    ResourceSyncStatus.MODIFIED_LOCAL.storageKey,
                    now,
                    id,
                )
                if (currentOutbox.opKind == ResourceOpKind.CREATE || currentOutbox.opKind == ResourceOpKind.MOVE) {
                    tx.exec(
                        """UPDATE contact_outbox
                           SET op_kind = ?, target_addressbook_id = ?, target_href = ?,
                               old_addressbook_id = NULL, old_remote_href = NULL, old_etag = NULL,
                               confirmed_target_href = NULL, confirmed_target_vcard = NULL, confirmed_target_etag = NULL,
                               source_deleted = 0, source_delete_etag = NULL,
                               attempt_count = 0, last_error = NULL, next_attempt_at_ms = ?
                           WHERE contact_id = ? AND generation = ?""",
                        ResourceOpKind.UPDATE.storageKey,
                        addressbookId,
                        remoteHref,
                        now,
                        id,
                        expectedGeneration,
                    )
                }
            }
            true
        }
    }

    /** 推送遇远端冲突（412 / 远端已删 / 语义分叉）：受 outbox generation 护栏保护。 */
    fun settlePushConflict(
        id: String,
        expectedGeneration: Long,
        remoteHref: String?,
        remoteEtag: String?,
        remoteVcard: String?,
        remoteDeleted: Boolean,
        contentFp: String?,
        error: String,
        source: TagPairSource = TagPairSource.GET,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectContactOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration) return@transaction false
            tx.exec(
                """UPDATE contacts
                   SET sync_status = ?, conflict_remote_vcard = ?, conflict_remote_etag = ?,
                       conflict_remote_href = ?, conflict_remote_deleted = ?, last_error = ?, updated_at_ms = ?
                   WHERE id = ?""",
                ResourceSyncStatus.CONFLICT.storageKey,
                if (remoteDeleted) null else remoteVcard,
                if (remoteDeleted) null else remoteEtag,
                remoteHref,
                if (remoteDeleted) 1 else 0,
                error,
                now,
                id,
            )
            if (!remoteDeleted && !remoteHref.isNullOrBlank() && !remoteEtag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
                safety.recordTagPairInTx(tx, id, remoteHref, remoteEtag, contentFp, source, expectedGeneration)
            }
            tx.changes() > 0
        }
    }

    /** 推送遇不可重试 4xx 错误：受 outbox generation 护栏保护。 */
    fun settlePushError(id: String, expectedGeneration: Long, error: String): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val currentOutbox = tx.selectContactOutbox(id) ?: return@transaction false
            if (currentOutbox.generation != expectedGeneration) return@transaction false
            tx.exec(
                "UPDATE contacts SET sync_status = ?, last_error = ?, updated_at_ms = ? WHERE id = ?",
                ResourceSyncStatus.ERROR.storageKey,
                error,
                now,
                id,
            )
            tx.changes() > 0
        }
    }

    /** `DELETE` 推送确认（或远端已不存在）后原子删除墓碑与 outbox（世代护栏保护）。 */
    fun settlePushDeleteSuccess(id: String, expectedGeneration: Long): Boolean = db.transaction { tx ->
        val currentOutbox = tx.selectContactOutbox(id) ?: return@transaction false
        if (currentOutbox.generation != expectedGeneration || currentOutbox.opKind != ResourceOpKind.DELETE) {
            return@transaction false
        }
        tx.exec("DELETE FROM contact_outbox WHERE contact_id = ? AND generation = ?", id, expectedGeneration)
        tx.exec("DELETE FROM contacts WHERE id = ?", id)
        true
    }

    /** 仅更新 `etag` 与标签配对（如 GET 复核补强弱标签或旧配对缺失）。 */
    fun refreshVerifiedEtag(
        id: String,
        remoteHref: String,
        etag: String,
        contentFp: String,
        source: TagPairSource = TagPairSource.GET,
        generation: Long = 0L,
    ) {
        val now = clock()
        db.transaction { tx ->
            tx.exec(
                "UPDATE contacts SET etag = ?, updated_at_ms = ? WHERE id = ? AND remote_href = ?",
                etag,
                now,
                id,
                remoteHref,
            )
            if (contentFp.isNotBlank()) {
                safety.reclaimOtherTagPairsInTx(tx, id, remoteHref, etag)
                safety.recordTagPairInTx(tx, id, remoteHref, etag, contentFp, source, generation)
            }
        }
    }

    private fun SqlTx.applyKeepRemote(
        id: String,
        fields: ContactFields,
        contentFp: String?,
        now: Long,
    ): ContactRecord? {
        val existing = selectContactById(id) ?: throw NoSuchElementException("联系人不存在：$id")
        check(existing.syncStatus == ResourceSyncStatus.CONFLICT || existing.syncStatus == ResourceSyncStatus.ERROR) {
            "联系人当前不是冲突/错误状态：${existing.syncStatus}"
        }
        exec("DELETE FROM contact_outbox WHERE contact_id = ?", id)
        safety.clearPutAttemptsInTx(this, id)
        safety.clearRecreateBaselinesInTx(this, id)
        if (existing.conflictRemoteDeleted) {
            exec("DELETE FROM contacts WHERE id = ?", id)
            return null
        }
        val remoteVcard = existing.conflictRemoteVcard
            ?: throw IllegalStateException("缺少远端冲突快照，无法执行保留远端：$id")
        val nextHref = existing.conflictRemoteHref ?: existing.remoteHref
        val nextEtag = existing.conflictRemoteEtag
        exec(
            """UPDATE contacts
               SET remote_href = ?, etag = ?, version = version + 1, vcard_data = ?,
                   display_name = ?, structured_name = ?, phones_json = ?, emails_json = ?,
                   org = ?, title = ?, bday = ?, note = ?,
                   sync_status = ?, conflict_remote_vcard = NULL, conflict_remote_etag = NULL,
                   conflict_remote_href = NULL, conflict_remote_deleted = 0,
                   last_error = NULL, deleted_at_ms = NULL, updated_at_ms = ?
               WHERE id = ?""",
            nextHref,
            nextEtag,
            remoteVcard,
            fields.displayName,
            fields.structuredName,
            fields.phonesJson,
            fields.emailsJson,
            fields.org,
            fields.title,
            fields.bday,
            fields.note,
            ResourceSyncStatus.CLEAN.storageKey,
            now,
            id,
        )
        if (!nextHref.isNullOrBlank() && !nextEtag.isNullOrBlank() && !contentFp.isNullOrBlank()) {
            safety.recordTagPairInTx(this, id, nextHref, nextEtag, contentFp, TagPairSource.RESTORE, 0L)
        }
        return selectContactById(id)
    }
}

private const val CONTACT_COLUMNS =
    "id, addressbook_id, uid, remote_href, etag, version, vcard_data, vcard_version, quarantine_reason, " +
        "display_name, structured_name, phones_json, emails_json, org, title, bday, note, " +
        "sync_status, conflict_remote_vcard, conflict_remote_etag, conflict_remote_href, conflict_remote_deleted, " +
        "system_conflict_snapshot_json, system_conflict_version, last_error, deleted_at_ms, created_at_ms, updated_at_ms"

private const val SELECT_CONTACT = "SELECT $CONTACT_COLUMNS FROM contacts"

private fun SqlTx.selectContactById(id: String): ContactRecord? =
    query("$SELECT_CONTACT WHERE id = ? LIMIT 1", id) { it.toContactRecord() }.firstOrNull()

private fun SqlTx.selectContactByHref(addressbookId: String, href: String): ContactRecord? =
    query(
        "$SELECT_CONTACT WHERE addressbook_id = ? AND remote_href = ? LIMIT 1",
        addressbookId,
        href,
    ) { it.toContactRecord() }.firstOrNull()

private fun SqlTx.insertContact(c: ContactRecord) {
    exec(
        """INSERT INTO contacts
           (id, addressbook_id, uid, remote_href, etag, version, vcard_data, vcard_version, quarantine_reason,
            display_name, structured_name, phones_json, emails_json, org, title, bday, note,
            sync_status, conflict_remote_vcard, conflict_remote_etag, conflict_remote_href, conflict_remote_deleted,
            system_conflict_snapshot_json, system_conflict_version, last_error, deleted_at_ms, created_at_ms, updated_at_ms)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        c.id,
        c.addressbookId,
        c.uid,
        c.remoteHref,
        c.etag,
        c.version,
        c.vcardData,
        c.vcardVersion,
        c.quarantineReason,
        c.displayName,
        c.structuredName,
        c.phonesJson,
        c.emailsJson,
        c.org,
        c.title,
        c.bday,
        c.note,
        c.syncStatus.storageKey,
        c.conflictRemoteVcard,
        c.conflictRemoteEtag,
        c.conflictRemoteHref,
        if (c.conflictRemoteDeleted) 1 else 0,
        c.systemConflictSnapshotJson,
        c.systemConflictVersion,
        c.lastError,
        c.deletedAtMs,
        c.createdAtMs,
        c.updatedAtMs,
    )
}

private fun SqlRow.toContactRecord(): ContactRecord = ContactRecord(
    id = string(0),
    addressbookId = string(1),
    uid = stringOrNull(2),
    remoteHref = stringOrNull(3),
    etag = stringOrNull(4),
    version = long(5).toInt(),
    vcardData = string(6),
    vcardVersion = string(7),
    quarantineReason = stringOrNull(8),
    displayName = string(9),
    structuredName = stringOrNull(10),
    phonesJson = stringOrNull(11),
    emailsJson = stringOrNull(12),
    org = stringOrNull(13),
    title = stringOrNull(14),
    bday = stringOrNull(15),
    note = stringOrNull(16),
    syncStatus = ResourceSyncStatus.fromStorageKey(string(17)),
    conflictRemoteVcard = stringOrNull(18),
    conflictRemoteEtag = stringOrNull(19),
    conflictRemoteHref = stringOrNull(20),
    conflictRemoteDeleted = bool(21),
    systemConflictSnapshotJson = stringOrNull(22),
    systemConflictVersion = intOrNull(23),
    lastError = stringOrNull(24),
    deletedAtMs = longOrNull(25),
    createdAtMs = long(26),
    updatedAtMs = long(27),
)

private fun SqlTx.requireUserAddressBookWritable(id: String, source: ContactWriteSource = ContactWriteSource.APP) {
    val allowed = query(
        "SELECT 1 FROM addressbooks b JOIN accounts a ON a.id = b.account_id WHERE b.id = ? AND (b.is_visible = 1 OR ? = 1) AND b.is_local_readonly = 0 AND b.remote_readonly = 0 LIMIT 1", id, if (source != ContactWriteSource.APP) 1 else 0,
    ) { it.long(0) }.firstOrNull() != null
    check(allowed) { "通讯录当前不可写：$id" }
}
