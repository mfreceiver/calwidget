package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Calendar
import cn.vectory.calwidget.core.model.TodoCompat

/** 清单管理（docs/DESIGN.md §14.5）与同步发现对 `calendars` 行的窄接口；由 [CalendarRepository] 实现。 */
interface CalendarListStore {
    fun getByRemoteUrl(url: String): Calendar?
    fun updateTodoCompat(id: String, compat: TodoCompat): Calendar?
    fun markRemoteMissing(id: String, missing: Boolean): Calendar?
    fun markRemoteMissing(tx: SqlTx, id: String, missing: Boolean): Boolean
    fun deleteEmptyFrozen(tx: SqlTx, id: String, expectedUrl: String): Boolean
}

/** 单账户 `accounts` 表仓储（v1 仅一行，主键固定 [Account.SINGLE_ACCOUNT_ID]）。 */
class AccountRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun get(): Account? = db.transaction { tx -> tx.query("$SELECT_ACCOUNT LIMIT 1") { it.toAccount() }.firstOrNull() }

    /** 插入或更新唯一账户行；`created_at_ms` 保持首次创建时间。返回落库后的行。 */
    fun upsert(account: Account): Account {
        require(account.id == Account.SINGLE_ACCOUNT_ID) { "v1 仅支持单账户，id 必须为 $Account.SINGLE_ACCOUNT_ID" }
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                """INSERT INTO accounts (id, server_url, username, display_name, principal_url, home_set_url, created_at_ms, updated_at_ms, account_generation)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET
                       server_url = excluded.server_url,
                       username = excluded.username,
                       display_name = excluded.display_name,
                       principal_url = excluded.principal_url,
                       home_set_url = excluded.home_set_url,
                       updated_at_ms = excluded.updated_at_ms,
                       account_generation = excluded.account_generation""",
                account.id, account.serverUrl, account.username, account.displayName, account.principalUrl, account.homeSetUrl,
                now, now, account.accountGeneration,
            )
            tx.query("$SELECT_ACCOUNT WHERE id = ? LIMIT 1", account.id) { it.toAccount() }.first()
        }
    }

    /** 原子递增单账户代次（重建/重绑账户时调用，防旧系统映射串绑），返回递增后的代次。 */
    fun incrementAccountGeneration(contactsMirrorOnly: Boolean = false): Int {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                "UPDATE accounts SET account_generation = account_generation + 1, updated_at_ms = ? WHERE id = ?",
                now, Account.SINGLE_ACCOUNT_ID,
            )
            check(tx.changes() == 1L) { "单账户记录不存在，无法递增 account_generation" }
            val generation = tx.query("SELECT account_generation FROM accounts WHERE id = ? LIMIT 1", Account.SINGLE_ACCOUNT_ID) {
                it.long(0).toInt()
            }.first()
            if (contactsMirrorOnly) {
                tx.exec("UPDATE todo_list_ops SET generation = ? WHERE account_id = ? AND generation = ? AND ((phase = 'CLEANUP' AND kind = 'DELETE') OR kind IN ('CREATE','RENAME'))", generation, Account.SINGLE_ACCOUNT_ID, generation - 1)
            }
            generation
        }
    }

    fun delete() {
        db.transaction { tx -> tx.exec("DELETE FROM accounts WHERE id = ?", Account.SINGLE_ACCOUNT_ID) }
    }
}

data class PendingListDelete(
    val accountId: String, val generation: Int, val calendarId: String,
    val remoteUrl: String, val displayName: String, val phase: String = "VERIFY",
)

/** `calendars` 表仓储。 */
class CalendarRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : CalendarListStore {

    private val todoOutbox: TodoListOutbox = TodoOutboxRepository(db, clock)
    private val todoRecurrences: TodoListRecurrences = TodoRecurrenceOpRepository(db, clock)

    fun list(): List<Calendar> = db.transaction { tx ->
        tx.query("$SELECT_CALENDAR ORDER BY sort_order, display_name") { it.toCalendar() }
    }

    fun get(id: String): Calendar? = db.transaction { tx -> tx.selectCalendarById(id) }

    /** 事务内按 ID 重读（供清单管理在置位 / 清理事务里复核本地身份）。 */
    internal fun get(tx: SqlTx, id: String): Calendar? = tx.selectCalendarById(id)

    override fun getByRemoteUrl(url: String): Calendar? = db.transaction { tx ->
        tx.query("$SELECT_CALENDAR WHERE remote_url = ? LIMIT 1", url) { it.toCalendar() }.firstOrNull()
    }

