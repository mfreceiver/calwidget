package cn.vectory.calwidget.core.storage

/**
 * `addressbooks` 表行：一个 CardDAV 通讯录集合的本地镜像 + 本地覆盖项（docs/DESIGN.md §13.3）。
 *
 * 定义在 storage 包内而非 `core.model`：`core.storage -> core.model` 依赖边已达 `scripts/arch-baseline.json` 基线上限，
 * 本文件不得引入任何 `core.model` 引用。
 */
data class AddressBookRecord(
    val id: String,
    val accountId: String,
    val remoteUrl: String,
    val displayName: String,
    val isLocalReadonly: Boolean,
    val remoteReadonly: Boolean,
    val supportsSyncToken: Boolean,
    val ctag: String?,
    val syncToken: String?,
    val initialized: Boolean,
    val sortOrder: Int,
    val updatedAtMs: Long,
    /** 本地显隐（docs/DESIGN.md §14.3）：只影响应用展示，不改变 CardDAV 同步授权、系统联系人同步或远端内容。 */
    val isVisible: Boolean = true,
    /** 本地配色覆盖（`#RRGGBB`）；null 表示沿用远端颜色或默认色。同样只影响展示。 */
    val localColor: String? = null,
) {
    /** 本地只读或远端只读任一成立即视为只读。 */
    val isReadonly: Boolean get() = isLocalReadonly || remoteReadonly

    /** 只读集合不可编辑。 */
    val isEditable: Boolean get() = !isReadonly
}

/**
 * 地址簿的本地展示覆盖项（docs/DESIGN.md §14.3）：显隐与本地配色只影响应用展示，
 * 不得改变 CardDAV 同步授权、系统联系人同步或远端内容。默认参数只在接口声明，实现类签名保持一致。
 */
interface AddressBookDisplayStore {
    fun getByRemoteUrl(remoteUrl: String): AddressBookRecord?

    /** 设置本地显隐；返回更新后的行（通讯录不存在返回 null）。 */
    fun updateVisibility(id: String, isVisible: Boolean): AddressBookRecord?

    /** 设置本地配色；传 null 恢复默认。返回更新后的行（通讯录不存在返回 null）。 */
    fun updateLocalColor(id: String, localColor: String?): AddressBookRecord?
}

/**
 * `addressbooks` 表仓储；游标语义对齐 [CalendarRepository]（CAS 提交、失效清理、完整重对账）。
 */
class AddressBookRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : AddressBookDisplayStore {

    fun list(): List<AddressBookRecord> = db.transaction { tx ->
        tx.query("$SELECT_ADDRESSBOOK ORDER BY sort_order, display_name") { it.toAddressBookRecord() }
    }

    fun get(id: String): AddressBookRecord? = db.transaction { tx -> tx.selectAddressBookById(id) }

    override fun getByRemoteUrl(remoteUrl: String): AddressBookRecord? = db.transaction { tx ->
        tx.query("$SELECT_ADDRESSBOOK WHERE remote_url = ? LIMIT 1", remoteUrl) { it.toAddressBookRecord() }.firstOrNull()
    }

    /**
     * 插入或更新整行（`id` 冲突时全部字段以入参为准）；`updated_at_ms` 取时钟而非入参。返回落库后的行。
     *
     * 例外：`is_visible` / `local_color` 是用户在本机的展示覆盖，冲突更新时**保留库里的现值**（重新发现不得重置显隐与配色），
     * 只能经 [updateVisibility] / [updateLocalColor] 修改；仅首次插入时采用入参值。
     */
    fun upsert(record: AddressBookRecord): AddressBookRecord {
        val stored = record.copy(updatedAtMs = clock())
        return db.transaction { tx ->
            tx.exec(
                """INSERT INTO addressbooks (id, account_id, remote_url, display_name, is_local_readonly, remote_readonly,
                        supports_sync_token, ctag, sync_token, initialized, sort_order, updated_at_ms, is_visible, local_color)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET
                       account_id = excluded.account_id,
                       remote_url = excluded.remote_url,
                       display_name = excluded.display_name,
                       is_local_readonly = excluded.is_local_readonly,
                       remote_readonly = excluded.remote_readonly,
                       supports_sync_token = excluded.supports_sync_token,
                       ctag = excluded.ctag,
                       sync_token = excluded.sync_token,
                       initialized = excluded.initialized,
                       sort_order = excluded.sort_order,
                       updated_at_ms = excluded.updated_at_ms""",
                stored.id, stored.accountId, stored.remoteUrl, stored.displayName, stored.isLocalReadonly, stored.remoteReadonly,
                stored.supportsSyncToken, stored.ctag, stored.syncToken, stored.initialized, stored.sortOrder, stored.updatedAtMs,
                stored.isVisible, stored.localColor,
            )
            checkNotNull(tx.selectAddressBookById(stored.id)) { "通讯录 ${stored.id} 写入后读取不到" }
        }
    }

