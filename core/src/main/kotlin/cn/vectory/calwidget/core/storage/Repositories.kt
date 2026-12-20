package cn.vectory.calwidget.core.storage

import cn.vectory.calwidget.core.model.Account
import cn.vectory.calwidget.core.model.Account.Companion.SINGLE_ACCOUNT_ID
import cn.vectory.calwidget.core.model.Calendar

/** 单账户 `accounts` 表仓储（v1 仅一行，主键固定 [SINGLE_ACCOUNT_ID]）。 */
class AccountRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun get(): Account? = db.transaction { tx -> tx.query("$SELECT_ACCOUNT LIMIT 1") { it.toAccount() }.firstOrNull() }

    /** 插入或更新唯一账户行；`created_at_ms` 保持首次创建时间。返回落库后的行。 */
    fun upsert(account: Account): Account {
        require(account.id == SINGLE_ACCOUNT_ID) { "v1 仅支持单账户，id 必须为 $SINGLE_ACCOUNT_ID" }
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
    fun incrementAccountGeneration(): Int {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                "UPDATE accounts SET account_generation = account_generation + 1, updated_at_ms = ? WHERE id = ?",
                now, SINGLE_ACCOUNT_ID,
            )
            check(tx.changes() == 1L) { "单账户记录不存在，无法递增 account_generation" }
            tx.query("SELECT account_generation FROM accounts WHERE id = ? LIMIT 1", SINGLE_ACCOUNT_ID) {
                it.long(0).toInt()
            }.first()
        }
    }

    fun delete() {
        db.transaction { tx -> tx.exec("DELETE FROM accounts WHERE id = ?", SINGLE_ACCOUNT_ID) }
    }
}

/** `calendars` 表仓储。 */
class CalendarRepository(
    private val db: SqlDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    fun list(): List<Calendar> = db.transaction { tx ->
        tx.query("$SELECT_CALENDAR ORDER BY sort_order, display_name") { it.toCalendar() }
    }

    fun get(id: String): Calendar? = db.transaction { tx -> tx.selectCalendarById(id) }

    fun getByRemoteUrl(url: String): Calendar? = db.transaction { tx ->
        tx.query("$SELECT_CALENDAR WHERE remote_url = ? LIMIT 1", url) { it.toCalendar() }.firstOrNull()
    }

    /** 插入或更新远端镜像 + 本地覆盖项（整行覆盖，`id` 冲突时全部字段以入参为准）。 */
    fun upsert(calendar: Calendar): Calendar {
        val now = clock()
        val stored = calendar.copy(updatedAtMs = now)
        db.transaction { tx ->
            tx.exec(
                """INSERT INTO calendars (id, account_id, remote_url, display_name, remote_color, local_color, is_visible, is_local_readonly,
                        remote_readonly, supports_sync_token, ctag, sync_token, sort_order, updated_at_ms,
                        declared_components, events_enabled, todos_enabled, events_initialized, todos_initialized, channel_revision)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
                       channel_revision = excluded.channel_revision""",
                stored.id, stored.accountId, stored.remoteUrl, stored.displayName, stored.remoteColor, stored.localColor, stored.isVisible,
                stored.isLocalReadonly, stored.remoteReadonly, stored.supportsSyncToken, stored.ctag, stored.syncToken, stored.sortOrder, stored.updatedAtMs,
                stored.declaredComponents.storageKey, stored.eventsEnabled, stored.todosEnabled, stored.eventsInitialized, stored.todosInitialized,
                stored.channelRevision,
            )
        }
        return stored
    }

    /** 仅更新本地覆盖项；`localColor = null` 表示恢复远端颜色。返回更新后的行（日历不存在返回 null）。 */
    fun updateLocalFlags(id: String, isVisible: Boolean, isLocalReadonly: Boolean, localColor: String?): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            tx.exec(
                "UPDATE calendars SET is_visible = ?, is_local_readonly = ?, local_color = ?, updated_at_ms = ? WHERE id = ?",
                isVisible, isLocalReadonly, localColor, now, id,
            )
            tx.selectCalendarById(id)
        }
    }

    /** 发现阶段仅刷新集合名称、远端颜色、远端只读标记及可选的宣告组件能力；绝不触碰 `ctag` 与 `sync_token`，避免覆盖并发还原刚清空的拉取游标。 */
    fun updateDiscoveredMeta(
        id: String,
        displayName: String,
        remoteColor: String?,
        remoteReadonly: Boolean,
        declaredComponents: Calendar.DeclaredComponents? = null,
    ): Calendar? {
        val now = clock()
        return db.transaction { tx ->
            if (declaredComponents != null) {
                tx.exec(
                    """UPDATE calendars SET display_name = ?, remote_color = ?, remote_readonly = ?, declared_components = ?, updated_at_ms = ?
                       WHERE id = ?""",
                    displayName, remoteColor, remoteReadonly, declaredComponents.storageKey, now, id,
                )
            } else {
                tx.exec(
                    """UPDATE calendars SET display_name = ?, remote_color = ?, remote_readonly = ?, updated_at_ms = ?
                       WHERE id = ?""",
                    displayName, remoteColor, remoteReadonly, now, id,
                )
            }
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
            if (current.channelRevision != 0L) return@transaction current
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
     * 对从未由用户分类（`channel_revision = 0`）的集合，按服务器宣告能力重算默认启用通道
     * （[Calendar.defaultEventsEnabled] / [Calendar.defaultTodosEnabled]），并按当前全局启用的同步类别过滤：
     * 类别关闭时对应通道不默认开启（否则「集合通道开、类别关」会让同步引擎扣住共享游标、每轮全量重拉）。
     * 用于「日历 ↔ 服务器」「任务 ↔ 服务器」类别开关变化的时刻：覆盖此前已入库但尚未分类的集合
     * （独立待办集合开待办通道、混合集合两者都开、纯日程集合关待办通道），用户随后可在「日历管理」里覆盖。
     * 用户已分类过的集合一律不动；变更经 [applyAutoChannelFlags] 写入（不递增 revision，新开通道 `*_initialized` 置 0）。
     * 返回被调整的集合数量。
     */
    fun applyDeclaredChannelDefaultsToUnclassified(eventsEnabled: Boolean = true, todosEnabled: Boolean = true): Int {
        val unclassified = list().filter { it.channelRevision == 0L }
        var adjusted = 0
        for (calendar in unclassified) {
            val nextEvents = eventsEnabled && Calendar.defaultEventsEnabled(calendar.declaredComponents)
            val nextTodos = todosEnabled && Calendar.defaultTodosEnabled(calendar.declaredComponents)
            if (nextEvents == calendar.eventsEnabled && nextTodos == calendar.todosEnabled) continue
            val updated = applyAutoChannelFlags(calendar.id, nextEvents, nextTodos) ?: continue
            if (updated.eventsEnabled != calendar.eventsEnabled || updated.todosEnabled != calendar.todosEnabled) adjusted++
        }
        return adjusted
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
    ): Boolean {
        val now = clock()
        return db.transaction { tx ->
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

    /** 持久化标记集合需要完整重对账（如混合集合出现未知无正文删除）：原子清空游标并置 `events_initialized = 0`。 */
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
                "UPDATE calendars SET ctag = NULL, sync_token = NULL, events_initialized = 0, updated_at_ms = ? WHERE id = ?",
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