    /**
     * 插入或更新远端镜像 + 本地覆盖项（整行覆盖，`id` 冲突时全部字段以入参为准）。
     * 保护位例外：库中已冻结（`remote_missing = 1`）的行拒绝整行覆盖（原样返回，零写入）；未冻结行的 `remote_missing`
     * 一律沿用库中值（新行为 0）——置位只经 [markRemoteMissing]，清除只经 [clearRemoteMissingVerified] / [deleteEmptyFrozen]。
     */
    fun upsert(calendar: Calendar): Calendar = db.transaction { tx ->
        val now = clock()
        val current = tx.selectCalendarById(calendar.id)
        if (current?.remoteMissing == true) return@transaction current
        val stored = calendar.copy(updatedAtMs = now, remoteMissing = current?.remoteMissing ?: false)
        tx.exec(
                """INSERT INTO calendars (id, account_id, remote_url, display_name, remote_color, local_color, is_visible, is_local_readonly,
                        remote_readonly, supports_sync_token, ctag, sync_token, sort_order, updated_at_ms,
                        declared_components, events_enabled, todos_enabled, events_initialized, todos_initialized, channel_revision,
                        todo_compat, remote_missing)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET
                       account_id = excluded.account_id,
                       remote_url = excluded.remote_url,
                       display_name = excluded.display_name,
                       remote_color = excluded.remote_color,
                       local_color = excluded.local_color,
                       is_visible = excluded.is_visible,
                       is_local_readonly = excluded.is_local_readonly,
                       remote_readonly = excluded.remote_readonly,
                       supports_sync_token = excluded.supports_sync_token,
                       ctag = excluded.ctag,
                       sync_token = excluded.sync_token,
                       sort_order = excluded.sort_order,
                       updated_at_ms = excluded.updated_at_ms,
                       declared_components = excluded.declared_components,
                       events_enabled = excluded.events_enabled,
                       todos_enabled = excluded.todos_enabled,
                       events_initialized = excluded.events_initialized,
                       todos_initialized = excluded.todos_initialized,
                       channel_revision = excluded.channel_revision,
                       todo_compat = excluded.todo_compat,
                       remote_missing = excluded.remote_missing""",
                stored.id, stored.accountId, stored.remoteUrl, stored.displayName, stored.remoteColor, stored.localColor, stored.isVisible,
                stored.isLocalReadonly, stored.remoteReadonly, stored.supportsSyncToken, stored.ctag, stored.syncToken, stored.sortOrder, stored.updatedAtMs,
                stored.declaredComponents.storageKey, stored.eventsEnabled, stored.todosEnabled, stored.eventsInitialized, stored.todosInitialized,
            stored.channelRevision, stored.todoCompat.name, stored.remoteMissing,
        )
        stored
    }