    /** 仅更新本地只读覆盖项，其余字段不动。返回更新后的行（通讯录不存在返回 null）。 */
    fun updateLocalReadonly(id: String, isLocalReadonly: Boolean): AddressBookRecord? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec("UPDATE addressbooks SET is_local_readonly = ?, updated_at_ms = ? WHERE id = ?", isLocalReadonly, now, id)
            tx.selectAddressBookById(id)
        }
    }

    override fun updateVisibility(id: String, isVisible: Boolean): AddressBookRecord? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec("UPDATE addressbooks SET is_visible = ?, updated_at_ms = ? WHERE id = ?", isVisible, now, id)
            tx.selectAddressBookById(id)
        }
    }

    override fun updateLocalColor(id: String, localColor: String?): AddressBookRecord? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec("UPDATE addressbooks SET local_color = ?, updated_at_ms = ? WHERE id = ?", localColor, now, id)
            tx.selectAddressBookById(id)
        }
    }

    /**
     * 发现阶段仅刷新集合显示名与远端只读标记；绝不触碰 `ctag` / `sync_token` / `initialized`，
     * 避免覆盖并发还原 / 重对账刚清空的拉取游标。返回更新后的行（通讯录不存在返回 null）。
     */
    fun updateDiscoveredMeta(id: String, displayName: String, remoteReadonly: Boolean): AddressBookRecord? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                "UPDATE addressbooks SET display_name = ?, remote_readonly = ?, updated_at_ms = ? WHERE id = ?",
                displayName, remoteReadonly, now, id,
            )
            tx.selectAddressBookById(id)
        }
    }

    /**
     * 在单一事务内以 CAS 方式提交拉取游标与初始化状态。
     * - 当前行 `sync_token` / `ctag` / `initialized` 任一与拉取开始时的快照不符时，**保留并发写入状态**并返回 `false`；
     * - 全部匹配时原子写入新游标并返回 `true`。
     */
    fun commitPullCursorCas(
        id: String,
        expectedSyncToken: String?,
        expectedCtag: String?,
        expectedInitialized: Boolean,
        newSupportsSyncToken: Boolean,
        newCtag: String?,
        newSyncToken: String?,
        newInitialized: Boolean,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectAddressBookById(id) ?: return@transaction false
            if (current.syncToken != expectedSyncToken ||
                current.ctag != expectedCtag ||
                current.initialized != expectedInitialized
            ) {
                return@transaction false
            }
            tx.exec(
                """UPDATE addressbooks SET supports_sync_token = ?, ctag = ?, sync_token = ?, initialized = ?, updated_at_ms = ?
                   WHERE id = ?""",
                newSupportsSyncToken, newCtag, newSyncToken, newInitialized, now, id,
            )
            tx.changes() == 1L
        }
    }

    /** 仅当游标仍与快照一致时清空 `sync_token`（`sync-token` 失效如 403/409 后的恢复，防覆盖并发写入）；`ctag` 保留。 */
    fun clearSyncTokenIfMatches(id: String, expectedSyncToken: String?, expectedCtag: String?): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectAddressBookById(id) ?: return@transaction false
            if (current.syncToken != expectedSyncToken || current.ctag != expectedCtag) return@transaction false
            tx.exec("UPDATE addressbooks SET sync_token = NULL, updated_at_ms = ? WHERE id = ?", now, id)
            tx.changes() == 1L
        }
    }

    /** 持久化标记需要完整重对账：清空 `ctag` / `sync_token` 并置 `initialized = 0`（其余字段不动）。 */
    fun markNeedsFullReconcile(id: String) {
        val now = clock()
        db.transaction { tx ->
            tx.exec("UPDATE addressbooks SET ctag = NULL, sync_token = NULL, initialized = 0, updated_at_ms = ? WHERE id = ?", now, id)
        }
    }

    /** 删除通讯录；`ON DELETE CASCADE` 连带删除其联系人及关联表。 */
    fun delete(id: String) {
        db.transaction { tx -> tx.exec("DELETE FROM addressbooks WHERE id = ?", id) }
    }

    private companion object {
        const val SELECT_ADDRESSBOOK =
            "SELECT id, account_id, remote_url, display_name, is_local_readonly, remote_readonly, supports_sync_token, " +
                "ctag, sync_token, initialized, sort_order, updated_at_ms, is_visible, local_color FROM addressbooks"

        fun SqlTx.selectAddressBookById(id: String): AddressBookRecord? =
            query("$SELECT_ADDRESSBOOK WHERE id = ? LIMIT 1", id) { it.toAddressBookRecord() }.firstOrNull()

        fun SqlRow.toAddressBookRecord(): AddressBookRecord = AddressBookRecord(
            id = string(0),
            accountId = string(1),
            remoteUrl = string(2),
            displayName = string(3),
            isLocalReadonly = bool(4),
            remoteReadonly = bool(5),
            supportsSyncToken = bool(6),
            ctag = stringOrNull(7),
            syncToken = stringOrNull(8),
            initialized = bool(9),
            sortOrder = long(10).toInt(),
            updatedAtMs = long(11),
            isVisible = bool(12),
            localColor = stringOrNull(13),
        )
    }
}