    /**
     * 仅更新本地覆盖项；`localColor = null` 表示恢复远端颜色。返回更新后的行（日历不存在返回 null）。
     * 冻结行（`remote_missing = 1`）拒绝写入并返回 null：冻结行可见于管理但禁写，唯一可做的是核验 / 清理。
     */
    fun updateLocalFlags(id: String, isVisible: Boolean, isLocalReadonly: Boolean, localColor: String?): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectCalendarById(id) ?: return@transaction null
            if (current.remoteMissing) return@transaction null
            tx.exec(
                "UPDATE calendars SET is_visible = ?, is_local_readonly = ?, local_color = ?, updated_at_ms = ? WHERE id = ?",
                isVisible, isLocalReadonly, localColor, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    /**
     * 发现阶段仅刷新集合名称、远端颜色、远端只读标记、可选的宣告组件能力与兼容位；绝不触碰 `ctag` / `sync_token` 与
     * 本地覆盖项（颜色、显隐、只读、通道），避免覆盖并发还原刚清空的拉取游标。[todoCompat] 传入的是经 [Calendar.mergeDeclared]
     * 合并后的值。
     *
     * 普通发现**不会**清除远端缺失冻结位（docs/DESIGN.md §14.5：删除结果不明的清单只能经清单管理的明确结论入口解冻），
     * 解冻只走 [clearRemoteMissingVerified]。
     *
     * 冻结行（`remote_missing = 1`）的身份字段——显示名称（置位时保存的确认名称）、远端只读、声明与兼容位——以及通道与
     * 初始化状态在冻结期间一律不被改写：普通发现只刷新远端颜色这一非身份元数据，且不清位。
     */
    fun updateDiscoveredMeta(
        id: String,
        displayName: String,
        remoteColor: String?,
        remoteReadonly: Boolean,
        declaredComponents: Calendar.DeclaredComponents? = null,
        todoCompat: TodoCompat? = null,
    ): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            if (tx.selectCalendarById(id)?.remoteMissing == true) {
                tx.exec("UPDATE calendars SET remote_color = ? WHERE id = ?", remoteColor, id)
                return@transaction tx.selectCalendarById(id)
            }
            tx.exec(
                """UPDATE calendars SET display_name = ?, remote_color = ?, remote_readonly = ?, updated_at_ms = ?,
                        declared_components = COALESCE(?, declared_components),
                        todo_compat = COALESCE(?, todo_compat)
                   WHERE id = ?""",
                displayName, remoteColor, remoteReadonly, now, declaredComponents?.storageKey, todoCompat?.name, id,
            )
            tx.selectCalendarById(id)
        }
    }

    /**
     * 原子更新集合的日程/待办通道启用开关。
     * - 只要任一通道开关发生变更，即递增单调 `channel_revision`（防止关→开回到同组布尔值绕过 CAS 的 ABA 漏洞）；
     * - 若某通道由关闭（0）切换为开启（1），同时把对应的 `*_initialized` 置 0 以触发完整重对账。
     * 返回更新后的行（集合不存在返回 null）。
     */
    fun updateChannelFlags(id: String, eventsEnabled: Boolean, todosEnabled: Boolean): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectCalendarById(id) ?: return@transaction null
            // 删除结果不明的冻结清单：通道编辑不得绕过屏障（只有清单管理的明确结论入口才会清除冻结）
            if (current.remoteMissing) return@transaction null
            val changed = current.eventsEnabled != eventsEnabled || current.todosEnabled != todosEnabled
            val nextRevision = if (changed) current.channelRevision + 1L else current.channelRevision
            val nextEventsInitialized = if (!current.eventsEnabled && eventsEnabled) false else current.eventsInitialized
            val nextTodosInitialized = if (!current.todosEnabled && todosEnabled) false else current.todosInitialized
            tx.exec(
                """UPDATE calendars SET events_enabled = ?, todos_enabled = ?, events_initialized = ?, todos_initialized = ?,
                        channel_revision = ?, updated_at_ms = ?
                   WHERE id = ?""",
                eventsEnabled, todosEnabled, nextEventsInitialized, nextTodosInitialized, nextRevision, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    /**
     * 自动分类：对从未由用户分类（`channel_revision = 0`）的集合写入按宣告能力推导的启用通道。
     * 与 [updateChannelFlags] 的区别是**不递增** `channel_revision`——集合仍视为「未经用户分类」，
     * 这样在全局同步类别开关变化或后续再次发现时仍可自动修正；新开启的通道同样把对应 `*_initialized` 置 0。
     * 并发拉取的游标 CAS 按启用状态与初始化状态的**值**比对，因此不递增 revision 也不会被绕过。
     * 已被用户分类过的集合（`channel_revision > 0`）一律不动（返回当前行）。返回更新后的行（集合不存在返回 null）。
     */
    fun applyAutoChannelFlags(id: String, eventsEnabled: Boolean, todosEnabled: Boolean): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectCalendarById(id) ?: return@transaction null
            if (current.channelRevision != 0L || current.remoteMissing) return@transaction current
            if (current.eventsEnabled == eventsEnabled && current.todosEnabled == todosEnabled) return@transaction current
            val nextEventsInitialized = if (!current.eventsEnabled && eventsEnabled) false else current.eventsInitialized
            val nextTodosInitialized = if (!current.todosEnabled && todosEnabled) false else current.todosInitialized
            tx.exec(
                """UPDATE calendars SET events_enabled = ?, todos_enabled = ?, events_initialized = ?, todos_initialized = ?,
                        updated_at_ms = ?
                   WHERE id = ?""",
                eventsEnabled, todosEnabled, nextEventsInitialized, nextTodosInitialized, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    /**
     * 对从未由用户分类（`channel_revision = 0`）的集合，按既有声明经 [Calendar.channelsForCategoryToggle] 重算通道，
     * 用于「日历 ↔ 服务器」「任务 ↔ 服务器」类别开关变化的时刻：
     * - 类别开启：补开宣告矩阵允许的通道（VTODO_ONLY / 兼容 LEGACY 开待办，VEVENT / BOTH / ABSENT 开日程）；
     * - 类别暂停：只关闭恢复时公式能重开的通道（避免「通道开、类别关」让同步引擎扣住共享游标、每轮全量重拉）；
     *   UNKNOWN / 旧 VTODO 行已有的日程通道等历史选择在暂停期间保持原值，兼容授权（todo_compat）一律不清除。
     * 用户已分类过的集合一律不动；变更经 [applyAutoChannelFlags] 写入（不递增 revision，新开通道 `*_initialized` 置 0）。
     * 返回被调整的集合数量。
     */
    fun applyDeclaredChannelDefaultsToUnclassified(eventsEnabled: Boolean = true, todosEnabled: Boolean = true): Int {
        val unclassified = list().filter { it.channelRevision == 0L && !it.remoteMissing }
        var adjusted = 0
        for (calendar in unclassified) {
            val next = Calendar.channelsForCategoryToggle(calendar, eventsEnabled, todosEnabled)
            if (next.eventsEnabled == calendar.eventsEnabled && next.todosEnabled == calendar.todosEnabled) continue
            val updated = applyAutoChannelFlags(calendar.id, next.eventsEnabled, next.todosEnabled) ?: continue
            if (updated.eventsEnabled != calendar.eventsEnabled || updated.todosEnabled != calendar.todosEnabled) adjusted++
        }
        return adjusted
    }

    /**
     * 用户在「待办 → 清单管理 → 兼容其他集合」写入兼容位：仅允许 ON / OFF（LEGACY 只能由迁移或重新发现复核写入）。
     * 同一事务内更新待办通道、递增 `channel_revision` 并把新开启通道的 `todos_initialized` 置 0，事件通道原样保留：
     * - ON → 待办通道开；
     * - OFF → 关闭待办通道；若该清单仍有待决操作（待办 outbox 含移入移出与尝试记录、重复操作含主任务与归档）则拒绝并返回 `null`。
     */
    override fun updateTodoCompat(id: String, compat: TodoCompat): Calendar? {
        require(compat == TodoCompat.ON || compat == TodoCompat.OFF) { "用户只能写入 ON/OFF：$compat" }
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectCalendarById(id) ?: return@transaction null
            // 删除结果不明的冻结清单：分类编辑一律不得绕过屏障（docs/DESIGN.md §14.5）
            if (current.remoteMissing) return@transaction null
            if (compat == TodoCompat.OFF &&
                (todoOutbox.hasPendingForCalendar(tx, id) || todoRecurrences.hasOperationsForCalendar(tx, id))
            ) {
                return@transaction null
            }
            val todosEnabled = compat == TodoCompat.ON
            val changed = current.todoCompat != compat || current.todosEnabled != todosEnabled
            val nextRevision = if (changed) current.channelRevision + 1L else current.channelRevision
            val nextTodosInitialized = if (!current.todosEnabled && todosEnabled) false else current.todosInitialized
            tx.exec(
                """UPDATE calendars SET todo_compat = ?, todos_enabled = ?, todos_initialized = ?, channel_revision = ?, updated_at_ms = ?
                   WHERE id = ?""",
                compat.name, todosEnabled, nextTodosInitialized, nextRevision, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    private fun externalIdentityMatches(tx: SqlTx, row: Calendar, generation: Int, frozen: Boolean): Boolean {
        val current = tx.selectCalendarById(row.id) ?: return false
        if (current != row || !accountGenerationMatches(tx, row.accountId, generation) ||
            current.declaredComponents != Calendar.DeclaredComponents.VTODO_ONLY || current.remoteMissing != frozen) return false
        if (tx.query("SELECT 1 FROM todo_list_ops WHERE calendar_id = ? OR (account_id = ? AND remote_url = ?) LIMIT 1", row.id, row.accountId, row.remoteUrl) { it.long(0) }.isNotEmpty()) return false
        return true
    }

    fun markExternallyMissing(row: Calendar, generation: Int): Boolean = db.transaction { tx ->
        if (!externalIdentityMatches(tx, row, generation, false)) return@transaction false
        tx.exec("UPDATE calendars SET remote_missing = 1, external_missing = 1, updated_at_ms = ? WHERE id = ? AND remote_missing = 0 AND external_missing = 0", clock(), row.id)
        tx.changes() == 1L
    }

    fun isExternallyMissing(id: String): Boolean = db.transaction { tx ->
        tx.query("SELECT 1 FROM calendars WHERE id = ? AND remote_missing = 1 AND external_missing = 1", id) { it.long(0) }.isNotEmpty()
    }

    private fun externalCopySafe(tx: SqlTx, row: Calendar, generation: Int): Boolean {
        if (!externalIdentityMatches(tx, row, generation, true)) return false
        if (tx.query("SELECT 1 FROM calendars WHERE id = ? AND external_missing = 1", row.id) { it.long(0) }.isEmpty()) return false
        val path = collectionPathOf(row.remoteUrl) ?: return false
        if (tx.query("SELECT remote_href FROM todos WHERE calendar_id = ? AND remote_href IS NOT NULL", row.id) { it.string(0) }.any { !it.startsWith(path) }) return false
        if (hasIndexRowsOutsideCollection(tx, row.id, row.remoteUrl) ||
            countLong(tx, "SELECT COUNT(*) FROM events WHERE calendar_id = ?", row.id) != 0L ||
            todoOutbox.hasPendingForCalendar(tx, row.id) || todoRecurrences.hasOperationsForCalendar(tx, row.id) ||
            countLong(tx, "SELECT COUNT(*) FROM todo_put_attempts WHERE calendar_id = ? OR todo_id IN (SELECT id FROM todos WHERE calendar_id = ?)", row.id, row.id) != 0L ||
            countLong(tx, "SELECT COUNT(*) FROM sync_outbox WHERE target_calendar_id = ? OR old_calendar_id = ?", row.id, row.id) != 0L ||
            countLong(tx, "SELECT COUNT(*) FROM sync_shared_paths WHERE calendar_id = ?", row.id) != 0L ||
            countLong(tx, "SELECT COUNT(*) FROM todo_shared_paths WHERE calendar_id = ?", row.id) != 0L ||
            countLong(tx, "SELECT COUNT(*) FROM todos WHERE calendar_id = ? AND (sync_status != 'CLEAN' OR quarantine_reason IS NOT NULL OR deleted_at_ms IS NOT NULL OR uid IS NULL OR remote_href IS NULL OR conflict_remote_ics IS NOT NULL OR conflict_remote_etag IS NOT NULL OR conflict_remote_href IS NOT NULL OR conflict_remote_deleted != 0)", row.id) != 0L) return false
        return true
    }

    fun removeExternalCopy(row: Calendar, generation: Int, taskCount: Long): Boolean = db.transaction { tx ->
        if (countLong(tx, "SELECT COUNT(*) FROM todos WHERE calendar_id = ?", row.id) != taskCount) return@transaction false
        if (!externalCopySafe(tx, row, generation)) return@transaction false
        tx.exec("DELETE FROM todos WHERE calendar_id = ?", row.id)
        tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ?", row.id)
        tx.exec("DELETE FROM calendars WHERE id = ? AND remote_missing = 1 AND external_missing = 1", row.id)
        check(tx.changes() == 1L)
        true
    }

    fun restoreExternalCopy(row: Calendar, generation: Int, members: Map<String, String>): Boolean = db.transaction { tx ->
        if (!externalCopySafe(tx, row, generation)) return@transaction false
        if (members.any { (href, etag) -> !href.startsWith("/") || !isStrongEtag(etag) || etag.any { it.isWhitespace() || it == '"' } }) return@transaction false
        val todos = tx.query("SELECT remote_href, etag FROM todos WHERE calendar_id = ?", row.id) { it.string(0) to if (it.isNull(1)) null else it.string(1) }
        val index = tx.query("SELECT remote_href, etag, component_kind FROM collection_resource_index WHERE calendar_id = ?", row.id) { Triple(it.string(0), if (it.isNull(1)) null else it.string(1), it.string(2)) }
        if (todos.size != members.size || index.size != members.size ||
            todos.any { (href, etag) -> etag == null || members[href] != etag.removeSurrounding("\"") } ||
            index.any { (href, etag, kind) -> kind != "VTODO" || etag == null || members[href] != etag.removeSurrounding("\"") }) return@transaction false
        tx.exec("UPDATE calendars SET remote_missing = 0, external_missing = 0, ctag = NULL, sync_token = NULL, todos_initialized = 0, updated_at_ms = ? WHERE id = ? AND remote_missing = 1 AND external_missing = 1", clock(), row.id)
        tx.changes() == 1L
    }

    fun beginDeleteVerification(tx: SqlTx, row: Calendar, generation: Int): Boolean {
        val current = tx.selectCalendarById(row.id) ?: return false
        if (current != row || current.remoteMissing || !current.isVisible || current.isReadonly ||
            !current.todosEnabled || !current.todosInitialized ||
            current.declaredComponents != Calendar.DeclaredComponents.VTODO_ONLY ||
            hasDeleteDependencies(tx, row.id) || hasIndexRowsOutsideCollection(tx, row.id, row.remoteUrl) ||
            !accountGenerationMatches(tx, row.accountId, generation)) return false
        if (tx.query("SELECT 1 FROM todo_list_ops WHERE calendar_id = ?", row.id) { it.long(0) }.isNotEmpty()) return false
        tx.exec("INSERT INTO todo_list_ops(calendar_id, account_id, generation, remote_url, display_name, phase) VALUES (?, ?, ?, ?, ?, 'VERIFY')", row.id, row.accountId, generation, row.remoteUrl, row.displayName)
        check(markRemoteMissing(tx, row.id, true))
        return true
    }

    fun pendingDeletes(accountId: String, generation: Int): List<PendingListDelete> = db.transaction { tx ->
        if (!accountGenerationMatches(tx, accountId, generation)) emptyList() else
            tx.query("SELECT account_id, generation, calendar_id, remote_url, display_name, phase FROM todo_list_ops WHERE account_id = ? AND generation = ? AND kind = 'DELETE' ORDER BY calendar_id", accountId, generation) {
                PendingListDelete(it.string(0), it.long(1).toInt(), it.string(2), it.string(3), it.string(4), it.string(5))
            }
    }

    private fun accountGenerationMatches(tx: SqlTx, id: String, generation: Int): Boolean =
        tx.query("SELECT 1 FROM accounts WHERE id = ? AND account_generation = ?", id, generation) { it.long(0) }.isNotEmpty()

    private fun deleteOpMatches(tx: SqlTx, op: PendingListDelete, phase: String): Boolean {
        if (op.phase != phase || !accountGenerationMatches(tx, op.accountId, op.generation)) return false
        val row = tx.selectCalendarById(op.calendarId) ?: return false
        if (row.accountId != op.accountId || row.remoteUrl != op.remoteUrl || row.displayName != op.displayName ||
            !row.remoteMissing || row.isReadonly || !row.isVisible || !row.todosEnabled ||
            row.declaredComponents != Calendar.DeclaredComponents.VTODO_ONLY) return false
        return tx.query("SELECT 1 FROM todo_list_ops WHERE calendar_id = ? AND account_id = ? AND generation = ? AND remote_url = ? AND display_name = ? AND phase = ? AND kind = 'DELETE'", op.calendarId, op.accountId, op.generation, op.remoteUrl, op.displayName, phase) { it.long(0) }.isNotEmpty()
    }

    fun recordDeleteSuccess(op: PendingListDelete): Boolean = db.transaction { tx ->
        if (!deleteOpMatches(tx, op, "VERIFY")) return@transaction false
        tx.exec("UPDATE todo_list_ops SET phase = 'CLEANUP' WHERE calendar_id = ? AND phase = 'VERIFY' AND kind = 'DELETE'", op.calendarId)
        tx.changes() == 1L
    }

    fun finishDelete(op: PendingListDelete): Boolean = db.transaction { tx ->
        if (!deleteOpMatches(tx, op, "CLEANUP")) return@transaction false
        if (!deleteEmptyFrozenInternal(tx, op.calendarId, op.remoteUrl)) return@transaction false
        tx.exec("DELETE FROM todo_list_ops WHERE calendar_id = ? AND phase = 'CLEANUP' AND kind = 'DELETE'", op.calendarId)
        check(tx.changes() == 1L)
        true
    }

    fun cancelRejectedDelete(op: PendingListDelete): Boolean = db.transaction { tx ->
        if (!deleteOpMatches(tx, op, "VERIFY")) return@transaction false
        tx.exec("DELETE FROM todo_list_ops WHERE calendar_id = ? AND phase = 'VERIFY' AND kind = 'DELETE'", op.calendarId)
        check(tx.changes() == 1L)
        check(clearRemoteMissingVerified(tx, op.calendarId, op.accountId, op.remoteUrl, op.displayName))
        true
    }

    /**
     * 置位远端缺失冻结位（docs/DESIGN.md §14.5）：删除发包前置位，使普通发现、同步、挂件、提醒都把该清单视作
     * 「待核对」。**只置位**：`missing = false` 一律拒绝（零写入），清除只经两条**有明确结论的专用入口**——
     * 清单管理的双核验清理（[deleteEmptyFrozen]），或只读核实该 `remote_url` 仍为可写独立清单且身份一致后的
     * [clearRemoteMissingVerified]；普通发现（[updateDiscoveredMeta]）、整行覆盖（[upsert]）与本地标志编辑均不得清除。
     * 返回更新后的行（不存在返回 `null`）。
     */
    override fun markRemoteMissing(id: String, missing: Boolean): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectCalendarById(id) ?: return@transaction null
            if (!missing) return@transaction current
            tx.exec("UPDATE calendars SET remote_missing = 1, updated_at_ms = ? WHERE id = ?", now, id)
            tx.selectCalendarById(id)
        }
    }

    /** 同 [markRemoteMissing]，在调用方事务内执行（删除流程「复检并置位」的短事务）；只置位，`missing = false` 返回 `false`。 */
    override fun markRemoteMissing(tx: SqlTx, id: String, missing: Boolean): Boolean {
        if (!missing) return false
        tx.exec("UPDATE calendars SET remote_missing = 1, updated_at_ms = ? WHERE id = ?", clock(), id)
        return tx.changes() == 1L
    }

    /**
     * 冻结清单的**唯一明确结论解冻**入口（docs/DESIGN.md §14.5）：仅当清单管理对冻结行重新读到 `200` + 独立 VTODO（`ONLY`）+ 可写 +
     * 身份一致时调用；在调用方事务内把原身份条件——`id`、`account_id`、规范 `remote_url`、置位时保存的确认名称（冻结期间显示名称
     * 不可改写，即行上现值）与冻结位——**同事务原子核对**，任一不符即不命中（返回 `false`，零写入）。普通发现不得调用。
     */
    fun clearRemoteMissingVerified(tx: SqlTx, id: String, expectedAccountId: String, expectedUrl: String, expectedDisplayName: String): Boolean {
        if (tx.query("SELECT 1 FROM todo_list_ops WHERE calendar_id = ?", id) { it.long(0) }.isNotEmpty()) return false
        tx.exec(
            "UPDATE calendars SET remote_missing = 0, updated_at_ms = ? " +
                "WHERE id = ? AND account_id = ? AND remote_url = ? AND display_name = ? AND remote_missing = 1 AND external_missing = 0",
            clock(), id, expectedAccountId, expectedUrl, expectedDisplayName,
        )
        return tx.changes() == 1L
    }

    /**
     * 该清单是否存在不属于其集合路径的索引行（`collection_resource_index.remote_href` 不以 `expectedUrl` 的规范路径为前缀）：
     * 指示异常资源，是删除置位与清理的共同守卫；路径不可解析按「存在异常」处理。在调用方事务内执行，零写入。
     */
    fun hasIndexRowsOutsideCollection(tx: SqlTx, id: String, expectedUrl: String): Boolean {
        val collectionPath = collectionPathOf(expectedUrl) ?: return true
        val indexedHrefs = tx.query("SELECT remote_href FROM collection_resource_index WHERE calendar_id = ?", id) { it.string(0) }
        return indexedHrefs.any { !it.startsWith(collectionPath) }
    }

    private fun collectionPathOf(expectedUrl: String): String? = try {
        java.net.URI(expectedUrl).rawPath
    } catch (e: java.net.URISyntaxException) {
        null
    }?.takeIf { it.endsWith("/") }

    /**
     * 删除双核验通过后的本地清理（docs/DESIGN.md §14.5「清理」）：在调用方事务内**先复核全部守卫，再写入**——
     * 身份（`id` + `remote_url = expectedUrl`）、冻结位、空状态（本地无任务含归档）与依赖（待办 outbox / 尝试记录 /
     * 重复操作 / 事件 / 事件 outbox / 共享路径）任一不满足即在写之前返回 `false`，事务内不留任何改动；
     * 全部通过才只清归属本集合路径的资源索引、共享路径与 `calendars` 行（含游标），不级联任何任务。
     *
     * 索引行按规范路径前缀区分：`remote_href` 位于本集合路径之下的才是可清理索引；出现不属于本集合路径的索引行
     * （指示异常资源）视为守卫失效。写入阶段任一步未命中（如最终 `DELETE` 未命中行）抛 [IllegalStateException]
     * 使整笔事务回滚，由调用方映射为 NeedsReview。
     */
    override fun deleteEmptyFrozen(tx: SqlTx, id: String, expectedUrl: String): Boolean {
        if (tx.query("SELECT 1 FROM todo_list_ops WHERE calendar_id = ?", id) { it.long(0) }.isNotEmpty()) return false
        return deleteEmptyFrozenInternal(tx, id, expectedUrl)
    }

    private fun deleteEmptyFrozenInternal(tx: SqlTx, id: String, expectedUrl: String): Boolean {
        val frozen = tx.query(
            "SELECT 1 FROM calendars WHERE id = ? AND remote_url = ? AND remote_missing = 1 AND external_missing = 0 LIMIT 1", id, expectedUrl,
        ) { it.long(0) }.firstOrNull() != null
        if (!frozen) return false
        if (hasDeleteDependencies(tx, id)) return false
        if (hasIndexRowsOutsideCollection(tx, id, expectedUrl)) return false
        // 只清归属本集合路径的索引行（守卫已保证全部索引都在该路径之下）
        tx.exec("DELETE FROM collection_resource_index WHERE calendar_id = ?", id)
        tx.exec("DELETE FROM todo_shared_paths WHERE calendar_id = ?", id)
        tx.exec("DELETE FROM calendars WHERE id = ? AND remote_missing = 1", id)
        if (tx.changes() != 1L) throw IllegalStateException("冻结清单清理未命中行：$id")
        return true
    }

    /**
     * 与 [deleteEmptyFrozen] 相同的空状态与依赖守卫（不含身份与冻结位匹配），供清单管理在置位冻结前复检：
     * 本地任务（含归档）、事件、待办 outbox / 尝试记录、重复操作、事件 outbox、延展提醒与事件共享路径任一存在即为 `true`。
     * 在调用方事务内执行，零写入。
     */
    fun hasDeleteDependencies(tx: SqlTx, id: String): Boolean =
        countLong(tx, "SELECT COUNT(*) FROM todos WHERE calendar_id = ?", id) != 0L ||
            countLong(tx, "SELECT COUNT(*) FROM events WHERE calendar_id = ?", id) != 0L ||
            todoOutbox.hasPendingForCalendar(tx, id) ||
            todoRecurrences.hasOperationsForCalendar(tx, id) ||
            countLong(tx, "SELECT COUNT(*) FROM sync_outbox WHERE target_calendar_id = ? OR old_calendar_id = ?", id, id) != 0L ||
            countLong(tx, "SELECT COUNT(*) FROM snoozes WHERE calendar_id = ?", id) != 0L ||
            countLong(tx, "SELECT COUNT(*) FROM sync_shared_paths WHERE calendar_id = ?", id) != 0L

    private fun countLong(tx: SqlTx, sql: String, vararg args: Any?): Long =
        tx.query(sql, *args) { it.long(0) }.firstOrNull() ?: 0L

    /** 清扫前捕获账户世代；清扫时与集合和通道快照在同一个事务内复核。 */
    data class PullSweepSnapshot(val calendar: Calendar, val accountGeneration: Long)

    fun capturePullSweepSnapshot(calendar: Calendar): PullSweepSnapshot? = db.transaction { tx ->
        val generation = tx.query("SELECT account_generation FROM accounts WHERE id = ?", calendar.accountId) { it.long(0) }.singleOrNull()
            ?: return@transaction null
        PullSweepSnapshot(calendar, generation)
    }

    private fun pullSweepMatches(tx: SqlTx, snapshot: PullSweepSnapshot, expectedToken: String?): Boolean {
        val expected = snapshot.calendar
        val current = tx.selectCalendarById(expected.id) ?: return false
        if (current.accountId != expected.accountId || current.remoteUrl != expected.remoteUrl || current.remoteMissing ||
            current.syncToken != expectedToken || current.ctag != expected.ctag ||
            current.eventsEnabled != expected.eventsEnabled || current.todosEnabled != expected.todosEnabled ||
            current.eventsInitialized != expected.eventsInitialized || current.todosInitialized != expected.todosInitialized ||
            current.channelRevision != expected.channelRevision ||
            !accountGenerationMatches(tx, expected.accountId, snapshot.accountGeneration.toInt())) return false
        return tx.query("SELECT 1 FROM todo_list_ops WHERE account_id = ? AND (calendar_id = ? OR remote_url = ?) LIMIT 1",
            expected.accountId, expected.id, expected.remoteUrl) { it.long(0) }.isEmpty()
    }

    /** 清扫回调不得联网；仓储的嵌套事务复用此事务。 */
    fun withPullSweepSnapshot(snapshot: PullSweepSnapshot, expectedToken: String?, sweep: () -> Unit): Boolean = db.transaction { tx ->
        if (!pullSweepMatches(tx, snapshot, expectedToken)) return@transaction false
        sweep()
        true
    }

    /**
     * 在单一事务内以 CAS 方式提交拉取游标与通道初始化状态。
     * - 当原 `syncToken`、`ctag`、`eventsEnabled`、`todosEnabled`、`eventsInitialized`、`todosInitialized`、`channelRevision`
     *   任一不符时，**保留并发写入状态**并直接返回 `false`；
     * - 当 CAS 匹配且 [keepCursorResetIf] 返回 `true` 时（如拉取期释放了 owned 路径或存在删除探测墓碑），
     *   在同一事务内**清空游标**（`ctag = NULL, sync_token = NULL`）并返回 `false`，确保下轮不会快速跳过重读；
     * - 当 CAS 匹配且未触发重置时，原子写入新游标与目标初始化状态并返回 `true`。
     */
    fun commitPullCursorCas(
        id: String,
        expectedSyncToken: String?,
        expectedCtag: String?,
        expectedEventsEnabled: Boolean,
        expectedTodosEnabled: Boolean,
        expectedEventsInitialized: Boolean,
        expectedTodosInitialized: Boolean,
        newSupportsSyncToken: Boolean,
        newCtag: String?,
        newSyncToken: String?,
        newEventsInitialized: Boolean,
        newTodosInitialized: Boolean,
        expectedChannelRevision: Long,
        keepCursorResetIf: ((SqlTx) -> Boolean)? = null,
        expectedSweepSnapshot: PullSweepSnapshot? = null,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            if (expectedSweepSnapshot != null && !pullSweepMatches(tx, expectedSweepSnapshot, expectedSyncToken)) return@transaction false
            val current = tx.selectCalendarById(id) ?: return@transaction false
            val matches = current.syncToken == expectedSyncToken &&
                current.ctag == expectedCtag &&
                current.eventsEnabled == expectedEventsEnabled &&
                current.todosEnabled == expectedTodosEnabled &&
                current.eventsInitialized == expectedEventsInitialized &&
                current.todosInitialized == expectedTodosInitialized &&
                current.channelRevision == expectedChannelRevision
            if (!matches) return@transaction false
            if (keepCursorResetIf?.invoke(tx) == true) {
                tx.exec(
                    "UPDATE calendars SET supports_sync_token = ?, ctag = NULL, sync_token = NULL, updated_at_ms = ? WHERE id = ?",
                    newSupportsSyncToken, now, id,
                )
                return@transaction false
            }
            tx.exec(
                """UPDATE calendars SET supports_sync_token = ?, ctag = ?, sync_token = ?,
                        events_initialized = ?, todos_initialized = ?, updated_at_ms = ?
                   WHERE id = ?""",
                newSupportsSyncToken, newCtag, newSyncToken, newEventsInitialized, newTodosInitialized, now, id,
            )
            tx.changes() == 1L
        }
    }

    /** 仅当游标与通道修订号仍匹配快照时才清空 `sync_token`（403/409/412 失效恢复防覆盖并发写入）。 */
    fun clearSyncTokenIfMatches(
        id: String,
        expectedSyncToken: String?,
        expectedCtag: String?,
        expectedChannelRevision: Long,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectCalendarById(id) ?: return@transaction false
            if (current.syncToken != expectedSyncToken ||
                current.ctag != expectedCtag ||
                current.channelRevision != expectedChannelRevision
            ) {
                return@transaction false
            }
            tx.exec("UPDATE calendars SET sync_token = NULL, updated_at_ms = ? WHERE id = ?", now, id)
            tx.changes() == 1L
        }
    }

    /** 持久化标记集合需要完整重对账（如混合集合出现未知无正文删除）：原子清空游标并重置启用通道的初始化位。 */
    fun markNeedsFullReconcileIfMatches(
        id: String,
        expectedSyncToken: String?,
        expectedCtag: String?,
        expectedChannelRevision: Long,
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
            val current = tx.selectCalendarById(id) ?: return@transaction false
            if (current.syncToken != expectedSyncToken ||
                current.ctag != expectedCtag ||
                current.channelRevision != expectedChannelRevision
            ) {
                return@transaction false
            }
            tx.exec(
                """UPDATE calendars SET ctag = NULL, sync_token = NULL,
                    events_initialized = CASE WHEN events_enabled = 1 THEN 0 ELSE events_initialized END,
                    todos_initialized = CASE WHEN todos_enabled = 1 THEN 0 ELSE todos_initialized END,
                    updated_at_ms = ? WHERE id = ?""",
                now, id,
            )
            tx.changes() == 1L
        }
    }

    /** 同步引擎写入远端元数据；本地覆盖项（可见/本地只读/本地颜色）保持不变。传入 [keepCursorResetIf] 时在同一事务内原子判定游标是否已被并发重置。 */
    fun updateRemoteMeta(
        id: String,
        displayName: String,
        remoteColor: String?,
        remoteReadonly: Boolean,
        supportsSyncToken: Boolean,
        ctag: String?,
        syncToken: String?,
        keepCursorResetIf: ((SqlTx) -> Boolean)? = null,
    ): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            val reset = keepCursorResetIf?.invoke(tx) == true
            tx.exec(
                """UPDATE calendars SET display_name = ?, remote_color = ?, remote_readonly = ?, supports_sync_token = ?, ctag = ?,
                        sync_token = ?, updated_at_ms = ? WHERE id = ?""",
                displayName, remoteColor, remoteReadonly, supportsSyncToken,
                if (reset) null else ctag, if (reset) null else syncToken, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    fun clearCalendarCursor(id: String) {
        db.transaction { tx ->
            tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL, updated_at_ms = ? WHERE id = ?", clock(), id)
        }
    }

    fun clearSyncCursors(accountId: String) {
        db.transaction { tx ->
            tx.exec("UPDATE calendars SET ctag = NULL, sync_token = NULL WHERE account_id = ?", accountId)
        }
    }

    fun clearSyncToken(id: String) {
        db.transaction { tx -> tx.exec("UPDATE calendars SET sync_token = NULL, updated_at_ms = ? WHERE id = ?", clock(), id) }
    }

    /** 物理集合资源类型索引读写（委托同包 [CollectionResourceIndexRepository]，供同步引擎保持窄依赖）。 */
    fun getIndexedResourceKind(calendarId: String, remoteHref: String): String? =
        CollectionResourceIndexRepository(db, clock).get(calendarId, remoteHref)?.componentKind?.storageKey

    fun upsertIndexedResource(calendarId: String, remoteHref: String, componentKindKey: String, etag: String?) {
        val kind = ResourceComponentKind.fromStorageKey(componentKindKey)
        CollectionResourceIndexRepository(db, clock).upsert(calendarId, remoteHref, kind, etag)
    }

    fun deleteIndexedResource(calendarId: String, remoteHref: String) {
        CollectionResourceIndexRepository(db, clock).delete(calendarId, remoteHref)
    }

    fun listIndexedResourceHrefs(calendarId: String): List<String> =
        CollectionResourceIndexRepository(db, clock).listByCalendar(calendarId).map { it.remoteHref }

    /** 删除日历；`ON DELETE CASCADE` 连带删除其事件与 outbox。 */
    fun delete(id: String) {
        db.transaction { tx -> tx.exec("DELETE FROM calendars WHERE id = ?", id) }
    }
}

/** `fired_reminders` 表仓储：记录已触发的提醒，防止重启后重复提醒。 */
class FiredReminderRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun markFired(reminderKey: String, firedAtMs: Long = clock()) {
        db.transaction { tx ->
            tx.exec("INSERT INTO fired_reminders (reminder_key, fired_at_ms) VALUES (?, ?) ON CONFLICT(reminder_key) DO UPDATE SET fired_at_ms = excluded.fired_at_ms", reminderKey, firedAtMs)
        }
    }

    fun isFired(reminderKey: String): Boolean = db.transaction { tx ->
        tx.query("SELECT 1 FROM fired_reminders WHERE reminder_key = ? LIMIT 1", reminderKey) { it.long(0) }.isNotEmpty()
    }

    fun purgeBefore(thresholdMs: Long) {
        db.transaction { tx -> tx.exec("DELETE FROM fired_reminders WHERE fired_at_ms < ?", thresholdMs) }
    }
}
